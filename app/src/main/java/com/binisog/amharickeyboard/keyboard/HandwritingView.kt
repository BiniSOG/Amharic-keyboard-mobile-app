package com.binisog.amharickeyboard.keyboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Handwriting pad shown in place of the keys: write Amharic (or English) words with a finger,
 * they are recognised and typed into the text box. Below the pad: keyboard, language, space,
 * delete and enter buttons.
 */
class HandwritingView(context: Context) : LinearLayout(context) {

    /** One stroke: x, y in pad pixels and t in milliseconds. */
    class Stroke {
        val xs = ArrayList<Float>(); val ys = ArrayList<Float>(); val ts = ArrayList<Long>()
        val size get() = xs.size
    }

    interface Listener {
        /** The user paused after writing: recognise [strokes] written on a [width]×[height] pad. */
        fun onInk(strokes: List<Stroke>, width: Int, height: Int)
        fun onHandwritingAction(action: Int)
    }

    var listener: Listener? = null
    var theme: KeyboardTheme = KeyboardTheme.LIGHT
        set(v) { field = v; applyTheme() }

    private val density = resources.displayMetrics.density
    private val pad = InkPad(context)
    private val status = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        gravity = Gravity.CENTER
    }
    private val buttons = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val langButton: TextView

    init {
        orientation = VERTICAL
        addView(status, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (20 * density).toInt()))
        addView(pad, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addButton("⌨", ACTION_KEYBOARD, 1.5f)
        langButton = addButton("አም", ACTION_LANGUAGE, 1f)
        addButton("✕", ACTION_CLEAR, 1f)
        addButton("␣", ACTION_SPACE, 3f)
        addButton("⌫", ACTION_DELETE, 1.5f, repeat = true)
        addButton("↵", ACTION_ENTER, 1.5f)
        val m = (3 * density).toInt()
        addView(buttons, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (50 * density).toInt()).apply { setMargins(m, 0, m, m) })
        applyTheme()
    }

    /** Shown above the pad: hints, model download progress, errors. */
    fun setStatus(text: String) { status.text = text }

    fun setLanguageLabel(label: String) { langButton.text = label }

    fun clearInk() = pad.clear()

    val hasInk: Boolean get() = pad.strokes.isNotEmpty()

    private fun addButton(label: String, action: Int, weight: Float, repeat: Boolean = false): TextView {
        val b = TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            isClickable = true
            if (repeat) {
                setOnTouchListener(RepeatTouch { listener?.onHandwritingAction(action) })
            } else {
                setOnClickListener { listener?.onHandwritingAction(action) }
            }
        }
        val m = (3 * density).toInt()
        buttons.addView(b, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply { setMargins(m, m, m, m) })
        return b
    }

    private fun applyTheme() {
        setBackgroundColor(theme.background)
        status.setTextColor(theme.hint)
        pad.invalidate()
        for (i in 0 until buttons.childCount) {
            val b = buttons.getChildAt(i) as TextView
            val enter = i == buttons.childCount - 1
            b.setTextColor(if (enter) theme.onAccent else theme.text)
            b.background = GradientDrawable().apply {
                cornerRadius = 7 * density
                setColor(if (enter) theme.accent else theme.keyFunction)
            }
        }
    }

    /** Delete repeats while held, like the keyboard's delete key. */
    private class RepeatTouch(val fire: () -> Unit) : OnTouchListener {
        private val h = Handler(Looper.getMainLooper())
        private val tick = object : Runnable { override fun run() { fire(); h.postDelayed(this, 60) } }
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.isPressed = true; fire(); h.postDelayed(tick, 400) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; h.removeCallbacks(tick) }
            }
            return true
        }
    }

    /** The writing surface. Recognition is requested after a short pause with no pen down. */
    private inner class InkPad(context: Context) : View(context) {
        val strokes = ArrayList<Stroke>()
        private val paths = ArrayList<Path>()
        private var current: Stroke? = null
        private var currentPath: Path? = null
        private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 4f * density
        }
        private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        private val linePaint = Paint().apply { strokeWidth = density }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ui = Handler(Looper.getMainLooper())
        private val recognise = Runnable {
            if (strokes.isNotEmpty()) listener?.onInk(strokes.toList(), width, height)
        }

        fun clear() {
            ui.removeCallbacks(recognise)
            strokes.clear(); paths.clear(); current = null; currentPath = null
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val r = 10 * density
            val m = 4 * density
            bgPaint.color = theme.key
            canvas.drawRoundRect(m, 0f, width - m, height.toFloat(), r, r, bgPaint)
            // a writing line, like lined paper
            linePaint.color = theme.divider
            val baseline = height * 0.72f
            canvas.drawLine(width * 0.05f, baseline, width * 0.95f, baseline, linePaint)
            if (strokes.isEmpty() && current == null) {
                hintPaint.color = theme.hint
                hintPaint.textSize = 18 * density
                canvas.drawText(HINT, width / 2f, height / 2f, hintPaint)
            }
            inkPaint.color = theme.text
            for (p in paths) canvas.drawPath(p, inkPaint)
            currentPath?.let { canvas.drawPath(it, inkPaint) }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val x = e.x; val y = e.y
            val t = SystemClock.uptimeMillis()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    ui.removeCallbacks(recognise)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    current = Stroke().also { it.xs.add(x); it.ys.add(y); it.ts.add(t) }
                    currentPath = Path().apply { moveTo(x, y) }
                }
                MotionEvent.ACTION_MOVE -> {
                    val s = current ?: return true
                    for (i in 0 until e.historySize) {
                        s.xs.add(e.getHistoricalX(i)); s.ys.add(e.getHistoricalY(i)); s.ts.add(e.getHistoricalEventTime(i))
                        currentPath?.lineTo(e.getHistoricalX(i), e.getHistoricalY(i))
                    }
                    s.xs.add(x); s.ys.add(y); s.ts.add(t)
                    currentPath?.lineTo(x, y)
                }
                MotionEvent.ACTION_UP -> {
                    val s = current ?: return true
                    s.xs.add(x); s.ys.add(y); s.ts.add(t)
                    if (s.size == 2) currentPath?.lineTo(x + 0.5f, y + 0.5f) // a dot
                    strokes.add(s)
                    currentPath?.let { paths.add(it) }
                    current = null; currentPath = null
                    ui.postDelayed(recognise, PAUSE_MS)
                }
                MotionEvent.ACTION_CANCEL -> { current = null; currentPath = null }
            }
            invalidate()
            return true
        }
    }

    companion object {
        const val ACTION_KEYBOARD = 1
        const val ACTION_LANGUAGE = 2
        const val ACTION_CLEAR = 3
        const val ACTION_SPACE = 4
        const val ACTION_DELETE = 5
        const val ACTION_ENTER = 6
        private const val PAUSE_MS = 450L
        private const val HINT = "✍  እዚህ ይጻፉ · Write here"
    }
}
