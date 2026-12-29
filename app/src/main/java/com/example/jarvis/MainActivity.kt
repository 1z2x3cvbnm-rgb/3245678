package com.example.jarvis

import android.Manifest
import android.graphics.Bitmap
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Image as ImageIcon
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.animation.core.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import java.util.Locale
import androidx.lifecycle.lifecycleScope

data class ChatLine(val from: String, val text: String)

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private lateinit var offlineSpeech: VoskOfflineRecognizer
    private var onRecognized: ((String) -> Unit)? = null
    private var onPartialRecognized: ((String) -> Unit)? = null
    private var onSpeechState: ((String) -> Unit)? = null
    private var backgroundStartPending = false

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (backgroundStartPending) {
                backgroundStartPending = false
                startBackgroundWakeService()
            } else {
                startListeningInternal()
            }
        } else {
            backgroundStartPending = false
            onRecognized?.invoke("__MIC_PERMISSION_DENIED__")
        }
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Notification permission is optional for basic app use. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        offlineSpeech = VoskOfflineRecognizer(applicationContext)
        setContent { JarvisScreen(
            speak = { text, onComplete -> speak(text, onComplete) },
            listen = { onResult, onPartial, onState ->
                onRecognized = onResult
                onPartialRecognized = onPartial
                onSpeechState = onState
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) startListeningInternal()
                else micPermission.launch(Manifest.permission.RECORD_AUDIO)
            },
            stopListening = { offlineSpeech.stop() },
            startBackground = { startBackgroundWakeService() },
            stopBackground = { stopService(Intent(this, JarvisWakeService::class.java)) },
            onVoiceModeStarted = { /* The bundled Russian recognizer is initialized on first use. */ },
            runCommand = { command -> executeCommand(command) }
        ) }
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { offlineSpeech.prepare() }
                .onFailure { android.util.Log.e("GARUS-ASR", "Could not preload Russian model", it) }
        }
    }

    private fun startBackgroundWakeService() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            backgroundStartPending = true
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        try {
            ContextCompat.startForegroundService(this, Intent(this, JarvisWakeService::class.java))
        } catch (_: Exception) {
            // Android can reject microphone foreground-service startup if its policy
            // preconditions are not met; user can retry while the activity is visible.
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) tts?.language = Locale("ru", "RU")
    }

    private var utteranceCounter = 0

    private fun speak(text: String, onComplete: () -> Unit) {
        val engine = tts
        if (engine == null) {
            onComplete()
            return
        }
        val utteranceId = "garus_reply_${++utteranceCounter}"
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                if (utteranceId == expectedUtteranceId) {
                    runOnUiThread { onComplete() }
                }
            }

            override fun onError(utteranceId: String?) {
                if (utteranceId == expectedUtteranceId) {
                    runOnUiThread { onComplete() }
                }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId == expectedUtteranceId) {
                    runOnUiThread { onComplete() }
                }
            }

            private val expectedUtteranceId = utteranceId
        })
        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result == TextToSpeech.ERROR) runOnUiThread { onComplete() }
    }

    private fun startListeningInternal() {
        offlineSpeech.start(
            onResult = { recognized -> onRecognized?.invoke(recognized) },
            onPartial = { partial -> onPartialRecognized?.invoke(partial) },
            onState = { state -> onSpeechState?.invoke(state) },
            onError = { message -> onRecognized?.invoke("__ASR_ERROR__:$message") }
        )
    }

    private fun executeCommand(raw: String): String? =
        JarvisCommandEngine(this).execute(raw)

    override fun onDestroy() {
        offlineSpeech.stop()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JarvisScreen(
    speak: (String, () -> Unit) -> Unit,
    listen: ((String) -> Unit, (String) -> Unit, (String) -> Unit) -> Unit,
    stopListening: () -> Unit,
    startBackground: () -> Unit,
    stopBackground: () -> Unit,
    onVoiceModeStarted: () -> Unit,
    runCommand: (String) -> String?
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("jarvis_memory", 0) }
    val scope = rememberCoroutineScope()
    val offlineLlm = remember { OfflineLlm(context) }
    DisposableEffect(offlineLlm) { onDispose { offlineLlm.close() } }
    var modelReady by remember { mutableStateOf(offlineLlm.isModelDownloaded()) }
    var downloadId by remember { mutableStateOf<Long?>(null) }
    var modelMessage by remember { mutableStateOf("") }
    val installedApps = remember { GarusAppAccess.installedApps(context) }
    var selectedApps by remember { mutableStateOf(GarusAppAccess.selectedPackages(context)) }
    var showAppAccessSettings by remember { mutableStateOf(false) }
    var adultMode by remember { mutableStateOf(prefs.getBoolean("adult_mode_enabled", false)) }
    var showAdultConfirmation by remember { mutableStateOf(false) }
    var originalImage by remember { mutableStateOf<Bitmap?>(null) }
    var editedImage by remember { mutableStateOf<Bitmap?>(null) }
    var showImageEditor by remember { mutableStateOf(false) }
    var loadingImage by remember { mutableStateOf(false) }
    var savingImage by remember { mutableStateOf(false) }

    val imagePicker = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                loadingImage = true
                try {
                    val loaded = withContext(Dispatchers.IO) { ImageTools.load(context, uri) }
                    originalImage = loaded
                    editedImage = loaded.copy(Bitmap.Config.ARGB_8888, true)
                        ?: throw IllegalStateException("Не удалось подготовить копию изображения.")
                    showImageEditor = true
                } catch (error: Exception) {
                    modelMessage = "Не удалось открыть изображение: ${error.message ?: "ошибка чтения"}"
                } finally {
                    loadingImage = false
                }
            }
        }
    }

    fun transformEditedImage(transform: (Bitmap) -> Bitmap) {
        val current = editedImage ?: return
        editedImage = transform(current)
    }

    LaunchedEffect(downloadId) {
        val id = downloadId ?: return@LaunchedEffect
        val manager = context.getSystemService(android.content.Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
        while (downloadId == id) {
            val cursor = manager.query(android.app.DownloadManager.Query().setFilterById(id))
            var status = -1
            cursor?.use { if (it.moveToFirst()) status = it.getInt(it.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_STATUS)) }
            when (status) {
                android.app.DownloadManager.STATUS_SUCCESSFUL -> {
                    modelReady = offlineLlm.isModelDownloaded()
                    modelMessage = if (modelReady) "Офлайн-модель Гаруса загружена. Интернет для диалога больше не нужен." else "Файл модели загружен не полностью."
                    downloadId = null
                }
                android.app.DownloadManager.STATUS_FAILED -> {
                    modelMessage = "Не удалось загрузить модель. Проверьте подключение и свободное место."
                    downloadId = null
                }
            }
            if (downloadId == id) delay(1500)
        }
    }
    var input by remember { mutableStateOf("") }
    var listening by remember { mutableStateOf(false) }
    var voiceMode by remember { mutableStateOf(false) }
    var backgroundMode by remember { mutableStateOf(false) }
    var wakeWordHeard by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var speaking by remember { mutableStateOf(false) }
    var speechToken by remember { mutableStateOf(0) }
    var asrStatus by remember { mutableStateOf("Голосовой режим выключен.") }
    var asrPartial by remember { mutableStateOf("") }
    val lines = remember { mutableStateListOf(ChatLine("Гарус", "Здравствуйте. Я Гарус. Чем могу помочь?")) }
    val chatListState = androidx.compose.foundation.lazy.rememberLazyListState()

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) chatListState.animateScrollToItem(lines.lastIndex)
    }

    fun say(text: String) {
        stopListening()
        listening = false
        asrPartial = ""
        asrStatus = "Гарус отвечает…"
        speechToken += 1
        val currentToken = speechToken
        speaking = true
        speak(text) {
            // The TTS callback is primary. A watchdog below also prevents the
            // microphone staying disabled if a vendor TTS engine loses onDone.
            scope.launch {
                delay(150)
                if (speechToken == currentToken) {
                    speaking = false
                    asrStatus = "Готов слушать."
                }
            }
        }
        scope.launch {
            val fallbackMs = (text.length * 105L + 2500L).coerceIn(5000L, 22000L)
            delay(fallbackMs)
            if (speechToken == currentToken && speaking) {
                android.util.Log.w("GARUS-TTS", "TTS completion watchdog resumed voice listening")
                speaking = false
                asrStatus = "Возобновляю прослушивание."
            }
        }
    }

    fun addUser(text: String) {
        if (text.isBlank()) return
        lines.add(ChatLine("Вы", text))
        input = ""
        val commandAnswer = runCommand(text)
        if (commandAnswer != null) {
            lines.add(ChatLine("Гарус", commandAnswer))
            say(commandAnswer)
            return
        }
        val rememberPrefix = listOf("запомни ", "запомни: ", "remember ")
            .firstOrNull { text.lowercase().startsWith(it) }
        if (rememberPrefix != null) {
            val memory = text.drop(rememberPrefix.length).trim()
            prefs.edit().putString("user_note", memory).apply()
            val answer = "Запомнил: $memory"
            lines.add(ChatLine("Гарус", answer))
            say(answer)
            return
        }
        if (text.lowercase().contains("что ты помнишь") || text.lowercase().contains("что ты запомнил")) {
            val memory = prefs.getString("user_note", null)
            val answer = memory?.let { "Я помню: $it" } ?: "Пока у меня нет сохранённых заметок."
            lines.add(ChatLine("Гарус", answer))
            say(answer)
            return
        }
        val offlineAnswer = OfflineAssistant(context).reply(text, prefs.getString("user_note", null))
        if (offlineAnswer != null) {
            if (offlineAnswer == "__CLEAR_MEMORY__") {
                prefs.edit().remove("user_note").apply()
            }
            val answer = if (offlineAnswer == "__CLEAR_MEMORY__") "Локальную заметку удалил." else offlineAnswer
            lines.add(ChatLine("Гарус", answer))
            say(answer)
            return
        }
        scope.launch {
            busy = true
            try {
                val isSearch = text.lowercase().startsWith("найди ") ||
                    text.lowercase().startsWith("поищи ") ||
                    text.lowercase().startsWith("поиск ")
                val answer = if (adultMode && !offlineLlm.isModelDownloaded()) {
                    "Для режима 18+ сначала скачай локальную модель Qwen3 кнопкой «Скачать модель». Этот режим использует только обработку на устройстве."
                } else if (offlineLlm.isModelDownloaded()) {
                    modelMessage = "Гарус обрабатывает запрос локально…"
                    val history = lines.dropLast(1).takeLast(6).joinToString("\n") { line ->
                        (if (line.from == "Вы") "Пользователь" else "Гарус") + ": " + line.text
                    }.takeLast(1500)
                    val normalizedPrompt = text.lowercase()
                    val deepReasoning = text.length > 140 || listOf(
                        "объясни", "почему", "сравни", "проанализируй", "разбери",
                        "составь план", "спланируй", "реши задачу", "докажи",
                        "пошагово", "в чём разница", "какие причины"
                    ).any { normalizedPrompt.contains(it) }
                    offlineLlm.reply(text, history, deepReasoning, adultMode)
                } else if (!JarvisApi.canUseConfiguredServer()) {
                    if (isSearch) {
                        "Интернет-поиск не настроен. Укажи адрес своего сервера или подключи локальную модель."
                    } else {
                        "Для свободного диалога скачай Qwen3 кнопкой «Скачать модель». Голосовые команды телефона работают без неё."
                    }
                } else if (isSearch) {
                    JarvisApi.search(text.substringAfter(" ").trim())
                } else {
                    JarvisApi.chat(text, prefs.getString("user_note", null))
                }
                modelMessage = if (offlineLlm.isModelDownloaded()) "Локальная модель готова." else modelMessage
                lines.add(ChatLine("Гарус", answer))
                say(answer)
            } catch (e: Exception) {
                val message = if (offlineLlm.isModelDownloaded()) {
                    "Не удалось получить ответ от локальной модели: ${e.message ?: "ошибка загрузки или памяти"}. Проверь свободную память и перезапусти Гарус."
                } else {
                    OfflineAssistant(context).reply(text, prefs.getString("user_note", null))
                        ?: "Свободный диалог пока недоступен. Скачай Qwen3 кнопкой «Скачать модель». Голосовые команды телефона работают без неё."
                }
                modelMessage = message
                lines.add(ChatLine("Гарус", message))
                say(message)
            } finally { busy = false }
        }
    }


    fun beginJarvisListening() {
        if (!voiceMode || busy || speaking || listening) return
        listening = true
        asrPartial = ""
        asrStatus = "Запускаю русский распознаватель…"
        listen(
            { recognized ->
                val phrase = recognized.trim()
                if (phrase == "__MIC_PERMISSION_DENIED__" || phrase.startsWith("__ASR_ERROR__:")) {
                    voiceMode = false
                    listening = false
                    asrStatus = if (phrase == "__MIC_PERMISSION_DENIED__") {
                        "Нет разрешения на микрофон."
                    } else {
                        "Ошибка распознавания: " + phrase.removePrefix("__ASR_ERROR__:")
                    }
                    val reply = if (phrase == "__MIC_PERMISSION_DENIED__") {
                        "Без разрешения на микрофон я не могу услышать команду."
                    } else {
                        "Не удалось запустить русский распознаватель: " + phrase.removePrefix("__ASR_ERROR__:")
                    }
                    lines.add(ChatLine("Гарус", reply))
                    say(reply)
                    return@listen
                }

                if (phrase.isNotBlank() && voiceMode) {
                    asrStatus = "Распознано: $phrase"
                    val lower = phrase.lowercase(Locale("ru", "RU"))
                        .replace("гаррус", "гарус")
                        .replace("гарусь", "гарус")
                        .replace("гаруз", "гарус")
                        .replace("гарусс", "гарус")

                    if (lower.contains("стоп прослушивание") ||
                        lower.contains("выключись гарус") ||
                        lower.contains("гарус выключись")) {
                        voiceMode = false
                        wakeWordHeard = false
                        listening = false
                        val reply = "Режим голосовой активации выключен."
                        lines.add(ChatLine("Гарус", reply))
                        say(reply)
                        return@listen
                    }

                    if (!wakeWordHeard) {
                        val activation = Regex("гаруса|гаррус|гарусь|гарусс|гаруз|гарус")
                            .find(phrase.lowercase(Locale("ru", "RU")))
                        if (activation != null) {
                            wakeWordHeard = true
                            val command = phrase.removeRange(activation.range)
                                .trim().trim(',', '.', ' ', '!')
                            if (command.isNotBlank()) {
                                wakeWordHeard = false
                                listening = false
                                stopListening()
                                addUser(command)
                            } else {
                                val reply = "Слушаю вас."
                                lines.add(ChatLine("Гарус", reply))
                                say(reply)
                            }
                        } else {
                            asrStatus = "Услышал «$phrase», но жду ключевое слово «Гарус»."
                        }
                    } else {
                        wakeWordHeard = false
                        listening = false
                        stopListening()
                        addUser(phrase)
                    }
                }
            },
            { partial ->
                asrPartial = partial
                if (partial.isNotBlank() && voiceMode) asrStatus = "Слышу: $partial"
            },
            { state ->
                if (voiceMode) asrStatus = state
            }
        )
    }

    LaunchedEffect(voiceMode, busy, speaking) {
        if (voiceMode && !busy && !speaking && !listening) {
            delay(350)
            if (voiceMode && !busy && !speaking && !listening) beginJarvisListening()
        }
    }

    MaterialTheme(colorScheme = darkColorScheme(
        primary = Color(0xFF55C7FF),
        background = Color(0xFF07111F),
        surface = Color(0xFF101F32)
    )) {
        Scaffold(containerColor = Color(0xFF07111F)) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 10.dp, vertical = 7.dp)) {
                Text("ГАРУС", style = MaterialTheme.typography.titleLarge, color = Color(0xFF71D5FF))
                Text("Персональный голосовой помощник", color = Color.LightGray, style = MaterialTheme.typography.labelSmall)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (modelReady) "Офлайн-ИИ: готов" else if (downloadId != null) "Загрузка модели…" else "Офлайн-ИИ: не установлен",
                            color = if (modelReady) Color(0xFF75D69A) else Color.LightGray,
                            style = MaterialTheme.typography.labelMedium
                        )
                        Text("Русское распознавание: встроено, офлайн", color = Color(0xFF75D69A), style = MaterialTheme.typography.bodySmall)
                        if (modelMessage.isNotBlank()) Text(modelMessage, color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
                    }
                    if (!modelReady) {
                        OutlinedButton(
                            onClick = {
                                try {
                                    downloadId = offlineLlm.downloadModel()
                                    modelMessage = "Загрузка Qwen3 1.7B, около 1,28 ГБ. Рекомендуется Wi-Fi."
                                } catch (e: Exception) {
                                    modelMessage = "Не удалось начать загрузку: " + (e.message ?: "ошибка")
                                }
                            },
                            enabled = downloadId == null
                        ) { Text("Скачать модель") }
                    }
                }
                Spacer(Modifier.height(10.dp))
                val pulse = rememberInfiniteTransition(label = "jarvisPulse")
                val glow by pulse.animateFloat(
                    initialValue = 0.72f, targetValue = 1f,
                    animationSpec = infiniteRepeatable(tween(1400, easing = FastOutSlowInEasing), RepeatMode.Reverse),
                    label = "glow"
                )
                Box(Modifier.fillMaxWidth().padding(vertical = 2.dp), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier.size(62.dp * glow).background(
                            Color(0xFF0D4770).copy(alpha = if (voiceMode) 0.55f else 0.28f),
                            CircleShape
                        ).border(1.dp, Color(0xFF54CFFF).copy(alpha = glow), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Г", color = Color(0xFF9BE7FF), style = MaterialTheme.typography.titleLarge)
                    }
                }
                Text(
                    if (voiceMode && !wakeWordHeard) "Скажи «Гарус», чтобы активировать" else if (voiceMode) "Гарус слушает команду" else "Голосовой режим выключен",
                    color = if (voiceMode) Color(0xFF71D5FF) else Color.LightGray,
                    style = MaterialTheme.typography.bodySmall
                )
                if (voiceMode) {
                    Text(
                        asrStatus,
                        color = if (asrStatus.startsWith("Ошибка") || asrStatus.startsWith("Нет разрешения"))
                            Color(0xFFFF9B87) else Color.LightGray,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(if (adultMode) "Режим 18+ включён" else "Режим 18+ выключен", color = if (adultMode) Color(0xFFFFB36B) else Color.LightGray, style = MaterialTheme.typography.labelSmall)
                    Switch(
                        checked = adultMode,
                        onCheckedChange = { enabled ->
                            if (enabled) showAdultConfirmation = true else {
                                adultMode = false
                                prefs.edit().putBoolean("adult_mode_enabled", false).apply()
                            }
                        }
                    )
                }
                Spacer(Modifier.height(3.dp))
                LazyColumn(state = chatListState, modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(lines) { line ->
                        val isJarvis = line.from == "Гарус"
                        Column(
                            Modifier.fillMaxWidth().background(
                                if (isJarvis) Color(0xFF10263B) else Color(0xFF1A3448),
                                RoundedCornerShape(14.dp)
                            ).padding(8.dp)
                        ) {
                            Text(line.from, color = Color(0xFF71D5FF), style = MaterialTheme.typography.labelSmall)
                            Text(line.text, color = Color.White)
                        }
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                        enabled = !loadingImage
                    ) {
                        if (loadingImage) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        else Icon(ImageIcon, contentDescription = "Открыть редактор изображений", tint = Color(0xFF71D5FF))
                    }
                    OutlinedTextField(
                        value = input, onValueChange = { input = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("Скажи или напиши команду…") },
                        maxLines = 2,
                        textStyle = MaterialTheme.typography.bodySmall
                    )
                    IconButton(onClick = { addUser(input) }, enabled = input.isNotBlank()) {
                        Icon(Icons.Default.Send, contentDescription = "Отправить", tint = Color(0xFF71D5FF))
                    }
                }
                if (loadingImage) {
                    Text("Открываю изображение…", color = Color.LightGray, style = MaterialTheme.typography.labelSmall)
                }
                Spacer(Modifier.height(4.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = {
                            if (backgroundMode) {
                                stopBackground()
                                backgroundMode = false
                            } else {
                                if (voiceMode) {
                                    voiceMode = false
                                    wakeWordHeard = false
                                    listening = false
                                    stopListening()
                                }
                                startBackground()
                                backgroundMode = true
                            }
                        },
                        modifier = Modifier.weight(1f).height(34.dp),
                        contentPadding = PaddingValues(horizontal = 3.dp, vertical = 0.dp)
                    ) {
                        Text(if (backgroundMode) "Фон: выкл." else "Фон: вкл.", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = {
                            context.startActivity(
                                Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        },
                        modifier = Modifier.weight(1f).height(34.dp),
                        contentPadding = PaddingValues(horizontal = 3.dp, vertical = 0.dp)
                    ) {
                        Text("Служба", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { showAppAccessSettings = true },
                        modifier = Modifier.weight(1f).height(34.dp),
                        contentPadding = PaddingValues(horizontal = 3.dp, vertical = 0.dp)
                    ) {
                        Text("Приложения", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    "Для управления экраном включи службу Android и отметь нужные приложения.",
                    color = Color.LightGray,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1
                )
                Spacer(Modifier.height(3.dp))
                Button(
                    onClick = {
                        if (voiceMode) {
                            voiceMode = false
                            wakeWordHeard = false
                            listening = false
                            stopListening()
                        } else {
                            if (backgroundMode) {
                                stopBackground()
                                backgroundMode = false
                            }
                            voiceMode = true
                            wakeWordHeard = false
                            onVoiceModeStarted()
                            beginJarvisListening()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(40.dp),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) {
                    Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        if (voiceMode) "ВЫКЛЮЧИТЬ ГОЛОСОВОЙ РЕЖИМ" else "АКТИВИРОВАТЬ ГАРУСА",
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1
                    )
                }
            }
        }
        if (showImageEditor && editedImage != null) {
            val previewBitmap = editedImage!!
            AlertDialog(
                onDismissRequest = { if (!savingImage) showImageEditor = false },
                title = { Text("Редактор изображений") },
                text = {
                    Column(
                        Modifier.fillMaxWidth()
                            .heightIn(max = 520.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Image(
                            bitmap = previewBitmap.asImageBitmap(),
                            contentDescription = "Предпросмотр изображения",
                            modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp),
                            contentScale = ContentScale.Fit
                        )
                        Text(
                            "Обработка выполняется локально на телефоне. Можно поворачивать, отражать, кадрировать и применять фильтры.",
                            color = Color.LightGray,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "Размер: ${previewBitmap.width} × ${previewBitmap.height}",
                            color = Color.LightGray,
                            style = MaterialTheme.typography.labelSmall
                        )
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            OutlinedButton(
                                onClick = { transformEditedImage { ImageTools.rotate90(it) } },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) { Text("Поворот", style = MaterialTheme.typography.labelSmall) }
                            OutlinedButton(
                                onClick = { transformEditedImage { ImageTools.mirror(it) } },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) { Text("Отразить", style = MaterialTheme.typography.labelSmall) }
                            OutlinedButton(
                                onClick = { transformEditedImage { ImageTools.cropSquare(it) } },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) { Text("Квадрат", style = MaterialTheme.typography.labelSmall) }
                        }
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            OutlinedButton(
                                onClick = { transformEditedImage { ImageTools.grayscale(it) } },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) { Text("Ч/Б", style = MaterialTheme.typography.labelSmall) }
                            OutlinedButton(
                                onClick = { transformEditedImage { ImageTools.sepia(it) } },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) { Text("Сепия", style = MaterialTheme.typography.labelSmall) }
                            OutlinedButton(
                                onClick = {
                                    originalImage?.let { source ->
                                        editedImage = source.copy(Bitmap.Config.ARGB_8888, true)
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) { Text("Сброс", style = MaterialTheme.typography.labelSmall) }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !savingImage,
                        onClick = {
                            val bitmapToSave = editedImage ?: return@TextButton
                            scope.launch {
                                savingImage = true
                                try {
                                    withContext(Dispatchers.IO) {
                                        ImageTools.saveToGallery(context, bitmapToSave)
                                    }
                                    modelMessage = "Изображение сохранено в Pictures/Garus."
                                    showImageEditor = false
                                } catch (error: Exception) {
                                    modelMessage = "Не удалось сохранить изображение: ${error.message ?: "ошибка"}"
                                } finally {
                                    savingImage = false
                                }
                            }
                        }
                    ) { Text(if (savingImage) "Сохраняю…" else "Сохранить") }
                },
                dismissButton = {
                    TextButton(onClick = { showImageEditor = false }, enabled = !savingImage) {
                        Text("Закрыть")
                    }
                }
            )
        }
        if (showAdultConfirmation) {
            AlertDialog(
                onDismissRequest = { showAdultConfirmation = false },
                title = { Text("Подтверждение режима 18+") },
                text = {
                    Text("Подтверди, что тебе исполнилось 18 лет. Режим предназначен для художественных историй только о вымышленных совершеннолетних персонажах и при взаимном согласии. Запросы о несовершеннолетних, реальных людях или сексуальном насилии не поддерживаются. Подтверждение возраста выполняется самостоятельно и не является проверкой личности.")
                },
                confirmButton = {
                    TextButton(onClick = {
                        adultMode = true
                        prefs.edit().putBoolean("adult_mode_enabled", true).apply()
                        showAdultConfirmation = false
                    }) { Text("Мне есть 18 лет") }
                },
                dismissButton = {
                    TextButton(onClick = { showAdultConfirmation = false }) { Text("Отмена") }
                }
            )
        }
        if (showAppAccessSettings) {
            AlertDialog(
                onDismissRequest = { showAppAccessSettings = false },
                title = { Text("Доступ Гаруса к приложениям") },
                text = {
                    Column {
                        Text(
                            "Отметь приложения, интерфейс которых Гарус сможет читать и которыми сможет управлять по твоим командам. Системные ограничения и защищённые экраны остаются под контролем Android.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(Modifier.height(8.dp))
                        LazyColumn(Modifier.heightIn(max = 360.dp)) {
                            items(installedApps, key = { it.packageName }) { app ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Checkbox(
                                        checked = app.packageName in selectedApps,
                                        onCheckedChange = { checked ->
                                            val next = if (checked) selectedApps + app.packageName
                                                else selectedApps - app.packageName
                                            selectedApps = next
                                            GarusAppAccess.saveSelectedPackages(context, next)
                                        }
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(app.label, color = Color.White)
                                        Text(app.packageName, color = Color.LightGray, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showAppAccessSettings = false }) { Text("Готово") }
                }
            )
        }
    }
}

object JarvisApi {
    suspend fun chat(message: String, memory: String?): String = withContext(Dispatchers.IO) {
        post("/chat", org.json.JSONObject().put("message", message).put("memory", memory ?: ""))
    }

    suspend fun search(query: String): String = withContext(Dispatchers.IO) {
        val result = org.json.JSONObject(post("/search", org.json.JSONObject().put("query", query)))
        val items = result.optJSONArray("results") ?: org.json.JSONArray()
        if (items.length() == 0) "Ничего не найдено." else buildString {
            for (i in 0 until minOf(items.length(), 5)) {
                val item = items.getJSONObject(i)
                append("• ").append(item.optString("title")).append("\n")
                append(item.optString("content")).append("\n")
                append(item.optString("url")).append("\n\n")
            }
        }
    }

    fun canUseConfiguredServer(): Boolean =
        !(BuildConfig.BASE_URL.contains("10.0.2.2") && !isEmulator())

    private fun isEmulator(): Boolean =
        android.os.Build.FINGERPRINT.startsWith("generic") ||
            android.os.Build.MODEL.contains("Emulator", true) ||
            android.os.Build.MODEL.contains("Android SDK", true) ||
            android.os.Build.PRODUCT.contains("sdk", true)

    private fun post(path: String, body: org.json.JSONObject): String {
        // 10.0.2.2 is an emulator-only host alias. On a real phone this would
        // otherwise stall every non-local question for the old 15s connect timeout.
        if (BuildConfig.BASE_URL.contains("10.0.2.2") && !isEmulator()) {
            throw IllegalStateException("Серверный адрес 10.0.2.2 работает только в эмуляторе. Загрузите офлайн-модель или укажите адрес своего сервера.")
        }
        val url = java.net.URL("${BuildConfig.BASE_URL}$path")
        val connection = (url.openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 3500
            readTimeout = 12000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        connection.outputStream.use { it.write(body.toString().toByteArray()) }
        val responseCode = connection.responseCode
        val stream = if (responseCode in 200..299) connection.inputStream else connection.errorStream
        val response = stream.bufferedReader().use { it.readText() }
        connection.disconnect()
        if (responseCode !in 200..299) throw IllegalStateException(response)
        return if (path == "/chat") org.json.JSONObject(response).optString("answer", "Не получил ответ.")
        else response
    }
}
