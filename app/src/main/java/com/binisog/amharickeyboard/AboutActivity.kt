package com.binisog.amharickeyboard

import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.ImageViewCompat

/** About page: app, version, developer, features, privacy and credits. Layout: res/layout/activity_about.xml. */
class AboutActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)
        val dp = resources.displayMetrics.density

        findViewById<View>(R.id.back_button).setOnClickListener { finish() }
        SettingsActivity.roundCorners(findViewById(R.id.about_logo), 20 * dp)
        @Suppress("DEPRECATION")
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
        findViewById<TextView>(R.id.about_version).apply {
            if (version != null) text = getString(R.string.about_version, version) else visibility = View.GONE
        }

        // Features: an icon per line, in the order of R.array.about_feature_items.
        val icons = intArrayOf(
            R.drawable.ic_sym_translate, R.drawable.ic_sym_auto_awesome, R.drawable.ic_sym_swap_horiz,
            R.drawable.ic_sym_draw, R.drawable.ic_sym_history, R.drawable.ic_sym_mood,
            R.drawable.ic_sym_palette, R.drawable.ic_sym_pin,
        )
        val features = findViewById<LinearLayout>(R.id.about_features)
        resources.getStringArray(R.array.about_feature_items).forEachIndexed { i, line ->
            features.addView(featureRow(icons.getOrElse(i) { R.drawable.ic_sym_check_circle }, line), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { if (i > 0) topMargin = (12 * dp).toInt() })
        }

        val credits = findViewById<LinearLayout>(R.id.about_credits)
        getString(R.string.about_credits).split('\n').filter { it.isNotBlank() }.forEachIndexed { i, line ->
            credits.addView(body(line), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { if (i > 0) topMargin = (8 * dp).toInt() })
        }

        val bar = findViewById<View>(R.id.about_bar)
        val scroll = findViewById<View>(R.id.about_scroll)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.about_root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            bar.setPadding(bar.paddingLeft, (12 * dp).toInt() + bars.top, bar.paddingRight, bar.paddingBottom)
            v.setPadding(bars.left, 0, bars.right, 0)
            scroll.setPadding(0, 0, 0, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun featureRow(icon: Int, line: String): View {
        val dp = resources.displayMetrics.density
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            addView(ImageView(this@AboutActivity).apply {
                setImageResource(icon)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(ContextCompat.getColor(context, R.color.ui_primary)))
            }, LinearLayout.LayoutParams((20 * dp).toInt(), (20 * dp).toInt()).apply { topMargin = (1 * dp).toInt() })
            addView(body(line).apply { setTextColor(ContextCompat.getColor(context, R.color.ui_on_surface)) },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = (12 * dp).toInt() })
        }
    }

    private fun body(s: String) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(ContextCompat.getColor(context, R.color.ui_on_surface_variant))
        setLineSpacing(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 3f, resources.displayMetrics), 1f)
    }
}
