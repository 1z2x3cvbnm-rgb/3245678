package com.example.jarvis

import android.app.ActivityManager
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Downloads a GGUF model once and runs it locally through llama.cpp JNI.
 * The language model remains a separate download; the Russian neural voice is bundled in the APK. The runtime target is up to 4 GB, subject to Android memory management.
 */
class OfflineLlm(private val context: Context) {
    private val modelFile: File
        get() = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), MODEL_FILE)

    fun isModelDownloaded(): Boolean = modelFile.exists() && modelFile.length() > MIN_MODEL_BYTES

    fun downloadModel(): Long {
        val request = DownloadManager.Request(Uri.parse(MODEL_URL))
            .setTitle("Гарус — офлайн-модель")
            .setDescription("Загрузка языковой модели Qwen3 1.7B")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(false)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, MODEL_FILE)
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return manager.enqueue(request)
    }

    /** Load model in the background before the first question, when voice mode is enabled. */
    suspend fun prepare() = withContext(Dispatchers.IO) {
        synchronized(modelLock) { ensureLoaded() }
    }

    suspend fun reply(prompt: String, history: String = "", deepReasoning: Boolean = false): String = withContext(Dispatchers.IO) {
        synchronized(modelLock) {
            ensureLoaded()
            val contextualPrompt = if (history.isBlank()) prompt else {
                "Предыдущие сообщения диалога:\n${history.takeLast(MAX_HISTORY_CHARS)}\n\nТекущий запрос пользователя:\n$prompt"
            }
            val reasoningMode = if (deepReasoning) " /think" else " /no_think"
            nativeGenerate(contextualPrompt + reasoningMode)
        }
    }

    private fun ensureLoaded() {
        if (!isModelDownloaded()) throw IllegalStateException("Офлайн-модель ещё не загружена.")
        if (!nativeReady) {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memory = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memory)
            if (memory.lowMemory || memory.availMem < MIN_FREE_MEMORY_BYTES) {
                throw IllegalStateException("Для запуска Гаруса нужно освободить не менее 1 ГБ оперативной памяти.")
            }
            if (!nativeLoad(modelFile.absolutePath)) {
                throw IllegalStateException("Не удалось загрузить локальную модель. Проверьте свободную память телефона.")
            }
            nativeReady = true
        }
    }

    fun close() {
        synchronized(modelLock) {
            if (nativeReady) {
                nativeUnload()
                nativeReady = false
            }
        }
    }

    private external fun nativeLoad(path: String): Boolean
    private external fun nativeGenerate(prompt: String): String
    private external fun nativeUnload()

    companion object {
        const val MODEL_FILE = "Qwen3-1.7B-Q4_K_M.gguf"
        const val MODEL_URL = "https://huggingface.co/ggml-org/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf"
        private const val MIN_MODEL_BYTES = 1_000_000_000L
        private const val MIN_FREE_MEMORY_BYTES = 1024L * 1024L * 1024L
        private const val MAX_HISTORY_CHARS = 900
        @Volatile private var nativeReady = false
        private val modelLock = Any()

        init {
            System.loadLibrary("jarvis_llama")
        }
    }
}
