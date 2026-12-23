package app.textlist

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface Screen {
    data object Contacts : Screen
    data object Saved : Screen
    data object TextSize : Screen
    data object NewNumber : Screen
    data class Conversation(val thread: String) : Screen
    data class Viewer(val message: Long, val index: Int) : Screen
}

class Content(val directory: Directory, val messages: List<Message>, val entries: List<Entry>)

class Model(application: Application, private val state: SavedStateHandle) : AndroidViewModel(application) {
    val app = application as App
    private val preferences = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    val stack = mutableStateListOf<Screen>(Screen.Contacts)
    val drafts = mutableStateMapOf<String, String>()
    val staged = mutableStateMapOf<String, List<Pdu.Part>>()

    var textScale by mutableFloatStateOf(preferences.getFloat("textScale", 1.2f))
        private set

    val content = combine(app.store.version, app.directory.filterNotNull()) { _, directory ->
        val messages = app.store.messages()
        Content(directory, messages, directory.entries(messages))
    }
        .conflate()
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        state.get<String>("thread")?.let { stack += Screen.Conversation(it) }
        settle()
    }

    /** Called after every navigation: whatever was read and is no longer open is deleted. */
    private fun settle() {
        val open = stack.filterIsInstance<Screen.Conversation>().map { it.thread }
        state["thread"] = open.lastOrNull()
        app.savedOpen = Screen.Saved in stack
        // before the contacts are loaded, only the thread itself is known
        val threads = app.directory.value?.let { d -> open.flatMap { d.threadsOf(it) + it } } ?: open
        app.openThreads = threads.toSet()
        if (app.directory.value != null || open.isEmpty()) app.scope.launch { app.purge() }
    }

    fun push(screen: Screen) {
        if (stack.last() == screen) return
        stack += screen
        settle()
    }

    fun pop() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
        settle()
    }

    fun openThread(thread: String, draft: String? = null) {
        stack.clear()
        stack += Screen.Contacts
        stack += Screen.Conversation(thread)
        if (!draft.isNullOrEmpty()) drafts[thread] = draft
        settle()
    }

    fun changeTextScale(value: Float) {
        textScale = value
        preferences.edit().putFloat("textScale", value).apply()
    }

    private fun work(block: suspend () -> Unit) { app.scope.launch { block() } }

    fun markRead(ids: List<Long>) = work { app.store.markRead(ids) }

    fun toggleSaved(m: Message) = work {
        app.store.markRead(listOf(m.id))
        app.store.setSaved(m.id, !m.saved)
    }

    fun delete(m: Message) = work { app.store.delete(m.id) }

    fun retry(m: Message) = work { if (m.sender == null) app.messaging.transmit(m.id) else app.messaging.download(m.id) }

    fun send(thread: String, body: String, parts: List<Pdu.Part>, sub: Int) = work { app.messaging.send(thread, body, parts, sub) }

    fun stage(thread: String, uris: List<Uri>) = viewModelScope.launch {
        for (uri in uris) try {
            val part = withContext(Dispatchers.IO) { app.messaging.prepare(uri) }
            staged[thread] = staged[thread].orEmpty() + part
        } catch (_: Exception) {
            toast(R.string.too_large)
        }
    }

    private fun toast(text: Int) = Toast.makeText(app, text, Toast.LENGTH_SHORT).show()

    fun download(a: Attachment) = viewModelScope.launch {
        val ok = withContext(Dispatchers.IO) {
            val resolver = app.contentResolver
            val uri = try {
                resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, a.name)
                    put(MediaStore.Downloads.MIME_TYPE, a.mime)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                })!!
            } catch (_: Exception) { return@withContext false }
            try {
                resolver.openOutputStream(uri)!!.use { out -> a.file.inputStream().use { it.copyTo(out) } }
                resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                true
            } catch (_: Exception) {
                resolver.delete(uri, null, null)
                false
            }
        }
        toast(if (ok) R.string.downloaded else R.string.download_failed)
    }

    fun openExternally(context: Context, a: Attachment) {
        val uri = FileProvider.getUriForFile(app, Messaging.AUTHORITY, a.file)
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, a.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) {
            toast(R.string.no_app)
        }
    }
}
