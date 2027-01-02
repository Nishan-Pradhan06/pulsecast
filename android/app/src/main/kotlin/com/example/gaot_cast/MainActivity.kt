package com.example.gaot_cast

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {

    companion object {
        private const val METHOD_CHANNEL = "com.pulsecast.app/control"
        private const val EVENT_CHANNEL = "com.pulsecast.app/status"
        private const val REQ_MEDIA_PROJECTION = 2001
        private const val REQ_PERMISSIONS = 2002
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var eventSink: EventChannel.EventSink? = null
    private var pendingMethodResult: MethodChannel.Result? = null
    private var pendingConfig: Map<String, Any>? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, METHOD_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "startStream" -> {
                        val args = call.arguments as? Map<String, Any> ?: emptyMap()
                        pendingConfig = args
                        pendingMethodResult = result
                        ensurePermissionsAndRequestProjection()
                    }
                    "stopStream" -> {
                        val stopIntent = Intent(this, ScreenCastService::class.java).apply {
                            action = ScreenCastService.ACTION_STOP
                        }
                        startService(stopIntent)
                        result.success(true)
                    }
                    "pauseStream" -> {
                        val pauseIntent = Intent(this, ScreenCastService::class.java).apply {
                            action = ScreenCastService.ACTION_PAUSE
                        }
                        startService(pauseIntent)
                        result.success(true)
                    }
                    "resumeStream" -> {
                        val resumeIntent = Intent(this, ScreenCastService::class.java).apply {
                            action = ScreenCastService.ACTION_RESUME
                        }
                        startService(resumeIntent)
                        result.success(true)
                    }
                    "saveRound" -> {
                        val saveIntent = Intent(this, ScreenCastService::class.java).apply {
                            action = ScreenCastService.ACTION_SAVE_ROUND
                        }
                        startService(saveIntent)
                        result.success(true)
                    }
                    else -> result.notImplemented()
                }
            }

        EventChannel(flutterEngine.dartExecutor.binaryMessenger, EVENT_CHANNEL)
            .setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    eventSink = events
                    CastStatusBus.setListener(object : CastStatusBus.Listener {
                        override fun onStatusChanged(status: Map<String, Any>) {
                            mainHandler.post { eventSink?.success(status) }
                        }
                    })
                }

                override fun onCancel(arguments: Any?) {
                    CastStatusBus.setListener(null)
                    eventSink = null
                }
            })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleTileIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleTileIntent(intent)
    }

    private fun handleTileIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(PulseCastTileService.EXTRA_TILE_START, false) == true) {
            intent.removeExtra(PulseCastTileService.EXTRA_TILE_START)
            if (!CastStatusBus.isStreaming) {
                pendingConfig = mapOf(
                    "width" to 1280,
                    "height" to 720,
                    "fps" to 60,
                    "bitrateBps" to 8_000_000,
                    "gameAudio" to true,
                    "micAudio" to true,
                    "roundBuffer" to false
                )
                ensurePermissionsAndRequestProjection()
            }
        }
    }

    private fun ensurePermissionsAndRequestProjection() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_PERMISSIONS)
        } else {
            launchMediaProjectionPrompt()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            launchMediaProjectionPrompt()
        }
    }

    private fun launchMediaProjectionPrompt() {
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(pm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_MEDIA_PROJECTION) return

        if (resultCode == Activity.RESULT_OK && data != null) {
            val cfg = pendingConfig ?: emptyMap()
            val serviceIntent = Intent(this, ScreenCastService::class.java).apply {
                action = ScreenCastService.ACTION_START
                putExtra(ScreenCastService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ScreenCastService.EXTRA_DATA, data)
                putExtra(ScreenCastService.EXTRA_WIDTH, (cfg["width"] as? Number)?.toInt() ?: 1280)
                putExtra(ScreenCastService.EXTRA_HEIGHT, (cfg["height"] as? Number)?.toInt() ?: 720)
                putExtra(ScreenCastService.EXTRA_FPS, (cfg["fps"] as? Number)?.toInt() ?: 60)
                putExtra(ScreenCastService.EXTRA_BITRATE, (cfg["bitrateBps"] as? Number)?.toInt() ?: 8_000_000)
                putExtra(ScreenCastService.EXTRA_CODEC, cfg["codec"] as? String ?: "h264")
                putExtra(ScreenCastService.EXTRA_ORIENTATION, cfg["orientation"] as? String ?: "auto")
                putExtra(ScreenCastService.EXTRA_GAME_AUDIO, cfg["gameAudio"] as? Boolean ?: true)
                putExtra(ScreenCastService.EXTRA_MIC_AUDIO, cfg["micAudio"] as? Boolean ?: true)
                putExtra(ScreenCastService.EXTRA_ROUND_BUFFER, cfg["roundBuffer"] as? Boolean ?: false)
                putExtra(ScreenCastService.EXTRA_PRIVACY_SHIELD, cfg["privacyShield"] as? Boolean ?: true)
                putExtra(ScreenCastService.EXTRA_THERMAL_GUARD, cfg["thermalGuard"] as? Boolean ?: true)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            pendingMethodResult?.success(true)
        } else {
            pendingMethodResult?.success(false)
        }
        pendingMethodResult = null
        pendingConfig = null
    }
}
