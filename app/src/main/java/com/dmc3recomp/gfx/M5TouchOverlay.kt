package com.dmc3recomp.gfx

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * DMC3-styled touch HUD:
 * - Left analog joystick -> lx/ly (8-dir WASD movement)
 * - Compact d-pad cross -> bits 0-3 (keys 1/3/2/4)
 * - Right open-area swipe -> rx/ry camera look (no right joystick)
 * - Action-specific vector glyphs (greatsword melee, pistol/reticle shoot, wings jump, crest style)
 */
class M5TouchOverlay(
    context: Context,
    private val onInput: (buttons: Int, lx: Int, ly: Int, rx: Int, ry: Int) -> Unit
) : View(context) {

    private data class PadBtn(
        val bit: Int, val rx: Float, val ry: Float, val rad: Float,
        val kind: String, val accent: Int
    )

    // Left joystick anchor & radius (fraction of W/H and min(W,H))
    private val joyCxF = 0.145f
    private val joyCyF = 0.74f
    private val joyRF  = 0.145f

    private val buttons = listOf(
        // Real D-pad (compact cross beside left joystick -> keys 1/3/2/4)
        PadBtn(0, 0.305f, 0.65f, 0.042f, "up",    0xFFD8D8E0.toInt()),
        PadBtn(1, 0.305f, 0.85f, 0.042f, "down",  0xFFD8D8E0.toInt()),
        PadBtn(2, 0.252f, 0.75f, 0.042f, "left",  0xFFD8D8E0.toInt()),
        PadBtn(3, 0.358f, 0.75f, 0.042f, "right", 0xFFD8D8E0.toInt()),

        // Face diamond (right, thumb-friendly)
        PadBtn(7, 0.84f, 0.56f, 0.062f, "shoot", 0xFF7FA8FF.toInt()),
        PadBtn(6, 0.76f, 0.71f, 0.068f, "melee", 0xFFFF4052.toInt()),
        PadBtn(5, 0.92f, 0.71f, 0.062f, "style", 0xFFFFB74D.toInt()),
        PadBtn(4, 0.84f, 0.86f, 0.062f, "jump",  0xFF7CE8A6.toInt()),

        // Shoulders
        PadBtn(8,  0.09f, 0.22f, 0.056f, "l1", 0xFF9EB4CC.toInt()),
        PadBtn(10, 0.09f, 0.37f, 0.052f, "l2", 0xFF9EB4CC.toInt()),
        PadBtn(9,  0.91f, 0.22f, 0.056f, "r1", 0xFFE57373.toInt()),
        PadBtn(11, 0.91f, 0.37f, 0.056f, "r2", 0xFFB388FF.toInt()),

        // Center utility & L3/R3
        PadBtn(13, 0.43f, 0.12f, 0.042f, "back", 0xFFC0C8D4.toInt()),
        PadBtn(12, 0.57f, 0.12f, 0.042f, "menu", 0xFFE53935.toInt()),
        PadBtn(14, 0.20f, 0.22f, 0.042f, "l3",   0xFF8C9EFF.toInt()),
        PadBtn(15, 0.80f, 0.22f, 0.042f, "r3",   0xFF8C9EFF.toInt())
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
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glyphFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val unit = min(w, h)

        // Left joystick ring & thumb knob
        val jcx = joyCxF * w
        val jcy = joyCyF * h
        val jr = joyRF * unit
        fillPaint.color = if (joyPid != -1) 0x55221018 else 0x3312121A
        c.drawCircle(jcx, jcy, jr, fillPaint)
        strokePaint.color = if (joyPid != -1) 0xCCFF4052.toInt() else 0x77D8D8E0.toInt()
        strokePaint.strokeWidth = 3f
        c.drawCircle(jcx, jcy, jr, strokePaint)

        val kx = if (joyPid != -1) joyKnobX else jcx
        val ky = if (joyPid != -1) joyKnobY else jcy
        fillPaint.color = if (joyPid != -1) 0xAAFF4052.toInt() else 0x66D8D8E0.toInt()
        c.drawCircle(kx, ky, jr * 0.42f, fillPaint)
        strokePaint.color = if (joyPid != -1) Color.WHITE else 0x99FFFFFF.toInt()
        strokePaint.strokeWidth = 2.5f
        c.drawCircle(kx, ky, jr * 0.42f, strokePaint)

        // Buttons
        for (b in buttons) {
            val cx = b.rx * w
            val cy = b.ry * h
            val r = b.rad * unit
            val pressed = (activeMask and (1 shl b.bit)) != 0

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

            val gc = if (pressed) Color.WHITE else b.accent
            glyphPaint.color = gc
            glyphFill.color = gc
            glyphPaint.strokeWidth = 3.4f
            drawGlyph(c, cx, cy, r * 0.50f, b.kind)
        }
    }

    private fun drawGlyph(c: Canvas, cx: Float, cy: Float, s: Float, kind: String) {
        path.reset()
        when (kind) {
            "up"    -> { path.moveTo(cx, cy - s * 0.85f); path.lineTo(cx - s * 0.7f, cy + s * 0.55f); path.lineTo(cx + s * 0.7f, cy + s * 0.55f); path.close(); c.drawPath(path, glyphFill); return }
            "down"  -> { path.moveTo(cx, cy + s * 0.85f); path.lineTo(cx - s * 0.7f, cy - s * 0.55f); path.lineTo(cx + s * 0.7f, cy - s * 0.55f); path.close(); c.drawPath(path, glyphFill); return }
            "left"  -> { path.moveTo(cx - s * 0.85f, cy); path.lineTo(cx + s * 0.55f, cy - s * 0.7f); path.lineTo(cx + s * 0.55f, cy + s * 0.7f); path.close(); c.drawPath(path, glyphFill); return }
            "right" -> { path.moveTo(cx + s * 0.85f, cy); path.lineTo(cx - s * 0.55f, cy - s * 0.7f); path.lineTo(cx - s * 0.55f, cy + s * 0.7f); path.close(); c.drawPath(path, glyphFill); return }
            "melee" -> { // DMC3-style greatsword blade + guard + pommel
                path.moveTo(cx + s * 0.9f, cy - s * 0.9f)
                path.lineTo(cx + s * 0.25f, cy - s * 0.55f)
                path.lineTo(cx - s * 0.3f, cy + s * 0.0f)
                path.lineTo(cx - s * 0.0f, cy + s * 0.3f)
                path.lineTo(cx + s * 0.55f, cy - s * 0.25f)
                path.close()
                c.drawPath(path, glyphFill)
                c.drawLine(cx - s * 0.55f, cy - s * 0.1f, cx + s * 0.1f, cy + s * 0.55f, glyphPaint)
                c.drawLine(cx - s * 0.22f, cy + s * 0.22f, cx - s * 0.75f, cy + s * 0.75f, glyphPaint)
                c.drawCircle(cx - s * 0.8f, cy + s * 0.8f, s * 0.14f, glyphFill)
                return
            }
            "shoot" -> { // Dual-gun crosshair + side pistol silhouette hint
                c.drawCircle(cx, cy, s * 0.6f, glyphPaint)
                c.drawCircle(cx, cy, s * 0.16f, glyphFill)
                c.drawLine(cx - s * 0.95f, cy, cx - s * 0.35f, cy, glyphPaint)
                c.drawLine(cx + s * 0.35f, cy, cx + s * 0.95f, cy, glyphPaint)
                c.drawLine(cx, cy - s * 0.95f, cx, cy - s * 0.35f, glyphPaint)
                c.drawLine(cx, cy + s * 0.35f, cx, cy + s * 0.95f, glyphPaint)
                return
            }
            "jump" -> { // Twin winged chevron
                path.moveTo(cx - s * 0.85f, cy + s * 0.15f); path.lineTo(cx, cy - s * 0.75f); path.lineTo(cx + s * 0.85f, cy + s * 0.15f)
                path.moveTo(cx - s * 0.55f, cy + s * 0.75f); path.lineTo(cx, cy + s * 0.05f); path.lineTo(cx + s * 0.55f, cy + s * 0.75f)
            }
            "style" -> { // 4-point gothic star crest
                path.moveTo(cx, cy - s * 0.95f); path.lineTo(cx + s * 0.28f, cy - s * 0.28f)
                path.lineTo(cx + s * 0.95f, cy); path.lineTo(cx + s * 0.28f, cy + s * 0.28f)
                path.lineTo(cx, cy + s * 0.95f); path.lineTo(cx - s * 0.28f, cy + s * 0.28f)
                path.lineTo(cx - s * 0.95f, cy); path.lineTo(cx - s * 0.28f, cy - s * 0.28f); path.close()
                c.drawPath(path, glyphFill)
                return
            }
            "l1" -> { // Lock-on target diamond
                c.drawCircle(cx, cy, s * 0.65f, glyphPaint)
                c.drawCircle(cx, cy, s * 0.2f, glyphFill)
                return
            }
            "r1" -> { // Swap devil arm arrows
                c.drawLine(cx - s * 0.8f, cy - s * 0.3f, cx + s * 0.8f, cy - s * 0.3f, glyphPaint)
                c.drawLine(cx + s * 0.3f, cy - s * 0.7f, cx + s * 0.8f, cy - s * 0.3f, glyphPaint)
                c.drawLine(cx + s * 0.8f, cy + s * 0.3f, cx - s * 0.8f, cy + s * 0.3f, glyphPaint)
                c.drawLine(cx - s * 0.3f, cy + s * 0.7f, cx - s * 0.8f, cy + s * 0.3f, glyphPaint)
                return
            }
            "l2" -> { // Gun swap magazine/clip icon
                c.drawRect(cx - s * 0.7f, cy - s * 0.32f, cx + s * 0.55f, cy + s * 0.08f, glyphFill)
                c.drawRect(cx - s * 0.7f, cy + s * 0.08f, cx - s * 0.32f, cy + s * 0.65f, glyphFill)
                return
            }
            "r2" -> { // Devil Trigger bolt/flame
                path.moveTo(cx + s * 0.1f, cy - s * 0.95f); path.lineTo(cx - s * 0.55f, cy + s * 0.05f)
                path.lineTo(cx + s * 0.05f, cy + s * 0.05f); path.lineTo(cx - s * 0.2f, cy + s * 0.95f)
                path.lineTo(cx + s * 0.6f, cy - s * 0.1f); path.lineTo(cx + s * 0.05f, cy - s * 0.1f); path.close()
                c.drawPath(path, glyphFill)
                return
            }
            "menu" -> {
                c.drawLine(cx - s * 0.75f, cy - s * 0.5f, cx + s * 0.75f, cy - s * 0.5f, glyphPaint)
                c.drawLine(cx - s * 0.75f, cy, cx + s * 0.75f, cy, glyphPaint)
                c.drawLine(cx - s * 0.75f, cy + s * 0.5f, cx + s * 0.75f, cy + s * 0.5f, glyphPaint)
                return
            }
            "back" -> {
                c.drawRect(cx - s * 0.7f, cy - s * 0.6f, cx + s * 0.2f, cy + s * 0.2f, glyphPaint)
                c.drawRect(cx - s * 0.15f, cy - s * 0.15f, cx + s * 0.7f, cy + s * 0.6f, glyphPaint)
                return
            }
            "l3" -> { // Taunt shard
                c.drawLine(cx, cy - s * 0.75f, cx, cy + s * 0.25f, glyphPaint)
                c.drawCircle(cx, cy + s * 0.65f, s * 0.14f, glyphFill)
                return
            }
            "r3" -> { // Camera recenter arc
                val rect = RectF(cx - s * 0.65f, cy - s * 0.65f, cx + s * 0.65f, cy + s * 0.65f)
                c.drawArc(rect, 35f, 290f, false, glyphPaint)
                return
            }
        }
        c.drawPath(path, glyphPaint)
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
                        joyPid = pid
                        updateJoy(x, y, jcx, jcy, jr)
                        changed = true
                    }
                    camPid == -1 && x > w * 0.48f && y > h * 0.18f -> {
                        camPid = pid
                        camLastX = x
                        camLastY = y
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
                            val dx = x - camLastX
                            val dy = y - camLastY
                            camLastX = x
                            camLastY = y
                            rx = (dx * 1600f).toInt().coerceIn(-32767, 32767)
                            ry = (dy * 1600f).toInt().coerceIn(-32767, 32767)
                            changed = true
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
        val mag = hypot(nx, ny) / r
        if (mag < 0.16f) {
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
            val hitR = b.rad * unit * 1.38f
            if (d <= hitR && d < bestDist) {
                bestDist = d
                bestBit = b.bit
            }
        }
        return bestBit
    }
}
