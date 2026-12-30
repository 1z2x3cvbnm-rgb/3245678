package com.example.jarvis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.util.Locale

/**
 * User-started microphone foreground service using the bundled Russian Vosk model.
 * Android may still stop microphone foreground services under system battery/privacy rules.
 */
class JarvisWakeService : Service() {
    private lateinit var speech: VoskOfflineRecognizer
    private var expectingCommand = false
    @Volatile private var stopped = false
    private var screenOffWakeLock: android.os.PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // Keep the CPU awake while the user has explicitly enabled always-listening mode.
        // This allows wake-word recognition to continue with the display off/locked.
        val powerManager = getSystemService(POWER_SERVICE) as android.os.PowerManager
        screenOffWakeLock = powerManager.newWakeLock(
            android.os.PowerManager.PARTIAL_WAKE_LOCK,
            "TenAssistant:WakeWordRecognition"
        ).apply { setReferenceCounted(false); acquire() }
        startForeground(NOTIFICATION_ID, buildNotification("Ожидаю слово «Тень»"))
        speech = VoskOfflineRecognizer(applicationContext)
        speech.start(
            onResult = { phrase -> handlePhrase(phrase) },
            onError = { message ->
                updateNotification("Ошибка русского офлайн-распознавания: $message")
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun handlePhrase(phrase: String) {
        if (stopped || phrase.isBlank()) return
        val lower = normalizeWakePhrase(phrase)

        if (lower.contains("стоп прослушивание") ||
            lower.contains("выключись тень") ||
            lower.contains("тень выключись")) {
            updateNotification("Фоновое прослушивание остановлено голосовой командой.")
            stopSelf()
            return
        }

        if (!expectingCommand) {
            val wakeMatch = Regex("(?<![а-яё])(?:тени|тень|тэн|тен)(?![а-яё])")
                .find(phrase.lowercase(Locale("ru", "RU")))
            if (wakeMatch != null) {
                val inlineCommand = phrase.removeRange(wakeMatch.range)
                    .trim().trim(',', '.', ' ', '!')
                if (inlineCommand.isNotBlank()) {
                    executeRecognizedCommand(inlineCommand)
                } else {
                    expectingCommand = true
                    updateNotification("Тень активирована. Ожидаю команду.")
                    postWakeNotification()
                }
            }
        } else {
            expectingCommand = false
            executeRecognizedCommand(phrase)
        }
    }

    private fun executeRecognizedCommand(command: String) {
        val result = runCatching { JarvisCommandEngine(this).execute(command) }.getOrNull()
        val message = result
            ?: "Команду распознал. Для полноценного диалога откройте приложение Тень."
        updateNotification(message)
        postCommandNotification(command, message)
    }

    private fun normalizeWakePhrase(value: String): String =
        value.lowercase(Locale("ru", "RU"))
            .replace("тени", "тень")
            .replace("тэн", "тень")
            .replace('ё', 'е')

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Тень — голосовой режим",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Показывает, когда Тень ожидает голосовую активацию." }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openApp = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 10, openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, JarvisWakeService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 11, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Тень активна")
            .setContentText(text)
            .setContentIntent(pending)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Остановить", stopPending)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun postWakeNotification() {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Тень услышала ключевое слово")
            .setContentText("Скажите команду.")
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(WAKE_NOTIFICATION_ID, notification)
    }

    private fun postCommandNotification(command: String, result: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Тень обработала команду")
            .setContentText(result.take(180))
            .setStyle(NotificationCompat.BigTextStyle().bigText("$command\n$result"))
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 12, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(COMMAND_NOTIFICATION_ID, notification)
    }

    override fun onDestroy() {
        stopped = true
        if (::speech.isInitialized) speech.stop()
        runCatching { screenOffWakeLock?.let { if (it.isHeld) it.release() } }
        screenOffWakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_STOP = "com.example.jarvis.STOP_WAKE_SERVICE"
        const val CHANNEL_ID = "garus_voice"
        const val NOTIFICATION_ID = 7101
        const val WAKE_NOTIFICATION_ID = 7102
        const val COMMAND_NOTIFICATION_ID = 7103
        const val ACTIVATION_WORD = "тень"
    }
}
