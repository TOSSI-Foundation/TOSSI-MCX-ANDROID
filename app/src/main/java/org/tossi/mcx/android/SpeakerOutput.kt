// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import org.tossi.mcx.core.AudioOutput

/**
 * The loudspeaker path: an 8 kHz mono PCM16 low-latency voice track. Writes never block the network thread: when
 * the track buffer is full the frame is dropped, which bounds the mouth-to-ear delay.
 */
class SpeakerOutput : AudioOutput {
    private val lock = Any()
    private var track: AudioTrack? = null

    override fun start() {
        synchronized(lock) {
            if (track != null) return
            val min = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setBufferSizeInBytes(maxOf(min, FRAME_BYTES * BUFFER_FRAMES))
                .build()
            if (t.state != AudioTrack.STATE_INITIALIZED) {
                t.release()
                throw IllegalStateException("speaker unavailable")
            }
            t.play()
            track = t
        }
    }

    override fun write(frame: ShortArray, count: Int) {
        synchronized(lock) {
            val t = track ?: return
            t.write(frame, 0, count.coerceIn(0, frame.size), AudioTrack.WRITE_NON_BLOCKING)
        }
    }

    override fun stop() {
        synchronized(lock) {
            val t = track ?: return
            track = null
            try {
                t.pause()
                t.flush()
                t.stop()
            } catch (_: IllegalStateException) {
            }
            t.release()
        }
    }

    companion object {
        const val SAMPLE_RATE = 8000
        const val FRAME_BYTES = 160 * 2
        private const val BUFFER_FRAMES = 6 // 120 ms
    }
}
