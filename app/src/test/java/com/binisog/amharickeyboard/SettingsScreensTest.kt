package com.binisog.amharickeyboard

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceFragmentCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The Settings and About screens open (light and dark) with all their parts.
 * Also saves screenshots to app/build/screenshots for review.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsScreensTest {

    @Test @Config(qualifiers = "w400dp-h800dp-xhdpi")
    fun settingsLight() = settings("settings_light")

    @Test @Config(qualifiers = "w400dp-h800dp-night-xhdpi")
    fun settingsDark() = settings("settings_dark")

    @Test @Config(qualifiers = "w400dp-h800dp-xhdpi")
    fun aboutLight() = about("about_light")

    @Test @Config(qualifiers = "w400dp-h800dp-night-xhdpi")
    fun aboutDark() = about("about_dark")

    private fun settings(name: String) {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        assertTrue("settings list is empty", (fragment.listView.adapter?.itemCount ?: 0) > 20)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.setup_chip).visibility)
        shoot(activity, R.id.app_bar, R.id.settings_scroll, name)
    }

    private fun about(name: String) {
        val activity = Robolectric.buildActivity(AboutActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(8, activity.findViewById<LinearLayout>(R.id.about_features).childCount)
        assertTrue(activity.findViewById<LinearLayout>(R.id.about_credits).childCount >= 3)
        shoot(activity, R.id.about_bar, R.id.about_scroll, name)
    }

    /** Draws the top bar and the whole scrolling content (not only what fits on screen). */
    private fun shoot(activity: Activity, barId: Int, scrollId: Int, name: String) {
        val bar = activity.findViewById<View>(barId)
        val content = (activity.findViewById<ViewGroup>(scrollId)).getChildAt(0)
        val width = activity.resources.displayMetrics.widthPixels
        val exact = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        bar.measure(exact, free); bar.layout(0, 0, width, bar.measuredHeight)
        content.measure(exact, free); content.layout(0, 0, width, content.measuredHeight)
        shadowOf(Looper.getMainLooper()).idle()
        content.measure(exact, free); content.layout(0, 0, width, content.measuredHeight)
        assertTrue(content.measuredHeight > 0)
        val bmp = Bitmap.createBitmap(width, bar.measuredHeight + content.measuredHeight, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(ContextCompat.getColor(activity, R.color.ui_surface))
        bar.draw(c)
        c.translate(0f, bar.measuredHeight.toFloat())
        content.draw(c)
        val dir = File("build/screenshots").apply { mkdirs() }
        val small = Bitmap.createScaledBitmap(bmp, bmp.width / 2, bmp.height / 2, true)
        File(dir, "$name.jpg").outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 80, it) }
    }
}
