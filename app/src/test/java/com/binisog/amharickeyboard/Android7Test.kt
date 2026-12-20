package com.binisog.amharickeyboard

import android.inputmethodservice.InputMethodService
import android.os.Looper
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.EditText
import com.binisog.amharickeyboard.core.layout.Code
import com.binisog.amharickeyboard.core.layout.Key
import com.binisog.amharickeyboard.keyboard.InputRootView
import com.binisog.amharickeyboard.keyboard.SuggestionStripView.Item
import com.binisog.amharickeyboard.keyboard.SuggestionStripView.ItemKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The keyboard runs on old Android versions: 5.0 (the oldest supported), 6.0 and 7.0. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 23, 24])
class Android7Test {

    private fun connect(ime: InputMethodService, field: EditText): Boolean {
        val ic: InputConnection = field.onCreateInputConnection(EditorInfo()) ?: return false
        val f = runCatching { InputMethodService::class.java.getDeclaredField("mStartedInputConnection") }.getOrNull()
            ?: return false
        f.isAccessible = true
        f.set(ime, ic)
        return true
    }

    @Test
    fun typesPicksSuggestionsAndOpensPanelsOnAndroid7() {
        val ime = Robolectric.buildService(AmharicIME::class.java).create().get()
        val root = ime.onCreateInputView() as InputRootView
        val field = EditText(RuntimeEnvironment.getApplication())
        assertTrue("cannot attach an input connection", connect(ime, field))
        ime.onStartInputView(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT }, false)
        shadowOf(Looper.getMainLooper()).idle()

        "sela".forEach { ime.onKey(Key(it.toString())) }
        ime.onStripItem(Item("ሰላም", ItemKind.BEST))
        assertEquals("ሰላም ", field.text.toString())

        ime.onKey(Key("😊", code = Code.EMOJI))
        assertEquals(InputRootView.Panel.EMOJI, root.panel)
        ime.onEmojiClose()
        assertEquals(InputRootView.Panel.KEYS, root.panel)

        ime.onKey(Key("⌫", code = Code.DELETE))
        assertEquals("ሰላም", field.text.toString()) // delete removed the space
    }
}
