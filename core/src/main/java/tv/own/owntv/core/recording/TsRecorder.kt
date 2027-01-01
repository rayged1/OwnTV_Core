package tv.own.owntv.core.recording

import tv.own.owntv.core.timeshift.TsCutter
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/** What a recording of one endless stream remembers from connection to connection. */
internal class TsJoin {
    /** The stream clock of the newest packet in the file; null before any, and for a stream that is not TS. */
    var clockMs: Long? = null
    var flagsKeyframes = true

    /** What the stream clock says, or would say, at the start of the programme. */
    var startMs: Long? = null

    /** How much of the programme is in the file. */
    val savedMs: Long? get() = clockMs?.let { now -> startMs?.let { now - it } }
}

/**
 * Writes one connection of an endless stream into the recording.
 *
 * The first connection is written byte for byte, whatever it is; it is only watched, for the stream clock
 * and for places where a new file may begin. A provider answers the next connection with the 20 to 30
 * seconds it already sent. Those are left out by the clock, exactly as the rewind buffer does ([TsCutter]).
 *
 * A finished programme from the archive repeats more than that: all of it, or everything from where it was
 * asked for. [archiveLaterMs] says how far into the programme that is; null for a live channel.
 */
internal class TsRecorder(
    private val memory: TsJoin,
    private val output: RecordingOutput,
    clock: () -> Long,
    private val archiveLaterMs: Long? = null,
) {
    private val cutter = TsCutter(
        resumeAfterPcrMs = memory.clockMs,
        savedStreamFlaggedRandomAccess = memory.flagsKeyframes,
        savedUntil = archiveLaterMs?.let { later -> { first -> archiveSavedUntil(first, later) } },
        wallClock = clock,
    )

    /** While joining: what came before it is clear that this is MPEG-TS at all. */
    private var unclear: ByteArrayOutputStream? = ByteArrayOutputStream().takeIf { memory.clockMs != null }
    private var joining = memory.clockMs != null
    private var fed = 0L

    init {
        output.beginStream()
    }

    /** Up to where on its own clock a connection to the archive, beginning at [first], holds what is here already. */
    private fun archiveSavedUntil(first: Long, later: Long): Long? {
        val saved = memory.clockMs ?: return null
        val start = memory.startMs ?: return saved
        if (abs(first - (start + later)) <= SAME_CLOCK_MS) return saved
        // Served from the start whatever was asked for. A clock near zero says nothing: some count every connection from there.
        if (start > NEAR_ZERO_MS && abs(first - start) <= NEAR_ZERO_MS) return saved
        memory.startMs = first - later
        return first + (saved - start) - later
    }

    fun feed(bytes: ByteArray, length: Int) {
        fed += length
        if (joining) join(bytes, length) else watch(bytes, length)
        // A lone sync byte in some other kind of stream can look like a packet; a stream of them cannot.
        if (cutter.synced && cutter.writtenPcrMs >= 0 && cutter.discardedBytes < fed / 20) {
            memory.clockMs = cutter.writtenPcrMs
            if (memory.startMs == null) memory.startMs = cutter.firstPcrMs
            memory.flagsKeyframes = cutter.flaggedRandomAccess
        }
    }

    private fun watch(bytes: ByteArray, length: Int) {
        val finder = CutFinder(bytes)
        cutter.feed(bytes, 0, length, finder)
        val found = output.isFull && finder.cutAt >= 0
        if (!found && !output.isOverfull) return output.write(bytes, 0, length)
        val at = if (found) finder.cutAt else 0
        output.write(bytes, 0, at)
        output.nextPart()
        if (found) output.write(finder.lead.toByteArray(), 0, finder.lead.size())
        output.write(bytes, at, length - at)
    }

    /** Where in this chunk a new file may begin, and the packets it needs first: the tables. */
    private class CutFinder(private val chunk: ByteArray) : TsCutter.Sink {
        val lead = ByteArrayOutputStream()
        var cutAt = -1
        private var looking = false

        override fun cut(durationMs: Long) {
            if (cutAt < 0) looking = true
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (!looking) return
            if (bytes === chunk) {
                cutAt = offset
                looking = false
            } else {
                lead.write(bytes, offset, length)
            }
        }
    }

    private fun join(bytes: ByteArray, length: Int) {
        unclear?.write(bytes, 0, length)
        val batch = ByteArrayOutputStream(length)
        cutter.feed(bytes, 0, length, object : TsCutter.Sink {
            override fun write(bytes: ByteArray, offset: Int, length: Int) = batch.write(bytes, offset, length)
            override fun cut(durationMs: Long) {
                if (!output.isFull) return
                output.write(batch.toByteArray(), 0, batch.size())
                batch.reset()
                output.nextPart()
            }
        })
        if (cutter.synced) unclear = null
        if (batch.size() > 0) output.write(batch.toByteArray(), 0, batch.size())
        val held = unclear ?: return
        if (held.size() <= NOT_TS_BYTES) return
        // Another kind of stream now: kept as it is, like one that never was TS.
        output.write(held.toByteArray(), 0, held.size())
        unclear = null
        joining = false
        memory.clockMs = null
        memory.startMs = null
    }

    private companion object {
        /** Half a megabyte without one TS sync pattern is not a transport stream. */
        const val NOT_TS_BYTES = 512 * 1024

        /** An archive begins at a keyframe or a whole file near the moment asked for. */
        const val SAME_CLOCK_MS = 30_000L
        const val NEAR_ZERO_MS = 10_000L
    }
}
