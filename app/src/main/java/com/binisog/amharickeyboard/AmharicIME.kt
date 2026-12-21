package com.binisog.amharickeyboard

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import com.binisog.amharickeyboard.core.EmojiData
import com.binisog.amharickeyboard.core.Ethiopic
import com.binisog.amharickeyboard.core.PhoneticComposer
import com.binisog.amharickeyboard.core.SuggestionEngine
import com.binisog.amharickeyboard.core.TypingHistory
import com.binisog.amharickeyboard.core.layout.Code
import com.binisog.amharickeyboard.core.layout.FieldKind
import com.binisog.amharickeyboard.core.layout.Key
import com.binisog.amharickeyboard.core.layout.KeyboardLayout
import com.binisog.amharickeyboard.core.layout.LayoutOptions
import com.binisog.amharickeyboard.core.layout.Layouts
import com.binisog.amharickeyboard.engine.LanguageModels
import com.binisog.amharickeyboard.engine.HandwritingRecognizer
import com.binisog.amharickeyboard.keyboard.EmojiPanelView
import com.binisog.amharickeyboard.keyboard.HandwritingView
import com.binisog.amharickeyboard.keyboard.InputRootView
import com.binisog.amharickeyboard.keyboard.KeyboardTheme
import com.binisog.amharickeyboard.keyboard.KeyboardView
import com.binisog.amharickeyboard.keyboard.KeyboardView.ShiftState
import com.binisog.amharickeyboard.keyboard.PopupOverlay
import com.binisog.amharickeyboard.keyboard.QuickSettingsView
import com.binisog.amharickeyboard.keyboard.SuggestionStripView
import com.binisog.amharickeyboard.keyboard.SuggestionStripView.Item
import com.binisog.amharickeyboard.keyboard.SuggestionStripView.ItemKind
import java.text.BreakIterator

/**
 * Amharic keyboard input method.
 *
 * The word being typed is kept as *composing text* in the editor (underlined) and mirrored
 * in [composer]; it is committed on space/punctuation/suggestion pick, at which point the
 * engines learn it. Suggestions come from [LanguageModels] and are LRU-cached per query.
 */
class AmharicIME : InputMethodService(), KeyboardView.Listener, SuggestionStripView.Listener, EmojiPanelView.Listener,
    HandwritingView.Listener {

    private enum class InputKind { TEXT, NUMBER, PHONE, RAW }

    private lateinit var settings: Settings
    private var inputRoot: InputRootView? = null
    private var keyboardView: KeyboardView? = null
    private var strip: SuggestionStripView? = null
    private var overlay: PopupOverlay? = null

    /** Alphabetic layout chosen by the user (phonetic / fidel / english). */
    private var alphaLayout = Layouts.PHONETIC
    /** Page currently shown (the alpha layout or a symbols/emoji/number page). */
    private var page = Layouts.PHONETIC
    private var shift = ShiftState.OFF
    private var lastShiftTap = 0L

    private val composer = PhoneticComposer()
    private var prevWord: String? = null
    private var vowelRowBase = -1

    // editor state
    private var inputKind = InputKind.TEXT
    private var fieldKind = FieldKind.TEXT
    private var isPassword = false
    private var suggestionsAllowed = true
    private var learningAllowed = true
    private var editorInfo: EditorInfo? = null

    // spacing state
    private var lastSpaceTime = 0L
    private var spaceFollowsWord = false
    private var justAutoSpaced = false
    /** Time of our own last edit, to tell our cursor updates from the user's. */
    private var lastEditTime = 0L

    // clipboard
    private val clipHistory = ArrayDeque<String>()
    private var showingClipboard = false
    private var clipboard: ClipboardManager? = null
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { captureClip() }

    private val layoutCache = HashMap<String, KeyboardLayout>()

    private val isAmharic: Boolean get() = alphaLayout != Layouts.ENGLISH
    private val engine: SuggestionEngine?
        get() = LanguageModels.engine(if (isAmharic) LanguageModels.Language.AMHARIC else LanguageModels.Language.ENGLISH)

    // ================================================================ lifecycle

    override fun onCreate() {
        super.onCreate()
        Settings.prefs(this).let { p ->
            // "Space after suggestion" may have been switched off by an accidental tap on its
            // quick-settings tile; turn it back on once (it can still be switched off again).
            if (!p.getBoolean(KEY_AUTO_SPACE_RESET, false)) {
                p.edit().putBoolean("auto_space", true).putBoolean(KEY_AUTO_SPACE_RESET, true).apply()
            }
        }
        settings = Settings.load(this)
        alphaLayout = Settings.lastLayout(this).takeIf { it in settings.layouts } ?: settings.layouts.first()
        lastTypingLayout = alphaLayout
        page = alphaLayout
        LanguageModels.load(this) { applyEngineSettings(); updateSuggestions() }
        clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.addPrimaryClipChangedListener(clipListener)
    }

    override fun onDestroy() {
        clipboard?.removePrimaryClipChangedListener(clipListener)
        handRecognizer?.close()
        handRecognizer = null
        LanguageModels.save(this)
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        val root = InputRootView(this)
        root.strip.listener = this
        root.keyboard.listener = this
        root.quickSettings.onTile = ::onQuickTile
        root.quickSettings.onClose = { closeQuickSettings() }
        root.emojiPanel.listener = this
        root.handwriting.listener = this
        inputRoot = root
        strip = root.strip; keyboardView = root.keyboard; overlay = root.overlay
        applySettings()
        // A recreated view (e.g. after rotation) must show the current page right away.
        if (::settings.isInitialized) { renderKeyboard(); updateSuggestions() }
        return root
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    /**
     * Tell the system exactly where the keyboard starts. The app above is resized to end
     * there and keeps receiving touches, even if the keyboard window is taller than the keys.
     */
    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val root = inputRoot ?: return
        val decor = window?.window?.decorView ?: return
        if (isFullscreenMode || !root.isShown) return
        val loc = IntArray(2)
        root.getLocationInWindow(loc)
        val top = loc[1] + root.keyboardTop
        outInsets.contentTopInsets = top
        outInsets.visibleTopInsets = top
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        outInsets.touchableRegion.set(0, top, decor.width, decor.height)
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        editorInfo = info
        val newSettings = Settings.load(this)
        val settingsChanged = !::settings.isInitialized || newSettings.theme != settings.theme ||
            newSettings.numberRow != settings.numberRow || newSettings.hints != settings.hints ||
            newSettings.keyHeightDp != settings.keyHeightDp || newSettings.layouts != settings.layouts
        settings = newSettings
        if (settingsChanged) layoutCache.clear()
        if (alphaLayout != Layouts.HANDWRITING && alphaLayout !in settings.layouts) alphaLayout = settings.layouts.first()
        applySettings()
        applyEngineSettings()

        LanguageModels.ensureUserData(this)
        analyseEditor(info)
        syncComposing() // e.g. the app restarted input after sending and clearing the field
        if (!restarting) {
            textTranslation = null
            closeQuickSettings()
            composer.reset()
            vowelRowBase = -1
            showingClipboard = false
            shift = ShiftState.OFF
            justAutoSpaced = false
            spaceFollowsWord = false
        }
        page = when (inputKind) {
            InputKind.NUMBER -> Layouts.NUMBER_PAD
            InputKind.PHONE -> Layouts.PHONE_PAD
            else -> if (isPassword) Layouts.ENGLISH else alphaLayout
        }
        prevWord = readPrevWord()
        updateAutoShift()
        renderKeyboard()
        updateSuggestions()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        finishHandwriting(commit = true)
        commitComposing(learn = true)
        recordSentence()
        keyboardView?.cancelTouch()
        LanguageModels.save(this)
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        handText = null
        handCandidates = emptyList()
        composer.reset()
        vowelRowBase = -1
        super.onFinishInput()
    }

    override fun onCurrentInputMethodSubtypeChanged(newSubtype: InputMethodSubtype?) {
        super.onCurrentInputMethodSubtypeChanged(newSubtype)
        @Suppress("DEPRECATION")
        val tag = newSubtype?.languageTag?.ifEmpty { newSubtype.locale }.orEmpty()
        val wantEnglish = tag.startsWith("en")
        if (wantEnglish && alphaLayout != Layouts.ENGLISH) switchAlpha(Layouts.ENGLISH)
        else if (!wantEnglish && alphaLayout == Layouts.ENGLISH) {
            switchAlpha(settings.layouts.firstOrNull { it != Layouts.ENGLISH } ?: Layouts.PHONETIC)
        }
    }

    private fun applyEngineSettings() {
        LanguageModels.amharic?.emojiSuggestions = settings.emojiSuggestions
        LanguageModels.english?.emojiSuggestions = settings.emojiSuggestions
    }

    private fun applySettings() {
        val theme = KeyboardTheme.resolve(this, settings.theme, settings.customColors)
        keyboardView?.apply {
            this.theme = theme
            keyHeightDp = settings.keyHeightDp
            showPreview = settings.preview
            spaceSwipeEnabled = settings.spaceCursor
            oneHanded = when (settings.oneHanded) { "left" -> -1; "right" -> 1; else -> 0 }
            keyAlpha = settings.keyOpacity * 255 / 100
        }
        strip?.theme = theme
        overlay?.theme = theme
        inputRoot?.setKeyboardBackground(theme.background)
        applyBackgroundImage()
    }

    private var bgBitmap: android.graphics.Bitmap? = null
    private var bgLoadedStamp = -1L

    /** Shows the user's background picture, decoding it off the main thread when it changed. */
    private fun applyBackgroundImage() {
        val stamp = settings.bgStamp
        if (stamp != bgLoadedStamp) {
            bgLoadedStamp = stamp
            val app = applicationContext
            Thread {
                val bmp = runCatching { BackgroundImage.load(app) }.getOrNull()
                mainHandler.post {
                    if (bgLoadedStamp == stamp) { bgBitmap = bmp; showBackgroundImage() }
                }
            }.apply { name = "amkb-bg"; priority = Thread.MIN_PRIORITY }.start()
        }
        showBackgroundImage()
    }

    private fun showBackgroundImage() {
        val bmp = bgBitmap
        inputRoot?.setBackgroundImage(bmp, settings.bgDim)
        keyboardView?.transparentBackground = bmp != null
        strip?.transparentBackground = bmp != null
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun analyseEditor(info: EditorInfo) {
        val type = info.inputType
        val cls = type and InputType.TYPE_MASK_CLASS
        val variation = type and InputType.TYPE_MASK_VARIATION
        inputKind = when {
            type == InputType.TYPE_NULL -> InputKind.RAW
            cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_DATETIME -> InputKind.NUMBER
            cls == InputType.TYPE_CLASS_PHONE -> InputKind.PHONE
            else -> InputKind.TEXT
        }
        isPassword = cls == InputType.TYPE_CLASS_TEXT && variation in setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        ) || (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        fieldKind = when (variation) {
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> FieldKind.EMAIL
            InputType.TYPE_TEXT_VARIATION_URI -> FieldKind.URL
            else -> FieldKind.TEXT
        }.takeIf { cls == InputType.TYPE_CLASS_TEXT } ?: FieldKind.TEXT
        // Many apps (TikTok comments and captions, some chat apps) flag ordinary text boxes as
        // "no suggestions". By default we still suggest there, from the dictionary, but we do
        // not learn or keep history in such boxes, in case the app set the flag for privacy.
        val noSuggest = (type and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0
        suggestionsAllowed = settings.suggestions && !isPassword && fieldKind == FieldKind.TEXT &&
            inputKind == InputKind.TEXT && (!noSuggest || settings.suggestEverywhere)
        val incognito = (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        // Before the first unlock nothing learned could be saved, so do not learn at all.
        learningAllowed = settings.learn && !incognito && !settings.incognito && !isPassword && !noSuggest && inputKind == InputKind.TEXT &&
            DirectBoot.isUnlocked(this)
    }

    // ================================================================ keyboard rendering

    private fun renderKeyboard() {
        val kv = keyboardView ?: return
        val l = currentLayout()
        kv.setLayout(l)
        kv.shiftState = if (l.shiftable) shift else ShiftState.OFF
        kv.spaceLabel = if (page == alphaLayout || page == Layouts.ENGLISH) {
            if (settings.incognito) "🕶 ${l.spaceLabel}".trim() else l.spaceLabel
        } else ""
        kv.enterLabel = enterLabel()
        val root = inputRoot ?: return
        if (root.panel == InputRootView.Panel.KEYS || root.panel == InputRootView.Panel.HANDWRITING) {
            if (handwritingActive) {
                root.handwriting.theme = KeyboardTheme.resolve(this, settings.theme, settings.customColors)
                if (root.panel != InputRootView.Panel.HANDWRITING) {
                    root.showPanel(InputRootView.Panel.HANDWRITING)
                    prepareHandwriting()
                }
            } else if (root.panel == InputRootView.Panel.HANDWRITING) {
                finishHandwriting(commit = true)
                root.showPanel(InputRootView.Panel.KEYS)
            }
        }
    }

    private fun currentLayout(): KeyboardLayout {
        val opts = LayoutOptions(numberRow = settings.numberRow, hints = settings.hints, fieldKind = fieldKind, amharic = isAmharic)
        val shifted = shift != ShiftState.OFF && (page == Layouts.PHONETIC || page == Layouts.ENGLISH)
        val cacheKey = "$page|$opts|$shifted"
        return layoutCache.getOrPut(cacheKey) {
            val base = Layouts.build(page, opts)
            if (!shifted) base else base.copy(rows = base.rows.map { row -> row.map { shiftKey(it) } })
        }
    }

    private fun shiftKey(k: Key): Key = when (page) {
        Layouts.PHONETIC -> Layouts.phoneticShifted(k, settings.hints)
        else -> if (!k.isFunction && k.label.length == 1 && k.label[0].isLetter()) {
            k.copy(label = k.label.uppercase(), output = k.output.uppercase(),
                popup = k.popup.map { p -> p.copy(label = p.label.uppercase(), output = p.output.uppercase()) })
        } else k
    }

    private fun enterLabel(): String {
        val info = editorInfo ?: return "↵"
        if (info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) return "↵"
        return when (info.imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_GO -> "→"
            EditorInfo.IME_ACTION_SEARCH -> "🔍"
            EditorInfo.IME_ACTION_SEND -> "➤"
            EditorInfo.IME_ACTION_NEXT -> "⇥"
            EditorInfo.IME_ACTION_DONE -> "✓"
            EditorInfo.IME_ACTION_PREVIOUS -> "⇤"
            else -> "↵"
        }
    }

    private fun switchAlpha(id: String) {
        commitComposing(learn = true)
        if (id != Layouts.HANDWRITING) lastTypingLayout = id
        alphaLayout = id
        page = id
        shift = ShiftState.OFF
        vowelRowBase = -1
        if (id != Layouts.HANDWRITING) Settings.setLastLayout(this, id) // reopen on a typing layout
        updateAutoShift()
        renderKeyboard()
        updateSuggestions()
    }

    private fun setPage(id: String) {
        page = id
        renderKeyboard()
    }

    // ================================================================ KeyboardView.Listener

    override fun onKeyDown(key: Key) {
        val kv = keyboardView ?: return
        if (settings.haptic) kv.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        if (settings.sound) {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val fx = when (key.code) {
                Code.DELETE -> AudioManager.FX_KEYPRESS_DELETE
                Code.SPACE -> AudioManager.FX_KEYPRESS_SPACEBAR
                Code.ENTER -> AudioManager.FX_KEYPRESS_RETURN
                else -> AudioManager.FX_KEYPRESS_STANDARD
            }
            am?.playSoundEffect(fx, -1f)
        }
    }

    override fun onKey(key: Key) {
        editSerial++
        syncComposing()
        textTranslation = null // typing goes on: drop a pending translation offer
        if (key.code != Code.DELETE) lastPick = null
        when (key.code) {
            Code.CHAR -> {
                handleText(key.output)
                if (shift == ShiftState.ON) { shift = ShiftState.OFF; renderKeyboard() }
            }
            Code.SHIFT -> toggleShift()
            Code.DELETE -> handleDelete(repeat = 0)
            Code.ENTER -> handleEnter()
            Code.SPACE -> handleSpace()
            Code.SYMBOLS -> setPage(Layouts.SYMBOLS)
            Code.PAGE -> setPage(key.output)
            Code.ALPHA -> setPage(if (isPassword) Layouts.ENGLISH else alphaLayout)
            Code.LANGUAGE -> cycleLayout()
            Code.EMOJI -> openEmojiPanel()
        }
    }

    override fun onDeleteRepeat(repeat: Int) {
        if (repeat > 18) deleteWordBefore() else handleDelete(repeat)
    }

    override fun onCursorMove(delta: Int) {
        commitComposing(learn = false)
        val code = if (delta < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        repeat(kotlin.math.abs(delta)) { sendDownUpKeyEvents(code) }
    }

    override fun onLanguageLongPress() = openQuickSettings(QUICK_MAIN)

    override fun onDeleteSwipe(words: Int) {
        lastPick = null
        repeat(words) { deleteWordBefore() }
    }

    override fun onOneHandedAction(action: Int) {
        val next = if (action == KeyboardView.ONE_HANDED_SWITCH) {
            if (settings.oneHanded == "left") "right" else "left"
        } else "off"
        Settings.prefs(this).edit().putString("one_handed", next).apply()
        reloadSettings()
    }

    /** Hands over to the system's voice typing keyboard (e.g. Google voice typing). */
    private fun startVoiceTyping() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val target = imm?.enabledInputMethodList.orEmpty().asSequence()
            .filter { it.packageName != packageName }
            .flatMap { imi -> imm!!.getEnabledInputMethodSubtypeList(imi, true).asSequence().map { imi to it } }
            .firstOrNull { (_, sub) -> sub.mode == "voice" }
        if (target == null) {
            Toast.makeText(this, R.string.voice_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        commitComposing(learn = true)
        val (imi, sub) = target
        if (Build.VERSION.SDK_INT >= 28) {
            switchInputMethod(imi.id, sub)
        } else {
            val token = window?.window?.attributes?.token ?: return
            @Suppress("DEPRECATION") imm!!.setInputMethodAndSubtype(token, imi.id, sub)
        }
    }

    override fun onSpaceLongPress() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showInputMethodPicker()
    }

    private fun toggleShift() {
        val now = SystemClock.uptimeMillis()
        shift = when (shift) {
            ShiftState.LOCKED -> ShiftState.OFF
            ShiftState.ON -> if (now - lastShiftTap < 400) ShiftState.LOCKED else ShiftState.OFF
            ShiftState.OFF -> ShiftState.ON
        }
        lastShiftTap = now
        renderKeyboard()
    }

    private fun cycleLayout() {
        // Handwriting is not in the cycle: from it, the language key goes back to typing.
        if (alphaLayout == Layouts.HANDWRITING) {
            finishHandwriting(commit = true)
            switchAlpha(typingLayoutToReturnTo())
            return
        }
        val list = settings.layouts
        val next = list[(list.indexOf(alphaLayout) + 1) % list.size]
        if (next == alphaLayout && list.size == 1) {
            // Only one layout enabled: fall through to the next input method.
            if (Build.VERSION.SDK_INT >= 28) {
                switchToNextInputMethod(false)
            } else {
                val token = window?.window?.attributes?.token ?: return
                @Suppress("DEPRECATION")
                (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.switchToNextInputMethod(token, false)
            }
            return
        }
        switchAlpha(next)
    }

    // ================================================================ text input

    private fun handleText(text: String) {
        if (text.isEmpty()) return
        val singleCodePoint = text.codePointCount(0, text.length) == 1
        val latinSequence = text.all { it.isLetter() || it == '`' || it == '\'' } && text.none { Character.isSurrogate(it) }
        when {
            singleCodePoint && text.length == 1 -> handleChar(text[0])
            latinSequence && page == alphaLayout -> text.forEach(::handleChar)
            else -> { // emoji, ".com", multi-char symbols
                commitComposing(learn = true)
                currentInputConnection?.commitText(text, 1)
                justAutoSpaced = false
                afterCommit()
            }
        }
    }

    private fun canCompose(): Boolean = inputKind == InputKind.TEXT && !(isPassword && page == Layouts.ENGLISH)

    private fun handleChar(c: Char) {
        val ic = currentInputConnection ?: return
        showingClipboard = false
        val composing = canCompose()
        val phonetic = alphaLayout == Layouts.PHONETIC && page == Layouts.PHONETIC
        when {
            composing && phonetic && (isAsciiLetter(c) || c == '`' || (c == '\'' && !composer.isEmpty)) -> {
                if (composer.text.all { it.isDigit() } && !composer.isEmpty) commitComposing(learn = false)
                composer.type(c)
                updateComposing()
            }
            composing && isAmharic && Ethiopic.isWordChar(c) -> {
                if (composer.text.all { it.isDigit() } && !composer.isEmpty) commitComposing(learn = false)
                composer.appendLiteral(c.toString())
                vowelRowBase = if (alphaLayout == Layouts.FIDEL) Ethiopic.rowOf(c)?.base ?: -1 else -1
                updateComposing()
            }
            composing && !isAmharic && (c.isLetter() || (c == '\'' && !composer.isEmpty)) -> {
                composer.appendLiteral(c.toString())
                updateComposing()
            }
            composing && isAmharic && c in '0'..'9' && (composer.isEmpty || composer.text.all { it.isDigit() }) && page != Layouts.NUMBER_PAD -> {
                // Digits are composed so the strip can offer the Ge'ez numeral (2026 → ፳፻፳፮).
                composer.appendLiteral(c.toString())
                updateComposing()
            }
            else -> {
                val isPunct = c in ".,;:!?)]}" || c in Ethiopic.punctuation
                if (justAutoSpaced && isPunct && composer.isEmpty) {
                    // "word ።" → "word።": punctuation swaps with the space a suggestion added.
                    val before = ic.getTextBeforeCursor(1, 0)?.toString()
                    if (before == " ") ic.deleteSurroundingText(1, 0)
                }
                commitComposing(learn = true)
                if (inputKind == InputKind.RAW) sendKeyChar(c) else ic.commitText(c.toString(), 1)
                if (Ethiopic.isSentenceEnd(c)) recordSentence()
                justAutoSpaced = false
                spaceFollowsWord = false
                afterCommit()
            }
        }
    }

    private fun isAsciiLetter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'

    private fun updateComposing() {
        val ic = currentInputConnection ?: return
        lastEditTime = SystemClock.uptimeMillis()
        justAutoSpaced = false
        if (composer.isEmpty) {
            ic.setComposingText("", 1)
            ic.finishComposingText()
            vowelRowBase = -1
        } else {
            ic.setComposingText(composer.text, 1)
        }
        updateSuggestions()
    }

    /** Commits the composing word as typed. */
    private fun commitComposing(learn: Boolean) {
        if (composer.isEmpty) return
        val word = composer.text
        currentInputConnection?.finishComposingText()
        composer.reset()
        vowelRowBase = -1
        if (learn) learnWord(word)
        prevWord = word
    }

    private fun learnWord(word: String) {
        if (!learningAllowed || word.all { it.isDigit() }) return
        val isEthiopic = word.any(Ethiopic::isEthiopic)
        val e = LanguageModels.engine(if (isEthiopic) LanguageModels.Language.AMHARIC else LanguageModels.Language.ENGLISH) ?: return
        val normalized = if (!isEthiopic && word.length > 1 && word[0].isUpperCase() && word.drop(1).none { it.isUpperCase() }) {
            word.lowercase()
        } else word
        val p = prevWord?.let { if (!isEthiopic && it.length > 1 && it[0].isUpperCase() && it.drop(1).none { c -> c.isUpperCase() }) it.lowercase() else it }
        if (e.learn(p, normalized)) LanguageModels.noteLearned(this)
    }

    private fun handleSpace() {
        val ic = currentInputConnection ?: return
        val now = SystemClock.uptimeMillis()
        showingClipboard = false
        if (!composer.isEmpty) {
            commitComposing(learn = true)
            ic.commitText(" ", 1)
            lastSpaceTime = now
            spaceFollowsWord = true
        } else if (settings.doubleSpacePeriod && spaceFollowsWord && now - lastSpaceTime < 600 &&
            ic.getTextBeforeCursor(1, 0)?.toString() == " "
        ) {
            ic.deleteSurroundingText(1, 0)
            ic.commitText(if (isAmharic) "${Ethiopic.FULL_STOP} " else ". ", 1)
            recordSentence()
            spaceFollowsWord = false
            lastSpaceTime = 0
        } else {
            if (inputKind == InputKind.RAW) sendKeyChar(' ') else ic.commitText(" ", 1)
            spaceFollowsWord = false
            lastSpaceTime = now
        }
        justAutoSpaced = false
        if (page != alphaLayout && page == Layouts.SYMBOLS) setPage(alphaLayout)
        afterCommit()
    }

    private fun handleEnter() {
        val ic = currentInputConnection ?: return
        commitComposing(learn = true)
        recordSentence() // before "send" clears the field
        justAutoSpaced = false
        val info = editorInfo
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val noEnterAction = info != null && (info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        when {
            inputKind == InputKind.RAW -> sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            !noEnterAction && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED ->
                ic.performEditorAction(action)
            else -> ic.commitText("\n", 1)
        }
        afterCommit()
    }

    private fun handleDelete(repeat: Int) {
        val ic = currentInputConnection ?: return
        justAutoSpaced = false
        spaceFollowsWord = false
        showingClipboard = false
        if (repeat == 0 && composer.isEmpty && undoPick(ic)) return
        lastPick = null
        if (!composer.isEmpty) {
            composer.backspace()
            if (alphaLayout == Layouts.FIDEL && !composer.isEmpty) vowelRowBase = -1
            updateComposing()
            return
        }
        val selected = ic.getSelectedText(0)
        when {
            !selected.isNullOrEmpty() -> ic.commitText("", 1)
            inputKind == InputKind.RAW -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            else -> {
                val before = ic.getTextBeforeCursor(32, 0)
                if (before.isNullOrEmpty()) {
                    sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL) // let the app handle e.g. chip deletion
                } else {
                    ic.deleteSurroundingText(lastGraphemeLength(before.toString()), 0)
                }
            }
        }
        if (repeat == 0) resumeComposingWordBeforeCursor(ic)
        afterCommit(updateContext = composer.isEmpty)
    }

    /** Length in UTF-16 units of the last user-perceived character (emoji, flags, ZWJ sequences). */
    private fun lastGraphemeLength(s: String): Int {
        val it = BreakIterator.getCharacterInstance()
        it.setText(s)
        val end = it.last()
        val start = it.previous()
        return if (start == BreakIterator.DONE) 1 else (end - start).coerceAtLeast(1)
    }

    /**
     * After deleting back into a word, make it composing again so suggestions reappear and
     * the word can be completed or corrected.
     */
    private fun resumeComposingWordBeforeCursor(ic: InputConnection) {
        if (!suggestionsAllowed || !canCompose()) return
        val after = ic.getTextAfterCursor(1, 0)
        if (!after.isNullOrEmpty() && isWordChar(after[0])) return
        val before = ic.getTextBeforeCursor(SuggestionEngine.MAX_WORD + 1, 0)?.toString() ?: return
        var i = before.length
        while (i > 0 && isWordChar(before[i - 1])) i--
        val word = before.substring(i)
        if (word.isEmpty() || word.length > SuggestionEngine.MAX_WORD || i == 0 && before.length > SuggestionEngine.MAX_WORD) return
        ic.beginBatchEdit()
        ic.deleteSurroundingText(word.length, 0)
        ic.setComposingText(word, 1)
        ic.endBatchEdit()
        lastEditTime = SystemClock.uptimeMillis()
        composer.setWord(word)
        prevWord = readPrevWord()
        updateSuggestions()
    }

    private fun isWordChar(c: Char): Boolean = if (isAmharic) Ethiopic.isWordChar(c) else (c.isLetter() || c == '\'')

    private fun deleteWordBefore() {
        val ic = currentInputConnection ?: return
        if (!composer.isEmpty) {
            composer.reset()
            ic.setComposingText("", 1)
            ic.finishComposingText()
            updateSuggestions()
            return
        }
        val before = ic.getTextBeforeCursor(64, 0)?.toString() ?: return
        if (before.isEmpty()) return
        var i = before.length
        while (i > 0 && before[i - 1].isWhitespace()) i--
        val wordEnd = i
        while (i > 0 && (Ethiopic.isWordChar(before[i - 1]) || before[i - 1].isLetterOrDigit())) i--
        if (i == wordEnd && i > 0) i-- // a lone symbol
        ic.deleteSurroundingText(before.length - i, 0)
        afterCommit()
    }

    /** Re-reads the context after text was committed or deleted. */
    private fun afterCommit(updateContext: Boolean = true) {
        lastEditTime = SystemClock.uptimeMillis()
        rememberPendingSentence()
        if (updateContext && composer.isEmpty) prevWord = readPrevWord()
        updateAutoShift()
        updateSuggestions()
    }

    /** The word right before the cursor, if it is separated by spaces only (bigram context). */
    private fun readPrevWord(): String? {
        if (!suggestionsAllowed) return null
        val before = currentInputConnection?.getTextBeforeCursor(64, 0)?.toString() ?: return null
        val s = if (composer.isEmpty) before else before.dropLast(composer.text.length)
        val trimmed = s.trimEnd(' ')
        if (trimmed.isEmpty() || trimmed.length == s.length) return null
        var i = trimmed.length
        while (i > 0 && (Ethiopic.isWordChar(trimmed[i - 1]) || trimmed[i - 1].isLetter() || trimmed[i - 1] == '\'')) i--
        return trimmed.substring(i).takeIf { it.isNotEmpty() }
    }

    private fun updateAutoShift() {
        if (shift == ShiftState.LOCKED) return
        val wasOn = shift == ShiftState.ON
        val want = page == Layouts.ENGLISH && settings.autoCap && composer.isEmpty && inputKind == InputKind.TEXT &&
            !isPassword && fieldKind == FieldKind.TEXT && editorInfo?.let { info ->
                (currentInputConnection?.getCursorCapsMode(info.inputType) ?: 0) != 0
            } == true
        shift = if (want) ShiftState.ON else ShiftState.OFF
        if (want != wasOn) renderKeyboard()
    }

    // ================================================================ cursor tracking

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (handText != null) {
            val own = SystemClock.uptimeMillis() - lastEditTime <= OWN_EDIT_WINDOW_MS
            if (!own && (candidatesEnd == -1 || newSelStart != candidatesEnd || newSelEnd != candidatesEnd)) {
                finishHandwriting(commit = true) // the user tapped elsewhere: keep the text as it is
                updateSuggestions()
            }
            return
        }
        if (composer.isEmpty) onSelectionChanged(newSelStart, newSelEnd)
        // The app emptied the field by itself (e.g. its own send button): keep what was sent.
        if (newSelStart == 0 && newSelEnd == 0 && oldSelStart > 0 && candidatesEnd == -1 &&
            SystemClock.uptimeMillis() - lastEditTime > OWN_EDIT_WINDOW_MS
        ) {
            syncComposing()
            pendingSentence?.let { LanguageModels.recordHistory(this, it) }
            pendingSentence = null
        }
        // Updates arriving right after our own edits are usually stale (they describe the
        // editor before our latest change, e.g. the delete that preceded re-composing a word).
        // Acting on them used to cancel the word being edited, so suggestions stopped after
        // deleting and retyping.
        val ownEdit = SystemClock.uptimeMillis() - lastEditTime <= OWN_EDIT_WINDOW_MS
        if (!composer.isEmpty && !ownEdit && (candidatesEnd == -1 || newSelStart != candidatesEnd || newSelEnd != candidatesEnd)) {
            // The user moved the cursor away from the word being composed.
            composer.reset()
            vowelRowBase = -1
            currentInputConnection?.finishComposingText()
            prevWord = readPrevWord()
            updateAutoShift()
            updateSuggestions()
        } else if (composer.isEmpty && SystemClock.uptimeMillis() - lastEditTime > OWN_EDIT_WINDOW_MS &&
            (newSelStart != oldSelStart || newSelEnd != oldSelEnd)
        ) {
            // Jumps (taps elsewhere): refresh the context word, and if the cursor now sits at
            // the end of a word, pick that word up again so it can be continued with suggestions.
            justAutoSpaced = false
            spaceFollowsWord = false
            lastPick = null
            if (newSelStart == newSelEnd && candidatesEnd == -1) resumeComposingAt(newSelStart)
            if (composer.isEmpty) prevWord = readPrevWord()
            updateAutoShift()
            updateSuggestions()
        }
    }

    /** Makes the word ending at absolute position [cursor] composing again (no text is rewritten). */
    private fun resumeComposingAt(cursor: Int) {
        if (!suggestionsAllowed || !canCompose() || cursor <= 0) return
        val ic = currentInputConnection ?: return
        val after = ic.getTextAfterCursor(1, 0)
        if (!after.isNullOrEmpty() && isWordChar(after[0])) return
        val before = ic.getTextBeforeCursor(SuggestionEngine.MAX_WORD + 1, 0)?.toString() ?: return
        var i = before.length
        while (i > 0 && isWordChar(before[i - 1])) i--
        val word = before.substring(i)
        if (word.isEmpty() || (i == 0 && before.length > SuggestionEngine.MAX_WORD)) return
        if (!ic.setComposingRegion(cursor - word.length, cursor)) return
        lastEditTime = SystemClock.uptimeMillis()
        composer.setWord(word)
        prevWord = readPrevWord()
    }

    // ================================================================ suggestions strip

    private fun updateSuggestions() {
        val s = strip ?: return
        if (showingClipboard) { s.show(clipItems()); return }
        textTranslation?.let { s.show(textTranslationItems(it)); return }
        if (handwritingActive) {
            s.show(if (handCandidates.isEmpty()) toolbar() else handCandidates.take(MAX_STRIP + 2).mapIndexed { i, c ->
                Item(c, if (i == 0) ItemKind.BEST else ItemKind.SUGGESTION, tag = TAG_HAND)
            })
            return
        }
        if (alphaLayout == Layouts.FIDEL && vowelRowBase >= 0 && !composer.isEmpty) {
            val row = Ethiopic.rows.firstOrNull { it.base == vowelRowBase }
            if (row != null) { s.show(row.allForms.map { Item(it.toString(), ItemKind.VOWEL) }); return }
        }
        if (!suggestionsAllowed) { s.show(toolbar()); return }
        val e = engine
        if (e == null) {
            s.show(if (!composer.isEmpty) listOf(Item(getString(R.string.loading), ItemKind.INFO)) else toolbar())
            return
        }
        val typed = composer.text
        val fromHistory = historyItem(typed)
        if (typed.isEmpty()) {
            val predictions = if (settings.nextWord && prevWord != null) e.suggest(prevWord, "").suggestions else emptyList()
            val items = listOfNotNull(fromHistory) + predictions.take(MAX_STRIP).mapIndexed { i, sg -> toItem(sg, i == 0) }
            s.show(if (items.isEmpty()) toolbar() else items)
            return
        }
        val r = e.suggest(prevWord, typed, composer.hasOpenSyllable, MAX_STRIP)
        val items = ArrayList<Item>()
        if (!typed.all { it.isDigit() }) items.add(Item(typed, if (r.typedIsWord) ItemKind.SUGGESTION else ItemKind.TYPED, tag = TAG_TYPED))
        r.suggestions.filter { it.kind != SuggestionEngine.Kind.EMOJI || canDrawEmoji(it.word) }
            .forEachIndexed { i, sg -> items.add(toItem(sg, i == 0)) }
        // A sentence typed before that starts like this one: offered right after the typed word.
        fromHistory?.let { items.add(minOf(1, items.size), it) }
        // Translation of the word being typed (or of the best completion), shown third so it
        // is visible without scrolling: "selam" → ⇄ hello, "water" → ⇄ ውሃ.
        translationItems(typed, r).takeIf { it.isNotEmpty() }?.let { tr ->
            items.addAll(minOf(2, items.size), tr)
        }
        s.show(items)
    }

    /** "📜 …" continuation of a sentence from the typing history. */
    private fun historyItem(typed: String): Item? {
        if (!settings.history || !learningAllowed || LanguageModels.history.size == 0) return null
        if (typed.all { it.isDigit() } && typed.isNotEmpty()) return null
        val before = currentInputConnection?.getTextBeforeCursor(300, 0)?.toString() ?: return null
        val context = TypingHistory.currentSentenceWords(if (typed.isEmpty()) before else before.dropLast(typed.length))
        val cont = LanguageModels.history.continuation(context, typed) ?: return null
        val label = if (cont.length > 32) cont.take(31) + "…" else cont
        return Item("📜 $label", ItemKind.SUGGESTION, value = cont, tag = TAG_HISTORY)
    }

    /**
     * Apps can change or clear the text behind the keyboard's back, most often with their own
     * Send button. The word being composed would then survive in [composer] and come back
     * with the next key press. So before acting on input, check that the word is really
     * still before the cursor; if not, drop it. If the field was emptied, the word was sent:
     * learn it and record the sentence, as if it had been finished with a space.
     */
    private fun syncComposing() {
        if (composer.isEmpty) return
        val ic = currentInputConnection ?: return
        val word = composer.text
        val before = ic.getTextBeforeCursor(word.length + 1, 0)?.toString() ?: return // cannot verify
        if (before.endsWith(word)) return
        composer.reset()
        vowelRowBase = -1
        ic.finishComposingText()
        if (before.isEmpty()) {
            learnWord(word)
            if (settings.history && learningAllowed) {
                val sentence = listOfNotNull(pendingSentence, word).joinToString(" ").trim()
                if (sentence.isNotEmpty()) LanguageModels.recordHistory(this, sentence)
            }
            pendingSentence = null
        }
        prevWord = readPrevWord()
        updateSuggestions()
    }

    /** The sentence being typed, recorded if the app clears the field (its own "send" button). */
    private var pendingSentence: String? = null

    private fun rememberPendingSentence() {
        if (!settings.history || !learningAllowed || inputKind != InputKind.TEXT) return
        val before = currentInputConnection?.getTextBeforeCursor(500, 0)?.toString() ?: return
        pendingSentence = TypingHistory.lastSentence(before).takeIf { it.isNotEmpty() }
    }

    /** Records the sentence just finished (or the text so far) into the typing history. */
    private fun recordSentence() {
        pendingSentence = null
        if (!settings.history || !learningAllowed || inputKind != InputKind.TEXT) return
        val before = currentInputConnection?.getTextBeforeCursor(500, 0)?.toString() ?: return
        val sentence = TypingHistory.lastSentence(before)
        if (sentence.isNotEmpty()) LanguageModels.recordHistory(this, sentence)
    }

    // ---------------------------------------------------------------- text translation

    /** Pending translation of selected text or of the current sentence. */
    private data class TextTranslation(val source: String, val result: String, val replaceSelection: Boolean)
    private var textTranslation: TextTranslation? = null

    private fun textTranslationItems(t: TextTranslation): List<Item> {
        val label = if (t.result.length > 40) t.result.take(39) + "…" else t.result
        return listOf(
            Item("✕", ItemKind.ACTION, ACTION_CLOSE_TRANSLATION),
            Item("⇄ $label", ItemKind.BEST, value = t.result, tag = if (t.replaceSelection) TAG_SELECTION else TAG_SENTENCE),
            Item("📋", ItemKind.ACTION, ACTION_COPY_TRANSLATION),
        )
    }

    /** Selected several words? Offer their translation (tap to replace the selection). */
    private fun onSelectionChanged(start: Int, end: Int) {
        val wasShowing = textTranslation?.replaceSelection == true
        if (start == end || !settings.translate) {
            if (wasShowing) { textTranslation = null; updateSuggestions() }
            return
        }
        val tr = LanguageModels.translator ?: return
        val selected = currentInputConnection?.getSelectedText(0)?.toString()?.trim()
        if (selected.isNullOrEmpty() || selected.length > 1000 || selected.none { it.isLetter() }) return
        textTranslation = TextTranslation(selected, tr.translateText(selected), replaceSelection = true)
        updateSuggestions()
    }

    /** Toolbar ⇄: translate the sentence before the cursor. */
    private fun translateCurrentSentence() {
        val tr = LanguageModels.translator ?: return
        commitComposing(learn = true)
        val before = currentInputConnection?.getTextBeforeCursor(500, 0)?.toString() ?: return
        // the last sentence before the cursor, including its own full stop if it has one
        val trimmed = before.trimEnd()
        val body = trimmed.trimEnd { it in SENTENCE_ENDS }
        val source = trimmed.substring(body.indexOfLast { it in SENTENCE_ENDS } + 1).trim()
        if (source.none { it.isLetter() }) {
            Toast.makeText(this, R.string.translate_nothing, Toast.LENGTH_SHORT).show()
            return
        }
        textTranslation = TextTranslation(source, tr.translateText(source), replaceSelection = false)
        updateSuggestions()
    }

    private fun applyTextTranslation(item: Item, ic: InputConnection) {
        val t = textTranslation ?: return
        ic.beginBatchEdit()
        if (item.tag == TAG_SENTENCE) {
            val before = ic.getTextBeforeCursor(500, 0)?.toString().orEmpty()
            val trailing = before.length - before.trimEnd().length
            if (before.trimEnd().endsWith(t.source)) ic.deleteSurroundingText(t.source.length + trailing, 0)
            ic.commitText(item.value + if (trailing > 0) " " else "", 1)
        } else {
            ic.commitText(item.value, 1) // replaces the selection
        }
        ic.endBatchEdit()
        textTranslation = null
        afterCommit()
    }

    private fun translationItems(typed: String, r: SuggestionEngine.Result): List<Item> {
        val translator = LanguageModels.translator ?: return emptyList()
        if (!settings.translate || typed.all { it.isDigit() }) return emptyList()
        val sources = buildList {
            add(typed)
            r.suggestions.firstOrNull { it.kind == SuggestionEngine.Kind.COMPLETION }?.let { add(it.word) }
        }
        for (src in sources) {
            val out = translator.translate(src, limit = 2)
            if (out.isEmpty()) continue
            val capital = src.firstOrNull()?.isUpperCase() == true
            return out.map { t ->
                val v = if (capital && t.firstOrNull()?.isLowerCase() == true) t.replaceFirstChar { it.uppercaseChar() } else t
                Item("⇄ $v", ItemKind.SUGGESTION, value = v, tag = TAG_TRANSLATION)
            }
        }
        return emptyList()
    }

    private fun toItem(sg: SuggestionEngine.Suggestion, best: Boolean): Item {
        val tag = when (sg.kind) {
            SuggestionEngine.Kind.EMOJI -> TAG_EMOJI
            SuggestionEngine.Kind.NUMERAL -> TAG_NUMERAL
            else -> ""
        }
        return Item(sg.word, if (best && sg.kind != SuggestionEngine.Kind.EMOJI) ItemKind.BEST else ItemKind.SUGGESTION, tag = tag)
    }

    private fun toolbar(): List<Item> = listOf(
        Item("😊", ItemKind.ACTION, ACTION_EMOJI),
        Item("📋", ItemKind.ACTION, ACTION_CLIPBOARD),
        Item("📜", ItemKind.ACTION, ACTION_HISTORY),
        Item("⇄", ItemKind.ACTION, ACTION_TRANSLATE),
        Item(if (isAmharic) "ሀ ⇄ A" else "A ⇄ ሀ", ItemKind.ACTION, ACTION_LANGUAGE),
        Item("✍", ItemKind.ACTION, ACTION_HANDWRITING),
        Item("🎤", ItemKind.ACTION, ACTION_VOICE),
        Item("⚙", ItemKind.ACTION, ACTION_SETTINGS),
        Item("⌄", ItemKind.ACTION, ACTION_HIDE),
    )

    private fun clipItems(): List<Item> {
        val close = Item("✕", ItemKind.ACTION, ACTION_CLOSE_CLIPS)
        if (clipHistory.isEmpty()) return listOf(close, Item(getString(R.string.clipboard_empty), ItemKind.INFO))
        return listOf(close) + clipHistory.map { clip ->
            val oneLine = clip.replace('\n', ' ')
            Item(if (oneLine.length > 28) oneLine.take(27) + "…" else oneLine, ItemKind.CLIP, clip)
        }
    }

    override fun onStripItem(item: Item) {
        editSerial++
        syncComposing()
        val ic = currentInputConnection ?: return
        if (item.tag == TAG_HAND) { commitHand(item.value, space = true); return }
        when (item.kind) {
            ItemKind.ACTION -> onToolbar(item.value)
            ItemKind.CLIP -> {
                commitComposing(learn = true)
                ic.commitText(item.value, 1)
                showingClipboard = false
                afterCommit()
            }
            ItemKind.VOWEL -> {
                composer.replaceLast(item.value[0])
                vowelRowBase = -1
                updateComposing()
            }
            ItemKind.TYPED, ItemKind.SUGGESTION, ItemKind.BEST -> pickSuggestion(item, ic)
            ItemKind.INFO -> Unit
        }
    }

    private fun pickSuggestion(item: Item, ic: InputConnection) {
        val autoSpace = settings.autoSpace && fieldKind == FieldKind.TEXT && inputKind == InputKind.TEXT
        if (item.tag == TAG_SELECTION || item.tag == TAG_SENTENCE) { applyTextTranslation(item, ic); return }
        val typed = composer.text
        lastEditTime = SystemClock.uptimeMillis() // the selection updates that follow are ours
        when (item.tag) {
            TAG_HISTORY -> {
                // the continuation replaces the partly typed word and adds the following words
                composer.reset()
                vowelRowBase = -1
                commitWithSpace(ic, item.value, autoSpace)
            }
            TAG_EMOJI -> {
                val hadWord = !composer.isEmpty
                commitComposing(learn = true)
                commitWithSpace(ic, (if (hadWord) " " else "") + item.value, autoSpace)
            }
            TAG_NUMERAL -> {
                composer.reset()
                commitWithSpace(ic, item.value, autoSpace)
            }
            else -> {
                // One commit for word + space: it replaces the composing region, and some editors
                // dropped a second commit sent right after it, so no space appeared.
                commitWithSpace(ic, item.value, autoSpace)
                composer.reset()
                vowelRowBase = -1
                learnWord(item.value)
                prevWord = item.value
                // only corrections are undone; a completion of the typed word is simply backspaced
                if (typed.isNotEmpty() && !item.value.startsWith(typed, ignoreCase = true)) lastPick = Pick(item.value, typed, if (autoSpace) " " else "")
            }
        }
        justAutoSpaced = autoSpace
        spaceFollowsWord = autoSpace
        lastSpaceTime = SystemClock.uptimeMillis()
        val keepJustAutoSpaced = justAutoSpaced
        val keepPick = lastPick
        afterCommit()
        justAutoSpaced = keepJustAutoSpaced
        lastPick = keepPick
    }

    /**
     * Commits [text] followed by a space. When a space already follows the cursor, the cursor
     * just moves past it instead of doubling it.
     */
    private fun commitWithSpace(ic: InputConnection, text: String, space: Boolean) {
        if (!space) { ic.commitText(text, 1); return }
        val after = ic.getTextAfterCursor(1, 0)
        if (!after.isNullOrEmpty() && after[0] == ' ') { ic.commitText(text, 2); return }
        ic.commitText("$text ", 1)
        ensureSpaceAfter(text)
    }

    /** Counts key presses and strip taps, so a delayed check knows whether the user moved on. */
    private var editSerial = 0

    /**
     * Some apps drop the trailing space of a commit. Shortly after, check that the space is
     * really there and add it if the word is still the last thing before the cursor.
     */
    private fun ensureSpaceAfter(word: String) {
        val serial = editSerial
        mainHandler.postDelayed({
            if (serial != editSerial || !composer.isEmpty) return@postDelayed
            val ic = currentInputConnection ?: return@postDelayed
            val before = ic.getTextBeforeCursor(word.length + 1, 0)?.toString() ?: return@postDelayed
            val after = ic.getTextAfterCursor(1, 0)
            if (before.endsWith(word) && (after.isNullOrEmpty() || after[0] != ' ')) {
                lastEditTime = SystemClock.uptimeMillis()
                ic.commitText(" ", 1)
            }
        }, SPACE_CHECK_DELAY_MS)
    }

    /** A suggestion that replaced what was typed; backspace right after it brings the typed word back. */
    private data class Pick(val picked: String, val typed: String, val suffix: String)
    private var lastPick: Pick? = null

    /** Backspace right after picking a correction: put back what the user had typed. */
    private fun undoPick(ic: InputConnection): Boolean {
        val pick = lastPick ?: return false
        lastPick = null
        val tail = pick.picked + pick.suffix
        val before = ic.getTextBeforeCursor(tail.length, 0)?.toString() ?: return false
        if (before != tail || !canCompose()) return false
        ic.beginBatchEdit()
        ic.deleteSurroundingText(tail.length, 0)
        ic.setComposingText(pick.typed, 1)
        ic.endBatchEdit()
        lastEditTime = SystemClock.uptimeMillis()
        composer.setWord(pick.typed)
        vowelRowBase = -1
        prevWord = readPrevWord()
        updateSuggestions()
        return true
    }

    override fun onStripItemLongPress(item: Item): Boolean {
        if (item.kind != ItemKind.SUGGESTION && item.kind != ItemKind.BEST) return false
        if (item.tag.isNotEmpty()) return false
        val e = LanguageModels.engine(
            if (item.value.any(Ethiopic::isEthiopic)) LanguageModels.Language.AMHARIC else LanguageModels.Language.ENGLISH,
        ) ?: return false
        e.forget(item.value)
        e.forget(item.value.lowercase())
        LanguageModels.save(this)
        Toast.makeText(this, getString(R.string.removed_suggestion, item.value), Toast.LENGTH_SHORT).show()
        updateSuggestions()
        return true
    }

    private fun onToolbar(action: String) {
        when (action) {
            ACTION_EMOJI -> openEmojiPanel()
            ACTION_CLIPBOARD -> { showingClipboard = true; updateSuggestions() }
            ACTION_HISTORY -> openQuickSettings(QUICK_HISTORY)
            ACTION_TRANSLATE -> translateCurrentSentence()
            ACTION_CLOSE_CLIPS -> { showingClipboard = false; updateSuggestions() }
            ACTION_LANGUAGE -> cycleLayout()
            ACTION_HIDE -> requestHideSelf(0)
            ACTION_CLOSE_TRANSLATION -> { textTranslation = null; updateSuggestions() }
            ACTION_COPY_TRANSLATION -> textTranslation?.let { t ->
                clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("translation", t.result))
                Toast.makeText(this, R.string.translation_copied, Toast.LENGTH_SHORT).show()
            }
            ACTION_SETTINGS -> openQuickSettings(QUICK_MAIN)
            ACTION_VOICE -> startVoiceTyping()
            ACTION_HANDWRITING -> toggleHandwriting()
        }
    }

    // ================================================================ handwriting

    private var handRecognizer: HandwritingRecognizer? = null
    /** Language written on the pad: "am" or "en". */
    private var handLang = "am"
    /** Recognised text shown as the composing (underlined) text, not yet final. */
    private var handText: String? = null
    private var handCandidates: List<String> = emptyList()
    /** Bumped whenever the ink is cleared, so late recognition results are dropped. */
    private var handSerial = 0
    /** The typing layout to go back to from handwriting. */
    private var lastTypingLayout = Layouts.PHONETIC

    private val handwritingActive: Boolean
        get() = page == Layouts.HANDWRITING && inputKind == InputKind.TEXT && !isPassword

    private fun toggleHandwriting() {
        if (alphaLayout == Layouts.HANDWRITING) {
            finishHandwriting(commit = true)
            switchAlpha(typingLayoutToReturnTo())
        } else {
            switchAlpha(Layouts.HANDWRITING)
        }
    }

    private fun typingLayoutToReturnTo(): String =
        lastTypingLayout.takeIf { it in settings.layouts } ?: settings.layouts.first()

    private fun handLanguageName() = if (handLang == "am") "Amharic" else "English"

    private fun prepareHandwriting() {
        val hv = inputRoot?.handwriting ?: return
        hv.setLanguageLabel(if (handLang == "am") "አም" else "En")
        val rec = handRecognizer?.takeIf { it.languageTag == handLang }
            ?: HandwritingRecognizer(handLang).also { handRecognizer?.close(); handRecognizer = it }
        val show = { state: HandwritingRecognizer.State ->
            hv.setStatus(when (state) {
                HandwritingRecognizer.State.READY, HandwritingRecognizer.State.NOT_READY -> getString(R.string.hw_ready)
                HandwritingRecognizer.State.DOWNLOADING -> getString(R.string.hw_downloading, handLanguageName())
                HandwritingRecognizer.State.FAILED -> getString(R.string.hw_failed)
                HandwritingRecognizer.State.UNSUPPORTED -> getString(R.string.hw_unsupported)
            })
        }
        runCatching {
            rec.prepare { state, _ -> if (handRecognizer === rec) show(state) }
        }.onFailure { show(HandwritingRecognizer.State.FAILED) }
    }

    override fun onInk(strokes: List<HandwritingView.Stroke>, width: Int, height: Int) {
        val rec = handRecognizer ?: return
        if (rec.state != HandwritingRecognizer.State.READY) { prepareHandwriting(); return }
        val serial = handSerial
        val before = currentInputConnection?.getTextBeforeCursor(40, 0)?.toString().orEmpty()
        val pre = handText?.let { before.removeSuffix(it) } ?: before
        rec.recognize(strokes, width, height, pre) { candidates ->
            if (serial != handSerial || !handwritingActive || candidates.isEmpty()) return@recognize
            val ic = currentInputConnection ?: return@recognize
            val best = candidates.first()
            lastEditTime = SystemClock.uptimeMillis()
            ic.setComposingText(best, 1)
            handText = best
            handCandidates = candidates
            updateSuggestions()
        }
    }

    /** Makes [text] final (replacing the recognised text), optionally followed by a space. */
    private fun commitHand(text: String, space: Boolean) {
        val ic = currentInputConnection ?: return
        lastEditTime = SystemClock.uptimeMillis()
        val withSpace = space && settings.autoSpace
        ic.commitText(if (withSpace) "$text " else text, 1)
        text.split(' ').filter { it.isNotBlank() }.forEach { learnWord(it); prevWord = it }
        clearHandState()
        spaceFollowsWord = withSpace
        lastSpaceTime = SystemClock.uptimeMillis()
        afterCommit()
    }

    /** Leaves handwriting: keeps ([commit]) or drops the recognised text, and clears the ink. */
    private fun finishHandwriting(commit: Boolean) {
        val text = handText
        if (text != null) {
            val ic = currentInputConnection
            if (commit) ic?.finishComposingText() else { ic?.setComposingText("", 1); ic?.finishComposingText() }
            if (commit) text.split(' ').filter { it.isNotBlank() }.forEach { learnWord(it) }
        }
        clearHandState()
    }

    private fun clearHandState() {
        handText = null
        handCandidates = emptyList()
        handSerial++
        inputRoot?.handwriting?.clearInk()
    }

    override fun onHandwritingAction(action: Int) {
        editSerial++
        val hv = inputRoot?.handwriting
        when (action) {
            HandwritingView.ACTION_SPACE -> {
                val t = handText
                if (t != null) commitHand(t, space = true) else { inputRoot?.handwriting?.clearInk(); handleSpace() }
            }
            HandwritingView.ACTION_DELETE -> when {
                handText != null -> { finishHandwriting(commit = false); updateSuggestions() }
                hv?.hasInk == true -> clearHandState()
                else -> handleDelete(repeat = 0)
            }
            HandwritingView.ACTION_ENTER -> {
                handText?.let { commitHand(it, space = false) }
                handleEnter()
            }
            HandwritingView.ACTION_CLEAR -> {
                finishHandwriting(commit = false)
                updateSuggestions()
                if (handRecognizer?.state != HandwritingRecognizer.State.READY) prepareHandwriting()
            }
            HandwritingView.ACTION_LANGUAGE -> {
                handText?.let { commitHand(it, space = false) }
                handLang = if (handLang == "am") "en" else "am"
                prepareHandwriting()
                updateSuggestions()
            }
            HandwritingView.ACTION_KEYBOARD -> toggleHandwriting()
        }
    }

    // ================================================================ emoji panel

    private fun openEmojiPanel(select: String? = null) {
        val root = inputRoot ?: return
        commitComposing(learn = true)
        root.emojiPanel.theme = KeyboardTheme.resolve(this, settings.theme, settings.customColors)
        val recent = recentEmoji()
        val customTexts = CustomEmoticons.texts(this)
        val stickers = CustomEmoticons.stickers(this)
        // GIF (what the user downloaded) comes right after Recent so it is easy to find.
        val tabs = buildList {
            add(EmojiPanelView.Tab(EmojiPanelView.RECENT, "🕘", recent.filter(::canDrawEmoji)))
            add(EmojiPanelView.Tab(EmojiPanelView.MY_PACKS, "GIF", customTexts, stickers))
            // Older Android versions lack newer emoji; hide the ones this phone would draw as boxes.
            EmojiData.CATEGORIES.forEach { add(EmojiPanelView.Tab(it.id, it.icon, it.items.filter(::canDrawEmoji))) }
        }
        val prefs = Settings.prefs(this)
        val newPack = prefs.getBoolean(Settings.KEY_NEW_EMOTICONS, false)
        if (newPack) prefs.edit().putBoolean(Settings.KEY_NEW_EMOTICONS, false).apply()
        val first = when {
            select != null -> select
            newPack -> EmojiPanelView.MY_PACKS // just added: show it
            recent.isNotEmpty() -> EmojiPanelView.RECENT
            else -> EmojiData.SMILEYS.id
        }
        root.emojiPanel.show(tabs, first)
        root.showPanel(InputRootView.Panel.EMOJI)
    }

    private val glyphPaint = android.graphics.Paint()
    private val drawableEmoji = HashMap<String, Boolean>()

    /** Whether this phone's fonts can draw [emoji] (Android 7 lacks many newer ones). */
    private fun canDrawEmoji(emoji: String): Boolean =
        Build.VERSION.SDK_INT < 23 ||
            drawableEmoji.getOrPut(emoji) { runCatching { glyphPaint.hasGlyph(emoji) }.getOrDefault(true) }

    private fun recentEmoji(): List<String> =
        Settings.prefs(this).getString(KEY_RECENT_EMOJI, null)?.split(RECENT_SEPARATOR)?.filter { it.isNotEmpty() } ?: emptyList()

    override fun onEmoji(text: String) {
        val ic = currentInputConnection ?: return
        ic.commitText(text, 1)
        val recent = EmojiData.pushRecent(recentEmoji(), text)
        Settings.prefs(this).edit().putString(KEY_RECENT_EMOJI, recent.joinToString(RECENT_SEPARATOR)).apply()
        afterCommit()
    }

    override fun onSticker(file: java.io.File) {
        val info = editorInfo ?: return
        val ic = currentInputConnection ?: return
        val mime = CustomEmoticons.mimeType(file)
        val accepted = EditorInfoCompat.getContentMimeTypes(info)
        if (accepted.none { ClipDescription.compareMimeTypes(mime, it) }) {
            Toast.makeText(this, R.string.sticker_not_supported, Toast.LENGTH_SHORT).show()
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.stickers", file)
        val content = InputContentInfoCompat(uri, ClipDescription(file.name, arrayOf(mime)), null)
        val flags = if (Build.VERSION.SDK_INT >= 25) {
            InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION
        } else {
            grantUriPermission(info.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            0
        }
        InputConnectionCompat.commitContent(ic, info, content, flags, null)
    }

    override fun onStickerLongPress(file: java.io.File) {
        CustomEmoticons.removeSticker(file)
        Toast.makeText(this, R.string.sticker_removed, Toast.LENGTH_SHORT).show()
        openEmojiPanel(EmojiPanelView.MY_PACKS)
    }

    override fun onAddEmoticons() {
        onEmojiClose()
        startActivity(Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun onEmojiDelete() = handleDelete(repeat = 0)

    override fun onEmojiSpace() = handleSpace()

    override fun onEmojiClose() {
        inputRoot?.showPanel(InputRootView.Panel.KEYS)
        renderKeyboard()
        updateSuggestions()
    }

    // ================================================================ quick settings

    /** Which quick-settings page is open, or null when the keys are shown. */
    private var quickPage: String? = null

    private fun openQuickSettings(page: String) {
        val root = inputRoot ?: return
        commitComposing(learn = true)
        quickPage = page
        root.quickSettings.theme = KeyboardTheme.resolve(this, settings.theme, settings.customColors)
        if (page == QUICK_HISTORY) {
            val entries = LanguageModels.history.all().take(40)
            val tiles = listOf(
                QuickSettingsView.Tile(QUICK_BACK, "←", getString(R.string.qs_back)),
                QuickSettingsView.Tile("history_toggle", "📜", getString(R.string.qs_history), if (settings.history) getString(R.string.qs_on) else getString(R.string.qs_off), settings.history),
                QuickSettingsView.Tile("history_clear", "🗑", getString(R.string.qs_history_clear)),
            ) + entries.mapIndexed { i, e -> QuickSettingsView.Tile("hist:$i", "", if (e.length > 60) e.take(59) + "…" else e) }
            val title = if (entries.isEmpty()) getString(R.string.qs_history_empty) else getString(R.string.qs_history_title)
            root.quickSettings.show(title, tiles, columns = if (entries.isEmpty()) 3 else 1)
            root.showPanel(InputRootView.Panel.QUICK_SETTINGS)
            return
        }
        if (page == QUICK_THEMES) {
            val names = resources.getStringArray(R.array.theme_entries)
            val values = resources.getStringArray(R.array.theme_values)
            val tiles = listOf(QuickSettingsView.Tile(QUICK_BACK, "←", getString(R.string.qs_back))) +
                values.mapIndexed { i, v ->
                    QuickSettingsView.Tile(
                        id = "theme:$v", icon = if (v == settings.theme) "✓" else "", title = names[i],
                        active = v == settings.theme, swatch = KeyboardTheme.resolve(this, v, settings.customColors),
                    )
                }
            root.quickSettings.show(getString(R.string.qs_choose_theme), tiles)
        } else {
            root.quickSettings.show(getString(R.string.qs_title), mainQuickTiles())
        }
        root.showPanel(InputRootView.Panel.QUICK_SETTINGS)
    }

    private fun closeQuickSettings() {
        quickPage = null
        inputRoot?.showPanel(InputRootView.Panel.KEYS)
        renderKeyboard()
        updateSuggestions()
    }

    private fun mainQuickTiles(): List<QuickSettingsView.Tile> {
        val on = getString(R.string.qs_on)
        val off = getString(R.string.qs_off)
        fun state(b: Boolean) = if (b) on else off
        val themeName = resources.getStringArray(R.array.theme_entries)
            .getOrNull(resources.getStringArray(R.array.theme_values).indexOf(settings.theme)) ?: settings.theme
        val heightName = resources.getStringArray(R.array.key_height_entries)
            .getOrNull(resources.getStringArray(R.array.key_height_values).indexOf(settings.keyHeightDp.toString())) ?: "${settings.keyHeightDp}"
        val oneHandedName = getString(when (settings.oneHanded) {
            "left" -> R.string.one_handed_left; "right" -> R.string.one_handed_right; else -> R.string.one_handed_off
        })
        val layoutName = when (alphaLayout) {
            Layouts.FIDEL -> "ፊደል"
            Layouts.ENGLISH -> "English"
            else -> "አማርኛ"
        }
        return listOf(
            QuickSettingsView.Tile(QUICK_THEMES, "🎨", getString(R.string.pref_theme), themeName),
            QuickSettingsView.Tile("key_height", "↕", getString(R.string.pref_key_height), heightName),
            QuickSettingsView.Tile("layout", "⌨", getString(R.string.qs_layout), layoutName),
            QuickSettingsView.Tile("sound", "🔊", getString(R.string.qs_sound), state(settings.sound), settings.sound),
            QuickSettingsView.Tile("haptic", "📳", getString(R.string.qs_vibrate), state(settings.haptic), settings.haptic),
            QuickSettingsView.Tile("preview", "🔍", getString(R.string.qs_preview), state(settings.preview), settings.preview),
            QuickSettingsView.Tile("number_row", "🔢", getString(R.string.qs_number_row), state(settings.numberRow), settings.numberRow),
            QuickSettingsView.Tile("suggestions", "💡", getString(R.string.qs_suggestions), state(settings.suggestions), settings.suggestions),
            QuickSettingsView.Tile("translate", "⇄", getString(R.string.qs_translate), state(settings.translate), settings.translate),
            QuickSettingsView.Tile("emoji_suggestions", "😊", getString(R.string.qs_emoji), state(settings.emojiSuggestions), settings.emojiSuggestions),
            QuickSettingsView.Tile("one_handed", "🤚", getString(R.string.qs_one_handed), oneHandedName, settings.oneHanded != "off"),
            QuickSettingsView.Tile("incognito", "🕶", getString(R.string.qs_incognito), state(settings.incognito), settings.incognito),
            QuickSettingsView.Tile("voice", "🎤", getString(R.string.qs_voice)),
            QuickSettingsView.Tile("handwriting", "✍", getString(R.string.qs_handwriting), state(alphaLayout == Layouts.HANDWRITING), alphaLayout == Layouts.HANDWRITING),
            QuickSettingsView.Tile("auto_space", "␣", getString(R.string.qs_auto_space), state(settings.autoSpace), settings.autoSpace),
            QuickSettingsView.Tile("double_space", "።", getString(R.string.qs_double_space), state(settings.doubleSpacePeriod), settings.doubleSpacePeriod),
            QuickSettingsView.Tile("learn", "🧠", getString(R.string.qs_learn), state(settings.learn), settings.learn),
            QuickSettingsView.Tile(QUICK_HISTORY, "📜", getString(R.string.qs_history), state(settings.history), settings.history),
            QuickSettingsView.Tile("background", "🖼", getString(R.string.qs_background)),
            QuickSettingsView.Tile("all_settings", "⚙", getString(R.string.qs_all_settings)),
            QuickSettingsView.Tile("about", "ℹ", getString(R.string.cat_about)),
        )
    }

    private fun onQuickTile(id: String) {
        val prefs = Settings.prefs(this)
        fun toggle(key: String, current: Boolean) = prefs.edit().putBoolean(key, !current).apply()
        when {
            id == QUICK_BACK -> { openQuickSettings(QUICK_MAIN); return }
            id == QUICK_THEMES -> { openQuickSettings(QUICK_THEMES); return }
            id == QUICK_HISTORY -> { openQuickSettings(QUICK_HISTORY); return }
            id == "history_toggle" -> toggle("history", settings.history)
            id == "history_clear" -> {
                LanguageModels.clearHistory(this)
                Toast.makeText(this, R.string.history_cleared, Toast.LENGTH_SHORT).show()
            }
            id.startsWith("hist:") -> {
                val text = LanguageModels.history.all().getOrNull(id.removePrefix("hist:").toInt()) ?: return
                closeQuickSettings()
                commitComposing(learn = false)
                currentInputConnection?.commitText(text, 1)
                afterCommit()
                return
            }
            id.startsWith("theme:") -> prefs.edit().putString("theme", id.removePrefix("theme:")).apply()
            id == "key_height" -> {
                val values = resources.getStringArray(R.array.key_height_values)
                val next = values[(values.indexOf(settings.keyHeightDp.toString()) + 1).mod(values.size)]
                prefs.edit().putString("key_height", next).apply()
            }
            id == "layout" -> { cycleLayout(); reloadSettings(); openQuickSettings(QUICK_MAIN); return }
            id == "sound" -> toggle("sound", settings.sound)
            id == "haptic" -> toggle("haptic", settings.haptic)
            id == "preview" -> toggle("preview", settings.preview)
            id == "number_row" -> toggle("number_row", settings.numberRow)
            id == "suggestions" -> toggle("suggestions", settings.suggestions)
            id == "translate" -> toggle("translate", settings.translate)
            id == "emoji_suggestions" -> toggle("emoji_suggestions", settings.emojiSuggestions)
            id == "auto_space" -> toggle("auto_space", settings.autoSpace)
            id == "incognito" -> toggle("incognito", settings.incognito)
            id == "one_handed" -> {
                val next = when (settings.oneHanded) { "off" -> "right"; "right" -> "left"; else -> "off" }
                prefs.edit().putString("one_handed", next).apply()
            }
            id == "voice" -> { closeQuickSettings(); startVoiceTyping(); return }
            id == "handwriting" -> { closeQuickSettings(); toggleHandwriting(); return }
            id == "double_space" -> toggle("double_space", settings.doubleSpacePeriod)
            id == "learn" -> toggle("learn", settings.learn)
            id == "background" || id == "all_settings" || id == "about" -> {
                closeQuickSettings()
                val target = if (id == "about") AboutActivity::class.java else SettingsActivity::class.java
                startActivity(Intent(this, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            }
        }
        reloadSettings()
        openQuickSettings(quickPage ?: QUICK_MAIN) // redraw tiles with the new state (live preview)
    }

    /** Re-reads preferences after a quick-settings change and applies them immediately. */
    private fun reloadSettings() {
        settings = Settings.load(this)
        layoutCache.clear()
        applySettings()
        applyEngineSettings()
        editorInfo?.let { analyseEditor(it) }
        renderKeyboard()
    }

    // ================================================================ clipboard

    private fun captureClip() {
        val clip = runCatching { clipboard?.primaryClip }.getOrNull() ?: return
        // Password managers mark copied secrets as sensitive; never keep those.
        if (clip.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true) return
        if (isPassword) return
        val text = clip.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim() ?: return
        if (text.isEmpty() || text.length > 5000) return
        clipHistory.remove(text)
        clipHistory.addFirst(text)
        while (clipHistory.size > MAX_CLIPS) clipHistory.removeLast()
        if (showingClipboard) updateSuggestions()
    }

    companion object {
        private const val MAX_STRIP = 8
        private const val OWN_EDIT_WINDOW_MS = 250L
        private const val MAX_CLIPS = 12
        private const val TAG_TYPED = "typed"
        private const val TAG_EMOJI = "emoji"
        private const val TAG_NUMERAL = "numeral"
        private const val TAG_TRANSLATION = "translation"
        private const val ACTION_EMOJI = "emoji"
        private const val ACTION_CLIPBOARD = "clipboard"
        private const val ACTION_CLOSE_CLIPS = "close_clips"
        private const val ACTION_LANGUAGE = "language"
        private const val ACTION_SETTINGS = "settings"
        private const val ACTION_HIDE = "hide"
        private const val ACTION_VOICE = "voice"
        private const val ACTION_HANDWRITING = "handwriting"
        private const val TAG_HAND = "handwriting"
        private const val KEY_AUTO_SPACE_RESET = "auto_space_reset_v2"
        private const val SPACE_CHECK_DELAY_MS = 120L
        private const val QUICK_MAIN = "main"
        private const val QUICK_THEMES = "themes"
        private const val QUICK_BACK = "back"
        private const val QUICK_HISTORY = "history"
        private const val KEY_RECENT_EMOJI = "recent_emoji"
        private const val RECENT_SEPARATOR = "\u001F"
        private const val SENTENCE_ENDS = "።.!?፧\n"
        private const val ACTION_HISTORY = "history"
        private const val ACTION_TRANSLATE = "translate"
        private const val ACTION_CLOSE_TRANSLATION = "close_translation"
        private const val ACTION_COPY_TRANSLATION = "copy_translation"
        private const val TAG_HISTORY = "history"
        private const val TAG_SELECTION = "selection_translation"
        private const val TAG_SENTENCE = "sentence_translation"
    }
}
