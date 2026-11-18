// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import org.tossi.mcx.core.VideoSink
import org.tossi.mcx.core.media.VideoFrame

/**
 * The hardware H.264 decoder, drawing on the screen's surface (the video screen gives it: [setSurface]). Frames are
 * fed as Annex-B with their SPS and PPS in band; with no surface yet, or a decoder that fails, frames are dropped
 * until the next keyframe (the engine asks for keyframes when the picture is lost).
 */
class SurfaceVideoSink : VideoSink {
    private var codec: MediaCodec? = null
    @Volatile private var surface: Surface? = null
    private var waitKey = true
    private val info = MediaCodec.BufferInfo()

    /** The surface to draw on (null: none shown now). A new surface starts a new decoder at the next keyframe. */
    @Synchronized
    fun setSurface(s: Surface?) {
        if (s === surface) return
        surface = s
        release()
    }

    override fun start() {}

    @Synchronized
    override fun write(frame: VideoFrame) {
        val s = surface ?: return
        if (waitKey && !frame.keyframe) return
        try {
            val c = codec ?: open(s)
            val index = c.dequeueInputBuffer(10_000)
            if (index < 0) return // the decoder is behind: this frame is dropped
            val buf = c.getInputBuffer(index) ?: return
            buf.clear()
            var n = 0
            for (nal in frame.nals) {
                if (buf.remaining() < nal.size + 4) break
                buf.put(START)
                buf.put(nal)
                n += nal.size + 4
            }
            c.queueInputBuffer(index, 0, n, frame.timestampUs, if (frame.keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            waitKey = false
            while (true) {
                val out = c.dequeueOutputBuffer(info, 0)
                if (out < 0) break
                c.releaseOutputBuffer(out, true) // drawn on the surface
            }
        } catch (e: Exception) {
            AppLog.failure("video decoder", e)
            release()
        }
    }

    private fun open(s: Surface): MediaCodec {
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720), s, null, 0)
        c.start()
        codec = c
        return c
    }

    @Synchronized
    override fun stop() = release()

    private fun release() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        waitKey = true
    }

    private companion object {
        val START = byteArrayOf(0, 0, 0, 1)
    }
}
