package dev.intwin

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

/** The Linux display. Android touches become real wl_touch events (not mouse emulation). */
@SuppressLint("ViewConstructor")
class TouchSurfaceView(ctx: Context, private val link: () -> BridgeLink?) : SurfaceView(ctx) {
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val l = link() ?: return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                l.send(Proto.TOUCH_DOWN, e.getPointerId(i), e.getX(i).toInt(), e.getY(i).toInt())
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount)
                l.send(Proto.TOUCH_MOVE, e.getPointerId(i), e.getX(i).toInt(), e.getY(i).toInt())
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> l.send(Proto.TOUCH_UP, e.getPointerId(e.actionIndex))
            MotionEvent.ACTION_CANCEL -> l.send(Proto.TOUCH_CANCEL)
        }
        l.send(Proto.TOUCH_FRAME)
        return true
    }
}

/** Laptop-mode touchpad: move, tap to click, two-finger tap = right click, two-finger drag = scroll. */
class TrackpadView(ctx: Context, private val link: () -> BridgeLink?) : View(ctx) {
    private val bg = Paint().apply { color = Color.rgb(34, 40, 48) }
    private val zone = Paint().apply { color = Color.rgb(46, 54, 64) }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(120, 132, 146); textSize = 34f; textAlign = Paint.Align.CENTER }
    private var lastX = 0f; private var lastY = 0f
    private var downT = 0L; private var moved = 0f; private var maxPtrs = 0
    private var buttonHeld = 0
    private val btnZone get() = height * 0.78f

    override fun onDraw(c: Canvas) {
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bg)
        c.drawRect(0f, btnZone, width / 2f - 2, height.toFloat(), zone)
        c.drawRect(width / 2f + 2, btnZone, width.toFloat(), height.toFloat(), zone)
        c.drawText("Touchpad", width / 2f, btnZone / 2, txt)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val l = link() ?: return true
        val sens = 1.8f
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x; lastY = e.y; downT = e.eventTime; moved = 0f; maxPtrs = 1
                if (e.y > btnZone) { buttonHeld = if (e.x < width / 2f) 0x110 else 0x111; l.send(Proto.PTR_BTN, buttonHeld, 1) }
            }
            MotionEvent.ACTION_POINTER_DOWN -> { maxPtrs = maxOf(maxPtrs, e.pointerCount); lastX = e.x; lastY = e.y }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - lastX; val dy = e.y - lastY
                lastX = e.x; lastY = e.y; moved += hypot(dx, dy)
                if (e.pointerCount >= 2) l.send(Proto.PTR_AXIS, 0, (-dy * 256).toInt())
                else l.send(Proto.PTR_REL, (dx * sens * 256).toInt(), (dy * sens * 256).toInt())
            }
            MotionEvent.ACTION_UP -> {
                if (buttonHeld != 0) { l.send(Proto.PTR_BTN, buttonHeld, 0); buttonHeld = 0 }
                else if (moved < 24f && e.eventTime - downT < 250) {
                    val b = if (maxPtrs >= 2) 0x111 else 0x110   // BTN_RIGHT / BTN_LEFT
                    l.send(Proto.PTR_BTN, b, 1); l.send(Proto.PTR_BTN, b, 0)
                }
            }
        }
        return true
    }
}

/** Compact on-screen PC keyboard for laptop mode. Sends real key codes. */
class KeyboardView(ctx: Context, private val link: () -> BridgeLink?) : View(ctx) {
    private class Key(val label: String, val code: Int, val w: Float = 1f, val mod: Boolean = false) {
        val r = RectF(); var down = false; var sticky = false
    }
    private fun k(l: String, c: Int, w: Float = 1f, m: Boolean = false) = Key(l, c, w, m)
    private val rows: List<List<Key>> = listOf(
        listOf(k("esc", 1), k("1", 2), k("2", 3), k("3", 4), k("4", 5), k("5", 6), k("6", 7), k("7", 8), k("8", 9), k("9", 10), k("0", 11), k("-", 12), k("=", 13), k("⌫", 14, 1.6f)),
        listOf(k("tab", 15, 1.4f), k("q", 16), k("w", 17), k("e", 18), k("r", 19), k("t", 20), k("y", 21), k("u", 22), k("i", 23), k("o", 24), k("p", 25), k("[", 26), k("]", 27), k("\\", 43, 1.2f)),
        listOf(k("caps", 58, 1.6f), k("a", 30), k("s", 31), k("d", 32), k("f", 33), k("g", 34), k("h", 35), k("j", 36), k("k", 37), k("l", 38), k(";", 39), k("'", 40), k("enter", 28, 1.8f)),
        listOf(k("shift", 42, 2.1f, true), k("z", 44), k("x", 45), k("c", 46), k("v", 47), k("b", 48), k("n", 49), k("m", 50), k(",", 51), k(".", 52), k("/", 53), k("shift", 54, 1.9f, true)),
        listOf(k("ctrl", 29, 1.4f, true), k("❖", 125, 1.2f, true), k("alt", 56, 1.2f, true), k("", 57, 5.5f), k("←", 105), k("↑", 103), k("↓", 108), k("→", 106))
    )
    private val held = HashMap<Int, Key>()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val gap = 6f; val rh = (h - gap * (rows.size + 1)) / rows.size
        t.textSize = (rh * 0.38f).coerceAtMost(40f)
        rows.forEachIndexed { ri, row ->
            val total = row.sumOf { it.w.toDouble() }.toFloat()
            val unit = (w - gap * (row.size + 1)) / total
            var x = gap
            for (key in row) {
                key.r.set(x, gap + ri * (rh + gap), x + unit * key.w, gap + ri * (rh + gap) + rh); x += unit * key.w + gap
            }
        }
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.rgb(24, 28, 34))
        for (row in rows) for (key in row) {
            p.color = if (key.down || key.sticky) Color.rgb(61, 174, 233) else Color.rgb(52, 60, 72)
            c.drawRoundRect(key.r, 10f, 10f, p)
            c.drawText(key.label, key.r.centerX(), key.r.centerY() + t.textSize / 3, t)
        }
    }

    private fun hit(x: Float, y: Float) = rows.flatten().firstOrNull { it.r.contains(x, y) }

    private fun press(key: Key, down: Boolean) {
        val l = link() ?: return
        if (key.mod) {   // modifiers latch until the next normal key
            if (down) { key.sticky = !key.sticky; l.key(key.code, key.sticky) }
        } else {
            l.key(key.code, down)
            if (!down) rows.flatten().filter { it.mod && it.sticky }.forEach { it.sticky = false; l.key(it.code, false) }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex; hit(e.getX(i), e.getY(i))?.let { held[e.getPointerId(i)] = it; it.down = true; press(it, true); performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> held.remove(e.getPointerId(e.actionIndex))?.let { it.down = false; press(it, false) }
            MotionEvent.ACTION_CANCEL -> { held.values.forEach { it.down = false; press(it, false) }; held.clear() }
        }
        invalidate(); return true
    }
}
