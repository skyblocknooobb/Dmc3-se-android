package com.dmc3recomp.gfx

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * Clean-room stylized 16-button touch controller with custom vector glyphs:
 * bits: 0=UP 1=DOWN 2=LEFT 3=RIGHT 4=JUMP 5=STYLE 6=MELEE 7=SHOOT
 *       8=L1(Lock) 9=R1(Wep) 10=L2(Gun) 11=R2(DT)
 *       12=MENU(Start) 13=BACK 14=L3(Taunt) 15=R3(Cam)
 */
class M5TouchOverlay(
    context: Context,
    private val onInput: (buttons: Int, lx: Int, ly: Int, rx: Int, ry: Int) -> Unit
) : View(context) {

    private data class PadBtn(val bit: Int, val rx: Float, val ry: Float, val rad: Float, val kind: String, val accent: Int)

    private val buttons = listOf(
        // D-pad (diamond left-low)
        PadBtn(0, 0.14f, 0.62f, 0.048f, "up",    0xFFD8D8E0.toInt()),
        PadBtn(1, 0.14f, 0.84f, 0.048f, "down",  0xFFD8D8E0.toInt()),
        PadBtn(2, 0.08f, 0.73f, 0.048f, "left",  0xFFD8D8E0.toInt()),
        PadBtn(3, 0.20f, 0.73f, 0.048f, "right", 0xFFD8D8E0.toInt()),
        // Face diamond (right) — custom combat glyphs instead of plain A/B/X/Y
        PadBtn(7, 0.86f, 0.56f, 0.062f, "shoot", 0xFF7FA8FF.toInt()), // top (Y)
        PadBtn(6, 0.79f, 0.70f, 0.066f, "melee", 0xFFFF4D5A.toInt()), // left (X)
        PadBtn(5, 0.93f, 0.70f, 0.062f, "style", 0xFFFFB74D.toInt()), // right (B)
        PadBtn(4, 0.86f, 0.84f, 0.062f, "jump",  0xFF7CE8A6.toInt()), // bottom (A)
        // Shoulders
        PadBtn(8,  0.11f, 0.22f, 0.056f, "l1", 0xFF9EB4CC.toInt()),
        PadBtn(10, 0.11f, 0.36f, 0.052f, "l2", 0xFF9EB4CC.toInt()),
        PadBtn(9,  0.89f, 0.22f, 0.056f, "r1", 0xFFE57373.toInt()),
        PadBtn(11, 0.89f, 0.36f, 0.056f, "r2", 0xFFB388FF.toInt()),
        // Center utility: BACK (16th distinct button) & MENU
        PadBtn(13, 0.43f, 0.14f, 0.044f, "back", 0xFFC0C8D4.toInt()),
        PadBtn(12, 0.57f, 0.14f, 0.044f, "menu", 0xFFE53935.toInt()),
        // L3 / R3 (taunt / reset cam)
        PadBtn(14, 0.28f, 0.87f, 0.042f, "l3", 0xFF8C9EFF.toInt()),
        PadBtn(15, 0.72f, 0.87f, 0.042f, "r3", 0xFF8C9EFF.toInt())
    )

    private var activeMask = 0
    private val pointerMap = HashMap<Int, Int>() // pointerId -> bit
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val unit = min(w, h)
        for (b in buttons) {
            val cx = b.rx * w
            val cy = b.ry * h
            val r = b.rad * unit
            val pressed = (activeMask and (1 shl b.bit)) != 0

            // Gothic diamond/crest backing
            path.reset()
            path.moveTo(cx, cy - r)
            path.lineTo(cx + r, cy)
            path.lineTo(cx, cy + r)
            path.lineTo(cx - r, cy)
            path.close()

            fillPaint.color = if (pressed) (b.accent and 0x00FFFFFF) or 0xAA000000.toInt() else 0x5512121A
            c.drawPath(path, fillPaint)

            strokePaint.color = if (pressed) b.accent else (b.accent and 0x00FFFFFF) or 0x99000000.toInt()
            strokePaint.strokeWidth = if (pressed) 4.5f else 2.5f
            c.drawPath(path, strokePaint)

            glyphPaint.color = if (pressed) Color.WHITE else b.accent
            glyphPaint.strokeWidth = 3.6f
            drawGlyph(c, cx, cy, r * 0.45f, b.kind)
        }
    }

    private fun drawGlyph(c: Canvas, cx: Float, cy: Float, s: Float, kind: String) {
        path.reset()
        when (kind) {
            "up"    -> { path.moveTo(cx, cy - s); path.lineTo(cx - s * 0.8f, cy + s * 0.6f); path.lineTo(cx + s * 0.8f, cy + s * 0.6f); path.close() }
            "down"  -> { path.moveTo(cx, cy + s); path.lineTo(cx - s * 0.8f, cy - s * 0.6f); path.lineTo(cx + s * 0.8f, cy - s * 0.6f); path.close() }
            "left"  -> { path.moveTo(cx - s, cy); path.lineTo(cx + s * 0.6f, cy - s * 0.8f); path.lineTo(cx + s * 0.6f, cy + s * 0.8f); path.close() }
            "right" -> { path.moveTo(cx + s, cy); path.lineTo(cx - s * 0.6f, cy - s * 0.8f); path.lineTo(cx - s * 0.6f, cy + s * 0.8f); path.close() }
            "melee" -> { // crossed greatsword slash
                c.drawLine(cx - s, cy + s, cx + s, cy - s, glyphPaint)
                c.drawLine(cx - s * 0.6f, cy + s * 0.1f, cx + s * 0.1f, cy + s * 0.8f, glyphPaint)
                return
            }
            "shoot" -> { // crosshair reticle
                c.drawCircle(cx, cy, s * 0.65f, glyphPaint)
                c.drawLine(cx - s, cy, cx + s, cy, glyphPaint)
                c.drawLine(cx, cy - s, cx, cy + s, glyphPaint)
                return
            }
            "jump" -> { // winged double chevron
                path.moveTo(cx - s * 0.8f, cy + s * 0.15f); path.lineTo(cx, cy - s * 0.7f); path.lineTo(cx + s * 0.8f, cy + s * 0.15f)
                path.moveTo(cx - s * 0.55f, cy + s * 0.75f); path.lineTo(cx, cy + s * 0.05f); path.lineTo(cx + s * 0.55f, cy + s * 0.75f)
            }
            "style" -> { // gothic star crest
                path.moveTo(cx, cy - s); path.lineTo(cx + s * 0.35f, cy - s * 0.35f)
                path.lineTo(cx + s, cy); path.lineTo(cx + s * 0.35f, cy + s * 0.35f)
                path.lineTo(cx, cy + s); path.lineTo(cx - s * 0.35f, cy + s * 0.35f)
                path.lineTo(cx - s, cy); path.lineTo(cx - s * 0.35f, cy - s * 0.35f); path.close()
            }
            "l1" -> { c.drawCircle(cx, cy, s * 0.7f, glyphPaint); c.drawCircle(cx, cy, s * 0.18f, glyphPaint); return }
            "r1" -> { c.drawLine(cx - s, cy - s * 0.35f, cx + s, cy - s * 0.35f, glyphPaint); c.drawLine(cx + s * 0.4f, cy - s * 0.8f, cx + s, cy - s * 0.35f, glyphPaint); c.drawLine(cx + s, cy + s * 0.35f, cx - s, cy + s * 0.35f, glyphPaint); return }
            "l2" -> { c.drawRect(cx - s * 0.7f, cy - s * 0.4f, cx + s * 0.7f, cy + s * 0.4f, glyphPaint); return }
            "r2" -> { // devil trigger flame chevron
                path.moveTo(cx, cy - s); path.lineTo(cx + s * 0.7f, cy + s * 0.1f); path.lineTo(cx + s * 0.2f, cy + s * 0.1f)
                path.lineTo(cx + s * 0.5f, cy + s); path.lineTo(cx - s * 0.6f, cy - s * 0.05f); path.lineTo(cx - s * 0.1f, cy - s * 0.05f); path.close()
            }
            "menu" -> { // three blades
                c.drawLine(cx - s * 0.8f, cy - s * 0.55f, cx + s * 0.8f, cy - s * 0.55f, glyphPaint)
                c.drawLine(cx - s * 0.8f, cy, cx + s * 0.8f, cy, glyphPaint)
                c.drawLine(cx - s * 0.8f, cy + s * 0.55f, cx + s * 0.8f, cy + s * 0.55f, glyphPaint)
                return
            }
            "back" -> { // dual overlapping frames (distinct 16th button)
                c.drawRect(cx - s * 0.75f, cy - s * 0.65f, cx + s * 0.2f, cy + s * 0.2f, glyphPaint)
                c.drawRect(cx - s * 0.15f, cy - s * 0.15f, cx + s * 0.75f, cy + s * 0.65f, glyphPaint)
                return
            }
            "l3" -> { // taunt exclamation shard
                c.drawLine(cx, cy - s * 0.8f, cx, cy + s * 0.25f, glyphPaint)
                c.drawCircle(cx, cy + s * 0.7f, s * 0.12f, glyphPaint)
                return
            }
            "r3" -> { // camera recenter arc
                val rect = RectF(cx - s * 0.7f, cy - s * 0.7f, cx + s * 0.7f, cy + s * 0.7f)
                c.drawArc(rect, 30f, 300f, false, glyphPaint)
                return
            }
        }
        c.drawPath(path, glyphPaint)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val w = width.toFloat()
        val h = height.toFloat()
        val unit = min(w, h)
        val idx = ev.actionIndex
        val pid = ev.getPointerId(idx)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = ev.getX(idx)
                val y = ev.getY(idx)
                val hit = findNearest(x, y, w, h, unit)
                if (hit != -1) pointerMap[pid] = hit
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until ev.pointerCount) {
                    val p = ev.getPointerId(i)
                    val hit = findNearest(ev.getX(i), ev.getY(i), w, h, unit)
                    if (hit != -1) pointerMap[p] = hit else pointerMap.remove(p)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                if (ev.actionMasked == MotionEvent.ACTION_CANCEL) pointerMap.clear()
                else pointerMap.remove(pid)
            }
        }

        var mask = 0
        for (bit in pointerMap.values) mask = mask or (1 shl bit)
        if (mask != activeMask) {
            activeMask = mask
            onInput(activeMask, 0, 0, 0, 0)
            invalidate()
        }
        return true
    }

    private fun findNearest(x: Float, y: Float, w: Float, h: Float, unit: Float): Int {
        var bestBit = -1
        var bestDist = Float.MAX_VALUE
        for (b in buttons) {
            val d = hypot(x - b.rx * w, y - b.ry * h)
            val hitR = b.rad * unit * 1.38f
            if (d <= hitR && d < bestDist) {
                bestDist = d
                bestBit = b.bit
            }
        }
        return bestBit
    }
}
