package com.example.gaot_cast

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ScreenCastService : Service() {

    companion object {
        private const val TAG = "ScreenCastService"

        const val ACTION_START = "com.example.gaot_cast.ACTION_START"
        const val ACTION_STOP = "com.example.gaot_cast.ACTION_STOP"
        const val ACTION_PAUSE = "com.example.gaot_cast.ACTION_PAUSE"
        const val ACTION_RESUME = "com.example.gaot_cast.ACTION_RESUME"
        const val ACTION_SAVE_ROUND = "com.example.gaot_cast.ACTION_SAVE_ROUND"

        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_GAME_AUDIO = "gameAudio"
        const val EXTRA_MIC_AUDIO = "micAudio"
        const val EXTRA_ROUND_BUFFER = "roundBuffer"

        private const val NOTIFICATION_CHANNEL_ID = "pulsecast_stream"
        private const val NOTIFICATION_ID = 1001
        private const val MAX_QUEUE_CAPACITY = 48
    }

    private val isRunning = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val clientConnected = AtomicBoolean(false)
    private val audioMutedWarning = AtomicBoolean(false)
    private val droppedFrames = AtomicInteger(0)
    private val framesThisSecond = AtomicInteger(0)

    @Volatile
    private var warningMessage: String = ""

    @Volatile
    private var latestCodecConfig: FramePacket? = null

    @Volatile
    private var lastLiveFps: Int = 0

    private var width = 1280
    private var height = 720
    private var fps = 60
    private var bitrateBps = 8_000_000
    private var enableGameAudio = true
    private var enableMicAudio = true
    private var enableRoundBuffer = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var codecThread: HandlerThread? = null
    private var codecHandler: Handler? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null

    private var gameAudioRecord: AudioRecord? = null
    private var micAudioRecord: AudioRecord? = null
    private var gameAudioThread: Thread? = null
    private var micAudioThread: Thread? = null

    private var serverSocket: ServerSocket? = null
    private var tcpAcceptThread: Thread? = null
    private val packetQueue = ArrayBlockingQueue<FramePacket>(MAX_QUEUE_CAPACITY)

    private val roundBuffer = RoundRingBuffer(maxDurationNanos = 60_000_000_000L)

    private var audioManager: AudioManager? = null
    private var modeChangedListener: Any? = null

    private val statsRunnable = object : Runnable {
        override fun run() {
            if (!isRunning.get()) return
            val currentFps = framesThisSecond.getAndSet(0)
            lastLiveFps = currentFps
            publishCurrentStatus()
            updateNotification()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCastingAndSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCastingAndSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                if (isRunning.get()) {
                    isPaused.set(true)
                    packetQueue.clear()
                    publishCurrentStatus()
                    updateNotification()
                }
                return START_STICKY
            }
            ACTION_RESUME -> {
                if (isRunning.get()) {
                    isPaused.set(false)
                    latestCodecConfig?.let { packetQueue.offer(it) }
                    requestKeyFrame()
                    publishCurrentStatus()
                    updateNotification()
                }
                return START_STICKY
            }
            ACTION_SAVE_ROUND -> {
                if (enableRoundBuffer && isRunning.get()) {
                    roundBuffer.saveToMp4Async(this, width, height) { path ->
                        mainHandler.post {
                            CastStatusBus.publish(
                                streaming = isRunning.get(),
                                state = currentStateString(),
                                fps = lastLiveFps,
                                droppedFrames = droppedFrames.get(),
                                clientConnected = clientConnected.get(),
                                audioMutedWarning = audioMutedWarning.get(),
                                warningMessage = if (path == null) "Round buffer empty or save failed" else "",
                                roundSavedPath = path ?: ""
                            )
                        }
                    }
                }
                return START_STICKY
            }
            ACTION_START -> {
                if (isRunning.get()) return START_STICKY

                width = intent.getIntExtra(EXTRA_WIDTH, 1280)
                height = intent.getIntExtra(EXTRA_HEIGHT, 720)
                fps = intent.getIntExtra(EXTRA_FPS, 60)
                bitrateBps = intent.getIntExtra(EXTRA_BITRATE, 8_000_000)
                enableGameAudio = intent.getBooleanExtra(EXTRA_GAME_AUDIO, true)
                enableMicAudio = intent.getBooleanExtra(EXTRA_MIC_AUDIO, true)
                enableRoundBuffer = intent.getBooleanExtra(EXTRA_ROUND_BUFFER, false)

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_DATA)
                }

                // RULE 1 (Android 14+): Always call startForeground() FIRST on ACTION_START
                startForegroundWithType()

                if (data == null || resultCode != Activity.RESULT_OK) {
                    Log.e(TAG, "Invalid MediaProjection result: resultCode=$resultCode, data=$data")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }

                // RULE 2: Obtain MediaProjection after startForeground()
                val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = pm.getMediaProjection(resultCode, data)
                if (projection == null) {
                    Log.e(TAG, "getMediaProjection returned null")
                    stopCastingAndSelf()
                    return START_NOT_STICKY
                }
                mediaProjection = projection

                // RULE 3: Register MediaProjection.Callback BEFORE createVirtualDisplay()
                projection.registerCallback(projectionCallback, mainHandler)

                startPipeline(projection)
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun currentStateString(): String {
        if (!isRunning.get()) return "idle"
        if (isPaused.get()) return "paused"
        return if (clientConnected.get()) "streaming" else "waiting_adb"
    }

    private fun publishCurrentStatus() {
        CastStatusBus.publish(
            streaming = isRunning.get(),
            state = currentStateString(),
            fps = lastLiveFps,
            droppedFrames = droppedFrames.get(),
            clientConnected = clientConnected.get(),
            audioMutedWarning = audioMutedWarning.get(),
            warningMessage = warningMessage
        )
    }

    private fun startForegroundWithType() {
        createNotificationChannel()
        val notification = buildNotification()

        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (hasMicPerm && (enableMicAudio || enableGameAudio)) {
                serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                enableMicAudio = false
                enableGameAudio = false
            }
            startForeground(NOTIFICATION_ID, notification, serviceType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "PulseCast USB Stream",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Live status and controls for USB/ADB screen & audio casting"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNotification() {
        if (!isRunning.get()) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, ScreenCastService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val paused = isPaused.get()
        val toggleAction = if (paused) ACTION_RESUME else ACTION_PAUSE
        val toggleLabel = if (paused) "Resume" else "Pause"
        val toggleIntent = Intent(this, ScreenCastService::class.java).apply { action = toggleAction }
        val togglePending = PendingIntent.getService(
            this, 2, toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = when {
            paused -> "PulseCast • PAUSED"
            clientConnected.get() -> "PulseCast • LIVE Streaming (${lastLiveFps} fps)"
            else -> "PulseCast • Waiting for PC (USB/ADB)"
        }

        val audioSummary = buildString {
            if (enableGameAudio) append("Game")
            if (enableGameAudio && enableMicAudio) append("+")
            if (enableMicAudio) append("Mic")
            if (!enableGameAudio && !enableMicAudio) append("Video only")
        }

        val text = when {
            paused -> "Tap Resume to continue casting • $audioSummary"
            clientConnected.get() -> "${width}x${height} @ ${fps}fps • $audioSummary • USB Linked"
            else -> "${width}x${height} @ ${fps}fps • Run pulsecast_receiver.py on PC"
        }

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_pulsecast_tile)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, toggleLabel, togglePending)
            .addAction(0, "Stop", stopPending)
            .build()
    }

    private fun startPipeline(projection: MediaProjection) {
        isRunning.set(true)
        isPaused.set(false)
        droppedFrames.set(0)
        framesThisSecond.set(0)
        lastLiveFps = 0
        audioMutedWarning.set(false)
        warningMessage = ""
        latestCodecConfig = null
        packetQueue.clear()
        roundBuffer.clear()

        publishCurrentStatus()
        updateNotification()

        registerAudioModeWatcher()
        startTcpServer()
        if (!startVideoPipeline(projection)) {
            stopCastingAndSelf()
            return
        }

        if (enableGameAudio) {
            startGameAudioCapture(projection)
        }
        if (enableMicAudio) {
            startMicAudioCapture()
        }

        mainHandler.post(statsRunnable)
        PulseCastTileService.requestTileUpdate(this)
    }

    private fun startVideoPipeline(projection: MediaProjection): Boolean {
        codecThread = HandlerThread("PulseCast-VideoCodec", Process.THREAD_PRIORITY_URGENT_AUDIO).apply {
            start()
        }
        codecHandler = Handler(codecThread!!.looper)

        val encoder = try {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create H.264 encoder", e)
            warningMessage = "Hardware H.264 encoder unavailable: ${e.message}"
            return false
        }

        encoder.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}

            override fun onOutputBufferAvailable(
                codec: MediaCodec,
                index: Int,
                info: MediaCodec.BufferInfo
            ) {
                try {
                    val outBuf = codec.getOutputBuffer(index)
                    if (outBuf != null && info.size > 0 && isRunning.get()) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        outBuf.get(bytes)

                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        val ptsNanos = SystemClock.elapsedRealtimeNanos()

                        val packet = FramePacket(
                            channelId = Protocol.CHANNEL_H264,
                            ptsNanos = ptsNanos,
                            payload = bytes,
                            isKeyFrame = isKey,
                            isCodecConfig = isConfig
                        )
                        if (isConfig) {
                            latestCodecConfig = packet
                        }
                        if (!isPaused.get()) {
                            if (!isConfig) {
                                framesThisSecond.incrementAndGet()
                            }
                            enqueuePacket(packet)
                        }
                    }
                } finally {
                    try {
                        codec.releaseOutputBuffer(index, false)
                    } catch (_: Exception) {
                    }
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.e(TAG, "MediaCodec error", e)
                warningMessage = "Video encoder error: ${e.message}"
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
        }, codecHandler)

        val configured = configureEncoderWithFallback(encoder)
        if (!configured) {
            try {
                encoder.release()
            } catch (_: Exception) {
            }
            return false
        }

        return try {
            val surface = encoder.createInputSurface()
            encoder.start()
            videoEncoder = encoder
            inputSurface = surface

            val densityDpi = getScreenDensityDpi()
            virtualDisplay = projection.createVirtualDisplay(
                "PulseCast-VD",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start MediaCodec / VirtualDisplay", e)
            warningMessage = "Display capture failed: ${e.message}"
            false
        }
    }

    private fun configureEncoderWithFallback(encoder: MediaCodec): Boolean {
        val lowLatencyFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, fps * 2)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LATENCY, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
        }
        try {
            encoder.configure(lowLatencyFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return true
        } catch (e: Exception) {
            Log.w(TAG, "Low-latency encoder flags rejected, falling back to baseline CBR: ${e.message}")
        }

        val safeFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        return try {
            encoder.configure(safeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Baseline MediaCodec.configure failed", e)
            warningMessage = "Encoder configure failed: ${e.message}"
            false
        }
    }

    private fun getScreenDensityDpi(): Int {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            resources.displayMetrics.densityDpi
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getMetrics(metrics)
            metrics.densityDpi
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGameAudioCapture(projection: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return

        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .build()

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(Protocol.AUDIO_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        // 20ms stereo 48kHz 16-bit = 3840 bytes (balances low latency with low TCP syscall overhead)
        val chunkBytes = 3840
        val minBuf = AudioRecord.getMinBufferSize(
            Protocol.AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(chunkBytes * 2)

        val record = try {
            AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuf)
                .build()
        } catch (e: Exception) {
            audioMutedWarning.set(true)
            warningMessage = "Game audio unavailable: ${e.message}"
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            audioMutedWarning.set(true)
            warningMessage = "Game audio init failed (app may block capture)"
            return
        }

        gameAudioRecord = record
        gameAudioThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buf = ByteArray(chunkBytes)
            var silentChunks = 0
            try {
                record.startRecording()
                while (isRunning.get()) {
                    val read = record.read(buf, 0, buf.size)
                    if (read > 0) {
                        if (isPaused.get()) continue
                        val isInComm = audioManager?.mode == AudioManager.MODE_IN_COMMUNICATION
                        if (isInComm) {
                            audioMutedWarning.set(true)
                            warningMessage = "In-game voice chat active (MODE_IN_COMMUNICATION): game audio may be muted by Android"
                        } else if (isAllZero(buf, read)) {
                            silentChunks++
                            if (silentChunks > 150) {
                                audioMutedWarning.set(true)
                                if (warningMessage.isEmpty()) {
                                    warningMessage = "Game audio silent (app opt-out or muted)"
                                }
                            }
                        } else {
                            silentChunks = 0
                            if (audioMutedWarning.get() && !isInComm) {
                                audioMutedWarning.set(false)
                                warningMessage = ""
                            }
                        }

                        val payload = buf.copyOf(read)
                        enqueuePacket(
                            FramePacket(
                                channelId = Protocol.CHANNEL_GAME_AUDIO,
                                ptsNanos = SystemClock.elapsedRealtimeNanos(),
                                payload = payload
                            )
                        )
                    } else if (read < 0) {
                        audioMutedWarning.set(true)
                        warningMessage = "Game audio interrupted (code $read)"
                        Thread.sleep(100)
                    }
                }
            } catch (_: Exception) {
                audioMutedWarning.set(true)
                warningMessage = "Game audio stopped unexpectedly"
            }
        }, "PulseCast-GameAudio").apply { start() }
    }

    @SuppressLint("MissingPermission")
    private fun startMicAudioCapture() {
        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(Protocol.AUDIO_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        // 20ms mono 48kHz 16-bit = 1920 bytes
        val chunkBytes = 1920
        val minBuf = AudioRecord.getMinBufferSize(
            Protocol.AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(chunkBytes * 2)

        val record = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuf)
                .build()
        } catch (e: Exception) {
            warningMessage = "Mic unavailable: ${e.message}"
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            warningMessage = "Mic AudioRecord init failed"
            return
        }

        micAudioRecord = record
        micAudioThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buf = ByteArray(chunkBytes)
            try {
                record.startRecording()
                while (isRunning.get()) {
                    val read = record.read(buf, 0, buf.size)
                    if (read > 0) {
                        if (isPaused.get()) continue
                        enqueuePacket(
                            FramePacket(
                                channelId = Protocol.CHANNEL_MIC_AUDIO,
                                ptsNanos = SystemClock.elapsedRealtimeNanos(),
                                payload = buf.copyOf(read)
                            )
                        )
                    } else if (read < 0) {
                        Thread.sleep(50)
                    }
                }
            } catch (_: Exception) {
            }
        }, "PulseCast-MicAudio").apply { start() }
    }

    private fun startTcpServer() {
        tcpAcceptThread = Thread({
            try {
                val ss = ServerSocket(Protocol.TCP_PORT, 1, InetAddress.getByName("127.0.0.1")).apply {
                    reuseAddress = true
                }
                serverSocket = ss
                while (isRunning.get()) {
                    val client: Socket = ss.accept()
                    client.tcpNoDelay = true
                    client.sendBufferSize = 32 * 1024 // Small SO_SNDBUF prevents kernel bufferbloat
                    streamToClient(client)
                }
            } catch (e: Exception) {
                if (isRunning.get()) {
                    Log.e(TAG, "TCP server error", e)
                    warningMessage = "USB TCP server error: ${e.message}"
                }
            }
        }, "PulseCast-TcpAccept").apply { start() }
    }

    private fun streamToClient(client: Socket) {
        clientConnected.set(true)
        packetQueue.clear()

        latestCodecConfig?.let { packetQueue.offer(it) }
        requestKeyFrame()

        mainHandler.post {
            publishCurrentStatus()
            updateNotification()
        }

        val headerBuf = ByteBuffer.allocate(Protocol.HEADER_SIZE)
        try {
            val out = DataOutputStream(BufferedOutputStream(client.getOutputStream(), 8192))
            while (isRunning.get() && !client.isClosed) {
                val pkt = packetQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                Protocol.writeHeader(headerBuf, pkt.channelId, pkt.ptsNanos, pkt.payload.size)
                out.write(headerBuf.array(), 0, Protocol.HEADER_SIZE)
                out.write(pkt.payload)
                out.flush()
            }
        } catch (_: Exception) {
        } finally {
            clientConnected.set(false)
            try {
                client.close()
            } catch (_: Exception) {
            }
            mainHandler.post {
                publishCurrentStatus()
                updateNotification()
            }
        }
    }

    private fun enqueuePacket(packet: FramePacket) {
        if (enableRoundBuffer) {
            roundBuffer.offer(packet)
        }
        if (!clientConnected.get()) return

        if (!packetQueue.offer(packet)) {
            if (packet.channelId == Protocol.CHANNEL_H264) {
                packetQueue.poll()
                droppedFrames.incrementAndGet()
                packetQueue.offer(packet)
            }
        }
    }

    private fun requestKeyFrame() {
        try {
            val bundle = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            videoEncoder?.setParameters(bundle)
        } catch (_: Exception) {
        }
    }

    private fun registerAudioModeWatcher() {
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnModeChangedListener { mode ->
                if (mode == AudioManager.MODE_IN_COMMUNICATION) {
                    audioMutedWarning.set(true)
                    warningMessage = "Squad mic active (MODE_IN_COMMUNICATION): game audio may be muted"
                } else if (audioMutedWarning.get()) {
                    audioMutedWarning.set(false)
                    warningMessage = ""
                }
            }
            modeChangedListener = listener
            audioManager?.addOnModeChangedListener(mainExecutor, listener)
        }
    }

    private fun isAllZero(buf: ByteArray, len: Int): Boolean {
        var i = 0
        while (i < len) {
            if (buf[i] != 0.toByte()) return false
            i += 4
        }
        return true
    }

    private fun stopCastingAndSelf() {
        if (!isRunning.getAndSet(false)) {
            stopSelf()
            return
        }
        isPaused.set(false)
        mainHandler.removeCallbacks(statsRunnable)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (modeChangedListener as? AudioManager.OnModeChangedListener)?.let {
                try {
                    audioManager?.removeOnModeChangedListener(it)
                } catch (_: Exception) {
                }
            }
        }
        modeChangedListener = null

        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null

        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null

        try {
            videoEncoder?.stop()
            videoEncoder?.release()
        } catch (_: Exception) {}
        videoEncoder = null

        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null

        try { codecThread?.quitSafely() } catch (_: Exception) {}
        codecThread = null

        try {
            gameAudioRecord?.stop()
            gameAudioRecord?.release()
        } catch (_: Exception) {}
        gameAudioRecord = null

        try {
            micAudioRecord?.stop()
            micAudioRecord?.release()
        } catch (_: Exception) {}
        micAudioRecord = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {}
        mediaProjection = null

        packetQueue.clear()
        roundBuffer.clear()
        clientConnected.set(false)

        CastStatusBus.publish(
            streaming = false,
            state = "idle",
            fps = 0,
            droppedFrames = 0,
            clientConnected = false,
            audioMutedWarning = false,
            warningMessage = warningMessage
        )
        PulseCastTileService.requestTileUpdate(this)

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopCastingAndSelf()
        super.onDestroy()
    }
}
