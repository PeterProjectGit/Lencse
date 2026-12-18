package hu.szofi.lencse

import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Egyetlen GPU-s képút a teljes képernyőre (SurfaceView mögött):
 *  - KAMERA: háttér + előnézet-téglalap filterrel (csak akkor rajzol, ha jön új kamerakép → takarékos)
 *  - TRIP:   élő fraktál-univerzum, ablak a kamerára, ellenszínű exponáló, szivárványhullám (60 fps)
 *  - LÁMPA:  fehér / RGB-folyam, „lyuk”-gomb rugós átmenettel (kamera közben zárva)
 * Plusz: videókódoló (ugyanaz a filter megy a videóra), QR-mintavétel, kimerevítés lencseváltáskor.
 */
class GlRenderer {

    enum class Scene { CAMERA, TRIP, LIGHT }

    private val thread = HandlerThread("lencse-gl").apply { start() }
    val handler = Handler(thread.looper)
    private lateinit var choreo: Choreographer

    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var cfg: EGLConfig? = null
    private var pbuf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var win: EGLSurface = EGL14.EGL_NO_SURFACE
    private var enc: EGLSurface = EGL14.EGL_NO_SURFACE
    @Volatile var W = 1; private set
    @Volatile var H = 1; private set
    private var encW = 1; private var encH = 1

    private var oes = 0
    private var camTex: SurfaceTexture? = null
    private val texM = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private var vbo = 0

    private lateinit var pBg: Prog
    private lateinit var pPrev: Prog
    private lateinit var pCopy: Prog
    private var pTrip: Prog? = null
    private var pLight: Prog? = null

    // FBO-k
    private var snapFbo = 0; private var snapTex = 0; private val snapW = 540; private val snapH = 720
    private var probeFbo = 0; private var probeTex = 0
    private var bgFbo = 0; private var bgTexId = 0; private var bgW = 0; private var bgH = 0
    private val bgScale get() = if (eco) 0.34f else 0.5f
    /** Takarékos mód (túlmelegedésnél): kisebb háttér-felbontás, ritkább képkocka. */
    @Volatile var eco = false
    private var qrFbo = 0; private var qrTex = 0; private var qrW = 0; private var qrH = 0
    private var qrBuf: ByteBuffer? = null

    // ---------------------------------------------------------------- állapot (bármelyik szálról)
    @Volatile var scene = Scene.CAMERA
    @Volatile var filter: Filter = Filter.NORMAL[0]
    @Volatile var calib = Looks.Calib(0f, 0f, 60f)
    @Volatile var gpuCrop = 1f
    @Volatile var imgAspect = 0.75f            // álló kép szélesség/magasság
    @Volatile var rect = RectF(0f, 0f, 1f, 1f) // előnézet a felületen (px, bal felső origó)
    @Volatile var radius = 0f
    @Volatile var camLive = false
    // trip
    @Volatile var sceneA = 0
    @Volatile var sceneB = 1
    @Volatile var sceneMix = 0f
    @Volatile var shutX = 0f; @Volatile var shutY = 0f; @Volatile var shutR = 0f; @Volatile var shutPress = 0f
    @Volatile var burstX = 0f; @Volatile var burstY = 0f
    @Volatile private var burstAt = -100.0
    @Volatile var hueKick = 0f
    private var hueNow = 0f
    // lámpa
    @Volatile var lightMode = 0
    @Volatile var lightP = 0f
    @Volatile var holeX = 0f; @Volatile var holeY = 0f; @Volatile var holeR = 0f
    @Volatile var white = 1f
    // kimerevítés
    @Volatile private var freeze = 0f
    @Volatile var snapZoom = 1f
    @Volatile private var unfreezeAt = 0L
    private var freezeWaitFrame = false

    /** QR-mintavétel: ha be van állítva, ~ennyi ms-enként kap egy kicsinyített RGBA képet. */
    @Volatile var qrSink: ((ByteBuffer, Int, Int) -> Unit)? = null
    @Volatile var qrInterval = 250L
    @Volatile var qrBusy = false
    private var lastQr = 0L

    private val t0 = SystemClock.uptimeMillis()
    private fun now() = ((SystemClock.uptimeMillis() - t0) % 3_600_000L) / 1000.0
    fun timeNow() = now().toFloat()
    private var frameScheduled = false
    private var camFrame = false
    private var lastDraw = 0L

    var onFirstFrame: (() -> Unit)? = null

    // ---------------------------------------------------------------- életciklus
    private fun sync(block: () -> Unit) {
        val l = CountDownLatch(1)
        handler.post { try { block() } catch (e: Throwable) { Log.e(TAG, "gl", e) } finally { l.countDown() } }
        l.await(3, TimeUnit.SECONDS)
    }

    /** A kamera ide renderel. Az első híváskor elindítja az EGL-t. */
    fun cameraTexture(): SurfaceTexture {
        var st: SurfaceTexture? = null
        sync { if (dpy == EGL14.EGL_NO_DISPLAY) initEgl(); st = camTex }
        return st!!
    }

    fun attach(s: Surface, w: Int, h: Int) = sync {
        if (dpy == EGL14.EGL_NO_DISPLAY) initEgl()
        if (win != EGL14.EGL_NO_SURFACE) { EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctx); EGL14.eglDestroySurface(dpy, win) }
        win = EGL14.eglCreateWindowSurface(dpy, cfg, s, intArrayOf(EGL14.EGL_NONE), 0)
        W = w; H = h
        // 60 Hz elég (a Fold 5 120 Hz-en futna → feleannyi GPU-munka és hő)
        runCatching { s.setFrameRate(60f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT, Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS) }
        requestRender()
    }

    fun resize(w: Int, h: Int) = handler.post { W = w; H = h; requestRenderNow() }

    fun detach() = sync {
        if (win != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctx)
            EGL14.eglDestroySurface(dpy, win); win = EGL14.EGL_NO_SURFACE
        }
    }

    private fun initEgl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2); EGL14.eglInitialize(dpy, v, 0, v, 1)
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, 0x3142 /* EGL_RECORDABLE_ANDROID */, 1, EGL14.EGL_NONE)
        val cs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, attrs, 0, cs, 0, 1, n, 0)
        cfg = cs[0]
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        pbuf = EGL14.eglCreatePbufferSurface(dpy, cfg, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctx)
        choreo = Choreographer.getInstance()

        val t = IntArray(1); GLES30.glGenTextures(1, t, 0); oes = t[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
        texParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        camTex = SurfaceTexture(oes).also { st ->
            st.setOnFrameAvailableListener({ camFrame = true; requestRenderNow() }, handler)
        }
        val b = IntArray(1); GLES30.glGenBuffers(1, b, 0); vbo = b[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        val q = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        q.put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)); q.position(0)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 32, q, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)

        pBg = Prog(Shaders.FS_BG)
        pPrev = Prog(Shaders.FS_PREVIEW)
        pCopy = Prog(Shaders.FS_COPY)
        val s = fbo(snapW, snapH); snapFbo = s.first; snapTex = s.second
        val p = fbo(4, 1); probeFbo = p.first; probeTex = p.second
        // a trip- és lámpa-shadereket a háttérben fordítjuk le, hogy a váltás azonnali legyen
        handler.postDelayed({ trip(); light() }, 1200)
    }

    private fun trip() = pTrip ?: Prog(Shaders.FS_TRIP).also { pTrip = it }
    private fun light() = pLight ?: Prog(Shaders.FS_LIGHT).also { pLight = it }

    private fun texParams(target: Int) {
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun fbo(w: Int, h: Int): Pair<Int, Int> {
        val t = IntArray(1); GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        texParams(GLES30.GL_TEXTURE_2D)
        val f = IntArray(1); GLES30.glGenFramebuffers(1, f, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, t[0], 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return f[0] to t[0]
    }

    // ---------------------------------------------------------------- ütemezés
    /** Bárhonnan hívható: kér egy képkockát a következő vsync-re. */
    fun requestRender() = handler.post { requestRenderNow() }

    private fun requestRenderNow() {
        if (frameScheduled || !::choreo.isInitialized) return
        frameScheduled = true
        choreo.postFrameCallback(frameCb)
    }

    private val frameCb = Choreographer.FrameCallback { ft ->
        frameScheduled = false
        val continuous = scene != Scene.CAMERA || freeze > 0f || sceneMix > 0f
        val nowMs = ft / 1_000_000L
        // max ~60 fps folyamatos módban
        val minGap = if (scene == Scene.TRIP) (if (eco) 48L else 31L) else (if (eco) 31L else 15L)
        if (continuous && nowMs - lastDraw < minGap) { requestRenderNow(); return@FrameCallback }
        lastDraw = nowMs
        drawFrame()
        if (continuous) requestRenderNow()
    }

    // ---------------------------------------------------------------- rajzolás
    private fun drawFrame() {
        val st = camTex ?: return
        EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctx)
        if (camFrame) {
            camFrame = false
            try { st.updateTexImage(); st.getTransformMatrix(texM) } catch (e: Exception) { return }
            if (freezeWaitFrame && camLive && SystemClock.uptimeMillis() >= unfreezeAt) { freezeWaitFrame = false; fadeOutFreeze() }
            if (!firstFrameSeen) { firstFrameSeen = true; onFirstFrame?.invoke() }
            maybeQr()
        }
        if (win == EGL14.EGL_NO_SURFACE) return
        EGL14.eglMakeCurrent(dpy, win, win, ctx)
        GLES30.glViewport(0, 0, W, H)
        when (scene) {
            Scene.CAMERA -> drawCamera()
            Scene.TRIP -> drawTrip()
            Scene.LIGHT -> drawLight()
        }
        EGL14.eglSwapBuffers(dpy, win)
        if (enc != EGL14.EGL_NO_SURFACE && scene != Scene.LIGHT) {
            EGL14.eglMakeCurrent(dpy, enc, enc, ctx)
            GLES30.glViewport(0, 0, encW, encH)
            drawPreviewQuad(-1f, -1f, 1f, 1f, encW.toFloat(), encH.toFloat(), 0f, noFreeze = true)
            EGLExt.eglPresentationTimeANDROID(dpy, enc, st.timestamp)
            EGL14.eglSwapBuffers(dpy, enc)
        }
    }
    private var firstFrameSeen = false

    private fun quad(p: Prog, x0: Float, y0: Float, x1: Float, y1: Float) {
        GLES30.glUniform4f(p.u("uQuad"), x0, y0, x1, y1)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun cover(rw: Float, rh: Float): Pair<Float, Float> {
        val ar = rw / rh; val ai = imgAspect
        return if (ar < ai) (ar / ai) to 1f else 1f to (ai / ar)
    }

    private fun bindCam(p: Prog) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
        GLES30.glUniform1i(p.u("uCam"), 0)
        GLES30.glUniformMatrix4fv(p.u("uTexM"), 1, false, texM, 0)
        GLES30.glUniform1f(p.u("uCrop"), gpuCrop)
    }

    private fun filterUniforms(p: Prog, f: Filter) {
        val c = calib
        GLES30.glUniform1f(p.u("uTime"), now().toFloat())
        GLES30.glUniform2f(p.u("uPx"), 1f / 1440f, imgAspect / 1440f)
        GLES30.glUniform3f(p.u("uCal"), c.offR, c.offB, c.knee)
        GLES30.glUniform1i(p.u("uTrip"), f.trip)
        GLES30.glUniform1f(p.u("uAmt"), f.amt)
        GLES30.glUniform1f(p.u("uSat"), f.sat); GLES30.glUniform1f(p.u("uCon"), f.con); GLES30.glUniform1f(p.u("uFade"), f.fade)
        GLES30.glUniform1f(p.u("uVig"), f.vig); GLES30.glUniform1f(p.u("uGrain"), f.grain)
        GLES30.glUniform1f(p.u("uHal"), f.hal); GLES30.glUniform1f(p.u("uGlow"), f.glow)
        GLES30.glUniform3f(p.u("uSh"), f.sh[0], f.sh[1], f.sh[2]); GLES30.glUniform3f(p.u("uHi"), f.hi[0], f.hi[1], f.hi[2])
        GLES30.glUniform3f(p.u("uWb"), f.wb[0], f.wb[1], f.wb[2]); GLES30.glUniform3f(p.u("uBw"), f.bw[0], f.bw[1], f.bw[2])
    }

    private fun drawCamera() {
        pBg.use()
        GLES30.glUniform2f(pBg.u("uRes"), W.toFloat(), H.toFloat())
        quad(pBg, -1f, -1f, 1f, 1f)
        if (!camLive && freeze <= 0f) return
        val r = rect
        val x0 = r.left / W * 2f - 1f; val x1 = r.right / W * 2f - 1f
        val y0 = 1f - r.bottom / H * 2f; val y1 = 1f - r.top / H * 2f
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        drawPreviewQuad(x0, y0, x1, y1, r.width(), r.height(), radius, noFreeze = false)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun drawPreviewQuad(x0: Float, y0: Float, x1: Float, y1: Float, rw: Float, rh: Float, rad: Float, noFreeze: Boolean) {
        val p = pPrev
        p.use()
        bindCam(p)
        filterUniforms(p, filter)
        val (cx, cy) = cover(rw, rh)
        GLES30.glUniform2f(p.u("uCover"), cx, cy)
        GLES30.glUniform4f(p.u("uRect"), 0f, 0f, rw, rh)
        GLES30.glUniform1f(p.u("uRadius"), rad)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, snapTex)
        GLES30.glUniform1i(p.u("uSnap"), 1)
        GLES30.glUniform1f(p.u("uFreeze"), if (noFreeze) 0f else freeze)
        GLES30.glUniform1f(p.u("uSnapZoom"), snapZoom)
        quad(p, x0, y0, x1, y1)
    }

    private fun drawTrip() {
        val p = trip()
        val t = now().toFloat()
        val bt = (now() - burstAt).toFloat().coerceAtMost(30f)
        // trip-módban a kamera ablaka a felület koordinátáiban (GL: bal alsó origó)
        val r = rect
        val wx = r.centerX(); val wy = H - r.centerY()
        p.use()
        bindCam(p)
        filterUniforms(p, filter)
        GLES30.glUniform2f(p.u("uRes"), W.toFloat(), H.toFloat())
        GLES30.glUniform4f(p.u("uWin"), wx, wy, r.width() / 2f, r.height() / 2f)
        val (cx, cy) = cover(r.width(), r.height())
        GLES30.glUniform2f(p.u("uCover"), cx, cy)
        GLES30.glUniform1i(p.u("uSceneA"), sceneA); GLES30.glUniform1i(p.u("uSceneB"), sceneB)
        GLES30.glUniform1f(p.u("uMix"), sceneMix)
        GLES30.glUniform1f(p.u("uSceneT"), t)
        hueNow += (hueKick - hueNow) * 0.05f      // exponáláskor a paletta lágyan „átfordul”
        GLES30.glUniform1f(p.u("uHue"), hueNow + t * 0.01f)
        GLES30.glUniform4f(p.u("uShut"), shutX, H - shutY, shutR, shutPress)
        GLES30.glUniform3f(p.u("uBurst"), burstX, H - burstY, bt)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, probeTex)
        GLES30.glUniform1i(p.u("uProbe"), 1)
        // 1) mintavétel az exponáló alól → 4×1 FBO, időben simítva (keverés 12%-kal)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, probeFbo)
        GLES30.glViewport(0, 0, 4, 1)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUniform1i(p.u("uProbeMode"), 1)
        // a 4 mintavételi pont pixel-koordinátája gl_FragCoord.x = 0.5..3.5
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        quad(p, -1f, -1f, 1f, 1f)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, probeTex)
        // 2) a fraktál-háttér fél felbontásban (a raymarching drága) → FBO
        val bw = (W * bgScale).toInt().coerceAtLeast(1); val bh = (H * bgScale).toInt().coerceAtLeast(1)
        if (bgFbo == 0 || bw != bgW || bh != bgH) {
            if (bgFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(bgFbo), 0); GLES30.glDeleteTextures(1, intArrayOf(bgTexId), 0) }
            val f = fbo(bw, bh); bgFbo = f.first; bgTexId = f.second; bgW = bw; bgH = bh
        }
        GLES30.glUniform1i(p.u("uProbeMode"), 0)
        GLES30.glUniform1f(p.u("uBgScale"), bgScale)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bgFbo)
        GLES30.glViewport(0, 0, bw, bh)
        GLES30.glUniform1i(p.u("uBgPass"), 1)
        quad(p, -1f, -1f, 1f, 1f)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        // 3) a teljes kép: kamera-ablak + háttér a textúrából
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bgTexId)
        GLES30.glUniform1i(p.u("uBg"), 2)
        GLES30.glUniform1i(p.u("uBgPass"), 0)
        GLES30.glViewport(0, 0, W, H)
        quad(p, -1f, -1f, 1f, 1f)
    }

    private fun drawLight() {
        val p = light()
        p.use()
        GLES30.glUniform1f(p.u("uTime"), now().toFloat())
        GLES30.glUniform2f(p.u("uRes"), W.toFloat(), H.toFloat())
        GLES30.glUniform1f(p.u("uWhite"), white)
        GLES30.glUniform1i(p.u("uModeA"), lightMode)
        GLES30.glUniform1f(p.u("uP"), lightP)
        GLES30.glUniform3f(p.u("uHole"), holeX, H - holeY, holeR)
        GLES30.glUniform1f(p.u("uHoleZoom"), 3.2f)
        quad(p, -1f, -1f, 1f, 1f)
    }

    // ---------------------------------------------------------------- trip vezérlés
    fun burst(x: Float, y: Float) { burstX = x; burstY = y; burstAt = now(); hueKick += 0.35f; requestRender() }

    // ---------------------------------------------------------------- kimerevítés lencseváltáskor
    /** Az aktuális képet kimerevíti (enyhén elmosva), amíg az új lencse el nem indul. */
    fun freezeNow() = handler.post {
        if (dpy == EGL14.EGL_NO_DISPLAY || !camLive) return@post
        EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctx)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, snapFbo)
        GLES30.glViewport(0, 0, snapW, snapH)
        pCopy.use(); bindCam(pCopy)
        val r = rect
        val (cx, cy) = cover(r.width(), r.height())
        GLES30.glUniform2f(pCopy.u("uCover"), cx, cy)
        GLES30.glUniform1f(pCopy.u("uBlur"), 0.0025f)
        quad(pCopy, -1f, -1f, 1f, 1f)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        snapZoom = 1f
        freeze = 1f
        camLive = false
        freezeWaitFrame = false
        requestRenderNow()
    }

    /** Az új lencse él → a következő kamerakockánál átúszunk rá. */
    fun unfreezeOnNextFrame() = handler.post {
        camLive = true
        if (freeze > 0f) { freezeWaitFrame = true; unfreezeAt = SystemClock.uptimeMillis() + 60 } else requestRenderNow()
    }

    private fun fadeOutFreeze() {
        val start = SystemClock.uptimeMillis()
        val step = object : Runnable {
            override fun run() {
                val k = ((SystemClock.uptimeMillis() - start) / 200f).coerceIn(0f, 1f)
                freeze = 1f - k * k * (3f - 2f * k)
                requestRenderNow()
                if (k < 1f) handler.postDelayed(this, 16) else freeze = 0f
            }
        }
        handler.post(step)
    }

    // ---------------------------------------------------------------- QR-mintavétel
    private fun maybeQr() {
        val sink = qrSink ?: return
        val t = SystemClock.uptimeMillis()
        if (qrBusy || t - lastQr < qrInterval || !camLive) return
        lastQr = t
        val w = 720; val h = 960
        if (qrFbo == 0 || qrW != w) { val f = fbo(w, h); qrFbo = f.first; qrTex = f.second; qrW = w; qrH = h; qrBuf = ByteBuffer.allocateDirect(w * h * 4) }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, qrFbo)
        GLES30.glViewport(0, 0, w, h)
        pCopy.use(); bindCam(pCopy)
        val r = rect
        val (cx, cy) = cover(r.width(), r.height())
        GLES30.glUniform2f(pCopy.u("uCover"), cx, cy)
        GLES30.glUniform1f(pCopy.u("uBlur"), 0f)
        quad(pCopy, -1f, 1f, 1f, -1f)   // fejjel lefelé rajzolva → a kiolvasás felülről indul
        val buf = qrBuf!!
        buf.position(0)
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        qrBusy = true
        sink(buf, w, h)
    }

    // ---------------------------------------------------------------- videó
    fun setEncoder(s: Surface?, w: Int, h: Int) = sync {
        if (enc != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctx)
            EGL14.eglDestroySurface(dpy, enc); enc = EGL14.EGL_NO_SURFACE
        }
        if (s != null) { enc = EGL14.eglCreateWindowSurface(dpy, cfg, s, intArrayOf(EGL14.EGL_NONE), 0); encW = w; encH = h }
    }

    fun release() {
        handler.post {
            runCatching { camTex?.release() }
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (win != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, win)
                if (enc != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, enc)
                EGL14.eglDestroySurface(dpy, pbuf)
                EGL14.eglDestroyContext(dpy, ctx)
                EGL14.eglTerminate(dpy)
            }
            thread.quitSafely()
        }
    }

    // ---------------------------------------------------------------- shader program
    class Prog(fs: String) {
        val id: Int
        private val cache = HashMap<String, Int>()
        init {
            id = link(Shaders.VS, fs)
        }
        fun use() = GLES30.glUseProgram(id)
        fun u(n: String) = cache.getOrPut(n) { GLES30.glGetUniformLocation(id, n) }

        companion object {
            fun compile(type: Int, src: String): Int {
                val s = GLES30.glCreateShader(type); GLES30.glShaderSource(s, src); GLES30.glCompileShader(s)
                val ok = IntArray(1); GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
                if (ok[0] == 0) Log.e(TAG, "shader hiba: " + GLES30.glGetShaderInfoLog(s) + "\n" + src.lines().take(3).joinToString(" | "))
                return s
            }
            fun link(vs: String, fs: String): Int {
                val p = GLES30.glCreateProgram()
                GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vs))
                GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fs))
                GLES30.glBindAttribLocation(p, 0, "aPos")
                GLES30.glLinkProgram(p)
                val ok = IntArray(1); GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
                if (ok[0] == 0) Log.e(TAG, "link hiba: " + GLES30.glGetProgramInfoLog(p))
                return p
            }
        }
    }

    companion object { const val TAG = "LencseGL" }
}
