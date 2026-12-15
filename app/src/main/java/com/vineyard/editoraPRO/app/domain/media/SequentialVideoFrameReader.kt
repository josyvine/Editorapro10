package com.vineyard.editoraPRO.app.domain.media

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Dedicated sequential video frame reader for deterministic hardware exports and preview proxy renders.
 * Isolates export frame decoding from UI thread contention, enforces forward frame stepping, and caches
 * recently decoded frame states to eliminate the drastic background speed drops that occur when the app is minimized.
 */
class SequentialVideoFrameReader(
    private val videoFile: File,
    private val durationSec: Float,
    private val maxEdge: Int = 1080
) {
    private val lock = Any()
    private var retriever: MediaMetadataRetriever? = null
    private var lastTimeSec: Float = -1f
    private var lastBitmap: Bitmap? = null

    @Volatile
    private var isReleased: Boolean = false

    private fun getRetriever(): MediaMetadataRetriever? {
        if (isReleased) return null
        if (retriever == null && videoFile.exists()) {
            retriever = MediaMetadataRetriever().apply {
                runCatching { setDataSource(videoFile.absolutePath) }
            }
        }
        return retriever
    }

    /**
     * Reads a video frame at [timeSec] dynamically on the fly.
     * Reuses near-identical sequential frames when stepping forward at high frame rates,
     * avoiding expensive redundant keyframe seeking on background CPU cores.
     */
    fun readFrameAt(timeSec: Float): Bitmap? {
        if (isReleased || !videoFile.exists()) return null
        val safeDur = durationSec.coerceAtLeast(0.1f)
        val wrapped = ((timeSec % safeDur) + safeDur) % safeDur
        val clamped = min(max(0f, wrapped), max(0f, safeDur - 0.03f))

        // Check if the requested timestamp matches the cached sequential frame (within half a frame at 30fps)
        synchronized(lock) {
            val cached = lastBitmap
            if (cached != null && !cached.isRecycled && abs(clamped - lastTimeSec) < 0.016f) {
                return cached.copy(Bitmap.Config.ARGB_8888, false)
            }
        }

        val r = synchronized(lock) { getRetriever() } ?: return null
        val timeUs = (clamped * 1_000_000f).toLong()

        val raw = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                r.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, maxEdge, maxEdge)
            } else {
                r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
            }
        }.getOrNull() ?: runCatching {
            r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }.getOrNull() ?: return null

        val argb = if (raw.config != Bitmap.Config.ARGB_8888) {
            raw.copy(Bitmap.Config.ARGB_8888, false).also { raw.recycle() }
        } else {
            raw
        }

        val scaled = if (max(argb.width, argb.height) > maxEdge) {
            val scale = maxEdge.toFloat() / max(argb.width, argb.height).toFloat()
            val nw = (argb.width * scale).roundToInt().coerceAtLeast(2)
            val nh = (argb.height * scale).roundToInt().coerceAtLeast(2)
            Bitmap.createScaledBitmap(argb, nw, nh, true).also {
                if (it !== argb) argb.recycle()
            }
        } else {
            argb
        }

        synchronized(lock) {
            val prev = lastBitmap
            lastBitmap = scaled.copy(Bitmap.Config.ARGB_8888, false)
            lastTimeSec = clamped
            if (prev != null && prev !== lastBitmap && !prev.isRecycled) {
                prev.recycle()
            }
        }

        return scaled
    }

    fun release() {
        synchronized(lock) {
            isReleased = true
            runCatching { retriever?.release() }
            retriever = null
            if (lastBitmap?.isRecycled == false) {
                lastBitmap?.recycle()
            }
            lastBitmap = null
        }
    }
}