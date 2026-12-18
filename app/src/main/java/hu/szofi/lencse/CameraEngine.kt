package hu.szofi.lencse

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.ExtensionSessionConfiguration
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import kotlin.math.abs

/**
 * Kamera-motor. Egyetlen saját szálon fut, és egyetlen „kívánt állapotot” követ:
 * ha váltás közben újabb lencsét kérsz, nem sorban áll, hanem a legutolsó kérés nyer (nincs dupla nyomkodás).
 * A UI csak a kívánt lencsét mutatja; ha a megnyitás nem sikerül, a [Listener] visszaszól, és a gomb visszaáll.
 */
class CameraEngine(private val cm: CameraManager, private val listener: Listener) {

    interface Listener {
        fun onLensLive(lens: Lens, previewSize: Size, gpuCrop: Boolean)
        fun onLensFailed(lens: Lens, why: String)
        /** A kamera-rendszer pihenteti magát (túl sok hiba); ennyi ms múlva próbálja újra magától. */
        fun onCooldown(ms: Long) {}
        fun onJpeg(bytes: ByteArray, shot: Shot)
        fun onShutterFired(shot: Shot)
    }

    /** Egy elkészülő kép adatai, amit a mentő ág megkap. */
    data class Shot(
        val lensKey: String, val front: Boolean, val crop: Float, val gpuCrop: Boolean,
        val jpegOrientation: Int, val time: Long, val tag: Any?,
    )

    private val thread = HandlerThread("lencse-cam").apply { start() }
    val handler = Handler(thread.looper)
    private val exec = Executor { handler.post(it) }

    @Volatile var lenses: List<Lens> = emptyList(); private set
    @Volatile var current: Lens? = null; private set
    @Volatile private var wanted: Lens? = null
    @Volatile private var wantedCrop = 1f
    @Volatile var crop = 1f; private set
    @Volatile var hq = false
    @Volatile var torch = false
    @Volatile var video = false
    @Volatile var running = false; private set
    /** Takarékos mód melegben: az előnézet max 24 fps (a fotó minősége nem változik). */
    @Volatile var eco = false
        set(v) { if (field != v) { field = v; handler.post { repeat() } } }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var extSession: CameraExtensionSession? = null
    private var extType: Int? = null
    private var jpegReader: ImageReader? = null
    private var previewTex: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var previewSize = Size(1920, 1440)
    private var busy = false
    private var gen = 0
    private var focusPt: PointF? = null
    private var focusUntil = 0L
    private var borrowedTorchId: String? = null
    private val shots = ConcurrentLinkedQueue<Shot>()

    // ---- önjavítás: nem kalapáljuk a kamerát, ha baj van
    /** Lencse → eddig az időpontig „beteg” (nem próbáljuk, másikat választunk). */
    val sick = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val failTimes = ArrayDeque<Long>()
    @Volatile var coolUntil = 0L; private set
    private var coolLevel = 0
    private var retryPosted = false
    fun isSick(l: Lens) = (sick[l.key] ?: 0L) > SystemClock.uptimeMillis()

    private val avail = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(id: String) {
            // ha egy kamera „visszajött” (pl. a kamera-szolgáltatás újraindult), újra próbálkozunk – egyszer
            if (!running || device != null || busy) return
            val w = wanted ?: return
            if (w.id != id) return
            sick.remove(w.key)
            handler.postDelayed({ if (running && device == null && !busy) { coolUntil = 0L; pump() } }, 600)
        }
    }
    init { runCatching { cm.registerAvailabilityCallback(avail, handler) } }

    fun discover(): List<Lens> { lenses = Lens.discover(cm); return lenses }

    fun setPreview(st: SurfaceTexture) = handler.post {
        previewTex = st
        if (running && wanted != null && device == null && !busy) pump()
    }

    // ------------------------------------------------------------------ váltás
    fun start(lens: Lens, crop: Float = 1f) = handler.post {
        running = true
        wanted = lens; wantedCrop = crop
        pump()
    }

    /** Lencse kérése. Ha éppen nyit/vált, csak eltárolja – a végén a legfrissebb kérés fut le. */
    fun request(lens: Lens, crop: Float = 1f) = handler.post {
        wanted = lens; wantedCrop = crop
        if (current === lens && device != null && !busy) {
            setCropNow(crop); return@post
        }
        pump()
    }

    /** Munkamenet újraépítése ugyanazzal a lencsével (pl. HQ ki/be). */
    fun rebuild() = handler.post {
        val l = current ?: wanted ?: return@post
        wanted = l; wantedCrop = crop
        closeDevice(); pump()
    }

    fun stop() = handler.post {
        running = false
        gen++
        closeDevice()
        busy = false
    }

    private fun pump() {
        if (!running || busy) return
        val l = wanted ?: return
        if (previewTex == null) return
        val now = SystemClock.uptimeMillis()
        if (now < coolUntil) {
            if (!retryPosted) { retryPosted = true; handler.postAtTime({ retryPosted = false; pump() }, coolUntil + 50) }
            return
        }
        if (current === l && device != null) { setCropNow(wantedCrop); return }
        busy = true
        val g = ++gen
        closeDevice()
        open(l, g)
    }

    @SuppressLint("MissingPermission")
    private fun open(l: Lens, g: Int, attempt: Int = 0) {
        try {
            cm.openCamera(l.id, exec, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (g != gen || !running) { d.close(); return }
                    device = d
                    current = l
                    crop = wantedCrop.coerceIn(1f, l.maxCrop)
                    configure(l, d, g)
                }
                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    val wasOurs = device === d
                    if (wasOurs) { device = null; current = null; session = null; extSession = null }
                    if (g == gen) busy = false
                    // pl. a kamera-szolgáltatás újraindult: kicsit várunk, aztán egyszer újra próbáljuk
                    if (wasOurs && running) { wanted = wanted ?: l; handler.postDelayed({ if (running && device == null) pump() }, 1500) }
                }
                override fun onError(d: CameraDevice, error: Int) {
                    d.close(); if (device === d) device = null
                    Log.e(TAG, "kamera hiba ${l.label}: $error (próba $attempt)")
                    if (g != gen) return
                    if (attempt < 2 && (error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE || error == ERROR_CAMERA_DEVICE)) {
                        handler.postDelayed({ if (g == gen) open(l, g, attempt + 1) }, 160L * (attempt + 1))
                    } else fail(l, "hiba $error")
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "openCamera", e)
            if (attempt < 2) handler.postDelayed({ if (g == gen) open(l, g, attempt + 1) }, 200)
            else fail(l, e.message ?: "nem nyílt meg")
        }
    }

    private fun fail(l: Lens, why: String) {
        busy = false
        current = null
        val now = SystemClock.uptimeMillis()
        sick[l.key] = now + 90_000L                 // ezt a lencsét 1,5 percig hagyjuk pihenni
        failTimes.addLast(now)
        while (failTimes.isNotEmpty() && now - failTimes.first() > 60_000L) failTimes.removeFirst()
        if (failTimes.size >= 3) {
            // túl sok hiba egy percen belül → egyre hosszabb szünet (20 s, 40 s, 80 s, max 2 perc), nem pörgetjük a HAL-t
            coolLevel = (coolLevel + 1).coerceAtMost(3)
            val ms = (20_000L shl (coolLevel - 1)).coerceAtMost(120_000L)
            coolUntil = now + ms
            failTimes.clear()
            Log.w(TAG, "kamera-hibák sorozata → $ms ms szünet")
            listener.onCooldown(ms)
        }
        if (wanted === l) wanted = null
        listener.onLensFailed(l, why)
    }

    private fun done(l: Lens, g: Int) {
        if (g != gen) return
        busy = false
        sick.remove(l.key); coolLevel = 0
        listener.onLensLive(l, previewSize, gpuCrop(l))
        // ha közben másik lencsét kértek, most jön az
        if (wanted !== l) pump() else if (abs(wantedCrop - crop) > 0.001f) setCropNow(wantedCrop)
    }

    fun gpuCrop(l: Lens? = current): Boolean {
        l ?: return false
        if (extSession != null) {
            val keys = runCatching { cm.getCameraExtensionCharacteristics(l.id).getAvailableCaptureRequestKeys(extType!!) }.getOrNull()
            return keys?.contains(CaptureRequest.CONTROL_ZOOM_RATIO) != true
        }
        return !l.hwZoom
    }

    // ------------------------------------------------------------------ munkamenet
    private fun pick(sizes: Collection<Size>?, ratio: Float, maxArea: Int): Size {
        val all = sizes?.toList().orEmpty()
        if (all.isEmpty()) return Size(1440, 1080)
        val good = all.filter { abs(it.width.toFloat() / it.height - ratio) < 0.02f && it.width * it.height <= maxArea }
        return good.maxByOrNull { it.width * it.height }
            ?: all.filter { it.width * it.height <= maxArea }.maxByOrNull { it.width * it.height }
            ?: all.minBy { it.width * it.height }
    }

    private fun configure(l: Lens, d: CameraDevice, g: Int) {
        val st = previewTex ?: run { busy = false; return }
        val ext = if (hq && !video) l.bestExtension else null
        if (ext != null && tryExtension(l, d, g, st, ext)) return
        val map = l.map()
        previewSize = pick(map.getOutputSizes(SurfaceTexture::class.java)?.toList(), 4f / 3f, 1440 * 1080)
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        val ps = Surface(st); previewSurface = ps
        val js = pick(map.getOutputSizes(ImageFormat.JPEG)?.toList(), 4f / 3f, Int.MAX_VALUE)
        val jr = ImageReader.newInstance(js.width, js.height, ImageFormat.JPEG, 5)
        jr.setOnImageAvailableListener({ r -> drainJpeg(r) }, handler)
        jpegReader = jr
        // stream use case: a HAL tudja, mi az előnézet és mi a fotó → könnyebb (kevésbé melegítő) feldolgozási útvonalat választhat
        val useCases = l.chars.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES) ?: l.logical.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES)
        val outs = listOf(ps to CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW.toLong(), jr.surface to CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_STILL_CAPTURE.toLong()).map { (sf, uc) ->
            OutputConfiguration(sf).apply {
                l.physical?.let { setPhysicalCameraId(it) }
                if (useCases?.contains(uc) == true) runCatching { setStreamUseCase(uc) }
            }
        }
        try {
            d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, exec,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (g != gen || device !== d) { s.close(); return }
                        session = s
                        repeat()
                        Log.i(TAG, "élő: ${l.label} előnézet $previewSize jpeg $js")
                        done(l, g)
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        Log.e(TAG, "munkamenet hiba: ${l.label}")
                        if (g == gen) { closeDevice(); fail(l, "munkamenet") }
                    }
                }))
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession", e)
            if (g == gen) { closeDevice(); fail(l, e.message ?: "munkamenet") }
        }
    }

    /** Samsung gyári feldolgozás (Camera Extensions). Ha nem jön össze, sima munkamenettel folytatjuk. */
    private fun tryExtension(l: Lens, d: CameraDevice, g: Int, st: SurfaceTexture, ext: Int): Boolean {
        return try {
            val xc = cm.getCameraExtensionCharacteristics(l.id)
            previewSize = pick(xc.getExtensionSupportedSizes(ext, SurfaceTexture::class.java), 4f / 3f, 1920 * 1440)
            val js = pick(xc.getExtensionSupportedSizes(ext, ImageFormat.JPEG), 4f / 3f, Int.MAX_VALUE)
            st.setDefaultBufferSize(previewSize.width, previewSize.height)
            val ps = Surface(st); previewSurface = ps
            val jr = ImageReader.newInstance(js.width, js.height, ImageFormat.JPEG, 3)
            jr.setOnImageAvailableListener({ r -> drainJpeg(r) }, handler)
            jpegReader = jr
            val cfg = ExtensionSessionConfiguration(ext, listOf(OutputConfiguration(ps), OutputConfiguration(jr.surface)), exec,
                object : CameraExtensionSession.StateCallback() {
                    override fun onConfigured(s: CameraExtensionSession) {
                        if (g != gen || device !== d) { s.close(); return }
                        extSession = s; extType = ext
                        repeat()
                        Log.i(TAG, "élő (Samsung ${Lens.extName(ext)}): ${l.label} $previewSize jpeg $js")
                        done(l, g)
                    }
                    override fun onConfigureFailed(s: CameraExtensionSession) {
                        Log.e(TAG, "extension munkamenet hiba → sima mód")
                        if (g != gen) return
                        runCatching { jpegReader?.close() }; jpegReader = null
                        runCatching { previewSurface?.release() }; previewSurface = null
                        hq = false
                        configure(l, d, g)
                    }
                })
            d.createExtensionSession(cfg)
            true
        } catch (e: Exception) {
            Log.e(TAG, "extension", e); false
        }
    }

    private fun closeDevice() {
        runCatching { session?.close() }; session = null
        runCatching { extSession?.close() }; extSession = null; extType = null
        runCatching { device?.close() }; device = null
        runCatching { jpegReader?.close() }; jpegReader = null
        runCatching { previewSurface?.release() }; previewSurface = null
        current = null
        shots.clear()
        releaseBorrowedTorch()
    }

    private fun newBuilder(d: CameraDevice, template: Int): CaptureRequest.Builder {
        val p = current?.physical
        return if (p != null) d.createCaptureRequest(template, setOf(p)) else d.createCaptureRequest(template)
    }

    private fun repeat() {
        val d = device ?: return
        val ps = previewSurface ?: return
        try {
            val b = newBuilder(d, if (video) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ps)
            apply3A(b, still = false)
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, if (video) android.util.Range(30, 30) else if (eco) android.util.Range(15, 24) else android.util.Range(15, 30))
            session?.setRepeatingRequest(b.build(), null, handler)
            extSession?.setRepeatingRequest(b.build(), exec, object : CameraExtensionSession.ExtensionCaptureCallback() {})
        } catch (e: Exception) { Log.e(TAG, "repeat", e) }
        updateBorrowedTorch()
    }

    private fun <T> setKey(b: CaptureRequest.Builder, l: Lens, k: CaptureRequest.Key<T>, v: T) {
        val p = l.physical
        if (p != null && l.physKeys.contains(k)) b.setPhysicalCameraKey(k, v, p) else b.set(k, v)
    }

    private fun apply3A(b: CaptureRequest.Builder, still: Boolean) {
        val l = current ?: return
        val ext = extSession != null
        if (!ext) {
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        }
        val af = l.afModes
        val focusing = focusPt != null && SystemClock.uptimeMillis() < focusUntil
        val cont = if (video) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        when {
            focusing && af.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) -> b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            af.contains(cont) -> b.set(CaptureRequest.CONTROL_AF_MODE, cont)
            af.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) -> b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
        }
        if (l.flash && !ext) b.set(CaptureRequest.FLASH_MODE, if (torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
        if (!ext) {
            val ois = l.chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
            if (ois.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON))
                setKey(b, l, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
            if (!still) {
                // előnézetnél nincs szükség a nehéz feldolgozásra: gyors zajszűrés/élesítés, elektronikus stabilizálás ki (az OIS marad)
                setKey(b, l, CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
                setKey(b, l, CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
                if (!video) b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF)
            }
            if (still && hq) {
                setKey(b, l, CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                setKey(b, l, CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            }
        }
        val fp = focusPt
        if (focusing && fp != null && !ext) region(l, fp)?.let { (r, phys) ->
            val arr = arrayOf(r)
            if (phys) {
                b.setPhysicalCameraKey(CaptureRequest.CONTROL_AF_REGIONS, arr, l.physical!!)
                if (l.physKeys.contains(CaptureRequest.CONTROL_AE_REGIONS)) b.setPhysicalCameraKey(CaptureRequest.CONTROL_AE_REGIONS, arr, l.physical)
            } else {
                b.set(CaptureRequest.CONTROL_AF_REGIONS, arr); b.set(CaptureRequest.CONTROL_AE_REGIONS, arr)
            }
        }
        // zoom: a HAL vág, ha tud; különben a GPU (lásd gpuCrop)
        if (!gpuCrop(l) && crop > 1.001f) {
            if (ext) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, crop)
            else {
                val a = l.chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                if (a != null) {
                    val w = (a.width() / crop).toInt(); val h = (a.height() / crop).toInt()
                    val rect = Rect(a.centerX() - w / 2, a.centerY() - h / 2, a.centerX() + w / 2, a.centerY() + h / 2)
                    if (l.physical == null) b.set(CaptureRequest.SCALER_CROP_REGION, rect)
                    else b.setPhysicalCameraKey(CaptureRequest.SCALER_CROP_REGION, rect, l.physical)
                }
            }
        }
    }

    private fun region(l: Lens, p: PointF): Pair<MeteringRectangle, Boolean>? {
        val usePhys = l.physical != null && l.physKeys.contains(CaptureRequest.CONTROL_AF_REGIONS)
        val arr = (if (usePhys || l.physical == null) l.chars else l.logical)
            .get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val zf = if (!gpuCrop(l)) crop else 1f
        var nx = 0.5f + (p.x - 0.5f) / zf; var ny = 0.5f + (p.y - 0.5f) / zf
        // kijelző (álló) → szenzor koordináták
        val so = l.sensorOrientation
        val (sx, sy) = when (so) {
            90 -> ny to 1f - nx
            270 -> 1f - ny to nx
            180 -> 1f - nx to 1f - ny
            else -> nx to ny
        }
        nx = if (l.front && so == 270) 1f - sx else sx; ny = sy
        val half = (arr.width() * 0.07f).toInt()
        val cx = (arr.left + nx * arr.width()).toInt(); val cy = (arr.top + ny * arr.height()).toInt()
        val r = Rect(cx - half, cy - half, cx + half, cy + half)
        r.intersect(arr)
        return MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX - 1) to usePhys
    }

    // ------------------------------------------------------------------ vezérlés
    private fun setCropNow(c: Float) {
        val l = current ?: return
        crop = c.coerceIn(1f, l.maxCrop)
        if (!gpuCrop(l)) repeat()
    }

    fun setCrop(c: Float) = handler.post { wantedCrop = c; if (!busy && current === wanted) setCropNow(c) }

    fun focus(nx: Float, ny: Float) = handler.post {
        focusPt = PointF(nx, ny); focusUntil = SystemClock.uptimeMillis() + 3500
        repeat()
        handler.postDelayed({ if (SystemClock.uptimeMillis() >= focusUntil) { focusPt = null; repeat() } }, 3600)
    }

    fun applyTorch() = handler.post { repeat() }
    fun setVideo(v: Boolean) = handler.post { if (video != v) { video = v; repeat() } }

    /** A 0.6× lencsének nincs saját vakuja – ilyenkor a hátsó LED-et kölcsönvesszük (ha az a kamera nincs nyitva). */
    private fun updateBorrowedTorch() {
        val l = current ?: return
        if (l.flash || l.front) { releaseBorrowedTorch(); return }
        if (torch) {
            if (borrowedTorchId == null) {
                val id = lenses.firstOrNull { !it.front && it.flash }?.id
                    ?: runCatching { cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } }.getOrNull()
                if (id != null && runCatching { cm.setTorchMode(id, true) }.isSuccess) borrowedTorchId = id
            }
        } else releaseBorrowedTorch()
    }

    private fun releaseBorrowedTorch() {
        borrowedTorchId?.let { runCatching { cm.setTorchMode(it, false) } }
        borrowedTorchId = null
    }

    // ------------------------------------------------------------------ fotó
    /** Azonnal elsüt egy képet, nincs fókusz/expozíció-várakozás → amilyen gyorsan nyomkodod, olyan gyorsan fotóz. */
    fun capture(deviceDeg: Int, tag: Any?) = handler.post {
        val d = device ?: return@post
        val l = current ?: return@post
        val jr = jpegReader ?: return@post
        val so = l.sensorOrientation
        val deg = if (l.front) (so - deviceDeg + 360) % 360 else (so + deviceDeg) % 360
        val shot = Shot(l.key, l.front, crop, gpuCrop(l), deg, System.currentTimeMillis(), tag)
        try {
            val b = newBuilder(d, CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(jr.surface)
            apply3A(b, still = true)
            b.set(CaptureRequest.JPEG_ORIENTATION, deg)
            b.set(CaptureRequest.JPEG_QUALITY, 96.toByte())
            if (extSession == null) b.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
            shots.add(shot)
            session?.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, ts: Long, fn: Long) { listener.onShutterFired(shot) }
                override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) { shots.remove(shot) }
            }, handler)
            extSession?.capture(b.build(), exec, object : CameraExtensionSession.ExtensionCaptureCallback() {
                override fun onCaptureStarted(s: CameraExtensionSession, r: CaptureRequest, ts: Long) { listener.onShutterFired(shot) }
                override fun onCaptureFailed(s: CameraExtensionSession, r: CaptureRequest) { shots.remove(shot) }
            })
        } catch (e: Exception) {
            shots.remove(shot)
            Log.e(TAG, "capture", e)
        }
    }

    private fun drainJpeg(r: ImageReader) {
        while (true) {
            val img = try { r.acquireNextImage() } catch (e: Exception) { null } ?: return
            val bytes = try {
                val buf = img.planes[0].buffer
                ByteArray(buf.remaining()).also { buf.get(it) }
            } finally { img.close() }
            val shot = shots.poll() ?: Shot(current?.key ?: "", current?.front == true, crop, gpuCrop(), 0, System.currentTimeMillis(), null)
            listener.onJpeg(bytes, shot)
        }
    }

    val isHqActive get() = extSession != null
    val hqName get() = Lens.extName(extType)

    fun quit() { runCatching { cm.unregisterAvailabilityCallback(avail) }; handler.post { closeDevice() }; thread.quitSafely() }

    /** Kézi újrapróbálás (pl. visszatérés az appba): a szünetet és a beteg-listát töröljük. */
    fun resetHealth() = handler.post { coolUntil = 0L; coolLevel = 0; failTimes.clear(); sick.clear() }

    companion object { const val TAG = "Lencse" }
}
