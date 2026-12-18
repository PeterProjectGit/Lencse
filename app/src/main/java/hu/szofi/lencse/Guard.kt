package hu.szofi.lencse

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * Lencse-őr – most már takarékosan:
 *  - Alapból CSAK ablakváltásra és kattintásra ébred (régen minden app minden képernyőváltozására,
 *    görgetésnél másodpercenként tucatszor – ez is melegítette a telefont).
 *  - A tartalomfigyelést csak akkor kapcsolja be, amikor az Instagram van elöl (a kameraváltó letakarásához).
 *  - BudapestGO-widget „Scan” gomb → azonnal a Lencse villámgyors szkennere.
 *  - Ha egy app a hibás 0-s kamerát nyitja: kiléptetés; BudapestGO-nál szkenner, gyári Kameránál a Lencse.
 */
class Guard : AccessibilityService() {

    companion object {
        const val TAG = "LencseGuard"
        const val IG = "com.instagram.android"
        const val BKK = "hu.webvalto.bkkfutar"
        const val SAMSUNG_CAM = "com.sec.android.app.camera"
        private val IGNORE_FG = setOf("com.android.systemui", "com.samsung.android.honeyboard", "android")
        private val FLIP_DESC = Regex("(switch|flip).*(back|rear|camera)|hátsó kamer|kamera váltás|kamera.*fordít", RegexOption.IGNORE_CASE)
        private val SCAN_TXT = Regex("scan|beolvas|szkenn|qr", RegexOption.IGNORE_CASE)
        private const val BASE_EVENTS = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_VIEW_CLICKED
    }

    private val h = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var cm: CameraManager
    private val shields = mutableListOf<View>()
    private var fg: String = ""
    private var lastAct = 0L
    private var lastScanLaunch = 0L
    private var scanQueued = false
    private var lastToast = 0L
    private var watchingContent = false

    private val camCb = object : CameraManager.AvailabilityCallback() {
        override fun onCameraUnavailable(cameraId: String) {
            if (cameraId != "0") return
            if (MainActivity.active || SystemClock.uptimeMillis() - MainActivity.lastOpen < 4000) return
            val pkg = fg
            if (pkg.isEmpty() || pkg == packageName || pkg in IGNORE_FG) return
            val now = SystemClock.uptimeMillis()
            if (now - lastAct < 4000) return
            lastAct = now
            Log.i(TAG, "$pkg a hibás 0-s kamerát nyitotta → kiléptetem")
            performGlobalAction(GLOBAL_ACTION_BACK)
            when (pkg) {
                BKK -> h.postDelayed({ openScanner("kamera-0") }, 120)
                SAMSUNG_CAM -> h.postDelayed({ openLencse("PHOTO") }, 150)
                else -> toast("A hátsó fő kamera hibás — kiléptettelek, hogy ne fagyjon le a kamera. Használd a Lencsét.")
            }
        }
    }

    override fun onServiceConnected() {
        wm = getSystemService(WindowManager::class.java)
        cm = getSystemService(CameraManager::class.java)
        cm.registerAvailabilityCallback(camCb, h)
        setWatchContent(false)
        Log.i(TAG, "Lencse-őr aktív (takarékos mód)")
    }

    override fun onDestroy() {
        runCatching { cm.unregisterAvailabilityCallback(camCb) }
        clearShields()
        super.onDestroy()
    }

    override fun onInterrupt() {}

    /** Tartalomváltozás-figyelés csak Instagramnál. */
    private fun setWatchContent(on: Boolean) {
        val si = serviceInfo ?: return
        if (on == watchingContent && si.eventTypes != 0) return
        watchingContent = on
        si.eventTypes = BASE_EVENTS or (if (on) AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED else 0)
        si.notificationTimeout = if (on) 150 else 60
        si.flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or (if (on) AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS else 0)
        serviceInfo = si
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        val pkg = e.packageName?.toString() ?: return
        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> { onClick(e, pkg); return }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (pkg == packageName && e.className?.toString()?.contains("Activity") != true) return
                if (pkg !in IGNORE_FG) {
                    fg = pkg
                    setWatchContent(pkg == IG)
                    if (pkg != IG && shields.isNotEmpty()) clearShields()
                    if (pkg == BKK) maybeBkkScanner(e)
                }
            }
        }
        if (fg == IG) queueScan()
    }

    // ------------------------------------------------------------------ BudapestGO
    private fun onClick(e: AccessibilityEvent, pkg: String) {
        if (pkg == packageName || pkg == IG) return
        val src = e.source
        val txt = (e.text.joinToString(" ") + " " + (e.contentDescription ?: "") + " " + (src?.text ?: "") + " " + (src?.contentDescription ?: "")).trim()
        var id = src?.viewIdResourceName.orEmpty()
        var fromBkk = id.startsWith("$BKK:")
        var n: AccessibilityNodeInfo? = src?.parent
        var depth = 0
        while (!fromBkk && n != null && depth < 8) {
            val vid = n.viewIdResourceName.orEmpty()
            if (vid.startsWith("$BKK:")) { fromBkk = true; id = vid }
            n = n.parent; depth++
        }
        if (pkg.contains("launcher")) Log.i(TAG, "kattintás a kezdőképernyőn: '$txt' id=$id bkk=$fromBkk")
        if (fromBkk && (SCAN_TXT.containsMatchIn(txt) || SCAN_TXT.containsMatchIn(src?.viewIdResourceName.orEmpty()))) {
            openScanner("widget")
            // ha a BudapestGO saját képernyője mégis fölénk ugrana, újra előre hozzuk a szkennert
            h.postDelayed({ if (fg == BKK) openScanner("widget-2") }, 450)
        }
    }

    private fun maybeBkkScanner(e: AccessibilityEvent) {
        val cls = e.className?.toString().orEmpty()
        if (Regex("scan|qr|camera", RegexOption.IGNORE_CASE).containsMatchIn(cls)) openScanner("bkk-képernyő $cls")
    }

    private fun openScanner(why: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastScanLaunch < 300) return
        lastScanLaunch = now
        Log.i(TAG, "szkenner indítása ($why)")
        runCatching {
            startActivity(Intent(this, ScanActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        }
    }

    // ------------------------------------------------------------------ Instagram-pajzs
    private fun queueScan() {
        if (scanQueued) return
        scanQueued = true
        h.postDelayed({ scanQueued = false; scan() }, 150)
    }

    private fun scan() {
        if (fg != IG) { clearShields(); return }
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != IG) { clearShields(); return }
        val found = mutableListOf<Rect>()
        root.findAccessibilityNodeInfosByViewId("$IG:id/camera_switch_button").forEach { addIfVisible(it, found) }
        if (found.isEmpty()) collect(root, found, 0)
        place(found)
    }

    private fun addIfVisible(n: AccessibilityNodeInfo, out: MutableList<Rect>) {
        if (!n.isVisibleToUser) return
        val r = Rect(); n.getBoundsInScreen(r)
        if (r.width() > 10 && r.height() > 10) out += r
    }

    private fun collect(n: AccessibilityNodeInfo?, out: MutableList<Rect>, depth: Int) {
        if (n == null || depth > 40) return
        val d = n.contentDescription?.toString().orEmpty()
        if (d.isNotEmpty() && FLIP_DESC.containsMatchIn(d)) addIfVisible(n, out)
        for (i in 0 until n.childCount) collect(n.getChild(i), out, depth + 1)
    }

    private fun place(rects: List<Rect>) {
        val cur = shields.map { it.tag as Rect }
        if (cur.size == rects.size && cur.zip(rects).all { (a, b) -> a == b }) return
        clearShields()
        for (r in rects) {
            val v = ShieldView(this).apply { tag = r }
            v.setOnClickListener { toast("A hátsó kamera hibás, ezért ez a gomb le van tiltva 🔒") }
            val lp = WindowManager.LayoutParams(
                r.width(), r.height(),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START; x = r.left; y = r.top; layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
            runCatching { wm.addView(v, lp); shields += v }
        }
        if (rects.isNotEmpty()) Log.i(TAG, "Instagram kameraváltó letakarva: $rects")
    }

    private fun clearShields() {
        shields.forEach { runCatching { wm.removeView(it) } }
        shields.clear()
    }

    private fun openLencse(mode: String) {
        runCatching {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("mode", mode).putExtra("from_guard", true))
        }
    }

    private fun toast(t: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastToast < 2500) return
        lastToast = now
        Toast.makeText(this, t, Toast.LENGTH_LONG).show()
    }

    /** Fekete kör lakattal a letiltott gomb helyén. */
    class ShieldView(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            val cx = width / 2f; val cy = height / 2f; val r = minOf(width, height) * 0.36f
            p.style = Paint.Style.FILL; p.color = 0xF00B0B12.toInt()
            c.drawCircle(cx, cy, r * 1.25f, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = r * 0.12f; p.color = 0xFFFF3D9A.toInt()
            c.drawCircle(cx, cy, r * 1.25f, p)
            p.color = 0xFFF4F1FF.toInt(); p.strokeWidth = r * 0.14f
            c.drawArc(cx - r * 0.38f, cy - r * 0.78f, cx + r * 0.38f, cy + r * 0.02f, 180f, 180f, false, p)
            p.style = Paint.Style.FILL
            c.drawRoundRect(cx - r * 0.6f, cy - r * 0.28f, cx + r * 0.6f, cy + r * 0.6f, r * 0.14f, r * 0.14f, p)
            p.color = 0xFF0B0B12.toInt()
            c.drawCircle(cx, cy + r * 0.14f, r * 0.12f, p)
        }
    }
}
