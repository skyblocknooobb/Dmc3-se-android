package com.dmc3recomp.gfx

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * Minimal translucent monochrome touch HUD (Hollow Knight-inspired layout):
 * - Left joystick -> lx/ly (WASD movement)
 * - Compact D-pad (keys 1/3/2/4) tucked at bottom-left-inner
 * - Right 2x2 combat grid -> Melee, Shoot, Jump, Style (2-thumb ready)
 * - Tap-to-toggle LOCK (LB, bit 8) so you never have to hold lock-on
 * - Top-right rounded-rect secondary cluster -> Wep, Gun, DT, Cam
 * - Open right-side swipe -> rx/ry camera look
 */
class M5TouchOverlay(
    context: Context,
    private val onInput: (buttons: Int, lx: Int, ly: Int, rx: Int, ry: Int) -> Unit
) : View(context) {

    private data class PadBtn(
        val bit: Int, val rx: Float, val ry: Float, val rad: Float,
        val label: String, val roundedRect: Boolean = false, val toggle: Boolean = false
    )

    private val joyCxF = 0.145f
    private val joyCyF = 0.78f
    private val joyRF  = 0.145f

    private val buttons = listOf(
        // Top-left utility + Lock-On TOGGLE (clear of top-center HUD/STOP bar)
        PadBtn(12, 0.065f, 0.21f, 0.036f, "☰",    true),
        PadBtn(13, 0.145f, 0.21f, 0.036f, "MAP",  true),
        PadBtn(8,  0.095f, 0.34f, 0.044f, "LOCK", true, toggle = true),
        PadBtn(14, 0.210f, 0.34f, 0.036f, "TNT",  true),

        // Top-right secondary rounded-rect cluster
        PadBtn(9,  0.80f, 0.21f, 0.040f, "WEP", true),
        PadBtn(10, 0.91f, 0.21f, 0.040f, "GUN", true),
        PadBtn(11, 0.80f, 0.33f, 0.040f, "DT",  true),
        PadBtn(15, 0.91f, 0.33f, 0.040f, "CAM", true),

        // Right-bottom 2x2 main combat cluster (2-thumb ergonomic)
        PadBtn(6, 0.78f, 0.66f, 0.066f, "ATK"),
        PadBtn(7, 0.91f, 0.66f, 0.062f, "GUN"),
        PadBtn(4, 0.78f, 0.85f, 0.064f, "JMP"),
        PadBtn(5, 0.91f, 0.85f, 0.062f, "STY"),

        // Subtle compact D-pad (keys 1/3/2/4) beside joystick
        PadBtn(0, 0.300f, 0.70f, 0.033f, "▲"),
        PadBtn(1, 0.300f, 0.87f, 0.033f, "▼"),
        PadBtn(2, 0.258f, 0.785f, 0.033f, "◀"),
        PadBtn(3, 0.342f, 0.785f, 0.033f, "▶")
    )

    private var activeMask = 0
    private var toggledMask = 0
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
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }
    private val rect = RectF()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val unit = min(w, h)

        // Minimal translucent left joystick
        val jcx = joyCxF * w
        val jcy = joyCyF * h
        val jr = joyRF * unit
        fillPaint.color = if (joyPid != -1) 0x33FFFFFF else 0x1A000000
        c.drawCircle(jcx, jcy, jr, fillPaint)
        strokePaint.color = if (joyPid != -1) 0xCCFFFFFF.toInt() else 0x66FFFFFF
        strokePaint.strokeWidth = 2.2f
        c.drawCircle(jcx, jcy, jr, strokePaint)

        val kx = if (joyPid != -1) joyKnobX else jcx
        val ky = if (joyPid != -1) joyKnobY else jcy
        fillPaint.color = if (joyPid != -1) 0x99FFFFFF.toInt() else 0x44FFFFFF
        c.drawCircle(kx, ky, jr * 0.38f, fillPaint)
        strokePaint.color = 0x99FFFFFF.toInt()
        strokePaint.strokeWidth = 1.8f
        c.drawCircle(kx, ky, jr * 0.38f, strokePaint)

        // Buttons
        for (b in buttons) {
            val cx = b.rx * w
            val cy = b.ry * h
            val r = b.rad * unit
            val pressed = (activeMask and (1 shl b.bit)) != 0
            val latched = b.toggle && (toggledMask and (1 shl b.bit)) != 0

            fillPaint.color = when {
                latched -> 0x99E53935.toInt()
                pressed -> 0x66FFFFFF
                else    -> 0x28000000
            }
            strokePaint.color = when {
                latched || pressed -> Color.WHITE
                else               -> 0x66FFFFFF
            }
            strokePaint.strokeWidth = if (latched || pressed) 3f else 2f

            if (b.roundedRect) {
                val rw = r * 1.48f
                val rh = r * 0.90f
                rect.set(cx - rw, cy - rh, cx + rw, cy + rh)
                val cr = rh * 0.42f
                c.drawRoundRect(rect, cr, cr, fillPaint)
                c.drawRoundRect(rect, cr, cr, strokePaint)
            } else {
                c.drawCircle(cx, cy, r, fillPaint)
                c.drawCircle(cx, cy, r, strokePaint)
            }

            textPaint.color = if (latched || pressed) Color.WHITE else 0xDDFFFFFF.toInt()
            textPaint.textSize = r * (when {
                b.label.length >= 4 -> 0.52f
                b.label.length >= 3 -> 0.58f
                else                -> 0.76f
            })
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
                    hit != null -> {
                        if (hit.toggle) {
                            toggledMask = toggledMask xor (1 shl hit.bit)
                        } else {
                            btnPointers[pid] = hit.bit
                        }
                        changed = true
                    }
                    joyPid == -1 && x < w * 0.28f && y > h * 0.48f -> {
                        joyPid = pid; updateJoy(x, y, jcx, jcy, jr); changed = true
                    }
                    camPid == -1 && x > w * 0.45f && y > h * 0.16f -> {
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
                            if (hit != null && !hit.toggle) btnPointers[p] = hit.bit
                            else if (hit == null) btnPointers.remove(p)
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

        var mask = toggledMask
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

    private fun findNearest(x: Float, y: Float, w: Float, h: Float, unit: Float): PadBtn? {
        var best: PadBtn? = null
        var bestDist = Float.MAX_VALUE
        for (b in buttons) {
            val d = hypot(x - b.rx * w, y - b.ry * h)
            val hitR = b.rad * unit * (if (b.roundedRect) 1.55f else 1.28f)
            if (d <= hitR && d < bestDist) {
                bestDist = d
                best = b
            }
        }
        return best
    }
}
