package de.schusterimweb.voicechat.ui.chat

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.schusterimweb.voicechat.ChatViewModel
import de.schusterimweb.voicechat.R
import de.schusterimweb.voicechat.data.ChatMessage
import androidx.compose.ui.unit.Dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** Shared client for chart image fetches (one instance for the whole app run). */
private val chartHttp = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .build()

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    onOpenSettings: () -> Unit
) {
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val isListening by viewModel.isListening.collectAsStateWithLifecycle()
    val partialText by viewModel.partialText.collectAsStateWithLifecycle()
    val isSending by viewModel.isSending.collectAsStateWithLifecycle()
    val speechError by viewModel.speechError.collectAsStateWithLifecycle()
    val speechStatus by viewModel.speechStatus.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val ttsEnabled = settings.ttsEnabled
    // Auth headers for chart image fetches (same credentials as the REST calls)
    val authHeaders = remember(settings.apiToken, settings.username, settings.password) {
        buildMap {
            if (settings.apiToken.isNotBlank()) {
                put("X-OpenHAB-Token", settings.apiToken)
                put("Authorization", "Bearer ${settings.apiToken}")
            }
            if (settings.username.isNotBlank()) {
                val credentials = okhttp3.Credentials.basic(settings.username, settings.password)
                put("Authorization", credentials)
            }
        }
    }

    val context = LocalContext.current
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) viewModel.onMicClick()
    }

    val listState = rememberLazyListState()

    // Currently opened fullscreen chart URL (null = closed). rememberSaveable:
    // survives configuration changes (rotation) - the viewer stays open.
    var fullscreenChart by rememberSaveable { mutableStateOf<String?>(null) }

    // Scroll so the BOTTOM of the last item is visible. Plain animateScrollToItem
    // aligns the item's TOP with the viewport top - a tall last item (chart bubble)
    // would have its bottom cut off behind the input bar.
    suspend fun scrollLastItemToBottom() {
        if (messages.isEmpty()) return
        val info = listState.layoutInfo
        val last = info.visibleItemsInfo.lastOrNull() ?: return
        val overflow = (last.offset + last.size) - info.viewportEndOffset
        if (overflow > 0) {
            listState.animateScrollToItem(last.index, scrollOffset = overflow)
        } else {
            listState.animateScrollToItem(last.index)
        }
    }

    // Re-scroll when a message arrives and again after a chart image loaded
    // (the bubble grows asynchronously by the image height).
    var chartScrollTick by remember { mutableStateOf(0) }
    LaunchedEffect(messages.size, isSending, chartScrollTick) {
        scrollLastItemToBottom()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge)
                        Text(
                            text = if (settings.serverUrl.isBlank()) stringResource(R.string.server_not_configured) else settings.serverUrl,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.saveSettings(viewModel.settings.value.copy(ttsEnabled = !ttsEnabled)) }) {
                        Icon(
                            imageVector = if (ttsEnabled) Icons.Filled.VolumeUp else Icons.Filled.VolumeOff,
                            contentDescription = if (ttsEnabled) stringResource(R.string.cd_tts_off) else stringResource(R.string.cd_tts_on)
                        )
                    }
                    IconButton(onClick = { viewModel.clearChat() }) {
                        Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.cd_clear_chat))
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.cd_settings))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface
                )
            )
        },
        bottomBar = {
            ChatInputBar(
                viewModel = viewModel,
                isListening = isListening,
                partialText = partialText,
                isSending = isSending,
                speechError = speechError,
                speechStatus = speechStatus,
                onMicClick = {
                    val granted = ContextCompat.checkSelfPermission(
                        context, Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    if (granted) viewModel.onMicClick()
                    else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            )
        }
    ) { padding ->
        // IMPORTANT: no extra imePadding() here - the bottomBar (ChatInputBar)
        // already carries the safeDrawing bottom inset (max(nav bar, keyboard)).
        // Scaffold forwards its height via `padding`; a second imePadding
        // would shrink the list twice.
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(messages, key = { it.id }) { message ->
                MessageBubble(
                    message,
                    authHeaders,
                    onChartLoaded = { chartScrollTick++ },
                    onChartClick = { fullscreenChart = it }
                )
            }
            if (isSending) {
                item(key = "typing") { TypingIndicator() }
            }
        }
    }

    // Fullscreen chart viewer (tap on the bubble image)
    fullscreenChart?.let { url ->
        ChartFullscreen(
            url = url,
            headers = authHeaders,
            onDismiss = { fullscreenChart = null }
        )
    }
}

@Composable
private fun MessageBubble(
    message: ChatMessage,
    authHeaders: Map<String, String>,
    onChartLoaded: () -> Unit = {},
    onChartClick: (String) -> Unit = {}
) {
    val timeFormat = remember(message.id) { SimpleDateFormat("HH:mm", Locale.getDefault()) }

    when (message.role) {
        ChatMessage.Role.SYSTEM -> {
            Text(
                text = message.text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
            )
        }
        ChatMessage.Role.USER -> Bubble(
            text = message.text,
            time = timeFormat.format(Date(message.timestamp)),
            container = MaterialTheme.colorScheme.primaryContainer,
            content = MaterialTheme.colorScheme.onPrimaryContainer,
            alignEnd = true
        )
        ChatMessage.Role.ASSISTANT -> Bubble(
            text = message.text,
            time = timeFormat.format(Date(message.timestamp)),
            container = MaterialTheme.colorScheme.surfaceVariant,
            content = MaterialTheme.colorScheme.onSurfaceVariant,
            alignEnd = false,
            markdown = true,
            // Chart bubbles may use (nearly) the full screen width
            maxWidth = if (message.chartUrl != null) 380.dp else 340.dp,
            chartUrl = message.chartUrl,
            authHeaders = authHeaders,
            onChartLoaded = onChartLoaded,
            onChartClick = onChartClick
        )
    }
}

@Composable
private fun Bubble(
    text: String,
    time: String,
    container: androidx.compose.ui.graphics.Color,
    content: androidx.compose.ui.graphics.Color,
    alignEnd: Boolean,
    markdown: Boolean = false,
    maxWidth: Dp = 300.dp,
    chartUrl: String? = null,
    authHeaders: Map<String, String> = emptyMap(),
    onChartLoaded: () -> Unit = {},
    onChartClick: (String) -> Unit = {}
) {
    val context = LocalContext.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (alignEnd) Arrangement.End else Arrangement.Start
    ) {
        Surface(
            shape = RoundedCornerShape(
                topStart = 18.dp,
                topEnd = 18.dp,
                bottomStart = if (alignEnd) 18.dp else 4.dp,
                bottomEnd = if (alignEnd) 4.dp else 18.dp
            ),
            color = container,
            // Long-press copies the raw text of the message to the clipboard
            // (also works with Markdown rendering, where text selection
            //  via the renderer is not reliable).
            modifier = Modifier
                .widthIn(max = maxWidth)
                .combinedClickable(
                    onClick = {},
                    onLongClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                            as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("openHAB chat", text))
                        Toast.makeText(
                            context,
                            context.getString(R.string.msg_copied),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                )
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                if (markdown) {
                    MarkdownMessage(text, content)
                } else {
                    Text(text, color = content, style = MaterialTheme.typography.bodyLarge)
                }
                if (chartUrl != null) {
                    Spacer(Modifier.height(8.dp))
                    ChartImage(
                        url = chartUrl,
                        headers = authHeaders,
                        onClick = { onChartClick(chartUrl) },
                        onLoaded = onChartLoaded
                    )
                }
                Text(
                    time,
                    style = MaterialTheme.typography.labelSmall,
                    color = content.copy(alpha = 0.6f),
                    modifier = Modifier.align(Alignment.End)
                )
            }
        }
    }
}

/**
 * Renders a chart PNG (openHAB classic chart servlet) inside the chat bubble.
 * Loads the image once per URL with the configured auth headers; shows a
 * spinner while loading and a compact error note if the fetch fails.
 * [onLoaded] fires after the bitmap arrived: the bubble just grew, so the
 * caller must re-scroll to the bottom (the chart would otherwise stay cut
 * off behind the input bar). [onClick] opens the fullscreen viewer.
 */
@Composable
private fun ChartImage(
    url: String,
    headers: Map<String, String>,
    onClick: () -> Unit = {},
    onLoaded: () -> Unit = {}
) {
    var bitmap by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(url) { mutableStateOf(false) }

    LaunchedEffect(url) {
        val loaded = ChartBitmaps.load(url, headers)
        when {
            loaded != null -> {
                bitmap = loaded
                onLoaded()
            }
            else -> failed = true
        }
    }

    when {
        bitmap != null -> Image(
            bitmap = bitmap!!,
            contentDescription = stringResource(R.string.cd_chart),
            contentScale = ContentScale.FillWidth,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(bitmap!!.width.toFloat() / bitmap!!.height)
                .clickable(onClick = onClick)
        )
        failed -> Text(
            stringResource(R.string.chart_failed),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
        else -> CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            strokeWidth = 2.dp
        )
    }
}

/**
 * Loads and caches chart bitmaps (shared by the chat bubble and the fullscreen
 * viewer). The classic chart servlet defaults to a small 480x240 PNG - a larger
 * size (w/h params) is requested unless the URL already carries size parameters.
 */
private object ChartBitmaps {
    private val cache = mutableMapOf<String, ImageBitmap>()

    private fun fetchUrlOf(url: String) =
        if (url.contains("w=")) url else url + "&w=1000&h=500"

    suspend fun load(url: String, headers: Map<String, String>): ImageBitmap? =
        withContext(Dispatchers.IO) {
            val key = fetchUrlOf(url)
            cache[key]?.let { return@withContext it }
            val loaded = runCatching {
                val builder = Request.Builder().url(key)
                headers.forEach { (k, v) -> builder.header(k, v) }
                chartHttp.newCall(builder.build()).execute().use { response ->
                    if (!response.isSuccessful) return@runCatching null
                    val bytes = response.body?.bytes() ?: return@runCatching null
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }
            }.getOrNull()
            loaded?.also { cache[key] = it }
        }
}

/**
 * Fullscreen chart viewer: opens on tap on the bubble image, supports
 * pinch-zoom (1x-6x) and panning while zoomed; a tap closes it.
 */
@Composable
private fun ChartFullscreen(url: String, headers: Map<String, String>, onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        var bitmap by remember(url) { mutableStateOf<ImageBitmap?>(null) }
        LaunchedEffect(url) { bitmap = ChartBitmaps.load(url, headers) }

        var scale by remember { mutableFloatStateOf(1f) }
        var offset by remember { mutableStateOf(Offset.Zero) }
        val transformable = rememberTransformableState { zoomChange, panChange, _ ->
            scale = (scale * zoomChange).coerceIn(1f, 6f)
            offset += panChange
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .transformable(transformable)
                .pointerInput(Unit) {
                    detectTapGestures(onTap = { onDismiss() })
                }
        ) {
            val bmp = bitmap
            if (bmp == null) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            } else {
                Image(
                    bitmap = bmp,
                    contentDescription = stringResource(R.string.cd_chart),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        }
                )
                Text(
                    stringResource(R.string.chart_fullscreen_hint),
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 24.dp)
                )
            }
        }
    }
}

@Composable
private fun TypingIndicator() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 4.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 18.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    stringResource(R.string.typing_indicator),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ChatInputBar(
    viewModel: ChatViewModel,
    isListening: Boolean,
    partialText: String,
    isSending: Boolean,
    speechError: String?,
    speechStatus: String?,
    onMicClick: () -> Unit
) {
    var input by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf("") }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 3.dp,
        // Keyboard handling (edge-to-edge): safeDrawing bottom = max(nav bar, IME).
        // With the keyboard open the input bar lifts above the keyboard without
        // double-counting the nav bar and IME insets
        // (which would happen with navigationBarsPadding() + imePadding()).
        modifier = Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
            .padding(bottom = 6.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (speechStatus != null) {
                // Non-blocking status (e.g. offline model download progress)
                Text(
                    text = speechStatus,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
            if (speechError != null) {
                Text(
                    text = speechError,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                OutlinedTextField(
                    value = if (isListening && partialText.isNotBlank()) partialText else input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(
                            when {
                                isListening -> stringResource(R.string.placeholder_listening)
                                isSending -> stringResource(R.string.placeholder_waiting)
                                else -> stringResource(R.string.placeholder_input)
                            }
                        )
                    },
                    shape = RoundedCornerShape(24.dp),
                    maxLines = 4,
                    readOnly = isListening
                )

                Spacer(Modifier.width(8.dp))

                MicButton(
                    isListening = isListening,
                    enabled = !isSending,
                    onClick = onMicClick
                )

                Spacer(Modifier.width(4.dp))

                androidx.compose.material3.FilledIconButton(
                    onClick = {
                        val text = input.trim()
                        if (text.isNotEmpty()) {
                            input = ""
                            viewModel.sendText(text)
                        }
                    },
                    enabled = !isSending && input.isNotBlank() && !isListening,
                    modifier = Modifier.size(56.dp),
                    shape = CircleShape,
                    colors = androidx.compose.material3.IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Icon(Icons.Filled.Send, contentDescription = stringResource(R.string.cd_send))
                }
            }
        }
    }
}

@Composable
private fun MicButton(isListening: Boolean, enabled: Boolean, onClick: () -> Unit) {
    // Only create the pulse animation while actually listening: otherwise the infinite
    // transition keeps the Compose FrameClock loop running forever and
    // Robolectric tests (ShadowPausedLooper.idle) never reach the idle state.
    // Also correct in production: the pulse is only visible while actively listening.
    if (isListening) {
        val transition = rememberInfiniteTransition(label = "micPulse")
        val scale by transition.animateFloat(
            initialValue = 1f,
            targetValue = 1.12f,
            animationSpec = infiniteRepeatable(tween(600), RepeatMode.Reverse),
            label = "scale"
        )
        MicButtonContent(isListening, enabled, scale, onClick)
    } else {
        MicButtonContent(isListening, enabled, 1f, onClick)
    }
}

@Composable
private fun MicButtonContent(
    isListening: Boolean,
    enabled: Boolean,
    scale: Float,
    onClick: () -> Unit
) {
    androidx.compose.material3.FilledIconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .size(56.dp)
            .scale(scale),
        shape = CircleShape,
        colors = androidx.compose.material3.IconButtonDefaults.filledIconButtonColors(
            containerColor = if (isListening) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.primary,
            contentColor = if (isListening) MaterialTheme.colorScheme.onError
            else MaterialTheme.colorScheme.onPrimary,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Icon(
            imageVector = if (isListening) Icons.Filled.Stop else Icons.Filled.Mic,
            contentDescription = if (isListening) stringResource(R.string.cd_stop_listening) else stringResource(R.string.cd_speak),
            modifier = Modifier.alpha(if (enabled) 1f else 0.5f)
        )
    }
}
