package com.example.gaot_cast

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Optional, bounded in-memory ring buffer of encoded H.264 NAL units + Game Audio PCM.
 * Default is OFF. When enabled, retains up to [maxDurationNanos] (e.g. 60s) and caps total
 * memory at [maxBytes] (e.g. 48 MB) so mid-range devices never hit OOM.
 *
 * Saving a round writes H.264 directly via MediaMuxer (zero video re-encoding) and encodes
 * the buffered PCM to AAC in a single fast background pass.
 */
class RoundRingBuffer(
    private val maxDurationNanos: Long = 60_000_000_000L,
    private val maxBytes: Long = 48L * 1024L * 1024L
) {
    private val lock = Any()
    private val videoQueue = ArrayDeque<FramePacket>()
    private val audioQueue = ArrayDeque<FramePacket>()

    @Volatile
    private var codecConfigPacket: FramePacket? = null
    private var totalBytes: Long = 0L

    fun offer(packet: FramePacket) {
        if (packet.channelId == Protocol.CHANNEL_H264 && packet.isCodecConfig) {
            codecConfigPacket = packet
            return
        }
        if (packet.channelId != Protocol.CHANNEL_H264 && packet.channelId != Protocol.CHANNEL_GAME_AUDIO) {
            return
        }

        synchronized(lock) {
            val copy = FramePacket(
                channelId = packet.channelId,
                ptsNanos = packet.ptsNanos,
                payload = packet.payload,
                isKeyFrame = packet.isKeyFrame,
                isCodecConfig = false
            )
            if (packet.channelId == Protocol.CHANNEL_H264) {
                videoQueue.addLast(copy)
            } else {
                audioQueue.addLast(copy)
            }
            totalBytes += copy.payload.size

            val cutoffPts = packet.ptsNanos - maxDurationNanos
            trimOldest(cutoffPts)
        }
    }

    private fun trimOldest(cutoffPts: Long) {
        while ((videoQueue.isNotEmpty() && videoQueue.first().ptsNanos < cutoffPts) ||
            (totalBytes > maxBytes && videoQueue.size > 1)
        ) {
            val removed = videoQueue.removeFirst()
            totalBytes -= removed.payload.size
        }
        while (audioQueue.isNotEmpty() && (audioQueue.first().ptsNanos < cutoffPts || totalBytes > maxBytes)) {
            val removed = audioQueue.removeFirst()
            totalBytes -= removed.payload.size
        }
    }

    fun clear() {
        synchronized(lock) {
            videoQueue.clear()
            audioQueue.clear()
            totalBytes = 0L
            codecConfigPacket = null
        }
    }

    fun saveToMp4Async(
        context: Context,
        width: Int,
        height: Int,
        onComplete: (String?) -> Unit
    ) {
        val csd = codecConfigPacket ?: run {
            onComplete(null)
            return
        }

        val videoSnapshot: List<FramePacket>
        val audioSnapshot: List<FramePacket>
        synchronized(lock) {
            if (videoQueue.isEmpty()) {
                onComplete(null)
                return
            }
            val list = videoQueue.toList()
            val firstIdrIdx = list.indexOfFirst { it.isKeyFrame }
            if (firstIdrIdx < 0) {
                onComplete(null)
                return
            }
            videoSnapshot = list.subList(firstIdrIdx, list.size)
            val startPts = videoSnapshot.first().ptsNanos
            audioSnapshot = audioQueue.filter { it.ptsNanos >= startPts }
        }

        Thread({
            val saved = writeMp4(context, width, height, csd, videoSnapshot, audioSnapshot)
            onComplete(saved)
        }, "PulseCast-SaveRound").start()
    }

    private fun writeMp4(
        context: Context,
        width: Int,
        height: Int,
        csd: FramePacket,
        videoFrames: List<FramePacket>,
        audioFrames: List<FramePacket>
    ): String? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "PulseCast_$stamp.mp4"
        val tempFile = File(context.cacheDir, fileName)

        var muxer: MediaMuxer? = null
        return try {
            muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(csd.payload))
            }
            val videoTrack = muxer.addTrack(videoFormat)

            val hasAudio = audioFrames.isNotEmpty()
            var audioTrack = -1
            var aacEncoder: MediaCodec? = null
            if (hasAudio) {
                val aacFormat = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC,
                    Protocol.AUDIO_SAMPLE_RATE,
                    Protocol.GAME_AUDIO_CHANNELS
                ).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                }
                aacEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
                audioTrack = awaitAacTrack(aacEncoder, muxer)
            }

            muxer.start()

            val basePtsUs = videoFrames.first().ptsNanos / 1000L
            val vInfo = MediaCodec.BufferInfo()
            for (frame in videoFrames) {
                val ptsUs = ((frame.ptsNanos / 1000L) - basePtsUs).coerceAtLeast(0L)
                vInfo.set(
                    0,
                    frame.payload.size,
                    ptsUs,
                    if (frame.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                )
                muxer.writeSampleData(videoTrack, ByteBuffer.wrap(frame.payload), vInfo)
            }

            if (aacEncoder != null && audioTrack >= 0) {
                encodeAndMuxPcm(aacEncoder, muxer, audioTrack, audioFrames, basePtsUs)
                aacEncoder.stop()
                aacEncoder.release()
            }

            muxer.stop()
            muxer.release()
            muxer = null

            publishToMediaStore(context, tempFile, fileName)
        } catch (_: Exception) {
            null
        } finally {
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            if (tempFile.exists()) tempFile.delete()
        }
    }

    private fun awaitAacTrack(encoder: MediaCodec, muxer: MediaMuxer): Int {
        val info = MediaCodec.BufferInfo()
        val inIdx = encoder.dequeueInputBuffer(50_000)
        if (inIdx >= 0) {
            encoder.getInputBuffer(inIdx)?.clear()
            encoder.queueInputBuffer(inIdx, 0, 0, 0, 0)
        }
        for (i in 0 until 20) {
            val outIdx = encoder.dequeueOutputBuffer(info, 20_000)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                return muxer.addTrack(encoder.outputFormat)
            } else if (outIdx >= 0) {
                encoder.releaseOutputBuffer(outIdx, false)
            }
        }
        return -1
    }

    private fun encodeAndMuxPcm(
        encoder: MediaCodec,
        muxer: MediaMuxer,
        audioTrack: Int,
        audioFrames: List<FramePacket>,
        basePtsUs: Long
    ) {
        val info = MediaCodec.BufferInfo()
        var idx = 0
        var eosSent = false
        while (true) {
            if (!eosSent) {
                val inIdx = encoder.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    if (idx < audioFrames.size) {
                        val pkt = audioFrames[idx++]
                        val inBuf = encoder.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        val toWrite = minOf(inBuf.remaining(), pkt.payload.size)
                        inBuf.put(pkt.payload, 0, toWrite)
                        val ptsUs = ((pkt.ptsNanos / 1000L) - basePtsUs).coerceAtLeast(0L)
                        encoder.queueInputBuffer(inIdx, 0, toWrite, ptsUs, 0)
                    } else {
                        encoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                    }
                }
            }
            val outIdx = encoder.dequeueOutputBuffer(info, 10_000)
            if (outIdx >= 0) {
                val outBuf = encoder.getOutputBuffer(outIdx)
                if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    muxer.writeSampleData(audioTrack, outBuf, info)
                }
                encoder.releaseOutputBuffer(outIdx, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && eosSent) {
                break
            }
        }
    }

    private fun publishToMediaStore(context: Context, tempFile: File, fileName: String): String? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/PulseCast")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                tempFile.inputStream().use { it.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "Movies/PulseCast/$fileName"
        } else {
            tempFile.absolutePath
        }
    }
}
