package com.visionguia.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

data class VoiceSampleResult(
    val file: File,
    val durationMs: Int,
    val rms: Double,
)

@Singleton
class PrivateVoiceSampleRecorder @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    @SuppressLint("MissingPermission")
    suspend fun record(durationMs: Int = 5_000): Result<VoiceSampleResult> = withContext(Dispatchers.IO) {
        runCatching {
            val sampleRate = 16_000
            val channel = AudioFormat.CHANNEL_IN_MONO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minimumBuffer = AudioRecord.getMinBufferSize(sampleRate, channel, encoding)
            require(minimumBuffer > 0) { "La grabadora de voz no está disponible" }
            val bufferSize = minimumBuffer * 2
            val record = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                channel,
                encoding,
                bufferSize,
            )
            require(record.state == AudioRecord.STATE_INITIALIZED) { "No se pudo inicializar el micrófono" }

            val directory = File(context.noBackupFilesDir, "voice_profiles")
            directory.mkdirs()
            val temporary = File(directory, "voice_sample.wav.tmp")
            val finalFile = File(directory, "voice_sample.wav")
            temporary.delete()

            val pcmSamples = mutableListOf<Short>()
            var sumSquares = 0.0
            var usefulSamples = 0
            record.startRecording()
            require(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "No comenzó la grabación" }

            val deadline = System.nanoTime() + durationMs.toLong() * 1_000_000L
            val buffer = ShortArray(bufferSize / 2)
            try {
                while (System.nanoTime() < deadline) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read <= 0) continue
                    for (index in 0 until read) {
                        val sample = buffer[index]
                        pcmSamples += sample
                        sumSquares += sample.toDouble() * sample.toDouble()
                        if (kotlin.math.abs(sample.toInt()) > 700) usefulSamples++
                    }
                }
            } finally {
                record.stop()
                record.release()
            }

            require(pcmSamples.isNotEmpty()) { "La grabación quedó vacía" }
            val rms = sqrt(sumSquares / pcmSamples.size)
            require(usefulSamples >= pcmSamples.size / 20) { "No hubo suficiente voz clara" }

            FileOutputStream(temporary).use { fileOutput ->
                DataOutputStream(fileOutput.buffered()).use { output ->
                    writeWavHeader(output, pcmSamples.size * 2, sampleRate)
                    val bytes = ByteBuffer.allocate(pcmSamples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (sample in pcmSamples) bytes.putShort(sample)
                    output.write(bytes.array())
                    output.flush()
                }
            }
            if (finalFile.exists()) require(finalFile.delete()) { "No se pudo reemplazar la muestra" }
            require(temporary.renameTo(finalFile)) { "No se pudo guardar la muestra" }

            VoiceSampleResult(finalFile, durationMs, rms)
        }
    }

    private fun writeWavHeader(output: DataOutputStream, pcmBytes: Int, sampleRate: Int) {
        val byteRate = sampleRate * 2
        val blockAlign = 2
        output.writeBytes("RIFF")
        writeIntLittleEndian(output, 36 + pcmBytes)
        output.writeBytes("WAVE")
        output.writeBytes("fmt ")
        writeIntLittleEndian(output, 16)
        writeShortLittleEndian(output, 1)
        writeShortLittleEndian(output, 1)
        writeIntLittleEndian(output, sampleRate)
        writeIntLittleEndian(output, byteRate)
        writeShortLittleEndian(output, blockAlign)
        writeShortLittleEndian(output, 16)
        output.writeBytes("data")
        writeIntLittleEndian(output, pcmBytes)
    }

    private fun writeShortLittleEndian(output: DataOutputStream, value: Int) {
        output.writeByte(value and 0xff)
        output.writeByte((value ushr 8) and 0xff)
    }

    private fun writeIntLittleEndian(output: DataOutputStream, value: Int) {
        output.writeByte(value and 0xff)
        output.writeByte((value ushr 8) and 0xff)
        output.writeByte((value ushr 16) and 0xff)
        output.writeByte((value ushr 24) and 0xff)
    }
}
