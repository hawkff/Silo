package xyz.serenitty.silo.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DexConstantsTest {
    private val name = "org.example.files"

    // The parts of a DEX file that hold its strings.
    private fun dex(vararg strings: String): ByteArray {
        val ids = 0x70
        val file = ByteBuffer.allocate(ids + strings.sumOf { it.length + 6 }).order(ByteOrder.LITTLE_ENDIAN)
        file.put("dex\n039\u0000".toByteArray()).putInt(0x38, strings.size).putInt(0x3c, ids)
        var at = ids + strings.size * 4
        strings.sorted().forEachIndexed { i, string ->
            file.putInt(ids + i * 4, at)
            for (byte in byteArrayOf(string.length.toByte()) + string.toByteArray() + 0) file.put(at++, byte)
        }
        return file.array()
    }

    private fun replacement(dex: ByteArray, number: Int = 2, current: Set<String> = emptySet()) =
        DexConstants(setOf(name), number).run {
            scan(dex)
            choose(current)
            rewrite(dex)
            replacements[name]
        }

    @Test
    fun aWholeNameChangesAlsoInsideAnAddressAndOtherStringsStay() {
        val dex = dex("a", "content://$name/item", name, "$name.other", "x$name", "z")
        val new = replacement(dex)!!
        assertEquals(name.length, new.length)
        val text = String(dex, Charsets.ISO_8859_1)
        for (expected in listOf("\u0000\u0011$new\u0000", "content://$new/item", "$name.other", "x$name")) {
            assertEquals(expected, true, expected in text)
        }
    }

    @Test
    fun aReplacementKeepsItsPlaceAmongTheStrings() {
        assertEquals("org.example.filfc", replacement(dex("org.example.filee", name, "z")))
        assertThrows(IllegalStateException::class.java) { replacement(dex("org.example.filer", name, "org.example.filet")) }
    }

    @Test
    fun aNameTooShortToReplaceIsRefused() {
        val dex = dex("a", "x", "z")
        DexConstants(setOf("x"), 2).run {
            scan(dex)
            assertThrows(IllegalStateException::class.java) { choose() }
        }
    }

    @Test
    fun copiesDifferAndAnUpdateKeepsItsReplacement() {
        val strings = arrayOf("a", name, "z")
        assertNotEquals(replacement(dex(*strings), 2), replacement(dex(*strings), 3))
        assertEquals("org.example.filqc", replacement(dex(*strings), 2, setOf("org.example.silo2.files", "org.example.filqc")))
    }
}
