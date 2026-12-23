package xyz.serenitty.silo.util

import java.io.ByteArrayOutputStream
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A compiled Android XML file whose attributes can change. Strings are only added, since elements share them. */
internal class BinaryXml(bytes: ByteArray) {
    class Attribute(val namespace: Int, val name: Int, var raw: Int, var type: Int, var data: Int)

    class Element(internal val head: ByteArray, val name: String, val parent: Element?, val attributes: MutableList<Attribute>)

    private val strings = mutableListOf<String>()
    private var resourceIds = IntArray(0)

    // Each part of the file after its strings: an Element, or the bytes of anything else.
    private val parts = mutableListOf<Any>()
    val elements get() = parts.filterIsInstance<Element>()

    init {
        val file = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size >= 8 && file.getShort(0).toInt() == TYPE_XML) { "Not a binary XML file" }
        var open: Element? = null
        forEachChunk(file, file.getShort(2).toInt()) { type, chunk ->
            when (type) {
                TYPE_STRINGS -> readStrings(chunk)
                TYPE_START -> {
                    val start = 16 + chunk.getShort(24)
                    val size = chunk.getShort(26).toInt()
                    val attributes = MutableList(chunk.getShort(28).toInt()) {
                        val at = start + it * size
                        Attribute(chunk.getInt(at), chunk.getInt(at + 4), chunk.getInt(at + 8), chunk.get(at + 15).toInt(), chunk.getInt(at + 16))
                    }
                    open = Element(ByteArray(ELEMENT_HEAD).also(chunk::get), strings[chunk.getInt(20)], open, attributes).also(parts::add)
                }
                else -> {
                    if (type == TYPE_END) open = open?.parent
                    if (type == TYPE_IDS) resourceIds = IntArray((chunk.limit() - 8) / 4) { chunk.getInt(8 + it * 4) }
                    parts += ByteArray(chunk.limit()).also(chunk::get)
                }
            }
        }
    }

    /** The attribute with the android.R.attr [id], or without a namespace by its [name]. */
    fun find(element: Element, id: Int): Attribute? = element.attributes.firstOrNull { resourceIds.getOrNull(it.name) == id }

    fun find(element: Element, name: String): Attribute? =
        element.attributes.firstOrNull { it.namespace == -1 && strings[it.name] == name }

    /** The attribute's text, or null if it refers to a resource or holds another type. */
    fun text(attribute: Attribute?): String? = attribute?.takeIf { it.type == VALUE_STRING }?.let { strings.getOrNull(it.data) }

    fun setText(attribute: Attribute, value: String) {
        strings += value
        attribute.type = VALUE_STRING
        attribute.data = strings.lastIndex
        attribute.raw = strings.lastIndex
    }

    fun toByteArray(): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(writeStrings())
        for (part in parts) body.write(if (part is Element) writeElement(part) else part as ByteArray)
        return buffer(8 + body.size()).putShort(TYPE_XML.toShort()).putShort(8).putInt(8 + body.size()).put(body.toByteArray()).array()
    }

    private fun writeElement(element: Element): ByteArray {
        val chunk = buffer(ELEMENT_HEAD + element.attributes.size * ATTRIBUTE)
        chunk.put(element.head).putInt(4, chunk.limit())
            .putShort(24, 20).putShort(26, ATTRIBUTE.toShort()).putShort(28, element.attributes.size.toShort())
        for (it in element.attributes) {
            chunk.putInt(it.namespace).putInt(it.name).putInt(it.raw).putShort(8).put(0).put(it.type.toByte()).putInt(it.data)
        }
        return chunk.array()
    }

    private fun readStrings(chunk: ByteBuffer) {
        val utf8 = chunk.getInt(16) and FLAG_UTF8 != 0
        val start = chunk.getInt(20)
        for (i in 0 until chunk.getInt(8)) {
            chunk.moveTo(start + chunk.getInt(28 + i * 4))
            strings += if (utf8) {
                length8(chunk) // In characters; the length in bytes follows.
                ByteArray(length8(chunk)).also(chunk::get).decodeToString()
            } else {
                val first = chunk.short.toInt() and 0xffff
                val length = if (first and 0x8000 == 0) first else (first and 0x7fff shl 16) or (chunk.short.toInt() and 0xffff)
                String(CharArray(length) { chunk.char })
            }
        }
        chunk.moveTo(0)
    }

    private fun length8(chunk: ByteBuffer): Int {
        val first = chunk.get().toInt() and 0xff
        return if (first and 0x80 == 0) first else (first and 0x7f shl 8) or (chunk.get().toInt() and 0xff)
    }

    private fun writeStrings(): ByteArray {
        val start = 28 + strings.size * 4
        val data = strings.sumOf { (if (it.length > 0x7fff) 6 else 4) + it.length * 2 }
        val size = start + data + 3 and 3.inv()
        val chunk = buffer(size).putShort(TYPE_STRINGS.toShort()).putShort(28).putInt(size)
            .putInt(strings.size).putInt(0).putInt(0).putInt(start).putInt(0)
        var at = start
        for ((i, string) in strings.withIndex()) {
            chunk.putInt(28 + i * 4, at - start)
            chunk.moveTo(at)
            if (string.length > 0x7fff) chunk.putShort((string.length shr 16 or 0x8000).toShort())
            chunk.putShort(string.length.toShort())
            string.forEach(chunk::putChar)
            at = chunk.putShort(0).position()
        }
        return chunk.array()
    }

    companion object {
        private const val TYPE_STRINGS = 0x0001
        private const val TYPE_XML = 0x0003
        private const val TYPE_START = 0x0102
        private const val TYPE_END = 0x0103
        private const val TYPE_IDS = 0x0180
        private const val VALUE_STRING = 3
        private const val FLAG_UTF8 = 0x100
        private const val ELEMENT_HEAD = 36
        private const val ATTRIBUTE = 20

        // Before Android 9, only Buffer has position(int) and limit(int).
        private fun ByteBuffer.moveTo(position: Int) {
            (this as Buffer).position(position)
        }

        private fun buffer(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

        /** Calls [visit] with the type and bytes of each chunk from [start] on. */
        fun forEachChunk(file: ByteBuffer, start: Int, visit: (Int, ByteBuffer) -> Unit) {
            var at = start
            while (at + 8 <= file.limit()) {
                val size = file.getInt(at + 4)
                require(size >= 8 && size <= file.limit() - at) { "Damaged chunk" }
                file.moveTo(at)
                visit(file.getShort(at).toInt() and 0xffff, file.slice().order(ByteOrder.LITTLE_ENDIAN).also { (it as Buffer).limit(size) })
                at += size
            }
        }
    }
}
