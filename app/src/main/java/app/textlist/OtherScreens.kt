package app.textlist

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.widget.ImageView
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max

private fun decode(source: ImageDecoder.Source, edge: Int): Drawable? = try {
    ImageDecoder.decodeDrawable(source) { d, info, _ ->
        val scale = edge.toFloat() / max(info.size.width, info.size.height)
        if (scale < 1) d.setTargetSize(max(1, (info.size.width * scale).toInt()), max(1, (info.size.height * scale).toInt()))
    }
} catch (_: Exception) {
    null
}

@Composable
private fun DrawableView(drawable: Drawable, modifier: Modifier, type: ImageView.ScaleType) = AndroidView(
    { ImageView(it) }, modifier,
    update = {
        it.scaleType = type
        if (it.drawable !== drawable) it.setImageDrawable(drawable)
        (drawable as? Animatable)?.start()
    },
)

@Composable
fun ContactPhoto(uri: String) {
    val context = LocalContext.current
    val photo by produceState<Drawable?>(null, uri) {
        value = withContext(Dispatchers.IO) { decode(ImageDecoder.createSource(context.contentResolver, Uri.parse(uri)), 256) }
    }
    photo?.let { DrawableView(it, Modifier.fillMaxSize(), ImageView.ScaleType.CENTER_CROP) }
}

/** Animated formats are played. */
@Composable
fun Picture(file: File, modifier: Modifier, edge: Int = 1440, fill: Boolean = false) {
    // null while loading, failure if the format is not supported
    val image by produceState<Result<Drawable>?>(null, file) {
        value = withContext(Dispatchers.IO) { runCatching { decode(ImageDecoder.createSource(file), edge)!! } }
    }
    val description = stringResource(R.string.picture)
    val drawable = image?.getOrNull()
    when {
        drawable != null -> {
            val ratio = drawable.intrinsicWidth.toFloat() / max(1, drawable.intrinsicHeight)
            val sized = if (fill) modifier.fillMaxSize() else modifier.aspectRatio(ratio.coerceAtLeast(0.05f), matchHeightConstraintsFirst = ratio < 1)
            DrawableView(drawable, sized.semantics { contentDescription = description }, ImageView.ScaleType.FIT_CENTER)
        }
        image != null -> Text(file.name, modifier, style = MaterialTheme.typography.bodyLarge)
        else -> Spacer(modifier.height(240.dp))
    }
}

@Composable
fun VideoPreview(file: File, modifier: Modifier) {
    val frame by produceState<Bitmap?>(null, file) {
        value = withContext(Dispatchers.IO) {
            val r = MediaMetadataRetriever()
            try { r.setDataSource(file.path); r.getFrameAtTime(0) } catch (_: Exception) { null } finally { r.release() }
        }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant).heightIn(min = 200.dp), Alignment.Center) {
        frame?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth) }
        Icon(
            painterResource(R.drawable.ic_play), stringResource(R.string.video),
            Modifier.size(80.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape).padding(14.dp),
            tint = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    }
}

@Composable
fun ViewerScreen(model: Model, content: Content, screen: Screen.Viewer) = Column(Modifier.fillMaxSize()) {
    val a = content.messages.firstOrNull { it.id == screen.message }?.attachments?.getOrNull(screen.index)
    if (a == null) {
        LaunchedEffect(Unit) { model.pop() }
        return@Column
    }
    Header("", model)
    Box(Modifier.weight(1f).fillMaxWidth().clipToBounds(), Alignment.Center) {
        if (a.mime.startsWith("video/")) Video(a.file) else Zoomable { Picture(a.file, it, edge = 4096, fill = true) }
    }
    Box(Modifier.fillMaxWidth().padding(12.dp), Alignment.Center) { DownloadButton { model.download(a) } }
}

@Composable
private fun Zoomable(content: @Composable (Modifier) -> Unit) {
    var zoom by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val state = rememberTransformableState { change, pan, _ ->
        zoom = (zoom * change).coerceIn(1f, 8f)
        val x = size.width * (zoom - 1) / 2
        val y = size.height * (zoom - 1) / 2
        offset = Offset((offset.x + pan.x).coerceIn(-x, x), (offset.y + pan.y).coerceIn(-y, y))
    }
    Box(
        Modifier.fillMaxSize().onSizeChanged { size = it }.transformable(state).pointerInput(Unit) {
            detectTapGestures(onDoubleTap = { zoom = if (zoom > 1f) 1f else 3f; offset = Offset.Zero })
        }
    ) {
        content(Modifier.graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = offset.x; translationY = offset.y })
    }
}

@Composable
private fun Video(file: File) = AndroidView(
    { context ->
        VideoView(context).apply {
            setMediaController(MediaController(context).also { it.setAnchorView(this) })
            setVideoPath(file.path)
            start()
        }
    },
    Modifier.fillMaxWidth(),
    onRelease = { it.stopPlayback() },
)

@Composable
fun TextSizeScreen(model: Model) = Column(Modifier.fillMaxSize()) {
    Header(stringResource(R.string.text_size), model)
    Box(Modifier.weight(1f).padding(24.dp), Alignment.Center) {
        Text(stringResource(R.string.sample), style = MaterialTheme.typography.bodyLarge)
    }
    val description = stringResource(R.string.text_size)
    Slider(
        model.textScale, { model.changeTextScale(it) },
        Modifier.padding(32.dp).semantics { contentDescription = description },
        valueRange = 0.7f..3f,
    )
}

@Composable
fun NewNumberScreen(model: Model) = Column(Modifier.fillMaxSize()) {
    var number by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val valid = number.count { it.isDigit() } >= 3
    fun open() { if (valid) model.openThread(model.app.addresses.key(number)) }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Header(stringResource(R.string.new_number), model)
    TextField(
        number, { number = it },
        Modifier.fillMaxWidth().padding(24.dp).focusRequester(focus),
        textStyle = MaterialTheme.typography.headlineMedium,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { open() }),
    )
    Button(::open, Modifier.fillMaxWidth().padding(horizontal = 24.dp).heightIn(min = 64.dp), enabled = valid) {
        Text(stringResource(R.string.open))
    }
}
