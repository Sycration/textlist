package app.textlist

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private val model by viewModels<Model>()
    private var isDefault by mutableStateOf(false)
    private var hasContacts by mutableStateOf(false)
    private var roleRefused = false
    private var contactsRefused = false

    private val roles by lazy { getSystemService(RoleManager::class.java) }

    private val requestRole = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refresh()
        roleRefused = !isDefault
        if (isDefault) requestMissingPermissions()
    }

    private val requestPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refresh()
        contactsRefused = !hasContacts
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handle(intent)
        setContent {
            Theme(model.textScale) {
                BackHandler(model.stack.size > 1) { model.pop() }
                val content by model.content.collectAsState()
                val saver = rememberSaveableStateHolder()
                val screen = model.stack.last()
                // scroll positions of closed screens are discarded
                val known = remember { mutableSetOf<String>() }
                LaunchedEffect(model.stack.toList()) {
                    val open = model.stack.map { it.toString() }.toSet()
                    (known - open).forEach { saver.removeState(it) }
                    known.clear()
                    known += open
                }
                Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                    val c = content ?: return@Box
                    saver.SaveableStateProvider(screen.toString()) {
                        when (screen) {
                            Screen.Contacts -> if (isDefault && hasContacts) ContactsScreen(model, c) else Setup()
                            Screen.Saved -> SavedScreen(model, c)
                            Screen.TextSize -> TextSizeScreen(model)
                            Screen.NewNumber -> NewNumberScreen(model)
                            is Screen.Conversation -> ConversationScreen(model, c, screen.thread)
                            is Screen.Viewer -> ViewerScreen(model, c, screen)
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Setup() = Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), Alignment.Center) {
            Button(::setUp, Modifier.fillMaxWidth().heightIn(min = 72.dp)) {
                Text(
                    stringResource(if (isDefault) R.string.allow_contacts else R.string.set_default),
                    style = MaterialTheme.typography.titleLarge,
                )
            }
        }
        BottomBar(model)
    }

    /** After a refusal, the system prompts are no longer shown and the system settings are opened instead. */
    private fun setUp() = when {
        !isDefault && roleRefused -> startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        !isDefault -> requestRole.launch(roles.createRequestRoleIntent(RoleManager.ROLE_SMS))
        contactsRefused -> startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        )
        else -> requestMissingPermissions()
    }

    private fun requestMissingPermissions() {
        val wanted = buildList {
            add(Manifest.permission.READ_CONTACTS)
            add(Manifest.permission.READ_PHONE_STATE)
            add(Manifest.permission.READ_PHONE_NUMBERS)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) requestPermissions.launch(wanted.toTypedArray())
    }

    private fun refresh() {
        isDefault = roles.isRoleHeld(RoleManager.ROLE_SMS)
        val granted = checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        if (granted && !hasContacts) model.app.reloadContacts()
        hasContacts = granted
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        val uri = intent.data ?: return
        when (intent.action) {
            OPEN -> model.openThread(uri.schemeSpecificPart)
            Intent.ACTION_SENDTO -> recipients(model.app, uri)?.let {
                val query = uri.encodedSchemeSpecificPart.substringAfter('?', "")
                val body = Uri.parse("x:/?$query").getQueryParameter("body")
                model.openThread(it, intent.getStringExtra("sms_body") ?: intent.getStringExtra(Intent.EXTRA_TEXT) ?: body)
            }
        }
    }

    companion object { const val OPEN = "app.textlist.OPEN" }
}
