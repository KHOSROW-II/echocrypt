package org.echocrypt.android

import org.echocrypt.android.protocol.NativeBroadcastAssembler
import org.echocrypt.android.protocol.NativeBroadcastCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class NativeBroadcastCodecTest {
    @Test fun desktopCompatibleEcbv1GoldenPacket() {
        val sender = NativeBroadcastCodec("ALICE001".toByteArray())
        val packet = sender.encodeText("hello echo", "MESSAGE1".toByteArray()).single()
        val expected = "4543425201010000414c4943453030314d45535341474531000000010000001ae00f0646de6e5a1dd5fe8f79f6580db4eeff9a018721eb0feb17d41994f5"
        assertEquals(expected, packet.joinToString("") { "%02x".format(it.toInt() and 0xff) })
    }

    @Test fun publicBroadcastTextRoundTripsWithoutPeerHandshake() {
        val sender = NativeBroadcastCodec("ALICE001".toByteArray())
        val receiver = NativeBroadcastCodec("BOB00001".toByteArray())
        val frame = receiver.decode(sender.encodeText("open room: درود به همه").single())
        assertEquals("ALICE001", String(frame.senderId))
        assertEquals("open room: درود به همه", String(frame.payload, Charsets.UTF_8))
    }

    @Test fun multiFragmentTextReassemblesOutOfOrderAndSuppressesDuplicates() {
        val sender = NativeBroadcastCodec("ALICE001".toByteArray())
        val receiver = NativeBroadcastCodec("BOB00001".toByteArray())
        val assembler = NativeBroadcastAssembler()
        val message = "ECHOCRYPT-".repeat(180)
        val packets = sender.encodeText(message)
        assertEquals(2, packets.size)
        assertNull(assembler.accept(receiver.decode(packets[1])))
        val first = receiver.decode(packets[0])
        assertEquals(message, assembler.accept(first))
        assertNull(assembler.accept(first))
    }

    @Test fun leavingAndRejoiningCancelsOldRoomAudioAndIgnoresStaleCompletion() {
        val callbacks = mutableListOf<() -> Unit>()
        var queueCalls = 0
        var cancelCalls = 0
        val transport = org.echocrypt.android.protocol.NativeBroadcastTransport(
            enqueueAudio = { _, callback ->
                queueCalls++
                callbacks += callback
                true
            },
            cancelAudioPlayback = { cancelCalls++; 1 },
            onTextReceived = { _, _ -> },
            onError = { throw AssertionError(it) },
            onStateChanged = { }
        )
        transport.join()
        transport.sendText("old room")
        assertEquals(1, queueCalls)
        assertTrue(transport.isSending)
        transport.leave()
        assertEquals(1, cancelCalls)
        assertEquals(false, transport.isSending)

        transport.join()
        transport.sendText("new room")
        assertEquals(2, queueCalls)

        callbacks[0].invoke() // stale callback must not consume or duplicate the new frame
        assertEquals(2, queueCalls)
        callbacks[1].invoke()
        assertEquals(2, queueCalls)
        assertEquals(false, transport.isSending)
        transport.leave()
    }

    @Test fun cancelSendStopsTheActiveFileQueueWithoutLeavingTheRoom() {
        val callbacks = mutableListOf<() -> Unit>()
        var queueCalls = 0
        var cancelCalls = 0
        val source = File.createTempFile("echocrypt-broadcast-cancel", ".bin")
        try {
            source.writeBytes(ByteArray(1_200) { it.toByte() })
            val transport = org.echocrypt.android.protocol.NativeBroadcastTransport(
                enqueueAudio = { _, callback ->
                    queueCalls++
                    callbacks += callback
                    true
                },
                cancelAudioPlayback = { cancelCalls++; 1 },
                onTextReceived = { _, _ -> },
                onError = { throw AssertionError(it) },
                onStateChanged = { }
            )
            transport.join()
            transport.sendFile(source, "cancel-me.bin")
            assertEquals(1, queueCalls) // metadata frame is waiting for playback
            assertTrue(transport.isSending)

            assertTrue(transport.cancelSend())
            assertEquals(1, cancelCalls)
            assertEquals(false, transport.isSending)
            assertTrue(transport.isJoined)

            callbacks.single().invoke() // completion from cancelled frame is stale
            assertEquals(1, queueCalls) // no file chunk may be queued after cancellation
            assertEquals(false, transport.cancelSend())
            transport.leave()
        } finally {
            source.delete()
        }
    }

    @Test fun rejectsCorruptedBroadcastPacket() {
        val sender = NativeBroadcastCodec("ALICE001".toByteArray())
        val receiver = NativeBroadcastCodec("BOB00001".toByteArray())
        val packet = sender.encodeText("test").single().copyOf()
        packet[packet.lastIndex - 5] = (packet[packet.lastIndex - 5].toInt() xor 0x40).toByte()
        assertThrows(IllegalArgumentException::class.java) { receiver.decode(packet) }
    }
    @Test fun desktopStyleV2FileFramesReassembleAndVerifySha256() {
        val sender = NativeBroadcastCodec("ALICE001".toByteArray())
        val receiver = NativeBroadcastCodec("BOB00001".toByteArray())
        val source = File.createTempFile("echocrypt-broadcast-source", ".bin")
        val storage = java.nio.file.Files.createTempDirectory("echocrypt-broadcast-receiver").toFile()
        val receiverAssembler = org.echocrypt.android.protocol.NativeBroadcastFileAssembler(receiver, storage)
        try {
            val original = ByteArray(1_437) { index -> ((index * 31 + 7) and 0xff).toByte() }
            source.writeBytes(original)
            val plan = sender.prepareFile(source, "payload.bin", 800)
            assertNull(receiverAssembler.accept(receiver.decode(plan.metadataPacket)))
            val frames = (0 until plan.chunkCount).map { receiver.decode(plan.chunkPacket(it)) }
            assertNull(receiverAssembler.accept(frames[2]))
            assertNull(receiverAssembler.accept(frames[0]))
            val file = checkNotNull(receiverAssembler.accept(frames[1]))
            assertEquals("payload.bin", file.name)
            assertEquals(original.toList(), file.readBytes().toList())
            assertEquals(
                MessageDigest.getInstance("SHA-256").digest(original).joinToString("") { "%02x".format(it.toInt() and 0xff) },
                MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            )
        } finally {
            receiverAssembler.close()
            source.delete()
            storage.deleteRecursively()
        }
    }

    @Test fun fileFramesExposeDesktopEcfhFieldsAndRetryRequestsRoundTrip() {
        val sender = NativeBroadcastCodec("ALICE001".toByteArray())
        val receiver = NativeBroadcastCodec("BOB00001".toByteArray())
        val source = File.createTempFile("echocrypt-broadcast-source", ".dat")
        try {
            source.writeBytes(ByteArray(900) { it.toByte() })
            val plan = sender.prepareFile(source, "data.dat", 400)
            val chunk = receiver.decode(plan.chunkPacket(1))
            assertEquals(NativeBroadcastCodec.KIND_FILE_CHUNK, chunk.kind)
            assertEquals(400, chunk.symbolRate)
            assertEquals(1, chunk.index)
            assertEquals(plan.chunkCount, chunk.count)
            assertEquals(388, chunk.payload.size)
            val retryPacket = receiver.encodeRetryRequest(
                sender.senderId, plan.messageId, NativeBroadcastCodec.KIND_FILE_CHUNK, listOf(0, 1)
            )
            val retry = sender.parseRetryRequest(sender.decode(retryPacket))
            assertEquals("ALICE001", String(retry.targetSenderId))
            assertEquals(plan.messageId.toList(), retry.targetMessageId.toList())
            assertEquals(listOf(0, 1), retry.indices)
            assertEquals(
                NativeBroadcastCodec.RETRY_NEED_HEADER or NativeBroadcastCodec.RETRY_NEED_DATA,
                retry.flags
            )
        } finally { source.delete() }
    }

    @Test fun outgoingBroadcastFileRejectsPathTraversal() {
        val sender = NativeBroadcastCodec("ALICE001".toByteArray())
        val source = File.createTempFile("echocrypt-broadcast-source", ".dat")
        try {
            source.writeBytes(byteArrayOf(1, 2, 3))
            assertThrows(IllegalArgumentException::class.java) {
                sender.prepareFile(source, "../unsafe.dat", 800)
            }
        } finally { source.delete() }
    }

}

