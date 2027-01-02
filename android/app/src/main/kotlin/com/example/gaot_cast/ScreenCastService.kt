package com.example.gaot_cast

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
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
        const val EXTRA_CODEC = "codec"
        const val EXTRA_ORIENTATION = "orientation"
        const val EXTRA_GAME_AUDIO = "gameAudio"
        const val EXTRA_MIC_AUDIO = "micAudio"
        const val EXTRA_ROUND_BUFFER = "roundBuffer"
        const val EXTRA_PRIVACY_SHIELD = "privacyShield"
        const val EXTRA_THERMAL_GUARD = "thermalGuard"

        private const val NOTIFICATION_CHANNEL_ID = "pulsecast_stream"
        private const val NOTIFICATION_ID = 1001
        private const val MAX_QUEUE_CAPACITY = 48
    }

    private val isRunning = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val pausedByPrivacy = AtomicBoolean(false)
    private val clientConnected = AtomicBoolean(false)
    private val audioMutedWarning = AtomicBoolean(false)
    private val thermalWarning = AtomicBoolean(false)
    private val droppedFrames = AtomicInteger(0)
    private val framesThisSecond = AtomicInteger(0)

    @Volatile
    private var warningMessage: String = ""

    @Volatile
    private var latestCodecConfig: FramePacket? = null

    @Volatile
    private var lastLiveFps: Int = 0

    // Base landscape dimensions (e.g. 1280x720)
    private var baseLongEdge = 1280
    private var baseShortEdge = 720
    private var width = 1280
    private var height = 720
    private var fps = 60
    private var bitrateBps = 8_000_000
    private var codecMime = MediaFormat.MIMETYPE_VIDEO_AVC
    private var orientationMode = "auto" // auto, landscape, portrait
    private var enableGameAudio = true
    private var enableMicAudio = true
    private var enableRoundBuffer = false
    private var enablePrivacyShield = true
    private var enableThermalGuard = true

    private var currentIsLandscape = true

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
    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var powerManager: PowerManager? = null
    private var thermalListener: Any? = null
    private var screenReceiver: BroadcastReceiver? = null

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
                    pausedByPrivacy.set(false)
                    isPaused.set(true)
                    packetQueue.clear()
                    publishCurrentStatus()
                    updateNotification()
                }
                return START_STICKY
            }
            ACTION_RESUME -> {
                if (isRunning.get()) {
                    pausedByPrivacy.set(false)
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
                                thermalWarning = thermalWarning.get(),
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

                val reqW = intent.getIntExtra(EXTRA_WIDTH, 1280)
                val reqH = intent.getIntExtra(EXTRA_HEIGHT, 720)
                baseLongEdge = maxOf(reqW, reqH)
                baseShortEdge = minOf(reqW, reqH)
                fps = intent.getIntExtra(EXTRA_FPS, 60)
                bitrateBps = intent.getIntExtra(EXTRA_BITRATE, 8_000_000)
                val codecStr = intent.getStringExtra(EXTRA_CODEC) ?: "h264"
                codecMime = if (codecStr == "hevc") MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
                orientationMode = intent.getStringExtra(EXTRA_ORIENTATION) ?: "auto"
                enableGameAudio = intent.getBooleanExtra(EXTRA_GAME_AUDIO, true)
                enableMicAudio = intent.getBooleanExtra(EXTRA_MIC_AUDIO, true)
                enableRoundBuffer = intent.getBooleanExtra(EXTRA_ROUND_BUFFER, false)
                enablePrivacyShield = intent.getBooleanExtra(EXTRA_PRIVACY_SHIELD, true)
                enableThermalGuard = intent.getBooleanExtra(EXTRA_THERMAL_GUARD, true)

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

                val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = pm.getMediaProjection(resultCode, data)
                if (projection == null) {
                    Log.e(TAG, "getMediaProjection returned null")
                    stopCastingAndSelf()
                    return START_NOT_STICKY
                }
                mediaProjection = projection
                projection.registerCallback(projectionCallback, mainHandler)

                startPipeline(projection)
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun resolveTargetDimensions() {
        currentIsLandscape = when (orientationMode) {
            "landscape" -> true
            "portrait" -> false
            else -> isDeviceLandscape()
        }
        width = if (currentIsLandscape) baseLongEdge else baseShortEdge
        height = if (currentIsLandscape) baseShortEdge else baseLongEdge
    }

    private fun isDeviceLandscape(): Boolean {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return true
        val rot = display.rotation
        return rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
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
            thermalWarning = thermalWarning.get(),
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

        val codecLabel = if (codecMime == MediaFormat.MIMETYPE_VIDEO_HEVC) "HEVC" else "H264"
        val title = when {
            pausedByPrivacy.get() -> "PulseCast • PRIVACY SHIELD (Locked)"
            paused -> "PulseCast • PAUSED"
            clientConnected.get() -> "PulseCast • LIVE ($lastLiveFps fps • $codecLabel)"
            else -> "PulseCast • Waiting for PC (USB/ADB)"
        }

        val audioSummary = buildString {
            if (enableGameAudio) append("Game")
            if (enableGameAudio && enableMicAudio) append("+")
            if (enableMicAudio) append("Mic")
            if (!enableGameAudio && !enableMicAudio) append("Video only")
        }

        val text = when {
            pausedByPrivacy.get() -> "Auto-paused while screen is locked"
            paused -> "Tap Resume to continue casting • $audioSummary"
            clientConnected.get() -> "${width}x${height} @ ${fps}fps • $audioSummary • USB Linked"
            else -> "${width}x${height} @ ${fps}fps • Run PulseCast on PC"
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
        pausedByPrivacy.set(false)
        droppedFrames.set(0)
        framesThisSecond.set(0)
        lastLiveFps = 0
        audioMutedWarning.set(false)
        thermalWarning.set(false)
        warningMessage = ""
        latestCodecConfig = null
        packetQueue.clear()
        roundBuffer.clear()

        resolveTargetDimensions()
        publishCurrentStatus()
        updateNotification()

        registerAudioModeWatcher()
        registerOrientationWatcher()
        registerThermalWatcher()
        registerPrivacyShieldReceiver()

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

        val encoder = createAndConfigureEncoder() ?: return false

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

    private fun createAndConfigureEncoder(): MediaCodec? {
        var mimeToUse = codecMime
        var encoder = try {
            MediaCodec.createEncoderByType(mimeToUse)
        } catch (e: Exception) {
            if (mimeToUse == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                Log.w(TAG, "HEVC encoder unavailable, falling back to H.264")
                mimeToUse = MediaFormat.MIMETYPE_VIDEO_AVC
                codecMime = mimeToUse
                try {
                    MediaCodec.createEncoderByType(mimeToUse)
                } catch (e2: Exception) {
                    warningMessage = "Hardware encoder unavailable: ${e2.message}"
                    return null
                }
            } else {
                warningMessage = "Hardware encoder unavailable: ${e.message}"
                return null
            }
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

        if (!configureEncoderWithFallback(encoder, mimeToUse)) {
            try {
                encoder.release()
            } catch (_: Exception) {
            }
            if (mimeToUse == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                codecMime = MediaFormat.MIMETYPE_VIDEO_AVC
                return createAndConfigureEncoder()
            }
            return null
        }
        return encoder
    }

    private fun configureEncoderWithFallback(encoder: MediaCodec, mime: String): Boolean {
        val lowLatencyFormat = MediaFormat.createVideoFormat(mime, width, height).apply {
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
            Log.w(TAG, "Low-latency encoder flags rejected, falling back to baseline: ${e.message}")
        }

        val safeFormat = MediaFormat.createVideoFormat(mime, width, height).apply {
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

    private fun reconfigureOrientationIfNeeded() {
        if (!isRunning.get() || orientationMode != "auto") return
        val newIsLandscape = isDeviceLandscape()
        if (newIsLandscape == currentIsLandscape) return

        currentIsLandscape = newIsLandscape
        width = if (currentIsLandscape) baseLongEdge else baseShortEdge
        height = if (currentIsLandscape) baseShortEdge else baseLongEdge

        val vd = virtualDisplay ?: return
        val oldEncoder = videoEncoder
        val oldSurface = inputSurface

        try {
            val newEncoder = createAndConfigureEncoder() ?: return
            val newSurface = newEncoder.createInputSurface()
            newEncoder.start()

            vd.resize(width, height, getScreenDensityDpi())
            vd.surface = newSurface

            videoEncoder = newEncoder
            inputSurface = newSurface

            try {
                oldEncoder?.stop()
                oldEncoder?.release()
            } catch (_: Exception) {
            }
            try {
                oldSurface?.release()
            } catch (_: Exception) {
            }

            enqueueMetaPacket()
            updateNotification()
        } catch (e: Exception) {
            Log.e(TAG, "Orientation reconfigure failed", e)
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

                        enqueuePacket(
                            FramePacket(
                                channelId = Protocol.CHANNEL_GAME_AUDIO,
                                ptsNanos = SystemClock.elapsedRealtimeNanos(),
                                payload = buf.copyOf(read)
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
                    client.sendBufferSize = 32 * 1024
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

        enqueueMetaPacket()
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

    private fun enqueueMetaPacket() {
        val codecName = if (codecMime == MediaFormat.MIMETYPE_VIDEO_HEVC) "hevc" else "h264"
        val json = """{"codec":"$codecName","w":$width,"h":$height,"fps":$fps}"""
        val pkt = FramePacket(
            channelId = Protocol.CHANNEL_META,
            ptsNanos = SystemClock.elapsedRealtimeNanos(),
            payload = json.toByteArray(Charsets.UTF_8)
        )
        packetQueue.offer(pkt)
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

    private fun registerOrientationWatcher() {
        if (orientationMode != "auto") return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager = dm
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    reconfigureOrientationIfNeeded()
                }
            }
        }
        displayListener = listener
        dm.registerDisplayListener(listener, mainHandler)
    }

    private fun registerThermalWatcher() {
        if (!enableThermalGuard || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        powerManager = pm
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                thermalWarning.set(true)
                val reducedBitrate = (bitrateBps * 3) / 4
                try {
                    val bundle = Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, reducedBitrate)
                    }
                    videoEncoder?.setParameters(bundle)
                    warningMessage = "Thermal Guard active: stepped down bitrate to ${reducedBitrate / 1_000_000} Mbps"
                } catch (_: Exception) {
                }
            } else if (status <= PowerManager.THERMAL_STATUS_MODERATE && thermalWarning.get()) {
                thermalWarning.set(false)
                try {
                    val bundle = Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrateBps)
                    }
                    videoEncoder?.setParameters(bundle)
                    if (warningMessage.startsWith("Thermal Guard")) warningMessage = ""
                } catch (_: Exception) {
                }
            }
        }
        thermalListener = listener
        pm.addThermalStatusListener(mainExecutor, listener)
    }

    private fun registerPrivacyShieldReceiver() {
        if (!enablePrivacyShield) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        if (isRunning.get() && !isPaused.get()) {
                            pausedByPrivacy.set(true)
                            isPaused.set(true)
                            packetQueue.clear()
                            publishCurrentStatus()
                            updateNotification()
                        }
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        val kg = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                        if (isRunning.get() && pausedByPrivacy.get() && !kg.isKeyguardLocked) {
                            pausedByPrivacy.set(false)
                            isPaused.set(false)
                            latestCodecConfig?.let { packetQueue.offer(it) }
                            requestKeyFrame()
                            publishCurrentStatus()
                            updateNotification()
                        }
                    }
                }
            }
        }
        screenReceiver = receiver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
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
        pausedByPrivacy.set(false)
        mainHandler.removeCallbacks(statsRunnable)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (modeChangedListener as? AudioManager.OnModeChangedListener)?.let {
                try { audioManager?.removeOnModeChangedListener(it) } catch (_: Exception) {}
            }
        }
        modeChangedListener = null

        displayListener?.let {
            try { displayManager?.unregisterDisplayListener(it) } catch (_: Exception) {}
        }
        displayListener = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (thermalListener as? PowerManager.OnThermalStatusChangedListener)?.let {
                try { powerManager?.removeThermalStatusListener(it) } catch (_: Exception) {}
            }
        }
        thermalListener = null

        screenReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
        }
        screenReceiver = null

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
            thermalWarning = false,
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
