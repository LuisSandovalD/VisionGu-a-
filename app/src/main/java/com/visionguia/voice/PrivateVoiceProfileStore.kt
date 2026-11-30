package com.visionguia.voice

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/** Stores only a normalized x-vector under noBackupFilesDir; no playable audio is retained. */
@Singleton
class PrivateVoiceProfileStore @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val directory = File(context.noBackupFilesDir, "voice_profiles")
    private val profileFile = File(directory, "speaker.xvector")

    fun save(template: SpeakerTemplate) {
        require(template.vector.size in 32..MAX_FEATURES) { "Invalid speaker vector" }
        directory.mkdirs()
        val temporary = File(directory, "speaker.xvector.tmp")
        FileOutputStream(temporary).use { output ->
            DataOutputStream(output).use { data ->
                data.writeUTF(MAGIC)
                data.writeInt(template.algorithmVersion)
                data.writeInt(template.enrollmentFrames)
                data.writeInt(template.vector.size)
                template.vector.forEach(data::writeFloat)
                data.flush()
                output.fd.sync()
            }
        }
        if (profileFile.exists()) require(profileFile.delete()) { "Could not replace speaker profile" }
        require(temporary.renameTo(profileFile)) { "Could not persist speaker profile" }
    }

    fun load(): SpeakerTemplate? = runCatching {
        if (!profileFile.isFile) return null
        DataInputStream(FileInputStream(profileFile)).use { data ->
            require(data.readUTF() == MAGIC) { "Invalid speaker profile" }
            val algorithmVersion = data.readInt()
            val enrollmentFrames = data.readInt()
            val size = data.readInt()
            require(size in 32..MAX_FEATURES) { "Invalid speaker profile size" }
            val vector = FloatArray(size) { data.readFloat() }
            require(vector.all { it.isFinite() }) { "Invalid speaker profile data" }
            SpeakerTemplate(algorithmVersion, vector, enrollmentFrames)
        }
    }.getOrNull()

    fun exists(): Boolean = profileFile.isFile

    fun delete(): Boolean {
        val deleted = !profileFile.exists() || profileFile.delete()
        File(directory, "speaker.xvector.tmp").delete()
        if (directory.listFiles().isNullOrEmpty()) directory.delete()
        return deleted
    }

    private companion object {
        const val MAGIC = "VISIONGUIA_XVECTOR"
        const val MAX_FEATURES = 512
    }
}

@Singleton
class SpeakerEnrollmentService @Inject constructor(
    private val store: PrivateVoiceProfileStore,
) {
    private val verifier = LocalSpeakerVerifier()

    fun enroll(observation: SpeakerVectorObservation): SpeakerTemplateResult {
        val result = verifier.prepareEnrollment(observation)
        result.template?.let(store::save)
        return result
    }

    fun verify(observation: SpeakerVectorObservation): SpeakerVerificationResult {
        val template = store.load() ?: return SpeakerVerificationResult(
            SpeakerMatch.UNCERTAIN,
            0f,
            "No hay una muestra de voz registrada",
        )
        return verifier.verify(template, observation)
    }

    fun hasEnrollment(): Boolean = store.exists()
    fun deleteEnrollment(): Boolean = store.delete()
}
