package com.melvin.sonarlab

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Saves clips to internal storage: Download/SonarLab/ (WAV files) (visible over USB).
 * Audio is band-limited to 17-23 kHz first, so speech is never stored.
 */
object Saver {
    const val FOLDER = "Download/SonarLab"

    fun saveBandLimitedWav(ctx: Context, name: String, raw: DoubleArray): Boolean {
        val x = Dsp.bandpass(raw)
        val pcm = ByteBuffer.allocate(x.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in x) pcm.putShort((v.coerceIn(-1.0, 1.0) * 32767).toInt().toShort())
        val data = pcm.array()
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + data.size); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(Dsp.FS); putInt(Dsp.FS * 2); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(data.size)
        }.array()
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SonarLab")
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(hdr); it.write(data) } ?: return false
            true
        } catch (_: Exception) { false }
    }
}
