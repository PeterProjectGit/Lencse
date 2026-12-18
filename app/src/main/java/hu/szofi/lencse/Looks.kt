package hu.szofi.lencse

import android.content.Context
import android.graphics.*
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.*

/** A Fold 5 lencséire mért színkalibráció és a képbe égetett felirat. */
object Looks {

    /**
     * A te telefonodon mért árnyék-színhiba (2026.12.17., félhomályban, kalibrációs fotókból):
     * a legsötétebb részek a G csatornához képest ennyivel kékebbek/vörösebbek.
     *  - 0.6× (kamera 2):   R +3,  B +7   → magentás feketék
     *  - 3× tele (0/6):     R +1.5, B +18 → erősen kékes-lilás feketék
     *  - Szelfi (kamera 1): R +12, B +12  → magentás árnyékok
     * A korrekció csak az árnyékokban hat, a „knee” fényerő felett elhalványul.
     */
    data class Calib(val offR: Float, val offB: Float, val knee: Float)
    private val CALIB = mapOf(
        "2/-" to Calib(3f, 7f, 70f),
        "0/6" to Calib(1.5f, 18f, 80f),
        "1/-" to Calib(9f, 10f, 90f),
    )
    fun calibFor(lensKey: String) = CALIB[lensKey] ?: Calib(0f, 0f, 60f)

    // ------------------------------------------------------------------
    data class Stamp(val text: String, val style: Int, val pos: Int, val date: Boolean)

    class Fonts(ctx: Context) {
        val caption: Typeface = load(ctx, "fonts/Unbounded.ttf", "'wght' 800")
        val ui: Typeface = load(ctx, "fonts/SpaceGrotesk.ttf", "'wght' 600")
        val uiBold: Typeface = load(ctx, "fonts/SpaceGrotesk.ttf", "'wght' 700")
        val date: Typeface = runCatching { Typeface.createFromAsset(ctx.assets, "fonts/DSEG7.ttf") }.getOrDefault(Typeface.MONOSPACE)
        private fun load(ctx: Context, p: String, v: String): Typeface =
            runCatching { Typeface.Builder(ctx.assets, p).setFontVariationSettings(v).build() }.getOrDefault(Typeface.DEFAULT_BOLD)
    }

    private val NEON = intArrayOf(0xFFC6FF3D.toInt(), 0xFF3DF5FF.toInt(), 0xFF8A5CFF.toInt(), 0xFFFF3D9A.toInt())

    /** A felirat és a dátumbélyeg rajzolása — ugyanez megy az előnézetre és a kész képre. */
    fun drawStamp(c: Canvas, w: Int, h: Int, st: Stamp, f: Fonts, now: Date = Date()) {
        val u = min(w, h) / 100f
        if (st.text.isNotBlank()) {
            val lines = st.text.trim().split('\n').map { it.trim() }.filter { it.isNotEmpty() }.take(3)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = f.caption; textAlign = Paint.Align.CENTER }
            var size = u * 6.4f
            p.textSize = size
            val maxW = w * 0.86f
            val widest = lines.maxOf { p.measureText(it) }
            if (widest > maxW) { size *= maxW / widest; p.textSize = size }
            val lh = size * 1.18f
            val blockH = lh * lines.size
            val top = when (st.pos) {
                0 -> h * 0.07f
                1 -> (h - blockH) / 2f
                else -> h - blockH - h * (if (st.date) 0.11f else 0.07f)
            }
            val cx = w / 2f
            if (st.style == 2) { // címke
                val bw = lines.maxOf { p.measureText(it) } + u * 7f
                val r = RectF(cx - bw / 2, top - u * 2.2f, cx + bw / 2, top + blockH + u * 1.6f)
                val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE60B0B12.toInt() }
                c.drawRoundRect(r, u * 3.2f, u * 3.2f, bg)
                bg.style = Paint.Style.STROKE; bg.strokeWidth = u * 0.45f; bg.color = 0xFFC6FF3D.toInt()
                c.drawRoundRect(r, u * 3.2f, u * 3.2f, bg)
            }
            lines.forEachIndexed { i, line ->
                val y = top + lh * i + size * 0.92f
                when (st.style) {
                    0 -> { // neon
                        val tw = p.measureText(line)
                        p.shader = null; p.color = 0xFF8A5CFF.toInt()
                        p.setShadowLayer(u * 2.4f, 0f, 0f, 0xCCFF3D9A.toInt())
                        c.drawText(line, cx, y, p)
                        p.clearShadowLayer()
                        p.shader = LinearGradient(cx - tw / 2, 0f, cx + tw / 2, 0f, NEON, null, Shader.TileMode.CLAMP)
                        c.drawText(line, cx, y, p)
                        p.shader = null
                    }
                    1 -> { // tiszta
                        p.color = Color.WHITE
                        p.setShadowLayer(u * 1.3f, 0f, u * 0.35f, 0xAA000000.toInt())
                        c.drawText(line, cx, y, p)
                        p.clearShadowLayer()
                    }
                    else -> { p.color = 0xFFF4F1FF.toInt(); c.drawText(line, cx, y, p) }
                }
            }
        }
        if (st.date) {
            val txt = SimpleDateFormat("dd MM ''yy", Locale.US).format(now)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = f.date; textSize = u * 4.4f; color = 0xFFFF8A2A.toInt(); textAlign = Paint.Align.RIGHT
                setShadowLayer(u * 1.4f, 0f, 0f, 0xDDFF5A00.toInt())
            }
            c.drawText(txt, w - u * 5f, h - u * 5f, p)
        }
    }

}
