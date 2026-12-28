package com.example.jarvis

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import java.text.Normalizer
import java.util.Locale

/**
 * Offline-first command router. It performs only explicit, user-requested
 * Android actions; unsupported actions are returned to the local assistant/UI.
 */
class JarvisCommandEngine(private val context: Context) {
    fun execute(raw: String): String? {
        val command = normalize(raw)
        if (command.isBlank()) return null

        when {
            containsAny(command, "увеличь громкость", "громче", "звук громче", "прибавь звук") -> {
                audio().adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                return "Увеличиваю громкость."
            }
            containsAny(command, "уменьши громкость", "тише", "звук тише", "убавь звук") -> {
                audio().adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                return "Уменьшаю громкость."
            }
            containsAny(command, "выключи звук", "без звука", "режим без звука") -> {
                audio().adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                return "Выключаю звук мультимедиа."
            }
            containsAny(command, "включи звук", "верни звук") -> {
                audio().adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                return "Включаю звук."
            }
            containsAny(command, "открой настройки wi-fi", "открой вай фай", "настройки wi-fi", "настройки wifi") -> {
                return launchSettings(Settings.ACTION_WIFI_SETTINGS, "Открываю настройки Wi-Fi.")
            }
            containsAny(command, "открой bluetooth", "настройки bluetooth", "открой блютуз") -> {
                return launchSettings(Settings.ACTION_BLUETOOTH_SETTINGS, "Открываю настройки Bluetooth.")
            }
            containsAny(command, "открой настройки экрана", "настройки дисплея", "яркость экрана") -> {
                return launchSettings(Settings.ACTION_DISPLAY_SETTINGS, "Открываю настройки экрана.")
            }
            containsAny(command, "открой настройки телефона", "открой настройки", "системные настройки") -> {
                return launchSettings(Settings.ACTION_SETTINGS, "Открываю настройки.")
            }
            containsAny(command, "поставь будильник", "создай будильник", "установи будильник") -> {
                val time = Regex("(?:на\\s*)?(\\d{1,2})[:. ](\\d{2})").find(command)
                val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_MESSAGE, "JARVIS")
                    if (time != null) {
                        putExtra(AlarmClock.EXTRA_HOUR, time.groupValues[1].toInt().coerceIn(0, 23))
                        putExtra(AlarmClock.EXTRA_MINUTES, time.groupValues[2].toInt().coerceIn(0, 59))
                    }
                }
                return launch(intent, if (time != null) "Открываю создание будильника." else "Открываю будильник. Укажите время.")
            }
            containsAny(command, "поставь таймер", "запусти таймер", "создай таймер") -> {
                val minutes = Regex("(\\d+)\\s*(?:минут|минута|минуты|мин)\\b").find(command)?.groupValues?.get(1)?.toIntOrNull()
                val seconds = Regex("(\\d+)\\s*(?:секунд|секунда|секунды|сек)\\b").find(command)?.groupValues?.get(1)?.toIntOrNull()
                val duration = (minutes ?: 0) * 60 + (seconds ?: 0)
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    if (duration > 0) putExtra(AlarmClock.EXTRA_LENGTH, duration)
                    putExtra(AlarmClock.EXTRA_MESSAGE, "JARVIS")
                    putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                }
                return launch(intent, if (duration > 0) "Запускаю таймер." else "Открываю таймер. Назовите длительность.")
            }
            containsAny(command, "позвони", "набери номер", "вызови номер") -> {
                val number = raw.filter { it.isDigit() || it == '+' }
                if (number.length < 5) return "Назовите номер телефона. Я открою экран вызова для подтверждения."
                return launch(Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:$number")), "Открываю номер в приложении телефона.")
            }
            containsAny(command, "отправь sms", "напиши sms", "отправь сообщение") -> {
                return launch(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING), "Открываю сообщения.")
            }
        }

        val appQuery = command
            .replace(Regex("^(пожалуйста\\s+)?(открой|запусти|включи|перейди в|открывай)\\s+"), "")
            .replace(Regex("^(приложение|программу)\\s+"), "")
            .trim()
        if (appQuery.isNotBlank() && (command.startsWith("открой ") || command.startsWith("запусти ") ||
                    command.startsWith("включи ") || command.startsWith("открывай ") ||
                    command.startsWith("перейди в "))) {
            return openInstalledApp(appQuery)
        }
        return null
    }

    private fun openInstalledApp(query: String): String {
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(launcher, android.content.pm.PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(launcher, 0)
        }
        val wanted = normalize(query)
        val match = activities
            .filter { it.activityInfo.packageName != context.packageName }
            .map { info -> info to normalize(info.loadLabel(pm).toString()) }
            .distinctBy { it.first.activityInfo.packageName }
            .sortedBy { (_, label) ->
                when {
                    label == wanted -> 0
                    label.startsWith(wanted) -> 1
                    label.contains(wanted) -> 2
                    wanted.contains(label) -> 3
                    else -> 10
                }
            }
            .firstOrNull { (_, label) ->
                label == wanted || label.startsWith(wanted) || label.contains(wanted) || wanted.contains(label)
            }?.first

        if (match != null) {
            val intent = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return "Открываю ${match.loadLabel(pm)}."
            }
        }
        return "Не нашёл приложение «$query». Проверьте название или скажите «открой настройки»."
    }

    private fun launchSettings(action: String, message: String): String =
        launch(Intent(action), message)

    private fun launch(intent: Intent, message: String): String {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            message
        } catch (_: Exception) {
            "На этом телефоне такое действие недоступно."
        }
    }

    private fun audio(): AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun containsAny(text: String, vararg phrases: String): Boolean =
        phrases.any { text.contains(it) }

    private fun normalize(value: String): String =
        Normalizer.normalize(value.lowercase(Locale("ru", "RU")), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace('ё', 'е')
            .replace(Regex("[^\\p{L}\\p{N}: +]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}
