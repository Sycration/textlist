package app.textlist

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.math.max

class TooLargeException : Exception()

/** Sending and receiving. All functions here block and are called from background threads. */
class Messaging(private val app: App) {
    private val store get() = app.store

    @Suppress("DEPRECATION")
    private fun sms(sub: Int): SmsManager {
        val id = if (SubscriptionManager.isValidSubscriptionId(sub)) sub else SubscriptionManager.getDefaultSmsSubscriptionId()
        if (Build.VERSION.SDK_INT < 31) return SmsManager.getSmsManagerForSubscriptionId(id)
        val base = app.getSystemService(SmsManager::class.java)
        return if (SubscriptionManager.isValidSubscriptionId(id)) base.createForSubscriptionId(id) else base
    }

    // ---- sending ----

    fun send(thread: String, body: String, parts: List<Pdu.Part>, sub: Int) {
        val id = store.insert(thread, null, body, sub, State.SENDING, parts)
        transmit(id)
    }

    fun transmit(id: Long) {
        val m = store.message(id) ?: return
        store.setState(id, State.SENDING)
        try {
            if (m.attachments.isEmpty() && ";" !in m.thread && "@" !in m.thread) sendSms(m) else sendMms(m)
        } catch (e: Exception) {
            Log.w(TAG, "Sending failed", e)
            store.setState(id, State.SEND_FAILED)
        }
    }

    private fun sendSms(m: Message) {
        val manager = sms(m.sub)
        val texts = manager.divideMessage(m.body)
        store.writableDatabase.execSQL("UPDATE message SET pending=? WHERE id=?", arrayOf<Any>(texts.size, m.id))
        val results = texts.indices.map { result(ResultReceiver.SMS_SENT, m.id, it) }
        manager.sendMultipartTextMessage(m.thread, null, texts, ArrayList(results), null)
    }

    private fun sendMms(m: Message) {
        val parts = buildList {
            m.attachments.forEach { add(Pdu.Part(it.mime, it.name, it.file.readBytes())) }
            if (m.body.isNotEmpty()) add(Pdu.Part("text/plain", "text.txt", m.body.toByteArray()))
        }
        val file = pduFile("send-${m.id}")
        file.writeBytes(Pdu.sendRequest(newTransaction(), m.thread.split(";"), parts))
        sms(m.sub).sendMultimediaMessage(app, uri(file), null, null, result(ResultReceiver.MMS_SENT, m.id))
    }

    private fun newTransaction() = "T" + UUID.randomUUID().toString().take(12)

    private fun result(action: String, id: Long, part: Int = 0): PendingIntent = PendingIntent.getBroadcast(
        app, 0,
        Intent(app, ResultReceiver::class.java).setAction(action).setData(Uri.parse("textlist:$id/$part")),
        // the carrier response is attached to the intent by the system
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    )

    private fun pduFile(name: String) = File(app.cacheDir, "pdu").apply { mkdirs() }.resolve(name)

    private fun uri(file: File): Uri = FileProvider.getUriForFile(app, AUTHORITY, file)

    fun onSent(action: String, id: Long, code: Int, response: ByteArray?) {
        if (action == ResultReceiver.MMS_SENT) pduFile("send-$id").delete()
        val rejected = response?.let { Pdu.parse(it) }?.responseStatus?.let { it != Pdu.STATUS_OK } ?: false
        if (code != Activity.RESULT_OK || rejected) {
            Log.w(TAG, "Not sent: result $code")
            store.setState(id, State.SEND_FAILED)
            store.message(id)?.let { if (it.thread !in app.visibleThreads) notify(it) }
        } else {
            store.partSent(id)
            app.purge()
        }
    }

    /** Reads a picked file and reduces images to the size limit of the carrier. */
    fun prepare(uri: Uri): Pdu.Part {
        val limit = sms(-1).carrierConfigValues.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, 300 * 1024)
            .coerceAtLeast(100 * 1024) - 8 * 1024
        val mime = app.contentResolver.getType(uri) ?: "application/octet-stream"
        val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
        val data = app.contentResolver.openInputStream(uri)!!.use { input ->
            // reading stops above the limit, except for images, which can be reduced
            val max = if (mime.startsWith("image/")) 100 * 1024 * 1024 else limit
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                if (out.size() > max) throw TooLargeException()
            }
            out.toByteArray()
        }
        // other image formats are not displayed reliably by receiving phones
        val portable = mime == "image/jpeg" || mime == "image/png" || mime == "image/gif"
        if (!mime.startsWith("image/") || portable && data.size <= limit) return Pdu.Part(mime, Store.safeName(name, mime), data)
        val jpeg = shrink(data, limit)
        return Pdu.Part("image/jpeg", Store.safeName(name, mime).substringBeforeLast(".") + ".jpg", jpeg)
    }

    private fun shrink(data: ByteArray, limit: Int): ByteArray {
        var edge = 2048
        while (edge >= 256) {
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(data))) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val scale = edge.toFloat() / max(info.size.width, info.size.height)
                if (scale < 1) d.setTargetSize(max(1, (info.size.width * scale).toInt()), max(1, (info.size.height * scale).toInt()))
            }
            for (quality in listOf(88, 75, 60)) {
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                if (out.size() <= limit) return out.toByteArray()
            }
            edge = edge * 3 / 4
        }
        throw TooLargeException()
    }

    // ---- receiving ----

    fun onSms(from: String, body: String, sub: Int) {
        val key = app.addresses.key(from)
        notify(store.message(store.insert(key, key, body, sub, State.RECEIVED))!!)
    }

    fun onMmsPush(data: ByteArray, sub: Int) {
        val m = Pdu.parse(data) ?: return
        val location = m.location ?: return
        if (m.type != Pdu.NOTIFICATION_IND) return
        val txn = m.transactionId ?: location
        if (store.isKnownTransaction(txn)) return
        val key = app.addresses.key(m.from ?: "?")
        val id = store.insert(key, key, m.subject.orEmpty(), sub, State.DOWNLOADING, location = location, txn = txn)
        download(id)
    }

    fun download(id: Long) {
        val m = store.message(id) ?: return
        val (location, _) = store.location(id) ?: return
        store.setState(id, State.DOWNLOADING)
        try {
            val file = pduFile("receive-$id").apply { writeBytes(ByteArray(0)) }
            sms(m.sub).downloadMultimediaMessage(app, location, uri(file), null, result(ResultReceiver.MMS_RECEIVED, id))
        } catch (e: Exception) {
            Log.w(TAG, "Download failed", e)
            onDownloadFailed(id)
        }
    }

    private fun onDownloadFailed(id: Long) {
        store.setState(id, State.DOWNLOAD_FAILED)
        store.message(id)?.let { notify(it) }
    }

    fun onDownloaded(id: Long, code: Int) {
        val file = pduFile("receive-$id")
        val pdu = if (code == Activity.RESULT_OK && file.exists()) Pdu.parse(file.readBytes()) else null
        file.delete()
        val row = store.message(id) ?: return
        val retrieved = pdu?.retrieveStatus.let { it == null || it == Pdu.STATUS_OK }
        if (pdu == null || pdu.type != Pdu.RETRIEVE_CONF || !retrieved) {
            Log.w(TAG, "Not received: result $code")
            return onDownloadFailed(id)
        }
        val txn = store.location(id)
        accept(row, pdu)
        if (txn != null) acknowledge(txn.first, txn.second, row.sub)
    }

    fun accept(row: Message, pdu: Pdu.Message) {
        val sender = pdu.from?.let { app.addresses.key(it) } ?: row.sender!!
        val own = ownKey(row.sub)
        val recipients = (pdu.to + pdu.cc).map { app.addresses.key(it) }.distinct()
        val others = recipients.filter { it != own && it != sender }
        // a single recipient can only be this phone, even if its number is unknown
        val thread = if (recipients.size <= 1 || others.isEmpty()) sender else (others + sender).distinct().sorted().joinToString(";")
        val visible = pdu.parts.filter { it.mime != "application/smil" }
        val (texts, files) = visible.partition { it.mime == "text/plain" }
        val body = (listOfNotNull(pdu.subject) + texts.map { it.text }).filter { it.isNotBlank() }.joinToString("\n")
        store.downloaded(row.id, thread, sender, body, files)
        store.message(row.id)?.let { notify(it) }
    }

    /** Without this, the notification is repeated by some carriers. */
    private fun acknowledge(location: String, txn: String, sub: Int) = try {
        val manager = sms(sub)
        val toLocation = manager.carrierConfigValues.getBoolean(SmsManager.MMS_CONFIG_NOTIFY_WAP_MMSC_ENABLED, false)
        val file = pduFile("ack").apply { writeBytes(Pdu.notifyResponse(txn)) }
        manager.sendMultimediaMessage(app, uri(file), if (toLocation) location else null, null, null)
    } catch (e: Exception) {
        Log.w(TAG, "Acknowledgement failed", e)
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    @Suppress("DEPRECATION")
    private fun ownKey(sub: Int): String? = try {
        val id = if (SubscriptionManager.isValidSubscriptionId(sub)) sub else SubscriptionManager.getDefaultSmsSubscriptionId()
        val number = if (Build.VERSION.SDK_INT >= 33) app.getSystemService(SubscriptionManager::class.java).getPhoneNumber(id)
        else app.getSystemService(TelephonyManager::class.java).createForSubscriptionId(id).line1Number
        number?.takeIf { it.isNotBlank() }?.let { app.addresses.key(it) }
    } catch (_: Exception) {
        null
    }

    // ---- notifications ----

    private fun notify(m: Message) {
        if (m.thread in app.visibleThreads) return
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val open = PendingIntent.getActivity(
            app, 0,
            Intent(app, MainActivity::class.java).setAction(MainActivity.OPEN).setData(Uri.fromParts("thread", m.thread, null)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = summary(app, m)
        val n = Notification.Builder(app, App.CHANNEL)
            .setSmallIcon(R.drawable.ic_foreground)
            .setContentTitle(app.currentDirectory().title(m.thread))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        app.getSystemService(NotificationManager::class.java).notify(m.thread, 0, n)
    }

    fun cancelNotifications(threads: Collection<String>) {
        val manager = app.getSystemService(NotificationManager::class.java)
        threads.forEach { manager.cancel(it, 0) }
    }

    companion object {
        const val AUTHORITY = "app.textlist.files"
        private const val TAG = "textlist"

        fun summary(context: Context, m: Message): String = when {
            m.state == State.SEND_FAILED -> context.getString(R.string.not_sent)
            m.state == State.DOWNLOAD_FAILED -> context.getString(R.string.not_received)
            m.body.isNotBlank() -> m.body
            else -> m.attachments.joinToString {
                context.getString(when (it.mime.substringBefore("/")) {
                    "image" -> R.string.picture
                    "video" -> R.string.video
                    else -> R.string.file
                })
            }
        }
    }
}
