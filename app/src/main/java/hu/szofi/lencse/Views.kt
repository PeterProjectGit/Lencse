package hu.szofi.lencse

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.*

object Pal {
    const val LIME = 0xFFC6FF3D.toInt()
    const val PINK = 0xFFFF3D9A.toInt()
    const val CYAN = 0xFF3DF5FF.toInt()
    const val PURPLE = 0xFF8A5CFF.toInt()
    const val ORANGE = 0xFFFF8A2A.toInt()
    const val YELLOW = 0xFFFFE53D.toInt()
    const val BLUE = 0xFF3D7BFF.toInt()
    const val BG = 0xFF07070C.toInt()
    const val TXT = 0xFFF4F1FF.toInt()
    const val DIM = 0x8CF4F1FF.toInt()
    const val GLASS = 0x26000000
    val RAINBOW = intArrayOf(PINK, ORANGE, YELLOW, LIME, CYAN, BLUE, PURPLE, PINK)
}

/** Kritikusan csillapított rugó: természetes, „fizikai” mozgás időzítő helyett. */
class Spring(var value: Float, private val stiffness: Float = 260f, private val damping: Float = 0.92f,
             private val onUpdate: (Float) -> Unit, private val onRest: (() -> Unit)? = null) {
    private var v = 0f
    var target = value; private set
    private var last = 0L
    private var running = false
    private val cb = object : Choreographer.FrameCallback {
        override fun doFrame(t: Long) {
            val dt = if (last == 0L) 0.016f else ((t - last) / 1e9f).coerceIn(0.001f, 0.033f)
            last = t
            val w = sqrt(stiffness); val c = 2f * damping * w
            val a = -stiffness * (value - target) - c * v
            v += a * dt; value += v * dt
            onUpdate(value)
            if (abs(value - target) < 0.0015f && abs(v) < 0.01f) {
                value = target; v = 0f; running = false; last = 0L; onUpdate(value); onRest?.invoke()
            } else Choreographer.getInstance().postFrameCallback(this)
        }
    }
    fun animateTo(t: Float, kick: Float = 0f) {
        target = t; v += kick
        if (!running) { running = true; last = 0L; Choreographer.getInstance().postFrameCallback(cb) }
    }
    fun snap(t: Float) { target = t; value = t; v = 0f; onUpdate(t) }
    val isRunning get() = running
}

/** Normál exponáló: álló helyzetben nem animál (nem fogyaszt), csak lenyomáskor. */
class ShutterView(ctx: Context) : View(ctx) {
    var video = false; set(v) { field = v; invalidate() }
    var recording = false; set(v) { field = v; invalidate() }
    private var press = 0f
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val spring = Spring(0f, 520f, 0.6f, { press = it; invalidate() })
    fun pulse() { spring.snap(1f); spring.animateTo(0f) }
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> spring.animateTo(1f)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> spring.animateTo(0f)
        }
        return super.onTouchEvent(e)
    }
    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f; val r = min(width, height) / 2f
        val d = resources.displayMetrics.density
        p.style = Paint.Style.STROKE; p.strokeWidth = 3.5f * d
        p.shader = SweepGradient(cx, cy, Pal.RAINBOW, null)
        c.drawCircle(cx, cy, r - 2.5f * d, p)
        p.shader = null; p.style = Paint.Style.FILL
        val inner = (r - 8f * d) * (1f - 0.12f * press)
        if (recording) {
            p.color = 0xFFFF2D55.toInt()
            val s = inner * 0.55f
            c.drawRoundRect(cx - s, cy - s, cx + s, cy + s, s * 0.3f, s * 0.3f, p)
        } else {
            p.color = if (video) 0xFFFF2D55.toInt() else Pal.TXT
            c.drawCircle(cx, cy, inner, p)
        }
    }
}

/**
 * A küldés gomb: saját rajzolású chatbuborék – puha „squircle”, ívelt farokkal, irizáló
 * színátmenettel és üveges csillanással; benne három pötty, ami új képnél „gépel”.
 */
class BubbleView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var bounce = 0f
    private var typing = 0f
    private val spring = Spring(0f, 300f, 0.45f, { bounce = it; invalidate() })
    private var typeAnim: ValueAnimator? = null

    fun announce() {
        spring.snap(0.35f); spring.animateTo(0f)
        typeAnim?.cancel()
        typeAnim = ValueAnimator.ofFloat(0f, 3f).apply {
            duration = 1400; interpolator = null
            addUpdateListener { typing = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() { override fun onAnimationEnd(a: android.animation.Animator) { typing = 0f; invalidate() } })
            start()
        }
    }

    private fun bubblePath(w: Float, h: Float): Path {
        val path = Path()
        val l = w * 0.08f; val t = h * 0.1f; val r = w * 0.92f; val b = h * 0.74f
        val k = 0.5f
        val mx = (l + r) / 2f; val my = (t + b) / 2f
        path.moveTo(mx, t)
        path.cubicTo(r - (r - mx) * (1 - k) * 0.4f, t, r, t + (my - t) * 0.25f, r, my)
        path.cubicTo(r, b - (b - my) * 0.2f, r - (r - mx) * 0.25f, b, mx + w * 0.06f, b)
        // farok: lágy, ívelt csepp balra le
        path.cubicTo(mx - w * 0.06f, b, l + w * 0.2f, b + h * 0.02f, l + w * 0.06f, h * 0.93f)
        path.cubicTo(l + w * 0.13f, b + h * 0.04f, l + w * 0.1f, b - h * 0.02f, l + w * 0.08f, b - h * 0.08f)
        path.cubicTo(l, b - h * 0.2f, l, my + h * 0.08f, l, my)
        path.cubicTo(l, t + (my - t) * 0.25f, l + (mx - l) * 0.6f, t, mx, t)
        path.close()
        return path
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val d = resources.displayMetrics.density
        c.save()
        val s = 1f + bounce * 0.25f
        c.scale(s, s, w * 0.2f, h * 0.9f)
        c.rotate(-bounce * 12f, w * 0.2f, h * 0.9f)
        val path = bubblePath(w, h)
        // árnyék
        p.shader = null; p.style = Paint.Style.FILL; p.color = 0x55000000
        c.save(); c.translate(0f, 2f * d); c.drawPath(path, p); c.restore()
        // irizáló kitöltés
        p.shader = LinearGradient(0f, 0f, w, h, intArrayOf(0xFFFF5AC8.toInt(), 0xFF9B5CFF.toInt(), 0xFF3DD8FF.toInt()), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        c.drawPath(path, p)
        // belső fény
        p.shader = RadialGradient(w * 0.32f, h * 0.22f, w * 0.55f, 0x88FFFFFF.toInt(), 0x00FFFFFF, Shader.TileMode.CLAMP)
        c.drawPath(path, p)
        // vékony fényes perem
        p.shader = null; p.style = Paint.Style.STROKE; p.strokeWidth = 1.2f * d; p.color = 0x66FFFFFF
        c.drawPath(path, p)
        // csillanás
        p.style = Paint.Style.STROKE; p.strokeCap = Paint.Cap.ROUND; p.strokeWidth = 2f * d; p.color = 0xCCFFFFFF.toInt()
        c.drawArc(w * 0.2f, h * 0.16f, w * 0.55f, h * 0.5f, 200f, 50f, false, p)
        // pöttyök
        p.style = Paint.Style.FILL; p.color = Color.WHITE
        val cy = h * 0.43f
        for (i in 0..2) {
            val ph = typing - i * 0.35f
            val lift = if (typing > 0f) max(0f, sin((ph % 1f) * PI.toFloat())) * h * 0.07f else 0f
            c.drawCircle(w * (0.32f + i * 0.18f), cy - lift, w * 0.058f, p)
        }
        c.restore()
    }
}

/** Trip-gomb: kis forgó szivárvány-örvény. Csak dupla koppintásra kapcsol. */
class TripOrb(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    var on = false; set(v) { field = v; invalidate() }
    private var spin = 0f
    private var wobble = 0f
    private val spring = Spring(0f, 400f, 0.35f, { wobble = it; invalidate() })
    fun nudge() { spring.snap(0.6f); spring.animateTo(0f) }
    fun twist() { spin += 120f; invalidate() }
    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f; val r = min(width, height) / 2f * (1f + wobble * 0.15f)
        val sg = SweepGradient(cx, cy, Pal.RAINBOW, null)
        sg.setLocalMatrix(Matrix().apply { postRotate(spin, cx, cy) })
        p.shader = sg; p.style = Paint.Style.FILL
        c.drawCircle(cx, cy, r * 0.86f, p)
        // spirálkar
        p.shader = null; p.style = Paint.Style.STROKE; p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = r * 0.13f; p.color = if (on) Pal.BG else 0xE6FFFFFF.toInt()
        val path = Path()
        for (i in 0..60) {
            val t = i / 60f
            val a = Math.toRadians((spin + t * 540f).toDouble())
            val rr = r * 0.62f * t
            val x = cx + cos(a).toFloat() * rr; val y = cy + sin(a).toFloat() * rr
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        c.drawPath(path, p)
        p.strokeWidth = r * 0.07f; p.color = 0x88000000.toInt()
        c.drawCircle(cx, cy, r * 0.88f, p)
    }
}

/** Fényerő-tárcsa a lámpához: körív, húzható gomb, haptikus pöccenésekkel. */
class DialView(ctx: Context, var value: Float, val onChange: (Float) -> Unit) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val start = 135f; private val sweep = 270f
    var dark = false; set(v) { field = v; invalidate() }
    private var lastTick = -1
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) parent.requestDisallowInterceptTouchEvent(true)
        if (e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_MOVE) {
            val a = (Math.toDegrees(atan2((e.y - height / 2f).toDouble(), (e.x - width / 2f).toDouble())).toFloat() + 360f) % 360f
            var rel = (a - start + 360f) % 360f
            if (rel > sweep) rel = if (rel - sweep < (360f - sweep) / 2f) sweep else 0f
            value = (rel / sweep).coerceIn(0.02f, 1f)
            val tick = (value * 20).toInt()
            if (tick != lastTick) { lastTick = tick; performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
            onChange(value); invalidate()
            return true
        }
        return true
    }
    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        val cx = width / 2f; val cy = height / 2f; val r = min(width, height) / 2f - 14f * d
        val fg = if (dark) 0xFF141018.toInt() else Color.WHITE
        p.style = Paint.Style.STROKE; p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = 10f * d; p.shader = null; p.color = if (dark) 0x33000000 else 0x33FFFFFF
        c.drawArc(cx - r, cy - r, cx + r, cy + r, start, sweep, false, p)
        p.shader = SweepGradient(cx, cy, intArrayOf(Pal.PINK, Pal.ORANGE, Pal.YELLOW, Pal.CYAN, Pal.PURPLE, Pal.PINK), null)
        c.drawArc(cx - r, cy - r, cx + r, cy + r, start, sweep * value, false, p)
        p.shader = null
        val a = Math.toRadians((start + sweep * value).toDouble())
        val kx = cx + cos(a).toFloat() * r; val ky = cy + sin(a).toFloat() * r
        p.style = Paint.Style.FILL; p.color = fg
        c.drawCircle(kx, ky, 13f * d, p)
        p.color = if (dark) Color.WHITE else 0xFF141018.toInt(); p.textAlign = Paint.Align.CENTER
        p.textSize = 30f * d; p.typeface = Typeface.DEFAULT_BOLD; p.color = fg
        c.drawText("${(value * 100).roundToInt()}%", cx, cy + 10f * d, p)
        p.textSize = 11f * d; p.typeface = Typeface.DEFAULT
        c.drawText("FÉNYERŐ", cx, cy + 30f * d, p)
    }
}

class GridView(ctx: Context) : View(ctx) {
    private val p = Paint().apply { color = 0x40FFFFFF; strokeWidth = 1.5f }
    override fun onDraw(c: Canvas) {
        for (i in 1..2) {
            c.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), p)
            c.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, p)
        }
    }
}

class FocusView(ctx: Context) : View(ctx) {
    private var x = 0f; private var y = 0f; private var t0 = 0L
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    fun show(x: Float, y: Float) { this.x = x; this.y = y; t0 = SystemClock.uptimeMillis(); invalidate() }
    override fun onDraw(c: Canvas) {
        val e = SystemClock.uptimeMillis() - t0
        if (t0 == 0L || e > 1200) return
        val k = (e / 250f).coerceAtMost(1f)
        val d = resources.displayMetrics.density
        p.strokeWidth = 2f * d
        p.shader = SweepGradient(x, y, intArrayOf(Pal.LIME, Pal.CYAN, Pal.PURPLE, Pal.PINK, Pal.LIME), null)
        p.alpha = if (e < 900) 255 else ((1200 - e) / 300f * 255).toInt()
        c.drawCircle(x, y, (48f - 14f * k) * d, p)
        postInvalidateOnAnimation()
    }
}

class SwitchView(ctx: Context, var on: Boolean, val cb: (Boolean) -> Unit) : View(ctx) {
    private var k = if (on) 1f else 0f
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    init { setOnClickListener { toggle() } }
    fun toggle() {
        on = !on; cb(on)
        ValueAnimator.ofFloat(k, if (on) 1f else 0f).apply { duration = 180; addUpdateListener { k = it.animatedValue as Float; invalidate() } }.start()
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }
    override fun onDraw(c: Canvas) {
        val h = height.toFloat(); val w = width.toFloat(); val r = h / 2f
        p.shader = null; p.color = 0x33FFFFFF
        c.drawRoundRect(0f, 0f, w, h, r, r, p)
        if (k > 0f) {
            p.shader = LinearGradient(0f, 0f, w, 0f, Pal.LIME, Pal.CYAN, Shader.TileMode.CLAMP); p.alpha = (k * 255).toInt()
            c.drawRoundRect(0f, 0f, w, h, r, r, p)
        }
        p.shader = null; p.alpha = 255; p.color = if (on) Pal.BG else Pal.TXT
        c.drawCircle(r + (w - h) * k, r, r * 0.72f, p)
    }
}

/** Néhány pixeles RGB-csík a kijelző legszélén exponáláskor; nyugalomban nem rajzol semmit. */
class EdgeGlowView(ctx: Context) : View(ctx) {
    private var phase = 0f
    private var level = 0f
    private var fill = 0f
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fp = Paint()
    private val d = ctx.resources.displayMetrics.density
    private var spin: ValueAnimator? = null
    private var fade: ValueAnimator? = null
    init { isClickable = false; isFocusable = false }
    private fun cornerPx(): Float {
        val ins = rootWindowInsets ?: return 30f * d
        val r = listOf(RoundedCorner.POSITION_TOP_LEFT, RoundedCorner.POSITION_TOP_RIGHT, RoundedCorner.POSITION_BOTTOM_LEFT, RoundedCorner.POSITION_BOTTOM_RIGHT)
            .mapNotNull { ins.getRoundedCorner(it)?.radius }.maxOrNull()
        return r?.toFloat() ?: (30f * d)
    }
    private fun startSpin(ms: Long) {
        spin?.cancel()
        spin = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms; repeatCount = ValueAnimator.INFINITE; interpolator = null
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
            start()
        }
    }
    private fun animLevel(to: Float, toFill: Float, ms: Long, end: (() -> Unit)? = null) {
        fade?.cancel()
        val l0 = level; val f0 = fill
        fade = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms; interpolator = DecelerateInterpolator()
            addUpdateListener { val t = it.animatedValue as Float; level = l0 + (to - l0) * t; fill = f0 + (toFill - f0) * t; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() { override fun onAnimationEnd(a: android.animation.Animator) { end?.invoke() } })
            start()
        }
    }
    fun sweep() { startSpin(700); animLevel(1f, 0f, 120) { postDelayed({ animLevel(0f, 0f, 520) { spin?.cancel() } }, 420) } }
    fun hold(strong: Boolean) { startSpin(1100); animLevel(1f, if (strong) 1f else 0f, 160) }
    fun stop() { if (level == 0f && fill == 0f) return; animLevel(0f, 0f, 380) { spin?.cancel() } }
    override fun onDraw(c: Canvas) {
        if (level <= 0.01f && fill <= 0.01f) return
        val w = width.toFloat(); val h = height.toFloat()
        if (fill > 0f) { fp.color = 0xFFFFF3E6.toInt(); fp.alpha = (fill * 255).toInt(); c.drawRect(0f, 0f, w, h, fp) }
        val sg = SweepGradient(w / 2f, h / 2f, Pal.RAINBOW, null)
        sg.setLocalMatrix(Matrix().apply { postRotate(phase * 360f, w / 2f, h / 2f) })
        p.shader = sg
        val corner = cornerPx()
        val thick = if (fill > 0.5f) 1f * d else 0.6f * d
        for ((mult, alpha) in listOf(2.5f to 0.12f, 1f to 1f)) {
            val sw = thick * mult
            p.strokeWidth = sw
            p.alpha = (alpha * level * 255).toInt()
            val inset = sw / 2f
            c.drawRoundRect(inset, inset, w - inset, h - inset, max(0f, corner - inset), max(0f, corner - inset), p)
        }
    }
}

/** Kis, ikon-szerű kör alakú gomb rajzolt jellel (villám, fogaskerék, Aa, kilépés, lencse-forgatás). */
class IconButton(ctx: Context, var glyph: String) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    var active = false; set(v) { field = v; invalidate() }
    var tint = Pal.TXT; set(v) { field = v; invalidate() }
    var bg = 0x40000000; set(v) { field = v; invalidate() }
    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        val cx = width / 2f; val cy = height / 2f; val r = min(width, height) / 2f
        p.style = Paint.Style.FILL; p.shader = null
        p.color = if (active) Pal.LIME else bg
        c.drawCircle(cx, cy, r, p)
        p.color = if (active) Pal.BG else tint
        p.style = Paint.Style.STROKE; p.strokeWidth = 1.9f * d; p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND
        val s = r * 0.42f
        when (glyph) {
            "bolt" -> {
                p.style = Paint.Style.FILL
                val path = Path().apply {
                    moveTo(cx + s * 0.15f, cy - s); lineTo(cx - s * 0.55f, cy + s * 0.12f); lineTo(cx - s * 0.02f, cy + s * 0.12f)
                    lineTo(cx - s * 0.18f, cy + s); lineTo(cx + s * 0.55f, cy - s * 0.15f); lineTo(cx + s * 0.02f, cy - s * 0.15f); close()
                }
                c.drawPath(path, p)
            }
            "gear" -> {
                c.drawCircle(cx, cy, s * 0.42f, p)
                for (i in 0 until 8) {
                    val a = i * PI / 4
                    c.drawLine(cx + cos(a).toFloat() * s * 0.72f, cy + sin(a).toFloat() * s * 0.72f,
                        cx + cos(a).toFloat() * s, cy + sin(a).toFloat() * s, p)
                }
                c.drawCircle(cx, cy, s * 0.72f, p)
            }
            "flip" -> {
                c.drawArc(cx - s, cy - s, cx + s, cy + s, 200f, 140f, false, p)
                c.drawArc(cx - s, cy - s, cx + s, cy + s, 20f, 140f, false, p)
                c.drawLine(cx + s * 0.94f, cy - s * 0.34f, cx + s * 0.94f + s * 0.05f, cy - s * 0.85f, p)
                c.drawLine(cx - s * 0.94f, cy + s * 0.34f, cx - s * 0.94f - s * 0.05f, cy + s * 0.85f, p)
            }
            "lamp" -> {
                p.style = Paint.Style.FILL
                c.drawCircle(cx, cy, s * 0.42f, p)
                p.style = Paint.Style.STROKE
                for (i in 0 until 8) {
                    val a = i * PI / 4
                    c.drawLine(cx + cos(a).toFloat() * s * 0.66f, cy + sin(a).toFloat() * s * 0.66f,
                        cx + cos(a).toFloat() * s * 0.95f, cy + sin(a).toFloat() * s * 0.95f, p)
                }
            }
            "close" -> { c.drawLine(cx - s * 0.6f, cy - s * 0.6f, cx + s * 0.6f, cy + s * 0.6f, p); c.drawLine(cx + s * 0.6f, cy - s * 0.6f, cx - s * 0.6f, cy + s * 0.6f, p) }
            "hq" -> {
                p.style = Paint.Style.FILL; p.textAlign = Paint.Align.CENTER; p.textSize = r * 0.62f; p.typeface = Typeface.DEFAULT_BOLD
                c.drawText("HQ", cx, cy + r * 0.22f, p)
            }
            else -> {
                p.style = Paint.Style.FILL; p.textAlign = Paint.Align.CENTER; p.textSize = r * 0.75f; p.typeface = Typeface.DEFAULT_BOLD
                c.drawText(glyph, cx, cy + r * 0.27f, p)
            }
        }
    }
}

/** Egyszerű „pattanós” megjelenítés. */
fun View.popIn() {
    scaleX = 0.6f; scaleY = 0.6f; alpha = 0f
    animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(320).setInterpolator(OvershootInterpolator(2.2f)).start()
}
