package hu.szofi.lencse

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.*
import android.util.Log
import android.util.Size
import android.util.TypedValue
import android.view.*
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.min

/**
 * Villámgyors QR-szkenner (BudapestGO „Scan” helyett). Szándékosan minimális:
 * nincs GPU-s effekt, nincs filter – a kamerát (0.6× lencse, 1×-es nézet) már a felület felépítése
 * előtt nyitja, és a talált BudapestGO-linket azonnal visszaadja a BudapestGO-nak.
 */
class ScanActivity : Activity() {

    private lateinit var cm: CameraManager
    private val thread = HandlerThread("scan").apply { start() }
    private val h = Handler(thread.looper)
    private val exec = Executor { h.post(it) }
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var tv: TextureView? = null
    private var lens: Lens? = null
    private lateinit var qr: Qr
    @Volatile private var busy = false
    @Volatile private var done = false
    private var torch = false
    private var borrowed: String? = null
    private lateinit var status: TextView
    private val t0 = SystemClock.uptimeMillis()
    private val previewSize = Size(1440, 1080)

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
        cm = getSystemService(CameraManager::class.java)
        qr = Qr(this)
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            startActivity(Intent(this, MainActivity::class.java).putExtra("mode", "QR")); finish(); return
        }
        // 1) kamera nyitása azonnal (párhuzamosan a felülettel)
        h.post { openCamera() }
        // 2) minimális felület
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val t = TextureView(this)
        tv = t
        t.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, hh: Int) { fit(); h.post { startSession() } }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, hh: Int) { fit() }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        root.addView(t, FrameLayout.LayoutParams(-1, -1))
        root.addView(FrameView(this), FrameLayout.LayoutParams(-1, -1))
        status = TextView(this).apply {
            text = "BudapestGO · tartsd a kódot a keretbe"; setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER
            setPadding(dp(14f).toInt(), dp(9f).toInt(), dp(14f).toInt(), dp(9f).toInt())
            background = GradientDrawable().apply { cornerRadius = dp(40f); setColor(0xB3000000.toInt()) }
        }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM).apply { bottomMargin = dp(120f).toInt() })
        val torchBtn = IconButton(this, "bolt").apply { setOnClickListener { torch = !torch; active = torch; h.post { repeat() } } }
        root.addView(torchBtn, FrameLayout.LayoutParams(dp(56f).toInt(), dp(56f).toInt(), Gravity.BOTTOM or Gravity.START).apply { leftMargin = dp(32f).toInt(); bottomMargin = dp(40f).toInt() })
        val close = IconButton(this, "close").apply { setOnClickListener { finish() } }
        root.addView(close, FrameLayout.LayoutParams(dp(56f).toInt(), dp(56f).toInt(), Gravity.BOTTOM or Gravity.END).apply { rightMargin = dp(32f).toInt(); bottomMargin = dp(40f).toInt() })
        setContentView(root)
        runCatching { window.insetsController?.hide(WindowInsets.Type.statusBars()) }
    }

    private fun fit() {
        val t = tv ?: return
        val vw = t.width.toFloat(); val vh = t.height.toFloat()
        if (vw <= 0 || vh <= 0) return
        // álló 3:4 kép „cover” illesztése
        val iw = previewSize.height.toFloat(); val ih = previewSize.width.toFloat()
        val s = maxOf(vw / iw, vh / ih)
        val m = Matrix()
        m.setScale(iw * s / vw, ih * s / vh, vw / 2f, vh / 2f)
        t.setTransform(m)
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(attempt: Int = 0) {
        val ls = Lens.discover(cm).filter { !it.front }
        val l = ls.minByOrNull { it.base } ?: run {
            runOnUiThread { status.text = "A kamerarendszer most nem elérhető – indítsd újra a telefont" }; return
        }
        lens = l
        try {
            cm.openCamera(l.id, exec, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { device = d; startSession() }
                override fun onDisconnected(d: CameraDevice) { d.close() }
                override fun onError(d: CameraDevice, e: Int) {
                    d.close(); Log.e(TAG, "scan cam hiba $e")
                    if (attempt < 3) h.postDelayed({ openCamera(attempt + 1) }, 150L * (attempt + 1))
                }
            })
        } catch (e: Exception) {
            if (attempt < 3) h.postDelayed({ openCamera(attempt + 1) }, 150L * (attempt + 1))
        }
    }

    private fun startSession() {
        val d = device ?: return
        val st = tv?.surfaceTexture ?: return
        if (session != null) return
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        val ps = Surface(st)
        val r = ImageReader.newInstance(1280, 960, ImageFormat.YUV_420_888, 3)
        r.setOnImageAvailableListener({ rr -> onImage(rr) }, h)
        reader = r
        val outs = listOf(OutputConfiguration(ps), OutputConfiguration(r.surface))
        d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, exec, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                session = s; repeat()
                Log.i(TAG, "szkenner kész ${SystemClock.uptimeMillis() - t0} ms alatt")
            }
            override fun onConfigureFailed(s: CameraCaptureSession) { Log.e(TAG, "scan session hiba") }
        }))
        surfaces = ps to r.surface
    }
    private var surfaces: Pair<Surface, Surface>? = null

    private fun repeat() {
        val d = device ?: return; val s = session ?: return; val (ps, rs) = surfaces ?: return
        val l = lens ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ps); b.addTarget(rs)
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(24, 30))
            // „1×”: a 0.6× lencse közepét vágjuk ki (1/0.6)
            val a = l.chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (a != null) {
                val z = 1f / l.base
                val w = (a.width() / z).toInt(); val hh = (a.height() / z).toInt()
                b.set(CaptureRequest.SCALER_CROP_REGION, Rect(a.centerX() - w / 2, a.centerY() - hh / 2, a.centerX() + w / 2, a.centerY() + hh / 2))
            }
            s.setRepeatingRequest(b.build(), null, h)
        } catch (e: Exception) { Log.e(TAG, "scan repeat", e) }
        // a 0.6× lencsének nincs saját LED-je – kölcsönvesszük
        if (torch && borrowed == null) {
            val id = runCatching { cm.cameraIdList.firstOrNull { it != l.id && cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } }.getOrNull()
            if (id != null && runCatching { cm.setTorchMode(id, true) }.isSuccess) borrowed = id
        } else if (!torch) { borrowed?.let { runCatching { cm.setTorchMode(it, false) } }; borrowed = null }
    }

    private fun onImage(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        if (busy || done) { img.close(); return }
        busy = true
        val rot = (lens?.sensorOrientation ?: 90)
        qr.scanImage(img, rot) { hit ->
            img.close()
            busy = false
            if (hit != null && !done) runOnUiThread { onHit(hit) }
        }
    }

    private fun onHit(hit: Qr.Hit) {
        if (done) return
        done = true
        runCatching { getSystemService(VibratorManager::class.java).defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)) }
        Log.i(TAG, "szkenner: ${hit.raw} (${SystemClock.uptimeMillis() - t0} ms)")
        status.text = if (hit.isBkk) "✓ Megvan → BudapestGO" else "✓ ${hit.title}"
        if (qr.open(hit)) finish()
        else { status.text = hit.raw; done = false }
    }

    override fun onPause() {
        super.onPause()
        borrowed?.let { runCatching { cm.setTorchMode(it, false) } }; borrowed = null
        h.post {
            runCatching { session?.close() }; session = null
            runCatching { device?.close() }; device = null
            runCatching { reader?.close() }; reader = null
        }
        if (!isFinishing) finish()
    }

    override fun onDestroy() { super.onDestroy(); thread.quitSafely(); qr.close() }

    override fun finish() { super.finish(); overridePendingTransition(0, 0) }

    /** Szkennelő keret: négy szivárványos sarok. */
    class FrameView(ctx: android.content.Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        override fun onDraw(c: Canvas) {
            val d = resources.displayMetrics.density
            val s = min(width, height) * 0.68f
            val l = (width - s) / 2f; val t = height * 0.42f - s / 2f
            p.strokeWidth = 5f * d
            p.shader = SweepGradient(width / 2f, t + s / 2f, Pal.RAINBOW, null)
            val k = s * 0.18f
            val pts = listOf(l to t, l + s to t, l to t + s, l + s to t + s)
            for ((i, pt) in pts.withIndex()) {
                val (x, y) = pt
                val dx = if (i % 2 == 0) k else -k; val dy = if (i < 2) k else -k
                c.drawLine(x, y, x + dx, y, p); c.drawLine(x, y, x, y + dy, p)
            }
        }
    }

    companion object { const val TAG = "LencseScan" }
}
