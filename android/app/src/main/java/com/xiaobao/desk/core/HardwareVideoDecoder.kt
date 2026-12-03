package com.xiaobao.desk.core

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class HardwareVideoDecoder {
    private val tag = "HardwareVideoDecoder"
    private val lock = Any()

    private val _videoSizeFlow = MutableStateFlow(1920 to 1080)
    val videoSizeFlow: StateFlow<Pair<Int, Int>> = _videoSizeFlow.asStateFlow()

    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var currentMime: String = ""
    private var currentWidth: Int = 1920
    private var currentHeight: Int = 1080
    private var hasStreamDimensions = false
    private var csdBuffer: ByteArray? = null
    private var lastKeyframeBytes: ByteArray? = null
    private var lastKeyframePtsUs: Long = 0L
    private var configured = false

    fun notifyStreamDimensions(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        synchronized(lock) {
            val changed = !hasStreamDimensions || currentWidth != width || currentHeight != height
            currentWidth = width
            currentHeight = height
            hasStreamDimensions = true
            if (changed) {
                _videoSizeFlow.value = width to height
            }
        }
    }

    fun attachSurface(newSurface: Surface?, width: Int = 1920, height: Int = 1080) {
        synchronized(lock) {
            if (surface === newSurface && configured) return
            releaseCodecLocked()
            surface = newSurface
            if (!hasStreamDimensions && width > 0 && height > 0) {
                currentWidth = width
                currentHeight = height
            }
            if (newSurface != null && currentMime.isNotEmpty() && csdBuffer != null) {
                initCodecLocked(currentMime, csdBuffer)
                val cachedKey = lastKeyframeBytes
                if (configured && cachedKey != null && cachedKey.isNotEmpty()) {
                    queueInputLocked(lastKeyframePtsUs, cachedKey, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    drainOutputLocked()
                }
            }
        }
    }

    fun detachSurface() {
        synchronized(lock) {
            releaseCodecLocked()
            surface = null
        }
    }

    fun onVideoFrame(ptsUs: Long, flags: Int, nalData: ByteArray) {
        if (nalData.isEmpty()) return
        val isHevc = (flags and Protocol.VIDEO_FLAG_HEVC) != 0
        val isConfig = (flags and Protocol.VIDEO_FLAG_CODEC_CONFIG) != 0
        val isKeyframe = (flags and Protocol.VIDEO_FLAG_KEYFRAME) != 0
        val mime = if (isHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC

        synchronized(lock) {
            if (mime != currentMime) {
                currentMime = mime
                csdBuffer = null
                lastKeyframeBytes = null
                lastKeyframePtsUs = 0L
                releaseCodecLocked()
            }

            val cfgBytes: ByteArray?
            val pictureBytes: ByteArray?
            if (isConfig) {
                val split = splitAnnexBNalus(nalData, isHevc)
                cfgBytes = split.first
                pictureBytes = split.second
                if (cfgBytes != null && cfgBytes.isNotEmpty()) {
                    csdBuffer = cfgBytes
                }
            } else {
                cfgBytes = null
                pictureBytes = nalData
            }

            if (isKeyframe && pictureBytes != null && pictureBytes.isNotEmpty()) {
                lastKeyframeBytes = pictureBytes.copyOf()
                lastKeyframePtsUs = ptsUs
            }

            if (!configured) {
                if (surface == null || csdBuffer == null) {
                    return
                }
                initCodecLocked(mime, csdBuffer)
                if (!configured) return
            } else if (cfgBytes != null && cfgBytes.isNotEmpty()) {
                queueInputLocked(ptsUs, cfgBytes, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
            }

            if (pictureBytes != null && pictureBytes.isNotEmpty()) {
                val mcFlags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                queueInputLocked(ptsUs, pictureBytes, mcFlags)
                drainOutputLocked()
            } else {
                drainOutputLocked()
            }
        }
    }

    private fun initCodecLocked(mime: String, csd: ByteArray?) {
        val targetSurface = surface ?: return
        val initW = currentWidth.coerceAtLeast(1280)
        val initH = currentHeight.coerceAtLeast(720)
        try {
            val mc = MediaCodec.createDecoderByType(mime)
            val format = buildVideoFormat(mime, initW, initH, csd, allowLowLatency = true)
            try {
                mc.configure(format, targetSurface, null, 0)
            } catch (e: Exception) {
                Log.w(tag, "Low-latency configure failed for $mime, retrying standard config: ${e.message}")
                val fallbackFmt = buildVideoFormat(mime, initW, initH, csd, allowLowLatency = false)
                mc.configure(fallbackFmt, targetSurface, null, 0)
            }
            mc.start()
            codec = mc
            configured = true
        } catch (e: Exception) {
            Log.e(tag, "Failed to init MediaCodec for $mime", e)
            releaseCodecLocked()
        }
    }

    private fun buildVideoFormat(
        mime: String,
        width: Int,
        height: Int,
        csd: ByteArray?,
        allowLowLatency: Boolean
    ): MediaFormat = MediaFormat.createVideoFormat(mime, width, height).apply {
        if (csd != null && csd.isNotEmpty()) {
            setByteBuffer("csd-0", ByteBuffer.wrap(csd))
        }
        setInteger(MediaFormat.KEY_MAX_WIDTH, maxOf(3840, width))
        setInteger(MediaFormat.KEY_MAX_HEIGHT, maxOf(2400, height))
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
        setInteger(MediaFormat.KEY_PRIORITY, 0)
        setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
        if (allowLowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
    }

    private fun queueInputLocked(ptsUs: Long, data: ByteArray, flags: Int) {
        val mc = codec ?: return
        try {
            val inIdx = mc.dequeueInputBuffer(8000L)
            if (inIdx >= 0) {
                val buf = mc.getInputBuffer(inIdx) ?: return
                buf.clear()
                if (data.size <= buf.capacity()) {
                    buf.put(data)
                    mc.queueInputBuffer(inIdx, 0, data.size, ptsUs, flags)
                } else {
                    Log.w(tag, "Dropping oversized NAL (${data.size} > ${buf.capacity()})")
                    mc.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                }
            }
        } catch (e: Exception) {
            Log.w(tag, "queueInputBuffer error, resetting decoder", e)
            releaseCodecLocked()
        }
    }

    private fun drainOutputLocked() {
        val mc = codec ?: return
        val info = MediaCodec.BufferInfo()
        try {
            var latestIdx = -1
            while (true) {
                val outIdx = mc.dequeueOutputBuffer(info, 0L)
                when {
                    outIdx >= 0 -> {
                        if (latestIdx >= 0) {
                            mc.releaseOutputBuffer(latestIdx, false)
                        }
                        latestIdx = outIdx
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = mc.outputFormat
                        Log.d(tag, "Decoder output format changed: $fmt")
                        val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                        val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                        if (w > 0 && h > 0) {
                            currentWidth = w
                            currentHeight = h
                            hasStreamDimensions = true
                            _videoSizeFlow.value = w to h
                        }
                    }
                    else -> break
                }
            }
            if (latestIdx >= 0) {
                mc.releaseOutputBuffer(latestIdx, true)
            }
        } catch (e: Exception) {
            Log.w(tag, "drainOutput error", e)
            releaseCodecLocked()
        }
    }

    private fun releaseCodecLocked() {
        configured = false
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
    }

    fun release() {
        synchronized(lock) {
            releaseCodecLocked()
            surface = null
            csdBuffer = null
            lastKeyframeBytes = null
            lastKeyframePtsUs = 0L
            currentMime = ""
            hasStreamDimensions = false
        }
    }

    companion object {
        /**
         * Splits an Annex-B bitstream into (parameterSetsOnly, pictureNalusOnly).
         * H.264 parameter sets: SPS(7), PPS(8).
         * HEVC parameter sets: VPS(32), SPS(33), PPS(34).
         */
        fun splitAnnexBNalus(data: ByteArray, isHevc: Boolean): Pair<ByteArray?, ByteArray?> {
            val len = data.size
            if (len < 4) return null to data

            val starts = ArrayList<Pair<Int, Int>>(8)
            var i = 0
            while (i + 3 < len) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    if (data[i + 2] == 1.toByte()) {
                        starts.add(i to 3)
                        i += 3
                        continue
                    } else if (i + 4 < len && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                        starts.add(i to 4)
                        i += 4
                        continue
                    }
                }
                i++
            }
            if (starts.isEmpty()) return null to data

            val cfgOut = ByteArrayOutputStream()
            val picOut = ByteArrayOutputStream()
            for (idx in starts.indices) {
                val (scPos, scLen) = starts[idx]
                val nextPos = if (idx + 1 < starts.size) starts[idx + 1].first else len
                val hdrPos = scPos + scLen
                if (hdrPos >= nextPos) continue
                val hdr = data[hdrPos].toInt() and 0xFF
                val isParamSet = if (isHevc) {
                    val nalType = (hdr shr 1) and 0x3F
                    nalType == 32 || nalType == 33 || nalType == 34
                } else {
                    val nalType = hdr and 0x1F
                    nalType == 7 || nalType == 8
                }
                val unitLen = nextPos - scPos
                if (isParamSet) {
                    cfgOut.write(data, scPos, unitLen)
                } else {
                    picOut.write(data, scPos, unitLen)
                }
            }
            val cfg = if (cfgOut.size() > 0) cfgOut.toByteArray() else null
            val pic = if (picOut.size() > 0) picOut.toByteArray() else null
            return cfg to pic
        }
    }
}
