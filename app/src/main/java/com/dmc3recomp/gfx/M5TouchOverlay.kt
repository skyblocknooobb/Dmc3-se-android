package com.dmc3recomp.gfx

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Translucent monochrome touch HUD (Hollow Knight-inspired):
 * - Left joystick -> lx/ly (WASD movement)
 * - Compact D-pad (keys 1/3/2/4) beside joystick
 * - Right 2x2 combat cluster -> ATK/GUN/JMP/STY
 * - Tap-to-toggle LOCK (bit 8)
 * - Small secondary buttons tucked in the top corners: MENU, TNT, WEP, SWG, DT, CAM
 * - Top-center DMC3 pull-tab: docked arch -> popped circle -> settings panel
 */
class M5TouchOverlay(
    context: Context,
    private val onInput: (buttons: Int, lx: Int, ly: Int, rx: Int, ry: Int) -> Unit,
    private val onStop: () -> Unit
) : View(context) {

    private enum class MenuState { DOCKED, POPPED, PANEL }

    private enum class SettingsTab(val label: String) {
        QUICK("QUICK"),
        CONTROLS("CONTROLS"),
        GRAPHICS("GRAPHICS"),
        CHEATS("CHEATS")
    }

    private enum class PanelHit {
        CLOSE, OUTSIDE,
        TAB_QUICK, TAB_CONTROLS, TAB_GRAPHICS, TAB_CHEATS,
        HUD, STOP
    }

    private data class PadBtn(
        val bit: Int, val rx: Float, val ry: Float, val rad: Float,
        val label: String, val roundedRect: Boolean = false, val toggle: Boolean = false
    )

    private data class PanelGeo(
        val panel: RectF,
        val close: RectF,
        val tabColumn: RectF,
        val content: RectF,
        val tabs: List<RectF>,
        val telemetry: RectF,
        val hudRow: RectF,
        val stopBtn: RectF
    )

    private val joyCxF = 0.145f
    private val joyCyF = 0.78f
    private val joyRF = 0.145f

    private val buttons = listOf(
        // Top-left utility + Lock-On toggle
        PadBtn(12, 0.065f, 0.21f, 0.036f, "☰", true),
        PadBtn(14, 0.145f, 0.21f, 0.036f, "TNT", true),
        PadBtn(8, 0.095f, 0.34f, 0.047f, "LOCK", true, toggle = true),

        // Top-right secondary cluster (subtle, clear of camera swipe zone)
        PadBtn(9, 0.80f, 0.21f, 0.036f, "WEP", true),
        PadBtn(10, 0.91f, 0.21f, 0.036f, "SWG", true),
        PadBtn(11, 0.80f, 0.33f, 0.036f, "DT", true),
        PadBtn(15, 0.91f, 0.33f, 0.036f, "CAM", true),

        // Bottom-right 2x2 main combat cluster (2-thumb ergonomic)
        PadBtn(6, 0.78f, 0.66f, 0.066f, "ATK"),
        PadBtn(7, 0.91f, 0.66f, 0.062f, "GUN"),
        PadBtn(4, 0.78f, 0.85f, 0.064f, "JMP"),
        PadBtn(5, 0.91f, 0.85f, 0.062f, "STY"),

        // Compact D-pad (keys 1/3/2/4) beside joystick
        PadBtn(0, 0.300f, 0.70f, 0.033f, "▲"),
        PadBtn(1, 0.300f, 0.87f, 0.033f, "▼"),
        PadBtn(2, 0.258f, 0.785f, 0.033f, "◀"),
        PadBtn(3, 0.342f, 0.785f, 0.033f, "▶")
    )

    private var hudVisible = true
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

    private var menuState = MenuState.DOCKED
    private var menuProgress = 0f
    private var panelProgress = 0f
    private var activeTab = SettingsTab.QUICK
    private var panelClosing = false
    private var panelPid = -1
    private var panelPressed: PanelHit? = null

    private var telemetryStage = "idle"
    private var telemetryFrames = 0L
    private var telemetryFps = 0f
    private var telemetryRunning = false
    private var statusMessage = ""

    private var tabAnimator: ValueAnimator? = null
    private var panelAnimator: ValueAnimator? = null

    private val autoCollapse = Runnable {
        if (menuState == MenuState.POPPED) {
            menuState = MenuState.DOCKED
            animateTab(0f, 220L, overshoot = false)
        }
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }
    private val menuPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val menuStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val menuText = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sans = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    private val sansBold = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    private val mono = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
    private val rect = RectF()
    private val textBounds = Rect()

    fun updateTelemetry(stage: String, frames: Long, fps: Float, running: Boolean) {
        telemetryStage = stage
        telemetryFrames = frames
        telemetryFps = fps
        telemetryRunning = running
        if (menuState == MenuState.PANEL || panelProgress > 0f) invalidate()
    }

    fun setStatusMessage(message: String) {
        if (statusMessage == message) return
        statusMessage = message
        if (menuState == MenuState.PANEL || panelProgress > 0f) invalidate()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(autoCollapse)
        tabAnimator?.cancel()
        panelAnimator?.cancel()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val unit = min(w, h)
        if (hudVisible) drawHud(c, w, h, unit)
        drawPullTab(c, w, h, unit)
        if (panelProgress > 0.001f || menuState == MenuState.PANEL) drawPanel(c, w, h, unit)
    }

    private fun drawHud(c: Canvas, w: Float, h: Float, unit: Float) {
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

        for (b in buttons) {
            val cx = b.rx * w
            val cy = b.ry * h
            val r = b.rad * unit
            val pressed = (activeMask and (1 shl b.bit)) != 0
            val latched = b.toggle && (toggledMask and (1 shl b.bit)) != 0

            fillPaint.color = when {
                latched -> 0x44FFFFFF
                pressed -> 0x55FFFFFF
                else    -> 0x28000000
            }
            strokePaint.color = when {
                latched || pressed -> Color.WHITE
                else               -> 0x66FFFFFF
            }
            strokePaint.strokeWidth = if (latched || pressed) 3f else (if (b.roundedRect) 1.8f else 2f)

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
                b.label.length >= 4 -> 0.50f
                b.label.length >= 3 -> 0.58f
                else                -> 0.76f
            })
            val ty = cy - (textPaint.descent() + textPaint.ascent()) / 2f
            c.drawText(b.label, cx, ty, textPaint)
        }
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun configureMenuText(size: Float, color: Int, align: Paint.Align, bold: Boolean, monoFont: Boolean) {
        menuText.textSize = size
        menuText.color = color
        menuText.textAlign = align
        menuText.typeface = when {
            monoFont -> mono
            bold -> sansBold
            else -> sans
        }
    }

    private fun drawMenuText(
        c: Canvas, text: String, x: Float, baseline: Float, size: Float, color: Int,
        align: Paint.Align = Paint.Align.LEFT, bold: Boolean = false, monoFont: Boolean = false
    ) {
        configureMenuText(size, color, align, bold, monoFont)
        c.drawText(text, x, baseline, menuText)
    }

    private fun drawMenuTextVCentered(
        c: Canvas, text: String, x: Float, cy: Float, size: Float, color: Int,
        align: Paint.Align = Paint.Align.LEFT, bold: Boolean = false, monoFont: Boolean = false
    ) {
        configureMenuText(size, color, align, bold, monoFont)
        val fm = menuText.fontMetrics
        c.drawText(text, x, cy - (fm.ascent + fm.descent) / 2f, menuText)
    }

    private fun drawMenuTextCentered(
        c: Canvas, text: String, cx: Float, cy: Float, size: Float, color: Int,
        bold: Boolean = false, monoFont: Boolean = false
    ) {
        configureMenuText(size, color, Paint.Align.LEFT, bold, monoFont)
        menuText.getTextBounds(text, 0, text.length, textBounds)
        val x = cx - (textBounds.left + textBounds.right) / 2f
        val baseline = cy - (textBounds.top + textBounds.bottom) / 2f
        c.drawText(text, x, baseline, menuText)
    }

    private fun pullTabRadius(unit: Float): Float = unit * 0.086f

    private fun pullTabCenterY(unit: Float): Float {
        val r = pullTabRadius(unit)
        val targetY = r + unit * 0.022f
        return targetY * menuProgress
    }

    private fun tabHitTest(x: Float, y: Float, w: Float, h: Float, unit: Float): Boolean {
        val r = pullTabRadius(unit)
        if (menuState == MenuState.DOCKED || menuProgress < 0.05f) {
            if (y < 0f || y > r * 1.38f) return false
            val dx = x - w / 2f
            val rr = r * 1.26f
            return dx * dx + y * y <= rr * rr
        }
        val cy = pullTabCenterY(unit)
        val sc = 0.94f + 0.06f * menuProgress.coerceAtMost(1.08f)
        val rr = r * sc * 1.24f
        val dx = x - w / 2f
        val dy = y - cy
        return dx * dx + dy * dy <= rr * rr
    }

    private fun drawPullTab(c: Canvas, w: Float, h: Float, unit: Float) {
        val r = pullTabRadius(unit)
        val p = menuProgress
        val alphaP = p.coerceIn(0f, 1f)
        val cy = pullTabCenterY(unit)
        val scale = 0.94f + 0.06f * p.coerceAtMost(1.08f)
        val radius = r * scale

        val fillAlpha = lerp(102f, 204f, alphaP).toInt()
        val strokeAlpha = lerp(85f, 204f, alphaP).toInt()
        val textAlpha = lerp(170f, 255f, alphaP).toInt()

        fillPaint.color = Color.argb(fillAlpha, 10, 10, 12)
        c.drawCircle(w / 2f, cy, radius, fillPaint)
        strokePaint.color = Color.argb(strokeAlpha, 255, 255, 255)
        strokePaint.strokeWidth = lerp(unit * 0.0022f, unit * 0.0032f, alphaP)
        c.drawCircle(w / 2f, cy, radius, strokePaint)

        val labelCenterY = lerp(radius * 0.46f, cy, alphaP)
        drawMenuTextCentered(
            c, "DMC3", w / 2f, labelCenterY, radius * 0.42f,
            Color.argb(textAlpha, 255, 255, 255), bold = true
        )
    }

    private fun panelGeo(w: Float, h: Float): PanelGeo {
        val panelW = w * 0.72f
        val panelH = h * 0.80f
        val left = (w - panelW) / 2f
        val top = (h - panelH) / 2f
        val panel = RectF(left, top, left + panelW, top + panelH)
        val pad = panelH * 0.045f
        val closeSize = panelH * 0.085f
        val close = RectF(
            panel.right - pad - closeSize, panel.top + pad,
            panel.right - pad, panel.top + pad + closeSize
        )
        val tabW = panelW * 0.27f
        val tabColumn = RectF(panel.left, panel.top, panel.left + tabW, panel.bottom)
        val content = RectF(
            panel.left + tabW + pad, panel.top + pad,
            panel.right - pad, panel.bottom - pad
        )
        val tabs = ArrayList<RectF>(4)
        val tabPad = panelH * 0.040f
        val tabH = panelH * 0.105f
        val tabGap = panelH * 0.025f
        val tabStartY = panel.top + panelH * 0.19f
        val tabL = panel.left + tabPad
        val tabR = panel.left + tabW - tabPad
        for (i in 0 until 4) {
            val t = tabStartY + i * (tabH + tabGap)
            tabs.add(RectF(tabL, t, tabR, t + tabH))
        }
        val ch = content.height()
        val telemetry = RectF(content.left, content.top + ch * 0.14f, content.right, content.top + ch * 0.47f)
        val hudRow = RectF(content.left, content.top + ch * 0.53f, content.right, content.top + ch * 0.70f)
        val stopBtn = RectF(content.left, content.top + ch * 0.76f, content.right, content.top + ch * 0.92f)
        return PanelGeo(panel, close, tabColumn, content, tabs, telemetry, hudRow, stopBtn)
    }

    private fun drawPanel(c: Canvas, w: Float, h: Float, unit: Float) {
        val p = panelProgress.coerceIn(0f, 1f)
        if (p <= 0f) return
        menuPaint.style = Paint.Style.FILL
        menuPaint.color = Color.argb((112f * p).toInt(), 0, 0, 0)
        c.drawRect(0f, 0f, w, h, menuPaint)

        val geo = panelGeo(w, h)
        val panelH = geo.panel.height()
        val cx = geo.panel.centerX()
        val cy = geo.panel.centerY()
        val scale = 0.94f + 0.06f * p
        val save = c.saveLayerAlpha(0f, 0f, w, h, (255f * p).toInt())
        c.scale(scale, scale, cx, cy)

        val corner = panelH * 0.045f
        menuPaint.style = Paint.Style.FILL
        menuPaint.color = 0xE60A0A0C.toInt()
        c.drawRoundRect(geo.panel, corner, corner, menuPaint)
        menuStroke.color = 0x55FFFFFF
        menuStroke.strokeWidth = max(1.2f, unit * 0.0025f)
        c.drawRoundRect(geo.panel, corner, corner, menuStroke)

        val pad = panelH * 0.045f
        menuPaint.style = Paint.Style.FILL
        menuPaint.color = 0x22FFFFFF
        val divX = geo.tabColumn.right
        c.drawRect(divX - 1f, geo.panel.top + pad, divX + 1f, geo.panel.bottom - pad, menuPaint)

        val headerX = geo.tabColumn.left + pad
        drawMenuTextVCentered(c, "DMC3", headerX, geo.panel.top + panelH * 0.085f, panelH * 0.062f, 0xF2FFFFFF.toInt(), bold = true)
        drawMenuTextVCentered(c, "OVERLAY", headerX, geo.panel.top + panelH * 0.135f, panelH * 0.026f, 0x77FFFFFF, bold = true)

        drawTabs(c, geo, panelH)
        if (activeTab == SettingsTab.QUICK) {
            drawQuickTab(c, geo, panelH)
        } else {
            drawPlaceholderTab(c, geo, panelH)
        }
        drawCloseButton(c, geo.close, panelH)
        c.restoreToCount(save)
    }

    private fun tabHitForIndex(index: Int): PanelHit = when (index) {
        0 -> PanelHit.TAB_QUICK
        1 -> PanelHit.TAB_CONTROLS
        2 -> PanelHit.TAB_GRAPHICS
        else -> PanelHit.TAB_CHEATS
    }

    private fun tabForHit(hit: PanelHit): SettingsTab? = when (hit) {
        PanelHit.TAB_QUICK -> SettingsTab.QUICK
        PanelHit.TAB_CONTROLS -> SettingsTab.CONTROLS
        PanelHit.TAB_GRAPHICS -> SettingsTab.GRAPHICS
        PanelHit.TAB_CHEATS -> SettingsTab.CHEATS
        else -> null
    }

    private fun drawTabs(c: Canvas, geo: PanelGeo, panelH: Float) {
        val tabs = SettingsTab.values()
        for (i in tabs.indices) {
            val r = geo.tabs[i]
            val tab = tabs[i]
            val selected = tab == activeTab
            val pressed = panelPressed == tabHitForIndex(i)
            val corner = r.height() * 0.22f
            menuPaint.style = Paint.Style.FILL
            if (selected || pressed) {
                menuPaint.color = if (selected) 0x22FFFFFF else 0x16FFFFFF
                c.drawRoundRect(r, corner, corner, menuPaint)
            }
            if (selected) {
                menuPaint.color = Color.WHITE
                val barW = max(2.5f, r.height() * 0.055f)
                val inset = r.height() * 0.22f
                val bar = RectF(r.left, r.top + inset, r.left + barW, r.bottom - inset)
                c.drawRoundRect(bar, barW / 2f, barW / 2f, menuPaint)
            }
            val color = when {
                selected -> Color.WHITE
                pressed -> 0xE6FFFFFF.toInt()
                else -> 0x99FFFFFF.toInt()
            }
            drawMenuTextVCentered(
                c, tab.label, r.left + r.height() * 0.34f, r.centerY(),
                r.height() * 0.31f, color, bold = selected
            )
        }
    }

    private fun drawQuickTab(c: Canvas, geo: PanelGeo, panelH: Float) {
        val content = geo.content
        val titleSize = panelH * 0.052f
        drawMenuTextVCentered(
            c, "QUICK", content.left, content.top + titleSize * 0.7f,
            titleSize, 0xF2FFFFFF.toInt(), bold = true
        )
        menuPaint.style = Paint.Style.FILL
        menuPaint.color = 0x22FFFFFF
        val ruleY = content.top + content.height() * 0.115f
        c.drawRect(content.left, ruleY, content.right, ruleY + max(1f, panelH * 0.0025f), menuPaint)

        drawTelemetry(c, geo, panelH)
        drawHudRow(c, geo, panelH)
        drawStopButton(c, geo, panelH)

        if (statusMessage.isNotEmpty()) {
            val msgCy = (geo.stopBtn.bottom + geo.content.bottom) / 2f
            drawMenuTextVCentered(
                c, statusMessage, geo.content.left, msgCy,
                panelH * 0.030f, 0xAAFFFFFF.toInt()
            )
        }
    }

    private fun drawTelemetry(c: Canvas, geo: PanelGeo, panelH: Float) {
        val t = geo.telemetry
        val corner = t.height() * 0.12f
        menuPaint.style = Paint.Style.FILL
        menuPaint.color = 0x12FFFFFF
        c.drawRoundRect(t, corner, corner, menuPaint)
        menuStroke.color = 0x2AFFFFFF
        menuStroke.strokeWidth = max(1.2f, panelH * 0.0022f)
        c.drawRoundRect(t, corner, corner, menuStroke)

        val pad = t.height() * 0.15f
        val leftX = t.left + pad
        val splitX = t.left + t.width() * 0.36f
        drawMenuTextVCentered(
            c, "FPS", leftX, t.top + t.height() * 0.18f,
            t.height() * 0.14f, 0x99FFFFFF.toInt(), bold = true
        )
        val fpsText = String.format(Locale.US, "%.1f", telemetryFps)
        drawMenuTextVCentered(
            c, fpsText, leftX, t.top + t.height() * 0.60f,
            t.height() * 0.50f, Color.WHITE, monoFont = true
        )
        menuPaint.style = Paint.Style.FILL
        menuPaint.color = 0x1FFFFFFF
        c.drawRect(splitX - 1f, t.top + pad, splitX + 1f, t.bottom - pad, menuPaint)

        val rx = splitX + t.width() * 0.05f
        drawMenuTextVCentered(
            c, "FRAME $telemetryFrames", rx, t.top + t.height() * 0.28f,
            t.height() * 0.18f, 0xE6FFFFFF.toInt(), monoFont = true
        )
        drawMenuTextVCentered(
            c, "STAGE", rx, t.top + t.height() * 0.52f,
            t.height() * 0.13f, 0x99FFFFFF.toInt(), bold = true
        )
        val stageText = if (telemetryStage.isBlank()) "idle" else telemetryStage
        drawMenuTextVCentered(
            c, stageText, rx, t.top + t.height() * 0.76f,
            t.height() * 0.17f, 0xE6FFFFFF.toInt(), monoFont = true
        )
    }

    private fun drawHudRow(c: Canvas, geo: PanelGeo, panelH: Float) {
        val h = geo.hudRow
        val corner = h.height() * 0.22f
        val pressed = panelPressed == PanelHit.HUD
        menuPaint.style = Paint.Style.FILL
        menuPaint.color = if (pressed) 0x33FFFFFF else 0x16FFFFFF
        c.drawRoundRect(h, corner, corner, menuPaint)
        menuStroke.color = if (pressed) 0xAAFFFFFF.toInt() else 0x2FFFFFFF
        menuStroke.strokeWidth = max(1.2f, panelH * 0.0022f)
        c.drawRoundRect(h, corner, corner, menuStroke)

        val textX = h.left + h.height() * 0.28f
        drawMenuTextVCentered(
            c, "TOUCH HUD", textX, h.top + h.height() * 0.38f,
            h.height() * 0.24f, 0xF2FFFFFF.toInt(), bold = true
        )
        drawMenuTextVCentered(
            c, "Joystick, buttons, swipe", textX, h.top + h.height() * 0.68f,
            h.height() * 0.16f, 0x88FFFFFF.toInt()
        )

        val pillW = h.height() * 1.25f
        val pillH = h.height() * 0.46f
        val pillR = pillH / 2f
        val pillRight = h.right - h.height() * 0.28f
        val pillLeft = pillRight - pillW
        val pillTop = h.centerY() - pillH / 2f
        val pill = RectF(pillLeft, pillTop, pillRight, pillTop + pillH)
        menuPaint.style = Paint.Style.FILL
        menuPaint.color = if (hudVisible) 0x66FFFFFF else 0x1FFFFFFF
        c.drawRoundRect(pill, pillR, pillR, menuPaint)
        val knobR = pillH * 0.38f
        val knobCx = if (hudVisible) pillRight - pillR else pillLeft + pillR
        menuPaint.color = if (hudVisible) Color.WHITE else 0x99FFFFFF.toInt()
        c.drawCircle(knobCx, pill.centerY(), knobR, menuPaint)

        drawMenuTextVCentered(
            c, if (hudVisible) "ON" else "OFF",
            pillLeft - h.height() * 0.16f, h.centerY(),
            h.height() * 0.20f, 0xCCFFFFFF.toInt(), Paint.Align.RIGHT, bold = true
        )
    }

    private fun drawStopButton(c: Canvas, geo: PanelGeo, panelH: Float) {
        val b = geo.stopBtn
        val corner = b.height() * 0.22f
        val pressed = panelPressed == PanelHit.STOP
        menuPaint.style = Paint.Style.FILL
        menuPaint.color = if (pressed) 0x55FFFFFF else 0x16FFFFFF
        c.drawRoundRect(b, corner, corner, menuPaint)
        menuStroke.color = if (pressed) Color.WHITE else 0xAAFFFFFF.toInt()
        menuStroke.strokeWidth = max(1.5f, panelH * 0.0028f)
        c.drawRoundRect(b, corner, corner, menuStroke)
        drawMenuTextCentered(c, "STOP", b.centerX(), b.centerY(), b.height() * 0.34f, Color.WHITE, bold = true)
    }

    private fun drawPlaceholderTab(c: Canvas, geo: PanelGeo, panelH: Float) {
        val content = geo.content
        val titleSize = panelH * 0.052f
        drawMenuTextVCentered(
            c, activeTab.label, content.left, content.top + titleSize * 0.7f,
            titleSize, 0xF2FFFFFF.toInt(), bold = true
        )
        menuPaint.style = Paint.Style.FILL
        menuPaint.color = 0x22FFFFFF
        val ruleY = content.top + content.height() * 0.115f
        c.drawRect(content.left, ruleY, content.right, ruleY + max(1f, panelH * 0.0025f), menuPaint)

        val desc = when (activeTab) {
            SettingsTab.CONTROLS -> "Lock-On mode and button layout will live here."
            SettingsTab.GRAPHICS -> "Renderer and resolution options will live here."
            SettingsTab.CHEATS -> "Game modifiers will live here."
            else -> ""
        }
        val cx = content.centerX()
        val cy = content.centerY()
        drawMenuTextCentered(c, "COMING SOON", cx, cy - panelH * 0.03f, panelH * 0.048f, 0xCCFFFFFF.toInt(), bold = true)
        drawMenuTextCentered(c, desc, cx, cy + panelH * 0.045f, panelH * 0.028f, 0x88FFFFFF.toInt())
    }

    private fun drawCloseButton(c: Canvas, r: RectF, panelH: Float) {
        val corner = r.height() * 0.28f
        val pressed = panelPressed == PanelHit.CLOSE
        menuPaint.style = Paint.Style.FILL
        menuPaint.color = if (pressed) 0x44FFFFFF else 0x14FFFFFF
        c.drawRoundRect(r, corner, corner, menuPaint)
        menuStroke.color = if (pressed) Color.WHITE else 0x4DFFFFFF
        menuStroke.strokeWidth = max(1.2f, panelH * 0.0024f)
        c.drawRoundRect(r, corner, corner, menuStroke)
        val inset = r.width() * 0.33f
        menuStroke.color = if (pressed) Color.WHITE else 0xCCFFFFFF.toInt()
        menuStroke.strokeWidth = max(1.8f, r.height() * 0.055f)
        menuStroke.strokeCap = Paint.Cap.ROUND
        c.drawLine(r.left + inset, r.top + inset, r.right - inset, r.bottom - inset, menuStroke)
        c.drawLine(r.right - inset, r.top + inset, r.left + inset, r.bottom - inset, menuStroke)
        menuStroke.strokeCap = Paint.Cap.BUTT
    }

    private fun animateTab(target: Float, durationMs: Long, overshoot: Boolean) {
        tabAnimator?.cancel()
        val anim = ValueAnimator.ofFloat(menuProgress, target)
        anim.duration = durationMs
        anim.interpolator = if (overshoot) OvershootInterpolator(1.15f) else DecelerateInterpolator(1.6f)
        anim.addUpdateListener {
            menuProgress = it.animatedValue as Float
            invalidate()
        }
        tabAnimator = anim
        anim.start()
    }

    private fun openPanel() {
        removeCallbacks(autoCollapse)
        activeTab = SettingsTab.QUICK
        panelClosing = false
        panelPid = -1
        panelPressed = null
        menuState = MenuState.PANEL
        clearHudPointers()
        animateTab(0f, 200L, overshoot = false)

        panelAnimator?.cancel()
        val anim = ValueAnimator.ofFloat(panelProgress, 1f)
        anim.duration = 230L
        anim.interpolator = DecelerateInterpolator(1.7f)
        anim.addUpdateListener {
            panelProgress = it.animatedValue as Float
            invalidate()
        }
        panelAnimator = anim
        anim.start()
        invalidate()
    }

    private fun closePanel() {
        if (menuState != MenuState.PANEL || panelClosing) return
        panelClosing = true
        panelPid = -1
        panelPressed = null
        panelAnimator?.cancel()
        tabAnimator?.cancel()
        menuProgress = 0f
        val anim = ValueAnimator.ofFloat(panelProgress, 0f)
        anim.duration = 200L
        anim.interpolator = DecelerateInterpolator(1.5f)
        anim.addUpdateListener {
            panelProgress = it.animatedValue as Float
            invalidate()
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (panelClosing) {
                    panelClosing = false
                    panelProgress = 0f
                    menuProgress = 0f
                    menuState = MenuState.DOCKED
                    invalidate()
                }
            }
        })
        panelAnimator = anim
        anim.start()
    }

    private fun clearTransientTouch() {
        btnPointers.clear()
        joyPid = -1
        camPid = -1
        lx = 0
        ly = 0
        rx = 0
        ry = 0
    }

    private fun currentMask(): Int {
        var mask = toggledMask
        for (bit in btnPointers.values) mask = mask or (1 shl bit)
        return mask
    }

    private fun clearHudPointers() {
        val hadTransient = btnPointers.isNotEmpty() || joyPid != -1 || camPid != -1 ||
            lx != 0 || ly != 0 || rx != 0 || ry != 0
        if (!hadTransient) return
        clearTransientTouch()
        val mask = currentMask()
        activeMask = mask
        onInput(mask, lx, ly, rx, ry)
        invalidate()
    }

    private fun toggleHud() {
        hudVisible = !hudVisible
        if (!hudVisible) {
            toggledMask = 0
            clearTransientTouch()
        }
        val mask = currentMask()
        activeMask = mask
        onInput(mask, lx, ly, rx, ry)
        invalidate()
    }

    private fun hitTestPanel(x: Float, y: Float, w: Float, h: Float): PanelHit? {
        val geo = panelGeo(w, h)
        if (geo.close.contains(x, y)) return PanelHit.CLOSE
        if (!geo.panel.contains(x, y)) return PanelHit.OUTSIDE
        for (i in geo.tabs.indices) {
            if (geo.tabs[i].contains(x, y)) return tabHitForIndex(i)
        }
        if (activeTab == SettingsTab.QUICK) {
            if (geo.hudRow.contains(x, y)) return PanelHit.HUD
            if (geo.stopBtn.contains(x, y)) return PanelHit.STOP
        }
        return null
    }

    private fun performPanelAction(hit: PanelHit) {
        when (hit) {
            PanelHit.CLOSE, PanelHit.OUTSIDE -> closePanel()
            PanelHit.HUD -> toggleHud()
            PanelHit.STOP -> onStop()
            else -> {
                val tab = tabForHit(hit)
                if (tab != null) {
                    activeTab = tab
                    invalidate()
                }
            }
        }
    }

    private fun handlePanelTouch(ev: MotionEvent): Boolean {
        val w = width.toFloat()
        val h = height.toFloat()
        val idx = ev.actionIndex
        val pid = ev.getPointerId(idx)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (panelClosing) return true
                panelPid = pid
                panelPressed = hitTestPanel(ev.getX(idx), ev.getY(idx), w, h)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (pid == panelPid && panelPressed != null) {
                    val hit = hitTestPanel(ev.getX(idx), ev.getY(idx), w, h)
                    if (hit != panelPressed) {
                        panelPressed = null
                        invalidate()
                    }
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> return true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (pid == panelPid) {
                    val action = panelPressed
                    panelPid = -1
                    panelPressed = null
                    if (action != null && !panelClosing) performPanelAction(action)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                panelPid = -1
                panelPressed = null
                invalidate()
                return true
            }
        }
        return true
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (menuState == MenuState.PANEL) return handlePanelTouch(ev)

        val w = width.toFloat()
        val h = height.toFloat()
        val unit = min(w, h)
        val jcx = joyCxF * w
        val jcy = joyCyF * h
        val jr = joyRF * unit
        val idx = ev.actionIndex
        val pid = ev.getPointerId(idx)
        var changed = false
        var consumed = false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = ev.getX(idx)
                val y = ev.getY(idx)
                if (tabHitTest(x, y, w, h, unit)) {
                    when (menuState) {
                        MenuState.DOCKED -> {
                            menuState = MenuState.POPPED
                            removeCallbacks(autoCollapse)
                            animateTab(1f, 230L, overshoot = true)
                            postDelayed(autoCollapse, 3500L)
                        }
                        MenuState.POPPED -> openPanel()
                        else -> {}
                    }
                    return true
                }
                if (!hudVisible) return false
                val hit = findNearest(x, y, w, h, unit)
                when {
                    hit != null -> {
                        if (hit.toggle) {
                            toggledMask = toggledMask xor (1 shl hit.bit)
                        } else {
                            btnPointers[pid] = hit.bit
                        }
                        changed = true
                        consumed = true
                    }
                    joyPid == -1 && x < w * 0.28f && y > h * 0.48f -> {
                        joyPid = pid
                        updateJoy(x, y, jcx, jcy, jr)
                        changed = true
                        consumed = true
                    }
                    camPid == -1 && x > w * 0.45f && y > h * 0.16f -> {
                        camPid = pid
                        camLastX = x
                        camLastY = y
                        consumed = true
                    }
                    else -> {
                        if (ev.actionMasked == MotionEvent.ACTION_DOWN) return false
                        consumed = true
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!hudVisible) return false
                consumed = true
                for (i in 0 until ev.pointerCount) {
                    val p = ev.getPointerId(i)
                    val x = ev.getX(i)
                    val y = ev.getY(i)
                    when {
                        p == joyPid -> {
                            updateJoy(x, y, jcx, jcy, jr)
                            changed = true
                        }
                        p == camPid -> {
                            rx = ((x - camLastX) * 1600f).toInt().coerceIn(-32767, 32767)
                            ry = ((y - camLastY) * 1600f).toInt().coerceIn(-32767, 32767)
                            camLastX = x
                            camLastY = y
                            changed = true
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
                if (!hudVisible) return false
                consumed = true
                if (ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                    clearTransientTouch()
                    changed = true
                } else if (pid == joyPid) {
                    joyPid = -1
                    lx = 0
                    ly = 0
                    changed = true
                } else if (pid == camPid) {
                    camPid = -1
                    rx = 0
                    ry = 0
                    changed = true
                } else if (btnPointers.remove(pid) != null) {
                    changed = true
                }
            }
        }

        val mask = currentMask()
        if (changed || mask != activeMask) {
            activeMask = mask
            onInput(mask, lx, ly, rx, ry)
            invalidate()
        }
        return consumed || changed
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
            lx = 0
            ly = 0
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
