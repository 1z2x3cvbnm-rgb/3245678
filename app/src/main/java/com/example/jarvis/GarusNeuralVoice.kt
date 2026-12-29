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
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max

/**
 * Fully local Russian neural voice based on the open Piper Dmitri model.
 * The voice model is downloaded only after the user explicitly taps the button.
 */
class GarusNeuralVoice(private val context: Context) {
    private val root = File(context.filesDir, "garus-neural-voice")
    private val archive = File(context.cacheDir, "garus-dmitri-voice.tar.bz2")
    @Volatile private var engine: OfflineTts? = null
    val isModelDownloaded: Boolean
        get() = File(root, "vits-piper-ru_RU-dmitri-medium/ru_RU-dmitri-medium.onnx").isFile &&
            File(root, "vits-piper-ru_RU-dmitri-medium/tokens.txt").isFile

    val isReady: Boolean get() = engine != null

    suspend fun prepareIfInstalled() = withContext(Dispatchers.IO) {
        if (isModelDownloaded && engine == null) initialize()
    }

    suspend fun downloadAndPrepare(onProgress: (String) -> Unit) = withContext(Dispatchers.IO) {
        if (!isModelDownloaded) {
            root.mkdirs()
            onProgress("Загружаю голос Дмитрий Medium (около 65 МБ)…")
            val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20000
                readTimeout = 60000
                instanceFollowRedirects = true
            }
            try {
                connection.connect()
                if (connection.responseCode !in 200..299) {
                    throw IllegalStateException("HTTP ${connection.responseCode}")
                }
                connection.inputStream.use { input ->
                    FileOutputStream(archive).use { output -> input.copyTo(output) }
                }
            } finally {
                connection.disconnect()
            }
            onProgress("Распаковываю голосовую модель…")
            extractArchive()
            archive.delete()
        }
        initialize()
        onProgress("Нейросетевой голос Гаруса готов. Работает без интернета.")
    }

    private fun extractArchive() {
        val canonicalRoot = root.canonicalFile
        BZip2CompressorInputStream(BufferedInputStream(archive.inputStream())).use { bz ->
            TarArchiveInputStream(bz).use { tar ->
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    val destination = File(root, entry.name).canonicalFile
                    if (!destination.path.startsWith(canonicalRoot.path + File.separator)) {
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
        val modelDir = File(root, "vits-piper-ru_RU-dmitri-medium")
        val model = File(modelDir, "ru_RU-dmitri-medium.onnx")
        val tokens = File(modelDir, "tokens.txt")
        if (!model.isFile || !tokens.isFile) {
            throw IllegalStateException("Файлы голосовой модели отсутствуют после распаковки.")
        }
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
            val result = piperPhonemizeText(part, tts.getLang().ifBlank { "ru" })
                ?: throw IllegalStateException("Не удалось подготовить русскую речь.")
            val phonemes = try {
                Array(result.numSentences) { index -> result.getPhonemes(index) }
            } finally {
                result.close()
            }
            val config = GenerationConfig().apply {
                sid = 0
                speed = 0.96f
                phonemeCodepoints = phonemes
            }
            val audio = tts.generateWithConfig("", config)
            play(audio.samples, audio.sampleRate)
        }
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
        const val MODEL_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-ru_RU-dmitri-medium.tar.bz2"
    }
}
