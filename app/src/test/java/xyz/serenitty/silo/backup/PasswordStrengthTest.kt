package xyz.serenitty.silo.backup

import org.junit.Assert.assertEquals
import org.junit.Test

class PasswordStrengthTest {
    @Test
    fun lengthCountsMost() {
        assertEquals(0, passwordStrength(""))
        assertEquals(0, passwordStrength("Ab1!Ab1!"))
        assertEquals(0, passwordStrength("abcdefghijk"))
        assertEquals(1, passwordStrength("abcdefghi1"))
        assertEquals(2, passwordStrength("Abcdefghij1x"))
        assertEquals(1, passwordStrength("abcdefghij1x"))
        assertEquals(2, passwordStrength("correct horse battery"))
    }

    @Test
    fun repeatedCharactersDoNotCountAsStrength() {
        assertEquals(0, passwordStrength("aaaaaaaaaaaaaaaaaaaa"))
        assertEquals(0, passwordStrength("abababababababab12"))
        assertEquals(1, passwordStrength("abcdabcdabcd12"))
    }
}
