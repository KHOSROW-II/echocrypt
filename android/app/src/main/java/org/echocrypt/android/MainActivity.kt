package org.echocrypt.android

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import org.echocrypt.android.audio.AndroidAudioEngine
import org.echocrypt.android.audio.DuplexAudioSession
import org.echocrypt.android.protocol.NativeDirectTransport
import org.echocrypt.android.protocol.NativeBroadcastTransport
import org.echocrypt.android.protocol.NativeModem
import org.echocrypt.android.protocol.NativeStreamReceiver
import org.echocrypt.android.protocol.PcmChunkSequenceGuard
import org.echocrypt.android.protocol.ReliablePacketLayer
import org.echocrypt.android.protocol.TrustedPeersStore
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private val Background = Color(0xFF090C12)
private val Panel = Color(0xFF151D29)
private val Gold = Color(0xFFE5B85C)
private val Muted = Color(0xFF8995A7)

class MainActivity : ComponentActivity() {
    private val engine = AndroidAudioEngine()
    @Volatile private var duplexSession: DuplexAudioSession? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val receiveDroppedChunks = AtomicLong(0L)
    // Only a few recent PCM chunks are useful. Drop the oldest queued chunk rather
    // than letting stale audio accumulate for >1 second under decoder pressure.
    private val receiveExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4),
        java.util.concurrent.RejectedExecutionHandler { task, pool ->
            if (pool.isShutdown) {
                receiveDroppedChunks.incrementAndGet()
            } else {
                if (pool.queue.poll() != null) receiveDroppedChunks.incrementAndGet()
                if (!pool.isShutdown && !pool.queue.offer(task)) receiveDroppedChunks.incrementAndGet()
            }
        }
    )
    private val streamReceiver = NativeStreamReceiver(symbolRatesProvider = {
        val configured = mutableSetOf<Int>()
        if (::broadcastTransport.isInitialized && broadcastTransport.isJoined &&
            ::settingsStore.isInitialized) {
            configured.add(settingsStore.load().broadcastSymbolRate)
        }
        if (::directTransport.isInitialized && directTransport.isActive) {
            configured.add(directTransport.receiveSymbolRate)
        }
        // Preserve selected profiles for diagnostics/idle acquisition, but avoid
        // scanning unrelated rates while a real transport is active.
        if (configured.isEmpty() && ::settingsStore.isInitialized) {
            val settings = settingsStore.load()
            configured.add(settings.broadcastSymbolRate)
            configured.add(settings.directSymbolRate)
        }
        if (configured.isEmpty()) setOf(800) else configured
    })
    // These fields are owned by the single receive worker.
    private var decoderGeneration = -1L
    private var rxStatsWindowStartMs = 0L
    private var rxStatsChunks = 0L
    private var rxStatsTotalMs = 0L
    private var rxStatsMaxMs = 0L
    private var rxStatsLastDrops = 0L
    private var lastRxOverrunLogMs = 0L
    private val chunkSequence = AtomicLong(0L)
    private val sequenceGuard = PcmChunkSequenceGuard()
    private val audioGeneration = AtomicLong(0L)
    private val audioErrorGeneration = AtomicLong(-1L)
    private lateinit var directTransport: NativeDirectTransport
    private lateinit var broadcastTransport: NativeBroadcastTransport
    private lateinit var settingsStore: EchocryptSettingsStore
    @Volatile private var lastLoggedDirectStatus = ""
    private var broadcastJoined by mutableStateOf(false)
    private var broadcastSending by mutableStateOf(false)
    private var broadcastStatus by mutableStateOf("NOT JOINED")
    private var broadcastError by mutableStateOf<String?>(null)
    private val broadcastMessages = mutableStateListOf<String>()
    private val reliabilityHandler = Handler(Looper.getMainLooper())
    private val reliabilityTicker = object : Runnable {
        override fun run() {
            if (::directTransport.isInitialized || ::broadcastTransport.isInitialized) {
                executor.execute {
                    if (::directTransport.isInitialized && directTransport.isActive) runCatching { directTransport.tick() }
                    if (::broadcastTransport.isInitialized) runCatching { broadcastTransport.tick() }
                }
            }
            reliabilityHandler.postDelayed(this, 1_000L)
        }
    }

    private var lastReceivedFile by mutableStateOf<File?>(null)
    private var directStatus by mutableStateOf("IDLE")
    private var directError by mutableStateOf<String?>(null)
    private val directMessages = mutableStateListOf<String>()
    private var trustedPeers by mutableStateOf<List<TrustedPeersStore.TrustedPeer>>(emptyList())
    private var permissionResult: ((Boolean) -> Unit)? = null
    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        permissionResult?.invoke(it); permissionResult = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppEventLog.initialize(applicationContext)
        settingsStore = EchocryptSettingsStore(applicationContext)
        val initialSettings = settingsStore.load()
        directTransport = NativeDirectTransport(
            context = applicationContext,
            settingsProvider = { settingsStore.load() },
            enqueueAudio = { samples -> duplexSession?.enqueuePlayback(samples) == true },
            onStateChanged = { value ->
                if (value != lastLoggedDirectStatus) {
                    AppEventLog.record("DIRECT_STATE", value)
                    lastLoggedDirectStatus = value
                }
                runOnUiThread { directStatus = value }
            },
            onTextReceived = { value ->
                AppEventLog.record("DIRECT_RX_TEXT", "utf8Bytes=" + value.toByteArray(Charsets.UTF_8).size)
                runOnUiThread { addDirectMessage("Peer: $value") }
            },
            onError = { value ->
                AppEventLog.record("DIRECT_ERROR", value)
                runOnUiThread { directError = value }
            },
            onFileReceived = { file -> runOnUiThread {
                lastReceivedFile = file
                addDirectMessage("File received: ${file.name} · ${file.length()} bytes · app storage")
            } }
        )
        broadcastTransport = NativeBroadcastTransport(
            enqueueAudio = { samples, onPlayed ->
                duplexSession?.enqueuePlayback(samples, onPlayed, groupId = "broadcast") == true
            },
            cancelAudioPlayback = { duplexSession?.cancelPlaybackGroup("broadcast") ?: 0 },
            symbolRateProvider = { settingsStore.load().broadcastSymbolRate },
            onSendStateChanged = { value -> runOnUiThread { broadcastSending = value } },
            onTextReceived = { sender, text -> runOnUiThread { addBroadcastMessage(sender + ": " + text) } },
            onError = { value ->
                AppEventLog.record("BROADCAST_ERROR", value)
                runOnUiThread { broadcastError = value }
            },
            onStateChanged = { value -> runOnUiThread {
                broadcastStatus = value
                broadcastJoined = value.startsWith("JOINED")
            } },
            onFileReceived = { file ->
                runOnUiThread {
                    lastReceivedFile = file
                    addBroadcastMessage("File received: " + file.name + " · " + file.length() + " bytes")
                    broadcastStatus = "RECEIVED · " + file.name + " · SHA-256 verified"
                }
            },
            onFileProgress = { value -> runOnUiThread { broadcastStatus = value } },
            fileStorageDirectory = File(filesDir, "broadcast")
        )
        reliabilityHandler.postDelayed(reliabilityTicker, 1_000L)

        setContent {
            var appReady by remember { mutableStateOf(false) }
            var appSettings by remember { mutableStateOf(initialSettings) }
            val logDirectoryPath = remember { AppEventLog.directoryPath(applicationContext) }
            var listening by remember { mutableStateOf(false) }
            var audioTransition by remember { mutableStateOf(false) }
            var level by remember { mutableFloatStateOf(-90f) }
            var status by remember { mutableStateOf("READY") }
            var error by remember { mutableStateOf<String?>(null) }
            var outputError by remember { mutableStateOf<String?>(null) }
            var modemStatus by remember { mutableStateOf("No frame transmitted") }
            var receivedCount by remember { mutableIntStateOf(0) }
            var lastReceived by remember { mutableStateOf("No ECF3 frame received") }
            var receiveError by remember { mutableStateOf<String?>(null) }
            var effectsStatus by remember { mutableStateOf("AEC: unknown · Noise suppression: unknown") }

            LaunchedEffect(Unit) {
                executor.execute {
                    val restoredFile = runCatching { directTransport.latestReceivedFile() }.getOrNull()
                    val restoredPeers = runCatching { directTransport.trustedPeers() }.getOrDefault(emptyList())
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            lastReceivedFile = restoredFile
                            trustedPeers = restoredPeers
                            appReady = true
                            AppEventLog.record("APP_READY", "trustedPeers=" + restoredPeers.size + " receivedFile=" + (restoredFile != null))
                        }
                    }
                }
            }

            val saveReceivedFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri: Uri? ->
                val source = lastReceivedFile
                if (uri != null && source != null) {
                    executor.execute {
                        try {
                            val output = contentResolver.openOutputStream(uri)
                                ?: throw IllegalStateException("Cannot open destination")
                            output.use { stream -> source.inputStream().use { input -> input.copyTo(stream) } }
                            runOnUiThread { directError = null }
                        } catch (e: Exception) {
                            runOnUiThread { directError = e.message ?: "Could not export received file" }
                        }
                    }
                }
            }

            val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
                if (uri != null) {
                    directError = null
                    executor.execute {
                        var staged: File? = null
                        try {
                            val displayName = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                                ?: "received-file"
                            staged = File(cacheDir, "outgoing-${System.nanoTime()}.bin")
                            contentResolver.openInputStream(uri).use { input ->
                                requireNotNull(input) { "Cannot open selected file" }
                                FileOutputStream(staged).use { output ->
                                    val buffer = ByteArray(32 * 1024)
                                    var total = 0L
                                    while (true) {
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        total += read
                                        require(total <= org.echocrypt.android.protocol.NativeFileTransfer.MAX_FILE_BYTES) {
                                            "File exceeds the 10 MiB Android transfer limit"
                                        }
                                        output.write(buffer, 0, read)
                                    }
                                }
                            }
                            directTransport.startFileTransfer(staged, displayName)
                            staged = null
                        } catch (e: Exception) {
                            AppEventLog.record("FILE_PICKER_OR_TX_ERROR", e.message ?: e.javaClass.simpleName)
                            runOnUiThread { directError = e.message ?: "Could not start file transfer" }
                        } finally {
                            staged?.delete()
                        }
                    }
                }
            }

            val broadcastFilePicker = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()
            ) { uri: Uri? ->
                if (uri != null) {
                    broadcastError = null
                    executor.execute {
                        var staged: File? = null
                        try {
                            val displayName = contentResolver.query(
                                uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
                            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                                ?: "broadcast-file"
                            staged = File(cacheDir, "broadcast-outgoing-${System.nanoTime()}.bin")
                            contentResolver.openInputStream(uri).use { input ->
                                requireNotNull(input) { "Cannot open selected Broadcast file" }
                                FileOutputStream(staged).use { output ->
                                    val buffer = ByteArray(32 * 1024)
                                    var total = 0L
                                    while (true) {
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        total += read
                                        require(total <= org.echocrypt.android.protocol.NativeBroadcastCodec.MAX_FILE_BYTES.toLong()) {
                                            "Broadcast file exceeds the 32 MiB protocol limit"
                                        }
                                        output.write(buffer, 0, read)
                                    }
                                }
                            }
                            val packetCount = broadcastTransport.sendFile(staged, displayName)
                            runOnUiThread {
                                addBroadcastMessage("Me: File queued · " + displayName + " · " + packetCount + " frames")
                            }
                        } catch (failure: Exception) {
                            AppEventLog.record("BROADCAST_FILE_PICKER_OR_TX_ERROR",
                                failure.message ?: failure.javaClass.simpleName)
                            runOnUiThread {
                                broadcastError = failure.message ?: "Could not start Broadcast file transfer"
                            }
                        } finally {
                            staged?.delete()
                        }
                    }
                }
            }

            val hasPermission = {
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            }
            val onCapturedPcm: (Long, FloatArray) -> Unit = { generation, pcm ->
                if (audioGeneration.get() == generation) {
                    val sequence = chunkSequence.incrementAndGet()
                    try {
                        receiveExecutor.execute {
                            if (audioGeneration.get() != generation) return@execute
                            val processingStarted = System.nanoTime()

                            val isNewGeneration = decoderGeneration != generation
                            if (isNewGeneration) {
                                streamReceiver.reset()
                                sequenceGuard.reset()
                                decoderGeneration = generation
                                if (sequence != 1L) {
                                    // The queue may have evicted the first PCM task before
                                    // the worker received any sequence baseline.
                                    AppEventLog.record(
                                        "AUDIO_RX_INITIAL_CHUNKS_DROPPED",
                                        "firstAcceptedSequence=" + sequence +
                                            " totalDropped=" + receiveDroppedChunks.get()
                                    )
                                }
                            }
                            if (!isNewGeneration && sequenceGuard.requiresReset(sequence)) {
                                streamReceiver.reset()
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (now - lastRxOverrunLogMs >= 1_000L) {
                                    AppEventLog.record(
                                        "AUDIO_RX_OVERRUN",
                                        "pcmSequence=" + sequence +
                                            " queueDepth=" + receiveExecutor.queue.size +
                                            " dropped=" + receiveDroppedChunks.get()
                                    )
                                    runOnUiThread {
                                        receiveError = "Audio processing dropped PCM; decoder resynchronized."
                                    }
                                    lastRxOverrunLogMs = now
                                }
                            }

                            val frames = streamReceiver.push(pcm)
                            if (frames.isNotEmpty()) {
                                frames.forEach { frame ->
                                    directTransport.onIncomingPayload(frame.payload)
                                    broadcastTransport.onIncomingPayload(frame.payload)
                                }
                                runOnUiThread {
                                    receivedCount += frames.size
                                    lastReceived = frames.joinToString(" · ") { frame ->
                                        "ECF3 " + frame.symbolRate + " baud · " + frame.payload.size + " bytes"
                                    }
                                }
                            }

                            val processMs = ((System.nanoTime() - processingStarted) / 1_000_000L).coerceAtLeast(0L)
                            rxStatsChunks++
                            rxStatsTotalMs += processMs
                            rxStatsMaxMs = maxOf(rxStatsMaxMs, processMs)
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (rxStatsWindowStartMs == 0L) {
                                rxStatsWindowStartMs = now
                                rxStatsLastDrops = receiveDroppedChunks.get()
                            } else if (now - rxStatsWindowStartMs >= 5_000L) {
                                val droppedNow = receiveDroppedChunks.get()
                                val droppedWindow = droppedNow - rxStatsLastDrops
                                val averageMs = if (rxStatsChunks == 0L) 0L else rxStatsTotalMs / rxStatsChunks
                                AppEventLog.record(
                                    "AUDIO_RX_PROCESSING_STATS",
                                    "windowMs=" + (now - rxStatsWindowStartMs) +
                                        " chunks=" + rxStatsChunks +
                                        " avgMs=" + averageMs +
                                        " maxMs=" + rxStatsMaxMs +
                                        " queueDepth=" + receiveExecutor.queue.size +
                                        " queueCapacity=4" +
                                        " droppedChunks=" + droppedWindow +
                                        " totalDropped=" + droppedNow +
                                        " rates=" + streamReceiver.activeSymbolRates().joinToString(",")
                                )
                                if (droppedWindow > 0L) {
                                    AppEventLog.record(
                                        "AUDIO_RX_QUEUE_DROP",
                                        "windowDropped=" + droppedWindow + " totalDropped=" + droppedNow
                                    )
                                }
                                rxStatsWindowStartMs = now
                                rxStatsChunks = 0L
                                rxStatsTotalMs = 0L
                                rxStatsMaxMs = 0L
                                rxStatsLastDrops = droppedNow
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        receiveDroppedChunks.incrementAndGet()
                    }
                }
            }
            val start = {
                if (!audioTransition && !listening) {
                    audioTransition = true
                    error = null
                    receiveError = null
                    status = "STARTING"
                    chunkSequence.set(0L)
                    val generation = audioGeneration.incrementAndGet()
                    audioErrorGeneration.set(-1L)
                    // Decoder state is reset by the receive worker on the first chunk of this generation.
                    executor.execute {
                        var candidate: DuplexAudioSession? = null
                        try {
                            if (audioGeneration.get() != generation || isFinishing || isDestroyed) return@execute
                            val stale = duplexSession
                            duplexSession = null
                            stale?.stop()

                            AppEventLog.record("AUDIO_DUPLEX_START_REQUESTED",
                                "generation=" + generation + " preferredOutputRate=" + appSettings.preferredOutputSampleRate)
                            val session = DuplexAudioSession(
                                onPcm = { pcm ->
                                    if (audioGeneration.get() == generation) onCapturedPcm(generation, pcm)
                                },
                                onError = { message ->
                                    if (audioGeneration.get() == generation &&
                                        audioErrorGeneration.compareAndSet(-1L, generation)) {
                                        AppEventLog.record("AUDIO_DUPLEX_ERROR",
                                            "generation=" + generation + " message=" + message)
                                        executor.execute {
                                            if (audioGeneration.get() != generation) return@execute
                                            val failed = duplexSession
                                            duplexSession = null
                                            runCatching { failed?.stop() }
                                            runOnUiThread {
                                                if (audioGeneration.get() == generation && !isFinishing) {
                                                    listening = false
                                                    audioTransition = false
                                                    status = "AUDIO ERROR"
                                                    error = message
                                                    directTransport.disconnect()
                                                    broadcastTransport.leave()
                                                }
                                            }
                                        }
                                    }
                                },
                                onInputLevel = { value ->
                                    if (audioGeneration.get() == generation) {
                                        runOnUiThread {
                                            if (audioGeneration.get() == generation) level = value
                                        }
                                    }
                                },
                                settings = appSettings
                            )
                            candidate = session
                            session.start()

                            if (audioGeneration.get() != generation || isFinishing || isDestroyed) {
                                runCatching { session.stop() }
                                return@execute
                            }
                            duplexSession = session

                            runOnUiThread {
                                if (audioGeneration.get() == generation && !isFinishing) {
                                    listening = true
                                    audioTransition = false
                                    status = "FULL DUPLEX"
                                    effectsStatus = "AEC: " +
                                        (if (session.supportsEchoCancellation) "ON" else "unavailable") +
                                        " · Noise suppression: " +
                                        (if (session.supportsNoiseSuppression) "ON" else "unavailable") +
                                        " · Output: " + session.outputDescription
                                    AppEventLog.record("AUDIO_DUPLEX_STARTED",
                                        "generation=" + generation + " " + effectsStatus)
                                }
                            }
                        } catch (failure: Exception) {
                            AppEventLog.record("AUDIO_DUPLEX_START_ERROR",
                                "generation=" + generation + " " +
                                    (failure.message ?: failure.javaClass.simpleName))
                            runCatching { candidate?.stop() }
                            if (duplexSession === candidate) duplexSession = null
                            runOnUiThread {
                                if (audioGeneration.get() == generation && !isFinishing) {
                                    listening = false
                                    audioTransition = false
                                    status = "AUDIO ERROR"
                                    error = failure.message ?: "Could not start full-duplex audio"
                                }
                            }
                        }
                    }
                }
            }

            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Gold,
                    background = Background,
                    surface = Panel,
                    onPrimary = Background,
                    onBackground = Color.White,
                    onSurface = Color.White
                )
            ) {
                EchocryptAppShell(
                    appReady = appReady,
                    duplexRunning = listening,
                    audioStatus = status,
                    audioTransition = audioTransition,
                    audioLevel = level,
                    audioEffects = effectsStatus,
                    audioError = error,
                    directStatus = directStatus,
                    directMessages = directMessages.toList(),
                    directError = directError,
                    peers = trustedPeers,
                    latestReceivedFile = lastReceivedFile,
                    pendingOutgoingFileName = directTransport.pendingOutgoingFileName(),
                    directEstablished = directTransport.isEstablished,
                    receivedFrameCount = receivedCount,
                    lastReceivedFrame = lastReceived,
                    receiveError = receiveError,
                    modemStatus = modemStatus,
                    onStartDuplex = {
                        if (!audioTransition && !listening) {
                            if (hasPermission()) {
                                start()
                            } else {
                                audioTransition = true
                                status = "WAITING FOR MICROPHONE PERMISSION"
                                permissionResult = { granted ->
                                    audioTransition = false
                                    if (granted) {
                                        start()
                                    } else {
                                        AppEventLog.record("MICROPHONE_PERMISSION_DENIED")
                                        status = "READY"
                                        error = "Microphone permission denied"
                                    }
                                }
                                permissionRequest.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        }
                    },
                    onStopDuplex = {
                        if (listening && !audioTransition) {
                            audioTransition = true
                            listening = false
                            status = "STOPPING"
                            level = -90f
                            val generation = audioGeneration.incrementAndGet()
                            AppEventLog.record("AUDIO_DUPLEX_STOP_REQUESTED", "generation=" + generation)
                            directTransport.disconnect()
                            broadcastTransport.leave()
                            executor.execute {
                                val stopping = duplexSession
                                duplexSession = null
                                try {
                                    stopping?.stop()
                                    AppEventLog.record("AUDIO_DUPLEX_STOPPED", "generation=" + generation)
                                } catch (failure: Exception) {
                                    AppEventLog.record("AUDIO_DUPLEX_STOP_ERROR",
                                        failure.message ?: failure.javaClass.simpleName)
                                }
                                // The next audio generation resets the decoder before consuming PCM.
                                runOnUiThread {
                                    if (audioGeneration.get() == generation && !isFinishing) {
                                        audioTransition = false
                                        status = "READY"
                                    }
                                }
                            }
                        }
                    },
                    onPlayTestTone = {
                        outputError = null
                        executor.execute {
                            try {
                                AppEventLog.record("AUDIO_TEST_TONE", "frequencyHz=" + appSettings.speakerTestFrequencyHz + " durationMs=" + appSettings.speakerTestDurationMs)
                                engine.playTestTone(appSettings.speakerTestFrequencyHz, appSettings.speakerTestDurationMs,
                                    appSettings.preferredOutputSampleRate)
                            } catch (e: Exception) {
                                AppEventLog.record("AUDIO_TEST_TONE_ERROR", e.message ?: e.javaClass.simpleName)
                                runOnUiThread { outputError = e.message ?: "Output test failed" }
                            }
                        }
                    },
                    onSendDiagnosticFrame = {
                        outputError = null
                        modemStatus = "Encoding ECF3 frame…"
                        executor.execute {
                            try {
                                val frame = NativeModem.encode(
                                    "ECHOCRYPT ANDROID LINK TEST".toByteArray(Charsets.UTF_8)
                                )
                                val session = duplexSession
                                    ?: throw IllegalStateException("Start Full Duplex before queuing a frame")
                                check(session.isRunning) { "Full Duplex audio is not running" }
                                check(!directTransport.isActive) {
                                    "Disconnect the Direct session before running diagnostics"
                                }
                                check(session.enqueuePlayback(frame.samples)) {
                                    "Playback queue is full; wait for the current transmission"
                                }
                                AppEventLog.record("DIAGNOSTIC_FRAME_TX", "bytes=" + frame.payloadBytes)
                                runOnUiThread {
                                    modemStatus = "Queued ${frame.payloadBytes} bytes · ${"%.2f".format(frame.durationSeconds)} s"
                                }
                            } catch (e: Exception) {
                                AppEventLog.record("DIAGNOSTIC_FRAME_ERROR", e.message ?: e.javaClass.simpleName)
                                runOnUiThread {
                                    outputError = e.message ?: "Modem transmission failed"
                                    modemStatus = "Transmission failed"
                                }
                            }
                        }
                    },
                    onChooseFile = {
                        AppEventLog.record("FILE_PICKER_OPENED")
                        filePicker.launch(arrayOf("*/*"))
                    },
                    onExportReceivedFile = {
                        lastReceivedFile?.let {
                            AppEventLog.record("FILE_EXPORT_REQUESTED", "name=" + it.name + " bytes=" + it.length())
                            saveReceivedFile.launch(it.name)
                        }
                    },
                    onRefreshPeers = {
                        AppEventLog.record("PEER_LIST_REFRESHED")
                        refreshTrustedPeers()
                    },
                    onStartInitiator = { fingerprint ->
                        directError = null
                        executor.execute {
                            try {
                                check(!broadcastTransport.isJoined) { "Leave Broadcast before connecting Direct" }
                                directTransport.startInitiator(fingerprint)
                            }
                            catch (e: Exception) {
                                AppEventLog.record("DIRECT_CONNECT_ERROR", e.message ?: e.javaClass.simpleName)
                                runOnUiThread { directError = e.message ?: "Could not connect" }
                            }
                        }
                    },
                    onStartResponder = { fingerprint ->
                        directError = null
                        executor.execute {
                            try {
                                check(!broadcastTransport.isJoined) { "Leave Broadcast before waiting for Direct" }
                                directTransport.startResponder(fingerprint)
                            }
                            catch (e: Exception) {
                                AppEventLog.record("DIRECT_LISTEN_ERROR", e.message ?: e.javaClass.simpleName)
                                runOnUiThread { directError = e.message ?: "Could not wait for peer" }
                            }
                        }
                    },
                    onRetryHandshake = {
                        executor.execute {
                            try {
                                AppEventLog.record("DIRECT_HANDSHAKE_RETRY")
                                directTransport.retryHandshake()
                            } catch (e: Exception) {
                                AppEventLog.record("DIRECT_HANDSHAKE_RETRY_ERROR", e.message ?: e.javaClass.simpleName)
                                runOnUiThread { directError = e.message ?: "Retry failed" }
                            }
                        }
                    },
                    onDisconnect = {
                        AppEventLog.record("DIRECT_DISCONNECT_REQUESTED")
                        executor.execute {
                            directTransport.disconnect()
                            runOnUiThread { directMessages.clear(); directError = null }
                        }
                    },
                    onSendText = { message ->
                        executor.execute {
                            try {
                                directTransport.sendText(message)
                                AppEventLog.record("DIRECT_TX_TEXT", "utf8Bytes=" + message.toByteArray(Charsets.UTF_8).size)
                                runOnUiThread { addDirectMessage("Me: $message") }
                            } catch (e: Exception) {
                                runOnUiThread {
                                    directError = e.message ?: "Message transmission failed"
                                }
                            }
                        }
                    },
                    onPeersChanged = { refreshTrustedPeers() },
                    outputError = outputError,
                    settings = appSettings,
                    logDirectoryPath = logDirectoryPath,
                    onSettingsChanged = { updated ->
                        try {
                            settingsStore.save(updated)
                            appSettings = updated
                            AppEventLog.record("SETTINGS_UPDATED", updated.toString())
                        } catch (failure: Exception) {
                            AppEventLog.record("SETTINGS_SAVE_ERROR", failure.message ?: failure.javaClass.simpleName)
                            directError = failure.message ?: "Could not save settings"
                        }
                    },
                    broadcastJoined = broadcastJoined,
                    broadcastSending = broadcastSending,
                    broadcastAudioReady = listening,
                    broadcastMessages = broadcastMessages.toList(),
                    broadcastStatus = broadcastStatus,
                    broadcastError = broadcastError,
                    onJoinBroadcast = {
                        executor.execute {
                            try {
                                check(duplexSession?.isRunning == true) { "Start Full Duplex before joining Broadcast" }
                                check(!directTransport.isActive) { "Disconnect Direct before joining Broadcast" }
                                broadcastError = null
                                broadcastTransport.join()
                            } catch (failure: Exception) {
                                AppEventLog.record("BROADCAST_JOIN_ERROR", failure.message ?: failure.javaClass.simpleName)
                                runOnUiThread { broadcastError = failure.message ?: "Could not join Broadcast" }
                            }
                        }
                    },
                    onLeaveBroadcast = { executor.execute { broadcastTransport.leave() } },
                    onCancelBroadcastSend = { executor.execute { broadcastTransport.cancelSend() } },
                    onSendBroadcast = { message ->
                        executor.execute {
                            try {
                                broadcastTransport.sendText(message)
                                runOnUiThread { addBroadcastMessage("Me: " + message) }
                            } catch (failure: Exception) {
                                AppEventLog.record("BROADCAST_TX_ERROR", failure.message ?: failure.javaClass.simpleName)
                                runOnUiThread { broadcastError = failure.message ?: "Broadcast send failed" }
                            }
                        }
                    },
                    onChooseBroadcastFile = {
                        broadcastFilePicker.launch(arrayOf("*/*"))
                    },
                )
            }
        }
    }

    private fun addBroadcastMessage(value: String) {
        broadcastMessages.add(value)
        while (broadcastMessages.size > 200) broadcastMessages.removeAt(0)
    }

    private fun addDirectMessage(value: String) {
        directMessages.add(value)
        while (directMessages.size > 100) directMessages.removeAt(0)
    }

    private fun refreshTrustedPeers() {
        runCatching { directTransport.trustedPeers() }
            .onSuccess { trustedPeers = it }
            .onFailure { directError = it.message ?: "Could not load trusted peers" }
    }

    override fun onDestroy() {
        audioGeneration.incrementAndGet()
        AppEventLog.record("APP_STOP")
        reliabilityHandler.removeCallbacks(reliabilityTicker)
        if (::broadcastTransport.isInitialized) broadcastTransport.close()
        if (::directTransport.isInitialized) directTransport.disconnect()
        duplexSession?.release(); duplexSession = null
        engine.release()
        executor.shutdownNow(); receiveExecutor.shutdownNow()
        super.onDestroy()
    }
}
