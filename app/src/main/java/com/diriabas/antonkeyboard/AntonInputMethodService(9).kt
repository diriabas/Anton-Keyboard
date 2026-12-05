
package com.diriabas.antonkeyboard

import android.inputmethodservice.InputMethodService
import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.content.ClipboardManager
import android.content.Context
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.text.InputType
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.os.Vibrator
import android.os.VibrationEffect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.Gravity
import android.view.textservice.TextServicesManager
import android.view.textservice.SpellCheckerSession
import android.view.textservice.TextInfo
import android.view.textservice.SuggestionsInfo
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputConnection
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import org.json.JSONArray

class AntonInputMethodService : InputMethodService() {

    /** Мягкий тактильный отклик: короткий импульс с низкой амплитудой. */
    @Suppress("DEPRECATION")
    private fun performSoftKeyboardVibration() {
        val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
        if (!vibrator.hasVibrator()) return

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(10L, 35))
            } else {
                vibrator.vibrate(10L)
            }
        } catch (_: SecurityException) {
            // Если устройство запрещает вибрацию, клавиатура продолжает работать без неё.
        }
    }

    private data class Flake(
        var x: Float,
        var y: Float,
        var radius: Float,
        var speed: Float,
        var drift: Float
    )

    private var isRussian = true
    private var isSymbols = false
    private var isEmoji = false
    private var isAI = false
    private var isSettings = false

    private var shift = false
    private var capsLock = false
    private var forceLowercaseNext = false

    private var keyboardRoot: LinearLayout? = null
    private val letterKeyButtons = mutableListOf<Pair<Button, String>>()
    private var shiftKeyButton: Button? = null

    private val voiceResultAction = "com.diriabas.antonkeyboard.VOICE_RESULT"
    private val voiceTextExtra = "voice_text"
    private val voiceLanguageExtra = "voice_language"
    private var voiceReceiverRegistered = false
    private var voiceTargetInputConnection: InputConnection? = null
    private var inKeyboardVoiceController: InKeyboardVoiceController? = null
    // Each dictation session is bound to the editor where it started.
    // Late Vosk callbacks must never write into a newly focused application.
    private var voiceSessionConnection: InputConnection? = null
    // True once a live hypothesis has already been placed in the editor.
    // The final callback must not insert the same phrase again after the app sends it.
    private var voiceLiveTextApplied = false
    private var voiceLiveTextLength = 0
    private var lastVoiceLiveText = ""
    private var voiceListening = false
    private var voiceStarting = false
    private var voiceAudioFocusRequest: android.media.AudioFocusRequest? = null
    private val voiceAudioFocusListener = android.media.AudioManager.OnAudioFocusChangeListener { }
    private var legacyVoiceAudioFocus = false
    // A Backspace-triggered recognizer shutdown must not rebuild/dismiss the IME view.
    private var suppressVoiceCloseRefresh = false

    private val voiceResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != voiceResultAction) return
            val recognizedText = intent.getStringExtra(voiceTextExtra)?.trim().orEmpty()
            if (recognizedText.isEmpty()) return

            val textToInsert = if (recognizedText.lastOrNull()?.isWhitespace() == true) {
                recognizedText
            } else {
                "$recognizedText "
            }

            // The editor connection can change while the recognition Activity is on screen.
            // Try the currently active connection first, then the one captured before launch.
            val connections = listOfNotNull(
                currentInputConnection,
                voiceTargetInputConnection
            ).distinct()
            val inserted = connections.any { connection ->
                try {
                    connection.beginBatchEdit()
                    connection.commitText(textToInsert, 1)
                } catch (_: Exception) {
                    false
                } finally {
                    try { connection.endBatchEdit() } catch (_: Exception) { }
                }
            }
            voiceTargetInputConnection = null
            if (inserted) {
                updateSuggestions()
            } else {
                Toast.makeText(
                    this@AntonInputMethodService,
                    "Речь распознана, но поле не приняло текст. Установи курсор в поле и повтори.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
    private var suggestionsRow: LinearLayout? = null
    private val suggestionUpdateHandler = Handler(Looper.getMainLooper())
    private val suggestionUpdateTask = Runnable { updateSuggestions() }
    private var spellCheckerSession: SpellCheckerSession? = null
    private var spellCheckerLocale: Locale? = null
    private var requestedSpellWord: String = ""
    private var systemSuggestions: List<String> = emptyList()
    // Keep the suggestion strip hidden throughout a Backspace sequence.
    private var suppressSuggestionsWhileDeleting = false
    // Fallback for editors (including some Huawei apps) that return no text before cursor.
    private var fallbackCurrentWord: String = ""

    private val clipboardHistory = mutableListOf<String>()
    private val maxClipboardItems = 20

    private val personalWords = mutableListOf<String>()
    // Words explicitly dismissed by the user must not be suggested or learned again.
    private val dismissedSuggestionWords = mutableSetOf<String>()
    private var autoCorrectionEnabled = true
    private var autoPunctuationSpaceEnabled = true
    private var autoCapitalizationEnabled = true

    private var selectedTheme = "dark_gray"
    private var glassTheme = false
    private var backgroundColor = Color.rgb(14, 17, 29)
    private var keyColor = Color.rgb(34, 40, 59)
    private var accentColor = Color.rgb(67, 205, 255)
    private var violetColor = Color.rgb(153, 111, 255)

    private val corrections = mapOf(
        "превет" to "привет",
        "приветт" to "привет",
        "спосибо" to "спасибо",
        "спасибоо" to "спасибо",
        "пожалуста" to "пожалуйста",
        "пажалуйста" to "пожалуйста",
        "севодня" to "сегодня",
        "сигодня" to "сегодня",
        "завтро" to "завтра",
        "кароче" to "короче",
        "щас" to "сейчас",
        "чево" to "чего",
        "чтобыы" to "чтобы",
        "здравствуйтее" to "здравствуйте",
        "извените" to "извините",
        "извеняюсь" to "извиняюсь",
        "вообщем" to "в общем",
        "потаму" to "потому",
        "пачему" to "почему",
        "сабака" to "собака",
        "кошак" to "кошка",
        "teh" to "the",
        "adn" to "and",
        "recieve" to "receive",
        "becouse" to "because",
        "definately" to "definitely",
        "seperate" to "separate",
        "thier" to "their",
        "wierd" to "weird",
        "freind" to "friend",
        "langauge" to "language",
        "wich" to "which"
    )

    private val russianWords = listOf(
        "привет", "приветик", "приветствую", "привычка", "привычный",
        "привык", "привыкнуть", "привести", "приведу", "приведёт",
        "приводить", "приводит", "привезти", "привязать", "привлечение",
        "пожалуйста", "пожалуй", "пожаловаться",
        "спасибо", "спасибо большое",
        "здравствуйте", "добро", "добрый", "доброе",
        "день", "дня", "вечер", "вечера",
        "утро", "утром", "ночь",
        "хорошо", "хороший", "хорошая",
        "отлично", "отличный",
        "сегодня", "завтра", "вчера",
        "работа", "работать", "работаю",
        "дом", "дома", "домой",
        "человек", "люди", "друг", "друзья",
        "люблю", "любимый", "любимая",
        "можно", "можешь", "могу",
        "нужно", "нужен", "нужна",
        "почему", "потому", "потом",
        "конечно", "точно", "сейчас",
        "клавиатура", "телефон", "компьютер",
        "интересно", "понятно", "правильно",
        "извини", "извините", "поздравляю"
    )

    private val englishWords = listOf(
        "hello", "help", "he", "her", "here",
        "thanks", "thank", "thankful",
        "please", "pleasant",
        "good", "great", "goodbye",
        "morning", "afternoon", "evening",
        "night", "today", "tomorrow",
        "yesterday", "time", "think",
        "thing", "there", "their",
        "this", "that", "these",
        "what", "when", "where",
        "why", "which", "who",
        "work", "working", "world",
        "wonderful", "welcome",
        "friend", "friends", "family",
        "love", "lovely", "like",
        "make", "making", "maybe",
        "message", "mobile", "music",
        "computer", "keyboard",
        "beautiful", "because",
        "before", "between", "better",
        "interesting", "important",
        "understand", "unfortunately"
    )

    private val extraRussianWords = listOf(
        "абсолютно", "автоматически", "аккуратно", "активно", "актуально",
        "анализ", "аппарат", "аргумент", "безопасность", "близко",
        "быстро", "важно", "вариант", "вместе", "возможность", "вопрос",
        "время", "всегда", "встреча", "выглядит", "говорить", "готово",
        "давно", "давай", "действительно", "делать", "деньги", "дорога",
        "достаточно", "другой", "если", "естественно", "желаю", "жизнь",
        "зависит", "закон", "замечательно", "запомнить", "здорово",
        "значит", "изменить", "изображение", "информация", "исправить",
        "кажется", "каждый", "качество", "когда", "количество", "команда",
        "конкретно", "который", "красиво", "кроме", "лучше", "любовь",
        "магазин", "маленький", "машина", "медленно", "место", "мнение",
        "может", "моменты", "много", "наверное", "надеюсь", "название",
        "написать", "настоящий", "начать", "недавно", "необходимо",
        "неправильно", "новый", "обязательно", "обычно", "объяснить",
        "общение", "оказалось", "около", "опять", "ответ", "отправить",
        "первый", "перевод", "пожалуйста", "позже", "получается",
        "помощь", "посмотреть", "последний", "почему-то", "правильно",
        "прекрасно", "приложение", "пример", "проблема", "продолжить",
        "просто", "работает", "разговор", "размер", "разница", "решение",
        "сделать", "система", "сколько", "следующий", "слово", "смотреть",
        "совершенно", "сообщение", "спокойно", "спросить", "сразу",
        "стараться", "становится", "сторона", "телефон", "теперь",
        "точный", "удобно", "уже", "улучшить", "устройство", "функция",
        "хорошо", "хотеть", "часто", "человек", "через", "чтобы", "эта", "это",
        "абонент", "абонемент", "автор", "адрес", "аккумулятор", "алгоритм",
        "английский", "аптека", "бабушка", "баланс", "банк", "батарея",
        "беседа", "билет", "благодарю", "близкий", "больше", "больница",
        "брать", "будет", "будьте", "важный", "варианты", "ваш", "ваша",
        "ввести", "ввод", "вероятно", "вернуться", "весело", "вещь",
        "включить", "внимание", "возможен", "возможно", "возникнуть",
        "войти", "вопросы", "восстановить", "впереди", "впрочем",
        "время", "всего", "второй", "выбрать", "выбор", "выглядеть",
        "выключить", "выполнить", "выше", "главное", "главный",
        "глаз", "где-то", "группа", "далее", "данные", "дата", "дверь",
        "действие", "действия", "дело", "добавить", "договор", "долго",
        "должен", "должна", "должно", "доступ", "доступно", "достаточно",
        "другие", "другими", "думаю", "единственный", "ехать", "жалко",
        "желание", "женщина", "забрать", "забыть", "завершить", "зависеть",
        "задать", "задача", "задачи", "заказ", "закрыть", "занят", "занята",
        "записать", "запрос", "затем", "зачем", "здесь", "знакомый",
        "значение", "игра", "играть", "из-за", "изменение", "изучить",
        "именно", "иметь", "иногда", "использовать", "история", "итог",
        "кажется", "какой", "какая", "какие", "какого", "какой-то",
        "карта", "карты", "класс", "клиент", "кнопка", "кнопки",
        "коллега", "комментарий", "компания", "конец", "копировать",
        "короткий", "красивый", "кстати", "купить", "курс", "легко",
        "лежит", "личный", "любой", "любые", "магазины", "максимально",
        "мама", "минута", "минуты", "мобильный", "модель", "можете",
        "можно", "мужчина", "нажать", "нажатие", "назад", "найти",
        "написал", "написала", "настройка", "настройки", "начало",
        "начинается", "наш", "наша", "неделя", "нельзя", "немного",
        "необходимость", "неплохо", "несколько", "никогда", "никуда",
        "новости", "нормально", "обновить", "обновление", "обработка",
        "обратите", "обратиться", "обратно", "обсудить", "объяснение",
        "объект", "однако", "одновременно", "ожидать", "оказаться",
        "окончательно", "операция", "оплата", "определить", "организация",
        "основной", "осталось", "остановить", "отдельно", "отличается",
        "открыть", "отличный", "отправка", "отправил", "отправила",
        "отправлено", "ошибка", "ошибки", "память", "папка", "пара",
        "пароль", "первое", "перезагрузить", "перейти", "переписка",
        "перестать", "письмо", "план", "платёж", "платформа", "плохой",
        "повторить", "подключить", "поддержка", "подобрать", "подробнее",
        "подсказка", "подсказки", "подтвердить", "пожалуйста", "позвонить",
        "познакомиться", "пока", "полезно", "получить", "помогает",
        "помогите", "понедельник", "понять", "попробовать", "порядок",
        "последовательно", "постоянно", "потерять", "почта", "проверить",
        "проверка", "приложения", "принимать", "причина", "причины",
        "программа", "программирование", "происходит", "пройти",
        "простой", "против", "процесс", "пункт", "путь", "разобраться",
        "разрешение", "разрешить", "разработка", "расположение",
        "рассказать", "рассмотрим", "расход", "регистрация", "режим",
        "результат", "результаты", "рекомендация", "решить", "рядом",
        "сайт", "самостоятельно", "свободно", "сделал", "сделала",
        "сделано", "сегодняшний", "сервис", "серьёзно", "сильный",
        "ситуация", "скажите", "скопировать", "скорость", "словарь",
        "случай", "случайно", "сначала", "собственный", "совет",
        "совместимость", "согласен", "содержание", "создать", "создание",
        "сохранить", "сохранение", "состояние", "спасибо", "список",
        "средство", "ссылка", "страница", "строка", "сумма", "существует",
        "текущий", "текущая", "технический", "технология", "тип", "только",
        "требуется", "трудно", "удалить", "удаление", "удобный",
        "установить", "установка", "условие", "успешно", "учитывать",
        "файл", "файлы", "фамилия", "форма", "хотел", "хотела",
        "хотите", "хорошего", "хорошая", "хорошие", "цена", "часть",
        "через", "чувствую", "шаг", "шаги", "экран", "электронный",
        "эффект", "является", "ясно", "язык", "языки",
    )

    private val extraEnglishWords = listOf(
        "about", "above", "account", "across", "actually", "address",
        "after", "again", "against", "almost", "already", "always",
        "another", "answer", "anything", "around", "available", "beautiful",
        "believe", "between", "build", "business", "change", "check",
        "choose", "clear", "coming", "common", "complete", "correct",
        "could", "different", "doing", "during", "early", "easy",
        "enough", "especially", "everything", "example", "experience",
        "family", "favorite", "first", "follow", "found", "friendship",
        "getting", "going", "happen", "having", "heard", "however",
        "including", "information", "inside", "instead", "keyboard",
        "language", "later", "learning", "little", "looking", "making",
        "maybe", "message", "mistake", "moment", "money", "morning",
        "nothing", "number", "often", "online", "outside", "people",
        "perhaps", "phone", "place", "please", "possible", "probably",
        "problem", "quickly", "really", "remember", "right", "screen",
        "second", "something", "sometimes", "started", "still", "system",
        "taking", "their", "there", "these", "thing", "think", "through",
        "together", "trying", "under", "until", "using", "usually",
        "version", "wanted", "watch", "which", "without", "wonderful", "would", "written"
    )

    override fun onCreate() {
        super.onCreate()
        loadClipboardHistory()
        loadKeyboardSettings()
        loadPersonalWords()
        loadTheme()

        val voiceFilter = IntentFilter(voiceResultAction)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                voiceResultReceiver,
                voiceFilter,
                Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(voiceResultReceiver, voiceFilter)
        }
        voiceReceiverRegistered = true
    }

    // Do not switch to Android's fullscreen extract editor in landscape.
    // That mode can replace or hide the app's own text-entry field while the IME is open.
    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onFinishInput() {
        // Stop the old dictation before Android switches this IME to another editor.
        // Invalidate its callbacks first so they cannot write into the next app.
        val oldConnection = voiceSessionConnection
        // Capture the most recent Vosk hypothesis before cancelling the recognizer.
        // A partial result may still be waiting in the controller's coalescing queue.
        val savedVoiceText = inKeyboardVoiceController?.snapshotText().orEmpty()
        voiceSessionConnection = null
        inKeyboardVoiceController?.cancel()
        inKeyboardVoiceController = null
        voiceLiveTextLength = 0
        try {
            if (oldConnection != null && savedVoiceText.isNotBlank()) {
                // Commit the latest recognized fragment into the current editor so
                // Android can preserve it when the screen/activity is recreated.
                oldConnection.setComposingText(normalizeVoicePunctuation(savedVoiceText), 1)
            }
            oldConnection?.finishComposingText()
        } catch (_: Exception) {
        }
        voiceLiveTextApplied = false
        lastVoiceLiveText = ""
        voiceListening = false
        super.onFinishInput()
    }

    override fun onDestroy() {
        voiceSessionConnection = null
        inKeyboardVoiceController?.close()
        inKeyboardVoiceController = null
        spellCheckerSession?.close()
        spellCheckerSession = null
        if (voiceReceiverRegistered) {
            try {
                unregisterReceiver(voiceResultReceiver)
            } catch (_: Exception) {
            }
            voiceReceiverRegistered = false
        }
        super.onDestroy()
    }

    private fun launchVoiceRecognition() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(
                this,
                "Разреши Klavio доступ к микрофону в настройках приложения",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (inKeyboardVoiceController != null) {
            inKeyboardVoiceController?.stop()
            return
        }

        val connection = currentInputConnection
        if (connection == null) {
            Toast.makeText(this, "Сначала выбери поле для ввода текста", Toast.LENGTH_LONG).show()
            return
        }

        // Finish any composing text left by the editor before starting a new dictation.
        // This commits existing typed text instead of deleting or overwriting it.
        try {
            connection.finishComposingText()
        } catch (_: Exception) {
        }
        voiceLiveTextLength = 0
        voiceLiveTextApplied = false
        voiceSessionConnection = connection
        voiceListening = false
        voiceStarting = true
        refresh()
        // Show a waiting state until the microphone is actually recording.

        lateinit var controller: InKeyboardVoiceController
        controller = InKeyboardVoiceController(
            context = this,
            onLiveText = { recognized ->
                // Use only the connection captured when this dictation began.
                if (voiceSessionConnection === connection) {
                    try {
                        val displayText = normalizeVoicePunctuation(recognized)
                        connection.setComposingText(displayText, 1)
                        voiceLiveTextApplied = true
                        voiceLiveTextLength = displayText.length
                        lastVoiceLiveText = displayText
                    } catch (_: Exception) {
                        Toast.makeText(this, "Не удалось показать распознанную речь", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onFinished = { recognized ->
                // Ignore a completion delivered after focus moved to another editor.
                if (voiceSessionConnection === connection) {
                    try {
                        // Live hypotheses have already placed this phrase in the editor.
                        // Do not insert it again here: the app may have sent and cleared the
                        // field while Vosk was delivering its final callback.
                        if (voiceLiveTextApplied) {
                            // Replace only the exact preview still immediately before the cursor.
                            // If the editor already sent/cleared the field, do not reinsert anything.
                            val preview = lastVoiceLiveText
                            val textBeforeCursor = if (preview.isNotEmpty()) {
                                connection.getTextBeforeCursor(preview.length, 0)?.toString()
                            } else null
                            if (!preview.isNullOrEmpty() && textBeforeCursor == preview) {
                                val finalText = polishVoiceText(recognized)
                                connection.beginBatchEdit()
                                try {
                                    if (finalText.isNotBlank()) {
                                        // Replace the active composing preview in place. This avoids
                                        // leaving the raw Vosk hypothesis when the editor tracks
                                        // composing text separately from committed text.
                                        connection.setComposingText(finalText, 1)
                                        connection.finishComposingText()
                                        connection.commitText(" ", 1)
                                    } else {
                                        connection.finishComposingText()
                                    }
                                } finally {
                                    connection.endBatchEdit()
                                }
                            } else {
                                connection.finishComposingText()
                            }
                        } else {
                            val finalText = polishVoiceText(recognized)
                            if (finalText.isNotBlank()) {
                                connection.commitText("$finalText ", 1)
                            } else {
                                connection.finishComposingText()
                            }
                        }
                        voiceLiveTextApplied = false
                        voiceLiveTextLength = 0
                        lastVoiceLiveText = ""
                    } catch (_: Exception) {
                        Toast.makeText(this, "Не удалось завершить голосовой ввод", Toast.LENGTH_LONG).show()
                    }
                }
            },
            onReady = {
                if (voiceSessionConnection === connection && inKeyboardVoiceController === controller) {
                    voiceStarting = false
                    voiceListening = true
                    refresh()
                }
            },
            onClosed = {
                if (inKeyboardVoiceController === controller) {
                    inKeyboardVoiceController = null
                }
                if (voiceSessionConnection === connection) {
                    voiceSessionConnection = null
                    voiceLiveTextApplied = false
                    voiceLiveTextLength = 0
                    lastVoiceLiveText = ""
                }
                voiceListening = false
                voiceStarting = false
                releaseVoiceAudioFocus()
                if (suppressVoiceCloseRefresh) {
                    suppressVoiceCloseRefresh = false
                } else {
                    refresh()
                }
            }
        )
        inKeyboardVoiceController = controller
        requestVoiceAudioFocus()
        controller.start()
    }

    // Ask Android to pause other media while the microphone is recording.
    // Releasing focus when dictation ends lets cooperative music players resume.
    private fun requestVoiceAudioFocus() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attributes = android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val request = android.media.AudioFocusRequest.Builder(
                    android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                )
                    .setAudioAttributes(attributes)
                    .setWillPauseWhenDucked(true)
                    .setOnAudioFocusChangeListener(voiceAudioFocusListener)
                    .build()
                voiceAudioFocusRequest = request
                audioManager.requestAudioFocus(request)
            } else {
                @Suppress("DEPRECATION")
                val result = audioManager.requestAudioFocus(
                    voiceAudioFocusListener,
                    android.media.AudioManager.STREAM_MUSIC,
                    android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                )
                legacyVoiceAudioFocus = result == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        } catch (_: Exception) {
            // Voice recognition remains available if the device denies audio focus.
        }
    }

    private fun releaseVoiceAudioFocus() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                voiceAudioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                voiceAudioFocusRequest = null
            } else if (legacyVoiceAudioFocus) {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(voiceAudioFocusListener)
                legacyVoiceAudioFocus = false
            }
        } catch (_: Exception) {
            voiceAudioFocusRequest = null
            legacyVoiceAudioFocus = false
        }
    }

    // Vosk may put punctuation at the start of a live hypothesis.
    // Drop it in the preview; final punctuation is handled after recognition.
    private fun normalizeVoicePunctuation(source: String): String {
        val locale = Locale("ru")
        val text = source.trim()
            .replace(Regex("^[?!.,…]+\\s*"), "")
            .replace(Regex("\\s+([,!?…])"), "$1")
            .replace(Regex("([,!?…])(?=\\S)"), "$1 ")
            .trim()
        return text.replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(locale) else it.toString()
        }.replace(Regex("([.!?…]\\s+)([а-яё])")) { match ->
            match.groupValues[1] + match.groupValues[2].uppercase(locale)
        }
    }

    /**
     * Локальная обработка итоговой фразы: исправляем однозначные опечатки,
     * нормализуем пробелы, добавляем заглавную букву и базовую пунктуацию.
     */
    private fun polishVoiceText(source: String): String {
        var text = source.replace(Regex("\\s+"), " ").trim()
        if (text.isEmpty()) return text

        // Убираем знаки, которые Vosk иногда ошибочно ставит перед фразой.
        text = text.replace(Regex("^[?!.,…]+\\s*"), "").trim()
        if (text.isEmpty()) return ""

        // Исправляем только однозначные частые ошибки распознавания.
        val tokens = Regex("[А-Яа-яЁёA-Za-z-]+").findAll(text).toList()
        for (match in tokens.asReversed()) {
            val original = match.value
            val correction = corrections[original.lowercase(Locale.ROOT)] ?: continue
            val replacement = if (original.first().isUpperCase()) {
                correction.replaceFirstChar { it.uppercase(Locale("ru")) }
            } else correction
            text = text.replaceRange(match.range, replacement)
        }

        text = text.replace(Regex("\\s+([,.!?…])"), "$1")
            .replace(Regex("([,.!?…])(?=\\S)"), "$1 ")
            .replace(Regex("[,;]{2,}"), ",")
            .replace(Regex("\\s{2,}"), " ")
            .trim()

        // Запятые ставим только в достаточно однозначных конструкциях.
        // Не вставляем запятую перед союзом, если он начинает предложение.
        text = text.replace(Regex("(?i)(\\S)\\s+(но|однако|а|поэтому)\\s+"), "$1, $2 ")
        text = text.replace(
            Regex("(?iu)(\\S)\\s+(потому что|так как|хотя|если|когда|чтобы)\\s+"),
            "$1, $2 "
        )

        // Частые разговорные границы: приветствие и самостоятельный вопрос
        // «как у тебя дела» перед переходом к следующей мысли.
        text = text.replace(
            Regex("(?iu)^(привет|здравствуйте|доброе утро|добрый день|добрый вечер)\\s+"),
            "$1, "
        )
        text = text.replace(
            Regex("(?iu)(как у тебя дела)\\s+(?=(сегодня|завтра|вчера|сейчас|погода|поэтому|скажи|скажите)\\b)"),
            "$1? "
        )
        text = text.replace(
            Regex("(?iu)(\\S)\\s+(скажи|скажите)\\s+(?=пожалуйста\\b)"),
            "$1. $2 "
        )
        text = text.replace(
            Regex("(?iu)\\b(скажи|скажите)\\s+пожалуйста\\s+"),
            "$1, пожалуйста, "
        )

        // Исправляем несколько однозначных ошибок согласования,
        // не применяя широкую автозамену ко всем словам.
        text = text.replace(Regex("(?iu)\\bготова\\s+(приложение|сообщение|обновление)\\b"), "готово $1")

        // Убираем повторные знаки и пробелы, сохраняя смысловую пунктуацию Vosk.
        text = text.replace(Regex("([.!?…])[,;]+"), "$1")
            .replace(Regex(",[.!?…]"), ".")
            .replace(Regex("([!?]){2,}"), "$1")
            .replace(Regex("\\.{2,}"), "…")
            .replace(Regex("\\s+([,;:.!?…])"), "$1")
            .replace(Regex("([,;:.!?…])(?=\\S)"), "$1 ")

        // Recognize polite permission requests even when Vosk already added a period.
        // Apply to each sentence, not only the beginning of the whole dictation.
        text = text.replace(
            Regex("(?iu)(^|[.!?…]\\s+)(можно|могу|могла|могли)\\s+(я|мне|нам)\\b([^.!?…]*?)\\."),
            "$1$2 $3$4?"
        )

        val sentenceLocale = Locale("ru")
        // Заглавная буква после точки, вопросительного и восклицательного знака.
        text = text.replace(Regex("(^|[.!?…]\\s+)([а-яё])")) { match ->
            match.groupValues[1] + match.groupValues[2].uppercase(sentenceLocale)
        }

        // Расширенный, но намеренно ограниченный список явных вопросительных начал.
        // Не пытаемся угадывать вопрос по одному слову внутри длинной фразы.
        val looksLikeQuestion = Regex(
            "(?iu)^(как|что|почему|зачем|когда|где|куда|откуда|кто|кого|кому|чей|чья|чьё|чьи|какой|какая|какое|какие|какими|сколько|во сколько|ли|могу ли|можно ли|нужно ли|правда ли|не могли бы|не подскажешь|подскажите[,]? пожалуйста[,]? как|скажите[,]? пожалуйста[,]? где|скажи[,]? пожалуйста[,]? когда|есть ли|будет ли|получится ли|сможешь ли|знаешь ли)\\b"
        ).containsMatchIn(text)
        // Common conversational questions are often spoken without a clear interrogative
        // word at the beginning. These patterns are deliberately limited to avoid
        // turning ordinary statements beginning with "ты" or "вы" into questions.
        val conversationalQuestion = Regex(
            "(?iu)^(а\\s+)?(ты|вы)\\s+(можешь|можете|знаешь|знаете|поможешь|поможете|сможешь|сможете|будешь|будете|хочешь|хотите|согласен|согласны)\\b"
        ).containsMatchIn(text) ||
            Regex("(?iu)\\b(или нет|не так ли)\\s*$").containsMatchIn(text) ||
            Regex("(?iu)^(привет|здравствуйте|добрый день|доброе утро|добрый вечер)[,!]?\\s+(а\\s+)?(как|что|где|когда|почему|зачем)\\b").containsMatchIn(text) ||
            Regex("(?iu)\\b(как дела|как твои дела|как ваши дела|как у тебя дела|как у вас дела|что нового|как сам|как сама)\\s*$").containsMatchIn(text) ||
            Regex("(?iu)^(а\\s+)?(как|что|где|куда|когда|почему|зачем)\\s+").containsMatchIn(text) ||
            Regex("(?iu)^(а\\s+)?(можно|могу|могла|могли|разрешите|получится|удастся)\\s+(я|мне|нам|ли)\\b").containsMatchIn(text) ||
            Regex("(?iu)^(а\\s+)?(не\\s+)?(будет|есть|найдётся|найдется)\\s+ли\\b").containsMatchIn(text) ||
            Regex("(?iu)^(а\\s+)?(не\\s+против|не\\s+возражаешь|не\\s+возражаете)\\b").containsMatchIn(text) ||
            // Вопросительная инверсия: «Не поставила ... клавиатура?»
            Regex("(?iu)\\bне\\s+(поставил|поставила|поставило|поставили|добавил|добавила|добавило|добавили|распознал|распознала|распознало|распознали)\\b.*\\b(клавиатура|она|ты|вы)\\s*$").containsMatchIn(text) ||
            // Частые вопросы с обстоятельством, местоимением и вежливой просьбой.
            Regex("(?iu)\\b(во\\s+сколько|какими\\s+могут\\s+быть|могу\\s+ли\\s+я|можно\\s+мне|вы\\s+разрешите\\s+мне)\\b").containsMatchIn(text)
        val ending = text.lastOrNull()
        if (ending !in listOf('.', '!', '?', '…')) {
            text += if (looksLikeQuestion || conversationalQuestion) "?" else "."
        } else if ((looksLikeQuestion || conversationalQuestion) && ending == '.') {
            text = text.dropLast(1) + "?"
        }

        return text.replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(sentenceLocale) else it.toString()
        }
    }
    /**
     * Локальная бережная обработка: исправляем только известные однозначные
     * опечатки, добавляем заглавную букву и завершающий знак предложения.
     */

    override fun onCreateInputView(): View {
        // Match Android's navigation bar to the keyboard background.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window?.window?.apply {
                addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
                navigationBarColor = backgroundColor
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    navigationBarDividerColor = backgroundColor
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    isNavigationBarContrastEnforced = false
                }
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Use only the navigation-bar inset reported by Android.
            // Do not reserve a fixed bottom gap: on devices where the IME window
            // already excludes the system bar, the additional space must remain zero.
            setPadding(dp(5), 0, dp(5), 0)
            setOnApplyWindowInsetsListener { view, insets ->
                val bottomInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    insets.getInsets(WindowInsets.Type.navigationBars()).bottom
                } else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetBottom
                }
                view.setPadding(dp(5), 0, dp(5), bottomInset)
                insets
            }
            setBackgroundColor(backgroundColor)
        }

        keyboardRoot = root
        renderKeyboard(root)

        // Keep the IME window close to the actual keyboard content height.
        window?.window?.setLayout(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )

        return root
    }

    private fun loadKeyboardSettings() {
        val prefs = getSharedPreferences("anton_keyboard", Context.MODE_PRIVATE)
        autoCorrectionEnabled = prefs.getBoolean("auto_correction", true)
        autoPunctuationSpaceEnabled = prefs.getBoolean("auto_punctuation_space", true)
        autoCapitalizationEnabled = prefs.getBoolean("auto_capitalization", true)
    }

    private fun loadTheme() {
        val prefs = getSharedPreferences("anton_keyboard", Context.MODE_PRIVATE)

        // Klavio Neon is the default only when no theme has ever been selected.
        // An existing user choice (for example, gray or dark_gray) is preserved.
        val savedTheme = prefs.getString("keyboard_theme", null)
        // Move the previous gray default to Klavio Neon once; other saved
        // theme choices remain untouched.
        selectedTheme = if (savedTheme == null || savedTheme == "gray") {
            "klavio_neon"
        } else {
            savedTheme
        }
        if (selectedTheme !in setOf(
                "klavio_neon", "gray", "dark_gray", "blue",
                "light_blue", "light_green", "glass", "new_year"
            )
        ) {
            selectedTheme = "klavio_neon"
        }

        glassTheme = selectedTheme == "glass"
        applyThemeColors()
    }

    private fun saveTheme(theme: String) {
        selectedTheme = theme
        glassTheme = theme == "glass"
        getSharedPreferences("anton_keyboard", Context.MODE_PRIVATE).edit()
            .putString("keyboard_theme", theme)
            .apply()
        applyThemeColors()
        keyboardRoot?.setBackgroundColor(backgroundColor)
        window?.window?.navigationBarColor = backgroundColor
        refresh()
    }

    private fun applyThemeColors() {
        when (selectedTheme) {
            "klavio_neon" -> {
                // Deep navy base with electric cyan and vivid blue accents.
                backgroundColor = Color.rgb(9, 13, 29)
                keyColor = Color.rgb(20, 43, 82)
                accentColor = Color.rgb(55, 220, 255)
                violetColor = Color.rgb(48, 119, 255)
            }
            "gray" -> {
                backgroundColor = Color.rgb(92, 96, 104)
                keyColor = Color.rgb(119, 124, 133)
                accentColor = Color.rgb(225, 229, 235)
                violetColor = Color.rgb(157, 165, 178)
            }
            "dark_gray" -> {
                backgroundColor = Color.rgb(35, 38, 42)
                keyColor = Color.rgb(68, 72, 77)
                accentColor = Color.rgb(205, 210, 216)
                violetColor = Color.rgb(91, 145, 238)
            }
            "blue" -> {
                backgroundColor = Color.rgb(8, 31, 66)
                keyColor = Color.rgb(20, 62, 112)
                accentColor = Color.rgb(77, 177, 255)
                violetColor = Color.rgb(67, 125, 230)
            }
            "light_blue" -> {
                backgroundColor = Color.rgb(190, 220, 242)
                keyColor = Color.rgb(218, 237, 250)
                accentColor = Color.rgb(48, 119, 174)
                violetColor = Color.rgb(91, 153, 211)
            }
            "light_green" -> {
                backgroundColor = Color.rgb(196, 222, 199)
                keyColor = Color.rgb(220, 239, 221)
                accentColor = Color.rgb(53, 117, 75)
                violetColor = Color.rgb(105, 164, 119)
            }
            "glass" -> {
                backgroundColor = Color.rgb(18, 24, 39)
                keyColor = Color.argb(155, 115, 150, 190)
                accentColor = Color.argb(210, 205, 231, 255)
                violetColor = Color.argb(185, 130, 155, 255)
            }
            "new_year" -> {
                backgroundColor = Color.rgb(7, 19, 43)
                keyColor = Color.rgb(22, 48, 79)
                accentColor = Color.rgb(125, 218, 255)
                violetColor = Color.rgb(183, 91, 190)
            }
        }
    }

    private fun saveKeyboardSettings() {
        getSharedPreferences("anton_keyboard", Context.MODE_PRIVATE).edit()
            .putBoolean("auto_correction", autoCorrectionEnabled)
            .putBoolean("auto_punctuation_space", autoPunctuationSpaceEnabled)
            .putBoolean("auto_capitalization", autoCapitalizationEnabled)
            .apply()
    }

    private fun loadPersonalWords() {
        val prefs = getSharedPreferences("anton_keyboard", Context.MODE_PRIVATE)
        val saved = prefs.getString("personal_words", "[]") ?: "[]"
        val dismissed = prefs.getString("dismissed_suggestion_words", "[]") ?: "[]"
        dismissedSuggestionWords.clear()
        try {
            val dismissedArray = JSONArray(dismissed)
            for (i in 0 until dismissedArray.length()) {
                val word = dismissedArray.optString(i).trim()
                if (word.isNotEmpty()) dismissedSuggestionWords.add(word.lowercase(Locale.ROOT))
            }
        } catch (_: Exception) {
            dismissedSuggestionWords.clear()
        }
        try {
            val array = JSONArray(saved)
            personalWords.clear()
            for (i in 0 until array.length()) {
                val word = array.optString(i).trim()
                if (word.isNotEmpty() && word !in personalWords) personalWords.add(word)
            }
        } catch (_: Exception) {
            personalWords.clear()
        }
    }

    private fun savePersonalWords() {
        val array = JSONArray()
        personalWords.forEach { array.put(it) }
        getSharedPreferences("anton_keyboard", Context.MODE_PRIVATE).edit()
            .putString("personal_words", array.toString())
            .apply()
    }

    // Long press removes a suggestion from the personal dictionary and suppresses it
    // from future suggestions, including system spell-check results.
    private fun confirmRemovePersonalWord(word: String) {
        val cleaned = word.trim()
        if (cleaned.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Убрать подсказку?")
            .setMessage("Больше не предлагать «$cleaned» и удалить его из личного словаря, если оно там сохранено?")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Убрать") { _, _ ->
                dismissedSuggestionWords.add(cleaned.lowercase(Locale.ROOT))
                personalWords.removeAll { it.equals(cleaned, ignoreCase = true) }
                val array = JSONArray()
                dismissedSuggestionWords.forEach { array.put(it) }
                getSharedPreferences("anton_keyboard", Context.MODE_PRIVATE).edit()
                    .putString("dismissed_suggestion_words", array.toString())
                    .apply()
                savePersonalWords()
                systemSuggestions = systemSuggestions.filterNot { it.equals(cleaned, ignoreCase = true) }
                Toast.makeText(this, "Подсказка «$cleaned» больше не будет предлагаться", Toast.LENGTH_SHORT).show()
                updateSuggestions()
            }
            .show()
    }

    private fun addPersonalWord(word: String) {
        val cleaned = word.trim()
        if (cleaned.isEmpty()) return
        if (!Regex("^[А-Яа-яЁёA-Za-z-]+$").matches(cleaned)) {
            Toast.makeText(this, "Используй одно слово без пробелов и символов", Toast.LENGTH_SHORT).show()
            return
        }
        if (personalWords.any { it.equals(cleaned, ignoreCase = true) }) {
            Toast.makeText(this, "Это слово уже есть в словаре", Toast.LENGTH_SHORT).show()
            return
        }
        personalWords.add(0, cleaned)
        savePersonalWords()
        Toast.makeText(this, "Слово добавлено", Toast.LENGTH_SHORT).show()
        showSettings()
    }

    /**
     * Learns a completed word that is not present in the active built-in dictionary.
     * Learning happens only when the user finishes the word (space/punctuation/enter),
     * never while the user is still typing it.
     */
    private fun rememberUnknownWord(word: String) {
        val cleaned = word.trim()
        if (cleaned.length < 2) return
        if (!Regex("^[А-Яа-яЁёA-Za-z-]+$").matches(cleaned)) return
        if (personalWords.any { it.equals(cleaned, ignoreCase = true) }) return

        val normalized = cleaned.lowercase(Locale.ROOT)
        if (normalized in dismissedSuggestionWords) return
        val dictionary = if (isRussian) {
            russianWords + extraRussianWords
        } else {
            englishWords + extraEnglishWords
        }
        if (dictionary.any { it.equals(normalized, ignoreCase = true) }) return

        personalWords.add(0, cleaned)
        if (personalWords.size > 1000) {
            personalWords.subList(1000, personalWords.size).clear()
        }
        savePersonalWords()
    }

    private fun loadClipboardHistory() {
        val prefs = getSharedPreferences(
            "anton_keyboard",
            Context.MODE_PRIVATE
        )

        val saved = prefs.getString("clipboard_history", "[]") ?: "[]"

        try {
            val array = JSONArray(saved)
            clipboardHistory.clear()

            for (i in 0 until array.length()) {
                val item = array.optString(i)
                if (item.isNotBlank()) {
                    clipboardHistory.add(item)
                }
            }
        } catch (_: Exception) {
            clipboardHistory.clear()
        }
    }

    private fun saveClipboardHistory() {
        val array = JSONArray()

        clipboardHistory.forEach { item ->
            array.put(item)
        }

        getSharedPreferences(
            "anton_keyboard",
            Context.MODE_PRIVATE
        ).edit()
            .putString("clipboard_history", array.toString())
            .apply()
    }

    private fun addClipboardItem(text: String) {
        val cleaned = text.trim()

        if (cleaned.isEmpty()) return

        clipboardHistory.remove(cleaned)
        clipboardHistory.add(0, cleaned)

        while (clipboardHistory.size > maxClipboardItems) {
            clipboardHistory.removeAt(clipboardHistory.lastIndex)
        }

        saveClipboardHistory()
    }

    private fun captureCurrentClipboard() {
        val manager = getSystemService(
            CLIPBOARD_SERVICE
        ) as ClipboardManager

        val clip = if (manager.hasPrimaryClip()) {
            manager.primaryClip
        } else {
            null
        }

        val text = clip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(this)
            ?.toString()

        if (!text.isNullOrBlank()) {
            addClipboardItem(text)
        }
    }

    private fun renderKeyboard(root: LinearLayout) {
        root.removeAllViews()
        suggestionsRow = null

        // Festive decoration appears only in the New Year theme.
        if (selectedTheme == "new_year") {
            addChristmasDecoration(root)
        }

        // Keep word suggestions above the shortcut toolbar.
        if (!isSettings && !isAI && !isEmoji && !isSymbols) {
            showSuggestions(root)
        }

        // Compact feature strip remains available for emoji, microphone, language and settings.
        val toolbar = newRow()

        addKey(toolbar, "😊", 1f, keyColor, keyHeight = 28) {
            isEmoji = !isEmoji
            isAI = false
            isSettings = false
            isSymbols = false
            refresh()
        }

        addKey(toolbar, "📋", 1f, keyColor, keyHeight = 28) {
            isEmoji = false
            isAI = false
            isSettings = false
            showClipboard()
        }

        addKey(toolbar, "🌐", 1f, keyColor, keyHeight = 28) {
            isRussian = !isRussian
            isSymbols = false
            isEmoji = false
            isAI = false
            isSettings = false
            refresh()
        }

        addKey(toolbar, if (voiceStarting) "…" else if (voiceListening) "■" else "🎙", 1f, keyColor, keyHeight = 28) {
            launchVoiceRecognition()
        }

        addKey(toolbar, "⚙", 0.72f, keyColor, keyHeight = 28) {
            isSettings = !isSettings
            isEmoji = false
            isAI = false
            isSymbols = false
            if (isSettings) showSettings() else refresh()
        }

        root.addView(toolbar)

        when {
            isSettings -> showSettings()
            isAI -> showAI(root)
            isEmoji -> showEmoji(root)
            else -> showLetters(root)
        }
    }

    private fun addChristmasDecoration(root: LinearLayout) {
        // A real animated decoration view: a curved string of colorful lights
        // and independently falling snowflakes. Animation stops when detached.
        root.addView(ChristmasDecorationView(this), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(54)
        ))
    }

    private inner class ChristmasDecorationView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val flakes = ArrayList<Flake>()
        private val bulbColors = intArrayOf(
            Color.rgb(255, 74, 89), Color.rgb(255, 205, 67),
            Color.rgb(91, 226, 142), Color.rgb(75, 181, 255),
            Color.rgb(205, 115, 255)
        )
        private var phase = 0f
        private var running = false
        private val frame = object : Runnable {
            override fun run() {
                if (!isAttachedToWindow) return
                phase += 0.12f
                invalidate()
                postDelayed(this, 45L)
            }
        }

        init {
            flakes.addAll((0 until 32).map { i ->
                Flake(
                    x = (i * 47 % 997) / 997f,
                    y = (i * 31 % 991) / 991f,
                    radius = 1.8f + (i % 4) * 0.7f,
                    speed = 0.004f + (i % 5) * 0.0014f,
                    drift = if (i % 2 == 0) 0.0015f else -0.0012f
                )
            })
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (!running) {
                running = true
                removeCallbacks(frame)
                post(frame)
            }
        }

        override fun onDetachedFromWindow() {
            running = false
            removeCallbacks(frame)
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            // Fine, curved wire with warm glow.
            val wire = Path().apply {
                moveTo(0f, h * 0.20f)
                cubicTo(w * 0.25f, h * 0.62f, w * 0.72f, h * 0.62f, w, h * 0.20f)
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.5f.toInt().coerceAtLeast(1)).toFloat()
            paint.color = Color.rgb(160, 190, 225)
            canvas.drawPath(wire, paint)

            // Color bulbs pulse independently along the wire.
            paint.style = Paint.Style.FILL
            for (i in 0 until 13) {
                val t = i / 12f
                val x = w * t
                val y = h * (0.20f + 0.42f * (1f - 4f * (t - 0.5f) * (t - 0.5f)))
                val pulse = 0.72f + 0.28f * kotlin.math.sin(phase + i * 0.82f).toFloat().coerceAtLeast(0f)
                val color = bulbColors[i % bulbColors.size]
                paint.color = Color.argb((65 * pulse).toInt(), Color.red(color), Color.green(color), Color.blue(color))
                canvas.drawCircle(x, y, dp(10).toFloat(), paint)
                paint.color = color
                canvas.drawCircle(x, y, dp(4).toFloat() * pulse, paint)
                paint.color = Color.WHITE
                canvas.drawCircle(x - dp(1).toFloat(), y - dp(1).toFloat(), dp(0.8f.toInt()).toFloat().coerceAtLeast(1f), paint)
            }

            // Snowflakes drift down at different speeds; each is drawn as a small star.
            paint.color = Color.rgb(220, 241, 255)
            paint.strokeWidth = dp(1).toFloat()
            paint.strokeCap = Paint.Cap.ROUND
            paint.style = Paint.Style.STROKE
            flakes.forEach { flake ->
                val x = flake.x * w
                val y = flake.y * h
                val r = dp(flake.radius.toInt().coerceAtLeast(1)).toFloat()
                canvas.drawLine(x - r, y, x + r, y, paint)
                canvas.drawLine(x, y - r, x, y + r, paint)
                canvas.drawLine(x - r * .7f, y - r * .7f, x + r * .7f, y + r * .7f, paint)
                canvas.drawLine(x - r * .7f, y + r * .7f, x + r * .7f, y - r * .7f, paint)
                flake.y += flake.speed
                flake.x += flake.drift + kotlin.math.sin(phase + y * .02f).toFloat() * 0.00025f
                if (flake.y > 1.08f) {
                    flake.y = -0.08f
                    flake.x = ((flake.x * 997f + 173f) % 997f) / 997f
                }
                if (flake.x < -0.05f) flake.x = 1.05f
                if (flake.x > 1.05f) flake.x = -0.05f
            }
        }
    }

    private fun showLetters(root: LinearLayout) {
        letterKeyButtons.clear()
        shiftKeyButton = null
        // Read editor context once per keyboard render, not once for every key.
        val emailContextForLabels = isEmailAddressContext()
        val sentenceStartForLabels = !emailContextForLabels &&
            !shift && !capsLock && !forceLowercaseNext && shouldCapitalizeNext()
        val rows = when {
            isSymbols -> listOf(
                listOf("1","2","3","4","5","6","7","8","9","0"),
                listOf("@","#","$","%","&","-","+","(",")","/"),
                listOf("*","\"","'",";",":","!","?")
            )

            isRussian -> listOf(
                listOf("й","ц","у","к","е","н","г","ш","щ","з","х"),
                listOf("ф","ы","в","а","п","р","о","л","д","ж","э"),
                listOf("я","ч","с","м","и","т","ь","б","ю","ё")
            )

            else -> listOf(
                listOf("q","w","e","r","t","y","u","i","o","p"),
                listOf("a","s","d","f","g","h","j","k","l"),
                listOf("z","x","c","v","b","n","m")
            )
        }

        rows.forEachIndexed { index, keys ->
            val row = newRow()

            if (index == 2) {
                shiftKeyButton = addKey(
                    row,
                    if (capsLock) "⇪" else "⇧",
                    1.3f,
                    if (shift || capsLock) violetColor else keyColor
                ) {
                    handleShift()
                }
            }

            keys.forEach { key ->
                val letterButton = addKey(
                    row,
                    displayLetter(key, emailContextForLabels, sentenceStartForLabels),
                    1f,
                    longPressAction = {
                        val secondary = secondarySymbol(key.lowercase(Locale.ROOT))
                        if (secondary.isNotEmpty()) {
                            commitKeyboardSymbol(secondary)
                            isSymbols = false
                            refresh()
                        }
                    }
                ) {
                    val wasSymbols = isSymbols
                    val emailContext = isEmailAddressContext()
                    val wasSentenceStart = !emailContext && autoCapitalizationEnabled && shouldCapitalizeNext()
                    val hadManualCase = shift || capsLock || forceLowercaseNext
                    if (wasSymbols && key in listOf(",", ".", "!", "?", ";", ":")) {
                        commitPunctuation(key)
                    } else if (wasSymbols && key == "@") {
                        commitKeyboardSymbol("@")
                    } else {
                        val value = if (emailContext) key.lowercase(Locale.ROOT) else displayLetter(key)
                        currentInputConnection?.commitText(value, 1)
                        suppressSuggestionsWhileDeleting = false
                        if (key.length == 1 && key[0].isLetter()) {
                            fallbackCurrentWord += value
                        }
                        // Shift is one-shot: after one typed letter, return to
                        // automatic sentence case (first letter uppercase, next lowercase).
                        if (!emailContext && key.length == 1 && key[0].isLetter()) {
                            shift = false
                            capsLock = false
                            forceLowercaseNext = false
                        }
                    }
                    // Avoid querying the editor and updating every key label on every tap.
                    // Labels need refreshing only when sentence case or manual Shift changes.
                    if (wasSentenceStart || hadManualCase) updateLetterKeyLabels()
                    scheduleSuggestionsUpdate()
                }
                letterKeyButtons.add(letterButton to key)
            }

            if (index == 2) {
                addKey(
                    row,
                    "⌫",
                    1.3f,
                    violetColor,
                    repeatAction = { deleteBeforeCursor() }
                ) {
                    deleteBeforeCursor()
                }
            }

            root.addView(row)
        }

        val bottom = newRow()

        addKey(bottom, if (isSymbols) "ABC" else "?123", 1.3f) {
            isSymbols = !isSymbols
            refresh()
        }

        addKey(bottom, ",", 0.8f) {
            commitPunctuation(",")
            isSymbols = false
            refresh()
        }

        addKey(bottom, if (isRussian) "Русский" else "English", 4f, keyColor, keyHeight = 44) {
            commitSpaceWithCorrection()
            refresh()
        }

        addKey(bottom, ".", 0.8f) {
            commitPunctuation(".")
            isSymbols = false
            refresh()
        }

        val editorInfo = currentInputEditorInfo
        val editorAction = editorInfo?.imeOptions?.and(
            android.view.inputmethod.EditorInfo.IME_MASK_ACTION
        ) ?: android.view.inputmethod.EditorInfo.IME_ACTION_NONE
        val isTelegram = editorInfo?.packageName in setOf(
            "org.telegram.messenger",
            "org.telegram.messenger.beta"
        )
        val isSubmitAction = editorAction == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
            editorAction == android.view.inputmethod.EditorInfo.IME_ACTION_GO ||
            editorAction == android.view.inputmethod.EditorInfo.IME_ACTION_SEND ||
            editorAction == android.view.inputmethod.EditorInfo.IME_ACTION_DONE

        // Use the editor's SEND action in any app that exposes it.
        // Telegram is handled explicitly because its editor may not expose SEND consistently.
        val useSendAction = isTelegram || editorAction == android.view.inputmethod.EditorInfo.IME_ACTION_SEND
        addKey(bottom, if (useSendAction) "Отпр." else "Ввод", 1.2f, violetColor) {
            val connection = currentInputConnection
            if (connection != null) {
                val beforeSubmit = try { connection.getTextBeforeCursor(10000, 0)?.toString().orEmpty() } catch (_: Exception) { "" }
                val afterSubmit = try { connection.getTextAfterCursor(10000, 0)?.toString().orEmpty() } catch (_: Exception) { "" }
                try { connection.finishComposingText() } catch (_: Exception) { }
                rememberUnknownWord(getCurrentWord())
                fallbackCurrentWord = ""
                requestedSpellWord = ""
                systemSuggestions = emptyList()

                if (useSendAction) {
                    // This is an explicit send-key action. Clear the current editor after dispatching
                    // SEND instead of relying on unreliable cursor snapshots.
                    val sendHandled = try {
                        connection.performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEND)
                    } catch (_: Exception) {
                        false
                    }
                    if (!sendHandled) {
                        connection.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER))
                        connection.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER))
                    }
                    try {
                        connection.finishComposingText()
                        connection.beginBatchEdit()
                        try {
                            connection.deleteSurroundingText(10000, 10000)
                            connection.commitText("", 1)
                        } finally {
                            connection.endBatchEdit()
                        }
                    } catch (_: Exception) { }
                } else if (isSubmitAction) {
                    val handled = try {
                        connection.performEditorAction(editorAction)
                    } catch (_: Exception) {
                        false
                    }
                    if (!handled) {
                        connection.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER))
                        connection.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER))
                    } else if (beforeSubmit.isNotEmpty() || afterSubmit.isNotEmpty()) {
                        Handler(Looper.getMainLooper()).postDelayed({
                            try {
                                val currentBefore = connection.getTextBeforeCursor(10000, 0)?.toString().orEmpty()
                                val currentAfter = connection.getTextAfterCursor(10000, 0)?.toString().orEmpty()
                                if (currentBefore == beforeSubmit && currentAfter == afterSubmit) {
                                    connection.beginBatchEdit()
                                    try {
                                        connection.deleteSurroundingText(beforeSubmit.length, afterSubmit.length)
                                    } finally {
                                        connection.endBatchEdit()
                                    }
                                }
                            } catch (_: Exception) { }
                        }, 350L)
                    }
                } else {
                    connection.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER))
                    connection.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER))
                }
            }
            refresh()
        }

        root.addView(bottom)
    }

    private fun showSuggestions(root: LinearLayout) {
        val row = newRow().apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(38)
            )
        }
        suggestionsRow = row

        // Create the three suggestion slots once. Updating text/visibility later
        // does not remove views or move the keys underneath the user's finger.
        repeat(3) {
            lateinit var suggestionButton: Button
            suggestionButton = addKey(
                row, " ", 1f, keyColor, keyHeight = 36,
                longPressAction = {
                    val value = suggestionButton.tag as? String
                    if (!value.isNullOrBlank()) confirmRemovePersonalWord(value)
                }
            ) {
                val value = suggestionButton.tag as? String
                if (!value.isNullOrBlank()) {
                    replaceCurrentWord(value)
                    systemSuggestions = emptyList()
                    requestedSpellWord = ""
                    updateSuggestions()
                }
            }
            suggestionButton.tag = ""
            suggestionButton.visibility = View.INVISIBLE
            suggestionButton.textSize = 14f
            suggestionButton.setPadding(dp(3), 0, dp(3), 0)
        }

        root.addView(row, 0)
        updateSuggestionButtons()
    }

    private fun scheduleSuggestionsUpdate() {
        suggestionUpdateHandler.removeCallbacks(suggestionUpdateTask)
        suggestionUpdateHandler.postDelayed(suggestionUpdateTask, 300L)
    }

    private fun updateSuggestions() {
        val root = keyboardRoot ?: return
        if (suppressSuggestionsWhileDeleting) {
            suggestionsRow?.visibility = View.INVISIBLE
            suggestionUpdateHandler.removeCallbacks(suggestionUpdateTask)
            return
        }
        if (isSymbols || isEmoji || isAI || isSettings) return

        val word = getCurrentWord()
        if (word != requestedSpellWord) {
            requestedSpellWord = word
            systemSuggestions = emptyList()
            requestSystemSpellCheck(word)
        }
        updateSuggestionButtons()
    }

    private fun renderSuggestionRow(root: LinearLayout) {
        // Kept for the asynchronous spell-check callback; no view recreation.
        updateSuggestionButtons()
    }

    private fun updateSuggestionButtons() {
        val row = suggestionsRow ?: return
        if (suppressSuggestionsWhileDeleting) {
            row.visibility = View.INVISIBLE
            return
        }
        if (isEmailAddressContext()) {
            row.visibility = View.INVISIBLE
            return
        }

        val word = getCurrentWord()
        val suggestions = (getSuggestions(word) + systemSuggestions)
            .distinctBy { it.lowercase(Locale.ROOT) }
            .filter { !it.equals(word, ignoreCase = true) }
            .filterNot { it.lowercase(Locale.ROOT) in dismissedSuggestionWords }
            .take(3)

        row.visibility = View.VISIBLE
        for (index in 0 until minOf(3, row.childCount)) {
            // addKey() inserts a FrameLayout wrapper into the row and returns
            // the Button nested inside it. Update that nested Button.
            val keyFrame = row.getChildAt(index) as? FrameLayout ?: continue
            val button = keyFrame.getChildAt(0) as? Button ?: continue
            val suggestion = suggestions.getOrNull(index)
            if (suggestion == null) {
                button.tag = ""
                button.text = " "
                button.visibility = View.INVISIBLE
            } else {
                button.tag = suggestion
                button.text = suggestion
                button.visibility = View.VISIBLE
            }
        }
    }

    private fun requestSystemSpellCheck(word: String) {
        if (word.length < 3) return
        try {
            val locale = if (isRussian) Locale("ru") else Locale.US
            if (spellCheckerSession == null || spellCheckerLocale != locale) {
                spellCheckerSession?.close()
                val manager = getSystemService(
                    Context.TEXT_SERVICES_MANAGER_SERVICE
                ) as? TextServicesManager ?: return
                spellCheckerSession = manager.newSpellCheckerSession(
                    null,
                    locale,
                    object : SpellCheckerSession.SpellCheckerSessionListener {
                        override fun onGetSuggestions(results: Array<SuggestionsInfo>) {
                            val currentWord = requestedSpellWord
                            if (currentWord.isBlank()) return
                            val found = mutableListOf<String>()
                            results.forEach { info ->
                                for (i in 0 until info.suggestionsCount) {
                                    val candidate = info.getSuggestionAt(i)?.trim().orEmpty()
                                    if (candidate.isNotEmpty() && !candidate.equals(currentWord, true)) {
                                        found.add(candidate)
                                    }
                                }
                            }
                            systemSuggestions = found.distinctBy { it.lowercase(Locale.ROOT) }.take(5)
                            keyboardRoot?.let { root ->
                                if (!isSymbols && !isEmoji && !isAI && !isSettings && getCurrentWord() == currentWord) {
                                    renderSuggestionRow(root)
                                }
                            }
                        }

                        override fun onGetSentenceSuggestions(results: Array<android.view.textservice.SentenceSuggestionsInfo>) {
                            // Word-level suggestions are used by this keyboard.
                        }
                    },
                    true
                )
                spellCheckerLocale = locale
            }
            spellCheckerSession?.getSuggestions(TextInfo(word), 5)
        } catch (_: Exception) {
            // Some Huawei builds do not expose a system spell checker.
            // Built-in dictionaries and fuzzy matching remain available.
        }
    }

    private fun getCurrentWord(): String {
        val before = try {
            currentInputConnection?.getTextBeforeCursor(60, 0)?.toString()
        } catch (_: Exception) {
            null
        }
        val fromEditor = before?.let {
            Regex("""[А-Яа-яЁёA-Za-z]+$""").find(it)?.value.orEmpty()
        }.orEmpty()
        // While this IME is typing, trust its own tracked buffer if the editor
        // does not reflect the latest committed character yet.
        return when {
            fallbackCurrentWord.isNotEmpty() &&
                (fromEditor.isEmpty() || !fromEditor.endsWith(fallbackCurrentWord, ignoreCase = true)) ->
                fallbackCurrentWord
            fromEditor.isNotEmpty() -> fromEditor
            else -> fallbackCurrentWord
        }
    }

    private fun getSuggestions(word: String): List<String> {
        if (word.isBlank()) return emptyList()

        val normalized = word.lowercase(Locale.ROOT)
        val dictionary = if (isRussian) {
            russianWords + extraRussianWords
        } else {
            englishWords + extraEnglishWords
        }
        val results = mutableListOf<String>()

        personalWords
            .filter { it.lowercase(Locale.ROOT).startsWith(normalized) && !it.equals(normalized, ignoreCase = true) }
            .forEach { if (it !in results) results.add(it) }

        corrections[normalized]?.let { if (it !in results) results.add(it) }

        dictionary
            .filter { it.startsWith(normalized) && !it.equals(normalized, ignoreCase = true) }
            .sortedBy { it.length }
            .forEach { if (it !in results) results.add(it) }

        // Fuzzy matching helps when one or two letters were mistyped.
        if (results.size < 5 && normalized.length >= 4) {
            val maxDistance = if (normalized.length >= 7) 2 else 1
            dictionary.asSequence()
                .distinct()
                .filter { kotlin.math.abs(it.length - normalized.length) <= maxDistance }
                .map { it to editDistance(normalized, it) }
                .filter { it.second in 1..maxDistance }
                .sortedWith(compareBy<Pair<String, Int>> { it.second }.thenBy { it.first.length })
                .forEach { pair ->
                    if (results.size < 5 && pair.first !in results) results.add(pair.first)
                }
        }

        return results.take(5).map { suggestion ->
            if (word.firstOrNull()?.isUpperCase() == true) {
                suggestion.replaceFirstChar { it.uppercase() }
            } else {
                suggestion
            }
        }
    }

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var previous = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            val current = IntArray(b.length + 1)
            current[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + cost
                )
            }
            previous = current
        }
        return previous[b.length]
    }

    private fun replaceCurrentWord(suggestion: String) {
        val connection = currentInputConnection ?: return
        val word = getCurrentWord()

        if (word.isNotEmpty()) {
            connection.deleteSurroundingText(word.length, 0)
        }
        fallbackCurrentWord = ""

        // Accepting a suggestion completes the word and inserts one trailing space,
        // so the user can immediately continue typing the next word.
        connection.commitText("$suggestion ", 1)
    }

    private fun deleteBeforeCursor() {
        // Stop live hypotheses before editing. Otherwise Vosk can immediately
        // write the full phrase back after Backspace and make text appear duplicated.
        val activeVoiceController = inKeyboardVoiceController
        if (activeVoiceController != null) {
            // onClosed is posted asynchronously; suppress its refresh so the first
            // Backspace press cannot recreate the IME view and dismiss the keyboard.
            suppressVoiceCloseRefresh = true
            activeVoiceController.cancel()
            inKeyboardVoiceController = null
        }
        val connection = currentInputConnection ?: return
        try {
            connection.finishComposingText()
            val selected = connection.getSelectedText(0)
            if (!selected.isNullOrEmpty()) {
                connection.commitText("", 1)
            } else {
                val deleted = connection.deleteSurroundingText(1, 0)
                if (!deleted) {
                    connection.sendKeyEvent(
                        android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL)
                    )
                    connection.sendKeyEvent(
                        android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DEL)
                    )
                }
            }
        } catch (_: Exception) {
            try {
                connection.sendKeyEvent(
                    android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL)
                )
                connection.sendKeyEvent(
                    android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DEL)
                )
            } catch (_: Exception) {
            }
        }
        if (fallbackCurrentWord.isNotEmpty()) fallbackCurrentWord = fallbackCurrentWord.dropLast(1)
        suppressSuggestionsWhileDeleting = true
        suggestionUpdateHandler.removeCallbacks(suggestionUpdateTask)
        systemSuggestions = emptyList()
        suggestionsRow?.visibility = View.INVISIBLE
    }

    private fun commitSpaceWithCorrection() {
        val connection = currentInputConnection ?: return
        // End an email address with a normal space; skip autocorrection,
        // dictionary learning and double-space-to-period conversion.
        if (isEmailAddressContext()) {
            connection.commitText(" ", 1)
            return
        }

        val before = connection.getTextBeforeCursor(2, 0)?.toString().orEmpty()

        // Do not accumulate spaces. A second consecutive space becomes ". ".
        if (before.endsWith(" ")) {
            if (autoPunctuationSpaceEnabled && before.length >= 2 && !before[before.length - 2].isWhitespace()) {
                val previous = before[before.length - 2]
                if (previous in ".?!") return

                connection.deleteSurroundingText(1, 0)
                connection.commitText(". ", 1)
            }
            return
        }

        val word = getCurrentWord()
        fallbackCurrentWord = ""

        if (autoCorrectionEnabled && word.isNotEmpty() &&
            personalWords.none { it.equals(word, ignoreCase = true) }) {
            // Cautious mode: only correct a small allow-list of clear typos.
            // Colloquialisms and stylistic variants remain suggestions, never auto-replacements.
            val safeAutoCorrectionKeys = setOf(
                "превет", "приветт", "спосибо", "спасибоо", "пожалуста",
                "пажалуйста", "севодня", "сигодня", "завтро", "чево",
                "чтобыы", "здравствуйтее", "извените", "извеняюсь",
                "потаму", "пачему", "сабака", "teh", "adn", "recieve",
                "becouse", "definately", "seperate", "thier", "wierd",
                "freind", "langauge", "wich"
            )
            val normalizedWord = word.lowercase(Locale.ROOT)
            val corrected = if (normalizedWord in safeAutoCorrectionKeys) {
                corrections[normalizedWord]
            } else null

            if (corrected != null) {
                val result = if (word.first().isUpperCase()) {
                    corrected.replaceFirstChar { it.uppercase() }
                } else {
                    corrected
                }

                connection.deleteSurroundingText(word.length, 0)
                connection.commitText(result, 1)
            } else {
                rememberUnknownWord(word)
            }
        } else if (word.isNotEmpty()) {
            // Learn completed words even when autocorrection is disabled.
            rememberUnknownWord(word)
        }

        connection.commitText(" ", 1)
    }

    /**
     * Returns true while the cursor is inside an email address.
     * Android email fields are detected by inputType. In ordinary text fields
     * we also detect an address token containing '@', e.g. ivan@gmail.com.
     */
    private fun isEmailAddressContext(): Boolean {
        val inputType = currentInputEditorInfo?.inputType ?: 0
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION

        if (inputClass == InputType.TYPE_CLASS_TEXT &&
            (variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
             variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS)
        ) {
            return true
        }

        val before = currentInputConnection
            ?.getTextBeforeCursor(256, 0)
            ?.toString()
            .orEmpty()
            .trimEnd()

        val currentToken = before.takeLastWhile { !it.isWhitespace() }
        return currentToken.contains('@')
    }

    /** Insert a secondary symbol. When @ starts an address, normalize the local part
     * already typed so the complete address is lowercase, even in a generic text field.
     */
    private fun commitKeyboardSymbol(symbol: String) {
        val connection = currentInputConnection ?: return
        if (symbol == "@") {
            val before = connection.getTextBeforeCursor(256, 0)?.toString().orEmpty()
            val token = before.takeLastWhile { !it.isWhitespace() }
            if (token.isNotEmpty()) {
                val lowerToken = token.lowercase(Locale.ROOT)
                if (token != lowerToken) {
                    connection.deleteSurroundingText(token.length, 0)
                    connection.commitText(lowerToken, 1)
                }
            }
            connection.commitText("@", 1)
            shift = false
            capsLock = false
            forceLowercaseNext = false
            return
        }
        connection.commitText(symbol, 1)
    }

    private fun commitPunctuation(symbol: String) {
        val connection = currentInputConnection ?: return
        val emailContext = isEmailAddressContext()

        // Do not learn parts of an email address as ordinary dictionary words.
        if (!emailContext) {
            rememberUnknownWord(getCurrentWord())
        }

        // Punctuation must never be inserted at the beginning of an input field
        // (or after only whitespace). This avoids stray "." / "?" before a sentence.
        val textBeforeCursor = connection.getTextBeforeCursor(2, 0)?.toString().orEmpty()
        if (textBeforeCursor.isBlank()) return

        val before = textBeforeCursor.last().toString()

        // Replace a space before punctuation.
        if (before == " ") {
            connection.deleteSurroundingText(1, 0)
        }

        // A dot in an email address must not insert a trailing space.
        if (autoPunctuationSpaceEnabled && !emailContext) {
            connection.commitText("$symbol ", 1)
        } else {
            connection.commitText(symbol, 1)
        }
    }

    private fun shouldCapitalizeNext(): Boolean {
        if (!autoCapitalizationEnabled || isEmailAddressContext()) return false

        val before = currentInputConnection
            ?.getTextBeforeCursor(64, 0)
            ?.toString()
            .orEmpty()

        val trimmed = before.trimEnd()
        return trimmed.isEmpty() || trimmed.last() in ".?!\n"
    }

    private fun displayLetter(
        letter: String,
        emailContext: Boolean = isEmailAddressContext(),
        sentenceStart: Boolean = shouldCapitalizeNext()
    ): String {
        // Email addresses are always entered in lowercase, even when manual Shift is on.
        if (emailContext) return letter.lowercase(Locale.ROOT)

        // Manual Shift/Caps Lock take priority. At the start of a sentence,
        // Shift can explicitly override automatic capitalization with lowercase.
        val uppercase = when {
            capsLock -> true
            shift -> true
            forceLowercaseNext -> false
            else -> sentenceStart
        }
        return if (uppercase) letter.uppercase(Locale.ROOT) else letter.lowercase(Locale.ROOT)
    }

    private fun updateLetterKeyLabels() {
        // Read editor context once. Repeating getTextBeforeCursor for every key
        // causes many synchronous IPC calls and can drop fast consecutive taps.
        val emailContext = isEmailAddressContext()
        val sentenceStart = !emailContext &&
            !shift && !capsLock && !forceLowercaseNext && shouldCapitalizeNext()

        // Update existing views only: do not rebuild the keyboard during typing.
        letterKeyButtons.forEach { (button, key) ->
            button.text = displayLetter(key, emailContext, sentenceStart)
        }
        shiftKeyButton?.apply {
            text = if (capsLock) "⇪" else "⇧"
            val shiftColor = if (shift || capsLock) violetColor else keyColor
            background = when (selectedTheme) {
                "new_year" -> festiveKeyBackground(shiftColor)
                "klavio_neon" -> neonKeyBackground(shiftColor)
                else -> rounded(shiftColor, 8)
            }
        }
    }

    private fun handleShift() {
        // At an automatically capitalized sentence start, the first Shift tap
        // explicitly requests lowercase. A second tap switches back to uppercase.
        when {
            shift -> {
                shift = false
                forceLowercaseNext = false
            }
            forceLowercaseNext -> {
                forceLowercaseNext = false
                shift = true
            }
            !capsLock && shouldCapitalizeNext() -> {
                forceLowercaseNext = true
                shift = false
            }
            else -> {
                shift = true
                forceLowercaseNext = false
            }
        }
        capsLock = false
        updateLetterKeyLabels()
    }

    private fun showEmoji(root: LinearLayout) {
        val emojis = listOf(
            listOf("😀","😂","🤣","😊","😍","🥰","😎"),
            listOf("😭","😡","🤔","🙄","😘","🤗","😴"),
            listOf("❤️","💙","💜","🔥","👍","👏","🙏"),
            listOf("🎉","✨","⭐","🌹","☀️","🚀","💯")
        )

        root.addView(createLabel("EMOJI"))

        emojis.forEach { keys ->
            val row = newRow()

            keys.forEach { emoji ->
                addKey(row, emoji, 1f) {
                    currentInputConnection?.commitText(emoji, 1)
                    isEmoji = false
                    isSymbols = false
                    refresh()
                }
            }

            root.addView(row)
        }

        val row = newRow()

        addKey(row, "ABC", 1f) {
            isEmoji = false
            refresh()
        }

        addKey(
            row,
            "⌫",
            1f,
            violetColor,
            repeatAction = { deleteBeforeCursor() }
        ) {
            deleteBeforeCursor()
            isEmoji = false
            refresh()
        }

        root.addView(row)
    }

    private fun showClipboard() {
        captureCurrentClipboard()
        val root = keyboardRoot ?: return
        root.removeAllViews()
        root.addView(createLabel("БУФЕР ОБМЕНА"))

        val controls = newRow()
        addKey(controls, "Очистить всё", 1f, violetColor, keyHeight = 34) {
            clearClipboardHistory()
            isEmoji = false
            isSymbols = false
            isAI = false
            isSettings = false
            refresh()
        }
        addKey(controls, "Назад", 1f, keyHeight = 34) { isSettings = false; refresh() }
        root.addView(controls)

        if (clipboardHistory.isEmpty()) {
            root.addView(createLabel("История пока пуста"))
            return
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(4))
        }

        // Two-column grid with square tiles sized to the available screen width.
        val tileSize = ((resources.displayMetrics.widthPixels - dp(30)) / 2)
            .coerceIn(dp(92), dp(220))

        var tileRow: LinearLayout? = null
        clipboardHistory.forEachIndexed { index, item ->
            if (index % 2 == 0) {
                tileRow = newRow()
                content.addView(tileRow)
            }

            val preview = item.replace(Regex("\\s+"), " ").trim().take(90)
            val tile = Button(this).apply {
                text = "${index + 1}.\\n$preview"
                textSize = 10f
                isAllCaps = false
                maxLines = 5
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                includeFontPadding = false
                setTextColor(textColorForTheme())
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(7), dp(7), dp(7), dp(7))
                background = rounded(keyColor, 12)
                elevation = dp(2).toFloat()
                contentDescription = "Вставить запись ${index + 1}: $preview"
                setOnClickListener {
                    currentInputConnection?.commitText(item, 1)
                    isEmoji = false
                    isSymbols = false
                    isAI = false
                    isSettings = false
                    refresh()
                    Toast.makeText(this@AntonInputMethodService, "Текст вставлен", Toast.LENGTH_SHORT).show()
                }
            }
            tileRow!!.addView(tile, LinearLayout.LayoutParams(0, tileSize, 1f).apply {
                setMargins(dp(3), dp(3), dp(3), dp(3))
            })

            if (index == clipboardHistory.lastIndex && index % 2 == 0) {
                tileRow!!.addView(View(this), LinearLayout.LayoutParams(0, tileSize, 1f).apply {
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                })
            }
        }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun clearClipboardHistory() {
        clipboardHistory.clear()
        saveClipboardHistory()
        var cleared = false
        try {
            val manager = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText("", ""))
            cleared = true
        } catch (_: Exception) {
            cleared = false
        }
        showClipboard()
        Toast.makeText(
            this,
            if (cleared) "История и системный буфер очищены" else "История очищена; системный буфер недоступен",
            Toast.LENGTH_LONG
        ).show()
    }

    @Suppress("DEPRECATION")
    private fun showSettings() {
        val root = keyboardRoot ?: return
        root.removeAllViews()
        root.addView(createSettingsLabel("НАСТРОЙКИ"))

        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(createSettingsLabel("ФУНКЦИИ"))

        data class Toggle(val title: String, val enabled: Boolean, val action: () -> Unit)
        val toggles = listOf(
            Toggle("Автокоррекция", autoCorrectionEnabled) { autoCorrectionEnabled = !autoCorrectionEnabled },
            Toggle("Пробелы после знаков", autoPunctuationSpaceEnabled) { autoPunctuationSpaceEnabled = !autoPunctuationSpaceEnabled },
            Toggle("Автозаглавная", autoCapitalizationEnabled) { autoCapitalizationEnabled = !autoCapitalizationEnabled }
        )
        var toggleRow: LinearLayout? = null
        toggles.forEachIndexed { index, item ->
            if (index % 3 == 0) {
                toggleRow = newRow()
                content.addView(toggleRow)
            }
            addTile(toggleRow!!, item.title, if (item.enabled) "ВКЛ" else "ВЫКЛ", item.enabled) {
                item.action()
                saveKeyboardSettings()
                showSettings()
            }
        }

        content.addView(createSettingsLabel("ТЕМА КЛАВИАТУРЫ"))
        val themes = listOf(
            Triple("Klavio Neon", "klavio_neon", Color.rgb(20, 43, 82)),
            Triple("Серая", "gray", Color.rgb(119, 124, 133)),
            Triple("Тёмно-серая", "dark_gray", Color.rgb(47, 52, 61)),
            Triple("Синяя", "blue", Color.rgb(20, 62, 112)),
            Triple("Нежно-синяя", "light_blue", Color.rgb(190, 220, 242)),
            Triple("Светло-зелёная", "light_green", Color.rgb(196, 222, 199)),
            Triple("Стеклянная", "glass", Color.rgb(95, 130, 170)),
            Triple("🎄 Новый год", "new_year", Color.rgb(17, 49, 82)),
        )
        var themeRow: LinearLayout? = null
        themes.forEachIndexed { index, theme ->
            if (index % 3 == 0) {
                themeRow = newRow()
                content.addView(themeRow)
            }
            addThemeTile(themeRow!!, theme.first, theme.second, theme.third)
        }

        content.addView(createSettingsLabel("О ПРИЛОЖЕНИИ"))
        val appInfo = try {
            packageManager.getPackageInfo(packageName, 0)
        } catch (_: Exception) {
            null
        }
        val versionName = appInfo?.versionName?.takeIf { it.isNotBlank() } ?: "не указана"
        val versionCode = if (appInfo == null) "—" else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            appInfo.longVersionCode.toString()
        } else {
            @Suppress("DEPRECATION")
            appInfo.versionCode.toString()
        }
        content.addView(createSettingsLabel("Anton Keyboard  •  версия $versionName  •  сборка $versionCode"))

        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val back = newRow()
        addKey(back, "Готово", 1f, accentColor, keyHeight = 34) {
            isSettings = false
            refresh()
        }
        root.addView(back)
    }

    private fun createSettingsLabel(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(accentColor)
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
    }

    private fun addTile(row: LinearLayout, title: String, subtitle: String, selected: Boolean, action: () -> Unit) {
        val tile = Button(this).apply {
            text = "$title\n$subtitle"
            textSize = 7f
            isAllCaps = false
            setTextColor(if (selected) Color.WHITE else textColorForTheme())
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = rounded(if (selected) violetColor else keyColor, 7)
            elevation = dp(1).toFloat()
            setOnClickListener { action() }
        }
        val params = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
            setMargins(dp(2), dp(2), dp(2), dp(2))
        }
        row.addView(tile, params)
    }

    private fun addThemeTile(row: LinearLayout, label: String, theme: String, swatch: Int) {
        val selected = selectedTheme == theme
        val tile = Button(this).apply {
            text = if (selected) "✓  $label" else label
            textSize = 7f
            isAllCaps = false
            setTextColor(if (theme == "light_blue" || theme == "light_green" || theme == "gray") Color.rgb(25, 32, 42) else Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = 0
            minimumHeight = 0
            background = rounded(if (theme == "glass") Color.argb(185, 95, 130, 170) else swatch, 7)
            setPadding(dp(2), dp(2), dp(2), dp(2))
            setOnClickListener { saveTheme(theme) }
        }
        row.addView(tile, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
            setMargins(dp(2), dp(2), dp(2), dp(2))
        })
    }

    private fun textColorForTheme(): Int {
        return if (selectedTheme == "light_blue" || selectedTheme == "light_green" || selectedTheme == "gray") Color.rgb(25, 32, 42) else Color.WHITE
    }

    private fun showAI(root: LinearLayout) {
        root.addView(createLabel("✦ ПОМОЩНИК"))

        val info = TextView(this).apply {
            text = "Твой интеллектуальный помощник.\n\nДля работы этих функций потребуется защищённый сервер."
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(18), dp(12), dp(18))
            background = rounded(keyColor, 16)
        }

        root.addView(info)

        listOf(
            "✦ Исправить текст",
            "✦ Перефразировать",
            "✦ Сократить текст",
            "✦ Перевести текст"
        ).forEach { label ->
            val row = newRow()

            addKey(row, label, 1f, violetColor) {
                Toast.makeText(
                    this,
                    "Эта функция появится в следующем обновлении",
                    Toast.LENGTH_SHORT
                ).show()
                isAI = false
                isSymbols = false
                isEmoji = false
                isSettings = false
                refresh()
            }

            root.addView(row)
        }

        val row = newRow()

        addKey(row, "Назад к клавиатуре", 1f, accentColor) {
            isAI = false
            isSettings = false
            refresh()
        }

        root.addView(row)
    }

    private fun createLabel(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(accentColor)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(12), dp(8), dp(12))
        }
    }

    private fun newRow(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun addKey(
        row: LinearLayout,
        label: String,
        weight: Float,
        color: Int = keyColor,
        keyHeight: Int = 44,
        repeatAction: (() -> Unit)? = null,
        longPressAction: (() -> Unit)? = null,
        action: () -> Unit
    ): Button {
        // Keep the main glyph in its own centered TextView. Secondary symbols
        // are an independent top-right label, so they cannot shift the letter baseline.
        val keyFrame = FrameLayout(this)
        val button = Button(this).apply {
            text = label
            textSize = when {
                label.length == 1 && label[0].isLetter() -> 23f
                label.length > 6 -> 10f
                else -> 16f
            }
            gravity = Gravity.CENTER
            includeFontPadding = false
            isAllCaps = false
            setTextColor(if (color == violetColor || color == accentColor) Color.WHITE else textColorForTheme())
            setTypeface(Typeface.create("sans-serif", Typeface.NORMAL))
            background = when (selectedTheme) {
                "new_year" -> festiveKeyBackground(color)
                "klavio_neon" -> neonKeyBackground(color)
                else -> rounded(color, 8)
            }
            elevation = dp(3).toFloat()
            if (selectedTheme == "klavio_neon" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                outlineAmbientShadowColor = Color.rgb(20, 170, 255)
                outlineSpotShadowColor = Color.rgb(35, 205, 255)
            }
            minHeight = 0
            minimumHeight = 0
            isFocusable = false
            isSoundEffectsEnabled = false
            setPadding(dp(1), 0, dp(1), 0)
            stateListAnimator = null

            if (repeatAction == null && longPressAction == null) {
                // Use the standard click path for ordinary keys.
                setOnTouchListener { view, event ->
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            performSoftKeyboardVibration()
                            applyNeonKeyPressEffect(view, color, true)
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                            applyNeonKeyPressEffect(view, color, false)
                        }
                    }
                    false
                }
                setOnClickListener { action() }
            } else if (repeatAction == null) {
                val hapticView = this
                val handler = Handler(Looper.getMainLooper())
                var longPressed = false
                var longPressCancelled = false
                val longPressTask = Runnable {
                    if (!longPressCancelled) {
                        longPressed = true
                        performSoftKeyboardVibration()
                        longPressAction?.invoke()
                    }
                }
                setOnTouchListener { view, event ->
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            longPressed = false
                            longPressCancelled = false
                            performSoftKeyboardVibration()
                            applyNeonKeyPressEffect(hapticView, color, true)
                            // A stationary hold selects the secondary symbol; a normal tap inserts the letter.
                            handler.postDelayed(longPressTask, 600L)
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            // Moving outside cancels only the long-press gesture, not the normal tap.
                            if (event.x < 0f || event.x > view.width || event.y < 0f || event.y > view.height) {
                                longPressCancelled = true
                                handler.removeCallbacks(longPressTask)
                                applyNeonKeyPressEffect(hapticView, color, false)
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            handler.removeCallbacks(longPressTask)
                            applyNeonKeyPressEffect(hapticView, color, false)
                            if (!longPressed) action()
                            true
                        }
                        MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                            longPressCancelled = true
                            handler.removeCallbacks(longPressTask)
                            applyNeonKeyPressEffect(hapticView, color, false)
                            true
                        }
                        else -> true
                    }
                }
            } else {
                val hapticView = this
                val handler = Handler(Looper.getMainLooper())
                var repeating = false
                val repeatTask = object : Runnable {
                    override fun run() {
                        repeating = true
                        repeatAction()
                        handler.postDelayed(this, 55L)
                    }
                }
                setOnTouchListener { _, event ->
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            repeating = false
                            performSoftKeyboardVibration()
                            applyNeonKeyPressEffect(hapticView, color, true)
                            handler.postDelayed(repeatTask, 350L)
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            handler.removeCallbacks(repeatTask)
                            applyNeonKeyPressEffect(hapticView, color, false)
                            if (!repeating) action()
                            true
                        }
                        MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                            handler.removeCallbacks(repeatTask)
                            applyNeonKeyPressEffect(hapticView, color, false)
                            true
                        }
                        else -> true
                    }
                }
            }
        }
        keyFrame.addView(button, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        if (label.length == 1 && label[0].isLetter() && !isSymbols) {
            val secondary = secondarySymbol(label.lowercase(Locale.ROOT))
            if (secondary.isNotEmpty()) {
                val secondaryView = TextView(this).apply {
                    text = secondary
                    textSize = 9f
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                    setTextColor(if (selectedTheme == "new_year") Color.rgb(220, 239, 255) else textColorForTheme())
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                    isClickable = false
                    isFocusable = false
                }
                val secondaryParams = FrameLayout.LayoutParams(dp(14), dp(13), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(3)
                    marginEnd = dp(4)
                }
                keyFrame.addView(secondaryView, secondaryParams)
            }
        }

        val params = LinearLayout.LayoutParams(0, dp(keyHeight), weight).apply {
            setMargins(dp(2), dp(2), dp(2), dp(2))
        }
        row.addView(keyFrame, params)
        return button
    }

    private fun secondarySymbol(letter: String): String {
        val symbols = mapOf(
            "й" to "1", "ц" to "2", "у" to "3", "к" to "4", "е" to "5",
            "н" to "6", "г" to "7", "ш" to "8", "щ" to "9", "з" to "0",
            "х" to "-", "ф" to "@", "ы" to "#", "в" to "₽", "а" to "_",
            "п" to "&", "р" to "-", "о" to "+", "л" to "(", "д" to ")",
            "ж" to "/", "э" to "~", "я" to "*", "ч" to "\"", "с" to "€",
            "м" to "£", "и" to "¥", "т" to "?", "ь" to "!", "б" to "%", "ю" to ":"
        )
        return symbols[letter] ?: ""
    }

    private fun neonKeyBackground(color: Int, pressed: Boolean = false): GradientDrawable {
        val top = if (pressed) Color.rgb(65, 205, 255) else lighten(color, 1.42f)
        val middle = if (pressed) Color.rgb(28, 112, 205) else color
        val bottom = if (pressed) Color.rgb(12, 48, 112) else darken(color, 0.68f)

        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(top, middle, bottom)
        ).apply {
            cornerRadius = dp(10).toFloat()
            setStroke(
                dp(if (pressed) 2 else 1),
                if (pressed) Color.rgb(145, 240, 255)
                else Color.argb(235, 55, 215, 255)
            )
        }
    }

    private fun applyNeonKeyPressEffect(view: View, keyColor: Int, pressed: Boolean) {
        if (selectedTheme != "klavio_neon") return

        view.background = neonKeyBackground(keyColor, pressed)
        view.animate().cancel()
        view.animate()
            .scaleX(if (pressed) 0.95f else 1f)
            .scaleY(if (pressed) 0.95f else 1f)
            .alpha(if (pressed) 0.96f else 1f)
            .setDuration(if (pressed) 55L else 105L)
            .start()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            view.translationZ = if (pressed) dp(7).toFloat() else dp(2).toFloat()
        }
    }

    private fun festiveKeyBackground(color: Int): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                lighten(color, 1.22f),
                color,
                darken(color, 0.78f)
            )
        ).apply {
            cornerRadius = dp(9).toFloat()
            setStroke(dp(1), Color.argb(150, 137, 211, 255))
        }
    }

    private fun lighten(color: Int, factor: Float): Int = Color.rgb(
        (Color.red(color) * factor).toInt().coerceAtMost(255),
        (Color.green(color) * factor).toInt().coerceAtMost(255),
        (Color.blue(color) * factor).toInt().coerceAtMost(255)
    )

    private fun darken(color: Int, factor: Float): Int = Color.rgb(
        (Color.red(color) * factor).toInt(),
        (Color.green(color) * factor).toInt(),
        (Color.blue(color) * factor).toInt()
    )

    private fun rounded(color: Int, radius: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }
    }

    private fun refresh() {
        keyboardRoot?.let { renderKeyboard(it) }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
