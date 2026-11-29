package org.echocrypt.android.protocol

/**
 * Incremental ECF3 receiver.
 *
 * Each configured modem profile owns an independent scan cursor. A profile is
 * advanced only after its sync + protected header can be inspected, so a fast
 * profile can no longer discard the history needed by a slower profile.
 *
 * Once a valid header is acquired, its timing solution is retained while the
 * remaining payload arrives. Timing recovery therefore runs once per candidate,
 * not once for every 20 ms microphone chunk.
 */
class NativeStreamReceiver(
    private val candidateStride: Int = 8,
    private val maxBufferedSamples: Int = 9_000_000,
    private val symbolRatesProvider: () -> Set<Int> = {
        setOf(1_500, 1_200, 800, 400, 200, 100)
    },
    private val prefilterThreshold: Double = 0.18
) {
    data class ReceivedFrame(
        val payload: ByteArray,
        val startOffsetSamples: Long,
        val frameSamples: Int,
        val symbolRate: Int = 200
    )

    private data class PendingCandidate(
        val header: NativeDemodulator.TimedHeader,
        val candidateOffset: Int,
        val scanStride: Int
    )

    private val sampleRate = 48_000
    private val supportedRates = setOf(1_500, 1_200, 800, 400, 200, 100)
    private var buffer = FloatArray(0)
    private var absoluteBase = 0L
    private val scanCursors = HashMap<Int, Int>()
    private val pendingCandidates = HashMap<Int, PendingCandidate>()
    private var timingRecoveryAttempts = 0L

    init {
        require(candidateStride in 1..240)
        require(maxBufferedSamples >= 100_000)
        require(prefilterThreshold in 0.0..1.0)
    }

    @Synchronized
    fun reset() {
        buffer = FloatArray(0)
        absoluteBase = 0L
        scanCursors.clear()
        pendingCandidates.clear()
    }

    @Synchronized
    fun push(chunk: FloatArray): List<ReceivedFrame> {
        if (chunk.isEmpty()) return emptyList()
        append(chunk)

        val activeRates = symbolRatesProvider()
            .filter { it in supportedRates }
            .distinct()
            .sortedDescending()
        if (activeRates.isEmpty()) return emptyList()

        scanCursors.keys.retainAll(activeRates.toSet())
        pendingCandidates.keys.retainAll(activeRates.toSet())

        val output = ArrayList<ReceivedFrame>()
        var consumedFrame = false

        for (rate in activeRates) {
            val sps = sampleRate / rate
            // Use finer start-offset steps at high baud rates: the shortest
            // symbols are more phase-sensitive and otherwise can be skipped by
            // a coarse candidate grid before the timing-recovery search begins.
            val scanStride = minOf(candidateStride, maxOf(2, sps / 8))
            val searchRadius = scanStride
            val minimumHeaderSamples = kotlin.math.ceil((64 + 330) * (sps + 1.2)).toInt() + 2
            var cursor = scanCursors[rate] ?: 0

            val pending = pendingCandidates[rate]
            if (pending != null) {
                if (NativeDemodulator.requiredFrameInputSamples(pending.header) > buffer.size) {
                    // Keep this candidate and its sync history; do not repeat timing recovery.
                    scanCursors[rate] = pending.candidateOffset
                    continue
                }

                val decoded = try {
                    NativeDemodulator.decodeWithTimingRecovery(buffer, pending.header)
                } catch (_: IllegalArgumentException) {
                    pendingCandidates.remove(rate)
                    cursor = pending.candidateOffset + pending.scanStride
                    null
                }

                if (decoded != null) {
                    val frameLength = NativeDemodulator.frameSampleCount(pending.header)
                    val consumed = decoded.startSample + frameLength
                    if (consumed <= buffer.size) {
                        output.add(
                            ReceivedFrame(
                                payload = decoded.payload,
                                startOffsetSamples = absoluteBase + decoded.startSample,
                                frameSamples = frameLength,
                                symbolRate = decoded.symbolRate
                            )
                        )
                        buffer = buffer.copyOfRange(consumed, buffer.size)
                        absoluteBase += consumed
                        scanCursors.clear()
                        pendingCandidates.clear()
                        consumedFrame = true
                        break
                    }
                    scanCursors[rate] = pending.candidateOffset
                    continue
                }
            }

            // A candidate can be inspected only when its full protected header is present.
            while (buffer.size - cursor >= minimumHeaderSamples + searchRadius + 2) {
                val nominalPeriod = sps.toDouble()
                val confidence = maxOf(
                    NativeDemodulator.fastSyncConfidence(buffer, cursor, rate, nominalPeriod),
                    NativeDemodulator.fastSyncConfidence(buffer, cursor, rate, nominalPeriod - 1.2),
                    NativeDemodulator.fastSyncConfidence(buffer, cursor, rate, nominalPeriod + 1.2)
                )
                val requiredConfidence = maxOf(
                    prefilterThreshold,
                    when (rate) {
                        // The shortest symbol periods provide fewer coherent samples;
                        // keep a lower but still selective threshold for those profiles.
                        1_500 -> 0.22
                        1_200 -> 0.30
                        else -> 0.35
                    }
                )
                if (confidence < requiredConfidence) {
                    cursor += scanStride
                    continue
                }

                timingRecoveryAttempts++
                val header = try {
                    NativeDemodulator.acquireHeaderWithTimingRecovery(
                        samples = buffer,
                        candidateStart = cursor,
                        searchRadius = searchRadius,
                        symbolRate = rate
                    )
                } catch (_: IllegalArgumentException) {
                    cursor += scanStride
                    continue
                }

                val candidate = PendingCandidate(header, cursor, scanStride)
                pendingCandidates[rate] = candidate
                if (NativeDemodulator.requiredFrameInputSamples(header) > buffer.size) {
                    // Header is valid; wait for the rest of the payload without rescanning sync.
                    cursor = candidate.candidateOffset
                    break
                }

                val decoded = try {
                    NativeDemodulator.decodeWithTimingRecovery(buffer, header)
                } catch (_: IllegalArgumentException) {
                    pendingCandidates.remove(rate)
                    cursor += scanStride
                    continue
                }

                val frameLength = NativeDemodulator.frameSampleCount(header)
                val consumed = decoded.startSample + frameLength
                if (consumed > buffer.size) {
                    cursor = candidate.candidateOffset
                    break
                }

                output.add(
                    ReceivedFrame(
                        payload = decoded.payload,
                        startOffsetSamples = absoluteBase + decoded.startSample,
                        frameSamples = frameLength,
                        symbolRate = decoded.symbolRate
                    )
                )
                buffer = buffer.copyOfRange(consumed, buffer.size)
                absoluteBase += consumed
                scanCursors.clear()
                pendingCandidates.clear()
                consumedFrame = true
                break
            }

            if (consumedFrame) break
            scanCursors[rate] = cursor
        }

        if (!consumedFrame) compactScannedPrefix(activeRates)

        // A configured 100-baud profile can require >8 million samples for a
        // maximum-sized frame. The hard cap protects memory on constrained devices.
        if (buffer.size > maxBufferedSamples) {
            val discard = buffer.size - maxBufferedSamples
            buffer = buffer.copyOfRange(discard, buffer.size)
            absoluteBase += discard
            scanCursors.clear()
            pendingCandidates.clear()
        }

        return output
    }

    private fun compactScannedPrefix(activeRates: List<Int>) {
        if (activeRates.isEmpty()) return
        // A pending header pins its candidate offset. Otherwise every profile must
        // have scanned beyond the samples before the shared safe cursor.
        val safeCursor = activeRates.minOf { rate ->
            pendingCandidates[rate]?.candidateOffset ?: (scanCursors[rate] ?: 0)
        }
        val retainedHistory = activeRates.maxOf { rate ->
            maxOf(candidateStride, (sampleRate / rate) / 8) * 2
        }
        val discard = (safeCursor - retainedHistory).coerceAtLeast(0)
        if (discard == 0) return

        buffer = buffer.copyOfRange(discard, buffer.size)
        absoluteBase += discard
        scanCursors.keys.toList().forEach { rate ->
            scanCursors[rate] = ((scanCursors[rate] ?: 0) - discard).coerceAtLeast(0)
        }
        pendingCandidates.keys.toList().forEach { rate ->
            val pending = pendingCandidates.getValue(rate)
            pendingCandidates[rate] = pending.copy(
                header = pending.header.copy(
                    startSample = (pending.header.startSample - discard).coerceAtLeast(0)
                ),
                candidateOffset = (pending.candidateOffset - discard).coerceAtLeast(0)
            )
        }
    }

    private fun append(chunk: FloatArray) {
        val combined = FloatArray(buffer.size + chunk.size)
        buffer.copyInto(combined)
        chunk.copyInto(combined, buffer.size)
        buffer = combined
    }

    fun activeSymbolRates(): List<Int> =
        symbolRatesProvider().filter { it in supportedRates }.distinct().sortedDescending()

    @Synchronized
    internal fun timingRecoveryAttemptCount(): Long = timingRecoveryAttempts

    @Synchronized
    fun bufferedSamples(): Int = buffer.size
}
