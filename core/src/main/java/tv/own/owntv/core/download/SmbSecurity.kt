package tv.own.owntv.core.download

import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SmbConfig
import java.util.concurrent.TimeUnit

internal object SmbSecurity {
    fun config(encrypt: Boolean): SmbConfig {
        val builder = SmbConfig.builder().withSecurityProvider(BCSecurityProvider())
            .withSigningRequired(true).withEncryptData(encrypt).withDfsEnabled(false)
            .withTimeout(20, TimeUnit.SECONDS).withSoTimeout(30, TimeUnit.SECONDS)
            .withReadBufferSize(256 * 1024).withWriteBufferSize(256 * 1024)
        if (encrypt) builder.withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0)
        return builder.build()
    }

    fun accept(required: Boolean, signed: Boolean, encrypted: Boolean) = encrypted || (!required && signed)
}
