package com.melvin.sonarlab

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder

/** Speaker/mic plumbing. 48 kHz float mono, raw mic source where the phone allows it. */
object AudioIO {
    var sourceName = "?"
        private set

    private fun micSource(ctx: Context): Int {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val unprocessed = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        sourceName = if (unprocessed) "UNPROCESSED" else "VOICE_RECOGNITION"
        return if (unprocessed) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION
    }

    @Suppress("MissingPermission")
    fun newRecorder(ctx: Context, minFrames: Int): AudioRecord {
        val minBuf = AudioRecord.getMinBufferSize(Dsp.FS, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        return AudioRecord(
            micSource(ctx), Dsp.FS, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT,
            maxOf(minBuf, minFrames * 4)
        )
    }

    fun staticTrack(sig: DoubleArray, volume: Float): AudioTrack {
        val f = FloatArray(sig.size) { sig[it].toFloat() }
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(Dsp.FS).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(f.size * 4)
            .build()
        t.write(f, 0, f.size, AudioTrack.WRITE_BLOCKING)
        t.setVolume(volume)
        return t
    }

    /** Start recording, play tx after a short lead, return the whole recording (0.4 s). */
    fun pingRecord(ctx: Context, tx: DoubleArray, volume: Float): DoubleArray {
        val total = (Dsp.FS * 0.4).toInt()
        val lead = (Dsp.FS * 0.05).toInt()
        val rec = newRecorder(ctx, total)
        val track = staticTrack(tx, volume)
        val buf = FloatArray(total)
        try {
            rec.startRecording()
            var got = 0; var played = false
            while (got < total) {
                val n = rec.read(buf, got, minOf(1024, total - got), AudioRecord.READ_BLOCKING)
                if (n <= 0) break
                got += n
                if (!played && got >= lead) { track.play(); played = true }
            }
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
            try { track.stop() } catch (_: Exception) {}
            track.release()
        }
        return DoubleArray(total) { buf[it].toDouble() }
    }

    fun playBlocking(sig: DoubleArray, volume: Float, stop: () -> Boolean) {
        val t = staticTrack(sig, volume)
        try {
            t.play()
            val end = System.currentTimeMillis() + sig.size * 1000L / Dsp.FS + 200
            while (System.currentTimeMillis() < end && !stop()) Thread.sleep(50)
        } finally {
            try { t.stop() } catch (_: Exception) {}
            t.release()
        }
    }
}
