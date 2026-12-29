package com.example.jarvis

import android.app.ActivityManager
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fully bundled local GGUF model. No network or DownloadManager is used.
 * The APK contains Qwen3; first launch copies it into private app storage.
 */
class OfflineLlm(private val context: Context) {
    private val modelFile: File
        get() = File(File(context.filesDir, "models"), MODEL_FILE)

    fun isModelDownloaded(): Boolean {
        if (modelFile.isFile && modelFile.length() > MIN_MODEL_BYTES) return true
        return runCatching {
            context.assets.open(MODEL_FILE).use { it.read() >= 0 }
        }.getOrDefault(false)
    }

    /** Copy the model bundled in the APK before initializing llama.cpp. */
    private fun installBundledModel() {
        if (modelFile.isFile && modelFile.length() > MIN_MODEL_BYTES) return
        val modelDirectory = modelFile.parentFile ?: error("Не удалось определить каталог модели.")
        modelDirectory.mkdirs()
        val available = modelDirectory.usableSpace
        if (available < MIN_MODEL_BYTES + MIN_INSTALL_RESERVE_BYTES) {
            throw IllegalStateException("Для установки встроенной модели нужно освободить не менее 1,5 ГБ памяти телефона.")
        }
        val temporary = File(modelDirectory, "$MODEL_FILE.installing")
        temporary.delete()
        context.assets.open(MODEL_FILE).use { input ->
            FileOutputStream(temporary).use { output -> input.copyTo(output, 1024 * 1024) }
        }
        if (temporary.length() <= MIN_MODEL_BYTES) {
            temporary.delete()
            throw IllegalStateException("Встроенная языковая модель неполная.")
        }
        if (modelFile.exists() && !modelFile.delete()) {
            temporary.delete()
            throw IllegalStateException("Не удалось заменить старую языковую модель.")
        }
        if (!temporary.renameTo(modelFile)) {
            temporary.delete()
            throw IllegalStateException("Не удалось сохранить языковую модель во внутреннюю память.")
        }
    }

    /** Load model in the background before the first question. */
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
        installBundledModel()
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
        private const val MIN_MODEL_BYTES = 1_000_000_000L
        private const val MIN_INSTALL_RESERVE_BYTES = 512L * 1024L * 1024L
        private const val MIN_FREE_MEMORY_BYTES = 1024L * 1024L * 1024L
        private const val MAX_HISTORY_CHARS = 900
        @Volatile private var nativeReady = false
        private val modelLock = Any()

        init {
            System.loadLibrary("jarvis_llama")
        }
    }
}
