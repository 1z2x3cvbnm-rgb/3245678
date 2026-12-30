package com.example.jarvis

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.github.csukuangfj.piper.phonemize.piperPhonemizeInitialize
import com.github.csukuangfj.piper.phonemize.piperPhonemizeText
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Fully local Russian neural voice based on the open Piper Dmitri model.
 * The complete voice archive is bundled in the APK and installed locally on first launch.
 */
class GarusNeuralVoice(private val context: Context) {
    private val root = File(context.filesDir, "garus-neural-voice")
    private val archive = File(context.cacheDir, BUNDLED_ARCHIVE)
    @Volatile private var engine: OfflineTts? = null
    private val voicePrefs = context.getSharedPreferences("jarvis_memory", 0)
    @Volatile private var pitchFactor = voicePrefs.getFloat("voice_pitch", 0.82f).coerceIn(0.70f, 1.25f)
    @Volatile private var speedFactor = voicePrefs.getFloat("voice_speed", 1.0f).coerceIn(0.75f, 1.35f)
    @Volatile private var roughness = voicePrefs.getFloat("voice_roughness", 1.20f).coerceIn(0.8f, 1.8f)
    @Volatile private var electronic = voicePrefs.getFloat("voice_electronic", 0.45f).coerceIn(0f, 1f)
    @Volatile private var modulation = voicePrefs.getFloat("voice_modulation", 0.04f).coerceIn(0f, 0.12f)

    fun setVoiceProfile(pitch: Float, speed: Float, texture: Float, electronicAmount: Float, modulationAmount: Float) {
        pitchFactor = pitch.coerceIn(0.70f, 1.25f)
        speedFactor = speed.coerceIn(0.75f, 1.35f)
        roughness = texture.coerceIn(0.8f, 1.8f)
        electronic = electronicAmount.coerceIn(0f, 1f)
        modulation = modulationAmount.coerceIn(0f, 0.12f)
    }

    private fun normalizeRussianPronunciation(text: String): String {
        val replacements = mapOf(
            "еще" to "ещё", "ее" to "её", "моё" to "моё", "твой" to "твой",
            "черный" to "чёрный", "черная" to "чёрная", "черное" to "чёрное",
            "желтый" to "жёлтый", "желтая" to "жёлтая", "желтое" to "жёлтое",
            "теплый" to "тёплый", "теплая" to "тёплая", "теплое" to "тёплое",
            "пришел" to "пришёл", "пришла" to "пришла", "ушел" to "ушёл",
            "пошел" to "пошёл", "нашел" to "нашёл", "вошел" to "вошёл",
            "идет" to "идёт", "ведет" to "ведёт", "дает" to "даёт",
            "живет" to "живёт", "берет" to "берёт", "несет" to "несёт",
            "растет" to "растёт", "течет" to "течёт", "печет" to "печёт",
            "поет" to "поёт", "зовет" to "зовёт", "везет" to "везёт",
            "трех" to "трёх", "четырех" to "четырёх"
        )
        var result = text
        for ((plain, stressedSpelling) in replacements) {
            result = result.replace(Regex("(?iu)(?<![\\p{L}])" + Regex.escape(plain) + "(?![\\p{L}])")) { match ->
                val replacement = if (match.value.firstOrNull()?.isUpperCase() == true)
                    stressedSpelling.replaceFirstChar { it.uppercase(Locale("ru", "RU")) }
                else stressedSpelling
                replacement
            }
        }
        val custom = runCatching { org.json.JSONObject(voicePrefs.getString("voice_pronunciations", "{}")) }.getOrNull()
        if (custom != null) custom.keys().forEach { key ->
            val value = custom.optString(key)
            if (key.isNotBlank() && value.isNotBlank()) {
                result = result.replace(Regex("(?iu)(?<![\\p{L}])" + Regex.escape(key) + "(?![\\p{L}])"), value)
            }
        }
        return result
    }
    private fun locateVoiceFiles(): Pair<File, File>? {
        if (!root.exists()) return null
        val model = root.walkTopDown().firstOrNull {
            it.isFile && it.extension.equals("onnx", ignoreCase = true) &&
                it.name.contains("dmitri", ignoreCase = true)
        } ?: return null
        val tokens = File(model.parentFile, "tokens.txt")
        return if (tokens.isFile && tokens.length() > 0L) model to tokens else null
    }

    val isModelDownloaded: Boolean get() = locateVoiceFiles() != null
    val isReady: Boolean get() = engine != null

    suspend fun prepareIfInstalled() = withContext(Dispatchers.IO) {
        installBundledModel()
        if (engine == null) initialize()
    }

    suspend fun downloadAndPrepare(onProgress: (String) -> Unit) = withContext(Dispatchers.IO) {
        onProgress("Устанавливаю встроенную голосовую модель…")
        installBundledModel()
        initialize()
        onProgress("Нейросетевой голос Тени готов. Работает без интернета.")
    }

    @Synchronized
    private fun installBundledModel() {
        if (isModelDownloaded) return

        // Never reuse a partial archive or half-extracted directory from an interrupted launch.
        root.deleteRecursively()
        root.mkdirs()
        val temporaryArchive = File(context.cacheDir, "$BUNDLED_ARCHIVE.part")
        temporaryArchive.delete()
        try {
            context.assets.open(BUNDLED_ARCHIVE).use { input ->
                FileOutputStream(temporaryArchive).use { output ->
                    input.copyTo(output, 1024 * 1024)
                    output.fd.sync()
                }
            }
            if (temporaryArchive.length() < MIN_ARCHIVE_BYTES) {
                throw IllegalStateException("Встроенный архив голосовой модели пустой или неполный.")
            }
            archive.delete()
            if (!temporaryArchive.renameTo(archive)) {
                throw IllegalStateException("Не удалось подготовить архив голосовой модели.")
            }
            extractArchive()
            if (!isModelDownloaded) {
                throw IllegalStateException("В архиве не найдены модель Дмитрий ONNX и файл tokens.txt.")
            }
        } catch (error: Throwable) {
            root.deleteRecursively()
            throw error
        } finally {
            temporaryArchive.delete()
            archive.delete()
        }
    }

    private fun extractArchive() {
        val canonicalRoot = root.canonicalFile
        BZip2CompressorInputStream(BufferedInputStream(archive.inputStream())).use { bz ->
            TarArchiveInputStream(bz).use { tar ->
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    val destination = File(root, entry.name).canonicalFile
                    if (destination != canonicalRoot &&
                        !destination.path.startsWith(canonicalRoot.path + File.separator)) {
                        throw SecurityException("Недопустимый путь в архиве")
                    }
                    if (entry.isDirectory) {
                        destination.mkdirs()
                    } else {
                        destination.parentFile?.mkdirs()
                        FileOutputStream(destination).use { output ->
                            val buffer = ByteArray(8192)
                            var remaining = entry.size
                            while (remaining > 0) {
                                val count = tar.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                if (count < 0) throw IllegalStateException("Архив голосовой модели повреждён.")
                                output.write(buffer, 0, count)
                                remaining -= count
                            }
                        }
                    }
                }
            }
        }
    }

    @Synchronized
    private fun initialize() {
        if (engine != null) return
        val files = locateVoiceFiles()
            ?: throw IllegalStateException("Не найдены файлы голосовой модели Дмитрий ONNX и tokens.txt.")
        val model = files.first
        val tokens = files.second
        piperPhonemizeInitialize(context)
        val vits = OfflineTtsVitsModelConfig.builder()
            .setModel(model.absolutePath)
            .setTokens(tokens.absolutePath)
            .build()
        val modelConfig = OfflineTtsModelConfig.builder()
            .setVits(vits)
            .setNumThreads(2)
            .setDebug(false)
            .build()
        engine = OfflineTts(OfflineTtsConfig.builder().setModel(modelConfig).build())
    }

    suspend fun speak(text: String) = withContext(Dispatchers.IO) {
        val tts = engine ?: throw IllegalStateException("Нейросетевой голос ещё не загружен.")
        val parts = text.split(Regex("(?<=[.!?…])\\s+")).filter { it.isNotBlank() }
        for (part in parts) {
            val result = piperPhonemizeText(normalizeRussianPronunciation(part), tts.getLang().ifBlank { "ru" })
                ?: throw IllegalStateException("Не удалось подготовить русскую речь.")
            val phonemes = try {
                Array(result.numSentences) { index -> result.getPhonemes(index) }
            } finally {
                result.close()
            }
            val config = GenerationConfig().apply {
                sid = 0
                speed = 1.00f
                phonemeCodepoints = phonemes
            }
            val audio = tts.generateWithConfig("", config)
            play(addElectronicTone(audio.samples, audio.sampleRate), audio.sampleRate)
        }
    }


    /**
     * Lower, rougher offline voice shaping with restrained low-frequency modulation and saturation.
     */
    private fun addElectronicTone(input: FloatArray, sampleRate: Int): FloatArray {
        if (input.isEmpty() || sampleRate <= 0) return input
        val pitch = pitchFactor.toDouble()
        val speed = speedFactor.toDouble()
        val texture = roughness.toDouble()
        val electronicMix = electronic.toDouble()
        val modDepth = modulation.toDouble()
        val step = pitch * speed
        val outputSize = (input.size / step).toInt().coerceAtLeast(1)
        val output = FloatArray(outputSize)
        val normalizer = tanh(texture).coerceAtLeast(0.01)
        for (i in output.indices) {
            val source = i * step
            val left = source.toInt().coerceIn(0, input.lastIndex)
            val right = (left + 1).coerceAtMost(input.lastIndex)
            val fraction = (source - left).toFloat()
            val shifted = input[left] * (1f - fraction) + input[right] * fraction
            val phase = 2.0 * PI * 48.0 * i / sampleRate
            val ring = sin(phase)
            val modulated = shifted.toDouble() * (1.0 + modDepth * ring)
            val saturated = tanh(modulated * texture) / normalizer
            val metallic = (0.78 * saturated + 0.22 * ring * kotlin.math.abs(saturated))
            output[i] = (saturated * (1.0 - electronicMix) + metallic * electronicMix)
                .toFloat().coerceIn(-1f, 1f)
        }
        return output
    }

    private fun play(samples: FloatArray, sampleRate: Int) {
        if (samples.isEmpty()) return
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(max(minBytes, 8192))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        try {
            track.play()
            var offset = 0
            val blockSize = 4096
            while (offset < samples.size) {
                val count = minOf(blockSize, samples.size - offset)
                val pcm = ShortArray(count) { i ->
                    (samples[offset + i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                }
                var written = 0
                while (written < pcm.size) {
                    val n = track.write(pcm, written, pcm.size - written)
                    if (n < 0) throw IllegalStateException("AudioTrack error: $n")
                    written += n
                }
                offset += count
            }
            while (track.playbackHeadPosition < samples.size && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                Thread.sleep(20)
            }
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    @Synchronized
    fun close() {
        engine?.release()
        engine = null
    }

    companion object {
        const val BUNDLED_ARCHIVE = "garus-dmitri-voice.bin"
        private const val MIN_ARCHIVE_BYTES = 1_000_000L
    }
}
