package com.example.jarvis

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FileOutputStream

/**
 * Fully offline Russian speech input. The Vosk model is packaged in APK assets
 * by the Android Actions workflow, copied once into private app storage, then
 * reused for both foreground and wake-word listening.
 */
class VoskOfflineRecognizer(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var activeJob: Job? = null
    @Volatile private var activeRecorder: AudioRecord? = null
    @Volatile private var resultCallback: ((String) -> Unit)? = null
    @Volatile private var errorCallback: ((String) -> Unit)? = null
    @Volatile private var sessionId = 0

    fun start(onResult: (String) -> Unit, onError: (String) -> Unit = {}) {
        synchronized(sessionLock) {
            resultCallback = onResult
            errorCallback = onError
            if (activeJob?.isActive == true) return
            val id = ++sessionId
            activeJob = scope.launch { captureLoop(id) }
        }
    }

    fun stop() {
        synchronized(sessionLock) {
            sessionId++
            resultCallback = null
            errorCallback = null
            activeJob?.cancel()
            activeJob = null
            runCatching { activeRecorder?.stop() }
        }
    }

    suspend fun prepare() = withContext(Dispatchers.IO) {
        loadModel()
    }

    private fun captureLoop(id: Int) {
        var recorder: AudioRecord? = null
        var recognizer: Recognizer? = null
        try {
            val model = loadModel()
            recognizer = Recognizer(model, SAMPLE_RATE.toFloat())
            val minBytes = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBytes <= 0) throw IllegalStateException("Android не смог подготовить микрофон.")
            val bufferSamples = maxOf(minBytes / 2, 4096)
            recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSamples * 2
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("Микрофон не удалось запустить.")
            }
            activeRecorder = recorder
            recorder.startRecording()
            val samples = ShortArray(bufferSamples)

            while (id == sessionId && scope.isActive && !Thread.currentThread().isInterrupted) {
                val count = recorder.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                when {
                    count > 0 -> {
                        if (recognizer.acceptWaveForm(samples, count)) {
                            val text = parseField(recognizer.result, "text")
                            if (text.isNotBlank()) {
                                mainHandler.post {
                                    if (id == sessionId) resultCallback?.invoke(text)
                                }
                            }
                        }
                    }
                    count == AudioRecord.ERROR_DEAD_OBJECT ->
                        throw IllegalStateException("Соединение с микрофоном было прервано.")
                    count < 0 && count != AudioRecord.ERROR_INVALID_OPERATION &&
                        count != AudioRecord.ERROR_BAD_VALUE -> {
                        throw IllegalStateException("Ошибка чтения аудио: $count")
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            android.util.Log.e(TAG, "Offline speech recognition failed", error)
            val message = error.message ?: "Не удалось запустить русский офлайн-распознаватель."
            mainHandler.post {
                if (id == sessionId) errorCallback?.invoke(message)
            }
        } finally {
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
            runCatching { recognizer?.close() }
            if (activeRecorder === recorder) activeRecorder = null
            synchronized(sessionLock) {
                if (id == sessionId) activeJob = null
            }
        }
    }

    private fun loadModel(): Model = synchronized(modelLock) {
        sharedModel?.let { return it }
        val modelDirectory = File(appContext.filesDir, MODEL_DIRECTORY)
        val marker = File(modelDirectory, "am/final.mdl")
        if (!marker.exists() || marker.length() < 1_000_000L) {
            modelDirectory.deleteRecursively()
            modelDirectory.mkdirs()
            copyAssetDirectory(MODEL_DIRECTORY, modelDirectory)
        }
        if (!marker.exists() || marker.length() < 1_000_000L) {
            throw IllegalStateException("В APK не найден русский пакет распознавания. Переустановите Гарус.")
        }
        Model(modelDirectory.absolutePath).also { sharedModel = it }
    }

    private fun copyAssetDirectory(assetPath: String, destination: File) {
        val children = appContext.assets.list(assetPath) ?: emptyArray()
        if (children.isNotEmpty()) {
            destination.mkdirs()
            children.forEach { child ->
                copyAssetDirectory("$assetPath/$child", File(destination, child))
            }
        } else {
            destination.parentFile?.mkdirs()
            appContext.assets.open(assetPath).use { input ->
                FileOutputStream(destination).use { output -> input.copyTo(output) }
            }
        }
    }

    private fun parseField(json: String, field: String): String =
        runCatching { JSONObject(json).optString(field).trim() }.getOrDefault("")

    companion object {
        const val MODEL_DIRECTORY = "vosk-model-small-ru-0.22"
        private const val SAMPLE_RATE = 16_000
        private const val TAG = "GARUS-ASR"
        private val sessionLock = Any()
        private val modelLock = Any()
        @Volatile private var sharedModel: Model? = null
    }
}
