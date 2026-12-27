package jp.nuits.echomuse.service

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import jp.nuits.echomuse.BuildConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Base64
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** What the voice match screen shows. Scores and cutoffs are cosine similarity in hundredths. */
data class VoiceTraining(
    val phase: Phase = Phase.READY,
    val enrolling: Boolean = false,
    val samples: Int = 0,
    val score: Int? = null,
    val notice: Notice = Notice.NONE,
) {
    enum class Phase { READY, LISTENING, WORKING }
    enum class Notice { NONE, MISMATCH, SAVED, FAILED }
}

/** Averages of unit vectors: one phrase is noisy, five are a usable description of a voice. */
internal object VoiceProfile {
    const val SAMPLES = 5
    const val LOOSE = 28
    const val NORMAL = 35
    const val STRICT = 42

    /** A take this far from the earlier ones is probably another person or background noise. */
    private const val SAME_VOICE = 25

    fun normalize(v: FloatArray): FloatArray {
        val length = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
        require(length > 0f && length.isFinite()) { "Speaker model returned an unusable vector" }
        return FloatArray(v.size) { v[it] / length }
    }

    fun average(takes: List<FloatArray>) =
        normalize(FloatArray(takes.first().size) { i -> takes.sumOf { it[i].toDouble() }.toFloat() })

    fun score(profile: FloatArray, voice: FloatArray): Int {
        require(profile.size == voice.size)
        return (profile.indices.sumOf { (profile[it] * voice[it]).toDouble() } * 100).roundToInt()
    }

    fun belongs(takes: List<FloatArray>, voice: FloatArray) =
        takes.isEmpty() || score(average(takes), voice) >= SAME_VOICE

    fun encode(v: FloatArray): String {
        val bytes = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        v.forEach { bytes.putFloat(it) }
        return Base64.getEncoder().encodeToString(bytes.array())
    }

    fun decode(text: String): FloatArray {
        val bytes = ByteBuffer.wrap(Base64.getDecoder().decode(text)).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.remaining() / 4) { bytes.getFloat() }
    }
}

/** Runs the bundled speaker model. All inference stays on the device. */
internal class SpeakerModel(private val context: Context) {
    private var session: OrtSession? = null

    @Synchronized
    fun load(): OrtSession = session ?: run {
        val name = "speaker-${BuildConfig.SPEAKER_MODEL_SHA256.take(12)}.onnx"
        val dir = File(context.noBackupFilesDir, "voice").apply { mkdirs() }
        val file = File(dir, name)
        if (!file.exists()) {
            dir.listFiles()?.forEach { it.delete() }
            // Loading from a path avoids holding a second copy of the model on the Java heap.
            val part = File(dir, "$name.part")
            context.assets.open("speaker.onnx").use { input -> part.outputStream().use { input.copyTo(it) } }
            check(part.renameTo(file)) { "Cannot store the speaker model" }
        }
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            options.addConfigEntry("session.intra_op.allow_spinning", "0")
            OrtEnvironment.getEnvironment().createSession(file.path, options)
        }.also { session = it }
    }

    @Synchronized
    fun embed(pcm24k: ShortArray): FloatArray {
        val features = VoiceFeatures.logMel(VoiceFeatures.trim(VoiceFeatures.to16k(pcm24k)))
        val frames = features.size / VoiceFeatures.BINS
        require(frames >= 20) { "Voice clip is too short" }
        VoiceFeatures.subtractMean(features)
        val model = load()
        val shape = longArrayOf(1, frames.toLong(), VoiceFeatures.BINS.toLong())
        return OnnxTensor.createTensor(OrtEnvironment.getEnvironment(), FloatBuffer.wrap(features), shape).use { input ->
            model.run(mapOf(model.inputNames.first() to input)).use { result ->
                @Suppress("UNCHECKED_CAST")
                VoiceProfile.normalize((result[0].value as Array<FloatArray>)[0])
            }
        }
    }

    @Synchronized
    fun release() {
        session?.close()
        session = null
    }
}
