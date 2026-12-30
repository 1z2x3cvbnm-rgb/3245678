package com.example.jarvis

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import android.view.KeyEvent
import android.provider.ContactsContract
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Offline-first command router. Android confirms sensitive actions such as calls
 * in the system dialer; reminders are stored and scheduled locally.
 */
class JarvisCommandEngine(private val context: Context) {
    private val planner by lazy { JarvisTaskScheduler(context) }

    fun execute(raw: String): String? {
        // Strip the wake word here as a second line of defence: ASR may leave it in the command.
        val command = normalize(raw)
            .replace(Regex("^(тень|тени|тэн|тен)\\s+"), "")
            .replace(Regex("^(пожалуйста|эй)\\s+"), "")
            .trim()
        if (command.isBlank()) return null

        // User-defined voice phrases are resolved before built-in commands and the chat model.
        runCatching {
            val custom = org.json.JSONArray(context.getSharedPreferences("jarvis_memory", 0)
                .getString("custom_command_aliases", "[]"))
            for (i in 0 until custom.length()) {
                val item = custom.optJSONObject(i) ?: continue
                val phrase = normalize(item.optString("phrase"))
                val target = item.optString("target").trim()
                if (phrase.isNotBlank() && phrase == command && target.isNotBlank()) {
                    return openInstalledApp(target)
                }
            }
        }

        if (containsAny(command, "список приложений", "покажи приложения", "какие приложения установлены")) {
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.queryIntentActivities(launcher, android.content.pm.PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentActivities(launcher, 0)
            }
            val labels = apps.map { it.loadLabel(context.packageManager).toString() }
                .distinct().sorted().take(80)
            return if (labels.isEmpty()) "Не удалось получить список приложений."
                else "Установленные приложения: " + labels.joinToString(", ")
        }

        if (containsAny(command, "уровень батареи", "сколько зарядки", "сколько процентов батареи", "состояние аккумулятора")) {
            val battery = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = battery?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = battery?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100) ?: 100
            val percent = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
            return if (percent >= 0) "Заряд аккумулятора: $percent процентов." else "Не удалось получить уровень заряда."
        }
        if (containsAny(command, "который час", "сколько времени", "назови время")) {
            return "Сейчас " + SimpleDateFormat("HH:mm", Locale("ru", "RU")).format(Date()) + "."
        }
        if (containsAny(command, "какая дата", "какое сегодня число", "назови дату")) {
            return "Сегодня " + SimpleDateFormat("d MMMM yyyy года", Locale("ru", "RU")).format(Date()) + "."
        }

        if (containsAny(command, "настрой управление телефоном", "включи управление телефоном",
                "активируй управление телефоном", "разреши управлять телефоном")) {
            return launchSettings(
                Settings.ACTION_ACCESSIBILITY_SETTINGS,
                "Открыл настройки специальных возможностей. Найдите Тень и включите службу управления."
            )
        }

        JarvisAccessibilityService.execute(context, raw)?.let { return it }

        when {
            command.contains("покажи задачи") || command.contains("список задач") ||
                command.contains("мои напоминания") || command.contains("что запланировано") -> {
                val tasks = planner.reminders()
                if (tasks.isEmpty()) return "В планировщике пока нет активных напоминаний."
                val formatter = SimpleDateFormat("dd.MM HH:mm", Locale("ru", "RU"))
                return "Ваши напоминания: " + tasks.joinToString(". ") {
                    "№${it.id}: ${it.title} — ${formatter.format(Date(it.triggerAtMillis))}"
                }
            }
            command.startsWith("отмени напоминание") || command.startsWith("удали напоминание") -> {
                val id = Regex("\\d+").find(command)?.value?.toIntOrNull()
                    ?: return "Назовите номер напоминания. Скажите «покажи задачи», чтобы увидеть список."
                return if (planner.cancel(id)) "Напоминание №$id отменено." else "Напоминание №$id не найдено."
            }
            command.startsWith("напомни") || command.startsWith("запланируй") ||
                command.startsWith("поставь задачу") || command.startsWith("создай задачу") -> {
                return createReminder(raw, command)
            }
            command == "музыка" || command == "музыку" || command == "плеер" ||
                command == "открой музыку" || command == "открой плеер" ||
                command == "запусти плеер" || command == "включи музыку" ||
                command == "запусти музыку" || command == "воспроизведи музыку" ||
                command == "вруби музыку" || command == "играй музыку" ||
                command == "включи песню" || command == "начни воспроизведение" ->
                return controlMedia(KeyEvent.KEYCODE_MEDIA_PLAY, "Запускаю аудио.", "audio")
            containsAny(command, "открой видео", "запусти видео", "включи видео", "видеоплеер", "видео плеер") ->
                return controlMedia(KeyEvent.KEYCODE_MEDIA_PLAY, "Открываю видеоплеер.", "video")
            containsAny(command, "продолжи музыку", "включи плеер", "продолжи воспроизведение",
                "возобнови музыку", "играй дальше", "продолжи видео", "возобнови видео", "продолжи просмотр") ->
                return controlMedia(KeyEvent.KEYCODE_MEDIA_PLAY, "Продолжаю воспроизведение.")
            containsAny(command, "пауза музыки", "поставь музыку на паузу", "останови музыку",
                "пауза видео", "поставь видео на паузу", "останови видео", "пауза", "приостанови") ->
                return controlMedia(KeyEvent.KEYCODE_MEDIA_PAUSE, "Ставлю воспроизведение на паузу.")
            containsAny(command, "следующий трек", "следующая песня", "переключи песню", "следующее видео", "следующее") ->
                return controlMedia(KeyEvent.KEYCODE_MEDIA_NEXT, "Переключаю вперёд.")
            containsAny(command, "предыдущий трек", "предыдущая песня", "предыдущее видео", "предыдущее") ->
                return controlMedia(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Переключаю назад.")
            containsAny(command, "перемотай вперед", "перемотай вперёд", "вперед на 10 секунд", "вперёд на 10 секунд") ->
                return controlMedia(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, "Перематываю вперёд.")
            containsAny(command, "перемотай назад", "назад на 10 секунд", "отмотай назад") ->
                return controlMedia(KeyEvent.KEYCODE_MEDIA_REWIND, "Перематываю назад.")
            command.contains("громкость максимум") || command.contains("громкость на максимум") ||
                command.contains("звук на максимум") || command.contains("громкость сто") ||
                command.contains("громкость на сто") || command.contains("звук сто") -> {
                val manager = audio()
                manager.setStreamVolume(AudioManager.STREAM_MUSIC, manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC), AudioManager.FLAG_SHOW_UI)
                return "Громкость установлена на максимум."
            }
            command.contains("громкость минимум") || command.contains("громкость на минимум") ||
                command.contains("звук на минимум") || command.contains("громкость ноль") -> {
                audio().setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                return "Звук мультимедиа выключен."
            }
            Regex("(?:громкость|звук)\\s+(?:на\\s*)?(\\d{1,3})(?:\\s*(?:процент(?:ов|а)?|%))?").find(command) != null -> {
                val percent = Regex("(?:громкость|звук)\\s+(?:на\\s*)?(\\d{1,3})(?:\\s*(?:процент(?:ов|а)?|%))?")
                    .find(command)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100) ?: 50
                val manager = audio()
                val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                manager.setStreamVolume(AudioManager.STREAM_MUSIC, (max * percent / 100f).toInt(), AudioManager.FLAG_SHOW_UI)
                return "Установил громкость на $percent процентов."
            }
            containsAny(command, "увеличь громкость", "громче", "звук громче", "прибавь звук", "сделай громче", "прибавь громкость") -> {
                audio().adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                return "Увеличиваю громкость."
            }
            containsAny(command, "уменьши громкость", "тише", "звук тише", "убавь звук", "сделай тише", "убавь громкость") -> {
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
            containsAny(command, "открой настройки wi-fi", "открой вай фай", "настройки wi-fi", "настройки wifi",
                "включи wi-fi", "выключи wi-fi", "включи wifi", "выключи wifi",
                "включи вай фай", "выключи вай фай") ->
                return launchSettings(Settings.ACTION_WIFI_SETTINGS, "Открыл настройки Wi-Fi. Переключение подтвердите на системном экране.")
            containsAny(command, "открой bluetooth", "настройки bluetooth", "открой блютуз",
                "включи bluetooth", "выключи bluetooth", "включи блютуз", "выключи блютуз") ->
                return launchSettings(Settings.ACTION_BLUETOOTH_SETTINGS, "Открыл настройки Bluetooth. Переключение подтвердите на системном экране.")
            containsAny(command, "включи геолокацию", "выключи геолокацию", "настройки геолокации", "открой геолокацию") ->
                return launchSettings(Settings.ACTION_LOCATION_SOURCE_SETTINGS, "Открываю настройки геолокации.")
            containsAny(command, "режим полета", "режим самолета", "включи авиарежим", "выключи авиарежим") ->
                return launchSettings(Settings.ACTION_AIRPLANE_MODE_SETTINGS, "Открываю настройки режима полёта.")
            containsAny(command, "открой настройки мобильного интернета", "настройки мобильной сети", "мобильный интернет") ->
                return launchSettings(Settings.ACTION_DATA_USAGE_SETTINGS, "Открываю настройки мобильной сети.")
            containsAny(command, "открой настройки экрана", "настройки дисплея", "яркость экрана") ->
                return launchSettings(Settings.ACTION_DISPLAY_SETTINGS, "Открываю настройки экрана.")
            containsAny(command, "открой настройки телефона", "открой настройки", "системные настройки") ->
                return launchSettings(Settings.ACTION_SETTINGS, "Открываю настройки.")
            containsAny(command, "поставь будильник", "создай будильник", "установи будильник") -> {
                val time = Regex("(?:на\\s*)?(\\d{1,2})[:. ](\\d{2})").find(command)
                val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_MESSAGE, "Тень")
                    if (time != null) {
                        putExtra(AlarmClock.EXTRA_HOUR, time.groupValues[1].toInt().coerceIn(0, 23))
                        putExtra(AlarmClock.EXTRA_MINUTES, time.groupValues[2].toInt().coerceIn(0, 59))
                    }
                }
                return launch(intent, if (time != null) "Открываю создание будильника на ${time.groupValues[1]}:${time.groupValues[2]}." else "Открываю будильник. Укажите время.")
            }
            containsAny(command, "поставь таймер", "запусти таймер", "создай таймер") -> {
                val minutes = Regex("(\\d+)\\s*(?:минут|минута|минуты|мин)\\b").find(command)?.groupValues?.get(1)?.toIntOrNull()
                val seconds = Regex("(\\d+)\\s*(?:секунд|секунда|секунды|сек)\\b").find(command)?.groupValues?.get(1)?.toIntOrNull()
                val duration = (minutes ?: 0) * 60 + (seconds ?: 0)
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    if (duration > 0) putExtra(AlarmClock.EXTRA_LENGTH, duration)
                    putExtra(AlarmClock.EXTRA_MESSAGE, "Тень")
                    putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                }
                return launch(intent, if (duration > 0) "Запускаю таймер." else "Открываю таймер. Назовите длительность.")
            }
            containsAny(command, "позвони", "набери номер", "вызови номер") -> {
                val number = raw.filter { it.isDigit() || it == '+' }
                if (number.length >= 5) {
                    return launch(Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:$number")), "Открываю номер в приложении телефона. Подтвердите вызов.")
                }
                return launch(
                    Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.CONTENT_URI),
                    "Откройте контакт и выберите номер для вызова."
                )
            }
            containsAny(command, "отправь sms", "напиши sms", "отправь сообщение") ->
                return launch(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING), "Открываю сообщения.")
        }

        val appQuery = command
            .replace(Regex("^(пожалуйста\\s+)?(открой|открыть|запусти|запустить|включи|включить|зайди в|перейди в|открывай|покажи|отобрази|переключись в)\\s+"), "")
            .replace(Regex("^(приложение|программу)\\s+"), "")
            .trim()
        if (appQuery.isNotBlank() && (command.startsWith("открой ") || command.startsWith("запусти ") ||
                    command.startsWith("включи ") || command.startsWith("включить ") ||
                    command.startsWith("зайди в ") || command.startsWith("открывай ") ||
                    command.startsWith("открыть ") || command.startsWith("запустить ") ||
                    command.startsWith("перейди в ") || command.startsWith("покажи ") || command.startsWith("отобрази ") || command.startsWith("переключись в "))) {
            return openInstalledApp(appQuery)
        }
        return null
    }

    private fun createReminder(raw: String, normalized: String): String {
        val relative = Regex("напомни(?: мне)?\\s+(.+?)\\s+через\\s+(\\d+)\\s*(минут(?:у|ы)?|мин|час(?:а|ов)?)").find(normalized)
        val absolute = Regex("(?:напомни(?: мне)?|запланируй(?: задачу)?|поставь задачу|создай задачу)\\s+(.+?)\\s+(?:в|на)\\s+(\\d{1,2})[:.](\\d{2})").find(normalized)
        val title: String
        val triggerAt: Long
        if (relative != null) {
            title = relative.groupValues[1].trim()
            val amount = relative.groupValues[2].toLongOrNull() ?: return "Не разобрал время напоминания."
            val unit = relative.groupValues[3]
            val multiplier = if (unit.startsWith("час")) 60L * 60_000L else 60_000L
            triggerAt = System.currentTimeMillis() + amount * multiplier
        } else if (absolute != null) {
            title = absolute.groupValues[1].trim()
            val hour = absolute.groupValues[2].toIntOrNull() ?: return "Не разобрал час."
            val minute = absolute.groupValues[3].toIntOrNull() ?: return "Не разобрал минуты."
            if (hour !in 0..23 || minute !in 0..59) return "Укажите корректное время в формате часы и минуты."
            val calendar = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
            }
            triggerAt = calendar.timeInMillis
        } else {
            return "Скажите, например: «Тень, напомни купить молоко через 20 минут» или «напомни позвонить маме в 18:30»."
        }
        if (title.isBlank()) return "Что именно нужно напомнить?"
        return try {
            val item = planner.schedule(title, triggerAt)
            val date = SimpleDateFormat("dd.MM в HH:mm", Locale("ru", "RU")).format(Date(item.triggerAtMillis))
            "Добавил напоминание №${item.id}: ${item.title}. Напомню $date."
        } catch (e: Exception) {
            e.message ?: "Не удалось создать напоминание."
        }
    }

    private fun sendMediaKey(keyCode: Int) {
        val manager = audio()
        manager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        manager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    /**
     * Media key events are dispatched to Android's currently active media session.
     * This lets the foreground audio or video player handle play/pause/skip without
     * hard-coding player-specific APIs. A configured player is launched only when
     * playback is not active.
     */
    private fun controlMedia(keyCode: Int, message: String, kind: String? = null): String {
        return try {
            val manager = audio()
            if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY && (kind == "video" || !manager.isMusicActive)) {
                val opened = openPreferredPlayer(kind ?: "audio")
                if (!opened.startsWith("Открываю")) return opened
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    runCatching { sendMediaKey(keyCode) }
                }, 1400L)
                opened
            } else {
                sendMediaKey(keyCode)
                message
            }
        } catch (_: Exception) {
            "Не удалось управлять воспроизведением. Убедитесь, что плеер открыт."
        }
    }

    private fun openPreferredPlayer(kind: String): String {
        val prefs = context.getSharedPreferences("jarvis_memory", 0)
        val key = if (kind == "video") "default_video_player" else "default_audio_player"
        val configured = prefs.getString(key, null)?.trim().orEmpty()
        val pm = context.packageManager
        val candidates = buildList {
            if (configured.isNotBlank()) add(configured)
            if (kind == "audio") {
                addAll(listOf("ru.yandex.music", "com.google.android.apps.youtube.music", "com.spotify.music", "com.google.android.music"))
            } else {
                addAll(listOf("com.google.android.youtube", "com.mxtech.videoplayer.ad", "org.videolan.vlc", "com.google.android.videos"))
            }
        }.distinct()
        for (packageName in candidates) {
            val intent = pm.getLaunchIntentForPackage(packageName) ?: continue
            return try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString() }
                    .getOrDefault(if (kind == "video") "видеоплеер" else "аудиоплеер")
                "Открываю $label."
            } catch (_: Exception) { continue }
        }
        return if (kind == "video") {
            "Не найден видеоплеер. Выберите установленное приложение в настройках Тени."
        } else {
            "Не найден аудиоплеер. Выберите установленное приложение в настройках Тени."
        }
    }

    private fun openInstalledApp(query: String): String {
        val pm = context.packageManager
        val wanted = normalize(query)
            .removePrefix("приложение ")
            .removePrefix("программу ")
            .trim()

        val aliases = mapOf(
            "мобайл лэджендс" to "com.mobile.legends",
            "мобайл леджендс" to "com.mobile.legends",
            "мобайл легендс" to "com.mobile.legends",
            "мобайл легендсс" to "com.mobile.legends",
            "мобиль лэджендс" to "com.mobile.legends",
            "мобиль леджендс" to "com.mobile.legends",
            "мобильные легенды" to "com.mobile.legends",
            "mobile legends" to "com.mobile.legends",
            "галерея" to "com.google.android.apps.photos",
            "галерею" to "com.google.android.apps.photos",
            "фото" to "com.google.android.apps.photos",
            "фотографии" to "com.google.android.apps.photos",
            "камера" to "com.android.camera",
            "калькулятор" to "com.google.android.calculator",
            "файлы" to "com.google.android.documentsui",
            "ютуб" to "com.google.android.youtube",
            "youtube" to "com.google.android.youtube",
            "ютуб музыка" to "com.google.android.apps.youtube.music",
            "youtube music" to "com.google.android.apps.youtube.music",
            "телеграм" to "org.telegram.messenger",
            "телега" to "org.telegram.messenger",
            "telegram" to "org.telegram.messenger",
            "ватсап" to "com.whatsapp",
            "вотсап" to "com.whatsapp",
            "вацап" to "com.whatsapp",
            "whatsapp" to "com.whatsapp",
            "инстаграм" to "com.instagram.android",
            "инста" to "com.instagram.android",
            "instagram" to "com.instagram.android",
            "тикток" to "com.zhiliaoapp.musically",
            "tiktok" to "com.zhiliaoapp.musically",
            "вк" to "com.vkontakte.android",
            "вконтакте" to "com.vkontakte.android",
            "vk" to "com.vkontakte.android",
            "хром" to "com.android.chrome",
            "chrome" to "com.android.chrome",
            "gmail" to "com.google.android.gm",
            "почта gmail" to "com.google.android.gm",
            "карты" to "com.google.android.apps.maps",
            "гугл карты" to "com.google.android.apps.maps",
            "google maps" to "com.google.android.apps.maps",
            "spotify" to "com.spotify.music",
            "спотифай" to "com.spotify.music",
            "яндекс музыка" to "ru.yandex.music",
            "yandex music" to "ru.yandex.music",
            "музыка" to "ru.yandex.music",
            "яндекс" to "ru.yandex.music"
        ).toMutableMap()
        runCatching {
            val customAliases = org.json.JSONObject(context.getSharedPreferences("jarvis_memory", 0)
                .getString("custom_app_aliases", "{}"))
            customAliases.keys().forEach { key ->
                val alias = normalize(key)
                val packageOrName = customAliases.optString(key).trim()
                if (alias.isNotBlank() && packageOrName.isNotBlank()) {
                    val directIntent = pm.getLaunchIntentForPackage(packageOrName)
                    if (directIntent != null) aliases[alias] = packageOrName
                    else {
                        val installed = pm.getInstalledApplications(0).firstOrNull {
                            normalize(pm.getApplicationLabel(it).toString()) == normalize(packageOrName)
                        }
                        if (installed != null) aliases[alias] = installed.packageName
                    }
                }
            }
        }

        val directPackage = pm.getLaunchIntentForPackage(wanted)
        if (directPackage != null) {
            directPackage.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(directPackage)
            return "Открываю приложение."
        }

        val packageCandidates = when (wanted) {
            "галерея", "галерею", "фото", "фотографии" -> listOf(
                "com.oplus.gallery", "com.coloros.gallery3d", "com.google.android.apps.photos"
            )
            else -> listOfNotNull(aliases[wanted])
        }
        for (packageName in packageCandidates) {
            val direct = pm.getLaunchIntentForPackage(packageName) ?: continue
            direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(direct)
            val label = runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
            }.getOrDefault(query)
            return "Открываю $label."
        }

        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(launcher, android.content.pm.PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(launcher, 0)
        }

        val candidates = activities
            .filter { it.activityInfo.packageName != context.packageName }
            .distinctBy { it.activityInfo.packageName }
            .map { info -> Triple(info, normalize(info.loadLabel(pm).toString()), info.activityInfo.packageName) }

        val match = candidates
            .map { item ->
                val label = item.second
                val score = when {
                    label == wanted -> 0
                    label.startsWith(wanted) -> 1
                    label.contains(wanted) -> 2
                    wanted.contains(label) && label.length >= 4 -> 3
                    else -> 4 + editDistance(label, wanted)
                }
                item to score
            }
            .filter { (item, score) ->
                val label = item.second
                score <= 6 || label.split(" ").any { token ->
                    token.length >= 4 && (token.startsWith(wanted) || wanted.startsWith(token))
                }
            }
            .minByOrNull { it.second }
            ?.first?.first

        if (match != null) {
            val intent = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return "Открываю ${match.loadLabel(pm)}."
            }
        }
        return "Не нашёл приложение «$query». Скажите «список приложений», чтобы проверить название."
    }

    private fun editDistance(left: String, right: String): Int {
        if (left.isEmpty()) return right.length
        if (right.isEmpty()) return left.length
        var previous = IntArray(right.length + 1) { it }
        for (i in left.indices) {
            val current = IntArray(right.length + 1)
            current[0] = i + 1
            for (j in right.indices) {
                val cost = if (left[i] == right[j]) 0 else 1
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + cost
                )
            }
            previous = current
        }
        return previous[right.length]
    }

    private fun launchSettings(action: String, message: String): String = launch(Intent(action), message)

    private fun launch(intent: Intent, message: String): String {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            message
        } catch (_: Exception) {
            "На этом телефоне такое действие недоступно."
        }
    }

    private fun audio(): AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private fun containsAny(text: String, vararg phrases: String): Boolean = phrases.any { text.contains(it) }

    private fun normalize(value: String): String =
        Normalizer.normalize(value.lowercase(Locale("ru", "RU")), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace('ё', 'е')
            .replace(Regex("[^\\p{L}\\p{N}: +]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}
