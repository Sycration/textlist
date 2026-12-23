package app.textlist

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.provider.ContactsContract
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class App : Application() {
    val store by lazy { Store(this) }
    val addresses by lazy { Addresses(this) }
    val messaging by lazy { Messaging(this) }
    val directory = MutableStateFlow<Directory?>(null)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    /** Threads kept open in the interface; their messages are not deleted yet. */
    @Volatile var openThreads = emptySet<String>()
    @Volatile var savedOpen = false

    /** Threads currently on the screen; no notifications are shown for them. */
    @Volatile var visibleThreads = emptySet<String>()

    private var observing = false

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.messages), NotificationManager.IMPORTANCE_HIGH)
        )
        scope.launch { store.failStaleTransfers() }
        reloadContacts()
    }

    fun reloadContacts() {
        scope.launch {
            directory.value = Directory.load(this@App, addresses)
            if (!observing && directory.value!!.contacts.isNotEmpty()) {
                observing = true
                contentResolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true,
                    object : ContentObserver(Handler(Looper.getMainLooper())) {
                        override fun onChange(selfChange: Boolean) = reloadContacts()
                    })
            }
        }
    }

    /** Usable before the first load has finished, e.g. in a receiver. */
    fun currentDirectory() = directory.value ?: Directory.load(this, addresses)

    fun purge() {
        store.failStaleTransfers()
        store.purge(openThreads, savedOpen)
    }

    companion object { const val CHANNEL = "messages" }
}
