package hu.szofi.lencse

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.util.Log
import android.util.SizeF
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Egy használható lencse. A Fold 5-ön (SM-F946B) mért kiosztás:
 *  - kamera 2            → 0.6× ultraszéles, 12 MP, 13 mm
 *  - kamera 0, fizikai 6 → 3× tele, 10 MP, 66 mm (a 0-s logikai kamerán át, CSAK a 6-os fizikai streamre)
 *  - kamera 1            → szelfi, 10 MP
 *  - fizikai 5           → a HIBÁS fő kamera: soha nem kérjük, a 0-s kamerát fizikai stream nélkül sosem használjuk.
 */
class Lens(
    val id: String,
    val physical: String?,
    val chars: CameraCharacteristics,
    val logical: CameraCharacteristics,
    val front: Boolean,
) {
    var label = ""
    var detail = ""
    /** Kijelzett zoom-alap: 0.6, 3 vagy 1 (szelfi). */
    var base = 1f
    /** Mennyit lehet ezen a lencsén digitálisan vágni (a teljes látómezőhöz képest). */
    var maxCrop = 1f
    var extensions: IntArray = intArrayOf()

    val key get() = id + "/" + (physical ?: "-")
    val sensorOrientation get() = chars.get(CameraCharacteristics.SENSOR_ORIENTATION)
        ?: logical.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

    fun map() = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ?: logical.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!

    fun eqFocal(): Float {
        val f = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4f
        val s = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: SizeF(5.6f, 4.2f)
        return f * 43.27f / hypot(s.width, s.height)
    }

    fun megapixels(): Float {
        val a = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: return 0f
        return a.width * a.height / 1e6f
    }

    val afModes: IntArray get() = logical.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
    val physKeys: List<CaptureRequest.Key<*>> get() = logical.availablePhysicalCameraRequestKeys ?: emptyList()
    val flash: Boolean get() = logical.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    /** Tud-e a kamera maga (a HAL) vágni/zoomolni ezen a lencsén. Ha nem, a GPU vág. */
    val hwZoom: Boolean get() = physical == null || physKeys.contains(CaptureRequest.SCALER_CROP_REGION)

    /** Melyik Samsung „extension” (gyári feldolgozás) érhető el, preferencia-sorrendben. */
    val bestExtension: Int?
        get() = listOf(
            CameraExtensionCharacteristics.EXTENSION_AUTOMATIC,
            CameraExtensionCharacteristics.EXTENSION_HDR,
            CameraExtensionCharacteristics.EXTENSION_NIGHT,
        ).firstOrNull { it in extensions }

    companion object {
        const val TAG = "Lencse"
        val BROKEN_PHYSICAL = setOf("5")
        val BROKEN_DIRECT = setOf("0")

        fun extName(e: Int?) = when (e) {
            CameraExtensionCharacteristics.EXTENSION_AUTOMATIC -> "Auto"
            CameraExtensionCharacteristics.EXTENSION_HDR -> "HDR"
            CameraExtensionCharacteristics.EXTENSION_NIGHT -> "Éjszakai"
            else -> "—"
        }

        fun fmtZoom(z: Float): String =
            if (kotlin.math.abs(z - z.roundToInt()) < 0.05f) "${z.roundToInt()}×" else "%.1f×".format(z)

        /** A Samsung-extensionök lekérdezése lassú lehet (külön szolgáltatás) → háttérben, az indulás után. */
        fun loadExtensions(cm: CameraManager, ls: List<Lens>) {
            for (l in ls) if (l.physical == null) l.extensions = runCatching {
                cm.getCameraExtensionCharacteristics(l.id).supportedExtensions.toIntArray()
            }.getOrDefault(intArrayOf())
        }

        fun discover(cm: CameraManager): List<Lens> {
            val out = mutableListOf<Lens>()
            val ids = runCatching { cm.cameraIdList.toList() }.getOrDefault(emptyList())
            for (id in ids) {
                val ch = runCatching { cm.getCameraCharacteristics(id) }.getOrNull() ?: continue
                val front = ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
                val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                if (caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) {
                    for (pid in ch.physicalCameraIds) {
                        if (pid in BROKEN_PHYSICAL || pid in ids) continue
                        val pch = runCatching { cm.getCameraCharacteristics(pid) }.getOrNull() ?: continue
                        out += Lens(id, pid, pch, ch, front)
                    }
                }
                if (id !in BROKEN_DIRECT) out += Lens(id, null, ch, ch, front)
            }
            val rear = out.filter { !it.front }.sortedBy { it.eqFocal() }
            for (l in rear) {
                val z = l.eqFocal() / 24f
                l.base = when { z < 0.8f -> 0.6f; z < 1.5f -> 1f; else -> z.roundToInt().toFloat() }
                l.label = fmtZoom(l.base)
            }
            // az ultraszéles egészen 3×-ig vághat, hogy a csippentés átadhassa a telének
            val teleBase = rear.maxOfOrNull { it.base } ?: 3f
            for (l in rear) l.maxCrop = if (l.base < teleBase) (teleBase / l.base) * 1.08f else 3.4f
            val fronts = out.filter { it.front }.sortedByDescending { it.megapixels() }.take(1)
            fronts.forEach { it.label = "Szelfi"; it.base = 1f; it.maxCrop = 1f }
            out.retainAll { !it.front || it in fronts }
            for (l in out) {
                l.detail = "%.0f MP · %d mm".format(l.megapixels(), l.eqFocal().roundToInt())
                Log.i(TAG, "lencse ${l.label}: kamera ${l.id} fizikai ${l.physical} ${l.detail} hwZoom=${l.hwZoom}")
            }
            return rear + fronts
        }
    }
}
