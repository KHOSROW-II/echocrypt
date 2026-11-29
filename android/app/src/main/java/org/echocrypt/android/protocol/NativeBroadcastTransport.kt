package org.echocrypt.android.protocol

import org.echocrypt.android.AppEventLog
import java.io.File
import java.util.ArrayDeque
import java.util.LinkedHashMap

/** Open room using desktop ECBR v1/v2 framing. Broadcast is intentionally public. */
class NativeBroadcastTransport(
    private val enqueueAudio: (FloatArray, () -> Unit) -> Boolean,
    private val cancelAudioPlayback: () -> Int = { 0 },
    private val symbolRateProvider: () -> Int = { 800 },
    private val onSendStateChanged: (Boolean) -> Unit = {},
    private val onTextReceived: (sender: String, text: String) -> Unit,
    private val onError: (String) -> Unit,
    private val onStateChanged: (String) -> Unit,
    private val onFileReceived: (File) -> Unit = {},
    private val onFileProgress: (String) -> Unit = {},
    fileStorageDirectory: File = File(System.getProperty("java.io.tmpdir") ?: ".", "echocrypt-broadcast")
) {
    private data class CachedFile(val plan: NativeBroadcastFilePlan, val expiresAt: Long)

    private val codec = NativeBroadcastCodec()
    private val assembler = NativeBroadcastAssembler()
    private val fileAssembler = NativeBroadcastFileAssembler(codec, fileStorageDirectory, onFileProgress)
    private val outgoingDirectory = File(fileStorageDirectory, "outgoing")
    private val pendingPackets = ArrayDeque<ByteArray>()
    private val outgoingFiles = LinkedHashMap<String, CachedFile>()
    private var activeFilePlan: NativeBroadcastFilePlan? = null
    private var nextFileChunk = 0
    private var pendingBytes = 0
    private var playbackInFlight = false
    private var generation = 0L

    @Volatile var isJoined: Boolean = false
        private set

    val isSending: Boolean
        @Synchronized get() = playbackInFlight || pendingPackets.isNotEmpty() || activeFilePlan != null

    private fun publishSendState() {
        onSendStateChanged(isSending)
    }

    init {
        require(outgoingDirectory.exists() || outgoingDirectory.mkdirs()) {
            "Cannot create Broadcast outgoing-file directory"
        }
    }

    @Synchronized
    fun join() {
        if (isJoined) return
        generation++
        playbackInFlight = false
        isJoined = true
        AppEventLog.record("BROADCAST_JOIN", "mode=open-public sender=" + senderLabel())
        onStateChanged("JOINED · OPEN PUBLIC BROADCAST")
        pump()
        publishSendState()
    }

    @Synchronized
    fun leave() {
        if (!isJoined && !playbackInFlight && pendingPackets.isEmpty() && activeFilePlan == null) return
        generation++
        isJoined = false
        activeFilePlan?.let(::cacheOutgoingFile)
        activeFilePlan = null
        nextFileChunk = 0
        pendingPackets.clear()
        pendingBytes = 0
        playbackInFlight = false
        val cancelledAudio = runCatching { cancelAudioPlayback() }.getOrDefault(0)
        AppEventLog.record("BROADCAST_LEAVE", "cancelledAudioItems=" + cancelledAudio)
        onStateChanged("LEFT · OPEN PUBLIC BROADCAST")
        publishSendState()
    }

    /** Cancel the current outgoing message/file queue without leaving the room. */
    @Synchronized
    fun cancelSend(): Boolean {
        val hadPendingSend = playbackInFlight || pendingPackets.isNotEmpty() || activeFilePlan != null
        if (!hadPendingSend) return false

        generation++
        val cancelledPlan = activeFilePlan
        activeFilePlan = null
        nextFileChunk = 0
        pendingPackets.clear()
        pendingBytes = 0
        playbackInFlight = false
        val cancelledAudio = runCatching { cancelAudioPlayback() }.getOrDefault(0)
        cancelledPlan?.source?.delete()

        AppEventLog.record(
            "BROADCAST_TX_CANCELLED",
            "file=" + (cancelledPlan?.fileName ?: "none") + " cancelledAudioItems=" + cancelledAudio
        )
        if (isJoined) onStateChanged("JOINED · SEND CANCELLED")
        publishSendState()
        return true
    }

    @Synchronized
    fun sendText(text: String): Int {
        check(isJoined) { "Join the open Broadcast room before sending" }
        val frames = codec.encodeText(text)
        val bytes = frames.sumOf { it.size }
        require(pendingPackets.size + frames.size <= MAX_QUEUED_PACKETS &&
            pendingBytes + bytes <= MAX_QUEUED_BYTES) { "Broadcast transmit queue is full" }
        frames.forEach { pendingPackets.addLast(it); pendingBytes += it.size }
        AppEventLog.record("BROADCAST_TX_TEXT",
            "utf8Bytes=" + text.toByteArray(Charsets.UTF_8).size + " frames=" + frames.size)
        onStateChanged("JOINED · queued " + pendingPackets.size + " frame(s)")
        pump()
        publishSendState()
        return frames.size
    }

    /** Creates a transport-owned staging copy; the caller's original is never removed. */
    @Synchronized
    fun sendFile(source: File, fileName: String = source.name): Int {
        check(isJoined) { "Join the open Broadcast room before sending a file" }
        check(activeFilePlan == null) { "A Broadcast file transfer is already active" }
        pruneOutgoingFiles()
        require(outgoingFiles.size < MAX_CACHED_OUTGOING_FILES) {
            "Broadcast retry cache is full; wait for an older file transfer to expire"
        }
        require(source.isFile && source.canRead()) { "Selected Broadcast file is not readable" }
        require(source.length() in 1..NativeBroadcastCodec.MAX_FILE_BYTES.toLong()) {
            "Broadcast file exceeds the 32 MiB protocol limit"
        }
        val staged = File(outgoingDirectory, "tx-${System.nanoTime()}.bin")
        try {
            source.copyTo(staged, overwrite = false)
            val plan = codec.prepareFile(staged, fileName, symbolRateProvider())
            activeFilePlan = plan
            nextFileChunk = 0
            check(enqueuePacket(plan.metadataPacket)) {
                "Broadcast transmit queue is full; file metadata was not queued"
            }
            AppEventLog.record("BROADCAST_TX_FILE",
                "name=" + plan.fileName + " bytes=" + plan.size +
                    " chunks=" + plan.chunkCount + " baud=" + plan.symbolRate + " sha256=" + plan.sha256)
            onStateChanged("JOINED · queued file " + plan.fileName + " · 0/" + plan.chunkCount)
            pump()
            publishSendState()
            return plan.chunkCount + 1
        } catch (failure: Exception) {
            staged.delete()
            throw failure
        }
    }

    @Synchronized
    fun onIncomingPayload(payload: ByteArray) {
        if (!isJoined || payload.size < 4 ||
            payload[0] != 0x45.toByte() || payload[1] != 0x43.toByte() ||
            payload[2] != 0x42.toByte() || payload[3] != 0x52.toByte()) return
        try {
            val frame = codec.decode(payload)
            if (frame.senderId.contentEquals(codec.senderId)) return
            when (frame.kind) {
                NativeBroadcastCodec.KIND_TEXT -> {
                    val message = assembler.accept(frame) ?: return
                    val sender = senderLabel(frame.senderId)
                    AppEventLog.record("BROADCAST_RX_TEXT",
                        "sender=" + sender + " utf8Bytes=" + message.toByteArray(Charsets.UTF_8).size)
                    onTextReceived(sender, message)
                }
                NativeBroadcastCodec.KIND_FILE_META, NativeBroadcastCodec.KIND_FILE_CHUNK -> {
                    val file = fileAssembler.accept(frame)
                    if (file != null) {
                        AppEventLog.record("BROADCAST_RX_FILE",
                            "name=" + file.name + " bytes=" + file.length() +
                                " sha256 verified=true sender=" + senderLabel(frame.senderId))
                        onFileReceived(file)
                    }
                }
                NativeBroadcastCodec.KIND_RETRY_REQUEST -> handleRetry(frame)
                NativeBroadcastCodec.KIND_VOICE, NativeBroadcastCodec.KIND_VOICE_FRAME ->
                    AppEventLog.record("BROADCAST_VOICE_UNSUPPORTED",
                        "sender=" + senderLabel(frame.senderId) + " kind=" + frame.kind)
            }
        } catch (failure: Exception) {
            AppEventLog.record("BROADCAST_PACKET_REJECTED", failure.message ?: failure.javaClass.simpleName)
            onError(failure.message ?: "Broadcast packet was rejected")
        }
    }

    @Synchronized
    fun tick() {
        assembler.expire()
        pruneOutgoingFiles()
        if (!isJoined) return
        fileAssembler.retryPackets().forEach { packet ->
            if (!enqueuePacket(packet, front = true)) AppEventLog.record("BROADCAST_RETRY_QUEUE_FULL")
        }
        pump()
        publishSendState()
    }

    @Synchronized
    fun close() {
        leave()
        fileAssembler.close()
        activeFilePlan?.source?.delete()
        activeFilePlan = null
        outgoingFiles.values.forEach { it.plan.source.delete() }
        outgoingFiles.clear()
        pendingPackets.clear()
        pendingBytes = 0
    }

    private fun handleRetry(frame: NativeBroadcastFrame) {
        val request = codec.parseRetryRequest(frame)
        if (!request.targetSenderId.contentEquals(codec.senderId)) return
        pruneOutgoingFiles()
        val cached = outgoingFiles[hex(request.targetMessageId)]
            ?: activeFilePlan?.takeIf { it.messageId.contentEquals(request.targetMessageId) }?.let {
                CachedFile(it, System.currentTimeMillis() + OUTGOING_CACHE_TTL_MS)
            }
            ?: return
        val response = ArrayList<ByteArray>()
        if (request.targetKind == NativeBroadcastCodec.KIND_FILE_META &&
            request.flags and NativeBroadcastCodec.RETRY_NEED_HEADER != 0) {
            response += cached.plan.metadataPacket
        } else if (request.targetKind == NativeBroadcastCodec.KIND_FILE_CHUNK &&
            request.flags and NativeBroadcastCodec.RETRY_NEED_DATA != 0) {
            request.indices.filter { it in 0 until cached.plan.chunkCount }.take(96).forEach { index ->
                response += cached.plan.chunkPacket(index)
            }
        }
        response.asReversed().forEach { packet ->
            if (!enqueuePacket(packet, front = true)) {
                onError("Broadcast retry response was truncated because the transmit queue is full")
                return@forEach
            }
        }
        if (response.isNotEmpty()) {
            AppEventLog.record("BROADCAST_TX_RETRY",
                "target=" + hex(request.targetMessageId) + " frames=" + response.size)
            pump()
            publishSendState()
        }
    }

    private fun enqueuePacket(packet: ByteArray, front: Boolean = false): Boolean {
        if (pendingPackets.size >= MAX_QUEUED_PACKETS || pendingBytes + packet.size > MAX_QUEUED_BYTES) {
            return false
        }
        if (front) pendingPackets.addFirst(packet) else pendingPackets.addLast(packet)
        pendingBytes += packet.size
        return true
    }

    private fun cacheOutgoingFile(plan: NativeBroadcastFilePlan) {
        val key = hex(plan.messageId)
        outgoingFiles.remove(key)?.plan?.source?.takeIf { it != plan.source }?.delete()
        outgoingFiles[key] = CachedFile(plan, System.currentTimeMillis() + OUTGOING_CACHE_TTL_MS)
        while (outgoingFiles.size > MAX_CACHED_OUTGOING_FILES) {
            val eldest = outgoingFiles.entries.first()
            outgoingFiles.remove(eldest.key)
            eldest.value.plan.source.delete()
        }
    }

    private fun pruneOutgoingFiles(now: Long = System.currentTimeMillis()) {
        val expired = outgoingFiles.filterValues { it.expiresAt <= now }.keys.toList()
        expired.forEach { key -> outgoingFiles.remove(key)?.plan?.source?.delete() }
    }

    private fun pump() {
        if (!isJoined || playbackInFlight) return
        if (pendingPackets.isEmpty()) {
            val plan = activeFilePlan
            if (plan != null) {
                if (nextFileChunk < plan.chunkCount) {
                    val index = nextFileChunk++
                    val chunk = try {
                        plan.chunkPacket(index)
                    } catch (failure: Exception) {
                        activeFilePlan = null
                        nextFileChunk = 0
                        plan.source.delete()
                        onError(failure.message ?: "Could not read Broadcast file chunk")
                        return
                    }
                    if (!enqueuePacket(chunk)) {
                        nextFileChunk--
                        onError("Broadcast transmit queue is full")
                        return
                    }
                    onStateChanged("JOINED · sending " + plan.fileName + " · " +
                        nextFileChunk + "/" + plan.chunkCount)
                } else {
                    activeFilePlan = null
                    nextFileChunk = 0
                    cacheOutgoingFile(plan)
                    onStateChanged("JOINED · file sent " + plan.fileName + " · awaiting missing-fragment requests")
                    AppEventLog.record("BROADCAST_TX_FILE_QUEUED",
                        "name=" + plan.fileName + " chunks=" + plan.chunkCount)
                }
            }
        }
        if (pendingPackets.isEmpty()) return
        val packet = pendingPackets.peekFirst()
        val rate = try {
            symbolRateProvider()
        } catch (failure: Exception) {
            pendingPackets.removeFirst()
            pendingBytes -= packet.size
            onError(failure.message ?: "Could not read Broadcast modem profile")
            pump()
            return
        }
        val frame = try {
            NativeModem.encode(packet, rate)
        } catch (failure: Exception) {
            pendingPackets.removeFirst()
            pendingBytes -= packet.size
            AppEventLog.record("BROADCAST_ENCODE_FAILURE", failure.message ?: failure.javaClass.simpleName)
            onError(failure.message ?: "Could not encode Broadcast frame")
            pump()
            return
        }
        val queuedGeneration = generation
        playbackInFlight = true
        val accepted = try {
            enqueueAudio(frame.samples) {
                synchronized(this) {
                    if (queuedGeneration != generation) return@synchronized
                    if (pendingPackets.isNotEmpty() && pendingPackets.peekFirst().contentEquals(packet)) {
                        pendingPackets.removeFirst()
                        pendingBytes -= packet.size
                    }
                    playbackInFlight = false
                    if (isJoined) {
                        val plan = activeFilePlan
                        onStateChanged(if (plan == null) "JOINED · queued " + pendingPackets.size + " frame(s)"
                            else "JOINED · sending " + plan.fileName + " · " + nextFileChunk + "/" + plan.chunkCount)
                    }
                    pump()
                    publishSendState()
                }
            }
        } catch (failure: Exception) {
            AppEventLog.record("BROADCAST_AUDIO_QUEUE_ERROR", failure.message ?: failure.javaClass.simpleName)
            onError(failure.message ?: "Could not enqueue Broadcast audio")
            false
        }
        if (!accepted) {
            if (queuedGeneration == generation) playbackInFlight = false
            AppEventLog.record("BROADCAST_AUDIO_QUEUE_FULL", "pendingFrames=" + pendingPackets.size)
            publishSendState()
        }
    }

    private fun senderLabel(senderId: ByteArray): String =
        senderId.take(4).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun senderLabel(): String = senderLabel(codec.senderId)

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        const val MAX_QUEUED_PACKETS = 128
        const val MAX_QUEUED_BYTES = 128 * 1024
        const val MAX_CACHED_OUTGOING_FILES = 4
        const val OUTGOING_CACHE_TTL_MS = 10 * 60 * 1000L
    }
}
