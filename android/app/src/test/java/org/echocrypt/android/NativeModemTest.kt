package org.echocrypt.android

import org.echocrypt.android.protocol.NativeModem
import org.echocrypt.android.protocol.NativeDemodulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.security.MessageDigest
import org.junit.Test

class NativeModemTest {
    @Test
    fun encodesRepeatableEcf3Waveform() {
        val payload = "ECHOCRYPT ANDROID LINK TEST".toByteArray(Charsets.UTF_8)
        val first = NativeModem.encode(payload)
        val second = NativeModem.encode(payload)

        assertEquals(payload.size, first.payloadBytes)
        assertEquals(first.symbolCount, second.symbolCount)
        assertEquals(first.samples.size, second.samples.size)
        assertTrue(first.samples.indices.all { first.samples[it] == second.samples[it] })
        assertTrue(first.samples.all { it in -0.351f..0.351f })
    }

    @Test
    fun frameLengthMatchesEcf3HeaderAndConvolutionalFecLayout() {
        val payload = byteArrayOf(0x45, 0x43, 0x48, 0x4f)
        val frame = NativeModem.encode(payload)
        val protectedPayloadBytes = payload.size + 4
        val convolutionalBits = 2 * (protectedPayloadBytes * 8 + 6)
        val expectedSymbols = 64 + (11 * 15 * 2) + convolutionalBits
        assertEquals(expectedSymbols, frame.symbolCount)
        assertEquals(expectedSymbols * 240 + 96, frame.samples.size)
    }


    @Test
    fun matchesPythonEcf3GoldenVectors() {
        // SHA-256 digests generated from the Python core.modem.modulate() ECF3 wire format
        // for the same ECF3 parameters and payloads. Each symbol is serialized
        // as one byte (0x00 or 0x01) before hashing.
        val vectors = listOf(
            byteArrayOf(0x00) to Pair(486, "c616f25ad3a6b8ec7e414742f2908a634f0a1d17b2a1fc68101e0cb4f09de7a9"),
            "ECHO".toByteArray(Charsets.UTF_8) to Pair(534, "4687bab88b82247f2435465e513c37ab21a238ddf9b20f69f6a0aafab6b24c7a"),
            "ECHOCRYPT ANDROID LINK TEST".toByteArray(Charsets.UTF_8) to Pair(902, "10d1e11acb932c8dcfa9431c1eadb14eb66f81c33af1b4e7e2844b5e89afb866"),
            ByteArray(32) { it.toByte() } to Pair(982, "17acbcc1d5fb4bcf4641b10118ed010754969a6ca146cc6d2631d55be50b51a3")
        )

        vectors.forEach { (payload, expected) ->
            val frame = NativeModem.encode(payload)
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(frame.symbols.map { it.toByte() }.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(expected.first, frame.symbolCount)
            assertEquals(expected.second, digest)
        }
    }


    @Test
    fun fastSyncPrefilterSeparatesEcf3FromSilence() {
        val frame = NativeModem.encode("FAST SYNC FILTER".toByteArray(Charsets.UTF_8))
        val confidence = NativeDemodulator.fastSyncConfidence(frame.samples, 0)
        assertTrue("valid ECF3 sync should pass prefilter: $confidence", confidence >= 0.08)
        assertTrue(NativeDemodulator.fastSyncConfidence(FloatArray(64 * 240), 0) < 0.08)
    }

    @Test
    fun nativeDemodulatorDecodesAlignedEcf3Waveform() {
        val payloads = listOf(
            "E".toByteArray(Charsets.UTF_8),
            "ECHO".toByteArray(Charsets.UTF_8),
            "ECHOCRYPT ANDROID LINK TEST".toByteArray(Charsets.UTF_8),
            ByteArray(32) { it.toByte() }
        )
        payloads.forEach { payload ->
            val frame = NativeModem.encode(payload)
            assertTrue(NativeDemodulator.decodeAligned(frame.samples).contentEquals(payload))
        }
    }

    @Test
    fun nativeDemodulatorAcceptsExplicitAlignedStartOffset() {
        val payload = "OFFSET TEST".toByteArray(Charsets.UTF_8)
        val frame = NativeModem.encode(payload)
        val prefix = FloatArray(37) { 0f }
        val combined = prefix + frame.samples
        assertTrue(NativeDemodulator.decodeAligned(combined, prefix.size).contentEquals(payload))
    }

    @Test(expected = IllegalArgumentException::class)
    fun nativeDemodulatorRejectsNonEcf3Audio() {
        NativeDemodulator.decodeAligned(FloatArray(20_000))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsEmptyPayload() {
        NativeModem.encode(byteArrayOf())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPayloadAboveProtocolLimit() {
        NativeModem.encode(ByteArray(1_025))
    }

    @Test
    fun streamReceiverHandlesArbitraryChunkBoundariesAndConsecutiveFrames() {
        val firstPayload = "STREAM ONE".toByteArray(Charsets.UTF_8)
        val secondPayload = "STREAM TWO WITH MORE DATA".toByteArray(Charsets.UTF_8)
        val first = NativeModem.encode(firstPayload)
        val second = NativeModem.encode(secondPayload)
        val stream = FloatArray(16) + first.samples + second.samples
        val receiver = org.echocrypt.android.protocol.NativeStreamReceiver(symbolRatesProvider = { setOf(200) })
        val received = ArrayList<org.echocrypt.android.protocol.NativeStreamReceiver.ReceivedFrame>()

        var cursor = 0
        val chunks = intArrayOf(127, 4093, 8191, 2048, 7777, 16001)
        var index = 0
        while (cursor < stream.size) {
            val end = minOf(stream.size, cursor + chunks[index++ % chunks.size])
            received += receiver.push(stream.copyOfRange(cursor, end))
            cursor = end
        }

        assertEquals(2, received.size)
        assertTrue(received[0].payload.contentEquals(firstPayload))
        assertTrue(received[1].payload.contentEquals(secondPayload))
        assertEquals(16L, received[0].startOffsetSamples)
        assertEquals(16L + first.samples.size, received[1].startOffsetSamples)
    }


    @Test
    fun streamReceiverRefinesStartAtNonStrideAlignedSampleOffset() {
        val payload = "SAMPLE ACCURATE SYNC".toByteArray(Charsets.UTF_8)
        val frame = NativeModem.encode(payload)
        val prefix = FloatArray(19) { 0f }
        val stream = prefix + frame.samples
        val receiver = org.echocrypt.android.protocol.NativeStreamReceiver(candidateStride = 8, symbolRatesProvider = { setOf(200) })
        val received = receiver.push(stream)

        assertEquals(1, received.size)
        assertTrue(received.single().payload.contentEquals(payload))
        assertEquals(19L, received.single().startOffsetSamples)
    }


    @Test
    fun streamReceiverRecoversPositiveAndNegativeSampleClockDrift() {
        val payload = "CLOCK DRIFT RECOVERY".toByteArray(Charsets.UTF_8)
        val frame = NativeModem.encode(payload)
        for (period in listOf(239.0, 241.0)) {
            val driftedSize = (frame.samples.size * period / 240.0).toInt()
            val drifted = FloatArray(driftedSize) { index ->
                val source = index * 240.0 / period
                val left = source.toInt()
                val fraction = source - left
                if (left + 1 >= frame.samples.size) frame.samples.last()
                else (frame.samples[left] * (1.0 - fraction) + frame.samples[left + 1] * fraction).toFloat()
            }
            val receiver = org.echocrypt.android.protocol.NativeStreamReceiver(candidateStride = 1, symbolRatesProvider = { setOf(200) })
            val received = receiver.push(drifted)
            assertEquals("period=$period", 1, received.size)
            assertTrue("period=$period", received.single().payload.contentEquals(payload))
        }
    }

    @Test
    fun streamReceiverWaitsForIncompleteFrameInsteadOfDiscardingItsSync() {
        val payload = "INCREMENTAL RECEIVE".toByteArray(Charsets.UTF_8)
        val frame = NativeModem.encode(payload)
        val receiver = org.echocrypt.android.protocol.NativeStreamReceiver(candidateStride = 1, symbolRatesProvider = { setOf(200) })
        val split = frame.samples.size / 2

        assertTrue(receiver.push(frame.samples.copyOfRange(0, split)).isEmpty())
        val completed = receiver.push(frame.samples.copyOfRange(split, frame.samples.size))
        assertEquals(1, completed.size)
        assertTrue(completed.single().payload.contentEquals(payload))
    }
    @Test
    fun encoderAndDecoderRoundTripEverySupportedSymbolRate() {
        val payload = "ECHOCRYPT baud-rate matrix".toByteArray(Charsets.UTF_8)
        for (rate in listOf(100, 200, 400, 800, 1_200, 1_500)) {
            val frame = NativeModem.encode(payload, rate)
            assertTrue(
                "payload decode failed at $rate baud",
                NativeDemodulator.decodeAligned(frame.samples, symbolRate = rate).contentEquals(payload)
            )
            assertEquals(48_000 / rate, frame.samples.size / frame.symbolCount)
        }
    }

    @Test
    fun streamReceiverAcquiresEachConfiguredBaudRate() {
        val payload = "AUTO RATE ACQUISITION".toByteArray(Charsets.UTF_8)
        for (rate in listOf(200, 400, 800, 1_200, 1_500)) {
            val frame = NativeModem.encode(payload, rate)
            val prefix = FloatArray(19) { 0f }
            val receiver = org.echocrypt.android.protocol.NativeStreamReceiver(candidateStride = 8, symbolRatesProvider = { setOf(rate) })
            // A live capture stream continues after the frame's trailing guard.
            val decodedFrames = receiver.push(prefix + frame.samples + FloatArray(960))
            assertEquals(
                "frame count at $rate baud; timingAttempts=${receiver.timingRecoveryAttemptCount()}; buffered=${receiver.bufferedSamples()}",
                1,
                decodedFrames.size
            )
            val decoded = decodedFrames.single()
            assertTrue("payload mismatch at $rate baud", decoded.payload.contentEquals(payload))
            assertEquals(rate, decoded.symbolRate)
            val startError = kotlin.math.abs(decoded.startOffsetSamples - 19L)
            assertTrue(
                "rate=$rate start offset error=$startError samples (detected=${decoded.startOffsetSamples})",
                startError <= 6L
            )
        }
    }


    @Test
    fun timedDemodulatorAcquiresAndDecodes1500BaudWithOffsetPreamble() {
        val rate = 1_500
        val payload = "HIGH BAUD TIMING RECOVERY".toByteArray(Charsets.UTF_8)
        val frame = NativeModem.encode(payload, rate)
        val prefix = FloatArray(19) { 0f }
        val stream = prefix + frame.samples
        val candidateStart = 16
        val confidence = maxOf(
            NativeDemodulator.fastSyncConfidence(stream, candidateStart, rate, 30.8),
            NativeDemodulator.fastSyncConfidence(stream, candidateStart, rate, 32.0),
            NativeDemodulator.fastSyncConfidence(stream, candidateStart, rate, 33.2)
        )
        assertTrue("1500-baud fast sync confidence=$confidence", confidence >= 0.22)
        val header = NativeDemodulator.acquireHeaderWithTimingRecovery(
            stream, candidateStart, searchRadius = 8, symbolRate = rate
        )
        assertEquals("1500-baud recovered period", 32.0, header.symbolPeriod, 0.05)
        assertEquals(frame.samples.size, NativeDemodulator.frameSampleCount(header))
        val decoded = NativeDemodulator.decodeWithTimingRecovery(stream, header)
        assertTrue(decoded.payload.contentEquals(payload))
    }

    @Test
    fun streamReceiverDecodesBroadcastAt800BaudWith960SampleCaptureChunks() {
        val rate = 800
        val payload = "REALTIME 20MS CAPTURE CHUNK REGRESSION".toByteArray(Charsets.UTF_8)
        val frame = NativeModem.encode(payload, rate)
        val secondPayload = "SECOND 800-BAUD FRAME".toByteArray(Charsets.UTF_8)
        val secondFrame = NativeModem.encode(secondPayload, rate)
        val prefix = FloatArray(31) { 0f }
        val stream = prefix + frame.samples + secondFrame.samples + FloatArray(1_024)
        val receiver = org.echocrypt.android.protocol.NativeStreamReceiver(
            symbolRatesProvider = { setOf(rate) }
        )
        val received = ArrayList<org.echocrypt.android.protocol.NativeStreamReceiver.ReceivedFrame>()

        var cursor = 0
        while (cursor < stream.size) {
            val end = minOf(stream.size, cursor + 960) // 20 ms @ 48 kHz
            received += receiver.push(stream.copyOfRange(cursor, end))
            cursor = end
        }

        assertEquals(2, received.size)
        assertTrue(received[0].payload.contentEquals(payload))
        assertTrue(received[1].payload.contentEquals(secondPayload))
        assertEquals(rate, received[0].symbolRate)
        assertEquals(rate, received[1].symbolRate)
        val firstOffsetError = kotlin.math.abs(received[0].startOffsetSamples - 31L)
        val secondExpectedOffset = 31L + frame.samples.size
        val secondOffsetError = kotlin.math.abs(received[1].startOffsetSamples - secondExpectedOffset)
        assertTrue("first 800-baud sync offset error=$firstOffsetError", firstOffsetError <= 6L)
        assertTrue("second 800-baud sync offset error=$secondOffsetError", secondOffsetError <= 6L)
        assertEquals(frame.samples.size, received[0].frameSamples)
        assertEquals(secondFrame.samples.size, received[1].frameSamples)
    }

    @Test
    fun streamReceiverDoesNotInvokeTimingRecoveryForSilence() {
        val receiver = org.echocrypt.android.protocol.NativeStreamReceiver(
            symbolRatesProvider = { setOf(800) }
        )
        repeat(50) {
            assertTrue(receiver.push(FloatArray(960)).isEmpty())
        }
        assertEquals(0L, receiver.timingRecoveryAttemptCount())
    }

}

