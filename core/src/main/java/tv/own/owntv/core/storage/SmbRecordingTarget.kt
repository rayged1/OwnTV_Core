package tv.own.owntv.core.storage

import com.hierynomus.smbj.share.File
import java.io.OutputStream

/** Live transport streams append to a private partial. Reconnect starts at the server's actual EOF. */
internal class SmbRecordingTarget(
    private val handle: File,
    private val free: () -> Long,
    override val stored: String,
    override val displayName: String,
) : MediaTarget {
    private var bytes = handle.fileInformation.standardInformation.endOfFile
    private var capacity = free()
    private var checkedAt = System.nanoTime()
    override fun length() = bytes
    override fun usableSpace(): Long {
        val now = System.nanoTime()
        if (now - checkedAt > 5_000_000_000L) {
            capacity = free()
            checkedAt = now
        }
        return capacity
    }
    override fun openOutput(append: Boolean): OutputStream {
        require(append)
        val out = handle.getOutputStream(true)
        return object : OutputStream() {
            override fun write(b: Int) {
                out.write(b)
                bytes++
                capacity--
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
                bytes += len
                capacity -= len
            }
            override fun close() = out.close()
        }
    }
    override fun ensureWritable() = true
    override fun canAppend() = true
    override fun exists() = true
    override fun delete() = false
    override fun truncate(): Nothing = throw UnsupportedOperationException()
    override fun openInput(): Nothing = throw UnsupportedOperationException()
}
