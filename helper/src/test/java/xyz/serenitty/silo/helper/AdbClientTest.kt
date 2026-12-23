// From ShizuWall (https://github.com/AhmetCanArslan/ShizuWall), GPL-3.0.
package xyz.serenitty.silo.helper

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import javax.crypto.Cipher

class AdbClientTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private val aliceSeed = ByteArray(64) { (it * 7 + 1).toByte() }

    @Test
    fun spake2MatchesReferenceVector() {
        val alice = Spake2("123456".toByteArray(), aliceSeed)
        assertEquals("16eccf999bbb16fb9667d4b3c8bd35024c54269c40893532dfd3442fa83c98d4", hex(alice.message))
        assertEquals(
            "ad4fe3f3f4b45cda91682b376a432c78663aae65e3cfe4252ee15f22350ab9bdf23abb2743bcdc56ba63185f76d372c82b47eede952565b978e63472e0b2b440",
            hex(alice.key(hex("f2b1e2d6c0503c94ed38c7e6c7a249378705ce276e0bd572c863f678ab89ed7e")))
        )
    }

    @Test
    fun spake2WrongPasswordDiffers() {
        val bobMessage = hex("f2b1e2d6c0503c94ed38c7e6c7a249378705ce276e0bd572c863f678ab89ed7e")
        assertFalse(Spake2("654321".toByteArray(), aliceSeed).key(bobMessage).contentEquals(Spake2("123456".toByteArray(), aliceSeed).key(bobMessage)))
    }

    @Test
    fun pairingCipherRoundTrip() {
        val aes = hkdf(ByteArray(64) { it.toByte() })
        assertEquals("5e234c26fa41fb42e5d493b262c0def1", hex(aes))
        val plain = ByteArray(8192) { it.toByte() }
        assertArrayEquals(plain, gcm(aes, Cipher.DECRYPT_MODE, gcm(aes, Cipher.ENCRYPT_MODE, plain)))
    }

    @Test
    fun selfSignedCertificateVerifies() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val cert = selfSignedCertificate(kp.private, kp.public.encoded)
        cert.verify(kp.public)
        assertEquals(kp.public, cert.publicKey)
        assertEquals(4 * 175 + " Silo\u0000".length, adbPublicKey(kp.public as RSAPublicKey).size)
    }
}
