package dev.tvlink.ui

import android.view.KeyEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.tvlink.InstallState
import dev.tvlink.KeyMode
import dev.tvlink.TvLink
import dev.tvlink.TvSession
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private val APK_TYPES = arrayOf("application/vnd.android.package-archive", "application/octet-stream")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
/**
 * [reconnecting]: the connection dropped and is being restored automatically. The remote stays
 * on screen, dimmed and ignoring taps, under a "正在重连…" bar, instead of flashing away.
 */
fun RemoteScreen(
    session: TvSession,
    install: InstallState?,
    onMirror: () -> Unit,
    onOpenApps: () -> Unit,
    reconnecting: Boolean = false,
) {
    val pickApk = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(TvLink::installFromUri)
    }
    val keyMode by session.keyMode.collectAsState()
    // Most reconnects finish in well under a second; show nothing unless it takes longer, and then
    // only in the title's second line (no extra bar, so the layout never moves) plus a soft fade.
    var showReconnecting by remember { mutableStateOf(false) }
    LaunchedEffect(reconnecting) {
        if (reconnecting) {
            delay(RECONNECT_INDICATOR_DELAY_MS)
            showReconnecting = true
        } else {
            showReconnecting = false
        }
    }
    val contentAlpha by animateFloatAsState(if (showReconnecting) 0.45f else 1f, tween(250), label = "reconnect")
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            session.info.model,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (showReconnecting) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                CircularProgressIndicator(Modifier.size(10.dp), strokeWidth = 1.5.dp)
                                Text(
                                    "正在重连…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                )
                            }
                        } else {
                            Text(
                                // The dropped session's key mode is stale while reconnecting.
                                session.device.address + if (keyMode == KeyMode.Compat && !reconnecting) " · 兼容模式" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { pickApk.launch(APK_TYPES) }, enabled = !reconnecting) {
                        Icon(Icons.Default.Add, contentDescription = "安装 APK")
                    }
                    IconButton(onClick = TvLink::disconnect) { Icon(Icons.Default.Close, contentDescription = "断开") }
                    OverflowMenu(onOpenApps, session)
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).imePadding()
                .alpha(contentAlpha)
                .then(if (reconnecting) BlockTouches else Modifier)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            if (install != null) InstallCard(install)

            KeyRow {
                PowerKey()
                CircleButton(RemoteIcons.Touch, "触控", onClick = onMirror)
            }

            DPad()

            KeyRow {
                RoundKey(KeyEvent.KEYCODE_MENU, icon = Icons.Default.Menu, label = "菜单", hold = Hold.LongPress)
                RoundKey(KeyEvent.KEYCODE_HOME, icon = Icons.Default.Home, label = "主页", hold = Hold.LongPress)
                RoundKey(KeyEvent.KEYCODE_BACK, icon = Icons.AutoMirrored.Filled.ArrowBack, label = "返回", hold = Hold.LongPress)
            }

            // Volume and media keys, folded away until asked for.
            var moreKeys by rememberSaveable { mutableStateOf(false) }
            // One child of the spaced column, so the folded rows leave no gap behind.
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                AnimatedVisibility(moreKeys, enter = expandVertically(), exit = shrinkVertically()) {
                    // Same round keys and columns as 菜单 / 主页 / 返回 above.
                    Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        KeyRow {
                            RoundKey(KeyEvent.KEYCODE_VOLUME_DOWN, icon = RemoteIcons.VolumeDown, label = "音量 −", hold = Hold.Repeat)
                            RoundKey(KeyEvent.KEYCODE_VOLUME_MUTE, icon = RemoteIcons.VolumeOff, label = "静音")
                            RoundKey(KeyEvent.KEYCODE_VOLUME_UP, icon = RemoteIcons.VolumeUp, label = "音量 +", hold = Hold.Repeat)
                        }
                        KeyRow {
                            RoundKey(KeyEvent.KEYCODE_MEDIA_REWIND, icon = RemoteIcons.FastRewind, label = "快退", hold = Hold.Repeat)
                            RoundKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, icon = RemoteIcons.PlayPause, label = "播放/暂停")
                            RoundKey(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, icon = RemoteIcons.FastForward, label = "快进", hold = Hold.Repeat)
                        }
                    }
                }
                TextButton(onClick = { moreKeys = !moreKeys }) {
                    Text(if (moreKeys) "收起" else "展开")
                    Icon(
                        if (moreKeys) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        modifier = Modifier.padding(start = 4.dp).size(18.dp),
                    )
                }
            }

            if (!reconnecting) KeyboardStatus(session)
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun DPad() {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.size(264.dp)) {
        Box {
            ArrowKey(KeyEvent.KEYCODE_DPAD_UP, Icons.Default.KeyboardArrowUp, "上", Modifier.align(Alignment.TopCenter))
            ArrowKey(KeyEvent.KEYCODE_DPAD_DOWN, Icons.Default.KeyboardArrowDown, "下", Modifier.align(Alignment.BottomCenter))
            ArrowKey(KeyEvent.KEYCODE_DPAD_LEFT, Icons.AutoMirrored.Filled.KeyboardArrowLeft, "左", Modifier.align(Alignment.CenterStart))
            ArrowKey(KeyEvent.KEYCODE_DPAD_RIGHT, Icons.AutoMirrored.Filled.KeyboardArrowRight, "右", Modifier.align(Alignment.CenterEnd))
            KeyButton(
                code = KeyEvent.KEYCODE_DPAD_CENTER,
                hold = Hold.LongPress,
                shape = CircleShape,
                modifier = Modifier.align(Alignment.Center).size(104.dp),
                color = MaterialTheme.colorScheme.primary,
            ) { Text("OK", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onPrimary) }
        }
    }
}

@Composable
private fun ArrowKey(code: Int, icon: ImageVector, description: String, modifier: Modifier) {
    KeyButton(code, Hold.Repeat, CircleShape, modifier.padding(6.dp).size(76.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
        Icon(icon, contentDescription = description, modifier = Modifier.size(40.dp))
    }
}

private const val RECONNECT_INDICATOR_DELAY_MS = 600L

/** Swallows every touch before the keys see it (while reconnecting there is nothing to send to). */
private val BlockTouches = Modifier.pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}

/** A round top-row button that does something on the phone rather than send a key. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CircleButton(icon: ImageVector, label: String, onClick: () -> Unit, onLongClick: (() -> Unit)? = null) {
    val haptic = LocalHapticFeedback.current
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.size(60.dp).clip(CircleShape).combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick?.let { long ->
                    {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        long()
                    }
                },
            ),
        ) {
            Box(contentAlignment = Alignment.Center) { Icon(icon, contentDescription = label) }
        }
        Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 4.dp))
    }
}

/**
 * Power: a tap puts the TV into standby (and drops the connection), so it asks first. Holding it
 * offers 重启 too.
 */
@Composable
private fun PowerKey() {
    var dialog by remember { mutableStateOf<PowerDialog?>(null) }
    CircleButton(RemoteIcons.Power, "电源", onClick = { dialog = PowerDialog.Off }, onLongClick = { dialog = PowerDialog.Choose })
    val shown = dialog ?: return
    val close = { dialog = null }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (shown == PowerDialog.Off) "关闭电视？" else "电源") },
        text = if (shown == PowerDialog.Choose) {
            { Text("重启后 ADB 可能关闭，需在电视上重新打开。") }
        } else null,
        confirmButton = {
            Row {
                if (shown == PowerDialog.Choose) {
                    TextButton(onClick = {
                        close()
                        TvLink.reboot()
                    }) { Text("重启") }
                }
                TextButton(onClick = {
                    close()
                    TvLink.key(KeyEvent.KEYCODE_POWER)
                }) { Text("关机") }
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}

private enum class PowerDialog { Off, Choose }

@Composable
private fun RoundKey(code: Int, icon: ImageVector? = null, label: String, hold: Hold = Hold.None, size: Dp = 60.dp) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        KeyButton(code, hold, CircleShape, Modifier.size(size)) {
            if (icon != null) Icon(icon, contentDescription = label) else Text(label, style = MaterialTheme.typography.labelMedium)
        }
        if (icon != null) Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 4.dp))
    }
}

/** Three round keys in the columns every row of the remote uses. */
@Composable
private fun KeyRow(content: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 18.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) { content() }
}

/**
 * Text input works only through "TVLink 远程输入" on the TV (typing via injected keys is swallowed
 * by the TV's own keyboard and cannot do Chinese). It takes a few seconds to come up after
 * connecting; nothing is shown unless it fails, then the reason and a retry.
 */
@Composable
private fun KeyboardStatus(session: TvSession) {
    val remoteInput by session.remoteInput.collectAsState()
    val error by session.keyboardError.collectAsState()
    val ready by remember(remoteInput) { remoteInput?.ready ?: MutableStateFlow(false) }.collectAsState()
    var waitedTooLong by remember { mutableStateOf(false) }
    LaunchedEffect(ready) {
        waitedTooLong = false
        if (!ready) {
            delay(KEYBOARD_FALLBACK_MS)
            waitedTooLong = true
        }
    }
    // Silent while starting and when ready; the keyboard simply pops up when a TV field is focused.
    if (!ready && (error != null || waitedTooLong)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (error != null) "电视输入法不可用：$error" else "电视输入法未连接",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = TvLink::retryKeyboard) { Text("重试") }
        }
    }
}

private const val KEYBOARD_FALLBACK_MS = 20_000L


private enum class Hold { None, Repeat, LongPress }

/** A remote button: tap sends the key; holding repeats it or sends a long press, depending on [hold]. */
@Composable
private fun KeyButton(
    code: Int,
    hold: Hold,
    shape: Shape,
    modifier: Modifier = Modifier,
    color: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.secondaryContainer,
    content: @Composable () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }
    Surface(
        shape = shape,
        color = if (pressed) MaterialTheme.colorScheme.inversePrimary else color,
        modifier = modifier.pointerInput(code, hold) {
            detectTapGestures(onPress = {
                pressed = true
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                when (hold) {
                    Hold.None -> {
                        TvLink.key(code)
                        tryAwaitRelease()
                    }
                    Hold.Repeat -> {
                        TvLink.key(code)
                        val repeat = scope.launch {
                            delay(400)
                            while (isActive) {
                                TvLink.key(code)
                                delay(110)
                            }
                        }
                        tryAwaitRelease()
                        repeat.cancel()
                    }
                    Hold.LongPress -> {
                        val released = withTimeoutOrNull(500) { tryAwaitRelease() }
                        if (released == null) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            TvLink.key(code, long = true)
                            tryAwaitRelease()
                        } else {
                            TvLink.key(code)
                        }
                    }
                }
                pressed = false
            })
        },
    ) {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}
