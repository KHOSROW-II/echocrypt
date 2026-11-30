package org.echocrypt.android.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import org.echocrypt.android.EchocryptSettings
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Best-effort simultaneous 48 kHz mono capture/playback.
 *
 * Capture and playback have independent worker threads. Playback submissions are
 * bounded; callers receive false instead of silently blocking the UI/capture path.
 * AEC/NS are optional platform effects and are enabled only when the device exposes them.
 */
class DuplexAudioSession(
    private val onPcm: (FloatArray) -> Unit,
    private val onError: (String) -> Unit,
    private val onInputLevel: (Float) -> Unit = {},
    private val settings: EchocryptSettings = EchocryptSettings()
) {
    companion object {
        private const val RATE = 48_000
        private const val QUEUE_CAPACITY = 32
        private const val CHUNK_SAMPLES = 960 // 20 ms at 48 kHz
    }

    private val running = AtomicBoolean(false)
    private data class PlaybackItem(
        val samples: ShortArray,
        val onPlayed: (() -> Unit)?,
        val enqueuedAtMs: Long,
        val groupId: String?,
        val cancelled: AtomicBoolean = AtomicBoolean(false)
    )
    private val playbackQueue = ArrayBlockingQueue<PlaybackItem>(QUEUE_CAPACITY)
    private val playbackSequence = java.util.concurrent.atomic.AtomicLong(0L)
    private val playbackStateLock = Any()
    private val playbackOutputLock = Any()
    @Volatile private var activePlaybackItem: PlaybackItem? = null
    @Volatile private var openedOutput: AudioOutputFactory.OpenedTrack? = null
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var playbackThread: Thread? = null
    @Volatile private var echoCanceler: AcousticEchoCanceler? = null
    @Volatile private var noiseSuppressor: NoiseSuppressor? = null

    val isRunning: Boolean get() = running.get()
    val supportsEchoCancellation: Boolean get() = echoCanceler != null
    val supportsNoiseSuppression: Boolean get() = noiseSuppressor != null
    val outputDescription: String get() = openedOutput?.description ?: "unavailable"

    @Synchronized
    fun start() {
        check(running.compareAndSet(false, true)) { "Duplex audio is already running" }
        try {
            val inputMin = AudioRecord.getMinBufferSize(
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            check(inputMin > 0) { "48 kHz mono microphone capture is unsupported" }

            val inputBuffer = max(inputMin * 2, CHUNK_SAMPLES * 4)
            var input = if (settings.voiceCommunicationInput) runCatching {
                createRecorder(MediaRecorder.AudioSource.VOICE_COMMUNICATION, inputBuffer)
            }.getOrNull() else null
            if (input == null || input.state != AudioRecord.STATE_INITIALIZED) {
                input?.release()
                input = createRecorder(MediaRecorder.AudioSource.MIC, inputBuffer)
            }
            check(input.state == AudioRecord.STATE_INITIALIZED) {
                input.release()
                "Could not initialize microphone for duplex audio"
            }
            // Publish input immediately so any later setup failure is cleaned up by stop().
            recorder = input

            // Keep capture's VOICE_COMMUNICATION source independent from playback routing.
            // VOICE_COMMUNICATION output is commonly routed to the quiet earpiece;
            // acoustic modem playback must use the media route (main speaker by default).
            // Android still automatically routes media to connected wired/Bluetooth devices.
            val opened = AudioOutputFactory.open(
                preferredSampleRate = settings.preferredOutputSampleRate,
                requestedBufferFrames = CHUNK_SAMPLES * 4,
                usage = AudioAttributes.USAGE_MEDIA,
                contentType = AudioAttributes.CONTENT_TYPE_MUSIC
            )
            openedOutput = opened
            val output = opened.track
            track = output
            if (settings.echoCancellationEnabled && AcousticEchoCanceler.isAvailable()) {
                echoCanceler = runCatching {
                    AcousticEchoCanceler.create(input.audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            }
            if (settings.noiseSuppressionEnabled && NoiseSuppressor.isAvailable()) {
                noiseSuppressor = runCatching {
                    NoiseSuppressor.create(input.audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            }

            output.play()
            input.startRecording()
            captureThread = Thread({ captureLoop(input) }, "echocrypt-duplex-capture").apply {
                isDaemon = true
                start()
            }
            playbackThread = Thread({ playbackLoop(output) }, "echocrypt-duplex-playback").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    private fun createRecorder(source: Int, bufferBytes: Int) = AudioRecord(
        source, RATE, AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT, bufferBytes
    )

    /**
     * Queue already-modulated PCM for playback. A group lets its owner cancel only
     * its own queued/current audio without flushing another transport's work.
     */
    fun enqueuePlayback(
        samples: FloatArray,
        onPlayed: (() -> Unit)? = null,
        groupId: String? = null
    ): Boolean {
        if (!running.get() || samples.isEmpty()) return false
        val pcm = ShortArray(samples.size) { i ->
            (samples[i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
        }
        synchronized(playbackStateLock) {
            if (!running.get()) return false
            return playbackQueue.offer(
                PlaybackItem(pcm, onPlayed, SystemClock.elapsedRealtime(), groupId)
            )
        }
    }

    /**
     * Remove all queued PCM for one owner and interrupt its active frame. The
     * AudioTrack buffer is flushed only when that owner's frame is currently
     * playing; queued frames belonging to other owners remain in the app queue.
     */
    fun cancelPlaybackGroup(groupId: String): Int {
        require(groupId.isNotBlank()) { "Playback group ID cannot be blank" }
        var removedQueued = 0
        var cancelledActive = false
        synchronized(playbackStateLock) {
            val matching = playbackQueue.filter { it.groupId == groupId }
            matching.forEach { item ->
                item.cancelled.set(true)
                if (playbackQueue.remove(item)) removedQueued++
            }

            val active = activePlaybackItem?.takeIf { it.groupId == groupId }
            if (active != null) {
                active.cancelled.set(true)
                cancelledActive = true
                synchronized(playbackOutputLock) {
                    val output = track
                    if (running.get() && output?.state == AudioTrack.STATE_INITIALIZED) {
                        runCatching {
                            if (output.playState == AudioTrack.PLAYSTATE_PLAYING) output.pause()
                            output.flush()
                            if (running.get()) output.play()
                        }.onFailure {
                            org.echocrypt.android.AppEventLog.record(
                                "AUDIO_TX_CANCEL_FLUSH_ERROR",
                                "group=" + groupId + " message=" + (it.message ?: it.javaClass.simpleName)
                            )
                        }
                    }
                }
            }
        }
        val total = removedQueued + if (cancelledActive) 1 else 0
        if (total > 0) {
            org.echocrypt.android.AppEventLog.record(
                "AUDIO_TX_GROUP_CANCELLED",
                "group=" + groupId + " queued=" + removedQueued + " active=" + cancelledActive
            )
        }
        return total
    }

    private fun takeNextPlaybackItem(): PlaybackItem? {
        while (running.get() && !Thread.currentThread().isInterrupted) {
            val item = synchronized(playbackStateLock) {
                playbackQueue.poll()?.also { activePlaybackItem = it }
            }
            if (item != null) return item
            Thread.sleep(20)
        }
        return null
    }

    private fun captureLoop(input: AudioRecord) {
        val buffer = ShortArray(CHUNK_SAMPLES)
        try {
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val count = input.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (count < 0) error("Duplex microphone read failed: $count")
                if (count > 0) {
                    var energy = 0.0
                    for (i in 0 until count) {
                        val value = buffer[i] / 32768.0
                        energy += value * value
                    }
                    val rms = kotlin.math.sqrt(energy / count)
                    val db = if (rms <= 0.0) -90f else (20.0 * kotlin.math.log10(rms)).toFloat()
                    onInputLevel(db.coerceIn(-90f, 0f))
                    onPcm(FloatArray(count) { buffer[it] / 32768f })
                }
            }
        } catch (e: Exception) {
            if (running.get()) onError(e.message ?: "Duplex capture failed")
        }
    }

    private fun playbackLoop(output: AudioTrack) {
        try {
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val item = takeNextPlaybackItem() ?: break
                try {
                    if (item.cancelled.get()) continue
                    val opened = checkNotNull(openedOutput) { "Audio output format is unavailable" }
                    val converted = AudioOutputFactory.convertPcm16(
                        item.samples, opened.sampleRate, opened.channelCount, RATE
                    )
                    val frameCount = converted.size / opened.channelCount
                    check(frameCount > 0) { "Converted audio frame is empty" }

                    val frameId = playbackSequence.incrementAndGet()
                    val playbackHeadAtStart = output.playbackHeadPosition
                    val expectedDurationMs = frameCount.toLong() * 1_000L / opened.sampleRate
                    val deadline = SystemClock.elapsedRealtime() + expectedDurationMs + 3_000L
                    val writeChunkSamples = maxOf(
                        opened.channelCount,
                        (opened.sampleRate / 50) * opened.channelCount
                    )
                    var offset = 0
                    var playbackStartedAtMs: Long? = null

                    while (offset < converted.size && running.get() && !item.cancelled.get()) {
                        val written = synchronized(playbackOutputLock) {
                            if (!running.get() || item.cancelled.get()) null
                            else output.write(
                                converted,
                                offset,
                                minOf(writeChunkSamples, converted.size - offset),
                                AudioTrack.WRITE_BLOCKING
                            )
                        } ?: break
                        check(written > 0) { "Duplex AudioTrack write failed: " + written }
                        offset += written

                        if (playbackStartedAtMs == null &&
                            playedFramesSince(output, playbackHeadAtStart) > 0L) {
                            playbackStartedAtMs = SystemClock.elapsedRealtime()
                            org.echocrypt.android.AppEventLog.record(
                                "AUDIO_TX_PLAYBACK_STARTED",
                                "frameId=" + frameId +
                                    " group=" + (item.groupId ?: "default") +
                                    " queuedMs=" + (playbackStartedAtMs - item.enqueuedAtMs) +
                                    " frames=" + frameCount +
                                    " outputRate=" + opened.sampleRate +
                                    " channels=" + opened.channelCount
                            )
                        }
                    }

                    while (running.get() && !item.cancelled.get() &&
                        playedFramesSince(output, playbackHeadAtStart) < frameCount.toLong() &&
                        SystemClock.elapsedRealtime() < deadline) {
                        if (playbackStartedAtMs == null &&
                            playedFramesSince(output, playbackHeadAtStart) > 0L) {
                            playbackStartedAtMs = SystemClock.elapsedRealtime()
                            org.echocrypt.android.AppEventLog.record(
                                "AUDIO_TX_PLAYBACK_STARTED",
                                "frameId=" + frameId +
                                    " group=" + (item.groupId ?: "default") +
                                    " queuedMs=" + (playbackStartedAtMs - item.enqueuedAtMs) +
                                    " frames=" + frameCount +
                                    " outputRate=" + opened.sampleRate +
                                    " channels=" + opened.channelCount
                            )
                        }
                        Thread.sleep(5)
                    }

                    if (item.cancelled.get()) {
                        org.echocrypt.android.AppEventLog.record(
                            "AUDIO_TX_PLAYBACK_CANCELLED",
                            "frameId=" + frameId + " group=" + (item.groupId ?: "default") +
                                " writtenSamples=" + offset + " totalSamples=" + converted.size
                        )
                        continue
                    }

                    val playedFrames = playedFramesSince(output, playbackHeadAtStart)
                    check(playedFrames >= frameCount.toLong()) {
                        "Audio playback completion timed out: played=" + playedFrames +
                            " expected=" + frameCount
                    }
                    val finishedAtMs = SystemClock.elapsedRealtime()
                    if (playbackStartedAtMs == null) {
                        playbackStartedAtMs = finishedAtMs
                        org.echocrypt.android.AppEventLog.record(
                            "AUDIO_TX_PLAYBACK_STARTED",
                            "frameId=" + frameId +
                                " group=" + (item.groupId ?: "default") +
                                " queuedMs=" + (playbackStartedAtMs - item.enqueuedAtMs) +
                                " frames=" + frameCount +
                                " outputRate=" + opened.sampleRate +
                                " channels=" + opened.channelCount +
                                " startObservedAfterSubmission=true"
                        )
                    }
                    org.echocrypt.android.AppEventLog.record(
                        "AUDIO_TX_PLAYBACK_FINISHED",
                        "frameId=" + frameId +
                            " group=" + (item.groupId ?: "default") +
                            " wallMs=" + (finishedAtMs - item.enqueuedAtMs) +
                            " observedPlaybackMs=" + (finishedAtMs - playbackStartedAtMs) +
                            " expectedPlaybackMs=" + expectedDurationMs +
                            " playedFrames=" + playedFrames
                    )
                    item.onPlayed?.invoke()
                } finally {
                    synchronized(playbackStateLock) {
                        if (activePlaybackItem === item) activePlaybackItem = null
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) onError(e.message ?: "Duplex playback failed")
        }
    }

    /** Unsigned playback-head distance, safe across the 32-bit counter wrap. */
    private fun playedFramesSince(output: AudioTrack, startPosition: Int): Long =
        ((output.playbackHeadPosition - startPosition).toLong() and 0xffff_ffffL)

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false) && recorder == null && track == null) return
        synchronized(playbackStateLock) {
            playbackQueue.forEach { it.cancelled.set(true) }
            playbackQueue.clear()
            activePlaybackItem?.cancelled?.set(true)
        }

        val capture = captureThread
        val playback = playbackThread
        capture?.interrupt()
        playback?.interrupt()

        // Stop the devices before joining so blocking read/write calls are released.
        recorder?.let { input ->
            try { input.stop() } catch (_: IllegalStateException) { }
        }
        track?.let { output ->
            if (output.state == AudioTrack.STATE_INITIALIZED) {
                try {
                    if (output.playState == AudioTrack.PLAYSTATE_PLAYING) output.pause()
                    output.flush()
                    if (output.playState != AudioTrack.PLAYSTATE_STOPPED) output.stop()
                } catch (_: IllegalStateException) {
                    // Device teardown may race with a platform audio-service reset.
                }
            }
        }

        // AudioRecord.stop() and AudioTrack.stop() must unblock their blocking I/O
        // before a replacement session is allowed to claim the device.
        if (capture !== Thread.currentThread()) runCatching { capture?.join(2_500) }
        if (playback !== Thread.currentThread()) runCatching { playback?.join(2_500) }
        if (capture?.isAlive == true || playback?.isAlive == true) {
            org.echocrypt.android.AppEventLog.record("AUDIO_WORKER_STOP_TIMEOUT",
                "captureAlive=" + (capture?.isAlive == true) + " playbackAlive=" + (playback?.isAlive == true))
            capture?.interrupt()
            playback?.interrupt()
            if (capture !== Thread.currentThread()) runCatching { capture?.join(1_000) }
            if (playback !== Thread.currentThread()) runCatching { playback?.join(1_000) }
        }

        runCatching { recorder?.release() }
        runCatching { track?.release() }
        runCatching { echoCanceler?.release() }
        runCatching { noiseSuppressor?.release() }
        recorder = null
        track = null
        openedOutput = null
        echoCanceler = null
        noiseSuppressor = null
        captureThread = null
        playbackThread = null
    }

    fun release() = stop()
}
