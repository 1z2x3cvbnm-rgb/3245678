package com.example.jarvis

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Downloads a GGUF model once and runs it locally through llama.cpp JNI.
 * The model is deliberately kept outside the APK because it is about 1.1 GB.
 */
class OfflineLlm(private val context: Context) {
    private val modelFile: File
        get() = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), MODEL_FILE)

    fun isModelDownloaded(): Boolean = modelFile.exists() && modelFile.length() > MIN_MODEL_BYTES

    fun downloadModel(): Long {
        val request = DownloadManager.Request(Uri.parse(MODEL_URL))
            .setTitle("JARVIS — офлайн-модель")
            .setDescription("Загрузка языковой модели Qwen 2.5 1.5B")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(false)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, MODEL_FILE)
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return manager.enqueue(request)
    }

    suspend fun reply(prompt: String): String = withContext(Dispatchers.IO) {
        if (!isModelDownloaded()) throw IllegalStateException("Офлайн-модель ещё не загружена.")
        if (!nativeReady) {
            if (!nativeLoad(modelFile.absolutePath)) {
                throw IllegalStateException("Не удалось загрузить локальную модель. Проверьте свободную память телефона.")
            }
            nativeReady = true
        }
        nativeGenerate(prompt)
    }

    fun close() {
        if (nativeReady) {
            nativeUnload()
            nativeReady = false
        }
    }

    private external fun nativeLoad(path: String): Boolean
    private external fun nativeGenerate(prompt: String): String
    private external fun nativeUnload()

    companion object {
        const val MODEL_FILE = "qwen2.5-1.5b-instruct-q4_k_m.gguf"
        const val MODEL_URL = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf"
        private const val MIN_MODEL_BYTES = 900_000_000L
        @Volatile private var nativeReady = false

        init {
            System.loadLibrary("jarvis_llama")
        }
    }
}
