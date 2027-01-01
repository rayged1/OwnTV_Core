package tv.own.owntv.core.recording

import android.content.Context
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import tv.own.owntv.core.database.dao.RecordingDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.RecordingEntity
import tv.own.owntv.core.live.OpenStreamRegistry
import tv.own.owntv.core.live.StreamGrant
import tv.own.owntv.core.live.StreamPurpose
import tv.own.owntv.core.live.connectionBudget
import tv.own.owntv.core.download.DownloadReasons
import tv.own.owntv.core.download.DownloadServer
import tv.own.owntv.core.download.ServerDownloadTarget
import tv.own.owntv.core.download.SmbStorage
import tv.own.owntv.core.epg.CatchupUrl
import tv.own.owntv.core.model.DownloadReason
import tv.own.owntv.core.model.RecordingFailure
import tv.own.owntv.core.model.RecordingStatus
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.network.LearnedUserAgent
import tv.own.owntv.core.network.StreamHeaders
import tv.own.owntv.core.player.LiveSessionLimit
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.settings.SourceOverrides
import tv.own.owntv.core.storage.MediaFolders
import tv.own.owntv.core.storage.MediaRoot
import tv.own.owntv.core.storage.MediaTarget
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver
import tv.own.owntv.core.timeshift.HlsMaster
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * The byte pump behind live recording: [tv.own.owntv.core.download.DownloadEngine]'s shape, with the
 * four differences a live stream forces.
 *
 * 1. **A time-based stop.** A live `.ts` URL never returns end-of-body, so the recording ends at
 *    `stopMs` and nowhere else.
 * 2. **No `Range` resume.** Resuming a live stream at a byte offset is meaningless. A dropped
 *    connection re-requests from *now* and **appends**: what the provider sends twice is left out
 *    ([TsRecorder]), what it no longer has is a gap in the file. The gap is honest and unavoidable, and
 *    a `.ts` survives it.
 * 3. **Its own queue.** Recordings must not be serialised behind a 6 GB film — `DownloadEngine`
 *    drains strictly one at a time, deliberately, and a film would eat the nine o'clock news.
 * 4. **Concurrency bounded by the provider, not by us**. Several recordings run at once, up to
 *    what the playlist's `maxConnections` allows, with one stream kept back so the user can still
 *    watch — unless they have said otherwise.
 *
 * [RecordingDao] is the single source of truth, exactly as the download queue is: the engine holds no
 * queue of its own, it drains whatever rows are due.
 */
class RecordingEngine(
    /** Only to resolve a stored `filePath` into something writable — a document needs a resolver. */
    private val context: Context,
    private val recordingDao: RecordingDao,
    /** Only to read the channel's declared DRM — see the refusal at the top of [attemptRecord]. */
    private val channelDao: tv.own.owntv.core.database.dao.ChannelDao,
    client: OkHttpClient,
    private val sourceDao: SourceDao,
    private val streamUrlResolver: StreamUrlResolver,
    private val streams: OpenStreamRegistry,
    private val settings: SettingsRepository,
    private val connectivity: ConnectivityObserver,
    private val activityTracker: RecordingActivityTracker,
    internal val server: tv.own.owntv.core.download.DownloadServer,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Recordings currently running, so one can be stopped precisely without touching the others. */
    private val active = ConcurrentHashMap<Long, Running>()

    /** [disconnected] is completed when the last connection is closed; [job] ends when all of it is written down. */
    private class Running(val job: Job, val disconnected: CompletableJob)

    /** Ids the user has just stopped or deleted; the drain loop steps over them. Counted: a stop and a delete can overlap. */
    private val suppressed: MutableMap<Long, Int> = ConcurrentHashMap()

    /** Picture and sound that arrived separately, and the files they wait in. A test gives its own muxer. */
    internal var join = RecordingJoin(context)

    /** Opens the file a recording is written into on its share, for as long as the write runs. A test gives its own. */
    internal var share: suspend (SmbStorage, ServerDownloadTarget, String, suspend (MediaTarget) -> RecordingFailure) -> RecordingFailure =
        { storage, remote, stored, write ->
            storage.connected {
                recording(remote, existing = false).use { file ->
                    write(tv.own.owntv.core.storage.SmbRecordingTarget(file, ::capacity, stored, remote.fileName))
                }
            }
        }

    /** Recordings being joined long after they ended, so that a delete can end the join and wait for it. */
    private val lateJoins = ConcurrentHashMap<Long, Job>()

    /** Joins that failed for another reason than room. Tried once more when the app has been started again. */
    private val unjoinable = Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())

    /**
     * What each recording knows beyond one connection. Kept when the system stops the work in the middle
     * of a programme, so the next run goes on exactly where this one was cut off.
     */
    private val captures = ConcurrentHashMap<Long, Capture>()

    /** The recording the running thread works for, so a request can be tied to it wherever it is made. */
    private val guards = ThreadLocal<CallGuard?>()
    private val client = client.newBuilder()
        .eventListenerFactory { call -> guards.get()?.started(call); okhttp3.EventListener.NONE }
        .build()

    @Volatile
    private var queueDirty = false

    fun markQueued() {
        queueDirty = true
    }

    /** A recording whose window is over waits to be sent. */
    @Volatile
    private var sendQueued = false

    /**
     * Take up a recording that is still on this device because its server could not take it. Its row says
     * "recording" again, as after an interruption: with its window open it goes on in the same file,
     * otherwise it is only sent. Null when there is nothing to take up, or its server is not set up any more.
     */
    suspend fun goOn(row: RecordingEntity): RecordingEntity? {
        if (!RecordingSchedule.isUnsent(row)) return null
        val remote = server.target(row.filePath) ?: return null
        if (!server.canWrite(remote)) return null
        // The archive would begin at the start again, behind what is there.
        val stopMs = if (RecordingSchedule.isCatchUp(row)) minOf(row.stopMs, clock()) else row.stopMs
        val again = row.copy(status = RecordingStatus.RECORDING, stopMs = stopMs, updatedAt = clock())
        recordingDao.update(again)
        if (RecordingRules.shouldStop(clock(), stopMs)) sendQueued = true
        return again
    }

    /** True while anything is being written — what the worker checks before it lets go. */
    val isRecording: Boolean get() = active.isNotEmpty()

    /**
     * Start everything that is due, keep it running, and return when nothing is recording and
     * nothing is due.
     *
     * Unlike the download drain this does **not** run one at a time: each due row gets its own child
     * job, and the loop then polls so a recording that becomes due while another is still running is
     * picked up without waiting for it.
     */
    suspend fun drainQueue(onProgress: (RecordingProgress) -> Unit) = coroutineScope {
        val report: (RecordingProgress) -> Unit = { activityTracker.progress(it); onProgress(it) }
        // Beside the recordings and not before them: a join or an upload takes minutes, and a programme does not wait.
        sendQueued = false
        var leftovers = launch(Dispatchers.IO) { joinLeftovers() }
        while (currentCoroutineContext().isActive) {
            queueDirty = false
            if (sendQueued && !leftovers.isActive) {
                sendQueued = false
                leftovers = launch(Dispatchers.IO) { joinLeftovers() }
            }
            val now = clock()
            val reserve = settings.recordingReserveConnection()
            // Checked once per pass, not per row: it is one system call and every row this pass gets
            // the same answer.
            val meteredRefused = connectivity.isMeteredNow() && !settings.recordingOverMobileData()
            for (row in recordingDao.dueAt(now)) {
                if (active.containsKey(row.id) || row.id in suppressed) continue
                // A blank stream URL means "somebody else is writing this file": a
                // "record what I'm watching" row, whose bytes come from the player's already-open
                // stream. Touching it would open a second connection, which is the one
                // thing that mode exists to avoid.
                if (row.streamUrl.isBlank()) continue
                // Said as a MISSED row with a reason rather than by deferring the work. A download
                // waits for Wi-Fi because the film is there tomorrow; a live programme is not.
                if (meteredRefused) {
                    refuse(row, RecordingFailure.METERED_CONNECTION)
                    continue
                }
                when (val grant = grantFor(row, reserve)) {
                    is StreamGrant.Refused -> refuse(row, RecordingRules.missedBecause(grant.reason))
                    StreamGrant.Allowed -> start(row, report)
                }
            }
            // A recording whose window has closed while its read was blocked: the pump checks the
            // clock itself, but a socket that never delivers another byte would keep the job alive
            // past its stop time. This is the backstop, and it is why the stop is reliable.
            active.forEach { (id, running) ->
                val row = recordingDao.getById(id)
                // A programme that runs over has its end moved while it is being recorded.
                if (row != null) captures[id]?.stopMs = row.stopMs
                if (row == null || RecordingRules.isOverrunning(clock(), row.stopMs)) running.job.cancel()
            }
            if (active.isEmpty() && !leftovers.isActive) {
                if (queueDirty || sendQueued) continue else return@coroutineScope
            }
            delay(POLL_MS)
        }
    }

    private fun kotlinx.coroutines.CoroutineScope.start(row: RecordingEntity, report: (RecordingProgress) -> Unit) {
        val claim = streams.claim(row.sourceId, StreamPurpose.RECORDING)
        val disconnected = Job()
        // As soon as the last connection is closed: joining and sending the file can take minutes, and the
        // playlist's connection is free for watching meanwhile.
        val letGo = {
            streams.release(claim)
            activityTracker.finished(row.id)
            disconnected.complete()
            Unit
        }
        // LAZY so the job is in the map before it can finish and try to remove itself.
        val job = launch(start = CoroutineStart.LAZY) {
            val guard = CallGuard()
            withContext(Dispatchers.IO + guards.asContextElement(guard)) {
                // A blocking read does not notice a cancel; closing its connection is what ends it. Woken
                // when the stop is asked for, not when the read has run into its timeout.
                val watcher = launch(Dispatchers.Unconfined) {
                    try { awaitCancellation() } finally { guard.cancel() }
                }
                runRecording(row.id, report, letGo)
                watcher.cancel()
            }
        }
        active[row.id] = Running(job, disconnected)
        job.invokeOnCompletion {
            letGo() // also when it was cancelled before it began
            active.remove(row.id)
        }
        job.start()
    }

    /** May this recording have one of the playlist's connections right now? */
    private suspend fun grantFor(row: RecordingEntity, reserveOneForWatching: Boolean): StreamGrant =
        connectionBudget(
            source = sourceDao.getById(row.sourceId),
            open = streams.openOn(row.sourceId),
            purpose = StreamPurpose.RECORDING,
            reserveOneForWatching = reserveOneForWatching,
        )

    /**
     * Stop the recording of [id] and wait for it to let go of the file, keeping the drain loop off it
     * until [release] is called — the same handshake pause/delete use for a download. [onDisconnected] is
     * called when its last connection is closed, which can be minutes earlier.
     */
    suspend fun stop(id: Long, onDisconnected: () -> Unit = {}) {
        suppressed.merge(id, 1, Int::plus)
        val running = active[id]
        running?.job?.cancel()
        running?.disconnected?.join()
        onDisconnected()
        running?.job?.join()
        while (lateJoins.containsKey(id)) delay(LATE_JOIN_POLL_MS) // sees the suppression within a sample
    }

    fun release(id: Long) {
        suppressed.computeIfPresent(id) { _, times -> (times - 1).takeIf { it > 0 } }
    }

    /** End a recording the system cut off and that was waiting to go on: after [stop], when nothing runs for it. */
    suspend fun finishInterrupted(row: RecordingEntity) = withContext(Dispatchers.IO) {
        val startedAt = row.startedAt ?: clock()
        val target = localTarget(row) ?: return@withContext finish(row, 0, RecordingFailure.FOLDER_UNAVAILABLE, startedAt)
        conclude(row, target, RecordingFailure.NONE, startedAt)
    }

    /**
     * Delete what [recording] left beside its own file: temp files of picture and sound, and further files
     * that never became an entry of their own. For deleting a recording: after [stop], before the row goes
     * and before [release]. The recording's own file is the caller's, unless it has another name by now than
     * the row says.
     */
    suspend fun deleteLeftovers(recording: RecordingEntity) = withContext(Dispatchers.IO) {
        captures.remove(recording.id)
        checkpoint(recording).delete()
        val target = localTarget(recording)
        join.delete(recording.id, target)
        if (target == null) return@withContext
        RecordingParts(context, target).others().forEach { part ->
            if (recordingDao.forFile(part.stored) == null) part.delete()
        }
        if (target is MediaTarget.Document && target.stored != recording.filePath) target.delete()
    }

    /**
     * One recording, from its first byte to its last.
     *
     * The attempt loop runs until the window closes rather than for a fixed number of tries: a
     * two-hour recording may legitimately reconnect a dozen times, and a channel that is briefly down
     * at 20:00 should still record the rest of the programme.
     */
    internal fun stage(remote: tv.own.owntv.core.download.ServerDownloadTarget): MediaTarget.Path =
        MediaTarget.Path(File(context.noBackupFilesDir, remote.id.toString() + ".ts"))

    private suspend fun localTarget(row: RecordingEntity): MediaTarget? =
        server.target(row.filePath)?.let(::stage)?.let { staged ->
            // Fragmented MP4 was renamed as soon as it was recognised; the row only knows the server's name.
            val mp4 = File(staged.file.parentFile, RecordingRules.muxedNameOf(staged.file.name))
            if (staged.file.exists() || !mp4.exists()) staged else MediaTarget.Path(mp4)
        } ?: MediaTarget.of(context, row.filePath)?.let { target ->
            // The app died between renaming the file and writing that down; see [conclude].
            if (row.status != RecordingStatus.RECORDING) return target
            RecordingParts(context, target).renamed(row.bytes)?.takeIf { recordingDao.forFile(it.stored) == null } ?: target
        }

    private suspend fun runRecording(id: Long, onProgress: (RecordingProgress) -> Unit, letGo: () -> Unit) {
        var row = recordingDao.getById(id) ?: return
        val startedAt = clock()
        val target = localTarget(row)?.let { RecordingParts(context, it).thereAgain() }
            ?: return finish(row, 0, RecordingFailure.FOLDER_UNAVAILABLE, startedAt)
        val remote = server.target(row.filePath)
        val refusal = when {
            remote != null -> RecordingFailure.SERVER_UNAVAILABLE.takeUnless { server.canWrite(remote) }
            canRecordInto(target) -> null
            else -> if (target.ensureWritable()) RecordingFailure.NO_SPACE else RecordingFailure.FOLDER_UNAVAILABLE
        }
        if (refusal != null) {
            android.util.Log.w(TAG, "recording target unavailable id=$id reason=$refusal")
            letGo()
            conclude(row, target, refusal, startedAt)
            return
        }
        // Only a recording that was cut off goes on from memory; a retry of a finished one starts afresh.
        if (row.status != RecordingStatus.RECORDING) {
            captures.remove(id)
            checkpoint(row).delete()
        }
        val capture = captures.getOrPut(id) {
            Capture(RecordingOutput(target, RecordingParts(context, target), fileLimitOf(target)), row.stopMs).also {
                if (row.status == RecordingStatus.RECORDING && RecordingSchedule.isCatchUp(row) &&
                    (it.bytes > 0 || join.hasFiles(id, target) || keptOnShare(row, target))
                ) it.restore(checkpoint(row))
            }
        }
        recordingDao.updateProgress(
            id = id,
            status = RecordingStatus.RECORDING,
            failure = RecordingFailure.NONE,
            bytes = maxOf(row.bytes, capture.bytes),
            filePath = row.filePath ?: target.stored,
            startedAt = startedAt,
            endedAt = null,
            timestamp = clock(),
        )

        var failure = RecordingFailure.NONE
        var archiveRetries = -1
        var attempt = 0
        try {
            while (currentCoroutineContext().isActive && !RecordingRules.shouldStop(clock(), capture.stopMs)) {
                attempt++
                val attemptStart = clock()
                row = recordingDao.getById(id) ?: row
                capture.stopMs = row.stopMs
                var reason = try {
                    attemptRecord(row, capture, onProgress)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A stop closes the connection under the read: that is the end asked for, not a drop.
                    currentCoroutineContext().ensureActive()
                    android.util.Log.w(TAG, "recording attempt $attempt failed id=$id: ${e.javaClass.simpleName}" +
                        if (e is HlsDropped || e is HlsUnsupported) " (${e.message})" else "")
                    failureOf(e)
                }
                if (reason == RecordingFailure.STREAM_UNAVAILABLE && channelOf(row) == null) {
                    reason = RecordingFailure.CHANNEL_GONE
                }
                if (RecordingRules.isFinal(reason)) {
                    failure = reason
                    break
                }
                // The end was moved while this attempt still went by the old one.
                if (reason == RecordingFailure.NONE && RecordingRules.shouldStop(clock(), row.stopMs) &&
                    !RecordingRules.shouldStop(clock(), capture.stopMs)
                ) continue
                val saved = capture.ts.savedMs ?: capture.mediaMs ?: 0L.takeIf { capture.bytes == 0L }
                if (reason == RecordingFailure.NONE && RecordingSchedule.isCatchUp(row) && saved != null &&
                    archiveShort(row.programmeStopMs - row.programmeStartMs, saved)
                ) {
                    reason = RecordingFailure.NETWORK
                    if (archiveRetries < 0) archiveRetries = 0
                }
                failure = if (archiveRetries >= 0 && reason != RecordingFailure.NONE) RecordingFailure.NETWORK else reason
                if (archiveRetries >= 0) {
                    if (archiveRetries >= 3 || saved == null) break
                    archiveRetries++
                }
                // NONE means the attempt ended of its own accord rather than by failing: the window
                // closed, the playlist said `#EXT-X-ENDLIST`, or an archive stream served the whole
                // programme. None of those is worth reconnecting for.
                if (reason == RecordingFailure.NONE) break
                android.util.Log.i(TAG, "recording attempt $attempt ended early id=$id: $reason")
                if (reason == RecordingFailure.NO_CONNECTION) {
                    // The playlist did not state its limit: note it as playback does, then the preview lets go.
                    channelOf(row)?.streamUrl?.let(LiveSessionLimit::singleSession)
                    streams.recordingRefused(row.sourceId)
                }
                if (RecordingRules.shouldStop(clock(), capture.stopMs)) break
                // Earned back by a long run of good recording: hours later, the next drop is as brief as the first.
                if (RecordingRules.wasHealthy(clock() - attemptStart)) attempt = 1
                delay(RecordingRules.retryDelayMs(attempt))
            }
        } finally {
            // Also the path a cancellation takes: a recording stopped by hand, or by the drain loop's
            // overrun backstop, still has its bytes written down and its file kept.
            letGo()
            val cutOff = !currentCoroutineContext().isActive
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                if (cutOff && RecordingRules.staysOpen(id in suppressed, clock(), capture.stopMs) &&
                    recordingDao.getById(id) != null
                ) {
                    android.util.Log.i(TAG, "recording interrupted by the system, stays open id=$id")
                    if (RecordingSchedule.isCatchUp(row)) capture.save(checkpoint(row))
                    writeProgress(row, maxOf(row.bytes, capture.bytes), pathOf(row, capture.output))
                } else {
                    conclude(row, capture.output.first, failure, startedAt)
                }
            }
        }
    }

    /** What an exception out of an attempt says about the recording. */
    private fun failureOf(e: Exception): RecordingFailure = when (e) {
        is DownloadServer.Failure ->
            if (e.reason == DownloadReason.NO_SPACE) RecordingFailure.NO_SPACE else RecordingFailure.SERVER_UNAVAILABLE
        is WriteFailure -> when (DownloadReasons.ofError(e)) {
            DownloadReason.NO_SPACE -> RecordingFailure.NO_SPACE
            DownloadReason.FILE_TOO_LARGE -> RecordingFailure.NETWORK // goes on in the next file
            else -> RecordingFailure.FOLDER_UNAVAILABLE
        }
        is HlsDropped ->
            if (e.httpCode == RecordingRules.SESSION_LIMIT_CODE) RecordingFailure.NO_CONNECTION else RecordingFailure.STREAM_UNAVAILABLE
        is HlsUnsupported -> when (e.reason) {
            HlsUnsupported.Reason.ENCRYPTED -> RecordingFailure.ENCRYPTED
            HlsUnsupported.Reason.PROTECTED -> RecordingFailure.DRM_PROTECTED
            HlsUnsupported.Reason.SOUND -> RecordingFailure.SEPARATE_SOUND
            HlsUnsupported.Reason.FORMAT -> RecordingFailure.STREAM_UNAVAILABLE
        }
        else -> RecordingFailure.NETWORK
    }

    /** The channel [row] records, as the playlist has it today; null when it is no longer there. */
    private suspend fun channelOf(row: RecordingEntity) =
        channelDao.getById(row.channelId)?.takeIf { it.sourceId == row.sourceId }

    /**
     * End a recording however it ended: put separate halves together, before the size is read, and write
     * the row down. The halves are found by their names, so those of a run whose process died are included.
     *
     * [late] is a recording that ended some time ago and still had halves to join. Its row is only touched
     * when something came of it.
     */
    private suspend fun conclude(
        row: RecordingEntity, target: MediaTarget, failure: RecordingFailure, startedAt: Long, late: Boolean = false,
    ) {
        checkpoint(row).delete()
        val capture = captures.remove(row.id)
        val remote = server.target(row.filePath)
        val halves = join.hasFiles(row.id, target)
        val direct = capture?.direct ?: keptOnShare(row, target)
        val joined = if (halves) join.join(row.id, target) { mayJoin(row.id) } else null
        if (joined?.outcome == RecordingJoin.Outcome.FAILED) unjoinable += row.id
        if (late && joined != null) {
            if (joined.outcome == RecordingJoin.Outcome.STOPPED) return
            if (joined.made == 0 && row.status != RecordingStatus.RECORDING) {
                // One half and never the other: looking again gives the same answer.
                if (joined.outcome == RecordingJoin.Outcome.DONE) unjoinable += row.id
                return
            }
        }
        val reason = when {
            joined == null -> failure
            joined.outcome == RecordingJoin.Outcome.NO_SPACE -> RecordingFailure.NO_SPACE
            joined.outcome == RecordingJoin.Outcome.FAILED && failure == RecordingFailure.NONE -> RecordingFailure.UNKNOWN
            // One half and never the other.
            joined.outcome == RecordingJoin.Outcome.DONE && joined.first == null -> RecordingFailure.SEPARATE_SOUND
            else -> failure
        }
        var finished = joined?.first ?: target
        if (joined?.firstMade == true && finished is MediaTarget.Document) {
            // Its size first: that is how [localTarget] knows it again if the app dies before the new name is written down.
            writeProgress(row, finished.length(), finished.stored, endedAt = row.endedAt)
            finished = RecordingParts(context, finished).asMp4(finished)
        }
        // Written straight onto a share there is nothing here to measure; the row was kept up to date.
        val bytes = if (direct) maxOf(capture?.bytes ?: 0L, recordingDao.getById(row.id)?.bytes ?: row.bytes) else finished.length()
        finish(
            row, bytes, reason, row.startedAt ?: startedAt, finished.stored, direct,
            endedAt = if (late) endOf(row) else clock(),
            // Sent one by one, the files of a server recording could not be numbered together later.
            withParts = remote == null || joined == null || joined.outcome == RecordingJoin.Outcome.DONE,
        )
    }

    /**
     * Whether what [row] has recorded lies on its share already. Asked when nothing of the run that wrote it is
     * remembered: a stream that has to be a local file first is one, even when the share could be written to.
     */
    internal suspend fun keptOnShare(row: RecordingEntity, target: MediaTarget): Boolean {
        val remote = server.target(row.filePath) ?: return false
        return row.bytes > 0 && target.length() == 0L && !join.hasFiles(row.id, target) &&
            runCatching { server.directStorage(remote) != null }.getOrDefault(false)
    }

    /** When a recording that is over ended: as written down, or with its window when the app died in it. */
    private fun endOf(row: RecordingEntity): Long = row.endedAt ?: minOf(clock(), row.stopMs)

    /** A late join steps aside when its recording is deleted or the work is ended. One at the end of a recording is finished. */
    private fun mayJoin(id: Long): Boolean = lateJoins[id]?.let { it.isActive && id !in suppressed } ?: true

    /** How large one file may get where [target] is, null when nothing says so. */
    private fun fileLimitOf(target: MediaTarget): Long? {
        val path = when (target) {
            is MediaTarget.Path -> target.file.absolutePath
            is MediaTarget.Document -> "/storage/" + android.provider.DocumentsContract.getDocumentId(target.uri).substringBefore(':')
            else -> return null
        }
        return runCatching { RecordingRules.fileLimitFor(path, File("/proc/mounts").readText()) }.getOrNull()
    }

    /**
     * One connection's worth of recording. Returns [RecordingFailure.NONE] when it ended because the
     * window closed, or the reason it ended early — the caller decides whether to reconnect.
     */
    private suspend fun attemptRecord(
        row: RecordingEntity,
        capture: Capture,
        onProgress: (RecordingProgress) -> Unit,
    ): RecordingFailure {
        // Read from the channel rather than the recording row so it follows a re-sync: a password or a
        // token in the link may have changed since the recording was scheduled.
        val channel = channelOf(row)
        // A channel whose playlist declares a licence can never be written down: the CDM
        // decrypts only into a secure decoder for immediate display, so there is no point at which
        // these bytes exist in the clear for us to keep. Refused BEFORE the request, so it costs no
        // connection at all — unlike the HLS `#EXT-X-KEY` refusal, which can only be found by asking.
        if (channel?.drmConfig != null) {
            android.util.Log.w(TAG, "recording refused, DRM-protected channel id=${row.id}")
            return RecordingFailure.DRM_PROTECTED
        }
        val (address, agent, headers) = resolveTarget(row, channel)
        // An archive always begins at the start of the programme, so a connection that broke is taken up with
        // an address that starts later. Somewhat before the last picture: what is there twice is left out.
        val later = if (RecordingSchedule.isCatchUp(row) && !capture.wholeArchive) {
            capture.ts.savedMs?.let { CatchupUrl.startingLater(address, it - ARCHIVE_OVERLAP_MS) }
        } else null
        val url = later?.first ?: address

        // A playlist's own answer is closed before its segments are fetched: held open for the whole
        // recording, it can be the account's only connection.
        val follow: suspend () -> RecordingFailure = client.newCall(request(url, agent, headers)).execute().use { response ->
            if (!response.isSuccessful) {
                return if (response.code == RecordingRules.SESSION_LIMIT_CODE) {
                    // The provider itself says the account is already streaming. The budget thought
                    // there was room — a stale or absent maxConnections — so this is the backstop,
                    // and it is a refusal rather than a fault.
                    RecordingFailure.NO_CONNECTION
                } else {
                    if (later != null) capture.wholeArchive = true
                    RecordingFailure.STREAM_UNAVAILABLE
                }
            }
            // An HLS channel is a list of segments, not a body of video. Peek at enough of it to tell
            // — the content type is unreliable and the `.m3u8` in the URL disappears behind a
            // redirect, but the first line of the body never lies.
            val peek = response.peekBody(PLAYLIST_PEEK_BYTES).string()
            val contentType = response.header("Content-Type")
            // The playlist's *final* URL, so relative segment URIs resolve against wherever the
            // redirects actually landed rather than where we asked.
            val finalUrl = response.request.url.toString()
            when {
                HlsMediaPlaylist.looksLikePlaylist(contentType, peek) -> {
                    val text = response.wholeBody(MAX_PLAYLIST_BYTES, "playlist").toString(Charsets.UTF_8)
                    ({ recordHls(row, capture, finalUrl, text, agent, headers, onProgress) })
                }
                // A DASH manifest is a document too, and a few kilobytes of it. Before this existed it
                // fell through to the byte pump below, which wrote the XML into the recording, read
                // end-of-body, reported NETWORK, reconnected and appended the same XML again for the
                // whole window — a file of concatenated manifests and a reconnect storm to produce it.
                DashManifest.looksLikeDashManifest(contentType, peek) -> {
                    val manifest = response.wholeBody(MAX_PLAYLIST_BYTES, "DASH manifest").toString(Charsets.UTF_8)
                    ({
                        capture.writesDirectly(false)
                        recordDash(row, capture, finalUrl, manifest, response.headers, agent, headers, onProgress)
                    })
                }
                // "Too many users" and the like, sent as if it were the channel.
                RecordingRules.looksLikePage(peek) -> {
                    if (later != null) capture.wholeArchive = true
                    return RecordingFailure.STREAM_UNAVAILABLE
                }
                else -> return withStreamOutput(row, capture) { output ->
                    recordTransport(row, capture, output, response.body, later?.second ?: 0L, onProgress)
                }
            }
        }
        return follow()
    }

    /** A stream that can be appended to goes straight onto a share that takes it, into the local file otherwise. */
    private suspend fun withStreamOutput(
        row: RecordingEntity, capture: Capture, write: suspend (RecordingOutput) -> RecordingFailure,
    ): RecordingFailure {
        val remote = server.target(row.filePath)
        val storage = remote?.let { server.directStorage(it) }
        capture.writesDirectly(storage != null)
        if (remote == null || storage == null) return write(capture.output)
        return share(storage, remote, requireNotNull(row.filePath)) { file ->
            try {
                write(RecordingOutput(file, parts = null).also { capture.directOutput = it })
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: WriteFailure) {
                throw e.cause // the share's own error, for [SmbStorage.connected] to judge
            } catch (e: Exception) {
                // The channel's: passed on as an exception it would be blamed on the server.
                currentCoroutineContext().ensureActive()
                failureOf(e)
            }
        }
    }

    private suspend fun recordTransport(
        row: RecordingEntity,
        capture: Capture,
        output: RecordingOutput,
        body: okhttp3.ResponseBody,
        laterMs: Long,
        onProgress: (RecordingProgress) -> Unit,
    ): RecordingFailure {
        val catchUp = RecordingSchedule.isCatchUp(row)
        val recorder = TsRecorder(capture.ts, output, clock, archiveLaterMs = laterMs.takeIf { catchUp })
        var empty = true
        body.byteStream().use { input ->
            try {
                var checkpointMs = capture.ts.savedMs ?: 0L
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    mayGoOn(row, capture, output)?.let { return it }
                    val read = input.read(buffer)
                    if (read < 0) {
                        // The outer loop checks how much of the archive actually arrived.
                        if (empty && laterMs > 0) capture.wholeArchive = true
                        return if (catchUp) RecordingFailure.NONE else RecordingFailure.NETWORK
                    }
                    empty = false
                    recorder.feed(buffer, read)
                    // A fast archive can deliver minutes between two progress reports.
                    if (catchUp) capture.ts.savedMs?.let { saved ->
                        if (saved - checkpointMs >= 5_000) {
                            capture.save(checkpoint(row))
                            checkpointMs = saved
                        }
                    }
                    report(row, output.totalBytes, pathOf(row, capture.output), onProgress)
                }
            } finally {
                output.close()
            }
        }
    }

    /** Null while the recording may go on, the reason it ends otherwise. */
    private fun mayGoOn(row: RecordingEntity, capture: Capture, output: RecordingOutput): RecordingFailure? = when {
        RecordingRules.shouldStop(clock(), capture.stopMs) -> RecordingFailure.NONE
        !RecordingRules.hasSpace(minOf(output.usableSpace(), capture.pair?.usableSpace() ?: Long.MAX_VALUE)) -> {
            android.util.Log.w(TAG, "recording stopped, disk reserve reached id=${row.id}")
            RecordingFailure.NO_SPACE
        }
        else -> null
    }

    /**
     * Record an HLS channel until the window closes or the list says it has ended. [HlsSource] does the
     * reading; this decides where it is written:
     *  - MPEG-TS segments, separate sound joined in, one behind the other into the `.ts`;
     *  - fragmented MP4 behind its init segment, into an `.mp4`;
     *  - fragmented MP4 with separate sound into two temp files, muxed at the end ([HlsPair]).
     *
     * Only MPEG-TS goes straight onto a share: the other two need a file that can be renamed or put
     * together afterwards, so they are kept here and sent when the recording is over.
     */
    private suspend fun recordHls(
        row: RecordingEntity,
        capture: Capture,
        playlistUrl: String,
        text: String,
        userAgent: String,
        headers: Map<String, String>,
        onProgress: (RecordingProgress) -> Unit,
    ): RecordingFailure {
        val language = settings.preferredAudioLang.first()
        val source = HlsSource(
            call = { client.newCall(request(it, userAgent, headers)).execute() },
            position = capture.hls,
            choose = { master, previous -> HlsMaster.chooseForRecording(master, language, previous) },
            edgeOnly = false,
            archive = RecordingSchedule.isCatchUp(row),
            soundFile = true,
            clock = clock,
            log = { android.util.Log.i(TAG, "recording id=${row.id}: $it") },
        )
        source.open(playlistUrl, text)
        if (!source.fragmented) {
            return withStreamOutput(row, capture) { output ->
                RecorderSink(row, capture, output, onProgress).also { source.run(it) }.outcome
            }
        }
        capture.writesDirectly(false)
        if (source.separateSound) usePair(row, capture)
        return RecorderSink(row, capture, capture.output, onProgress).also { source.run(it) }.outcome
    }

    /** Picture and sound go into a file each, joined at the end. */
    private fun usePair(row: RecordingEntity, capture: Capture) {
        val target = capture.output.first
        if (capture.pair == null) capture.pair = HlsPair({ join.temp(row.id, target, it) }, limitBytes = fileLimitOf(target))
    }

    /** Where [HlsSource] and [DashSource] write a recording. */
    private inner class RecorderSink(
        private val row: RecordingEntity,
        private val capture: Capture,
        private val output: RecordingOutput,
        private val onProgress: (RecordingProgress) -> Unit,
    ) : HlsSink {
        /** Why the recording ended when it was not the playlist that did. */
        var outcome = RecordingFailure.NONE
            private set

        override suspend fun proceed(): Boolean {
            mayGoOn(row, capture, output)?.let { outcome = it; return false }
            report(row, capture.pair?.bytes ?: output.totalBytes, pathOf(row, capture.output), onProgress)
            return true
        }

        override fun header(track: HlsTrack, init: ByteArray) =
            capture.pair?.header(track.ordinal, init) ?: output.beginFragments(init)

        override fun resumes(track: HlsTrack) = capture.pair?.resumes(track.ordinal) ?: output.canResume

        override fun begin(track: HlsTrack, segment: HlsMediaPlaylist.Segment, resumed: Boolean) {
            val pair = capture.pair
            if (pair != null) return pair.begin(track.ordinal, resumed)
            if (segment.map == null) output.beginStream()
            output.beginSegment(resumed)
        }

        override fun write(track: HlsTrack, bytes: ByteArray, offset: Int, length: Int) =
            capture.pair?.write(track.ordinal, bytes, offset, length) ?: output.write(bytes, offset, length)

        override fun end(track: HlsTrack, segment: HlsMediaPlaylist.Segment, complete: Boolean) {
            capture.pair?.close() ?: output.endSegment(complete)
            if (complete && RecordingSchedule.isCatchUp(row)) {
                if (track == HlsTrack.MAIN) {
                    capture.mediaMs = (capture.mediaMs ?: 0L) + (segment.durationSecs * 1000).toLong()
                }
                capture.save(checkpoint(row), track, segment.sequence)
            }
        }

        override fun finished() = output.close()
    }

    /**
     * Record a DASH channel until the window closes or the manifest ends. [DashSource] does the reading; it is
     * written as fragmented MP4 HLS is: into an `.mp4` when picture and sound come together, into two temp
     * files joined at the end when they do not.
     */
    private suspend fun recordDash(
        row: RecordingEntity,
        capture: Capture,
        manifestUrl: String,
        text: String,
        answered: okhttp3.Headers,
        userAgent: String,
        headers: Map<String, String>,
        onProgress: (RecordingProgress) -> Unit,
    ): RecordingFailure {
        capture.isDash = true
        val source = DashSource(
            call = { client.newCall(request(it, userAgent, headers)).execute() },
            position = capture.dash,
            time = DashClock(clock, newCall = client::newCall, userAgent = userAgent),
            edgeOnly = false,
            clock = clock,
            log = { android.util.Log.i(TAG, "recording id=${row.id}: $it") },
        )
        source.open(manifestUrl, text, answered)
        if (source.separateSound) usePair(row, capture)
        return RecorderSink(row, capture, capture.output, onProgress).also { source.run(it) }.outcome
    }

    /**
     * Any recording the process died in the middle of, and whose programme is over since, is written down
     * exactly as one whose connection dropped: what it captured is kept, and published to its server when it
     * has one. Left alone, a device recording claimed to be recording for ever, and a server recording's
     * capture stayed a hidden partial file nobody could open or play.
     *
     * One whose window is still open is left alone: it goes on, in further files where it has to.
     */
    private suspend fun recoverInterrupted() {
        val worker = requireNotNull(currentCoroutineContext()[Job])
        for (id in recordingDao.running().map { it.id }) {
            if (active.containsKey(id) || id in suppressed) continue
            lateJoins[id] = worker
            try {
                if (id in suppressed) continue
                // Read again: sending the one before can have taken minutes.
                val row = recordingDao.getById(id)?.takeIf { it.status == RecordingStatus.RECORDING } ?: continue
                if (!RecordingRules.shouldStop(clock(), row.stopMs)) continue
                val target = localTarget(row) ?: continue
                if (join.hasFiles(row.id, target)) continue // [joinLeftovers]
                val direct = keptOnShare(row, target)
                // One taken up again by [goOn] still has its reason, and was not cut short.
                val reason = if (row.failure == RecordingFailure.NONE) RecordingFailure.NETWORK else RecordingFailure.NONE
                finish(row, maxOf(row.bytes, target.length()), reason, row.startedAt ?: clock(), target.stored, direct, endedAt = endOf(row))
            } finally {
                lateJoins.remove(id)
            }
        }
    }

    /**
     * Join what is still in two halves: the process died before the join, there was no room for it, or it
     * failed. Found by the files and not by what the rows say, because a recording whose join failed has long
     * ended. Files without a recording here are deleted once nobody has touched them for a week: a drive can come
     * from another device, whose recording they may still belong to.
     */
    private suspend fun joinLeftovers() {
        try {
            recoverInterrupted()
            deleteUnreachable()
            for (folder in recordingFolders()) for (id in join.idsIn(folder)) {
                currentCoroutineContext().ensureActive()
                if (active.containsKey(id) || id in suppressed || id in unjoinable) continue
                val row = recordingDao.getById(id)
                val target = row?.let { localTarget(it) }
                if (row?.status == RecordingStatus.SCHEDULED) continue // not begun yet
                // The same number in another folder is another device's.
                if (row == null || target == null || !join.liesIn(folder, target)) {
                    if (join.lastTouched(folder, id) in 1..clock() - ORPHAN_AFTER_MS) {
                        android.util.Log.i(TAG, "deleting temp files without a recording id=$id")
                        join.deleteIn(folder, id)
                    }
                    continue
                }
                // About to go on.
                if (row.status == RecordingStatus.RECORDING && !RecordingRules.shouldStop(clock(), row.stopMs)) continue
                lateJoins[id] = requireNotNull(currentCoroutineContext()[Job])
                try {
                    if (id in suppressed) continue
                    android.util.Log.i(TAG, "joining what was left of recording id=$id")
                    conclude(row, target, RecordingFailure.NONE, row.startedAt ?: clock(), late = true)
                } finally {
                    lateJoins.remove(id)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Tried again with the next run; it must not end the recordings beside it.
            android.util.Log.w(TAG, "joining leftovers failed: ${e.javaClass.simpleName}")
        }
    }

    /** Files that waited here for a server and that no recording names any more: nobody can open, send or delete them. */
    private suspend fun deleteUnreachable() {
        val old = context.noBackupFilesDir.listFiles().orEmpty().filter {
            it.extension in STAGED_EXTENSIONS && it.lastModified() in 1..clock() - ORPHAN_AFTER_MS
        }.mapNotNull { file -> STAGED_ID.find(file.name)?.let { file to it.value } }
        if (old.isEmpty()) return
        val named = recordingDao.filePaths()
        old.filter { (_, id) -> named.none { id in it } }.forEach { (file, _) -> file.delete() }
    }

    /** Wherever temp files can be: beside every recording there is, where new ones go, and in the app's own folders. */
    private suspend fun recordingFolders(): Set<File> {
        val beside = recordingDao.filePaths().mapNotNull { (MediaTarget.of(context, it) as? MediaTarget.Path)?.file?.parentFile }
        val root = (MediaRoot.of(context, settings.downloadRoot.first()) as? MediaRoot.Path)?.let { File(it.dir, MediaFolders.TV) }
        return (beside + listOfNotNull(root, context.cacheDir, context.noBackupFilesDir)).toSet()
    }

    /** One request, carrying the channel's own headers and the User-Agent that goes with them. */
    private fun request(url: String, userAgent: String, headers: Map<String, String>): Request {
        val builder = Request.Builder().url(url).header("User-Agent", userAgent)
        headers.forEach { (name, value) -> if (!name.equals("User-Agent", true)) builder.header(name, value) }
        return builder.build()
    }

    /** Write the byte count down and tell the pill, at most twice a second. */
    private suspend fun report(row: RecordingEntity, bytes: Long, path: String, onProgress: (RecordingProgress) -> Unit) {
        val now = clock()
        if (now - lastReportAt < PROGRESS_INTERVAL_MS) return
        lastReportAt = now
        if (RecordingSchedule.isCatchUp(row)) {
            captures[row.id]?.takeIf { it.ts.savedMs != null }?.save(checkpoint(row))
        }
        writeProgress(row, bytes, path)
        onProgress(RecordingProgress(row.id, row.title, row.channelName, bytes, row.stopMs))
    }

    private suspend fun writeProgress(row: RecordingEntity, bytes: Long, path: String, endedAt: Long? = null) = recordingDao.updateProgress(
        id = row.id,
        status = RecordingStatus.RECORDING,
        failure = RecordingFailure.NONE,
        bytes = bytes,
        filePath = path,
        startedAt = row.startedAt ?: clock(),
        endedAt = endedAt,
        timestamp = clock(),
    )

    /** What the row points at: its place on the server, or the first file, whose name can change on the way. */
    private fun pathOf(row: RecordingEntity, output: RecordingOutput): String =
        row.filePath?.takeIf { server.target(it) != null } ?: output.first.stored

    @Volatile
    private var lastReportAt = 0L

    /**
     * Write down how it ended. Uses `updateProgress` and never `upsert`: the table's unique index on
     * `(profileId, channelId, programmeStartMs)` would make a REPLACE delete this row and insert a
     * new one with a different id, orphaning anything still holding the old one.
     */
    private suspend fun finish(
        row: RecordingEntity,
        bytes: Long,
        failure: RecordingFailure,
        startedAt: Long,
        /** Where the file actually is: one with MP4 in it has moved from `.ts` to `.mp4`. */
        filePath: String? = null,
        direct: Boolean = false,
        endedAt: Long = clock(),
        /** Whether the recording's further files become entries of their own now. */
        withParts: Boolean = true,
    ) {
        val remote = server.target(row.filePath)
        var finalBytes = bytes
        var destination = filePath ?: row.filePath
        var (status, reason) = RecordingRules.outcomeOf(bytes, failure)
        var notSent = false
        if (remote != null) {
            destination = row.filePath
            val file = (MediaTarget.of(context, filePath) as? MediaTarget.Path)?.file
            // The same rule as a device recording: an attempt that dropped and reconnected earlier
            // still leaves a recording worth keeping. Publishing refuses a file too small to play.
            // Room that ran out here says nothing about the server. Only while files still wait to be joined
            // does nothing go there yet ([withParts]).
            val keep = failure != RecordingFailure.ENCRYPTED && failure != RecordingFailure.DRM_PROTECTED &&
                withParts
            if (keep && file != null) {
                for (attempt in 0..2) {
                    try {
                        if (direct) {
                            val result = server.publishDirect(remote)
                            destination = result.first
                            finalBytes = result.second
                            status = RecordingStatus.COMPLETED
                            reason = if (failure == RecordingFailure.NO_SPACE) failure else RecordingFailure.NONE
                        } else if (status == RecordingStatus.COMPLETED) {
                            destination = server.publishRecording(remote, file)
                        }
                        break
                    } catch (e: java.io.IOException) {
                        android.util.Log.w(TAG, "publish to server failed id=${row.id} attempt=$attempt: " +
                            if (e is DownloadServer.Failure) "${e.reason} ${e.status}" else e.javaClass.simpleName)
                        if (e is DownloadServer.Failure && e.reason == DownloadReason.NO_SPACE) {
                            reason = RecordingFailure.NO_SPACE
                            notSent = false
                            break
                        }
                        notSent = status == RecordingStatus.COMPLETED
                        if (attempt < 2) delay(1000L shl attempt)
                    }
                }
            }
            if (destination == row.filePath) {
                status = RecordingStatus.FAILED
                // A recording that is all here and could not be sent is the server's fault, whatever the
                // channel did before.
                if (notSent) {
                    reason = RecordingFailure.SERVER_UNAVAILABLE
                } else if (reason != RecordingFailure.NO_SPACE) {
                    reason = failure.takeUnless { it == RecordingFailure.NONE } ?: RecordingFailure.NETWORK
                }
            }
        }
        // Keep playable bytes, but show why the archive is incomplete even after publication.
        if (status == RecordingStatus.COMPLETED && RecordingSchedule.isCatchUp(row) &&
            failure == RecordingFailure.NETWORK
        ) reason = failure
        recordingDao.updateProgress(
            id = row.id,
            status = status,
            failure = reason,
            bytes = finalBytes,
            filePath = destination,
            startedAt = row.startedAt ?: startedAt,
            endedAt = endedAt,
            timestamp = clock(),
        )
        if (!withParts) return
        if (remote != null && status == RecordingStatus.COMPLETED) MediaTarget.of(context, filePath)?.delete()
        val local = MediaTarget.of(context, filePath) ?: return
        val others = RecordingParts(context, local).others()
        // Gone with its profile or deleted meanwhile: nothing more is listed.
        if (others.isEmpty() || recordingDao.getById(row.id) == null) return
        others.forEachIndexed { index, part -> finishPart(row, remote, part, index + 2, startedAt, endedAt) }
    }

    /**
     * A recording's second or later file becomes an entry of its own beside the first, `Title (2)`, so it
     * can be played, exported and deleted like any other. It is a millisecond later than the one before:
     * the list keeps them together, and the table allows one entry per channel and start.
     */
    private suspend fun finishPart(
        row: RecordingEntity, remote: tv.own.owntv.core.download.ServerDownloadTarget?, part: MediaTarget, number: Int, startedAt: Long, endedAt: Long,
    ) {
        if (part.length() < RecordingRules.MIN_PLAYABLE_BYTES) {
            part.delete()
            return
        }
        var file = part
        var stored = part.stored
        if (remote != null && part is MediaTarget.Path) {
            val extension = part.file.extension
            val own = remote.copy(id = java.util.UUID.randomUUID(), fileName = RecordingRules.partName(remote.fileName, number, extension))
            val staged = File(part.file.parentFile, own.id.toString() + "." + extension)
            if (part.file.renameTo(staged)) {
                file = MediaTarget.Path(staged)
                stored = server.store(own)
            }
        }
        // Written down as failed until it is where it belongs: [finish] says otherwise in a moment.
        val listed = recordingDao.forFile(stored)
        if (listed?.status == RecordingStatus.COMPLETED) return
        val entry = listed ?: row.copy(
            id = 0,
            title = "${row.title} ($number)",
            programmeStartMs = row.programmeStartMs + number - 1,
            startMs = row.startMs + number - 1,
            status = RecordingStatus.FAILED,
            failure = RecordingFailure.SERVER_UNAVAILABLE,
            filePath = stored,
            startedAt = startedAt,
            endedAt = endedAt,
            ruleId = null,
        ).let { it.copy(id = recordingDao.upsert(it)) }
        android.util.Log.i(TAG, "recording id=${row.id} file $number becomes id=${entry.id}")
        finish(entry, file.length(), RecordingFailure.NONE, startedAt, file.stored, endedAt = endedAt)
    }

    /**
     * A recording that may not (go on to) use a connection. One that already has something in its file, cut
     * off earlier and now not allowed to continue, is finished with what it has.
     */
    private suspend fun refuse(row: RecordingEntity, failure: RecordingFailure) {
        val target = localTarget(row)
        val begun = row.status == RecordingStatus.RECORDING && target != null && withContext(Dispatchers.IO) {
            row.bytes > 0 || target.length() > 0 || join.hasFiles(row.id, target)
        }
        if (!begun) return markMissed(row, failure)
        withContext(Dispatchers.IO) { conclude(row, requireNotNull(target), failure, row.startedAt ?: clock()) }
    }

    /** Nothing was written and nothing will be: the programme is gone and the row says why. */
    private suspend fun markMissed(row: RecordingEntity, failure: RecordingFailure) {
        android.util.Log.i(TAG, "recording missed id=${row.id} reason=$failure")
        recordingDao.updateProgress(
            id = row.id,
            status = RecordingStatus.MISSED,
            failure = failure,
            bytes = 0,
            filePath = null,
            startedAt = null,
            endedAt = clock(),
            timestamp = clock(),
        )
    }

    private data class Link(val url: String, val userAgent: String, val headers: Map<String, String>)

    /**
     * Where and how this attempt should ask, resolved **fresh every time**: a Stalker portal mints a
     * single-use link that dies long before a two-hour recording does. The headers and the User-Agent are
     * the ones playback would send, the learned one included, so a channel that plays also records.
     *
     * [channel] is null when it has left the playlist; the link stored with the recording is then tried.
     * An archive recording always uses its stored link: that one names the programme, not the channel.
     */
    private suspend fun resolveTarget(
        row: RecordingEntity, channel: tv.own.owntv.core.database.entity.ChannelEntity?,
    ): Link {
        val source = sourceDao.getById(row.sourceId)
        val headers = StreamHeaders.decode(
            SourceOverrides.headersWithReferer(if (channel != null) channel.httpHeaders else row.httpHeaders, source),
        )
        val stated = StreamHeaders.userAgentOf(headers) ?: source?.userAgent?.takeIf { it.isNotBlank() }
        val link = channel?.streamUrl?.takeIf { it.isNotBlank() && !RecordingSchedule.isCatchUp(row) } ?: row.streamUrl
        if (source != null && streamUrlResolver.needsResolve(source)) {
            return Link(streamUrlResolver.resolve(source, link, vod = false), stated ?: StalkerClient.DEFAULT_MAG_USER_AGENT, headers)
        }
        return Link(link, stated ?: LearnedUserAgent.forUrl(link) ?: HttpClient.DEFAULT_USER_AGENT, headers)
    }

    /**
     * Somewhere to write, **and room to write into it**. The second half is this engine's own and not
     * a download's: a recording has no content length to check against up front, so the only moment
     * it can refuse for want of space is before it starts and then again as it goes.
     */
    private fun canRecordInto(target: MediaTarget): Boolean =
        target.ensureWritable() && RecordingRules.hasSpace(target.usableSpace())

    private fun checkpoint(row: RecordingEntity) = File(context.noBackupFilesDir, "archive-${row.id}.resume")

    /** One recording's memory across connections; see [captures]. */
    private class Capture(val output: RecordingOutput, @Volatile var stopMs: Long) {
        val hls = HlsPosition()
        val dash = DashPosition()
        val ts = TsJoin()
        var pair: HlsPair? = null

        /** Whether it is written straight onto a share. Settled by the first connection. */
        var direct: Boolean? = null
            private set

        /** The file on the share, as the newest connection left it. */
        @Volatile var directOutput: RecordingOutput? = null

        /** The provider's archive does not serve this programme from later on. */
        var wholeArchive = false
        var mediaMs: Long? = null
        var isDash = false
        private val saved = BooleanArray(2)

        // Save the clocks and both segment cursors together. The sink closes a segment just before
        // the source advances its cursor, so include the segment that just finished.
        fun save(file: File, track: HlsTrack? = null, sequence: Long = -1) {
            if (track != null) saved[track.ordinal] = true
            // A picture without any sound yet cannot be joined, so it must not count as recorded.
            if (pair != null && !saved.all { it }) return
            val positions = if (isDash) dash.tracks.map { it.lastNumber }
                else listOf(hls.main.lastSequence, hls.sound.lastSequence)
            val state = listOf(ts.startMs, ts.clockMs, ts.flagsKeyframes, mediaMs, isDash) +
                positions.mapIndexed { i, n -> if (track?.ordinal == i) sequence else n } + output.totalBytes
            try {
                val temp = File(file.parentFile, file.name + ".tmp")
                temp.writeText(state.joinToString(","))
                if (!temp.renameTo(file) && file.delete()) temp.renameTo(file)
            } catch (_: java.io.IOException) {
                // Keep recording if the private folder cannot take a checkpoint.
            }
        }

        fun restore(file: File) {
            val fields = runCatching { file.readText().split(',') }.getOrNull() ?: return
            if (fields.size != 8) return
            ts.startMs = fields[0].toLongOrNull()
            ts.clockMs = fields[1].toLongOrNull()
            ts.flagsKeyframes = fields[2].toBoolean()
            mediaMs = fields[3].toLongOrNull()
            isDash = fields[4].toBoolean()
            // Where the clock decides, what is there twice is left out by it.
            if (ts.startMs == null) fields[7].toLongOrNull()?.let(output::cutBack)
            for (i in 0..1) {
                val n = fields[5 + i].toLongOrNull() ?: continue
                if (isDash) dash.tracks[i].done(n) else (if (i == 0) hls.main else hls.sound).done(n)
            }
        }

        val bytes: Long get() = pair?.bytes ?: directOutput?.totalBytes ?: output.totalBytes

        /** A reconnect must never leave one half on the share and the other here. */
        fun writesDirectly(now: Boolean) {
            if (direct != null && direct != now) {
                if (bytes > 0) throw java.io.IOException("the recording is already kept elsewhere")
                directOutput = null // an answer with nothing in it settled nothing
            }
            direct = now
        }
    }

    /** The request a recording is waiting on, so that a stop can end it. */
    private class CallGuard {
        @Volatile private var current: okhttp3.Call? = null
        @Volatile private var cancelled = false

        fun started(call: okhttp3.Call) {
            current = call
            if (cancelled) call.cancel() // made between the stop and this moment
        }

        fun cancel() {
            cancelled = true
            current?.cancel()
        }
    }

    private companion object {
        const val TAG = "RecordingEngine"
        const val BUFFER_BYTES = 128 * 1024
        const val PROGRESS_INTERVAL_MS = 500L

        /** Enough of the body to see whether the first line is `#EXTM3U`. */
        const val PLAYLIST_PEEK_BYTES = 1024L

        /** How often the drain loop looks for newly due rows and overrunning ones. */
        const val POLL_MS = 2_000L
        const val LATE_JOIN_POLL_MS = 20L

        /** Addresses go by the minute and players start at a keyframe; this much is asked for a second time. */
        const val ARCHIVE_OVERLAP_MS = 30_000L
        const val ORPHAN_AFTER_MS = 7 * 24 * 60 * 60_000L

        /** What [stage] names a file after, see [tv.own.owntv.core.download.ServerDownloadTarget.id]. */
        val STAGED_ID = Regex("^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        val STAGED_EXTENSIONS = setOf("ts", "mp4")
    }
}

/** Allow for guide rounding and padding without overlooking a large part of a short programme. */
internal fun archiveShort(expectedMs: Long, savedMs: Long): Boolean {
    val tolerance = (expectedMs / 10).coerceIn(15_000L, 120_000L)
    return expectedMs - savedMs > tolerance
}
