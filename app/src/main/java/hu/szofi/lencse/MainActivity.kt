package hu.szofi.lencse

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraManager
import android.media.ExifInterface
import android.media.MediaRecorder
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.util.Size
import android.util.TypedValue
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.*
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*

class MainActivity : Activity(), CameraEngine.Listener, SensorEventListener {

    companion object {
        const val TAG = "Lencse"
        @Volatile var active = false
        @Volatile var lastOpen = 0L
        val ICONS = listOf(".IconFractal" to "Fraktál", ".IconHolo" to "Holo", ".IconTrip" to "Trip")
    }

    enum class Mode(val title: String) { QR("QR"), PHOTO("FOTÓ"), VIDEO("VIDEÓ") }

    /** Az exponálás pillanatában rögzített beállítások (a mentés ezek szerint történik, akármit állítasz utána). */
    data class ShotCtx(val filter: Filter, val stamp: Looks.Stamp?, val time: Float, val lens: Lens)

    // ---------------------------------------------------------------- motorok
    private lateinit var cm: CameraManager
    private lateinit var engine: CameraEngine
    private val gl = GlRenderer()
    private val still = StillProcessor()
    private lateinit var qr: Qr
    private lateinit var fonts: Looks.Fonts
    private val io = Executors.newSingleThreadExecutor()
    private val uiH = Handler(Looper.getMainLooper())
    private fun ui(f: () -> Unit) { uiH.post(f) }
    private val prefs by lazy { getSharedPreferences("lencse", MODE_PRIVATE) }
    private val pending = AtomicInteger(0)

    // ---------------------------------------------------------------- állapot
    private var lenses = listOf<Lens>()
    private var uiLens: Lens? = null           // amit a felület mutat (azonnal)
    private var liveLens: Lens? = null         // ami tényleg megy
    private var uiZoom = 0.6f                  // kijelzett zoom (0.6 … 10)
    private var freezeZoom = 1f
    private var switching = false
    private var mode = Mode.PHOTO
    private var trip = false
    private var light = false
    private var resumed = false
    private var captureIntent = false
    private var compact = false
    private var filterNormal: Filter = Filter.NORMAL[0]
    private var filterTrip: Filter = Filter.TRIP[0]
    private val filter get() = if (trip) filterTrip else filterNormal
    private var stampState = Looks.Stamp("", 0, 2, false)
    @Volatile private var deviceDeg = 0
    private var lastUri: Uri? = null
    private var lastIsVideo = false
    private var dismissedQr: String? = null
    private var dismissedAt = 0L
    private var shownQr: Qr.Hit? = null
    private var sceneIdx = 0

    // videó
    private var recorder: MediaRecorder? = null
    private var recUri: Uri? = null
    private var recPfd: ParcelFileDescriptor? = null
    private var recording = false
    private var recStartedAt = 0L

    // beállítások
    private var setGrid get() = prefs.getBoolean("grid", false); set(v) { prefs.edit().putBoolean("grid", v).apply() }
    private var setScreenFlash get() = prefs.getBoolean("screenflash", true); set(v) { prefs.edit().putBoolean("screenflash", v).apply() }
    private var setVolZoom get() = prefs.getBoolean("volzoom", true); set(v) { prefs.edit().putBoolean("volzoom", v).apply() }
    private var setRgb get() = prefs.getBoolean("rgb", true); set(v) { prefs.edit().putBoolean("rgb", v).apply() }
    private var setAutoQr get() = prefs.getBoolean("autoqr", true); set(v) { prefs.edit().putBoolean("autoqr", v).apply() }
    private var setShake get() = prefs.getBoolean("shake2", false); set(v) { prefs.edit().putBoolean("shake2", v).apply() }
    private var setHq get() = prefs.getBoolean("hq", false); set(v) { prefs.edit().putBoolean("hq", v).apply() }

    // ---------------------------------------------------------------- nézetek
    private lateinit var root: FrameLayout
    private lateinit var surface: SurfaceView
    private lateinit var touch: View
    private lateinit var overlay: FrameLayout
    private lateinit var gridView: GridView
    private lateinit var stampView: View
    private lateinit var focusView: FocusView
    private lateinit var topBar: LinearLayout
    private lateinit var gearBtn: IconButton
    private lateinit var torchBtn: IconButton
    private lateinit var hqBtn: IconButton
    private lateinit var capBtn: IconButton
    private lateinit var lampBtn: IconButton
    private lateinit var tripOrb: TripOrb
    private lateinit var lensBar: LinearLayout
    private lateinit var zoomChip: TextView
    private lateinit var filterScroll: HorizontalScrollView
    private lateinit var filterRow: LinearLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var shutter: ShutterView
    private lateinit var shutterHit: View
    private lateinit var thumb: ImageView
    private lateinit var bubble: BubbleView
    private lateinit var flipBtn: IconButton
    private lateinit var tripFilterChip: TextView
    private lateinit var sceneChip: TextView
    private lateinit var hint: TextView
    private lateinit var busyChip: TextView
    private lateinit var recChip: TextView
    private lateinit var qrChip: LinearLayout
    private lateinit var qrTitle: TextView
    private lateinit var qrAction: TextView
    private lateinit var edge: EdgeGlowView
    private lateinit var flashView: View
    private lateinit var scrim: View
    private var panel: View? = null
    // lámpa
    private lateinit var lightBox: FrameLayout
    private lateinit var dial: DialView
    private lateinit var holeHit: View
    private lateinit var lightClose: IconButton
    private lateinit var lightLabel: TextView
    private var lightSpring: Spring? = null
    private lateinit var orientationL: OrientationEventListener
    private lateinit var sensors: SensorManager

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun dpi(v: Float) = dp(v).roundToInt()

    // =====================================================================
    // Életciklus
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cm = getSystemService(CameraManager::class.java)
        engine = CameraEngine(cm, this)
        // a kamera-felület (GPU) azonnal indul, a felülettel párhuzamosan
        Thread { engine.setPreview(gl.cameraTexture()) }.start()
        fonts = Looks.Fonts(this)
        qr = Qr(this)
        sensors = getSystemService(SensorManager::class.java)
        captureIntent = intent?.action == MediaStore.ACTION_IMAGE_CAPTURE
        mode = if (captureIntent) Mode.PHOTO else runCatching { Mode.valueOf(prefs.getString("mode", "PHOTO")!!) }.getOrDefault(Mode.PHOTO)
        filterNormal = Filter.byId(prefs.getString("filter", "natur"))?.takeIf { it.trip < 0 } ?: Filter.NORMAL[0]
        filterTrip = Filter.byId(prefs.getString("tfilter", "t_aura"))?.takeIf { it.trip >= 0 } ?: Filter.TRIP[2]
        sceneIdx = prefs.getInt("scene2", 0).mod(Filter.SCENES.size)
        stampState = Looks.Stamp(prefs.getString("cap_text", "")!!, prefs.getInt("cap_style", 0), prefs.getInt("cap_pos", 2), prefs.getBoolean("cap_date", false))
        engine.hq = setHq
        lenses = engine.discover()
        Thread { Lens.loadExtensions(cm, lenses); ui { updateHqUi() } }.start()
        val saved = lenses.firstOrNull { it.key == prefs.getString("lens", null) }
        uiLens = saved ?: lenses.filter { !it.front }.minByOrNull { it.eqFocal() } ?: lenses.firstOrNull()
        uiZoom = prefs.getFloat("zoom", uiLens?.base ?: 1f).let { z -> uiLens?.let { l -> z.coerceIn(l.base, l.base * l.maxCrop) } ?: z }
        buildUi()
        applyExtras(intent)
        gl.filter = filter
        orientationL = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) { if (o != ORIENTATION_UNKNOWN) deviceDeg = ((o + 45) / 90 * 90) % 360 }
        }
        prefer60Hz()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 1)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyExtras(intent)
    }

    /** adb-s teszteléshez és a Lencse-őrnek: --es mode QR|PHOTO|VIDEO --es lens 2/- --es filter cine --ez trip true … */
    private fun applyExtras(i: Intent?) {
        i ?: return
        i.getStringExtra("mode")?.let { m -> runCatching { Mode.valueOf(m.uppercase()) }.getOrNull()?.let { selectMode(it) } }
        i.getStringExtra("lens")?.let { want -> lenses.firstOrNull { it.key == want || it.label.equals(want, true) }?.let { pickLens(it, it.base) } }
        if (i.hasExtra("zoom")) setDisplayZoom(i.getFloatExtra("zoom", uiZoom))
        i.getStringExtra("filter")?.let { Filter.byId(it)?.let { f -> if (f.trip >= 0 && !trip) setTrip(true); setFilter(f) } }
        if (i.hasExtra("trip")) setTrip(i.getBooleanExtra("trip", false))
        if (i.hasExtra("scene")) setScene(i.getIntExtra("scene", 0))
        if (i.getBooleanExtra("light", false)) root.postDelayed({ enterLight() }, 400)
        if (i.getBooleanExtra("unlight", false)) root.postDelayed({ exitLight() }, 200)
        if (i.getBooleanExtra("lighttoggle", false)) root.postDelayed({ toggleLightMode() }, 300)
        if (i.getBooleanExtra("shot", false)) root.postDelayed({ onShutter() }, 1600)
        i.getStringExtra("panel")?.let { p -> root.postDelayed({ if (p == "caption") openCaptionPanel() else openSettingsPanel() }, 600) }
        if (i.getBooleanExtra("from_guard", false)) root.postDelayed({ showHint("Itt olvasd be — a link egyből a BudapestGO-ba megy") }, 400)
    }

    override fun onResume() {
        super.onResume()
        resumed = true; active = true; lastOpen = SystemClock.uptimeMillis()
        hideBars()
        orientationL.enable()
        if (setShake) sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        updateGuardDot()
        engine.resetHealth()
        sleeping = false
        thermal(true)
        poke()
        if (light) applyLightBrightness() else startCamera()
    }

    override fun onPause() {
        resumed = false; active = false
        orientationL.disable()
        sensors.unregisterListener(this)
        thermal(false)
        uiH.removeCallbacks(sleepRun)
        if (recording) stopRecording()
        engine.stop()
        gl.camLive = false
        liveLens = null
        edge.stop()
        setBrightness(null)
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        engine.quit(); gl.release(); qr.close()
        io.shutdown()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else showHint("Kamera engedély nélkül nem megy. Engedélyezd a Beállításokban.", sticky = true)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        root.post { layoutAll() }
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        root.post { layoutAll() }
    }

    private fun startCamera() {
        if (!resumed || light || sleeping) return

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        if (lenses.isEmpty()) lenses = engine.discover()
        val l = uiLens ?: lenses.filter { !it.front }.minByOrNull { it.base }?.also { uiLens = it; uiZoom = it.base; rebuildLensBar() }
            ?: run { showHint("A telefon most egyetlen kamerát sem lát (a kamera-szolgáltatás leállt). Indítsd újra a telefont.", sticky = true); return }
        updateQrSink()
        engine.start(l, uiZoom / l.base)
    }

    private fun hideBars() {
        window.decorView.setBackgroundColor(Pal.BG)
        window.insetsController?.let {
            it.hide(WindowInsets.Type.statusBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** A kamera 30 fps-sel jön – a 120 Hz-es kijelzőfrissítés csak a hőt és az akkut eszi. */
    private fun prefer60Hz() {
        val d = display ?: return
        val cur = d.mode
        val m = d.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
            .minByOrNull { abs(it.refreshRate - 60f) } ?: return
        window.attributes = window.attributes.apply { preferredDisplayModeId = m.modeId }
    }

    private fun setBrightness(v: Float?) {
        window.attributes = window.attributes.apply { screenBrightness = v ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
    }

    // =====================================================================
    // Kamera-visszajelzések
    override fun onLensLive(lens: Lens, previewSize: Size, gpuCrop: Boolean) = ui {
        liveLens = lens
        switching = false
        gl.imgAspect = if (lens.sensorOrientation % 180 == 90) previewSize.height.toFloat() / previewSize.width else previewSize.width.toFloat() / previewSize.height
        gl.calib = Looks.calibFor(lens.key)
        syncGpuCrop()
        gl.unfreezeOnNextFrame()
        if (uiLens !== lens) { /* közben már másikat kértél – az motor-oldalon jön */ } else highlightLens()
        updateTorchUi(); updateHqUi()
        Log.i(TAG, "élő: ${lens.label} ${previewSize} zoom ${uiZoom}")
    }

    override fun onLensFailed(lens: Lens, why: String) = ui {
        switching = false
        if (runCatching { cm.cameraIdList.isEmpty() }.getOrDefault(true)) {
            showHint("A telefon kamerarendszere most nem elérhető (a Samsung kamera-szolgáltatás leállt). Indítsd újra a telefont.", sticky = true)
            return@ui
        }
        // másik, egészséges lencsére váltunk – egy kiesett kamera ne vigye magával a többit
        val back = (listOfNotNull(liveLens) + lenses.filter { !it.front } + lenses)
            .firstOrNull { it !== lens && !engine.isSick(it) }
        if (back == null) {
            showHint("A(z) ${lens.label} most nem indult el. Kicsit pihentetem a kamerát, aztán magától újra próbálja.", sticky = true)
            return@ui
        }
        showHint("A(z) ${lens.label} most nem indult el ($why) – átváltottam erre: ${back.label}")
        uiLens = back; uiZoom = back.base
        highlightLens(); layoutAll()
        engine.request(back, 1f)
    }

    override fun onShutterFired(shot: CameraEngine.Shot) {}

    override fun onCooldown(ms: Long) = ui {
        showHint("Sok kamerahiba jött egymás után – ${ms / 1000} mp-ig pihentetem, aztán magától újra próbálja.", sticky = true)
    }

    override fun onJpeg(bytes: ByteArray, shot: CameraEngine.Shot) {
        val c = shot.tag as? ShotCtx ?: ShotCtx(Filter.NORMAL[0], null, 0f, liveLens ?: return)
        pending.incrementAndGet(); ui { updateBusy() }
        io.execute {
            try {
                val needGpu = !c.filter.isNatural || (shot.gpuCrop && shot.crop > 1.001f) || (c.stamp != null && (c.stamp.text.isNotBlank() || c.stamp.date))
                val t0 = SystemClock.uptimeMillis()
                val out = if (needGpu) runCatching {
                    still.process(bytes, c.filter, Looks.calibFor(shot.lensKey), if (shot.gpuCrop) shot.crop else 1f, c.time, c.stamp, fonts)
                }.onFailure { Log.e(TAG, "still", it) }.getOrDefault(bytes) else bytes
                Log.i(TAG, "kép kész: ${c.filter.id} gpu=$needGpu ${SystemClock.uptimeMillis() - t0} ms, ${out.size} bájt")
                if (captureIntent) deliverCapture(out) else saveJpeg(out, bytes, c.filter)
            } finally { pending.decrementAndGet(); ui { updateBusy() } }
        }
    }

    // =====================================================================
    // Lencse és zoom
    private fun uw() = lenses.filter { !it.front }.minByOrNull { it.base }
    private fun tele() = lenses.filter { !it.front }.maxByOrNull { it.base }?.takeIf { it !== uw() }
    private fun front() = lenses.firstOrNull { it.front }

    private fun syncGpuCrop() {
        val l = liveLens ?: return
        gl.gpuCrop = if (engine.gpuCrop(l)) (uiZoom / l.base).coerceIn(1f, l.maxCrop) else 1f
    }

    /** Lencseváltás: a gomb azonnal átvált, a kép kimerevedik, és az új lencse átúszik. */
    private fun pickLens(l: Lens, zoom: Float) {
        val from = uiLens
        uiLens = l
        uiZoom = zoom.coerceIn(l.base, l.base * l.maxCrop)
        prefs.edit().putString("lens", l.key).putFloat("zoom", uiZoom).apply()
        highlightLens()
        if (from !== l && liveLens != null) { gl.freezeNow(); freezeZoom = uiZoom; switching = true }
        if (resumed && !light) engine.request(l, uiZoom / l.base)
        updateTorchUi(); updateHqUi()
    }

    /** Folytonos zoom a lencsék között: a 0.6× 3×-ig vág, onnan átadja a telének (és vissza). */
    private fun setDisplayZoom(zIn: Float) {
        val cur = uiLens ?: return
        if (cur.front) return
        val uw = uw(); val tele = tele()
        val lo = uw?.base ?: cur.base
        val hi = (tele ?: uw ?: cur).let { it.base * it.maxCrop }
        val z = zIn.coerceIn(lo, hi)
        val target = when {
            cur === uw && tele != null && !engine.isSick(tele) && z >= tele.base * 1.0f && zIn > uiZoom -> tele
            cur === tele && uw != null && z < tele.base * 0.985f -> uw
            else -> cur
        }
        if (target !== cur) {
            pickLens(target, z)
            return
        }
        uiZoom = z.coerceIn(cur.base, cur.base * cur.maxCrop)
        if (switching) gl.snapZoom = uiZoom / freezeZoom
        engine.setCrop(uiZoom / cur.base)
        syncGpuCrop()
        updateZoomChip(true)
        uiH.removeCallbacks(zoomHide); uiH.postDelayed(zoomHide, 900)
        highlightLens()
        prefs.edit().putFloat("zoom", uiZoom).apply()
    }
    private val zoomHide = Runnable { updateZoomChip(false) }

    /** A kamera-felület elrejtése/visszahozása (lámpa módhoz). */
    private fun cameraUi(show: Boolean) {
        val v = listOf(topBar, lensBar, zoomChip, filterScroll, modeRow, shutter, shutterHit, thumb, bubble, flipBtn, tripFilterChip, qrChip, busyChip, recChip, overlay, touch)
        if (!show) { v.forEach { it.visibility = View.INVISIBLE }; return }
        listOf(thumb, flipBtn, overlay, touch).forEach { it.visibility = View.VISIBLE }
        bubble.visibility = if (lastUri != null && !captureIntent) View.VISIBLE else View.GONE
        zoomChip.visibility = View.GONE; qrChip.visibility = View.GONE; busyChip.visibility = View.GONE
        recChip.visibility = if (recording) View.VISIBLE else View.GONE
        layoutAll()
    }

    // =====================================================================
    // Exponálás
    private fun onShutter() {
        if (panel != null || light) return
        when {
            mode == Mode.VIDEO && !trip -> if (recording) stopRecording() else startRecording()
            mode == Mode.QR && !trip -> { dismissedQr = null; hideQrChip(); showHint("Keresem a kódot…") }
            else -> takePhoto()
        }
    }

    private fun takePhoto() {
        val l = liveLens ?: return
        val ctx = ShotCtx(filter, if (trip || captureIntent) null else stampState, gl.timeNow(), l)
        vibrate()
        if (trip) {
            gl.burst(gl.shutX, gl.shutY)
            shutterSpring.snap(1f); shutterSpring.animateTo(0f)
        } else shutter.pulse()
        if (l.front && setScreenFlash && !trip) {
            edge.hold(strong = true)
            setBrightness(1f)
            uiH.postDelayed({ engine.capture(deviceDeg, ctx); uiH.postDelayed({ edge.stop(); setBrightness(null) }, 450) }, 600)
        } else {
            engine.capture(deviceDeg, ctx)
            if (!trip) { if (setRgb) edge.sweep(); flashView.alpha = 0.35f; flashView.animate().alpha(0f).setDuration(180).start() }
        }
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    private val EXIF_KEEP = arrayOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_ISO_SPEED_RATINGS, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_FLASH, ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_APERTURE_VALUE, ExifInterface.TAG_SHUTTER_SPEED_VALUE,
    )

    private fun saveJpeg(bytes: ByteArray, original: ByteArray, f: Filter) {
        try {
            val processed = bytes !== original
            val name = "IMG_${stamp()}.jpg"
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Camera")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv) ?: return
            if (processed) {
                // EXIF átmásolása (készülék, záridő, ISO…); a pixelek már álló helyzetben vannak
                val tmp = File(cacheDir, "out_${System.nanoTime()}.jpg"); tmp.writeBytes(bytes)
                runCatching {
                    val src = ExifInterface(ByteArrayInputStream(original))
                    val dst = ExifInterface(tmp.absolutePath)
                    for (t in EXIF_KEEP) src.getAttribute(t)?.let { dst.setAttribute(t, it) }
                    dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                    dst.setAttribute(ExifInterface.TAG_SOFTWARE, "Lencse · ${f.title}")
                    dst.saveAttributes()
                }
                contentResolver.openOutputStream(uri)?.use { os -> tmp.inputStream().use { it.copyTo(os) } }
                tmp.delete()
            } else contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            cv.clear(); cv.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, cv, null, null)
            lastUri = uri; lastIsVideo = false
            val bmp = smallBitmap(bytes, 256)
            ui { setThumb(bmp) }
            Log.i(TAG, "fotó mentve: $uri (${bytes.size} bájt, ${if (processed) "GPU" else "nyers"})")
        } catch (e: Exception) {
            Log.e(TAG, "saveJpeg", e); ui { showHint("Mentési hiba: ${e.message}") }
        }
    }

    private fun smallBitmap(bytes: ByteArray, target: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var s = 1; while (max(o.outWidth, o.outHeight) / (s * 2) >= target) s *= 2
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s }) ?: return null
        val deg = still.exifDegrees(bytes)
        if (deg == 0) return bmp
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
    }

    private fun deliverCapture(bytes: ByteArray) {
        try {
            @Suppress("DEPRECATION")
            val out: Uri? = intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java)
                ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            if (out != null) {
                contentResolver.openOutputStream(out, "wt")?.use { it.write(bytes) }
                ui { setResult(RESULT_OK); finish() }
            } else {
                val bmp = smallBitmap(bytes, 640)
                ui { setResult(RESULT_OK, Intent("inline-data").putExtra("data", bmp)); finish() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "deliverCapture", e)
            ui { showHint("Nem sikerült visszaadni a képet: ${e.message}") }
        }
    }

    // =====================================================================
    // Videó (a GPU rajzolja a kódolóba → a filter a videón is rajta van)
    private fun startRecording() {
        val l = liveLens ?: return
        if (recording) return
        val vs = Size(1080, 1920)
        val audio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!audio) showHint("Mikrofon engedély nélkül hang nélkül veszek fel.")
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "VID_${stamp()}.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Camera")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv) ?: return
        val pfd = contentResolver.openFileDescriptor(uri, "w") ?: return
        val rec = MediaRecorder(this)
        try {
            if (audio) rec.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setOutputFile(pfd.fileDescriptor)
            rec.setVideoEncodingBitRate(17_000_000)
            rec.setVideoFrameRate(30)
            rec.setVideoSize(vs.width, vs.height)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (audio) {
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioEncodingBitRate(192_000); rec.setAudioSamplingRate(48_000); rec.setAudioChannels(2)
            }
            rec.setOrientationHint(if (l.front) (360 - deviceDeg) % 360 else deviceDeg)
            rec.prepare()
            gl.setEncoder(rec.surface, vs.width, vs.height)
            rec.start()
        } catch (e: Exception) {
            Log.e(TAG, "recorder", e)
            gl.setEncoder(null, 0, 0)
            runCatching { rec.release() }; runCatching { pfd.close() }; contentResolver.delete(uri, null, null)
            showHint("A videó nem indult el: ${e.message}")
            return
        }
        recorder = rec; recUri = uri; recPfd = pfd
        recording = true; recStartedAt = SystemClock.elapsedRealtime()
        if (setRgb) edge.sweep()
        recUi(true)
        updateQrSink()
    }

    private fun stopRecording() {
        if (!recording) return
        recording = false
        gl.setEncoder(null, 0, 0)
        val ok = runCatching { recorder?.stop() }.isSuccess
        runCatching { recorder?.release() }; recorder = null
        runCatching { recPfd?.close() }; recPfd = null
        val uri = recUri; recUri = null
        if (uri != null) {
            if (ok) {
                contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                lastUri = uri; lastIsVideo = true
                val bmp = runCatching { contentResolver.loadThumbnail(uri, Size(256, 256), null) }.getOrNull()
                setThumb(bmp)
            } else contentResolver.delete(uri, null, null)
        }
        recUi(false)
        updateQrSink()
    }

    private val recTick = object : Runnable {
        override fun run() {
            if (!recording) return
            val s = (SystemClock.elapsedRealtime() - recStartedAt) / 1000
            recChip.text = "● %02d:%02d".format(s / 60, s % 60)
            uiH.postDelayed(this, 500)
        }
    }

    private fun recUi(on: Boolean) {
        shutter.recording = on
        recChip.visibility = if (on) View.VISIBLE else View.GONE
        if (on) uiH.post(recTick)
        modeRow.alpha = if (on) 0.35f else 1f
    }

    // =====================================================================
    // QR – mindig figyel (takarékosan), és a kódot a megfelelő appban nyitja meg
    private fun updateQrSink() {
        val hot = thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        val want = !light && !trip && !recording && !captureIntent && (mode == Mode.QR || (setAutoQr && mode == Mode.PHOTO && !hot))
        gl.qrInterval = if (mode == Mode.QR) 160L else 600L
        gl.qrSink = if (!want) null else { buf, w, h ->
            qr.scanRgba(buf, w, h) { hit ->
                gl.qrBusy = false
                if (hit != null) ui { onQrHit(hit) }
            }
        }
    }

    private fun onQrHit(h: Qr.Hit) {
        if (!resumed || trip || light) return
        val now = SystemClock.uptimeMillis()
        if (h.raw == dismissedQr && now - dismissedAt < 8000) return
        if (shownQr?.raw == h.raw && qrChip.visibility == View.VISIBLE) { qrAutoHide(); return }
        shownQr = h
        Log.i(TAG, "QR: ${h.raw}")
        if (mode == Mode.QR && h.isBkk) {
            // BudapestGO: nincs mit kérdezni, megy egyből
            vibrate(); dismissedQr = h.raw; dismissedAt = now
            if (qr.open(h)) { showHint("Átadtam a BudapestGO-nak"); return }
        }
        vibrate()
        qrTitle.text = h.title
        qrAction.text = h.action
        qrChip.visibility = View.VISIBLE
        qrChip.popIn()
        qrAutoHide()
    }

    private val qrHide = Runnable { hideQrChip() }
    private fun qrAutoHide() { uiH.removeCallbacks(qrHide); uiH.postDelayed(qrHide, if (mode == Mode.QR) 15000 else 5000) }

    private fun hideQrChip() {
        if (qrChip.visibility != View.VISIBLE) return
        qrChip.animate().alpha(0f).setDuration(160).withEndAction { qrChip.visibility = View.GONE; qrChip.alpha = 1f }.start()
    }

    // =====================================================================
    // TRIP mód
    private fun setTrip(on: Boolean) {
        if (trip == on) return
        if (on && recording) stopRecording()
        trip = on
        tripOrb.on = on
        gl.filter = filter
        gl.scene = if (light) GlRenderer.Scene.LIGHT else if (on) GlRenderer.Scene.TRIP else GlRenderer.Scene.CAMERA
        gl.sceneA = sceneIdx; gl.sceneB = (sceneIdx + 1) % Filter.SCENES.size
        if (on) { hideQrChip(); showHint("TRIP ✦ koppints a háttérre: új univerzum") }
        layoutAll()
        rebuildFilterRow()
        updateQrSink()
        gl.requestRender()
    }

    private var sceneAnim: android.animation.ValueAnimator? = null
    private fun setScene(i: Int) {
        val n = Filter.SCENES.size
        val next = ((i % n) + n) % n
        if (next == sceneIdx) return
        sceneAnim?.end()
        gl.sceneB = next
        sceneAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100; interpolator = DecelerateInterpolator()
            addUpdateListener { gl.sceneMix = it.animatedValue as Float }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { gl.sceneA = next; gl.sceneMix = 0f; gl.requestRender() }
            })
            start()
        }
        sceneIdx = next
        prefs.edit().putInt("scene2", next).apply()
        sceneChip.text = "✦ " + Filter.SCENES[next]
        gl.requestRender()
    }

    private lateinit var shutterSpring: Spring

    // =====================================================================
    // Hő: ha a telefon túlmelegszik, takarékra váltunk; kritikusnál a kamerát is pihentetjük
    private var thermalStatus = 0
    private val thermalL = PowerManager.OnThermalStatusChangedListener { st -> ui { onThermal(st) } }
    private fun thermal(on: Boolean) {
        val pm = getSystemService(PowerManager::class.java)
        if (on) { runCatching { pm.addThermalStatusListener(mainExecutor, thermalL) }; onThermal(pm.currentThermalStatus) }
        else runCatching { pm.removeThermalStatusListener(thermalL) }
    }
    private fun onThermal(st: Int) {
        val prev = thermalStatus
        thermalStatus = st
        gl.eco = st >= PowerManager.THERMAL_STATUS_SEVERE
        updateQrSink()
        // a fotózást SOHA nem tiltjuk meleg miatt – csak minden mást visszaveszünk, ami nem kell a képhez
        engine.eco = st >= PowerManager.THERMAL_STATUS_SEVERE
        if (st >= PowerManager.THERMAL_STATUS_SEVERE && prev < PowerManager.THERMAL_STATUS_SEVERE)
            showHint("Meleg a telefon – takarékos mód (a fotózás ugyanúgy megy)")
    }

    // Alvás: 2 perc érintés nélkül → a kamera leáll (ez a legnagyobb hőforrás), koppintásra azonnal visszajön
    private var sleeping = false
    private val sleepRun = Runnable { goSleep() }
    private fun poke() {
        uiH.removeCallbacks(sleepRun)
        uiH.postDelayed(sleepRun, 120_000L)
    }
    private fun goSleep() {
        if (!resumed || recording || light || panel != null || sleeping) return
        sleeping = true
        engine.stop(); gl.camLive = false; liveLens = null
        showHint("💤 Alvó mód – koppints bárhova a folytatáshoz", sticky = true)
    }
    private fun wake() {
        if (!sleeping) return
        sleeping = false
        hint.visibility = View.GONE
        startCamera()
    }
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            poke()
            if (sleeping) { wake(); return true }
        }
        return super.dispatchTouchEvent(ev)
    }

    // =====================================================================
    // LÁMPA – erős rázásra
    private var lastShake = 0L
    private var peaks = 0
    private var firstPeak = 0L
    private var lastPeak = 0L
    private val grav = FloatArray(3)

    override fun onSensorChanged(e: SensorEvent) {
        for (i in 0..2) grav[i] = grav[i] * 0.85f + e.values[i] * 0.15f
        val lx = e.values[0] - grav[0]; val ly = e.values[1] - grav[1]; val lz = e.values[2] - grav[2]
        val a = sqrt(lx * lx + ly * ly + lz * lz)
        val now = SystemClock.uptimeMillis()
        if (a > 23f && now - lastPeak > 110) {
            if (now - firstPeak > 650) { peaks = 0; firstPeak = now }
            peaks++; lastPeak = now
            if (peaks >= 3 && now - lastShake > 1500) {
                lastShake = now; peaks = 0
                if (panel == null && !recording) { if (light) exitLight() else enterLight() }
            }
        }
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    private fun enterLight() {
        if (light) return
        light = true
        vibrate()
        engine.stop(); gl.camLive = false; liveLens = null   // a kamera közben pihen
        gl.lightMode = 0; gl.lightP = 0f
        gl.white = 1f
        dial.value = prefs.getFloat("light_b", 1f)
        gl.scene = GlRenderer.Scene.LIGHT
        cameraUi(false)
        lightBox.visibility = View.VISIBLE
        lightBox.alpha = 0f; lightBox.animate().alpha(1f).setDuration(250).start()
        layoutLight()
        applyLightBrightness()
        updateQrSink()
        updateLightUi()
        gl.requestRender()
    }

    private fun exitLight() {
        if (!light) return
        light = false
        vibrate()
        lightBox.visibility = View.GONE
        cameraUi(true)
        setBrightness(null)
        gl.scene = if (trip) GlRenderer.Scene.TRIP else GlRenderer.Scene.CAMERA
        startCamera()
        gl.requestRender()
    }

    private fun applyLightBrightness() {
        val v = dial.value
        setBrightness(v.coerceAtLeast(0.02f))
        gl.white = 0.7f + 0.3f * v
        gl.requestRender()
    }

    /** A „lyuk” megnyomása: a túloldal rugósan kitágul, a gomb közben átvált a másikra. */
    private fun toggleLightMode() {
        if (!light) return
        if (lightSpring?.isRunning == true) return
        vibrate()
        val s = Spring(0f, 150f, 1.0f, { v -> gl.lightP = v.coerceIn(0f, 1f); gl.requestRender() }) {
            gl.lightMode = 1 - gl.lightMode; gl.lightP = 0f
            updateLightUi(); gl.requestRender()
        }
        lightSpring = s
        s.animateTo(1f, kick = 2.6f)
    }

    private fun updateLightUi() {
        val rgb = gl.lightMode == 1
        dial.dark = !rgb
        val back = if (setShake) "rázd meg vagy ✕ a visszatéréshez" else "✕ a visszatéréshez"
        lightLabel.text = if (rgb) "RGB-LÁMPA · $back" else "LÁMPA · $back"
        lightLabel.setTextColor(if (rgb) Color.WHITE else 0xFF141018.toInt())
        lightClose.tint = if (rgb) Color.WHITE else 0xFF141018.toInt()
        lightClose.bg = if (rgb) 0x40000000 else 0x22000000
    }

    // =====================================================================
    // Hangerő gombok
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        poke(); if (sleeping) { wake(); return true }
        if (panel == null && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (light) {
                dial.value = (dial.value + if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 0.08f else -0.08f).coerceIn(0.02f, 1f)
                dial.invalidate(); prefs.edit().putFloat("light_b", dial.value).apply(); applyLightBrightness()
            } else if (setVolZoom && uiLens?.front != true) {
                val k = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1.12f else 1f / 1.12f
                setDisplayZoom(uiZoom * k)
            } else if (event?.repeatCount == 0) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            panel != null -> closePanel()
            light -> exitLight()
            qrChip.visibility == View.VISIBLE -> { dismissQr() }
            trip -> setTrip(false)
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    // =====================================================================
    // Felület
    private fun glass(radius: Float, color: Int = Pal.GLASS, stroke: Int = 0x26FFFFFF) = GradientDrawable().apply {
        cornerRadius = dp(radius); setColor(color); if (stroke != 0) setStroke(dpi(1f), stroke)
    }

    private fun label(text: String, size: Float, color: Int = Pal.TXT, bold: Boolean = true) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color)
        typeface = if (bold) fonts.uiBold else fonts.ui
        includeFontPadding = false
    }

    private fun pill(text: String, activeP: Boolean, onClick: () -> Unit) = label(text, 13f, if (activeP) Pal.BG else Pal.TXT).apply {
        gravity = Gravity.CENTER
        setPadding(dpi(14f), dpi(8f), dpi(14f), dpi(8f))
        background = if (activeP) glass(40f, Pal.LIME, 0) else glass(40f, 0x14FFFFFF, 0x26FFFFFF)
        setOnClickListener { tap(this); onClick() }
    }

    private fun tap(v: View) { v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }

    private fun vibrate() {
        runCatching { getSystemService(VibratorManager::class.java).defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Pal.BG) }
        surface = SurfaceView(this)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) { gl.attach(h.surface, w, hh) }
            override fun surfaceDestroyed(h: SurfaceHolder) { gl.detach() }
        })
        root.addView(surface, FrameLayout.LayoutParams(-1, -1))

        touch = View(this)
        root.addView(touch, FrameLayout.LayoutParams(-1, -1))

        overlay = FrameLayout(this).apply { isClickable = false }
        gridView = GridView(this).apply { visibility = if (setGrid) View.VISIBLE else View.GONE }
        overlay.addView(gridView, FrameLayout.LayoutParams(-1, -1))
        stampView = object : View(this) {
            override fun onDraw(c: Canvas) {
                if (mode != Mode.PHOTO || trip || captureIntent) return
                val s = stampState
                if (s.text.isBlank() && !s.date) return
                Looks.drawStamp(c, width, height, s, fonts)
            }
        }
        overlay.addView(stampView, FrameLayout.LayoutParams(-1, -1))
        focusView = FocusView(this)
        overlay.addView(focusView, FrameLayout.LayoutParams(-1, -1))
        root.addView(overlay, FrameLayout.LayoutParams(1, 1))

        // ---- felső sáv
        topBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun topBtn(b: View) = topBar.addView(b, LinearLayout.LayoutParams(dpi(40f), dpi(40f)).apply { marginEnd = dpi(10f) })
        gearBtn = IconButton(this, "gear").apply { setOnClickListener { tap(this); openSettingsPanel() } }
        torchBtn = IconButton(this, "bolt").apply { setOnClickListener { tap(this); toggleTorch() } }
        hqBtn = IconButton(this, "hq").apply { setOnClickListener { tap(this); toggleHq() } }
        capBtn = IconButton(this, "Aa").apply { setOnClickListener { tap(this); openCaptionPanel() } }
        lampBtn = IconButton(this, "lamp").apply { setOnClickListener { tap(this); enterLight() } }
        topBtn(gearBtn); topBtn(torchBtn); topBtn(hqBtn); topBtn(capBtn); topBtn(lampBtn)
        topBar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        sceneChip = label("✦ " + Filter.SCENES[sceneIdx], 13f).apply {
            setPadding(dpi(12f), dpi(8f), dpi(12f), dpi(8f)); background = glass(40f, 0x59000000, 0x33FFFFFF)
            setOnClickListener { tap(this); setScene(sceneIdx + 1) }
        }
        topBar.addView(sceneChip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(10f) })
        tripOrb = TripOrb(this)
        val orbTap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { tripOrb.nudge(); showHint(if (trip) "Dupla koppintás: vissza normálba" else "Dupla koppintás: TRIP mód ✦"); return true }
            override fun onDoubleTap(e: MotionEvent): Boolean { tripOrb.twist(); vibrate(); setTrip(!trip); return true }
        })
        tripOrb.setOnTouchListener { _, e -> orbTap.onTouchEvent(e) }
        topBar.addView(tripOrb, LinearLayout.LayoutParams(dpi(42f), dpi(42f)))
        root.addView(topBar, FrameLayout.LayoutParams(-1, dpi(48f)))

        // ---- lencse-chipek + zoom-kijelző
        lensBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(dpi(4f), dpi(4f), dpi(4f), dpi(4f)); background = glass(40f, 0x59000000, 0x22FFFFFF)
        }
        root.addView(lensBar, FrameLayout.LayoutParams(-2, -2))
        zoomChip = label("", 14f).apply {
            setPadding(dpi(12f), dpi(6f), dpi(12f), dpi(6f)); background = glass(40f, 0x8C000000.toInt(), 0); visibility = View.GONE
        }
        root.addView(zoomChip, FrameLayout.LayoutParams(-2, -2))

        // ---- filterek
        filterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dpi(12f), 0, dpi(12f), 0); gravity = Gravity.CENTER_VERTICAL }
        filterScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(filterRow) }
        root.addView(filterScroll, FrameLayout.LayoutParams(-1, dpi(40f)))

        // ---- módok
        modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        root.addView(modeRow, FrameLayout.LayoutParams(-1, dpi(34f)))

        // ---- alsó vezérlők
        shutter = ShutterView(this).apply { setOnClickListener { onShutter() } }
        root.addView(shutter, FrameLayout.LayoutParams(dpi(76f), dpi(76f)))
        shutterHit = View(this)
        shutterSpring = Spring(0f, 520f, 0.55f, { gl.shutPress = it; gl.requestRender() })
        shutterHit.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { shutterSpring.animateTo(1f); true }
                MotionEvent.ACTION_UP -> { shutterSpring.animateTo(0f); onShutter(); true }
                MotionEvent.ACTION_CANCEL -> { shutterSpring.animateTo(0f); true }
                else -> true
            }
        }
        root.addView(shutterHit, FrameLayout.LayoutParams(dpi(100f), dpi(100f)))
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = glass(30f, 0x22FFFFFF, 0x55FFFFFF)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) { o.setOval(0, 0, v.width, v.height) } }
            setOnClickListener { tap(this); openGallery() }
        }
        root.addView(thumb, FrameLayout.LayoutParams(dpi(52f), dpi(52f)))
        bubble = BubbleView(this).apply {
            visibility = View.GONE
            setOnClickListener { tap(this); share(false) }
            setOnLongClickListener { vibrate(); share(true); true }
        }
        root.addView(bubble, FrameLayout.LayoutParams(dpi(44f), dpi(40f)))
        flipBtn = IconButton(this, "flip").apply { bg = 0x33FFFFFF; setOnClickListener { tap(this); flip() } }
        root.addView(flipBtn, FrameLayout.LayoutParams(dpi(52f), dpi(52f)))
        tripFilterChip = label("", 15f).apply {
            gravity = Gravity.CENTER; setPadding(dpi(16f), dpi(9f), dpi(16f), dpi(9f)); background = glass(40f, 0x8C000000.toInt(), 0x44FFFFFF)
            setOnClickListener { tap(this); stepFilter(1) }
        }
        root.addView(tripFilterChip, FrameLayout.LayoutParams(-2, -2))

        // ---- QR-buborék
        qrChip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(14f), dpi(6f), dpi(6f), dpi(6f)); background = glass(40f, 0xE6101018.toInt(), 0x55C6FF3D)
            visibility = View.GONE; elevation = dp(6f)
        }
        qrChip.addView(label("QR", 11f, Pal.LIME).apply { letterSpacing = 0.15f }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(8f) })
        qrTitle = label("", 14f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = dpi(170f) }
        qrChip.addView(qrTitle, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(10f) })
        qrAction = label("", 13f, Pal.BG).apply {
            setPadding(dpi(12f), dpi(7f), dpi(12f), dpi(7f)); background = glass(40f, Pal.LIME, 0)
            setOnClickListener { tap(this); shownQr?.let { h -> if (!qr.open(h)) showHint("Nincs app, ami ezt megnyitná.") else if (h.action == "Másolás") showHint("Kimásoltam") }; dismissQr() }
        }
        qrChip.addView(qrAction)
        qrChip.addView(label("✕", 15f, Pal.DIM).apply { setPadding(dpi(10f), dpi(6f), dpi(6f), dpi(6f)); setOnClickListener { dismissQr() } })
        root.addView(qrChip, FrameLayout.LayoutParams(-2, -2))

        hint = label("", 13.5f).apply {
            gravity = Gravity.CENTER; setPadding(dpi(14f), dpi(9f), dpi(14f), dpi(9f)); background = glass(40f, 0xB3000000.toInt(), 0); visibility = View.GONE
        }
        root.addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL))
        busyChip = label("", 11.5f, Pal.LIME).apply { setPadding(dpi(10f), dpi(5f), dpi(10f), dpi(5f)); background = glass(40f, 0x99000000.toInt(), 0); visibility = View.GONE }
        root.addView(busyChip, FrameLayout.LayoutParams(-2, -2))
        recChip = label("● 00:00", 14f, 0xFFFF2D55.toInt()).apply { setPadding(dpi(12f), dpi(6f), dpi(12f), dpi(6f)); background = glass(40f, 0x99000000.toInt(), 0); visibility = View.GONE }
        root.addView(recChip, FrameLayout.LayoutParams(-2, -2))

        flashView = View(this).apply { setBackgroundColor(Color.WHITE); alpha = 0f; isClickable = false }
        root.addView(flashView, FrameLayout.LayoutParams(-1, -1))

        buildLight()

        scrim = View(this).apply { setBackgroundColor(0x99000000.toInt()); visibility = View.GONE; setOnClickListener { closePanel() } }
        root.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        edge = EdgeGlowView(this)
        root.addView(edge, FrameLayout.LayoutParams(-1, -1))

        setupGestures()
        setContentView(root)
        rebuildLensBar(); rebuildModeRow(); rebuildFilterRow()
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) root.post { layoutAll() } }
        gl.onFirstFrame = { ui { updateHqUi() } }
    }

    private fun buildLight() {
        lightBox = FrameLayout(this).apply { visibility = View.GONE }
        holeHit = View(this).apply { setOnClickListener { toggleLightMode() } }
        lightBox.addView(holeHit, FrameLayout.LayoutParams(dpi(96f), dpi(96f)))
        dial = DialView(this, prefs.getFloat("light_b", 1f)) { v -> prefs.edit().putFloat("light_b", v).apply(); applyLightBrightness() }
        lightBox.addView(dial, FrameLayout.LayoutParams(dpi(210f), dpi(210f)))
        lightClose = IconButton(this, "close").apply { setOnClickListener { exitLight() } }
        lightBox.addView(lightClose, FrameLayout.LayoutParams(dpi(44f), dpi(44f)))
        lightLabel = label("", 11f).apply { letterSpacing = 0.12f; gravity = Gravity.CENTER }
        lightBox.addView(lightLabel, FrameLayout.LayoutParams(-1, -2))
        root.addView(lightBox, FrameLayout.LayoutParams(-1, -1))
    }

    private fun place(v: View, x: Float, y: Float, w: Int? = null, h: Int? = null) {
        val lp = v.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = x.roundToInt(); lp.topMargin = y.roundToInt()
        if (w != null) lp.width = w
        if (h != null) lp.height = h
        v.layoutParams = lp
    }

    private fun insets(): Rect {
        val ins = root.rootWindowInsets ?: return Rect()
        val i = ins.getInsets(WindowInsets.Type.displayCutout() or WindowInsets.Type.navigationBars())
        return Rect(i.left, i.top, i.right, i.bottom)
    }

    /** Elrendezés: teljes / trip / kompakt (kis ablak, felugró nézet). */
    private fun layoutAll() {
        val W = root.width.toFloat(); val H = root.height.toFloat()
        if (W <= 0 || H <= 0) return
        val ins = insets()
        val wDp = W / resources.displayMetrics.density; val hDp = H / resources.displayMetrics.density
        compact = hDp < 600 || wDp < 280
        val m = dp(10f)
        val top = ins.top + dp(6f)
        val bottom = H - ins.bottom - dp(8f)
        val aspect = if (mode == Mode.VIDEO && !trip) 9f / 16f else 3f / 4f
        var rect: RectF
        val showNormal = !trip && !compact
        topBar.visibility = if (compact) View.GONE else View.VISIBLE
        listOf(gearBtn, torchBtn, hqBtn, capBtn, lampBtn).forEach { it.visibility = if (trip) View.GONE else View.VISIBLE }
        sceneChip.visibility = if (trip) View.VISIBLE else View.GONE
        filterScroll.visibility = if (showNormal) View.VISIBLE else View.GONE
        modeRow.visibility = if (trip) View.GONE else View.VISIBLE
        lensBar.visibility = if (uiLens?.front == true) View.GONE else View.VISIBLE
        tripFilterChip.visibility = if (trip) View.VISIBLE else View.GONE
        shutter.visibility = if (trip) View.GONE else View.VISIBLE
        shutterHit.visibility = if (trip) View.VISIBLE else View.GONE

        if (compact) {
            // kis ablak: a kép kitölti az egészet, csak a lényeg marad rajta
            rect = RectF(0f, 0f, W, H)
            gl.radius = 0f
            val sh = dp(58f)
            place(shutter, W / 2f - sh / 2f, bottom - sh, sh.toInt(), sh.toInt())
            place(shutterHit, W / 2f - sh / 2f, bottom - sh, sh.toInt(), sh.toInt())
            place(modeRow, 0f, bottom - sh - dp(40f), W.toInt(), dpi(34f))
            place(thumb, m, bottom - dp(46f), dpi(42f), dpi(42f))
            place(flipBtn, W - m - dp(42f), bottom - dp(46f), dpi(42f), dpi(42f))
            place(bubble, m + dp(26f), bottom - dp(66f), dpi(36f), dpi(32f))
            lensBar.measure(0, 0)
            place(lensBar, W / 2f - lensBar.measuredWidth / 2f, top + dp(4f))
            place(tripFilterChip, m, top + dp(4f))
        } else if (trip) {
            val ww = W * 0.84f
            var wh = ww / aspect
            val maxH = H - top - dp(64f) - (H - bottom) - dp(190f)
            if (wh > maxH) wh = maxH
            val wwF = wh * aspect
            rect = RectF(W / 2f - wwF / 2f, top + dp(62f), W / 2f + wwF / 2f, top + dp(62f) + wh)
            place(topBar, m, top, (W - 2 * m).toInt(), dpi(48f))
            val r = dp(44f)
            val cy = bottom - dp(18f) - r
            gl.shutX = W / 2f; gl.shutY = cy; gl.shutR = r
            place(shutterHit, W / 2f - r * 1.15f, cy - r * 1.15f, (r * 2.3f).toInt(), (r * 2.3f).toInt())
            place(thumb, m + dp(18f), cy - dp(26f), dpi(52f), dpi(52f))
            place(bubble, m + dp(54f), cy - dp(52f), dpi(40f), dpi(36f))
            place(flipBtn, W - m - dp(18f) - dp(52f), cy - dp(26f), dpi(52f), dpi(52f))
            tripFilterChip.measure(0, 0)
            val chipY = (rect.bottom + (cy - r)) / 2f - tripFilterChip.measuredHeight / 2f
            place(tripFilterChip, W / 2f - tripFilterChip.measuredWidth / 2f, chipY)
            lensBar.measure(0, 0)
            place(lensBar, W / 2f - lensBar.measuredWidth / 2f, rect.bottom - lensBar.measuredHeight - dp(12f))
        } else {
            place(topBar, m, top, (W - 2 * m).toInt(), dpi(48f))
            val ctrlH = dp(84f)
            val ctrlTop = bottom - ctrlH
            place(modeRow, 0f, ctrlTop - dp(38f), W.toInt(), dpi(34f))
            place(filterScroll, 0f, ctrlTop - dp(38f) - dp(46f), W.toInt(), dpi(40f))
            val availTop = top + dp(52f)
            val availBot = ctrlTop - dp(38f) - dp(50f)
            var rw = W - 2 * dp(6f); var rh = rw / aspect
            if (rh > availBot - availTop) { rh = availBot - availTop; rw = rh * aspect }
            val rtop = availTop + max(0f, (availBot - availTop - rh) * 0.25f)
            rect = RectF(W / 2f - rw / 2f, rtop, W / 2f + rw / 2f, rtop + rh)
            gl.radius = dp(26f)
            val sh = dp(76f)
            place(shutter, W / 2f - sh / 2f, ctrlTop + (ctrlH - sh) / 2f, sh.toInt(), sh.toInt())
            place(thumb, dp(28f), ctrlTop + (ctrlH - dp(52f)) / 2f, dpi(52f), dpi(52f))
            place(bubble, dp(28f) + dp(40f), ctrlTop + (ctrlH - dp(52f)) / 2f - dp(22f), dpi(42f), dpi(38f))
            place(flipBtn, W - dp(28f) - dp(52f), ctrlTop + (ctrlH - dp(52f)) / 2f, dpi(52f), dpi(52f))
            lensBar.measure(0, 0)
            place(lensBar, W / 2f - lensBar.measuredWidth / 2f, rect.bottom - lensBar.measuredHeight - dp(14f))
        }
        if (!trip) gl.radius = if (compact) 0f else dp(26f)
        gl.rect = rect
        place(overlay, rect.left, rect.top, rect.width().toInt(), rect.height().toInt())
        zoomChip.measure(0, 0)
        place(zoomChip, W / 2f - zoomChip.measuredWidth / 2f, rect.top + rect.height() * 0.42f)
        qrChip.measure(0, 0)
        place(qrChip, W / 2f - min(qrChip.measuredWidth.toFloat(), W - 2 * m) / 2f, rect.top + dp(14f))
        place(hint, 0f, rect.top + rect.height() * 0.62f)
        (hint.layoutParams as FrameLayout.LayoutParams).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; leftMargin = 0 }
        place(busyChip, rect.right - dp(110f), rect.top + dp(12f))
        recChip.measure(0, 0)
        place(recChip, W / 2f - recChip.measuredWidth / 2f, rect.top + dp(12f))
        stampView.invalidate()
        if (light) layoutLight()
        gl.requestRender()
    }

    private fun layoutLight() {
        val W = root.width.toFloat(); val H = root.height.toFloat()
        val ins = insets()
        val hr = dp(46f)
        val hx = W / 2f; val hy = H - ins.bottom - dp(40f) - hr
        gl.holeX = hx; gl.holeY = hy; gl.holeR = hr
        place(holeHit, hx - hr, hy - hr, (hr * 2).toInt(), (hr * 2).toInt())
        val ds = dp(210f)
        place(dial, W / 2f - ds / 2f, H * 0.42f - ds / 2f, ds.toInt(), ds.toInt())
        place(lightClose, W - dp(60f), ins.top + dp(14f), dpi(44f), dpi(44f))
        place(lightLabel, 0f, hy - hr - dp(36f), W.toInt())
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { setDisplayZoom(uiZoom * d.scaleFactor); return true }
            override fun onScaleEnd(d: ScaleGestureDetector) { uiH.postDelayed({ updateZoomChip(false) }, 700) }
        })
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                val r = gl.rect
                if (r.contains(e.x, e.y)) focusAt(e.x - r.left, e.y - r.top)
                else if (trip) { setScene(sceneIdx + 1); vibrate() }
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val l = uiLens ?: return true
                if (gl.rect.contains(e.x, e.y) && !l.front) setDisplayZoom(if (uiZoom > (uw()?.base ?: 0.6f) * 1.05f && l === uw()) uw()!!.base else l.base)
                return true
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (scale.isInProgress || e1 == null) return false
                if (abs(vx) > abs(vy) * 1.5f && abs(vx) > dp(500f)) { stepFilter(if (vx < 0) 1 else -1); return true }
                return false
            }
        })
        touch.setOnTouchListener { _, e ->
            scale.onTouchEvent(e)
            if (!scale.isInProgress) gd.onTouchEvent(e)
            true
        }
    }

    private fun focusAt(x: Float, y: Float) {
        val r = gl.rect
        focusView.show(x, y)
        engine.focus(x / r.width(), y / r.height())
    }

    // ---------------------------------------------------------------- lencse-chipek
    private val lensChips = mutableListOf<Pair<TextView, Float>>()
    private fun rebuildLensBar() {
        lensBar.removeAllViews(); lensChips.clear()
        val uw = uw(); val tele = tele()
        val stops = mutableListOf<Float>()
        if (uw != null) { stops += uw.base; stops += 1f }
        if (tele != null) stops += tele.base
        for (z in stops) {
            val tv = label(Lens.fmtZoom(z).removeSuffix("×"), 13f).apply {
                gravity = Gravity.CENTER
                setOnClickListener { tap(this); goZoomStop(z) }
            }
            lensChips += tv to z
            lensBar.addView(tv, LinearLayout.LayoutParams(dpi(40f), dpi(40f)).apply { marginStart = dpi(2f); marginEnd = dpi(2f) })
        }
        highlightLens()
    }

    private fun goZoomStop(z: Float) {
        val uw = uw(); val tele = tele()
        val target = if (tele != null && z >= tele.base) tele else uw ?: return
        if (engine.isSick(target)) { showHint("A(z) ${target.label} most pihen egy kicsit (hiba után) – pár perc múlva újra elérhető."); return }
        if (target !== uiLens) pickLens(target, z) else setDisplayZoom(z)
        updateZoomChip(true); uiH.removeCallbacks(zoomHide); uiH.postDelayed(zoomHide, 800)
    }

    private fun highlightLens() {
        if (!::lensBar.isInitialized) return
        val l = uiLens
        lensBar.visibility = if (l?.front == true) View.GONE else View.VISIBLE
        val nearest = lensChips.minByOrNull { abs(ln(it.second) - ln(uiZoom)) }?.second
        for ((tv, z) in lensChips) {
            val target = if ((tele()?.base ?: 99f) <= z) tele() else uw()
            tv.alpha = if (target != null && engine.isSick(target)) 0.3f else 1f
            val on = l?.front != true && z == nearest
            tv.setTextColor(if (on) Pal.BG else Pal.TXT)
            tv.background = if (on) glass(40f, Pal.LIME, 0) else null
            tv.text = if (on && abs(uiZoom - z) > 0.05f) Lens.fmtZoom(uiZoom) else Lens.fmtZoom(z).removeSuffix("×")
            tv.textSize = if (on) 12.5f else 13f
        }
    }

    private fun updateZoomChip(show: Boolean) {
        if (!show) { zoomChip.animate().alpha(0f).setDuration(200).withEndAction { zoomChip.visibility = View.GONE }.start(); return }
        zoomChip.text = Lens.fmtZoom(uiZoom)
        zoomChip.visibility = View.VISIBLE; zoomChip.alpha = 1f
    }

    private fun flip() {
        val l = uiLens ?: return
        if (l.front) {
            val back = lenses.firstOrNull { it.key == prefs.getString("rear_lens", null) } ?: uw() ?: return
            pickLens(back, prefs.getFloat("rear_zoom", back.base))
        } else {
            prefs.edit().putString("rear_lens", l.key).putFloat("rear_zoom", uiZoom).apply()
            front()?.let { pickLens(it, 1f) }
        }
        layoutAll()
    }

    private fun toggleTorch() {
        engine.torch = !engine.torch
        engine.applyTorch()
        updateTorchUi()
    }

    private fun updateTorchUi() {
        val l = uiLens
        torchBtn.active = if (l?.front == true) setScreenFlash else engine.torch
    }

    private fun toggleHq() {
        val l = uiLens ?: return
        setHq = !setHq
        engine.hq = setHq
        val ext = l.bestExtension
        showHint(when {
            !setHq -> "Gyors mód: villámgyors exponálás"
            ext != null -> "Samsung feldolgozás BE (${Lens.extName(ext)}) – lassabb, de szebb"
            else -> "Minőségi zajszűrés BE (ezen a lencsén nincs Samsung extension)"
        })
        if (ext != null) { gl.freezeNow(); freezeZoom = uiZoom; switching = true; engine.rebuild() }
        updateHqUi()
    }

    private fun updateHqUi() { hqBtn.active = setHq }

    // ---------------------------------------------------------------- módok
    private fun rebuildModeRow() {
        modeRow.removeAllViews()
        for (m in Mode.values()) {
            val on = m == mode
            val tv = label(m.title, 13f, if (on) Pal.YELLOW else Pal.DIM).apply {
                gravity = Gravity.CENTER; letterSpacing = 0.12f
                setPadding(dpi(16f), dpi(8f), dpi(16f), dpi(8f))
                setOnClickListener { tap(this); selectMode(m) }
            }
            modeRow.addView(tv)
        }
    }

    private fun selectMode(m: Mode) {
        if (recording || m == mode) return
        mode = m
        prefs.edit().putString("mode", m.name).apply()
        rebuildModeRow()
        shutter.video = m == Mode.VIDEO
        engine.setVideo(m == Mode.VIDEO)
        if (m != Mode.QR) hideQrChip()
        updateQrSink()
        layoutAll()
        if (m == Mode.QR) showHint("Tartsd a kódot a képbe – magától olvas")
    }

    // ---------------------------------------------------------------- filterek
    private fun rebuildFilterRow() {
        filterRow.removeAllViews()
        val list = if (trip) Filter.TRIP else Filter.NORMAL
        for (f in list) {
            val on = f === filter
            val tv = label(f.title, 13f, if (on) Pal.BG else Pal.TXT).apply {
                gravity = Gravity.CENTER
                setPadding(dpi(12f), dpi(7f), dpi(14f), dpi(7f))
                background = if (on) glass(40f, Pal.TXT, 0) else glass(40f, 0x33000000, 0x22FFFFFF)
                val dot = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(f.dot); setSize(dpi(9f), dpi(9f)) }
                setCompoundDrawablesRelativeWithIntrinsicBounds(dot, null, null, null)
                compoundDrawablePadding = dpi(7f)
                setOnClickListener { tap(this); setFilter(f) }
            }
            filterRow.addView(tv, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(6f) })
        }
        tripFilterChip.text = "‹  ${filter.title}  ›"
    }

    private fun setFilter(f: Filter) {
        if (f.trip >= 0) { filterTrip = f; prefs.edit().putString("tfilter", f.id).apply() }
        else { filterNormal = f; prefs.edit().putString("filter", f.id).apply() }
        gl.filter = filter
        gl.requestRender()
        rebuildFilterRow()
        if (trip || compact) { layoutAll(); showHint(f.title) }
    }

    private fun stepFilter(d: Int) {
        val list = if (trip) Filter.TRIP else Filter.NORMAL
        val i = list.indexOf(filter)
        setFilter(list[((i + d) % list.size + list.size) % list.size])
        vibrate()
    }

    // ---------------------------------------------------------------- megosztás
    private fun share(toInstagram: Boolean) {
        val u = lastUri ?: run { showHint("Előbb készíts egy képet"); return }
        val i = Intent(Intent.ACTION_SEND).setType(if (lastIsVideo) "video/*" else "image/*")
            .putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (toInstagram) {
            try { startActivity(Intent(i).setPackage("com.instagram.android")); return } catch (e: Exception) { }
        }
        startActivity(Intent.createChooser(i, "Küldés"))
    }

    private fun setThumb(b: Bitmap?) {
        b ?: return
        thumb.setImageBitmap(b)
        thumb.popIn()
        if (!captureIntent) {
            if (bubble.visibility != View.VISIBLE) { bubble.visibility = View.VISIBLE; bubble.popIn() }
            bubble.announce()
        }
    }

    private fun openGallery() {
        try { startActivity(packageManager.getLaunchIntentForPackage("com.sec.android.gallery3d")!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (e: Exception) {
            try { startActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_GALLERY)) }
            catch (e2: Exception) { showHint("Nem találok galériát.") }
        }
    }

    private fun dismissQr() {
        shownQr?.let { dismissedQr = it.raw; dismissedAt = SystemClock.uptimeMillis() }
        hideQrChip()
    }

    // ---------------------------------------------------------------- jelzések
    private var hintSeq = 0
    private fun showHint(t: String, sticky: Boolean = false) {
        hint.text = t
        hint.visibility = View.VISIBLE
        hint.alpha = 0f
        hint.animate().alpha(1f).setDuration(150).start()
        val s = ++hintSeq
        if (!sticky) uiH.postDelayed({ if (s == hintSeq) hint.animate().alpha(0f).setDuration(300).withEndAction { hint.visibility = View.GONE }.start() }, 2600)
    }

    private fun updateBusy() {
        val n = pending.get()
        if (n > 0) { busyChip.text = if (n > 1) "✦ $n kép" else "✦ kész…"; busyChip.visibility = View.VISIBLE }
        else busyChip.visibility = View.GONE
    }

    private fun guardOn(): Boolean {
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return s.contains("$packageName/") && s.contains("Guard")
    }

    private fun updateGuardDot() { if (::gearBtn.isInitialized) gearBtn.tint = if (guardOn()) Pal.TXT else Pal.PINK }

    // ---------------------------------------------------------------- panelek
    private fun sheet(title: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dpi(20f), dpi(18f), dpi(20f), dpi(24f))
        background = GradientDrawable().apply {
            cornerRadii = floatArrayOf(dp(28f), dp(28f), dp(28f), dp(28f), 0f, 0f, 0f, 0f)
            setColor(0xF5101018.toInt()); setStroke(dpi(1f), 0x22FFFFFF)
        }
        isClickable = true
        addView(View(context).apply { background = glass(4f, 0x44FFFFFF, 0) }, LinearLayout.LayoutParams(dpi(36f), dpi(4f)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dpi(14f) })
        addView(label(title, 20f).apply { typeface = fonts.caption; letterSpacing = 0.02f }, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dpi(10f) })
    }

    private fun showPanel(content: LinearLayout) {
        closePanel(instant = true)
        val sv = ScrollView(this).apply { addView(content); isFillViewport = false; overScrollMode = View.OVER_SCROLL_NEVER }
        val wrap = FrameLayout(this).apply { addView(sv) }
        panel = wrap
        scrim.visibility = View.VISIBLE; scrim.alpha = 0f; scrim.animate().alpha(1f).setDuration(200).start()
        root.addView(wrap, root.indexOfChild(edge), FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { topMargin = dpi(60f) })
        wrap.translationY = dp(500f)
        wrap.animate().translationY(0f).setDuration(280).setInterpolator(DecelerateInterpolator(2f)).start()
    }

    private fun closePanel(instant: Boolean = false) {
        val p = panel ?: return
        panel = null
        currentFocus?.let { getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0) }
        if (instant) { root.removeView(p); scrim.visibility = View.GONE; return }
        scrim.animate().alpha(0f).setDuration(200).withEndAction { scrim.visibility = View.GONE }.start()
        p.animate().translationY(p.height.toFloat() + dp(40f)).setDuration(220).withEndAction { root.removeView(p) }.start()
    }

    private fun segmented(options: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dpi(4f), dpi(4f), dpi(4f), dpi(4f)); background = glass(40f, 0x14FFFFFF, 0x1AFFFFFF) }
        val views = mutableListOf<TextView>()
        fun paint(sel: Int) = views.forEachIndexed { i, v -> v.setTextColor(if (i == sel) Pal.BG else Pal.TXT); v.background = if (i == sel) glass(40f, Pal.LIME, 0) else null }
        options.forEachIndexed { i, o ->
            val v = label(o, 13f).apply { gravity = Gravity.CENTER; setPadding(0, dpi(9f), 0, dpi(9f)); setOnClickListener { tap(this); paint(i); onPick(i) } }
            views += v
            row.addView(v, LinearLayout.LayoutParams(0, -2, 1f))
        }
        paint(selected)
        return row
    }

    private fun toggleRow(title: String, sub: String, on: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dpi(10f), 0, dpi(10f)) }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(label(title, 15f))
        if (sub.isNotEmpty()) texts.addView(label(sub, 12f, Pal.DIM, bold = false).apply { setPadding(0, dpi(3f), 0, 0) })
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        val sw = SwitchView(this, on) { onChange(it) }
        row.addView(sw, LinearLayout.LayoutParams(dpi(50f), dpi(30f)))
        row.setOnClickListener { sw.toggle() }
        return row
    }

    private fun section(p: LinearLayout, t: String) =
        p.addView(label(t, 11f, Pal.DIM).apply { letterSpacing = 0.2f }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(14f); bottomMargin = dpi(4f) })

    private fun openCaptionPanel() {
        val p = sheet("Felirat")
        val et = EditText(this).apply {
            setText(stampState.text); hint = "Írj valamit a képre…"; setHintTextColor(Pal.DIM); setTextColor(Pal.TXT)
            typeface = fonts.uiBold; textSize = 17f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 3
            background = glass(18f, 0x14FFFFFF, 0x26FFFFFF)
            setPadding(dpi(16f), dpi(14f), dpi(16f), dpi(14f))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { stampState = stampState.copy(text = s?.toString().orEmpty()); stampView.invalidate() }
            })
        }
        p.addView(et, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dpi(6f) })
        section(p, "STÍLUS")
        p.addView(segmented(listOf("Neon", "Tiszta", "Címke"), stampState.style) { stampState = stampState.copy(style = it); stampView.invalidate() })
        section(p, "HELY")
        p.addView(segmented(listOf("Fent", "Közép", "Lent"), stampState.pos) { stampState = stampState.copy(pos = it); stampView.invalidate() })
        p.addView(toggleRow("Dátumbélyeg", "Narancs, retró filmes dátum a sarokban", stampState.date) { stampState = stampState.copy(date = it); stampView.invalidate() })
        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        btns.addView(pill("Törlés", false) { et.setText(""); stampState = stampState.copy(text = "", date = false); saveStamp(); closePanel() })
        btns.addView(pill("Kész", true) { saveStamp(); closePanel() }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dpi(8f) })
        p.addView(btns, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(10f) })
        showPanel(p)
    }

    private fun saveStamp() {
        val s = stampState
        prefs.edit().putString("cap_text", s.text).putInt("cap_style", s.style).putInt("cap_pos", s.pos).putBoolean("cap_date", s.date).apply()
        capBtn.active = s.text.isNotBlank() || s.date
    }

    private fun openSettingsPanel() {
        val p = sheet("Beállítások")
        section(p, "KÉP")
        val l = uiLens
        p.addView(toggleRow("Samsung-féle feldolgozás", "A gyári kamera Auto/HDR/Éjszakai feldolgozása (Camera Extensions), ahol a lencse engedi" +
            (l?.bestExtension?.let { " · itt: ${Lens.extName(it)}" } ?: " · ezen a lencsén: csak minőségi zajszűrés") +
            ". Kikapcsolva villámgyors az exponálás.", setHq) { if (it != setHq) toggleHq() })
        p.addView(toggleRow("Rács", "Harmadolós segédvonalak", setGrid) { setGrid = it; gridView.visibility = if (it) View.VISIBLE else View.GONE })
        p.addView(toggleRow("Szelfi-vaku", "Max fényerő + világító keret a szelfi kamerán", setScreenFlash) { setScreenFlash = it; updateTorchUi() })
        section(p, "VEZÉRLÉS")
        p.addView(toggleRow("Hangerő gombok = zoom", "Kikapcsolva: exponálás", setVolZoom) { setVolZoom = it })
        p.addView(toggleRow("Automatikus QR", "Fotó módban is figyel; ha lát egy kódot, felajánlja", setAutoQr) { setAutoQr = it; updateQrSink() })
        p.addView(toggleRow("Rázós lámpa (óvatosan!)", "Alapból KI: a laza kamera-csatlakozó miatt az erős rázás kockázatos. A lámpa a felső sáv ☀ gombjáról is indul.", setShake) {
            setShake = it
            sensors.unregisterListener(this)
            if (it) sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { s -> sensors.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME) }
        })
        p.addView(toggleRow("RGB-csík exponáláskor", "Pár pixeles szivárvány a kijelző szélén", setRgb) { setRgb = it; if (it) edge.sweep() })
        section(p, "IKON")
        val iconRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val curIcon = prefs.getString("icon", ".IconFractal")
        for ((alias, name) in ICONS) {
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dpi(10f), dpi(8f), dpi(10f), dpi(8f)) }
            val res = when (alias) { ".IconHolo" -> R.mipmap.ic_holo; ".IconTrip" -> R.mipmap.ic_trip; else -> R.mipmap.ic_launcher }
            val iv = ImageView(this).apply { setImageResource(res) }
            col.addView(iv, LinearLayout.LayoutParams(dpi(64f), dpi(64f)))
            col.addView(label(name, 12f, if (alias == curIcon) Pal.LIME else Pal.DIM).apply { setPadding(0, dpi(6f), 0, 0) })
            col.background = if (alias == curIcon) glass(18f, 0x14C6FF3D, 0x66C6FF3D) else null
            col.setOnClickListener { tap(col); setIcon(alias); closePanel() }
            iconRow.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        }
        p.addView(iconRow, LinearLayout.LayoutParams(-1, -2))
        val g = guardOn()
        val guardRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dpi(14f), dpi(12f), dpi(14f), dpi(12f))
            background = glass(18f, if (g) 0x14C6FF3D else 0x1AFF3D9A, if (g) 0x55C6FF3D else 0x66FF3D9A)
            setOnClickListener { runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } }
        }
        guardRow.addView(label(if (g) "Lencse-őr: aktív" else "Lencse-őr: kikapcsolva", 14.5f, if (g) Pal.LIME else Pal.PINK))
        guardRow.addView(label("Instagram kameraváltó letakarása, kiléptetés a hibás kameráról, BudapestGO-widget „Scan” → villámgyors Lencse-szkenner.", 12f, Pal.DIM, bold = false).apply { setPadding(0, dpi(4f), 0, 0) })
        p.addView(guardRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(14f) })
        p.addView(label("Lencse 3.0 · a te Fold 5-ödre hangolva · rázd meg a lámpához ✦", 11f, Pal.DIM, bold = false).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(14f) })
        showPanel(p)
    }

    private fun setIcon(alias: String) {
        prefs.edit().putString("icon", alias).apply()
        for ((a, _) in ICONS) {
            packageManager.setComponentEnabledSetting(ComponentName(this, packageName + a),
                if (a == alias) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP)
        }
        showHint("Ikon átállítva – a kezdőképernyő pár másodperc múlva frissül")
    }
}
