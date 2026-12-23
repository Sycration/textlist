package app.textlist

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import kotlin.math.exp

private sealed interface Row {
    val section: String
    data class Letter(override val section: String) : Row
    data class Person(val entry: Entry) : Row { override val section get() = entry.section }
}

private class Section(val label: String, val firstRow: Int, val unread: Boolean)

@Composable
fun ContactsScreen(model: Model, content: Content) = Column(Modifier.fillMaxSize()) {
    val rows = remember(content.entries) {
        content.entries.groupBy { it.section }.flatMap { (s, e) -> listOf(Row.Letter(s)) + e.map { Row.Person(it) } }
    }
    val sections = remember(rows) {
        rows.mapIndexedNotNull { i, r ->
            if (r is Row.Letter) Section(r.section, i, content.entries.any { it.section == r.section && it.unread > 0 }) else null
        }
    }
    val list = rememberLazyListState()
    var active by remember { mutableStateOf<String?>(null) }

    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        // with this much space around the list, every section can be brought to the same height
        val top = maxHeight * 0.3f
        LazyColumn(
            Modifier.fillMaxSize(),
            state = list,
            contentPadding = PaddingValues(top = top, bottom = maxHeight * 0.6f, end = 56.dp),
        ) {
            itemsIndexed(rows, key = { _, r -> if (r is Row.Person) r.entry.threads.first() + r.entry.name else "§" + r.section }) { _, row ->
                val alpha by animateFloatAsState(if (active == null || active == row.section) 1f else 0.15f)
                Box(Modifier.graphicsLayer { this.alpha = alpha }) {
                    when (row) {
                        is Row.Letter -> Text(
                            row.section,
                            Modifier.padding(start = 24.dp, top = 16.dp, bottom = 4.dp),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        is Row.Person -> Person(row.entry) {
                            model.push(Screen.Conversation(row.entry.preview?.thread ?: row.entry.threads.first()))
                        }
                    }
                }
            }
        }
        Rail(sections, maxHeight, Modifier.align(Alignment.CenterEnd)) { section ->
            active = section?.label
            // requestScrollToItem also ends a running fling
            if (section != null) list.requestScrollToItem(section.firstRow)
        }
    }
    BottomBar(model)
}

@Composable
private fun Person(entry: Entry, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 10.dp),
    Arrangement.spacedBy(16.dp),
    Alignment.CenterVertically,
) {
    val unread = entry.unread > 0
    Avatar(entry)
    Column {
        Text(
            entry.name,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = if (unread) FontWeight.Bold else FontWeight.Normal,
            color = if (unread) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        entry.preview?.let {
            Text(
                Messaging.summary(LocalContext.current, it),
                style = MaterialTheme.typography.bodyMedium,
                color = if (it.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun Avatar(entry: Entry) = Box(
    Modifier.size(min(44.scaled, 72.dp)).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer)
        .clearAndSetSemantics { },
    Alignment.Center,
) {
    if (entry.photo != null) ContactPhoto(entry.photo)
    else Text(
        entry.name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "#",
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
    )
}

/**
 * The alphabet at the edge of the screen. While it is touched, the letters are displaced
 * in a wave around the finger, and [onSection] is called with the section at that height.
 */
@Composable
private fun Rail(sections: List<Section>, height: Dp, modifier: Modifier, onSection: (Section?) -> Unit) {
    if (sections.isEmpty()) return
    val view = LocalView.current
    val density = LocalDensity.current
    val scale = LocalTextScale.current
    val cell = min(height * 0.94f / sections.size, 32.dp * scale)
    val font = with(density) { min(cell * 0.72f, 15.dp * scale).toSp() }
    var touched by remember { mutableStateOf(false) }
    var y by remember { mutableFloatStateOf(0f) }
    val amount by animateFloatAsState(
        if (touched) 1f else 0f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow)
    )
    val current by rememberUpdatedState(sections)
    val callback by rememberUpdatedState(onSection)

    Column(
        modifier.width(64.dp).clearAndSetSemantics { }.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                var last: String? = null
                fun move(position: Float) {
                    y = position
                    val i = (position / size.height * current.size).toInt().coerceIn(current.indices)
                    val section = current[i]
                    if (section.label != last) {
                        last = section.label
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        callback(section)
                    }
                }
                touched = true
                try {
                    move(down.position.y)
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        change.consume()
                        move(change.position.y)
                    }
                } finally {
                    touched = false
                    callback(null)
                }
            }
        },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        sections.forEachIndexed { i, s ->
            Box(
                Modifier.height(cell).fillMaxWidth().graphicsLayer {
                    val distance = (y - (i + 0.5f) * cell.toPx()) / 72.dp.toPx()
                    val wave = amount * exp(-distance * distance)
                    translationX = -wave * 76.dp.toPx()
                    scaleX = 1 + wave * 1.1f
                    scaleY = scaleX
                },
                Alignment.Center,
            ) {
                Text(
                    s.label,
                    fontSize = font, lineHeight = font, maxLines = 1,
                    fontWeight = if (s.unread) FontWeight.Black else FontWeight.Medium,
                    color = if (s.unread) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
fun BottomBar(model: Model) = Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
    BarButton(R.drawable.ic_bookmark, R.string.saved) { model.push(Screen.Saved) }
    BarButton(R.drawable.ic_dialpad, R.string.new_number) { model.push(Screen.NewNumber) }
    BarButton(R.drawable.ic_text_size, R.string.text_size) { model.push(Screen.TextSize) }
}

@Composable
fun BarButton(icon: Int, description: Int, enabled: Boolean = true, onClick: () -> Unit) =
    IconButton(onClick, Modifier.size(max(min(48.scaled, 80.dp), 48.dp)), enabled) {
        Icon(painterResource(icon), stringResource(description), Modifier.size(min(26.scaled, 48.dp)))
    }

private fun max(a: Dp, b: Dp) = if (a > b) a else b
