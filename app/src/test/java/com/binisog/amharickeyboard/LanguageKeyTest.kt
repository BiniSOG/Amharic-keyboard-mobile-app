package com.binisog.amharickeyboard

import android.os.Looper
import android.text.InputType
import android.view.inputmethod.EditorInfo
import com.binisog.amharickeyboard.core.layout.Code
import com.binisog.amharickeyboard.core.layout.Key
import com.binisog.amharickeyboard.keyboard.InputRootView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** The language key switches between typing layouts only; handwriting opens only from ✍. */
@RunWith(RobolectricTestRunner::class)
class LanguageKeyTest {

    @Test
    fun languageKeyNeverOpensHandwriting() {
        // A layout choice saved by the earlier version, which had handwriting in the list.
        Settings.prefs(RuntimeEnvironment.getApplication()).edit()
            .putStringSet("layouts", setOf("am_phonetic", "en", "am_hand")).apply()
        val ime = Robolectric.buildService(AmharicIME::class.java).create().get()
        val root = ime.onCreateInputView() as InputRootView
        ime.onStartInputView(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT }, false)
        shadowOf(Looper.getMainLooper()).idle()

        repeat(6) {
            ime.onKey(Key("🌐", code = Code.LANGUAGE))
            shadowOf(Looper.getMainLooper()).idle()
            assertNotEquals(InputRootView.Panel.HANDWRITING, root.panel)
            assertEquals(InputRootView.Panel.KEYS, root.panel)
        }
    }
}
