package tv.own.owntv.core.download

import com.hierynomus.security.Cipher.CryptMode
import java.security.Security
import javax.crypto.spec.GCMParameterSpec
import org.junit.Assert.*
import org.junit.Test

class SmbSecurityTest {
    @Test fun signingAndEncryptionUseIsolatedPrimitives() {
        val installed = Security.getProvider("BC")
        val config = SmbSecurity.config(true)
        assertTrue(config.isSigningRequired)
        assertTrue(config.isEncryptData)
        val provider = config.securityProvider
        val mac = provider.getMac("AESCMAC")
        mac.init(ByteArray(16))
        assertEquals("4387c14b46ef7e176dceefa862d72ff9", mac.doFinal().joinToString("") { "%02x".format(it) })
        for (mode in listOf("CCM", "GCM")) {
            val cipher = provider.getAEADBlockCipher("AES/$mode/NoPadding")
            val iv = GCMParameterSpec(128, ByteArray(if (mode == "CCM") 11 else 12))
            val input = byteArrayOf(1, 2, 3)
            cipher.init(CryptMode.ENCRYPT, ByteArray(16), iv)
            val encrypted = cipher.doFinal(input, 0, input.size)
            cipher.init(CryptMode.DECRYPT, ByteArray(16), iv)
            assertArrayEquals(input, cipher.doFinal(encrypted, 0, encrypted.size))
        }
        assertSame(installed, Security.getProvider("BC"))
    }

    @Test fun protectionCannotDowngrade() {
        assertFalse(SmbSecurity.accept(false, false, false))
        assertFalse(SmbSecurity.accept(true, true, false))
        assertTrue(SmbSecurity.accept(false, true, false))
        assertTrue(SmbSecurity.accept(true, false, true))
    }
}
