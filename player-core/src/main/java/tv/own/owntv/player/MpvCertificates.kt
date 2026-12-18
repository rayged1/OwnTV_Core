package tv.own.owntv.player

import android.content.Context
import java.io.File
import java.util.Base64
import tv.own.owntv.core.R
import tv.own.owntv.core.network.ExtraTrustAnchors

/** Built on the command worker. Recreate once per process to pick up platform trust changes. */
internal object MpvCertificates {
    private var bundle: File? = null

    @Synchronized
    fun file(context: Context): File {
        bundle?.takeIf { it.isFile }?.let { return it }
        val roots = ExtraTrustAnchors(context.resources.openRawResource(R.raw.isrg_extra_roots))
            .trustManager.acceptedIssuers.distinct()
        check(roots.isNotEmpty())
        val target = File(context.noBackupFilesDir, "mpv-roots.pem")
        val temp = File.createTempFile("roots", ".pem", target.parentFile)
        try {
            val encoder = Base64.getMimeEncoder(64, byteArrayOf(10))
            temp.bufferedWriter(Charsets.US_ASCII).use { writer ->
                for (root in roots) {
                    writer.appendLine("-----BEGIN CERTIFICATE-----")
                    writer.appendLine(encoder.encodeToString(root.encoded))
                    writer.appendLine("-----END CERTIFICATE-----")
                }
            }
            check(temp.renameTo(target))
            bundle = target
            return target
        } finally {
            temp.delete()
        }
    }
}
