package hu.szofi.lencse

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.Image
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Settings
import android.util.Log
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * QR-olvasás Google ML Kittel (ferdén, kicsiben, rossz fényben is), és a kód „értelmezése”:
 * mindig a megfelelő appban nyílik meg (BudapestGO, böngésző, tárcsázó, Wi-Fi, térkép, névjegy…).
 */
class Qr(private val ctx: Context) {

    data class Hit(val raw: String, val kind: Int, val barcode: Barcode?) {
        val uri: Uri? get() = runCatching { Uri.parse(raw.trim()) }.getOrNull()?.takeIf { it.scheme != null && raw.trim().none { c -> c == ' ' || c == '\n' } }
        val isBkk get() = isBkk(uri)
        val title: String get() = when {
            isBkk -> "BudapestGO"
            kind == Barcode.TYPE_URL -> uri?.host ?: "Link"
            kind == Barcode.TYPE_WIFI -> "Wi-Fi: " + (barcode?.wifi?.ssid ?: "")
            kind == Barcode.TYPE_PHONE -> "Telefonszám"
            kind == Barcode.TYPE_EMAIL -> "E-mail"
            kind == Barcode.TYPE_SMS -> "SMS"
            kind == Barcode.TYPE_GEO -> "Hely a térképen"
            kind == Barcode.TYPE_CONTACT_INFO -> "Névjegy"
            kind == Barcode.TYPE_CALENDAR_EVENT -> "Esemény"
            uri != null -> uri?.scheme ?: "Kód"
            else -> "Szöveg"
        }
        val action: String get() = when {
            isBkk -> "BudapestGO"
            kind == Barcode.TYPE_WIFI -> "Csatlakozás"
            kind == Barcode.TYPE_PHONE -> "Hívás"
            kind == Barcode.TYPE_CONTACT_INFO -> "Mentés"
            kind == Barcode.TYPE_TEXT && uri == null -> "Másolás"
            else -> "Megnyitás"
        }
    }

    private val scanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE, Barcode.FORMAT_AZTEC, Barcode.FORMAT_DATA_MATRIX, Barcode.FORMAT_PDF417)
            .build())
    private val exec = Executors.newSingleThreadExecutor()
    private var bmp: Bitmap? = null

    /** RGBA puffer (a GPU-ról) → keresés. A `done` mindig lefut (siker / semmi). */
    fun scanRgba(buf: ByteBuffer, w: Int, h: Int, done: (Hit?) -> Unit) {
        exec.execute {
            try {
                val b = bmp?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp = it }
                buf.position(0); b.copyPixelsFromBuffer(buf)
                run(InputImage.fromBitmap(b, 0), done)
            } catch (e: Exception) { Log.e(TAG, "qr", e); done(null) }
        }
    }

    fun scanImage(img: Image, rotation: Int, done: (Hit?) -> Unit) {
        try { run(InputImage.fromMediaImage(img, rotation), done) } catch (e: Exception) { done(null) }
    }

    private fun run(img: InputImage, done: (Hit?) -> Unit) {
        scanner.process(img)
            .addOnSuccessListener(exec) { list ->
                val b = list.firstOrNull { !it.rawValue.isNullOrBlank() }
                done(b?.let { Hit(it.rawValue!!, it.valueType, it) })
            }
            .addOnFailureListener(exec) { done(null) }
    }

    /** A kód megnyitása a megfelelő appban. true, ha sikerült valamit indítani. */
    fun open(h: Hit): Boolean {
        val b = h.barcode
        fun go(i: Intent): Boolean = try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (e: ActivityNotFoundException) { false }
        return when {
            h.isBkk -> openInBkk(ctx, h.uri!!)
            h.kind == Barcode.TYPE_WIFI && b?.wifi != null -> {
                copy("Wi-Fi jelszó", b.wifi!!.password ?: "")
                go(Intent(Settings.Panel.ACTION_WIFI))
            }
            h.kind == Barcode.TYPE_PHONE && b?.phone?.number != null -> go(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + b.phone!!.number)))
            h.kind == Barcode.TYPE_SMS && b?.sms != null -> go(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + b.sms!!.phoneNumber)).putExtra("sms_body", b.sms!!.message))
            h.kind == Barcode.TYPE_EMAIL && b?.email != null -> go(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + b.email!!.address))
                .putExtra(Intent.EXTRA_SUBJECT, b.email!!.subject).putExtra(Intent.EXTRA_TEXT, b.email!!.body))
            h.kind == Barcode.TYPE_GEO && b?.geoPoint != null -> go(Intent(Intent.ACTION_VIEW, Uri.parse("geo:${b.geoPoint!!.lat},${b.geoPoint!!.lng}")))
            h.kind == Barcode.TYPE_CONTACT_INFO && b?.contactInfo != null -> {
                val ci = b.contactInfo!!
                go(Intent(ContactsContract.Intents.Insert.ACTION).setType(ContactsContract.RawContacts.CONTENT_TYPE)
                    .putExtra(ContactsContract.Intents.Insert.NAME, ci.name?.formattedName)
                    .putExtra(ContactsContract.Intents.Insert.PHONE, ci.phones.firstOrNull()?.number)
                    .putExtra(ContactsContract.Intents.Insert.EMAIL, ci.emails.firstOrNull()?.address))
            }
            h.uri != null -> go(Intent(Intent.ACTION_VIEW, h.uri))
            else -> { copy("QR", h.raw); true }
        }
    }

    fun copy(label: String, text: String) {
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
    }

    fun close() { scanner.close(); exec.shutdown() }

    companion object {
        const val TAG = "LencseQr"
        const val BKK_PKG = "hu.webvalto.bkkfutar"

        fun isBkk(u: Uri?): Boolean {
            u ?: return false
            val host = u.host?.lowercase() ?: return u.scheme == "bkkgo"
            return (u.scheme == "https" || u.scheme == "http" || u.scheme == "bkkgo") &&
                (host == "go.bkk.hu" || host == "go-redirect.bkk.hu" || host.endsWith(".bkk.hu") || host == "bkk.hu")
        }

        fun openInBkk(ctx: Context, u: Uri): Boolean {
            val i = Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return try { ctx.startActivity(Intent(i).setPackage(BKK_PKG)); true }
            catch (e: ActivityNotFoundException) {
                try { ctx.startActivity(i); true } catch (e2: ActivityNotFoundException) { false }
            }
        }
    }
}
