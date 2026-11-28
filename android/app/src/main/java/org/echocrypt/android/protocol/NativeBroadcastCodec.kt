package org.echocrypt.android.protocol

import org.bouncycastle.crypto.digests.Blake2sDigest
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.LinkedHashMap
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Android port of core/broadcast.py ECBR v1/v2 framing.
 * The compatibility key is public: Broadcast has no confidentiality or authenticated sender identity.
 */
internal data class NativeBroadcastFrame(
    val kind: Int,
    val senderId: ByteArray,
    val messageId: ByteArray,
    val index: Int,
    val count: Int,
    val payload: ByteArray,
    val mediaKind: Int = 0,
    val codecId: Int = 0,
    val fecId: Int = NativeBroadcastCodec.FEC_ID_CONVOLUTIONAL,
    val symbolRate: Int = 0,
    val fragmentFlags: Int = 0,
    val hasFragmentHeader: Boolean = false
)

internal data class NativeBroadcastRetryRequest(
    val targetSenderId: ByteArray,
    val targetMessageId: ByteArray,
    val targetKind: Int,
    val flags: Int,
    val indices: List<Int>
)

internal data class NativeBroadcastFragmentDescriptor(
    val mediaKind: Int, val codecId: Int, val fecId: Int,
    val index: Int, val count: Int, val payloadLength: Int,
    val symbolRate: Int, val flags: Int
)

internal class NativeBroadcastCodec(senderId: ByteArray? = null) {
    companion object {
        const val MAX_PACKET_BYTES = 1024
        const val HEADER_BYTES = 32
        const val TAG_BYTES = 16
        const val CRC_BYTES = 4
        const val MAX_FRAGMENT_PAYLOAD = MAX_PACKET_BYTES - HEADER_BYTES - TAG_BYTES - CRC_BYTES
        const val MAX_FRAGMENTS = 128
        const val FILE_CHUNK_BYTES = 512
        const val MAX_FILE_BYTES = FILE_CHUNK_BYTES * 65_535
        const val KIND_TEXT = 1
        const val KIND_FILE_META = 2
        const val KIND_FILE_CHUNK = 3
        const val KIND_RETRY_REQUEST = 4
        const val KIND_VOICE = 5
        const val KIND_VOICE_FRAME = 6
        const val MEDIA_FILE = 0
        const val MEDIA_VOICE = 1
        const val VOICE_CODEC_NONE = 0
        const val VOICE_CODEC_IMA_ADPCM = 1
        const val VOICE_CODEC2_700C = 2
        const val VOICE_CODEC2_1300 = 3
        const val FEC_ID_CONVOLUTIONAL = 3
        const val FRAGMENT_FLAG_FHSS = 0x01
        const val RETRY_NEED_HEADER = 0x01
        const val RETRY_NEED_DATA = 0x02
        private const val VERSION = 1
        private const val VERSION_ECFH = 2
        private const val FRAGMENT_BASE_BYTES = 17
        private const val FRAGMENT_BYTES = 21
        private const val FRAGMENT_ENVELOPE_BYTES = 42
        private const val MAX_RETRY_INDICES = 96
        private const val KEY_DOMAIN = "ECHO-CRYPT/BROADCAST/PUBLIC-COMPATIBILITY-TRANSFORM/v1"
        private const val NONCE_DOMAIN = "ECHO-CRYPT/BROADCAST/NONCE/v1"
        private val MAGIC = byteArrayOf(0x45, 0x43, 0x42, 0x52)
        private val FRAGMENT_MAGIC = byteArrayOf(0x45, 0x43, 0x46, 0x48)
        private val RETRY_MAGIC = byteArrayOf(0x45, 0x52, 0x51, 0x32)
        private val PUBLIC_KEY = MessageDigest.getInstance("SHA-256").digest(KEY_DOMAIN.toByteArray(Charsets.UTF_8))
        private val RANDOM = SecureRandom()
        private val FRAGMENT_RATES = setOf(100, 200, 400, 800)
    }

    val senderId: ByteArray = (senderId ?: ByteArray(8).also(RANDOM::nextBytes)).copyOf()

    init { require(this.senderId.size == 8) { "Broadcast sender ID must be exactly 8 bytes" } }

    fun encodeText(text: String, messageId: ByteArray? = null): List<ByteArray> {
        require(text.isNotEmpty()) { "Broadcast text must not be empty" }
        val id = (messageId ?: ByteArray(8).also(RANDOM::nextBytes)).copyOf()
        require(id.size == 8) { "Broadcast message ID must be exactly 8 bytes" }
        val fragments = splitUtf8(text, MAX_FRAGMENT_PAYLOAD)
        require(fragments.size <= MAX_FRAGMENTS) { "Broadcast text exceeds the Android fragment limit" }
        return fragments.mapIndexed { index, fragment ->
            encodeFrame(KIND_TEXT, id, index, fragments.size, fragment)
        }
    }

    fun prepareFile(source: File, requestedName: String = source.name, symbolRate: Int = 800): NativeBroadcastFilePlan {
        require(source.isFile && source.canRead()) { "Selected Broadcast file is not readable" }
        require(symbolRate in FRAGMENT_RATES) { "Broadcast file transfer supports 100, 200, 400 or 800 baud" }
        val name = safeFileName(requestedName)
        val size = source.length()
        require(size in 1..MAX_FILE_BYTES.toLong()) { "Broadcast files must be between 1 byte and 64 MiB" }
        val digest = sha256(source)
        val chunkSize = minOf(FILE_CHUNK_BYTES, MAX_FRAGMENT_PAYLOAD - FRAGMENT_ENVELOPE_BYTES)
        val count = ((size + chunkSize - 1) / chunkSize).toInt()
        require(count in 1..65_535) { "Broadcast file has too many fragments" }
        val (mediaKind, codecId) = detectVoiceCodec(source, name)
        val manifest = JSONObject()
            .put("n", name).put("s", size).put("h", digest).put("c", chunkSize).put("t", count)
            .toString().toByteArray(Charsets.UTF_8)
        val payload = byteArrayOf('Z'.code.toByte()) + zlibCompress(manifest)
        require(payload.size <= MAX_FRAGMENT_PAYLOAD - FRAGMENT_ENVELOPE_BYTES) {
            "Broadcast file manifest exceeds a modem frame"
        }
        val id = ByteArray(8).also(RANDOM::nextBytes)
        val descriptor = NativeBroadcastFragmentDescriptor(
            mediaKind, codecId, FEC_ID_CONVOLUTIONAL, 0, 1, payload.size, symbolRate, 0
        )
        val metaPacket = encodeFrame(KIND_FILE_META, id, 0, 1, payload, descriptor)
        return NativeBroadcastFilePlan(
            this, source, name, size, digest, chunkSize, count, id,
            symbolRate, mediaKind, codecId, metaPacket
        )
    }

    internal fun encodeFileChunk(plan: NativeBroadcastFilePlan, index: Int): ByteArray {
        require(index in 0 until plan.chunkCount) { "Broadcast file chunk index is out of range" }
        val offset = index.toLong() * plan.chunkSize
        val length = minOf(plan.chunkSize.toLong(), plan.size - offset).toInt()
        require(length > 0) { "Broadcast file chunk is empty" }
        val bytes = ByteArray(length)
        RandomAccessFile(plan.source, "r").use { file ->
            file.seek(offset)
            file.readFully(bytes)
        }
        val descriptor = NativeBroadcastFragmentDescriptor(
            plan.mediaKind, plan.codecId, FEC_ID_CONVOLUTIONAL, index,
            plan.chunkCount, length, plan.symbolRate, 0
        )
        return encodeFrame(KIND_FILE_CHUNK, plan.messageId, index, plan.chunkCount, bytes, descriptor)
    }

    fun encodeRetryRequest(
        targetSenderId: ByteArray, targetMessageId: ByteArray, targetKind: Int,
        missingIndices: List<Int>,
        requestFlags: Int = if (targetKind == KIND_FILE_META) RETRY_NEED_HEADER else RETRY_NEED_HEADER or RETRY_NEED_DATA
    ): ByteArray {
        require(targetSenderId.size == 8 && targetMessageId.size == 8) { "Retry target IDs must be exactly 8 bytes" }
        require(targetKind in KIND_TEXT..KIND_VOICE_FRAME && targetKind != KIND_RETRY_REQUEST) {
            "Invalid retry target type"
        }
        require(requestFlags != 0 && requestFlags and (RETRY_NEED_HEADER or RETRY_NEED_DATA).inv() == 0) {
            "Invalid retry request flags"
        }
        require(targetKind != KIND_FILE_META || requestFlags and RETRY_NEED_DATA == 0) {
            "Manifest retry request cannot ask for data payloads"
        }
        val selected = missingIndices.distinct().sorted()
        require(selected.isNotEmpty() && selected.all { it in 0..65_535 }) {
            "Invalid retry-request fragment list"
        }
        val bounded = selected.take(MAX_RETRY_INDICES)
        val body = ByteBuffer.allocate(22 + bounded.size * 2).order(ByteOrder.BIG_ENDIAN)
            .put(RETRY_MAGIC).put(targetSenderId).put(targetMessageId)
            .put(targetKind.toByte()).put(requestFlags.toByte()).putShort(bounded.size.toShort())
            .apply { bounded.forEach { putShort(it.toShort()) } }.array()
        return encodeFrame(KIND_RETRY_REQUEST, ByteArray(8).also(RANDOM::nextBytes), 0, 1, body)
    }

    fun parseRetryRequest(frame: NativeBroadcastFrame): NativeBroadcastRetryRequest {
        require(frame.kind == KIND_RETRY_REQUEST && frame.index == 0 && frame.count == 1) {
            "Not a Broadcast retry-request frame"
        }
        val payload = frame.payload
        require(payload.size >= 22 && payload.copyOfRange(0, 4).contentEquals(RETRY_MAGIC)) {
            "Malformed or unsupported Broadcast retry request"
        }
        val b = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).apply { position(4) }
        val targetSender = ByteArray(8).also(b::get)
        val targetMessage = ByteArray(8).also(b::get)
        val kind = b.get().toInt() and 0xff
        val flags = b.get().toInt() and 0xff
        val count = b.short.toInt() and 0xffff
        require(kind in KIND_TEXT..KIND_VOICE_FRAME && kind != KIND_RETRY_REQUEST) {
            "Unknown retry-request target type"
        }
        require(count in 1..4096 && b.remaining() == count * 2) {
            "Malformed Broadcast retry-request index list"
        }
        require(flags != 0 && flags and (RETRY_NEED_HEADER or RETRY_NEED_DATA).inv() == 0) {
            "Malformed Broadcast retry-request flags"
        }
        require(kind != KIND_FILE_META || flags and RETRY_NEED_DATA == 0) {
            "Manifest retry request contains an invalid data flag"
        }
        val indices = List(count) { b.short.toInt() and 0xffff }
        return NativeBroadcastRetryRequest(targetSender, targetMessage, kind, flags, indices)
    }

    fun decode(packet: ByteArray): NativeBroadcastFrame {
        require(packet.size in (HEADER_BYTES + TAG_BYTES + CRC_BYTES)..MAX_PACKET_BYTES) {
            "Broadcast packet length is invalid"
        }
        val header = packet.copyOfRange(0, HEADER_BYTES)
        val b = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val magic = ByteArray(4).also(b::get)
        val version = b.get().toInt() and 0xff
        val kind = b.get().toInt() and 0xff
        val flags = b.get().toInt() and 0xff
        val reserved = b.get().toInt() and 0xff
        val sender = ByteArray(8).also(b::get)
        val messageId = ByteArray(8).also(b::get)
        val index = b.short.toInt() and 0xffff
        val count = b.short.toInt() and 0xffff
        val encryptedLength = b.int
        require(magic.contentEquals(MAGIC) && version in VERSION..VERSION_ECFH) {
            "Unsupported Broadcast packet version"
        }
        require(kind in KIND_TEXT..KIND_VOICE_FRAME) { "Unknown Broadcast packet type" }
        require(flags == 0 && reserved == 0) { "Unsupported Broadcast header flags" }
        require(count in 1..65_535 && index < count && encryptedLength >= TAG_BYTES) {
            "Invalid Broadcast packet coordinates or encrypted length"
        }

        val descriptorBytes: ByteArray?
        val descriptor: NativeBroadcastFragmentDescriptor?
        val encryptedStart: Int
        val encryptedEnd: Int
        if (version == VERSION_ECFH) {
            val expectedSize = HEADER_BYTES + FRAGMENT_BYTES + encryptedLength + FRAGMENT_BYTES + CRC_BYTES
            require(packet.size == expectedSize) { "Broadcast packet size does not match its ECFH descriptors" }
            val first = packet.copyOfRange(HEADER_BYTES, HEADER_BYTES + FRAGMENT_BYTES)
            val secondStart = HEADER_BYTES + FRAGMENT_BYTES + encryptedLength
            val second = packet.copyOfRange(secondStart, secondStart + FRAGMENT_BYTES)
            val firstDescriptor = parseDescriptor(first)
            val secondDescriptor = parseDescriptor(second)
            require(firstDescriptor == null || secondDescriptor == null || firstDescriptor == secondDescriptor) {
                "Duplicated ECFH descriptors disagree"
            }
            descriptor = firstDescriptor ?: secondDescriptor
                ?: throw IllegalArgumentException("Both Broadcast ECFH descriptors are invalid")
            require(descriptor.index == index && descriptor.count == count &&
                descriptor.payloadLength == encryptedLength - TAG_BYTES) {
                "ECFH descriptor differs from the outer packet header"
            }
            descriptorBytes = if (firstDescriptor != null) first else second
            encryptedStart = HEADER_BYTES + FRAGMENT_BYTES
            encryptedEnd = encryptedStart + encryptedLength
        } else {
            require(packet.size == HEADER_BYTES + encryptedLength + CRC_BYTES) {
                "Broadcast packet size does not match its header"
            }
            descriptor = null
            descriptorBytes = null
            encryptedStart = HEADER_BYTES
            encryptedEnd = encryptedStart + encryptedLength
        }

        val crcInput = if (descriptorBytes == null) {
            packet.copyOfRange(0, encryptedEnd)
        } else {
            header + descriptorBytes + packet.copyOfRange(encryptedStart, encryptedEnd)
        }
        val crc = CRC32().apply { update(crcInput) }.value
        val crcOffset = packet.size - CRC_BYTES
        val receivedCrc = ByteBuffer.wrap(packet, crcOffset, CRC_BYTES)
            .order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
        require(crc == receivedCrc) { "Broadcast transport CRC mismatch" }
        val encrypted = packet.copyOfRange(encryptedStart, encryptedEnd)
        val aad = if (descriptorBytes == null) header else header + descriptorBytes
        val plaintext = NativeCrypto.chacha20Poly1305Decrypt(
            PUBLIC_KEY, nonce(sender, messageId, kind, index), encrypted, aad
        )
        return NativeBroadcastFrame(
            kind, sender, messageId, index, count, plaintext,
            descriptor?.mediaKind ?: MEDIA_FILE,
            descriptor?.codecId ?: VOICE_CODEC_NONE,
            descriptor?.fecId ?: FEC_ID_CONVOLUTIONAL,
            descriptor?.symbolRate ?: 0,
            descriptor?.flags ?: 0,
            descriptor != null
        )
    }

    fun unwrapLegacyFragment(frame: NativeBroadcastFrame): NativeBroadcastFrame {
        if (frame.hasFragmentHeader) return frame
        require(frame.kind == KIND_FILE_META || frame.kind == KIND_FILE_CHUNK ||
            frame.kind == KIND_VOICE || frame.kind == KIND_VOICE_FRAME) {
            "Only media packets can carry a legacy ECFH envelope"
        }
        require(frame.payload.size >= FRAGMENT_ENVELOPE_BYTES) { "Truncated legacy ECFH envelope" }
        val first = frame.payload.copyOfRange(0, FRAGMENT_BYTES)
        val second = frame.payload.copyOfRange(frame.payload.size - FRAGMENT_BYTES, frame.payload.size)
        val a = parseDescriptor(first)
        val b = parseDescriptor(second)
        val descriptor = a ?: b ?: throw IllegalArgumentException("Both legacy ECFH descriptors are invalid")
        require(descriptor.index == frame.index && descriptor.count == frame.count) {
            "Legacy ECFH descriptor fragment coordinates differ"
        }
        val data = frame.payload.copyOfRange(FRAGMENT_BYTES, frame.payload.size - FRAGMENT_BYTES)
        require(data.size == descriptor.payloadLength) { "Legacy ECFH payload length mismatch" }
        return frame.copy(
            payload = data, mediaKind = descriptor.mediaKind, codecId = descriptor.codecId,
            fecId = descriptor.fecId, symbolRate = descriptor.symbolRate,
            fragmentFlags = descriptor.flags, hasFragmentHeader = true
        )
    }

    private fun encodeFrame(
        kind: Int, messageId: ByteArray, index: Int, count: Int,
        payload: ByteArray, descriptor: NativeBroadcastFragmentDescriptor? = null
    ): ByteArray {
        require(messageId.size == 8 && index in 0..65_535 && count in 1..65_535 && index < count)
        require(kind in KIND_TEXT..KIND_VOICE_FRAME)
        val encryptedLength = payload.size + TAG_BYTES
        val version = if (descriptor == null) VERSION else VERSION_ECFH
        val header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
            .put(MAGIC).put(version.toByte()).put(kind.toByte()).put(0.toByte()).put(0.toByte())
            .put(senderId).put(messageId).putShort(index.toShort()).putShort(count.toShort())
            .putInt(encryptedLength).array()
        val descriptorBytes = descriptor?.let(::encodeDescriptor)
        val aad = if (descriptorBytes == null) header else header + descriptorBytes
        val encrypted = NativeCrypto.chacha20Poly1305Encrypt(
            PUBLIC_KEY, nonce(senderId, messageId, kind, index), payload, aad
        )
        val body = if (descriptorBytes == null) header + encrypted
            else header + descriptorBytes + encrypted + descriptorBytes
        val crcInput = if (descriptorBytes == null) body else header + descriptorBytes + encrypted
        val checksum = CRC32().apply { update(crcInput) }.value
        val packet = body + ByteBuffer.allocate(CRC_BYTES).order(ByteOrder.BIG_ENDIAN)
            .putInt(checksum.toInt()).array()
        require(packet.size <= MAX_PACKET_BYTES) { "Broadcast packet exceeds ECF3 modem payload limit" }
        return packet
    }

    private fun encodeDescriptor(v: NativeBroadcastFragmentDescriptor): ByteArray {
        require(v.mediaKind in MEDIA_FILE..MEDIA_VOICE && v.codecId in VOICE_CODEC_NONE..VOICE_CODEC2_1300)
        require(v.fecId == FEC_ID_CONVOLUTIONAL && v.symbolRate in FRAGMENT_RATES)
        require(v.flags and FRAGMENT_FLAG_FHSS.inv() == 0)
        val base = ByteBuffer.allocate(FRAGMENT_BASE_BYTES).order(ByteOrder.BIG_ENDIAN)
            .put(FRAGMENT_MAGIC).put(1.toByte()).put(v.mediaKind.toByte()).put(v.codecId.toByte())
            .put(v.fecId.toByte()).putShort(v.index.toShort()).putShort(v.count.toShort())
            .putShort(v.payloadLength.toShort()).putShort(v.symbolRate.toShort()).put(v.flags.toByte()).array()
        val crc = CRC32().apply { update(base) }.value
        return base + ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc.toInt()).array()
    }

    private fun parseDescriptor(raw: ByteArray): NativeBroadcastFragmentDescriptor? = runCatching {
        require(raw.size == FRAGMENT_BYTES)
        val base = raw.copyOfRange(0, FRAGMENT_BASE_BYTES)
        val expected = CRC32().apply { update(base) }.value
        val received = ByteBuffer.wrap(raw, FRAGMENT_BASE_BYTES, 4)
            .order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
        require(expected == received)
        val b = ByteBuffer.wrap(base).order(ByteOrder.BIG_ENDIAN)
        val magic = ByteArray(4).also(b::get)
        val version = b.get().toInt() and 0xff
        val media = b.get().toInt() and 0xff
        val codec = b.get().toInt() and 0xff
        val fec = b.get().toInt() and 0xff
        val index = b.short.toInt() and 0xffff
        val count = b.short.toInt() and 0xffff
        val length = b.short.toInt() and 0xffff
        val rate = b.short.toInt() and 0xffff
        val flags = b.get().toInt() and 0xff
        require(magic.contentEquals(FRAGMENT_MAGIC) && version == 1)
        require(media in MEDIA_FILE..MEDIA_VOICE && codec in VOICE_CODEC_NONE..VOICE_CODEC2_1300)
        require(fec == FEC_ID_CONVOLUTIONAL && count in 1..65_535 && index < count)
        require(length in 0..MAX_PACKET_BYTES && rate in FRAGMENT_RATES)
        require(flags and FRAGMENT_FLAG_FHSS.inv() == 0)
        NativeBroadcastFragmentDescriptor(media, codec, fec, index, count, length, rate, flags)
    }.getOrNull()

    private fun nonce(sender: ByteArray, messageId: ByteArray, kind: Int, index: Int): ByteArray {
        val material = NONCE_DOMAIN.toByteArray(Charsets.UTF_8) + sender + messageId +
            byteArrayOf(kind.toByte()) +
            ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(index.toShort()).array()
        val digest = Blake2sDigest(96)
        digest.update(material, 0, material.size)
        return ByteArray(12).also { digest.doFinal(it, 0) }
    }

    private fun splitUtf8(text: String, maximumBytes: Int): List<ByteArray> {
        val chunks = mutableListOf<ByteArray>()
        var current = ByteArrayOutputStream()
        var offset = 0
        while (offset < text.length) {
            val codePoint = text.codePointAt(offset)
            val encoded = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8)
            if (current.size() + encoded.size > maximumBytes && current.size() > 0) {
                chunks += current.toByteArray()
                current = ByteArrayOutputStream()
            }
            require(encoded.size <= maximumBytes) { "UTF-8 code point exceeds Broadcast fragment capacity" }
            current.write(encoded)
            offset += Character.charCount(codePoint)
        }
        if (current.size() > 0 || chunks.isEmpty()) chunks += current.toByteArray()
        return chunks
    }

    private fun safeFileName(value: String): String {
        require(value.isNotBlank() && value.length <= 200 && !value.contains('\u0000') &&
            !value.contains('/') && !value.contains('\\') && value != "." && value != "..") {
            "Unsafe Broadcast filename"
        }
        return value.replace(Regex("[^\\p{L}\\p{N}_.() \\-\\[\\]]"), "_").trim(' ', '.')
            .also { require(it.isNotBlank()) { "Broadcast filename is empty after sanitization" } }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun detectVoiceCodec(file: File, name: String): Pair<Int, Int> {
        if (!name.lowercase().endsWith(".ecv")) return MEDIA_FILE to VOICE_CODEC_NONE
        val magic = ByteArray(4)
        file.inputStream().use { input -> require(input.read(magic) == 4) { "Truncated ECV voice file" } }
        val codec = when (String(magic, Charsets.US_ASCII)) {
            "ECV1" -> VOICE_CODEC_IMA_ADPCM
            "ECV2" -> VOICE_CODEC2_700C
            "ECV3" -> VOICE_CODEC2_1300
            else -> throw IllegalArgumentException("Unknown ECV voice file format")
        }
        return MEDIA_VOICE to codec
    }

    private fun zlibCompress(input: ByteArray): ByteArray {
        val deflater = Deflater(9)
        return try {
            deflater.setInput(input); deflater.finish()
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(512)
            while (!deflater.finished()) {
                val n = deflater.deflate(buffer)
                require(n > 0 || deflater.finished()) { "Could not compress Broadcast manifest" }
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        } finally { deflater.end() }
    }
}

internal class NativeBroadcastFilePlan internal constructor(
    private val codec: NativeBroadcastCodec,
    val source: File,
    val fileName: String,
    val size: Long,
    val sha256: String,
    val chunkSize: Int,
    val chunkCount: Int,
    val messageId: ByteArray,
    val symbolRate: Int,
    val mediaKind: Int,
    val codecId: Int,
    val metadataPacket: ByteArray
) {
    fun chunkPacket(index: Int): ByteArray = codec.encodeFileChunk(this, index)
}

/** Bounded, duplicate-safe, out-of-order text reassembly. */
internal class NativeBroadcastAssembler {
    private data class Partial(
        val count: Int, val fragments: MutableMap<Int, ByteArray> = mutableMapOf(), var updatedAt: Long
    )
    private val partials = LinkedHashMap<String, Partial>()
    private val completed = LinkedHashMap<String, Long>()
    private val maximumPendingMessages = 64
    private val maximumTotalBytes = 256 * 1024
    private val expiryMillis = 90_000L

    @Synchronized
    fun accept(frame: NativeBroadcastFrame, nowMillis: Long = System.currentTimeMillis()): String? {
        require(frame.kind == NativeBroadcastCodec.KIND_TEXT) { "Not a Broadcast text frame" }
        expire(nowMillis)
        require(frame.count in 1..NativeBroadcastCodec.MAX_FRAGMENTS && frame.index in 0 until frame.count)
        val key = hex(frame.senderId) + ":" + hex(frame.messageId)
        if (completed.containsKey(key)) return null
        var partial = partials[key]
        if (partial == null) {
            if (partials.size >= maximumPendingMessages) partials.remove(partials.keys.first())
            partial = Partial(frame.count, updatedAt = nowMillis)
            partials[key] = partial
        }
        require(partial.count == frame.count) { "Broadcast fragment count changed within a message" }
        val previous = partial.fragments[frame.index]
        require(previous == null || previous.contentEquals(frame.payload)) {
            "Broadcast fragment index was reused with different data"
        }
        if (previous == null) partial.fragments[frame.index] = frame.payload.copyOf()
        partial.updatedAt = nowMillis
        val used = partials.values.sumOf { partial -> partial.fragments.values.sumOf { bytes -> bytes.size } }
        if (used > maximumTotalBytes) {
            partials.remove(key)
            throw IllegalArgumentException("Broadcast reassembly memory limit exceeded")
        }
        if (partial.fragments.size != partial.count) return null
        val output = ByteArrayOutputStream()
        for (index in 0 until partial.count) output.write(checkNotNull(partial.fragments[index]))
        val bytes = output.toByteArray()
        require(bytes.size <= 16 * 1024) { "Broadcast text exceeds the message size limit" }
        val text = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        partials.remove(key)
        completed[key] = nowMillis
        while (completed.size > 256) completed.remove(completed.keys.first())
        return text
    }

    @Synchronized fun expire(nowMillis: Long = System.currentTimeMillis()) {
        partials.entries.removeAll { nowMillis - it.value.updatedAt > expiryMillis }
        completed.entries.removeAll { nowMillis - it.value > expiryMillis * 2 }
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
