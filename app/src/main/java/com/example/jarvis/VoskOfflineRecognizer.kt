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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FileOutputStream

/**
 * Russian Vosk ASR with explicit microphone diagnostics, partial results and
 * strict AudioRecord error handling. The model is packaged in APK assets.
 */
class VoskOfflineRecognizer(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var activeJob: Job? = null
    @Volatile private var activeRecorder: AudioRecord? = null
    @Volatile private var resultCallback: ((String) -> Unit)? = null
    @Volatile private var partialCallback: ((String) -> Unit)? = null
    @Volatile private var stateCallback: ((String) -> Unit)? = null
    @Volatile private var errorCallback: ((String) -> Unit)? = null
    @Volatile private var sessionId = 0

    fun start(
        onResult: (String) -> Unit,
        onPartial: (String) -> Unit = {},
        onState: (String) -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        synchronized(sessionLock) {
            resultCallback = onResult
            partialCallback = onPartial
            stateCallback = onState
            errorCallback = onError
            if (activeJob?.isActive == true) {
                postState(sessionId, "Русский распознаватель уже слушает.")
                return
            }
            val id = ++sessionId
            activeJob = scope.launch { captureLoop(id) }
        }
    }

    fun stop() {
        synchronized(sessionLock) {
            sessionId++
            resultCallback = null
            partialCallback = null
            stateCallback = null
            errorCallback = null
            activeJob?.cancel()
            activeJob = null
            runCatching { activeRecorder?.stop() }
        }
    }

    suspend fun prepare() = withContext(Dispatchers.IO) {
        postState(sessionId, "Подготавливаю русский офлайн-пакет…")
        loadModel()
        postState(sessionId, "Русский офлайн-пакет готов.")
    }

    private suspend fun captureLoop(id: Int) {
        val coroutine = currentCoroutineContext()
        var recorder: AudioRecord? = null
        var recognizer: Recognizer? = null
        try {
            if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("Android не выдал разрешение на микрофон.")
            }

            postState(id, "Загружаю русский речевой пакет…")
            val model = loadModel()
            recognizer = Recognizer(model, SAMPLE_RATE.toFloat())

            val minBytes = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBytes <= 0) {
                throw IllegalStateException("Android вернул неверный размер буфера микрофона: $minBytes.")
            }

            val bufferBytes = maxOf(minBytes, 8192)
            recorder = createRecorder(bufferBytes)
            activeRecorder = recorder

            postState(id, "Микрофон подключён. Скажи «Гарус» или произнеси команду.")
            val samples = ShortArray(bufferBytes / 2)
            var chunksSincePartial = 0
            var audioFrames = 0L

            while (id == sessionId && coroutine.isActive) {
                val count = recorder.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                if (count > 0) {
                    audioFrames++
                    if (recognizer.acceptWaveForm(samples, count)) {
                        val text = parseField(recognizer.result, "text")
                        if (text.isNotBlank()) {
                            postState(id, "Распознано: $text")
                            mainHandler.post {
                                if (id == sessionId) resultCallback?.invoke(text)
                            }
                        } else {
                            postState(id, "Слышу звук, но не разобрал слова. Попробуй сказать ближе к микрофону.")
                        }
                        mainHandler.post {
                            if (id == sessionId) partialCallback?.invoke("")
                        }
                        chunksSincePartial = 0
                    } else {
                        chunksSincePartial++
                        if (chunksSincePartial >= 3) {
                            chunksSincePartial = 0
                            val partial = parseField(recognizer.partialResult, "partial")
                            if (partial.isNotBlank()) {
                                postState(id, "Слышу: $partial")
                                mainHandler.post {
                                    if (id == sessionId) partialCallback?.invoke(partial)
                                }
                            }
                        }
                    }
                } else if (count < 0) {
                    val explanation = when (count) {
                        AudioRecord.ERROR_DEAD_OBJECT -> "Соединение с микрофоном было прервано."
                        AudioRecord.ERROR_INVALID_OPERATION -> "Android запретил чтение микрофона. Проверь системный переключатель доступа к микрофону."
                        AudioRecord.ERROR_BAD_VALUE -> "Android вернул неверные параметры чтения аудио."
                        AudioRecord.ERROR -> "Микрофон вернул внутреннюю ошибку."
                        else -> "Ошибка чтения аудио: $count"
                    }
                    throw IllegalStateException(explanation)
                }
            }

            android.util.Log.d(TAG, "ASR stopped; audio chunks=$audioFrames")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SecurityException) {
            android.util.Log.e(TAG, "Microphone permission/security error", error)
            val message = error.message ?: "Нет доступа к микрофону."
            postError(id, message)
        } catch (error: Throwable) {
            android.util.Log.e(TAG, "Offline speech recognition failed", error)
            val message = error.message ?: "Не удалось запустить русский офлайн-распознаватель."
            postError(id, message)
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

    private fun createRecorder(bufferBytes: Int): AudioRecord {
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        var lastFailure: Throwable? = null

        for (source in sources) {
            var candidate: AudioRecord? = null
            try {
                val opened = AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
                candidate = opened
                if (opened.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioRecord не инициализировался для источника $source.")
                }

                opened.startRecording()
                if (opened.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("Android не перевёл микрофон в режим записи.")
                }

                android.util.Log.i(TAG, "AudioRecord started; source=$source, buffer=$bufferBytes")
                return opened
            } catch (error: Throwable) {
                lastFailure = error
                runCatching { candidate?.stop() }
                runCatching { candidate?.release() }
                android.util.Log.w(TAG, "Audio source $source unavailable; trying fallback", error)
            }
        }

        throw IllegalStateException(
            "Не удалось открыть микрофон ни в режиме голосового ввода, ни в обычном режиме: " +
                (lastFailure?.message ?: "неизвестная ошибка")
        )
    }

    private fun loadModel(): Model = synchronized(modelLock) {
        sharedModel?.let { return it }
        val modelDirectory = File(appContext.filesDir, MODEL_DIRECTORY)
        val marker = File(modelDirectory, "am/final.mdl")
        if (!marker.exists() || marker.length() < MIN_ACOUSTIC_MODEL_BYTES) {
            modelDirectory.deleteRecursively()
            modelDirectory.mkdirs()
            copyAssetDirectory(MODEL_DIRECTORY, modelDirectory)
        }
        if (!marker.exists() || marker.length() < MIN_ACOUSTIC_MODEL_BYTES) {
            throw IllegalStateException(
                "В APK не найден русский акустический пакет. Установи APK заново и проверь свободную память."
            )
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

    private fun postState(id: Int, message: String) {
        mainHandler.post {
            if (id == sessionId) stateCallback?.invoke(message)
        }
    }

    private fun postError(id: Int, message: String) {
        mainHandler.post {
            if (id == sessionId) {
                stateCallback?.invoke("Ошибка микрофона: $message")
                errorCallback?.invoke(message)
            }
        }
    }

    companion object {
        const val MODEL_DIRECTORY = "vosk-model-small-ru-0.22"
        private const val SAMPLE_RATE = 16_000
        private const val MIN_ACOUSTIC_MODEL_BYTES = 1_000_000L
        private const val TAG = "GARUS-ASR"
        private val sessionLock = Any()
        private val modelLock = Any()
        @Volatile private var sharedModel: Model? = null
    }
}
