// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface
import org.tossi.mcx.core.VideoSource
import org.tossi.mcx.core.media.Nal
import org.tossi.mcx.core.media.VideoFrame
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A camera (the back one by default; [flip] changes it while sending) through the hardware H.264 encoder (TS 26.281:
 * Constrained Baseline): the camera draws straight into the encoder's input surface, and into the sender's preview
 * when the video screen gives one ([setPreview]). The encoder's output is cut into NAL units; every keyframe gets the
 * SPS and PPS before it (the encoder gives them once, as its codec config), so a receiver can start at any keyframe.
 */
class CameraVideoSource(context: Context) : VideoSource {
    private val app = context.applicationContext
    private val frames = LinkedBlockingQueue<VideoFrame>(30)
    private var thread: HandlerThread? = null
    private var codec: MediaCodec? = null
    private var input: Surface? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    @Volatile private var config: List<ByteArray> = emptyList() // SPS, PPS
    private var handler: Handler? = null
    private var preview: Surface? = null // the sender's own picture on screen; null: not shown
    private var previewRefused = false // this camera could not draw on the preview too: video goes on without it
    @Volatile var facing: Int = CameraCharacteristics.LENS_FACING_BACK // the camera used (next start, or now: flip)
        private set

    /** Whether this phone has a camera on the other side to flip to. */
    fun canFlip(): Boolean = runCatching {
        val cm = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        cm.cameraIdList.map { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) }.toSet()
            .containsAll(listOf(CameraCharacteristics.LENS_FACING_BACK, CameraCharacteristics.LENS_FACING_FRONT))
    }.getOrDefault(false)

    /**
     * The other camera (front <-> back): while sending, the camera reopens on the same encoder, a keyframe first.
     * Every camera change runs on the camera's own thread, one at a time (a camera call from the UI thread that
     * throws would close the app: live 2026-11-12).
     */
    @Synchronized
    fun flip() {
        facing = if (facing == CameraCharacteristics.LENS_FACING_BACK) CameraCharacteristics.LENS_FACING_FRONT
        else CameraCharacteristics.LENS_FACING_BACK
        reopen()
    }

    /** Where the sender's own picture is drawn (the video screen's preview surface); null: none. */
    @Synchronized
    fun setPreview(s: Surface?) {
        if (s === preview) return
        preview = s
        previewRefused = false
        reopen()
    }

    private var generation = 0 // each open of the camera; a camera that opens for an older one closes itself

    /** The camera again, on its thread, with the targets and the side as they are now (the encoder goes on). */
    private fun reopen() {
        val h = handler ?: return
        h.post {
            synchronized(this) {
                val enc = input ?: return@post
                runCatching { session?.close() }
                runCatching { camera?.close() }
                session = null
                camera = null
                openCamera(enc, h)
            }
            requestKeyframe()
        }
    }

    @SuppressLint("MissingPermission") // the service starts a video transmission only with the camera permission
    @Synchronized
    override fun start() {
        if (codec != null) return
        val t = HandlerThread("mcx-camera").also { it.start() }
        thread = t
        val handler = Handler(t.looper)
        this.handler = handler
        // the exact profile first; an encoder that refuses it (some phones' hardware) gets the plain settings
        val c = try {
            newEncoder(handler, exact = true)
        } catch (e: Exception) {
            AppLog.failure("video encoder refused Constrained Baseline 3.1, trying its defaults", e)
            newEncoder(handler, exact = false)
        }
        val surface = c.createInputSurface()
        c.start()
        codec = c
        input = surface
        AppLog.info("video encoder started", "size=${WIDTH}x$HEIGHT fps=$FPS")
        handler.post { synchronized(this) { if (input === surface) openCamera(surface, handler) } }
    }

    private fun newEncoder(handler: Handler, exact: Boolean): MediaCodec {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEYFRAME_EVERY_S)
            if (exact) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            }
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {} // a surface feeds it
            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                try {
                    output(codec, index, info)
                } catch (e: IllegalStateException) { // the encoder was stopped meanwhile (Stop sending, Leave)
                }
            }

            private fun output(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                try {
                    val buf = codec.getOutputBuffer(index) ?: return
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.get(bytes, 0, info.size)
                    val nals = splitAnnexB(bytes)
                    when {
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 -> config = nals
                        nals.isEmpty() -> {}
                        else -> {
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 || nals.any { Nal.type(it) == Nal.IDR }
                            val all = if (key && nals.none { Nal.type(it) == Nal.SPS }) config + nals else nals
                            if (!frames.offer(VideoFrame(all, info.presentationTimeUs, key))) {
                                frames.poll() // the sender fell behind: the oldest goes
                                frames.offer(VideoFrame(all, info.presentationTimeUs, key))
                            }
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
            }
            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                AppLog.failure("video encoder", e)
            }
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
        }, handler)
        try {
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            c.release()
            throw e
        }
        return c
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(surface: Surface, handler: Handler) {
        val cm = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing }
            ?: cm.cameraIdList.firstOrNull() ?: throw IllegalStateException("no camera")
        val targets = listOfNotNull(surface, preview?.takeIf { it.isValid && !previewRefused })
        val gen = ++generation
        val callback = object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                synchronized(this@CameraVideoSource) {
                    if (input !== surface || gen != generation) { // stopped, or a newer open was asked meanwhile
                        device.close()
                        return
                    }
                    camera = device
                }
                try {
                    configure(device, targets, surface, handler, gen)
                } catch (e: Exception) { // a surface gone meanwhile, the camera closed by the system
                    AppLog.failure("camera session not created", e)
                    if (targets.size > 1) synchronized(this@CameraVideoSource) {
                        previewRefused = true
                        if (input === surface && gen == generation) reopen()
                    }
                }
            }
            override fun onDisconnected(device: CameraDevice) = device.close()
            override fun onError(device: CameraDevice, error: Int) {
                AppLog.warn("camera error", "code=$error")
                device.close()
            }
        }
        try {
            cm.openCamera(id, callback, handler)
        } catch (e: Exception) { // busy, disabled by policy, no permission: video stops, the app goes on
            AppLog.failure("camera not opened", e)
        }
    }

    private fun configure(device: CameraDevice, targets: List<Surface>, surface: Surface, handler: Handler, gen: Int) {
                @Suppress("DEPRECATION") // createCaptureSession(SessionConfiguration) needs an executor: the same thing
                device.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        synchronized(this@CameraVideoSource) {
                            if (gen != generation || input !== surface) {
                                runCatching { s.close() }
                                return
                            }
                            session = s
                        }
                        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            targets.forEach(::addTarget)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(FPS, FPS))
                        }.build()
                        runCatching { s.setRepeatingRequest(req, null, handler) }
                            .onSuccess { AppLog.info("camera sending", "facing=${if (facing == CameraCharacteristics.LENS_FACING_FRONT) "front" else "back"} preview=${targets.size > 1}") }
                            .onFailure { AppLog.failure("camera request refused", it) }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        AppLog.warn("camera session not configured", "targets=${targets.size}")
                        if (targets.size > 1) synchronized(this@CameraVideoSource) { // sending matters more than seeing it
                            previewRefused = true
                            if (input === surface && gen == generation) reopen()
                        }
                    }
                }, handler)
    }

    override fun read(timeoutMs: Long): VideoFrame? = frames.poll(timeoutMs, TimeUnit.MILLISECONDS)

    override fun requestKeyframe() {
        runCatching { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    @Synchronized
    override fun stop() {
        runCatching { session?.close() }
        runCatching { camera?.close() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { input?.release() }
        thread?.quitSafely()
        session = null
        camera = null
        codec = null
        input = null
        thread = null
        handler = null
        frames.clear()
    }

    companion object {
        const val WIDTH = 640
        const val HEIGHT = 480
        const val FPS = 15
        const val BITRATE = 1_000_000 // inside the 1500 kbit/s the network guarantees an MC video stream
        const val KEYFRAME_EVERY_S = 2

        /** The NAL units of an Annex-B stream (00 00 01 or 00 00 00 01 before each), without their start codes. */
        fun splitAnnexB(b: ByteArray): List<ByteArray> {
            val out = ArrayList<ByteArray>()
            var start = -1
            var i = 0
            while (i + 2 < b.size) {
                if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                    if (start >= 0) {
                        var end = i
                        if (end > start && b[end - 1].toInt() == 0) end-- // 00 00 00 01: the extra zero
                        if (end > start) out += b.copyOfRange(start, end)
                    }
                    i += 3
                    start = i
                    continue
                }
                i++
            }
            if (start in 0 until b.size) out += b.copyOfRange(start, b.size)
            return out
        }
    }
}
