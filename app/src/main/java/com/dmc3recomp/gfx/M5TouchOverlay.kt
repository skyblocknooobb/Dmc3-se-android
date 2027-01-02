package com.dmc3recomp.gfx

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * Clean generic Xbox-style touch HUD:
 * - Left analog joystick -> lx/ly (WASD movement)
 * - Compact D-pad cross -> bits 0-3 (keys 1/3/2/4)
 * - Right open-area swipe -> rx/ry camera look
 */
class M5TouchOverlay(
    context: Context,
    private val onInput: (buttons: Int, lx: Int, ly: Int, rx: Int, ry: Int) -> Unit
) : View(context) {

    private data class PadBtn(
        val bit: Int, val rx: Float, val ry: Float, val rad: Float,
        val label: String, val accent: Int, val pill: Boolean = false
    )

    private val joyCxF = 0.145f
    private val joyCyF = 0.74f
    private val joyRF  = 0.145f

    private val buttons = listOf(
        // D-pad (keys 1/3/2/4)
        PadBtn(0, 0.305f, 0.65f, 0.042f, "▲", 0xFFD8D8E0.toInt()),
        PadBtn(1, 0.305f, 0.85f, 0.042f, "▼", 0xFFD8D8E0.toInt()),
        PadBtn(2, 0.252f, 0.75f, 0.042f, "◀", 0xFFD8D8E0.toInt()),
        PadBtn(3, 0.358f, 0.75f, 0.042f, "▶", 0xFFD8D8E0.toInt()),

        // Xbox face buttons
        PadBtn(7, 0.84f, 0.56f, 0.060f, "Y", 0xFFF5C542.toInt()),
        PadBtn(6, 0.76f, 0.71f, 0.062f, "X", 0xFF4A9EFF.toInt()),
        PadBtn(5, 0.92f, 0.71f, 0.060f, "B", 0xFFE84A5F.toInt()),
        PadBtn(4, 0.84f, 0.86f, 0.060f, "A", 0xFF4CD97B.toInt()),

        // Shoulders & triggers (pill shape)
        PadBtn(8,  0.095f, 0.21f, 0.052f, "LB", 0xFFD0D8E4.toInt(), true),
        PadBtn(10, 0.095f, 0.35f, 0.052f, "LT", 0xFFD0D8E4.toInt(), true),
        PadBtn(9,  0.905f, 0.21f, 0.052f, "RB", 0xFFD0D8E4.toInt(), true),
        PadBtn(11, 0.905f, 0.35f, 0.052f, "RT", 0xFFC084FC.toInt(), true),

        // Utility & sticks
        PadBtn(13, 0.43f, 0.12f, 0.040f, "⧉",  0xFFC0C8D4.toInt(), true),
        PadBtn(12, 0.57f, 0.12f, 0.040f, "☰",  0xFFC0C8D4.toInt(), true),
        PadBtn(14, 0.21f, 0.21f, 0.040f, "L3", 0xFF9EB4CC.toInt()),
        PadBtn(15, 0.79f, 0.21f, 0.040f, "R3", 0xFF9EB4CC.toInt())
    )

    private var activeMask = 0
    private var lx = 0
    private var ly = 0
    private var rx = 0
    private var ry = 0

    private var joyPid = -1
    private var joyKnobX = 0f
    private var joyKnobY = 0f
    private var camPid = -1
    private var camLastX = 0f
    private var camLastY = 0f
    private val btnPointers = HashMap<Int, Int>()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val rect = RectF()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val unit = min(w, h)

        val jcx = joyCxF * w
        val jcy = joyCyF * h
        val jr = joyRF * unit
        fillPaint.color = if (joyPid != -1) 0x55222630 else 0x38101218
        c.drawCircle(jcx, jcy, jr, fillPaint)
        strokePaint.color = if (joyPid != -1) 0xCCFFFFFF.toInt() else 0x77FFFFFF.toInt()
        strokePaint.strokeWidth = 3f
        c.drawCircle(jcx, jcy, jr, strokePaint)

        val kx = if (joyPid != -1) joyKnobX else jcx
        val ky = if (joyPid != -1) joyKnobY else jcy
        fillPaint.color = if (joyPid != -1) 0xBBFFFFFF.toInt() else 0x77D8DCE4.toInt()
        c.drawCircle(kx, ky, jr * 0.42f, fillPaint)

        for (b in buttons) {
            val cx = b.rx * w
            val cy = b.ry * h
            val r = b.rad * unit
            val pressed = (activeMask and (1 shl b.bit)) != 0

            fillPaint.color = if (pressed) (b.accent and 0x00FFFFFF) or 0xCC000000.toInt() else 0x6612141C
            strokePaint.color = if (pressed) Color.WHITE else (b.accent and 0x00FFFFFF) or 0xAA000000.toInt()
            strokePaint.strokeWidth = if (pressed) 4f else 2.5f

            if (b.pill) {
                val rw = r * 1.45f
                val rh = r * 0.85f
                rect.set(cx - rw, cy - rh, cx + rw, cy + rh)
                c.drawRoundRect(rect, rh, rh, fillPaint)
                c.drawRoundRect(rect, rh, rh, strokePaint)
            } else {
                c.drawCircle(cx, cy, r, fillPaint)
                c.drawCircle(cx, cy, r, strokePaint)
            }

            textPaint.color = if (pressed) Color.WHITE else b.accent
            textPaint.textSize = r * (if (b.label.length > 1) 0.78f else 0.96f)
            val ty = cy - (textPaint.descent() + textPaint.ascent()) / 2f
            c.drawText(b.label, cx, ty, textPaint)
        }
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val w = width.toFloat()
        val h = height.toFloat()
        val unit = min(w, h)
        val jcx = joyCxF * w
        val jcy = joyCyF * h
        val jr = joyRF * unit
        val idx = ev.actionIndex
        val pid = ev.getPointerId(idx)
        var changed = false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = ev.getX(idx)
                val y = ev.getY(idx)
                val hit = findNearest(x, y, w, h, unit)
                when {
                    hit != -1 -> { btnPointers[pid] = hit; changed = true }
                    joyPid == -1 && x < w * 0.30f && y > h * 0.45f -> {
                        joyPid = pid; updateJoy(x, y, jcx, jcy, jr); changed = true
                    }
                    camPid == -1 && x > w * 0.48f && y > h * 0.18f -> {
                        camPid = pid; camLastX = x; camLastY = y
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until ev.pointerCount) {
                    val p = ev.getPointerId(i)
                    val x = ev.getX(i)
                    val y = ev.getY(i)
                    when {
                        p == joyPid -> { updateJoy(x, y, jcx, jcy, jr); changed = true }
                        p == camPid -> {
                            rx = ((x - camLastX) * 1600f).toInt().coerceIn(-32767, 32767)
                            ry = ((y - camLastY) * 1600f).toInt().coerceIn(-32767, 32767)
                            camLastX = x; camLastY = y; changed = true
                        }
                        btnPointers.containsKey(p) -> {
                            val hit = findNearest(x, y, w, h, unit)
                            if (hit != -1) btnPointers[p] = hit else btnPointers.remove(p)
                            changed = true
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                if (ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                    btnPointers.clear(); joyPid = -1; camPid = -1
                    lx = 0; ly = 0; rx = 0; ry = 0; changed = true
                } else if (pid == joyPid) {
                    joyPid = -1; lx = 0; ly = 0; changed = true
                } else if (pid == camPid) {
                    camPid = -1; rx = 0; ry = 0; changed = true
                } else if (btnPointers.remove(pid) != null) {
                    changed = true
                }
            }
        }

        var mask = 0
        for (bit in btnPointers.values) mask = mask or (1 shl bit)
        if (changed || mask != activeMask) {
            activeMask = mask
            onInput(activeMask, lx, ly, rx, ry)
            invalidate()
        }
        return true
    }

    private fun updateJoy(x: Float, y: Float, cx: Float, cy: Float, r: Float) {
        val dx = x - cx
        val dy = y - cy
        val d = hypot(dx, dy)
        val clamped = if (d > r) r / d else 1f
        val nx = dx * clamped
        val ny = dy * clamped
        joyKnobX = cx + nx
        joyKnobY = cy + ny
        if (hypot(nx, ny) / r < 0.16f) {
            lx = 0; ly = 0
        } else {
            lx = ((nx / r) * 32767f).toInt().coerceIn(-32767, 32767)
            ly = ((ny / r) * 32767f).toInt().coerceIn(-32767, 32767)
        }
    }

    private fun findNearest(x: Float, y: Float, w: Float, h: Float, unit: Float): Int {
        var bestBit = -1
        var bestDist = Float.MAX_VALUE
        for (b in buttons) {
            val d = hypot(x - b.rx * w, y - b.ry * h)
            val hitR = b.rad * unit * (if (b.pill) 1.5f else 1.32f)
            if (d <= hitR && d < bestDist) {
                bestDist = d
                bestBit = b.bit
            }
        }
        return bestBit
    }
}
