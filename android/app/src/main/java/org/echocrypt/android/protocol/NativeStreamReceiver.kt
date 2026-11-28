package org.echocrypt.android.protocol

/**
 * Incremental ECF3 receiver that auto-detects the negotiated modem profile.
 * ECF3 does not carry its baud rate in the frame header, so acquisition tries
 * each supported profile against the sync sequence before validating the
 * protected header and payload CRC.
 */
class NativeStreamReceiver(
    private val candidateStride: Int = 8,
    private val maxBufferedSamples: Int = 4_500_000
) {
    data class ReceivedFrame(
        val payload: ByteArray,
        val startOffsetSamples: Long,
        val frameSamples: Int,
        val symbolRate: Int = 200
    )
    private data class Candidate(val decode: NativeDemodulator.TimedDecode, val frameSamples: Int)
    private val sampleRate = 48_000
    private val rates = intArrayOf(1_500, 1_200, 800, 400, 200, 100)
    private val minSps = sampleRate / rates.first()
    private var buffer = FloatArray(0)
    private var absoluteBase = 0L
    private var nextCandidate = 0

    init {
        require(candidateStride in 1..240)
        require(maxBufferedSamples >= 100_000)
    }

    @Synchronized fun reset() {
        buffer = FloatArray(0)
        absoluteBase = 0L
        nextCandidate = 0
    }

    @Synchronized
    fun push(chunk: FloatArray): List<ReceivedFrame> {
        if (chunk.isEmpty()) return emptyList()
        append(chunk)
        val output = ArrayList<ReceivedFrame>()
        val minimumFrame = (64 + 330) * minSps
        val maximumFrame = (64 + 330 + (1_028 * 8 + 6) * 2) * minSps + 96
        var waitingForPayload = false

        while (buffer.size - nextCandidate >= minimumFrame) {
            var match: Candidate? = null
            var truncated = false
            for (rate in rates) {
                val sps = sampleRate / rate
                if (buffer.size - nextCandidate < (64 + 330) * sps) continue
                if (NativeDemodulator.fastSyncConfidence(buffer, nextCandidate, rate) < 0.08) continue
                try {
                    val timed = NativeDemodulator.decodeWithTimingRecovery(buffer, nextCandidate, candidateStride * 3, rate)
                    val symbols = 64 + 330 + ((timed.payload.size + 4) * 8 + 6) * 2
                    val guard = minOf(96, maxOf(8, sps / 2))
                    val nominalFrameSamples = symbols * sps + guard
                    val frameSamples = (nominalFrameSamples * timed.symbolPeriod / sps).toInt()
                    match = Candidate(timed, frameSamples)
                    break
                } catch (error: IllegalArgumentException) {
                    if (error.message?.startsWith("Truncated ECF3 payload") == true) {
                        truncated = true
                        break
                    }
                }
            }

            if (truncated) { waitingForPayload = true; break }
            if (match != null) {
                val timed = match.decode
                val consumed = timed.startSample + match.frameSamples
                if (consumed > buffer.size) {
                    waitingForPayload = true
                    break
                }
                output += ReceivedFrame(timed.payload, absoluteBase + timed.startSample,
                    match.frameSamples, timed.symbolRate)
                buffer = buffer.copyOfRange(consumed, buffer.size)
                absoluteBase += consumed
                nextCandidate = 0
                continue
            }
            nextCandidate += minOf(candidateStride, maxOf(1, minSps / 8))
        }

        if (nextCandidate > 0 && !waitingForPayload) {
            val discard = minOf(nextCandidate, buffer.size)
            buffer = buffer.copyOfRange(discard, buffer.size)
            absoluteBase += discard
            nextCandidate = 0
        }
        if (buffer.size > maxBufferedSamples) {
            val discard = buffer.size - maxBufferedSamples
            buffer = buffer.copyOfRange(discard, buffer.size)
            absoluteBase += discard
        }
        if (buffer.size > maximumFrame && nextCandidate == 0) {
            val discard = buffer.size - maximumFrame
            buffer = buffer.copyOfRange(discard, buffer.size)
            absoluteBase += discard
        }
        return output
    }

    private fun append(chunk: FloatArray) {
        val combined = FloatArray(buffer.size + chunk.size)
        buffer.copyInto(combined)
        chunk.copyInto(combined, buffer.size)
        buffer = combined
    }

    @Synchronized fun bufferedSamples(): Int = buffer.size
}
