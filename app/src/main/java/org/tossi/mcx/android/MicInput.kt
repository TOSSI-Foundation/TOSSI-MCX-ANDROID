// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import org.tossi.mcx.core.AudioInput

/**
 * The microphone: 8 kHz mono PCM16 from the voice-communication source (the platform's call tuning), with echo
 * cancelling and noise suppression when the device has them. [read] blocks for one frame; [stop] wakes it up.
 */
class MicInput(private val context: Context) : AudioInput {
    private val lock = Any()     // start / stop
    private val readLock = Any() // held while a read is in progress, so release never races a read

    @Volatile private var record: AudioRecord? = null
    private var echo: AcousticEchoCanceler? = null
    private var noise: NoiseSuppressor? = null

    @SuppressLint("MissingPermission") // checked just below
    override fun start() {
        synchronized(lock) {
            if (record != null) return
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("microphone permission not granted")
            }
            val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val size = maxOf(min, FRAME_BYTES * BUFFER_FRAMES)
            val r = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(size)
                .build()
            if (r.state != AudioRecord.STATE_INITIALIZED) {
                r.release()
                throw IllegalStateException("microphone unavailable")
            }
            if (AcousticEchoCanceler.isAvailable()) echo = AcousticEchoCanceler.create(r.audioSessionId)?.apply { enabled = true }
            if (NoiseSuppressor.isAvailable()) noise = NoiseSuppressor.create(r.audioSessionId)?.apply { enabled = true }
            r.startRecording()
            record = r
        }
    }

    /** Fills [frame] (160 samples = 20 ms); returns the samples read, or -1 when stopped. */
    override fun read(frame: ShortArray): Int = synchronized(readLock) {
        val r = record ?: return -1
        var off = 0
        while (off < frame.size) {
            val n = r.read(frame, off, frame.size - off, AudioRecord.READ_BLOCKING)
            if (n <= 0) return if (off > 0) off else -1
            off += n
        }
        off
    }

    override fun stop() {
        val (r, effects) = synchronized(lock) {
            val current = record ?: return
            record = null
            val fx: List<AudioEffect?> = listOf(echo, noise)
            echo = null
            noise = null
            current to fx
        }
        try {
            r.stop() // unblocks a read in progress
        } catch (_: IllegalStateException) {
        }
        synchronized(readLock) {
            effects.forEach { it?.release() }
            r.release()
        }
    }

    companion object {
        const val SAMPLE_RATE = 8000
        const val FRAME_SAMPLES = 160
        const val FRAME_BYTES = FRAME_SAMPLES * 2
        private const val BUFFER_FRAMES = 8
    }
}
