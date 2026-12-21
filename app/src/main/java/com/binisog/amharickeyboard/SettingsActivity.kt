package com.binisog.amharickeyboard

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.Outline
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings as SystemSettings
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.TypefaceSpan
import android.view.View
import android.view.ViewOutlineProvider
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.ImageViewCompat
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.binisog.amharickeyboard.core.PhoneticComposer
import com.binisog.amharickeyboard.engine.LanguageModels
import java.util.concurrent.Executors

/**
 * Launcher activity: guides the user through enabling/selecting the keyboard, offers a
 * test field and hosts all preferences. Layout: res/layout/activity_settings.xml.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var enableButton: Button
    private lateinit var selectButton: Button
    private lateinit var setupHint: TextView
    private lateinit var setupChip: View
    private lateinit var setupChipIcon: ImageView
    private lateinit var setupChipText: TextView

    /** Set while the user is in the system keyboard list; we bring them back once enabled. */
    private var waitingForEnable = false
    /** Show the keyboard chooser as soon as this screen has focus again. */
    private var pickerPending = false

    /**
     * Android does not let any app switch itself on as a keyboard (that protects users from
     * hidden keyloggers). We make that one step as short as possible: open the exact system
     * screen, notice the moment the switch is turned on, come straight back here and open
     * the "choose keyboard" dialog automatically.
     */
    private val enabledObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (waitingForEnable && isEnabled()) {
                waitingForEnable = false
                pickerPending = true
                startActivity(
                    Intent(this@SettingsActivity, SettingsActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
            refreshSetupState()
        }
    }

    private fun isEnabled(): Boolean =
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).enabledInputMethodList.any { it.packageName == packageName }

    private fun isSelected(): Boolean =
        SystemSettings.Secure.getString(contentResolver, SystemSettings.Secure.DEFAULT_INPUT_METHOD).orEmpty().startsWith("$packageName/")

    override fun onCreate(savedInstanceState: Bundle?) {
        // Android 15 draws apps edge-to-edge (behind the status and navigation bars).
        // Opt in on every version and pad for the system bars ourselves, so nothing
        // (like the "Enable" button) ends up hidden under a bar.
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        val dp = resources.displayMetrics.density

        val appBar = findViewById<View>(R.id.app_bar)
        roundCorners(findViewById(R.id.app_logo), 8 * dp)
        @Suppress("DEPRECATION")
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
        findViewById<TextView>(R.id.version_pill).apply {
            if (version != null) text = getString(R.string.version_short, version) else visibility = View.GONE
        }
        findViewById<View>(R.id.about_button).setOnClickListener { startActivity(Intent(this, AboutActivity::class.java)) }

        setupChip = findViewById(R.id.setup_chip)
        setupChipIcon = findViewById(R.id.setup_chip_icon)
        setupChipText = findViewById(R.id.setup_chip_text)
        setupHint = findViewById(R.id.setup_hint)
        enableButton = findViewById<Button>(R.id.enable_button).apply {
            setOnClickListener {
                waitingForEnable = true
                startActivity(Intent(SystemSettings.ACTION_INPUT_METHOD_SETTINGS))
                Toast.makeText(this@SettingsActivity, R.string.setup_enable_toast, Toast.LENGTH_LONG).show()
            }
        }
        selectButton = findViewById<Button>(R.id.select_button).apply {
            setOnClickListener { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker() }
        }

        // "Try it here": shows the Ge'ez for Latin typed with any keyboard.
        val preview = findViewById<TextView>(R.id.try_preview)
        findViewById<EditText>(R.id.try_field).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val latin = s?.toString()?.trim().orEmpty()
                preview.text = if (latin.any { it in 'a'..'z' || it in 'A'..'Z' }) {
                    getString(R.string.try_preview, latin, PhoneticComposer.transliterate(latin))
                } else {
                    getString(R.string.try_preview_default)
                }
            }
        })
        findViewById<TextView>(R.id.phonetic_split).text = withCode(getString(R.string.phonetic_split))

        val root = findViewById<View>(R.id.settings_root)
        val scroll = findViewById<View>(R.id.settings_scroll)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            appBar.setPadding(appBar.paddingLeft, (12 * dp).toInt() + bars.top, appBar.paddingRight, appBar.paddingBottom)
            v.setPadding(bars.left, 0, bars.right, 0)
            scroll.setPadding(0, 0, 0, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.settings_container, SettingsFragment()).commit()
        }
        LanguageModels.load(this)
        contentResolver.registerContentObserver(
            SystemSettings.Secure.getUriFor(SystemSettings.Secure.ENABLED_INPUT_METHODS), false, enabledObserver,
        )
        contentResolver.registerContentObserver(
            SystemSettings.Secure.getUriFor(SystemSettings.Secure.DEFAULT_INPUT_METHOD), false, enabledObserver,
        )
    }

    override fun onDestroy() {
        contentResolver.unregisterContentObserver(enabledObserver)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        refreshSetupState()
    }

    override fun onResume() {
        super.onResume()
        refreshSetupState()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The input method picker is a dialog; re-check once it closes.
        if (hasFocus) {
            refreshSetupState()
            if (pickerPending && isEnabled() && !isSelected()) {
                pickerPending = false
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
            }
        }
    }

    private fun refreshSetupState() {
        val enabled = isEnabled()
        val selected = isSelected()
        val ready = enabled && selected
        enableButton.text = getString(if (enabled) R.string.setup_enabled else R.string.setup_enable)
        selectButton.text = getString(if (selected) R.string.setup_selected else R.string.setup_select)
        enableButton.isEnabled = !enabled
        selectButton.isEnabled = enabled && !selected
        // Once set up, the setup buttons step back and the hint explains quick settings.
        enableButton.visibility = if (ready) View.GONE else View.VISIBLE
        selectButton.visibility = if (ready) View.GONE else View.VISIBLE

        setupChip.setBackgroundResource(if (ready) R.drawable.bg_chip_ready else R.drawable.bg_chip_todo)
        val chipColor = ContextCompat.getColor(this, if (ready) R.color.ui_on_primary_container else R.color.ui_on_surface_variant)
        setupChipIcon.setImageResource(if (ready) R.drawable.ic_sym_check_circle else R.drawable.ic_sym_info)
        ImageViewCompat.setImageTintList(setupChipIcon, ColorStateList.valueOf(chipColor))
        setupChipText.setTextColor(chipColor)
        setupChipText.setText(if (ready) R.string.setup_ready else R.string.setup_todo)

        setupHint.text = when {
            !enabled -> getString(R.string.setup_hint_enable)
            !selected -> getString(R.string.setup_hint_select)
            else -> quickSettingsTip()
        }
    }

    /** The "tap ⚙ or long-press አም/En" tip, with the settings icon and the key label in gold. */
    private fun quickSettingsTip(): CharSequence {
        val text = SpannableStringBuilder(getString(R.string.setup_hint_done))
        val gold = ContextCompat.getColor(this, R.color.ui_primary)
        text.indexOf("⚙").takeIf { it >= 0 }?.let { at ->
            ContextCompat.getDrawable(this, R.drawable.ic_sym_settings)?.mutate()?.let { d ->
                val size = (setupHint.textSize * 1.15f).toInt()
                d.setBounds(0, 0, size, size)
                DrawableCompat.setTint(d, gold)
                text.setSpan(ImageSpan(d, ImageSpan.ALIGN_BOTTOM), at, at + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        val key = "አም/En"
        text.indexOf(key).takeIf { it >= 0 }?.let { at ->
            text.setSpan(ForegroundColorSpan(gold), at, at + key.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(TypefaceSpan("monospace"), at, at + key.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return text
    }

    /** Shows the part after the colon in the code font, in gold. */
    private fun withCode(s: String): CharSequence {
        val text = SpannableStringBuilder(s)
        val at = s.indexOf(':') + 1
        if (at in 1 until s.length) {
            text.setSpan(ForegroundColorSpan(ContextCompat.getColor(this, R.color.ui_primary)), at, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(TypefaceSpan("monospace"), at, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return text
    }

    companion object {
        /** Clips a view (the logo) to rounded corners. */
        fun roundCorners(v: View, radius: Float) {
            v.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
            v.clipToOutline = true
        }
    }

    class SettingsFragment : PreferenceFragmentCompat() {

        private val io = Executors.newSingleThreadExecutor()

        /** System photo picker: no storage permission needed. */
        private val pickImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) importBackground { ctx -> BackgroundImage.importFromUri(ctx, uri) }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            // Cards instead of divider lines; the page (setup card + settings) scrolls as one.
            setDivider(null)
            listView.isNestedScrollingEnabled = false
            listView.addItemDecoration(CardGroupDecoration(requireContext()))
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            // Same device-protected store the keyboard reads (see Settings.prefs).
            Settings.prefs(requireContext())
            preferenceManager.setStorageDeviceProtected()
            setPreferencesFromResource(R.xml.preferences, rootKey)

            // Custom colours only matter for the custom theme.
            val customColors = findPreference<Preference>("custom_colors")
            findPreference<ListPreference>("theme")?.let { theme ->
                customColors?.isVisible = theme.value == "custom"
                theme.setOnPreferenceChangeListener { _, v -> customColors?.isVisible = v == "custom"; true }
            }

            findPreference<Preference>("bg_gallery")?.setOnPreferenceClickListener {
                pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                true
            }
            findPreference<Preference>("bg_url")?.setOnPreferenceClickListener {
                askForLink(R.string.pref_bg_url, R.string.pref_bg_url_hint) { link ->
                    importBackground { c -> BackgroundImage.importFromUrl(c, link) }
                }
                true
            }
            findPreference<Preference>("bg_remove")?.setOnPreferenceClickListener {
                val app = requireContext().applicationContext
                io.execute {
                    BackgroundImage.remove(app)
                    activity?.runOnUiThread {
                        bumpBackgroundStamp()
                        updateBackgroundState()
                        toast(getString(R.string.bg_removed))
                    }
                }
                true
            }
            updateBackgroundState()

            findPreference<Preference>("emoticons_add")?.setOnPreferenceClickListener {
                askForLink(R.string.pref_emoticons_add, R.string.pref_emoticons_url_hint) { link -> importEmoticons(link) }
                true
            }
            findPreference<Preference>("emoticons_clear")?.setOnPreferenceClickListener {
                val app = requireContext().applicationContext
                io.execute {
                    CustomEmoticons.clear(app)
                    activity?.runOnUiThread { if (isAdded) toast(getString(R.string.emoticons_cleared)) }
                }
                true
            }
            findPreference<Preference>("about")?.setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), AboutActivity::class.java))
                true
            }
            findPreference<Preference>("history_clear")?.setOnPreferenceClickListener {
                LanguageModels.load(requireContext()) {
                    LanguageModels.clearHistory(requireContext())
                    toast(getString(R.string.history_cleared))
                }
                true
            }
            findPreference<Preference>("clear_learned")?.apply {
                updateLearnedSummary(this)
                setOnPreferenceClickListener {
                    AlertDialog.Builder(requireContext())
                        .setMessage(R.string.pref_clear_confirm)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            LanguageModels.load(requireContext()) {
                                LanguageModels.clearUserData(requireContext())
                                updateLearnedSummary(this)
                                Toast.makeText(requireContext(), R.string.cleared, Toast.LENGTH_SHORT).show()
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                    true
                }
            }
        }

        private fun importEmoticons(link: String) {
            val app = requireContext().applicationContext
            toast(getString(R.string.emoticons_loading))
            io.execute {
                val result = runCatching { CustomEmoticons.importFromUrl(app, link) }
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    result.onSuccess { (kind, n) ->
                        Settings.prefs(app).edit().putBoolean(Settings.KEY_NEW_EMOTICONS, true).apply()
                        toast(if (kind == CustomEmoticons.Added.STICKER) getString(R.string.emoticons_added_sticker) else getString(R.string.emoticons_added_text, n))
                    }.onFailure { e -> toast(getString(R.string.emoticons_failed, e.message ?: e.javaClass.simpleName)) }
                }
            }
        }

        /** Asks for a web link in a dialog. */
        private fun askForLink(title: Int, hint: Int, onLink: (String) -> Unit) {
            val ctx = requireContext()
            val pad = (20 * ctx.resources.displayMetrics.density).toInt()
            val field = EditText(ctx).apply {
                setHint(hint)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                isSingleLine = true
            }
            val box = FrameLayout(ctx).apply { setPadding(pad, pad / 2, pad, 0); addView(field) }
            AlertDialog.Builder(ctx)
                .setTitle(title)
                .setView(box)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val link = field.text.toString().trim()
                    if (link.isNotEmpty()) onLink(link)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        /** Runs an import off the main thread, then tells the keyboard to reload the picture. */
        private fun importBackground(block: (android.content.Context) -> Unit) {
            val app = requireContext().applicationContext
            toast(getString(R.string.bg_loading))
            io.execute {
                val error = runCatching { block(app) }.exceptionOrNull()
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    if (error == null) {
                        bumpBackgroundStamp()
                        updateBackgroundState()
                        toast(getString(R.string.bg_done))
                    } else {
                        toast(getString(R.string.bg_failed, error.message ?: error.javaClass.simpleName))
                    }
                }
            }
        }

        private fun bumpBackgroundStamp() {
            Settings.prefs(requireContext()).edit().putLong(Settings.KEY_BG_STAMP, System.currentTimeMillis()).apply()
        }

        private fun updateBackgroundState() {
            val has = BackgroundImage.exists(requireContext())
            findPreference<Preference>("bg_remove")?.apply {
                isEnabled = has
                summary = if (has) null else getString(R.string.bg_none)
            }
            findPreference<Preference>("bg_dim")?.isEnabled = has
            findPreference<Preference>("key_opacity")?.isEnabled = has
        }

        private fun toast(msg: String) = Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()

        override fun onDestroy() {
            io.shutdown()
            super.onDestroy()
        }

        private fun updateLearnedSummary(p: Preference) {
            LanguageModels.load(requireContext().applicationContext) {
                if (!isAdded) return@load
                val (am, en) = LanguageModels.learnedCounts()
                p.summary = getString(R.string.pref_clear_summary, am, en)
            }
        }
    }
}
