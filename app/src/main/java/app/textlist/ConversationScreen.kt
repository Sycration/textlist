package app.textlist

import android.text.format.DateUtils
import android.util.Patterns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

@Composable
fun Header(title: String, model: Model) = Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
    BarButton(R.drawable.ic_back, R.string.back) { model.pop() }
    Text(title, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.headlineMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
fun ConversationScreen(model: Model, content: Content, thread: String) = Column(Modifier.fillMaxSize()) {
    val directory = content.directory
    val threads = remember(directory, thread) { directory.threadsOf(thread) }
    val messages = remember(content, threads) { content.messages.filter { it.thread in threads } }
    // opened at the first unread message, or at the newest one
    val list = rememberLazyListState(
        messages.indexOfFirst { it.unread }.let { if (it >= 0) it else messages.lastIndex }.coerceAtLeast(0)
    )

    LifecycleResumeEffect(threads) {
        model.app.openThreads += threads
        model.app.visibleThreads = threads.toSet()
        model.app.messaging.cancelNotifications(threads)
        onPauseOrDispose { model.app.visibleThreads = emptySet() }
    }

    // a message counts as read once its end was on the screen
    val latest by rememberUpdatedState(messages)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(threads) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow {
                val info = list.layoutInfo
                val seen = info.visibleItemsInfo.filter { it.offset + it.size <= info.viewportEndOffset }.map { it.key }.toSet()
                latest.filter { !it.read && it.state == State.RECEIVED && it.id in seen }.map { it.id }
            }.collect { if (it.isNotEmpty()) model.markRead(it) }
        }
    }

    var count by rememberSaveable { mutableIntStateOf(-1) }
    LaunchedEffect(messages.size) {
        val atEnd = (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= count - 1
        if (count in 0..<messages.size && (atEnd || messages.last().sender == null)) list.animateScrollToItem(messages.lastIndex)
        count = messages.size
    }

    Header(directory.title(thread), model)
    LazyColumn(
        Modifier.weight(1f).fillMaxWidth(),
        state = list,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        items(messages, key = { it.id }) { MessageItem(model, directory, it, showSender = ";" in it.thread) }
    }

    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val last = messages.lastOrNull()
    val target = chosen ?: last?.thread ?: thread
    if (threads.size > 1) Row(
        Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        Arrangement.spacedBy(8.dp),
    ) {
        threads.forEach {
            FilterChip(it == target, { chosen = it }, { Text(model.app.addresses.display(it), style = MaterialTheme.typography.bodyMedium) })
        }
    }
    Composer(model, thread) { body, parts -> model.send(target, body, parts, last?.sub ?: -1) }
}

@Composable
private fun Composer(model: Model, thread: String, onSend: (String, List<Pdu.Part>) -> Unit) {
    val draft = model.drafts[thread].orEmpty()
    val staged = model.staged[thread].orEmpty()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { model.stage(thread, it) }
    staged.forEach { part ->
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(part.name.orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BarButton(R.drawable.ic_close, R.string.remove) { model.staged[thread] = staged - part }
        }
    }
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.Bottom) {
        BarButton(R.drawable.ic_attach, R.string.attach) { picker.launch("*/*") }
        TextField(
            draft, { model.drafts[thread] = it },
            Modifier.weight(1f),
            textStyle = MaterialTheme.typography.bodyLarge,
            maxLines = 5,
            shape = RoundedCornerShape(24.dp),
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
            colors = TextFieldDefaults.colors(
                focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
            ),
        )
        BarButton(R.drawable.ic_send, R.string.send, draft.isNotBlank() || staged.isNotEmpty()) {
            onSend(draft.trim(), staged)
            model.drafts.remove(thread)
            model.staged.remove(thread)
        }
    }
}

@Composable
fun MessageItem(model: Model, directory: Directory, m: Message, showSender: Boolean) = Row(
    Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    MessageContent(model, directory, m, showSender, Modifier.weight(1f))
    if (m.state == State.RECEIVED || m.state == State.SENT) SaveButton(m.saved) { model.toggleSaved(m) }
}

@Composable
private fun MessageContent(model: Model, directory: Directory, m: Message, showSender: Boolean, modifier: Modifier) {
    val own = m.sender == null
    Column(modifier, Arrangement.spacedBy(10.dp)) {
        if (showSender && m.sender != null) Text(
            directory.name(m.sender), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
        )
        m.attachments.forEachIndexed { i, a -> AttachmentItem(model, a) { model.push(Screen.Viewer(m.id, i)) } }
        if (m.body.isNotEmpty()) SelectionContainer(
            if (own) Modifier.align(Alignment.End).padding(start = 48.dp)
                .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(20.dp)).padding(16.dp, 10.dp)
            else Modifier
        ) { Text(remember(m.body) { linked(m.body) }, style = MaterialTheme.typography.bodyLarge) }
        when (m.state) {
            State.SENDING, State.DOWNLOADING -> LinearProgressIndicator(Modifier.fillMaxWidth())
            State.SEND_FAILED, State.DOWNLOAD_FAILED -> {
                Text(
                    stringResource(if (own) R.string.not_sent else R.string.not_received),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button({ model.retry(m) }) { Text(stringResource(R.string.retry)) }
                    OutlinedButton({ model.delete(m) }) { Text(stringResource(R.string.delete)) }
                }
            }
            State.RECEIVED, State.SENT ->
                Text(
                    DateUtils.formatDateTime(
                        LocalContext.current, m.time,
                        DateUtils.FORMAT_SHOW_TIME or if (DateUtils.isToday(m.time)) 0 else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL,
                    ),
                    if (own) Modifier.align(Alignment.End) else Modifier,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
        }
    }
}

@Composable
private fun SaveButton(saved: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    FilledIconButton(
        onClick,
        Modifier.size(64.dp),
        shape = RoundedCornerShape(20.dp),
        colors = if (saved) IconButtonDefaults.filledIconButtonColors(colors.primary, colors.onPrimary)
        else IconButtonDefaults.filledIconButtonColors(colors.primaryContainer, colors.onPrimaryContainer),
    ) {
        Icon(
            painterResource(if (saved) R.drawable.ic_bookmark else R.drawable.ic_bookmark_outline),
            stringResource(if (saved) R.string.saved else R.string.save),
            Modifier.size(32.dp),
        )
    }
}

@Composable
private fun AttachmentItem(model: Model, a: Attachment, onView: () -> Unit) {
    val context = LocalContext.current
    when (a.mime.substringBefore('/')) {
        "image" -> Picture(a.file, Modifier.fillMaxWidth().heightIn(max = 420.dp).clickable(onClickLabel = stringResource(R.string.open), onClick = onView))
        "video" -> VideoPreview(a.file, Modifier.fillMaxWidth().heightIn(max = 420.dp).clickable(onClickLabel = stringResource(R.string.play), onClick = onView))
        else -> Row(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(16.dp))
                .clickable(onClickLabel = stringResource(R.string.open)) { model.openExternally(context, a) }.padding(16.dp),
            Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_file), null, Modifier.size(28.scaled))
            Text(a.name, style = MaterialTheme.typography.bodyLarge)
        }
    }
    DownloadButton { model.download(a) }
}

@Composable
fun DownloadButton(onClick: () -> Unit) = OutlinedButton(onClick, Modifier.heightIn(min = 56.dp)) {
    Icon(painterResource(R.drawable.ic_download), null, Modifier.size(24.scaled))
    Spacer(Modifier.width(8.dp))
    Text(stringResource(R.string.download))
}

private fun linked(text: String): AnnotatedString = buildAnnotatedString {
    append(text)
    val style = TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline))
    val m = Patterns.WEB_URL.matcher(text)
    while (m.find()) {
        val url = m.group()
        addLink(LinkAnnotation.Url(if ("://" in url) url else "https://$url", style), m.start(), m.end())
    }
}

@Composable
fun SavedScreen(model: Model, content: Content) = Column(Modifier.fillMaxSize()) {
    val messages = remember(content) { content.messages.filter { it.saved || it.filed }.asReversed() }
    Header(stringResource(R.string.saved), model)
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(36.dp),
    ) {
        items(messages, key = { it.id }) { m ->
            Column {
                Text(
                    content.directory.title(m.thread),
                    Modifier.fillMaxWidth().clickable { model.push(Screen.Conversation(m.thread)) }.padding(vertical = 8.dp),
                    style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary,
                )
                MessageItem(model, content.directory, m, showSender = ";" in m.thread)
            }
        }
    }
}
