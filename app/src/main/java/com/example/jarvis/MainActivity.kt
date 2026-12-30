package com.example.jarvis

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.ui.window.Dialog
import androidx.compose.runtime.*
import androidx.compose.animation.core.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    private lateinit var neuralVoice: GarusNeuralVoice
    private val neuralVoiceReady = mutableStateOf(false)
    private val neuralVoiceStatus = mutableStateOf("Голосовая модель: подготовка…")
    private val speechModelReady = mutableStateOf(false)
    private val speechModelStatus = mutableStateOf("Русское распознавание: подготовка…")
    private val voiceInitializationComplete = mutableStateOf(false)
    private var onRecognized: ((String) -> Unit)? = null
    private var onPartialRecognized: ((String) -> Unit)? = null
    private var onSpeechState: ((String) -> Unit)? = null
    private var backgroundStartPending = false
    private val commandEngine by lazy(LazyThreadSafetyMode.NONE) { JarvisCommandEngine(this) }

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
        neuralVoice = GarusNeuralVoice(applicationContext)
        // Load speech components sequentially. Initializing Vosk, Piper and Qwen
        // simultaneously can starve the microphone and exhaust memory on phones.
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { offlineSpeech.prepare() }
                .onSuccess {
                    runOnUiThread {
                        speechModelReady.value = true
                        speechModelStatus.value = "Русская речь готова · офлайн"
                    }
                }
                .onFailure { error ->
                    runOnUiThread {
                        speechModelReady.value = false
                        speechModelStatus.value = "Ошибка русской речи: ${error.message ?: "неизвестная ошибка"}"
                    }
                    android.util.Log.e("GARUS-ASR", "Could not preload Russian model", error)
                }

            kotlinx.coroutines.delay(300)
            runCatching { neuralVoice.prepareIfInstalled() }
                .onSuccess {
                    runOnUiThread {
                        neuralVoiceReady.value = neuralVoice.isReady
                        neuralVoiceStatus.value = if (neuralVoice.isReady) "Голос Тени готов · офлайн"
                            else "Голосовая модель найдена, но движок не запущен."
                        voiceInitializationComplete.value = true
                    }
                }
                .onFailure { error ->
                    runOnUiThread {
                        neuralVoiceReady.value = false
                        neuralVoiceStatus.value = "Ошибка голоса: ${error.message ?: "неизвестная ошибка"}"
                        voiceInitializationComplete.value = true
                    }
                    android.util.Log.e("GARUS-TTS", "Could not initialize bundled voice", error)
                }
        }
        setContent { JarvisScreen(
            voiceController = neuralVoice,
            voiceModelReady = neuralVoiceReady.value,
            voiceModelStatus = neuralVoiceStatus.value,
            speechModelReady = speechModelReady.value,
            speechModelStatus = speechModelStatus.value,
            voiceInitializationComplete = voiceInitializationComplete.value,
            downloadVoice = {
                lifecycleScope.launch {
                    try {
                        neuralVoice.downloadAndPrepare { status -> runOnUiThread { neuralVoiceStatus.value = status } }
                        neuralVoiceReady.value = neuralVoice.isReady
                    } catch (e: Exception) {
                        neuralVoiceStatus.value = "Ошибка установки голоса: ${e.message ?: "неизвестная ошибка"}"
                    }
                }
            },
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
        if (::neuralVoice.isInitialized && neuralVoice.isReady) {
            lifecycleScope.launch {
                val result = runCatching { neuralVoice.speak(text) }
                if (result.isSuccess) {
                    onComplete()
                } else {
                    android.util.Log.e("GARUS-TTS", "Neural voice failed; using Android TTS", result.exceptionOrNull())
                    speakWithSystemTts(text, onComplete)
                }
            }
            return
        }
        speakWithSystemTts(text, onComplete)
    }

    private fun speakWithSystemTts(text: String, onComplete: () -> Unit) {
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
        commandEngine.execute(raw)

    override fun onDestroy() {
        offlineSpeech.stop()
        tts?.stop()
        tts?.shutdown()
        if (::neuralVoice.isInitialized) neuralVoice.close()
        super.onDestroy()
    }
}

@Composable
private fun StatusPill(label: String, value: String, ready: Boolean, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        color = if (ready) Color(0xFF12392F) else Color(0xFF332B20),
        shape = RoundedCornerShape(9.dp)
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
            Text(label, color = Color(0xFF9BB4C7), style = MaterialTheme.typography.labelSmall)
            Text(
                value,
                color = if (ready) Color(0xFF8BE0B0) else Color(0xFFFFD18A),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JarvisScreen(
    voiceController: GarusNeuralVoice,
    voiceModelReady: Boolean,
    voiceModelStatus: String,
    speechModelReady: Boolean,
    speechModelStatus: String,
    voiceInitializationComplete: Boolean,
    downloadVoice: () -> Unit,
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
    var modelMessage by remember { mutableStateOf("Встроенная языковая модель Тени проверяется…") }
    val installedApps = remember { GarusAppAccess.installedApps(context) }
    GarusAppAccess.ensureDefaultPackages(context, installedApps.map { it.packageName }.toSet())
    var selectedApps by remember { mutableStateOf(GarusAppAccess.selectedPackages(context)) }
    var showAppAccessSettings by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    // The GGUF is bundled in the APK and copied into private storage on first launch.
    LaunchedEffect(voiceInitializationComplete) {
        if (!voiceInitializationComplete) return@LaunchedEffect
        modelReady = offlineLlm.isModelDownloaded()
        if (modelReady) {
            modelMessage = "Устанавливаю встроенную офлайн-модель…"
            val warmup = runCatching { withContext(Dispatchers.IO) { offlineLlm.prepare() } }
            modelMessage = if (warmup.isSuccess) "Встроенная офлайн-модель готова. Интернет не требуется."
                else "Не удалось запустить встроенную модель: ${warmup.exceptionOrNull()?.message ?: "ошибка памяти"}"
        } else {
            modelMessage = "В APK отсутствует языковая модель. Эта сборка не является полностью автономной."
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
    val lines = remember { mutableStateListOf(ChatLine("Тень", "Здравствуйте. Я Тень. Чем могу помочь?")) }
    val chatListState = androidx.compose.foundation.lazy.rememberLazyListState()

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) chatListState.animateScrollToItem(lines.lastIndex)
    }

    fun say(text: String) {
        stopListening()
        listening = false
        asrPartial = ""
        asrStatus = "Тень отвечает…"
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
            lines.add(ChatLine("Тень", commandAnswer))
            say(commandAnswer)
            return
        }
        // Imperative phone-control requests must never be sent to the tiny chat model.
        // They are either handled by the deterministic command engine or reported as unsupported.
        val actionText = text.lowercase(Locale("ru", "RU")).trim()
        val looksLikePhoneAction = listOf(
            "открой ", "открыть ", "запусти ", "запустить ", "включи ", "выключи ",
            "перейди в ", "зайди в ", "отправь ", "позвони ", "набери ",
            "громкость", "звук ", "поставь будильник", "поставь таймер",
            "нажми ", "кликни ", "выбери ", "прокрути ", "пролистай ",
            "сделай скриншот", "назад", "домой"
        ).any { actionText.startsWith(it) }
        if (looksLikePhoneAction) {
            val answer = "Пока не умею выполнить эту команду. Попробуйте назвать действие и приложение точнее или скажите «список приложений»."
            lines.add(ChatLine("Тень", answer))
            say(answer)
            return
        }
        val rememberPrefix = listOf("запомни ", "запомни: ", "remember ")
            .firstOrNull { text.lowercase().startsWith(it) }
        if (rememberPrefix != null) {
            val memory = text.drop(rememberPrefix.length).trim()
            prefs.edit().putString("user_note", memory).apply()
            val answer = "Запомнил: $memory"
            lines.add(ChatLine("Тень", answer))
            say(answer)
            return
        }
        if (text.lowercase().contains("что ты помнишь") || text.lowercase().contains("что ты запомнил")) {
            val memory = prefs.getString("user_note", null)
            val answer = memory?.let { "Я помню: $it" } ?: "Пока у меня нет сохранённых заметок."
            lines.add(ChatLine("Тень", answer))
            say(answer)
            return
        }
        val offlineAnswer = OfflineAssistant(context).reply(text, prefs.getString("user_note", null))
        if (offlineAnswer != null) {
            if (offlineAnswer == "__CLEAR_MEMORY__") {
                prefs.edit().remove("user_note").apply()
            }
            val answer = if (offlineAnswer == "__CLEAR_MEMORY__") "Локальную заметку удалил." else offlineAnswer
            lines.add(ChatLine("Тень", answer))
            say(answer)
            return
        }
        scope.launch {
            busy = true
            try {
                val isSearch = text.lowercase().startsWith("найди ") ||
                    text.lowercase().startsWith("поищи ") ||
                    text.lowercase().startsWith("поиск ")
                val answer = if (offlineLlm.isModelDownloaded()) {
                    modelMessage = "Тень обрабатывает запрос локально…"
                    val history = lines.dropLast(1).takeLast(6).joinToString("\n") { line ->
                        (if (line.from == "Вы") "Пользователь" else "Тень") + ": " + line.text
                    }.takeLast(900)
                    val normalizedPrompt = text.lowercase()
                    val deepReasoning = text.length > 140 || listOf(
                        "объясни", "почему", "сравни", "проанализируй", "разбери",
                        "составь план", "спланируй", "реши задачу", "докажи",
                        "пошагово", "в чём разница", "какие причины"
                    ).any { normalizedPrompt.contains(it) }
                    offlineLlm.reply(text, history, deepReasoning)
                } else if (!JarvisApi.canUseConfiguredServer()) {
                    if (isSearch) {
                        "Интернет-поиск не настроен. Укажи адрес своего сервера или подключи локальную модель."
                    } else {
                        "В этой сборке не найдена встроенная модель Qwen3. Установи полную автономную сборку заново."
                    }
                } else if (isSearch) {
                    JarvisApi.search(text.substringAfter(" ").trim())
                } else {
                    JarvisApi.chat(text, prefs.getString("user_note", null))
                }
                modelMessage = if (offlineLlm.isModelDownloaded()) "Локальная модель готова." else modelMessage
                lines.add(ChatLine("Тень", answer))
                say(answer)
            } catch (e: Exception) {
                val message = if (offlineLlm.isModelDownloaded()) {
                    "Не удалось получить ответ от локальной модели: ${e.message ?: "ошибка загрузки или памяти"}. Проверь свободную память и перезапусти Тень."
                } else {
                    OfflineAssistant(context).reply(text, prefs.getString("user_note", null))
                        ?: "Свободный диалог недоступен: встроенная модель Qwen3 не найдена. Установи полную автономную сборку заново."
                }
                modelMessage = message
                lines.add(ChatLine("Тень", message))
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
                    lines.add(ChatLine("Тень", reply))
                    say(reply)
                    return@listen
                }

                if (phrase.isNotBlank() && voiceMode) {
                    asrStatus = "Распознано: $phrase"
                    val lower = phrase.lowercase(Locale("ru", "RU"))
                        .replace(Regex("(?<![а-яё])(?:тени|тэн|тен)(?![а-яё])"), "тень")
            
                    if (lower.contains("стоп прослушивание") ||
                        lower.contains("выключись тень") ||
                        lower.contains("тень выключись")) {
                        voiceMode = false
                        wakeWordHeard = false
                        listening = false
                        val reply = "Режим голосовой активации выключен."
                        lines.add(ChatLine("Тень", reply))
                        say(reply)
                        return@listen
                    }

                    if (!wakeWordHeard) {
                        val activation = Regex("(?<![а-яё])(?:тени|тень|тэн|тен)(?![а-яё])")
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
                                lines.add(ChatLine("Тень", reply))
                                say(reply)
                            }
                        } else {
                            asrStatus = "Услышал «$phrase», но жду ключевое слово «Тень»."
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
            Column(Modifier.fillMaxSize().padding(padding).imePadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("ТЕНЬ", style = MaterialTheme.typography.titleLarge, color = Color(0xFF71D5FF))
                        Text("ОФЛАЙН-ПОМОЩНИК", color = Color.LightGray, style = MaterialTheme.typography.labelSmall)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Surface(
                            color = if (voiceMode) Color(0xFF123D50) else Color(0xFF17283A),
                            shape = RoundedCornerShape(20.dp)
                        ) {
                            Text(
                                if (voiceMode) "● СЛУШАЮ" else "○ ОЖИДАНИЕ",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                color = if (voiceMode) Color(0xFF78D8FF) else Color.LightGray,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        IconButton(onClick = { showSettings = true }) {
                            Icon(Icons.Default.Settings, contentDescription = "Настройки Тени", tint = Color(0xFF71D5FF))
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = Color(0xFF0D1C2C),
                    shape = RoundedCornerShape(12.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF1C3B54))
                ) {
                    Column(Modifier.padding(horizontal = 9.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            StatusPill("ИИ", if (modelReady) "ВСТРОЕН" else "НЕТ МОДЕЛИ", modelReady, Modifier.weight(1f))
                            StatusPill("РЕЧЬ", if (speechModelReady) "ГОТОВА" else if (speechModelStatus.startsWith("Ошибка")) "ОШИБКА" else "ЗАГРУЗКА", speechModelReady, Modifier.weight(1f))
                            StatusPill("ГОЛОС", if (voiceModelReady) "ГОТОВ" else if (voiceModelStatus.startsWith("Ошибка")) "ОШИБКА" else "ЗАГРУЗКА", voiceModelReady, Modifier.weight(1f))
                        }
                        Text(
                            when {
                                !speechModelReady -> speechModelStatus
                                !voiceModelReady -> voiceModelStatus
                                else -> modelMessage
                            },
                            color = Color.LightGray,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 2
                        )
                    }
                }
                Spacer(Modifier.height(7.dp))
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
                    if (voiceMode && !wakeWordHeard) "Скажи «Тень», чтобы активировать" else if (voiceMode) "Тень слушает команду" else "Голосовой режим выключен",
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
                Spacer(Modifier.height(3.dp))
                LazyColumn(state = chatListState, modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(lines) { line ->
                        val isJarvis = line.from == "Тень"
                        Column(
                            Modifier.fillMaxWidth().background(
                                if (isJarvis) Color(0xFF10263B) else Color(0xFF1A3448),
                                RoundedCornerShape(14.dp)
                            ).padding(8.dp)
                        ) {
                            Text(line.from, color = Color(0xFF71D5FF), style = MaterialTheme.typography.labelSmall)
                            Text(line.text, color = Color.White, style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp))
                        }
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = input, onValueChange = { input = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("Скажи или напиши команду…", style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp)) },
                        maxLines = 2,
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp)
                    )
                    IconButton(onClick = { addUser(input) }, enabled = input.isNotBlank()) {
                        Icon(Icons.Default.Send, contentDescription = "Отправить", tint = Color(0xFF71D5FF))
                    }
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
                        if (voiceMode) "ВЫКЛЮЧИТЬ ГОЛОСОВОЙ РЕЖИМ" else "АКТИВИРОВАТЬ ТЕНЬ",
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1
                    )
                }
            }
        }
        if (showSettings) {
            SettingsPanel(
                prefs = prefs,
                voice = voiceController,
                previewVoice = { phrase -> speak(phrase) {} },
                installedAppChoices = installedApps.map { "${it.label} · ${it.packageName}" },
                onClose = { showSettings = false }
            )
        }
        if (showAppAccessSettings) {
            AlertDialog(
                onDismissRequest = { showAppAccessSettings = false },
                title = { Text("Доступ Тени к приложениям") },
                text = {
                    Column {
                        Text(
                            "По умолчанию выбраны установленные приложения, чтобы голосовое управление работало сразу после включения службы Android. Сними отметку с приложений, к которым не нужно давать доступ. Системные ограничения и защищённые экраны остаются под контролем Android.",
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


private data class EditableAlias(val phrase: String, val target: String)

@Composable
private fun SettingsPanel(
    prefs: android.content.SharedPreferences,
    voice: GarusNeuralVoice,
    previewVoice: (String) -> Unit,
    installedAppChoices: List<String>,
    onClose: () -> Unit
) {
    var pitch by remember { mutableFloatStateOf(prefs.getFloat("voice_pitch", 0.82f).coerceIn(0.70f, 1.25f)) }
    var speed by remember { mutableFloatStateOf(prefs.getFloat("voice_speed", 1.0f).coerceIn(0.75f, 1.35f)) }
    var roughness by remember { mutableFloatStateOf(prefs.getFloat("voice_roughness", 1.20f).coerceIn(0.8f, 1.8f)) }
    var electronic by remember { mutableFloatStateOf(prefs.getFloat("voice_electronic", 0.45f).coerceIn(0f, 1f)) }
    var modulation by remember { mutableFloatStateOf(prefs.getFloat("voice_modulation", 0.04f).coerceIn(0f, 0.12f)) }
    var audioPlayer by remember { mutableStateOf(prefs.getString("default_audio_player", "").orEmpty()) }
    var videoPlayer by remember { mutableStateOf(prefs.getString("default_video_player", "").orEmpty()) }
    var audioMenu by remember { mutableStateOf(false) }
    var videoMenu by remember { mutableStateOf(false) }
    val commandAliases = remember {
        mutableStateListOf<EditableAlias>().apply {
            val saved = runCatching { org.json.JSONArray(prefs.getString("custom_command_aliases", "[]")) }.getOrNull()
            if (saved != null) for (i in 0 until saved.length()) {
                val item = saved.optJSONObject(i) ?: continue
                add(EditableAlias(item.optString("phrase"), item.optString("target")))
            }
        }
    }
    val appAliases = remember {
        mutableStateListOf<EditableAlias>().apply {
            val saved = runCatching { org.json.JSONObject(prefs.getString("custom_app_aliases", "{}")) }.getOrNull()
            if (saved != null) saved.keys().forEach { key -> add(EditableAlias(key, saved.optString(key))) }
        }
    }
    val pronunciationAliases = remember {
        mutableStateListOf<EditableAlias>().apply {
            val saved = runCatching { org.json.JSONObject(prefs.getString("voice_pronunciations", "{}")) }.getOrNull()
            if (saved != null) saved.keys().forEach { key -> add(EditableAlias(key, saved.optString(key))) }
        }
    }
    var newPronunciation by remember { mutableStateOf("") }
    var newPronouncedText by remember { mutableStateOf("") }
    var newCommand by remember { mutableStateOf("") }
    var newCommandTarget by remember { mutableStateOf("") }
    var newAppAlias by remember { mutableStateOf("") }
    var newAppTarget by remember { mutableStateOf("") }

    fun saveCommands() {
        val array = org.json.JSONArray()
        commandAliases.filter { it.phrase.isNotBlank() && it.target.isNotBlank() }.forEach {
            array.put(org.json.JSONObject().put("phrase", it.phrase.trim()).put("target", it.target.trim()))
        }
        prefs.edit().putString("custom_command_aliases", array.toString()).apply()
    }
    fun saveAppAliases() {
        val json = org.json.JSONObject()
        appAliases.filter { it.phrase.isNotBlank() && it.target.isNotBlank() }.forEach {
            json.put(it.phrase.trim(), it.target.trim())
        }
        prefs.edit().putString("custom_app_aliases", json.toString()).apply()
    }
    fun savePronunciations() {
        val json = org.json.JSONObject()
        pronunciationAliases.filter { it.phrase.isNotBlank() && it.target.isNotBlank() }.forEach {
            json.put(it.phrase.trim(), it.target.trim())
        }
        prefs.edit().putString("voice_pronunciations", json.toString()).apply()
    }

    Dialog(onDismissRequest = onClose) {
        Surface(
            modifier = Modifier.fillMaxWidth().heightIn(max = 720.dp),
            color = Color(0xFF0B1929),
            shape = RoundedCornerShape(20.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF28506B))
        ) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("НАСТРОЙКИ ТЕНИ", color = Color(0xFF71D5FF), style = MaterialTheme.typography.titleLarge)
                        Text("Голос · команды · названия приложений", color = Color.LightGray, style = MaterialTheme.typography.labelSmall)
                    }
                    TextButton(onClick = onClose) { Text("Закрыть") }
                }
                HorizontalDivider(color = Color(0xFF28506B))
                Text("ГОЛОС", color = Color(0xFF71D5FF), style = MaterialTheme.typography.titleMedium)
                Text("Высота / глубина голоса · ${String.format(Locale.US, "%.2f", pitch)}", color = Color.White)
                Slider(value = pitch, onValueChange = {
                    pitch = it
                    voice.setVoiceProfile(pitch, speed, roughness, electronic, modulation)
                    prefs.edit().putFloat("voice_pitch", pitch).apply()
                }, valueRange = 0.70f..1.25f)
                Text("Скорость речи · ${String.format(Locale.US, "%.2f", speed)}", color = Color.White)
                Slider(value = speed, onValueChange = {
                    speed = it
                    voice.setVoiceProfile(pitch, speed, roughness, electronic, modulation)
                    prefs.edit().putFloat("voice_speed", speed).apply()
                }, valueRange = 0.75f..1.35f)
                Text("Грубость / насыщенность · ${String.format(Locale.US, "%.2f", roughness)}", color = Color.White)
                Slider(value = roughness, onValueChange = {
                    roughness = it
                    voice.setVoiceProfile(pitch, speed, roughness, electronic, modulation)
                    prefs.edit().putFloat("voice_roughness", roughness).apply()
                }, valueRange = 0.8f..1.8f)
                Text("Электронный эффект · ${String.format(Locale.US, "%.0f%%", electronic * 100f)}", color = Color.White)
                Slider(value = electronic, onValueChange = {
                    electronic = it
                    voice.setVoiceProfile(pitch, speed, roughness, electronic, modulation)
                    prefs.edit().putFloat("voice_electronic", electronic).apply()
                }, valueRange = 0f..1f)
                Text("Модуляция голоса · ${String.format(Locale.US, "%.0f%%", modulation * 100f)}", color = Color.White)
                Slider(value = modulation, onValueChange = {
                    modulation = it
                    voice.setVoiceProfile(pitch, speed, roughness, electronic, modulation)
                    prefs.edit().putFloat("voice_modulation", modulation).apply()
                }, valueRange = 0f..0.12f)
                OutlinedButton(onClick = {
                    voice.setVoiceProfile(pitch, speed, roughness, electronic, modulation)
                    previewVoice("Проверка голоса. Я Тень. Сейчас вы слышите выбранные параметры моего голоса.")
                }) { Text("Прослушать голос") }

                HorizontalDivider(color = Color(0xFF28506B))
                Text("ПРОИЗНОШЕНИЕ И УДАРЕНИЯ", color = Color(0xFF71D5FF), style = MaterialTheme.typography.titleMedium)
                Text("Задай собственное произношение для слов, в которых голос ошибается. Для обозначения ударения можно использовать знак ´: например, «звонит» → «звони́т».", color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
                pronunciationAliases.forEachIndexed { index, item ->
                    Column(Modifier.fillMaxWidth().background(Color(0xFF10263B), RoundedCornerShape(10.dp)).padding(8.dp)) {
                        OutlinedTextField(
                            value = item.phrase,
                            onValueChange = { pronunciationAliases[index] = item.copy(phrase = it); savePronunciations() },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Исходное слово или фраза") },
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = item.target,
                            onValueChange = { pronunciationAliases[index] = item.copy(target = it); savePronunciations() },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Как произносить") },
                            singleLine = true
                        )
                        TextButton(onClick = { pronunciationAliases.removeAt(index); savePronunciations() }) { Text("Удалить правило") }
                    }
                }
                OutlinedTextField(value = newPronunciation, onValueChange = { newPronunciation = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Слово с ошибочным ударением") }, singleLine = true)
                OutlinedTextField(value = newPronouncedText, onValueChange = { newPronouncedText = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Правильное произношение") }, singleLine = true)
                Button(
                    onClick = {
                        if (newPronunciation.isNotBlank() && newPronouncedText.isNotBlank()) {
                            pronunciationAliases.add(EditableAlias(newPronunciation.trim(), newPronouncedText.trim()))
                            savePronunciations()
                            newPronunciation = ""; newPronouncedText = ""
                        }
                    },
                    enabled = newPronunciation.isNotBlank() && newPronouncedText.isNotBlank()
                ) { Text("Добавить правило произношения") }

                HorizontalDivider(color = Color(0xFF28506B))
                Text("ОСНОВНЫЕ МЕДИАПЛЕЕРЫ", color = Color(0xFF71D5FF), style = MaterialTheme.typography.titleMedium)
                Text("Команды управления передаются активному медиаплееру Android. Если воспроизведение не запущено, Тень откроет выбранное приложение.", color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
                Text("Основной аудиоплеер", color = Color.White)
                Box {
                    OutlinedButton(onClick = { audioMenu = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(installedAppChoices.firstOrNull { it.substringAfter(" · ", "") == audioPlayer }
                            ?: if (audioPlayer.isBlank()) "Автоматический выбор" else audioPlayer)
                    }
                    DropdownMenu(expanded = audioMenu, onDismissRequest = { audioMenu = false }) {
                        DropdownMenuItem(text = { Text("Автоматический выбор") }, onClick = {
                            audioPlayer = ""
                            prefs.edit().remove("default_audio_player").apply()
                            audioMenu = false
                        })
                        installedAppChoices.forEach { choice ->
                            DropdownMenuItem(text = { Text(choice) }, onClick = {
                                audioPlayer = choice.substringAfter(" · ", choice)
                                prefs.edit().putString("default_audio_player", audioPlayer).apply()
                                audioMenu = false
                            })
                        }
                    }
                }
                Text("Основной видеоплеер", color = Color.White)
                Box {
                    OutlinedButton(onClick = { videoMenu = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(installedAppChoices.firstOrNull { it.substringAfter(" · ", "") == videoPlayer }
                            ?: if (videoPlayer.isBlank()) "Автоматический выбор" else videoPlayer)
                    }
                    DropdownMenu(expanded = videoMenu, onDismissRequest = { videoMenu = false }) {
                        DropdownMenuItem(text = { Text("Автоматический выбор") }, onClick = {
                            videoPlayer = ""
                            prefs.edit().remove("default_video_player").apply()
                            videoMenu = false
                        })
                        installedAppChoices.forEach { choice ->
                            DropdownMenuItem(text = { Text(choice) }, onClick = {
                                videoPlayer = choice.substringAfter(" · ", choice)
                                prefs.edit().putString("default_video_player", videoPlayer).apply()
                                videoMenu = false
                            })
                        }
                    }
                }

                HorizontalDivider(color = Color(0xFF28506B))
                Text("СВОИ КОМАНДЫ", color = Color(0xFF71D5FF), style = MaterialTheme.typography.titleMedium)
                Text("Добавь фразу, которую будешь произносить, и приложение, которое нужно открыть. Например: «запусти игру» → Mobile Legends.", color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
                commandAliases.forEachIndexed { index, item ->
                    Column(Modifier.fillMaxWidth().background(Color(0xFF10263B), RoundedCornerShape(10.dp)).padding(8.dp)) {
                        OutlinedTextField(
                            value = item.phrase,
                            onValueChange = { commandAliases[index] = item.copy(phrase = it); saveCommands() },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Голосовая команда") },
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = item.target,
                            onValueChange = { commandAliases[index] = item.copy(target = it); saveCommands() },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Название приложения") },
                            supportingText = { Text("Можно указать название или package ID", color = Color.LightGray) },
                            singleLine = true
                        )
                        TextButton(onClick = { commandAliases.removeAt(index); saveCommands() }) { Text("Удалить команду") }
                    }
                }
                OutlinedTextField(value = newCommand, onValueChange = { newCommand = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Новая команда") }, singleLine = true)
                OutlinedTextField(value = newCommandTarget, onValueChange = { newCommandTarget = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Открываемое приложение") }, supportingText = { Text("Установленные: " + installedAppChoices.take(12).joinToString(", "), color = Color.LightGray) })
                Button(
                    onClick = {
                        if (newCommand.isNotBlank() && newCommandTarget.isNotBlank()) {
                            commandAliases.add(EditableAlias(newCommand.trim(), newCommandTarget.trim()))
                            saveCommands()
                            newCommand = ""; newCommandTarget = ""
                        }
                    },
                    enabled = newCommand.isNotBlank() && newCommandTarget.isNotBlank()
                ) { Text("Добавить команду") }

                HorizontalDivider(color = Color(0xFF28506B))
                Text("НАЗВАНИЯ ПРИЛОЖЕНИЙ", color = Color(0xFF71D5FF), style = MaterialTheme.typography.titleMedium)
                Text("Добавь удобное имя или вариант произношения. Например, «легенда» → Mobile Legends.", color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
                appAliases.forEachIndexed { index, item ->
                    Column(Modifier.fillMaxWidth().background(Color(0xFF10263B), RoundedCornerShape(10.dp)).padding(8.dp)) {
                        OutlinedTextField(value = item.phrase, onValueChange = { appAliases[index] = item.copy(phrase = it); saveAppAliases() }, modifier = Modifier.fillMaxWidth(), label = { Text("Как Тень должен услышать") }, singleLine = true)
                        OutlinedTextField(value = item.target, onValueChange = { appAliases[index] = item.copy(target = it); saveAppAliases() }, modifier = Modifier.fillMaxWidth(), label = { Text("Настоящее название приложения / package ID") }, singleLine = true)
                        TextButton(onClick = { appAliases.removeAt(index); saveAppAliases() }) { Text("Удалить название") }
                    }
                }
                OutlinedTextField(value = newAppAlias, onValueChange = { newAppAlias = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Новое произношение / имя") }, singleLine = true)
                OutlinedTextField(value = newAppTarget, onValueChange = { newAppTarget = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Установленное приложение или package ID") }, supportingText = { Text("Примеры: Mobile Legends, com.mobile.legends", color = Color.LightGray) })
                Button(
                    onClick = {
                        if (newAppAlias.isNotBlank() && newAppTarget.isNotBlank()) {
                            appAliases.add(EditableAlias(newAppAlias.trim(), newAppTarget.trim()))
                            saveAppAliases()
                            newAppAlias = ""; newAppTarget = ""
                        }
                    },
                    enabled = newAppAlias.isNotBlank() && newAppTarget.isNotBlank()
                ) { Text("Добавить название") }
                Text("Настройки сохраняются на телефоне и работают офлайн.", color = Color(0xFF8BE0B0), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
