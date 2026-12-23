package xyz.serenitty.silo.util

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.Adler32

/**
 * Finds [names] that an app's code holds as constants and gives each a replacement of the same length, so that it can
 * change in place. Android requires a DEX file's strings in order, so a replacement has to keep its string's position.
 * [number] tells the copies of one app apart: up to [MAX_COPIES] of them get different replacements.
 *
 * Strings are handled as Latin-1 text, one character per byte, which sorts as Android sorts them.
 */
internal class DexConstants(private val names: Set<String>, private val number: Int) {
    // For each name, the strings that hold it with their neighbors.
    private val found = LinkedHashMap<String, MutableList<List<String>>>()

    /** The chosen replacement of each name in the code. A name without one that fits is left out. */
    val replacements = LinkedHashMap<String, String>()

    /** Call for each DEX file of the app, then [choose] once, then [rewrite] each file. */
    fun scan(bytes: ByteArray) {
        val dex = Dex.of(bytes) ?: return
        for (name in names) for (index in dex.stringsWith(name)) {
            if (replace(dex.string(index), name, name) == null) continue
            found.getOrPut(name) { mutableListOf() } +=
                (maxOf(index - 1, 0)..minOf(index + 1, dex.count - 1)).map(dex::string)
        }
    }

    /**
     * Prefers a replacement among the names in [current], which an update of a copy passes so that its data can keep
     * referring to them. Throws if a name has none that fits: the app's code and manifest would disagree.
     */
    fun choose(current: Set<String> = emptySet()) {
        for ((name, places) in found) {
            val last = ALPHABET[number % MAX_COPIES]
            val candidates = ALPHABET.map { name.dropLast(2) + it + last }.sortedByDescending { it in current }
            replacements[name] = candidates
                .firstOrNull { candidate ->
                    candidate.length == name.length && candidate != name && candidate !in names && candidate !in replacements.values && places.all { strings ->
                        strings.map { apply(replace(it, name, candidate) ?: it) }.zipWithNext().all { (a, b) -> a < b }
                    }
                } ?: error("No replacement fits $name")
        }
    }

    /** Changes [bytes] in place. */
    fun rewrite(bytes: ByteArray) {
        val dex = Dex.of(bytes) ?: return
        var changed = false
        for (name in replacements.keys) for (index in dex.stringsWith(name)) {
            val old = dex.string(index)
            val new = apply(old)
            if (new == old) continue
            new.toByteArray(Charsets.ISO_8859_1).copyInto(bytes, dex.start(index))
            changed = true
        }
        if (!changed) return
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        MessageDigest.getInstance("SHA-1").run {
            update(bytes, 32, bytes.size - 32)
            digest().copyInto(bytes, 12)
        }
        header.putInt(8, Adler32().apply { update(bytes, 12, bytes.size - 12) }.value.toInt())
    }

    private fun apply(string: String) = replacements.entries.fold(string) { text, (old, new) -> replace(text, old, new) ?: text }

    // Null without [old] as a whole name; it can be part of an address, such as content://NAME/path.
    private fun replace(string: String, old: String, new: String): String? {
        var result: StringBuilder? = null
        var at = string.indexOf(old)
        while (at >= 0) {
            val end = at + old.length
            if ((at == 0 || !isNamePart(string[at - 1])) && (end == string.length || !isNamePart(string[end]))) {
                result = (result ?: StringBuilder(string)).replace(at, end, new)
            }
            at = string.indexOf(old, end)
        }
        return result?.toString()
    }

    private fun isNamePart(char: Char) = char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char == '.' || char == '_'

    private class Dex(bytes: ByteArray, val count: Int, private val offsets: IntArray) {
        private val text = String(bytes, Charsets.ISO_8859_1)
        // Offsets with their string's index, by offset.
        private val order = LongArray(count) { offsets[it].toLong() shl 32 or it.toLong() }.apply { sort() }

        // A string's length comes first, seven bits per byte.
        fun start(index: Int): Int {
            var at = offsets[index]
            while (text[at++].code and 0x80 != 0) Unit
            return at
        }

        fun string(index: Int): String = start(index).let { text.substring(it, text.indexOf('\u0000', it)) }

        fun stringsWith(name: String): Set<Int> = buildSet {
            var at = text.indexOf(name)
            while (at >= 0) {
                val place = order.binarySearch(at.toLong() shl 32).let { if (it < 0) -it - 2 else it }
                if (place >= 0) {
                    val index = order[place].toInt()
                    if (at < start(index) + string(index).length) add(index)
                }
                at = text.indexOf(name, at + 1)
            }
        }

        companion object {
            /** Null for a version that Silo doesn't know; such code keeps its constants. */
            fun of(bytes: ByteArray): Dex? {
                if (bytes.size < 0x70 || String(bytes, 0, 4, Charsets.ISO_8859_1) != "dex\n") return null
                if (String(bytes, 4, 3, Charsets.ISO_8859_1) !in "035".."040") return null
                val file = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val ids = file.getInt(0x3c)
                val count = file.getInt(0x38)
                return Dex(bytes, count, IntArray(count) { file.getInt(ids + it * 4) })
            }
        }
    }

    companion object {
        private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"
        const val MAX_COPIES = ALPHABET.length
    }
}
