package com.example.gaot_cast

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference

/**
 * Binary framing protocol for PulseCast USB/ADB TCP transport (127.0.0.1:27183):
 *   [1 byte  channelId: 0=Video(H264/HEVC), 1=GameAudio(48kHz stereo S16LE), 2=MicAudio(48kHz mono S16LE), 3=Meta(UTF-8 JSON)]
 *   [8 bytes ptsNanos: big-endian int64 from SystemClock.elapsedRealtimeNanos()]
 *   [4 bytes payloadLen: big-endian int32]
 *   [N bytes payload]
 */
object Protocol {
    const val TCP_PORT = 27183
    const val HEADER_SIZE = 13

    const val CHANNEL_H264: Byte = 0
    const val CHANNEL_GAME_AUDIO: Byte = 1
    const val CHANNEL_MIC_AUDIO: Byte = 2
    const val CHANNEL_META: Byte = 3

    const val AUDIO_SAMPLE_RATE = 48_000
    const val GAME_AUDIO_CHANNELS = 2
    const val MIC_AUDIO_CHANNELS = 1

    fun writeHeader(
        buf: ByteBuffer,
        channelId: Byte,
        ptsNanos: Long,
        payloadLen: Int
    ) {
        buf.clear()
        buf.order(ByteOrder.BIG_ENDIAN)
        buf.put(channelId)
        buf.putLong(ptsNanos)
        buf.putInt(payloadLen)
        buf.flip()
    }
}

class FramePacket(
    val channelId: Byte,
    val ptsNanos: Long,
    val payload: ByteArray,
    val isKeyFrame: Boolean = false,
    val isCodecConfig: Boolean = false
)

/**
 * Lightweight lock-free status bridge between ScreenCastService, PulseCastTileService,
 * and MainActivity's EventChannel.
 */
object CastStatusBus {
    interface Listener {
        fun onStatusChanged(status: Map<String, Any>)
    }

    @Volatile
    var isStreaming: Boolean = false
        private set

    private val listenerRef = AtomicReference<Listener?>(null)
    private val lastStatusRef = AtomicReference<Map<String, Any>>(
        mapOf(
            "state" to "idle",
            "fps" to 0,
            "droppedFrames" to 0,
            "clientConnected" to false,
            "audioMutedWarning" to false,
            "thermalWarning" to false,
            "warningMessage" to ""
        )
    )

    fun setListener(listener: Listener?) {
        listenerRef.set(listener)
        listener?.onStatusChanged(lastStatusRef.get())
    }

    fun publish(
        streaming: Boolean,
        state: String,
        fps: Int,
        droppedFrames: Int,
        clientConnected: Boolean,
        audioMutedWarning: Boolean,
        thermalWarning: Boolean = false,
        warningMessage: String = "",
        roundSavedPath: String = ""
    ) {
        isStreaming = streaming
        val map = HashMap<String, Any>(10)
        map["state"] = state
        map["fps"] = fps
        map["droppedFrames"] = droppedFrames
        map["clientConnected"] = clientConnected
        map["audioMutedWarning"] = audioMutedWarning
        map["thermalWarning"] = thermalWarning
        map["warningMessage"] = warningMessage
        if (roundSavedPath.isNotEmpty()) {
            map["roundSavedPath"] = roundSavedPath
        }
        lastStatusRef.set(map)
        listenerRef.get()?.onStatusChanged(map)
    }
}
