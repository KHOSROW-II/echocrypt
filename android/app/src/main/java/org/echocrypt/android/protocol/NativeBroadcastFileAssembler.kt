package org.echocrypt.android.protocol

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.BitSet
import java.util.LinkedHashMap
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** Desktop-compatible Broadcast file receive/reassembly with SHA-256 and selective retries. */
internal class NativeBroadcastFileAssembler(
    private val codec: NativeBroadcastCodec,
    storageDirectory: File,
    private val onProgress: (String) -> Unit = {}
) : java.io.Closeable {
    private data class Manifest(
        val name: String, val size: Long, val digest: String, val chunkSize: Int,
        val chunkCount: Int, val mediaKind: Int, val codecId: Int, val symbolRate: Int, val flags: Int
    )
    private data class Incoming(
        val senderId: ByteArray, val messageId: ByteArray, val manifest: Manifest,
        val partFile: File, val randomFile: RandomAccessFile, val received: BitSet,
        var updatedAt: Long, var lastRetryAt: Long = 0L, var retryCount: Int = 0, var retryCursor: Int = 0
    )
    private data class Waiting(
        val senderId: ByteArray, val messageId: ByteArray,
        var updatedAt: Long, var lastRetryAt: Long = 0L, var retryCount: Int = 0
    )

    private val partialDirectory = File(storageDirectory, "partial")
    private val receivedDirectory = File(storageDirectory, "received")
    private val incoming = LinkedHashMap<String, Incoming>()
    private val waitingManifest = LinkedHashMap<String, Waiting>()
    private val completed = LinkedHashMap<String, Long>()
    private val expiryMillis = 90_000L

    init {
        require(partialDirectory.exists() || partialDirectory.mkdirs()) { "Cannot create Broadcast partial directory" }
        require(receivedDirectory.exists() || receivedDirectory.mkdirs()) { "Cannot create Broadcast receive directory" }
        partialDirectory.listFiles()?.forEach { it.delete() }
    }

    @Synchronized
    fun accept(raw: NativeBroadcastFrame, now: Long = System.currentTimeMillis()): File? {
        require(raw.kind == NativeBroadcastCodec.KIND_FILE_META || raw.kind == NativeBroadcastCodec.KIND_FILE_CHUNK) {
            "Not a Broadcast file frame"
        }
        val frame = if (raw.hasFragmentHeader) raw else codec.unwrapLegacyFragment(raw)
        require(frame.fecId == NativeBroadcastCodec.FEC_ID_CONVOLUTIONAL) { "Unsupported Broadcast file FEC" }
        require(frame.fragmentFlags and NativeBroadcastCodec.FRAGMENT_FLAG_FHSS.inv() == 0) {
            "Unsupported Broadcast fragment flags"
        }
        expire(now)
        val key = key(frame.senderId, frame.messageId)
        if (completed.containsKey(key)) return null
        return when (frame.kind) {
            NativeBroadcastCodec.KIND_FILE_META -> acceptManifest(frame, key, now)
            else -> acceptChunk(frame, key, now)
        }
    }

    @Synchronized
    fun retryPackets(now: Long = System.currentTimeMillis()): List<ByteArray> {
        expire(now)
        val result = ArrayList<ByteArray>()
        waitingManifest.values.forEach { waiting ->
            if (waiting.retryCount >= 5 || now - waiting.updatedAt < 2_000L ||
                now - waiting.lastRetryAt < 5_000L) return@forEach
            result += codec.encodeRetryRequest(
                waiting.senderId, waiting.messageId, NativeBroadcastCodec.KIND_FILE_META, listOf(0),
                NativeBroadcastCodec.RETRY_NEED_HEADER
            )
            waiting.lastRetryAt = now
            waiting.retryCount++
        }
        incoming.values.forEach { state ->
            if (state.retryCount >= 128 || now - state.updatedAt < 5_000L ||
                now - state.lastRetryAt < 7_000L || state.received.cardinality() >= state.manifest.chunkCount) {
                return@forEach
            }
            val missing = ArrayList<Int>()
            var index = state.received.nextClearBit(state.retryCursor)
            while (index < state.manifest.chunkCount && missing.size < 96) {
                missing += index
                index = state.received.nextClearBit(index + 1)
            }
            state.retryCursor = if (index >= state.manifest.chunkCount) 0 else index
            if (missing.isNotEmpty()) {
                result += codec.encodeRetryRequest(
                    state.senderId, state.messageId, NativeBroadcastCodec.KIND_FILE_CHUNK, missing,
                    NativeBroadcastCodec.RETRY_NEED_HEADER or NativeBroadcastCodec.RETRY_NEED_DATA
                )
                state.lastRetryAt = now
                state.retryCount++
                onProgress("Requesting ${missing.size} missing Broadcast file chunk(s)")
            }
        }
        return result
    }

    @Synchronized
    override fun close() {
        incoming.values.forEach { state ->
            runCatching { state.randomFile.fd.sync() }
            runCatching { state.randomFile.close() }
        }
        incoming.clear()
        waitingManifest.clear()
    }

    private fun acceptManifest(frame: NativeBroadcastFrame, key: String, now: Long): File? {
        require(frame.index == 0 && frame.count == 1) { "Broadcast file manifest must be a single-fragment packet" }
        require(frame.hasFragmentHeader) { "Broadcast file manifest lacks an ECFH descriptor" }
        val manifest = parseManifest(frame)
        val previous = incoming[key]
        if (previous != null) {
            require(previous.manifest == manifest) { "Conflicting Broadcast manifest for transfer ID" }
            previous.updatedAt = now
            waitingManifest.remove(key)
            return null
        }
        require(incoming.size < 16) { "Too many simultaneous Broadcast file transfers" }
        require(incoming.values.sumOf { it.manifest.size } + manifest.size <= 128L * 1024 * 1024) {
            "Aggregate Broadcast partial-file storage limit exceeded"
        }
        val part = File(partialDirectory, "$key.part")
        val randomFile = RandomAccessFile(part, "rw")
        try {
            randomFile.setLength(manifest.size)
            incoming[key] = Incoming(
                frame.senderId.copyOf(), frame.messageId.copyOf(), manifest, part,
                randomFile, BitSet(manifest.chunkCount), now
            )
            waitingManifest.remove(key)
            onProgress("Receiving ${manifest.name} · ${manifest.size} bytes · SHA-256 verification enabled")
        } catch (failure: Exception) {
            runCatching { randomFile.close() }
            part.delete()
            throw failure
        }
        return null
    }

    private fun acceptChunk(frame: NativeBroadcastFrame, key: String, now: Long): File? {
        require(frame.hasFragmentHeader) { "Broadcast file chunk lacks an ECFH descriptor" }
        val state = incoming[key]
        if (state == null) {
            val waiting = waitingManifest[key]
            if (waiting == null) {
                require(waitingManifest.size < 64) { "Too many unmanifested Broadcast transfers" }
                waitingManifest[key] = Waiting(frame.senderId.copyOf(), frame.messageId.copyOf(), now)
            } else waiting.updatedAt = now
            return null
        }
        val meta = state.manifest
        require(frame.count == meta.chunkCount && frame.index in 0 until meta.chunkCount) {
            "Broadcast file chunk coordinates differ from manifest"
        }
        require(frame.mediaKind == meta.mediaKind && frame.codecId == meta.codecId &&
            frame.symbolRate == meta.symbolRate && frame.fragmentFlags == meta.flags) {
            "Broadcast file chunk descriptor differs from manifest"
        }
        val expected = minOf(meta.chunkSize.toLong(), meta.size - frame.index.toLong() * meta.chunkSize).toInt()
        require(expected > 0 && frame.payload.size == expected) { "Broadcast file chunk length differs from manifest" }
        if (state.received[frame.index]) {
            val existing = ByteArray(expected)
            state.randomFile.seek(frame.index.toLong() * meta.chunkSize)
            state.randomFile.readFully(existing)
            require(existing.contentEquals(frame.payload)) { "Duplicate Broadcast chunk has conflicting bytes" }
            state.updatedAt = now
            return null
        }
        state.randomFile.seek(frame.index.toLong() * meta.chunkSize)
        state.randomFile.write(frame.payload)
        state.received.set(frame.index)
        state.updatedAt = now
        onProgress("Receiving ${meta.name} · ${state.received.cardinality()}/${meta.chunkCount} chunks")
        if (state.received.cardinality() != meta.chunkCount) return null

        state.randomFile.fd.sync()
        state.randomFile.close()
        if (state.partFile.length() != meta.size || sha256(state.partFile) != meta.digest) {
            incoming.remove(key)
            state.partFile.delete()
            throw IllegalArgumentException("Broadcast file SHA-256 or size verification failed")
        }
        val destination = uniqueDestination(meta.name)
        try {
            Files.move(state.partFile.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            require(state.partFile.renameTo(destination)) { "Could not commit received Broadcast file" }
        }
        incoming.remove(key)
        waitingManifest.remove(key)
        completed[key] = now
        while (completed.size > 512) completed.remove(completed.keys.first())
        onProgress("Received ${destination.name} · ${destination.length()} bytes · SHA-256 verified")
        return destination
    }

    private fun parseManifest(frame: NativeBroadcastFrame): Manifest {
        val raw = frame.payload
        val jsonBytes = if (raw.isNotEmpty() && raw[0] == 'Z'.code.toByte()) {
            inflate(raw.copyOfRange(1, raw.size), 4096)
        } else raw
        val json = JSONObject(String(jsonBytes, Charsets.UTF_8))
        val name = safeName(json.getString("n"))
        val sizeValue = json.get("s")
        val chunkValue = json.get("c")
        val countValue = json.get("t")
        require(sizeValue is Number && chunkValue is Number && countValue is Number) {
            "Broadcast manifest numeric fields must be integers"
        }
        val size = (sizeValue as Number).toLong()
        val chunkSize = (chunkValue as Number).toInt()
        val count = (countValue as Number).toInt()
        require(size in 1..NativeBroadcastCodec.MAX_FILE_BYTES.toLong()) {
            "Broadcast file exceeds the 64 MiB receiver limit"
        }
        require(chunkSize in 1..(NativeBroadcastCodec.MAX_FRAGMENT_PAYLOAD - 42)) {
            "Broadcast file chunk size is invalid"
        }
        require(count in 1..65_535 && count.toLong() == (size + chunkSize - 1) / chunkSize) {
            "Broadcast file chunk layout is inconsistent"
        }
        val digest = json.getString("h")
        require(digest.matches(Regex("[0-9a-f]{64}"))) { "Broadcast file SHA-256 is invalid" }
        require(frame.mediaKind in NativeBroadcastCodec.MEDIA_FILE..NativeBroadcastCodec.MEDIA_VOICE)
        require(frame.codecId in NativeBroadcastCodec.VOICE_CODEC_NONE..NativeBroadcastCodec.VOICE_CODEC2_1300)
        if (frame.mediaKind == NativeBroadcastCodec.MEDIA_VOICE) {
            require(name.lowercase().endsWith(".ecv") && frame.codecId != NativeBroadcastCodec.VOICE_CODEC_NONE) {
                "Broadcast voice manifest must describe a supported ECV file"
            }
        } else {
            require(frame.codecId == NativeBroadcastCodec.VOICE_CODEC_NONE) {
                "Non-voice Broadcast file cannot specify a voice codec"
            }
        }
        require(frame.symbolRate in setOf(100, 200, 400, 800)) { "Unsupported Broadcast file baud rate" }
        return Manifest(
            name, size, digest, chunkSize, count, frame.mediaKind, frame.codecId,
            frame.symbolRate, frame.fragmentFlags
        )
    }

    private fun inflate(data: ByteArray, maximum: Int): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(data)
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count > 0) {
                    require(output.size() + count <= maximum) { "Broadcast manifest exceeds decompression limit" }
                    output.write(buffer, 0, count)
                } else {
                    require(!inflater.needsInput() && !inflater.needsDictionary()) {
                        "Truncated or invalid compressed Broadcast manifest"
                    }
                }
            }
            output.toByteArray()
        } catch (failure: DataFormatException) {
            throw IllegalArgumentException("Invalid compressed Broadcast manifest", failure)
        } finally { inflater.end() }
    }

    private fun safeName(value: String): String {
        require(value.isNotBlank() && value.length <= 200 && !value.contains('\u0000') &&
            !value.contains('/') && !value.contains('\\') && value != "." && value != "..") {
            "Unsafe Broadcast filename"
        }
        return value.replace(Regex("[^\\p{L}\\p{N}_.() \\-\\[\\]]"), "_").trim(' ', '.')
            .also { require(it.isNotBlank()) { "Broadcast filename is empty after sanitization" } }
    }

    private fun uniqueDestination(name: String): File {
        var target = File(receivedDirectory, name)
        if (!target.exists()) return target
        val extension = target.extension.takeIf { it.isNotBlank() }?.let { ".$it" } ?: ""
        val stem = target.name.removeSuffix(extension)
        var suffix = 1
        while (target.exists()) { target = File(receivedDirectory, "$stem ($suffix)$extension"); suffix++ }
        return target
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun expire(now: Long) {
        incoming.entries.toList().forEach { (key, state) ->
            if (now - state.updatedAt > expiryMillis) {
                runCatching { state.randomFile.close() }
                state.partFile.delete()
                incoming.remove(key)
            }
        }
        waitingManifest.entries.removeAll { now - it.value.updatedAt > expiryMillis }
        completed.entries.removeAll { now - it.value > expiryMillis * 2 }
    }

    private fun key(sender: ByteArray, message: ByteArray): String =
        sender.joinToString("") { "%02x".format(it.toInt() and 0xff) } + "-" +
            message.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
