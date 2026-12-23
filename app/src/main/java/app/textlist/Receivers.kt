package app.textlist

import android.app.IntentService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import kotlinx.coroutines.launch

private fun BroadcastReceiver.background(context: Context, block: App.() -> Unit) {
    val app = context.applicationContext as App
    val pending = goAsync()
    app.scope.launch { try { app.block() } finally { pending.finish() } }
}

private fun Intent.subscription() = getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, -1)

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)?.filterNotNull().orEmpty()
        if (parts.isEmpty()) return
        val from = parts[0].displayOriginatingAddress ?: "?"
        val body = parts.joinToString("") { it.displayMessageBody.orEmpty() }
        background(context) { messaging.onSms(from, body, intent.subscription()) }
    }
}

class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return
        val data = intent.getByteArrayExtra("data") ?: return
        background(context) { messaging.onMmsPush(data, intent.subscription()) }
    }
}

/** Results of transfers requested in [Messaging]. */
class ResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val id = intent.data?.schemeSpecificPart?.substringBefore("/")?.toLongOrNull() ?: return
        val code = resultCode
        background(context) {
            if (action == MMS_RECEIVED) messaging.onDownloaded(id, code)
            else messaging.onSent(action, id, code, intent.getByteArrayExtra(SmsManager.EXTRA_MMS_DATA))
        }
    }

    companion object {
        const val SMS_SENT = "sms-sent"
        const val MMS_SENT = "mms-sent"
        const val MMS_RECEIVED = "mms-received"
    }
}

/** Replies chosen while a call is declined. */
@Suppress("DEPRECATION")
class RespondService : IntentService("respond") {
    @Deprecated("Deprecated in Java")
    override fun onHandleIntent(intent: Intent?) {
        val app = application as App
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() } ?: return
        val thread = recipients(app, intent.data) ?: return
        app.messaging.send(thread, text, emptyList(), intent.subscription())
    }
}

/** The thread for an sms:, smsto:, mms: or mmsto: address. */
fun recipients(app: App, uri: Uri?): String? = uri?.schemeSpecificPart?.substringBefore("?")
    ?.split(",", ";")?.filter { it.isNotBlank() }?.map { app.addresses.key(it) }
    ?.distinct()?.sorted()?.joinToString(";")?.ifEmpty { null }
