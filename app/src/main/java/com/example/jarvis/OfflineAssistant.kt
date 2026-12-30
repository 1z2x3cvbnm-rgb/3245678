package com.example.jarvis

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small deterministic offline dialogue layer.
 * It answers common assistant questions locally and never pretends to be a generative LLM.
 */
class OfflineAssistant(private val context: Context) {
    fun reply(raw: String, memory: String?): String? {
        val text = raw.lowercase(Locale("ru", "RU")).replace('ё', 'е').trim()
        return when {
            text.matches(Regex(".*\\b(привет|здравствуй|доброе утро|добрый день|добрый вечер)\\b.*")) ->
                "Здравствуйте. Я на связи. Могу выполнять голосовые команды и работать с сохранёнными заметками даже без интернета."
            text.contains("кто ты") || text.contains("как тебя зовут") ->
                "Я Тень — голосовой помощник на вашем телефоне. Локальные команды и заметки доступны без интернета."
            text.contains("что ты умеешь") || text.contains("твои возможности") || text == "помощь" ->
                "Я умею открывать установленные приложения, менять громкость, запускать музыку, будильники и таймеры, создавать напоминания, открывать экран звонка и сообщений. После включения службы специальных возможностей я также могу нажимать элементы интерфейса по названию, прокручивать экран, вводить текст в выбранное поле, выполнять команды «Назад» и «Домой», открывать уведомления и быстрые настройки. Русское распознавание речи встроено и работает без интернета. Модель Qwen3 уже встроена в APK и работает офлайн. Управление экраном доступно только в приложениях, выбранных в настройках Тени."
            text.contains("который час") || text.contains("сколько времени") || text == "время" ->
                "Сейчас ${SimpleDateFormat("HH:mm", Locale("ru", "RU")).format(Date())}."
            text.contains("какое сегодня число") || text.contains("какая сегодня дата") || text == "дата" ->
                "Сегодня ${SimpleDateFormat("d MMMM yyyy года", Locale("ru", "RU")).format(Date())}."
            text.contains("что ты помнишь") || text.contains("что ты запомнил") ->
                memory?.takeIf { it.isNotBlank() }?.let { "В моей локальной памяти сохранено: $it" }
                    ?: "В локальной памяти пока нет заметок. Скажите: «Запомни …»."
            text.contains("забыть заметку") || text.contains("удали заметку") || text.contains("забудь это") ->
                "__CLEAR_MEMORY__"
            text.contains("список приложений") || text.contains("какие приложения установлены") ->
                listLaunchableApps()
            text.contains("спасибо") -> "Всегда к вашим услугам."
            text.contains("ты онлайн") || text.contains("есть интернет") ->
                "Локальные команды доступны без интернета. Подключение для расширенного ИИ-диалога проверяется при отправке запроса."
            else -> null
        }
    }

    private fun listLaunchableApps(): String {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = if (android.os.Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        val names = apps.map { it.loadLabel(pm).toString() }
            .distinct().sorted().take(35)
        return if (names.isEmpty()) "Не удалось получить список приложений." else
            "Вот некоторые установленные приложения: " + names.joinToString(", ") + "."
    }
}
