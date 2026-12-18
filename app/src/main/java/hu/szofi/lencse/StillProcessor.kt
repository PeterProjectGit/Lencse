package hu.szofi.lencse

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.ExifInterface
import android.opengl.*
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin

/**
 * A kész fotó filterezése a GPU-n, saját EGL-környezetben (a mentő szálon).
 * Ugyanaz a shader-kód, mint az élő előnézeté – a régi, pixelenként processzoron számoló út helyett,
 * ami 12 MP-nél másodpercekig pörgette (és melegítette) a telefont.
 */
class StillProcessor {
    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var prog: GlRenderer.Prog? = null
    private var vbo = 0
    private var maxTex = 8192

    private fun init() {
        if (dpy != EGL14.EGL_NO_DISPLAY) return
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2); EGL14.eglInitialize(dpy, v, 0, v, 1)
        val attrs = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE)
        val cs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, attrs, 0, cs, 0, 1, n, 0)
        ctx = EGL14.eglCreateContext(dpy, cs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        surf = EGL14.eglCreatePbufferSurface(dpy, cs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(dpy, surf, surf, ctx)
        prog = GlRenderer.Prog(Shaders.FS_STILL)
        val b = IntArray(1); GLES30.glGenBuffers(1, b, 0); vbo = b[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        val q = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        q.put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)); q.position(0)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 32, q, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)
        val mt = IntArray(1); GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, mt, 0); maxTex = mt[0]
    }

    fun exifDegrees(bytes: ByteArray): Int = runCatching {
        when (ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90; ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270; else -> 0
        }
    }.getOrDefault(0)

    /**
     * JPEG → (kivágás, forgatás, kalibráció + filter a GPU-n) → felirat → JPEG.
     * @param time a trip-filterek animációs ideje: az exponálás pillanata, így pont azt kapod, amit láttál.
     */
    fun process(bytes: ByteArray, f: Filter, cal: Looks.Calib, crop: Float, time: Float,
                stamp: Looks.Stamp?, fonts: Looks.Fonts?, quality: Int = 95): ByteArray {
        init()
        val p = prog!!
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })
            ?: return bytes
        val deg = exifDegrees(bytes)
        val sw = src.width; val sh = src.height
        val rotW = if (deg == 90 || deg == 270) sh else sw
        val rotH = if (deg == 90 || deg == 270) sw else sh
        var ow = (rotW / crop).toInt() and 1.inv(); var oh = (rotH / crop).toInt() and 1.inv()
        if (ow > maxTex || oh > maxTex) { val k = maxTex.toFloat() / maxOf(ow, oh); ow = (ow * k).toInt(); oh = (oh * k).toInt() }

        val t = IntArray(1); GLES30.glGenTextures(1, t, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, src, 0)
        src.recycle()

        val ot = IntArray(1); GLES30.glGenTextures(1, ot, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ot[0])
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, ow, oh, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        val fb = IntArray(1); GLES30.glGenFramebuffers(1, fb, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fb[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, ot[0], 0)
        GLES30.glViewport(0, 0, ow, oh)

        p.use()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        GLES30.glUniform1i(p.u("uCam"), 0)
        GLES30.glUniform1f(p.u("uCrop"), crop)
        val a = Math.toRadians(deg.toDouble())
        val c = cos(a).toFloat(); val s = sin(a).toFloat()
        GLES30.glUniformMatrix2fv(p.u("uRot"), 1, false, floatArrayOf(c, s, -s, c), 0)
        GLES30.glUniform1f(p.u("uTime"), time)
        val aspect = ow.toFloat() / oh
        GLES30.glUniform2f(p.u("uPx"), 1f / 1440f, aspect / 1440f)
        GLES30.glUniform3f(p.u("uCal"), cal.offR, cal.offB, cal.knee)
        GLES30.glUniform1i(p.u("uTrip"), f.trip)
        GLES30.glUniform1f(p.u("uAmt"), f.amt)
        GLES30.glUniform1f(p.u("uSat"), f.sat); GLES30.glUniform1f(p.u("uCon"), f.con); GLES30.glUniform1f(p.u("uFade"), f.fade)
        GLES30.glUniform1f(p.u("uVig"), f.vig); GLES30.glUniform1f(p.u("uGrain"), f.grain)
        GLES30.glUniform1f(p.u("uHal"), f.hal); GLES30.glUniform1f(p.u("uGlow"), f.glow)
        GLES30.glUniform3f(p.u("uSh"), f.sh[0], f.sh[1], f.sh[2]); GLES30.glUniform3f(p.u("uHi"), f.hi[0], f.hi[1], f.hi[2])
        GLES30.glUniform3f(p.u("uWb"), f.wb[0], f.wb[1], f.wb[2]); GLES30.glUniform3f(p.u("uBw"), f.bw[0], f.bw[1], f.bw[2])
        GLES30.glUniform4f(p.u("uQuad"), -1f, 1f, 1f, -1f)   // fejjel lefelé → a kiolvasás a kép tetejével kezd
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        val buf = ByteBuffer.allocateDirect(ow * oh * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, ow, oh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, fb, 0)
        GLES30.glDeleteTextures(1, t, 0); GLES30.glDeleteTextures(1, ot, 0)
        val err = GLES30.glGetError()
        if (err != GLES30.GL_NO_ERROR) Log.w("LencseStill", "GL hiba: $err")

        val bmp = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        buf.position(0); bmp.copyPixelsFromBuffer(buf)
        if (stamp != null && fonts != null && (stamp.text.isNotBlank() || stamp.date)) Looks.drawStamp(Canvas(bmp), ow, oh, stamp, fonts)
        val out = ByteArrayOutputStream(bytes.size + bytes.size / 3)
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
