package com.binisog.amharickeyboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

/**
 * Draws the settings list as the design's cards: the rows between two section headings
 * share one rounded, outlined card with a thin line between rows.
 */
class CardGroupDecoration(ctx: Context) : RecyclerView.ItemDecoration() {

    private val dp = ctx.resources.displayMetrics.density
    private val margin = (16 * dp).toInt()
    private val radius = 16 * dp
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(ctx, R.color.ui_surface_container) }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(ctx, R.color.ui_outline_variant)
        style = Paint.Style.STROKE
        strokeWidth = maxOf(1f, dp)
    }
    private val path = Path()
    private val rect = RectF()

    private fun isHeading(v: View) = v.findViewById<View>(R.id.pref_category_marker) != null

    override fun getItemOffsets(out: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        if (!isHeading(view)) { out.left = margin; out.right = margin }
        val pos = parent.getChildAdapterPosition(view)
        if (pos != RecyclerView.NO_POSITION && pos == state.itemCount - 1) out.bottom = (24 * dp).toInt()
    }

    override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val rows = (0 until parent.childCount).map { parent.getChildAt(it) }
            .sortedBy { parent.getChildAdapterPosition(it) }
        var i = 0
        while (i < rows.size) {
            if (isHeading(rows[i])) { i++; continue }
            var j = i
            while (j + 1 < rows.size && !isHeading(rows[j + 1])) j++
            drawCard(c, rows.subList(i, j + 1))
            i = j + 1
        }
    }

    private fun drawCard(c: Canvas, group: List<View>) {
        val first = group.first()
        val last = group.last()
        val half = line.strokeWidth / 2
        rect.set(
            first.left + half, first.top + first.translationY + half,
            first.right - half, last.bottom + last.translationY - half,
        )
        path.reset()
        path.addRoundRect(rect, radius, radius, Path.Direction.CW)
        c.drawPath(path, fill)
        for (k in 0 until group.size - 1) {
            val y = group[k].bottom + group[k].translationY
            c.drawLine(rect.left, y, rect.right, y, line)
        }
        c.drawPath(path, line)
    }
}
