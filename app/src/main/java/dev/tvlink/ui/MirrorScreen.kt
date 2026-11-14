package dev.tvlink.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.tvlink.TvLink
import dev.tvlink.TvSession
import dev.tvlink.mirror.MirrorQuality
import dev.tvlink.mirror.MirrorSurfaceView
import dev.tvlink.mirror.ScrcpyMirror

@Composable
fun MirrorScreen(session: TvSession, onExit: () -> Unit) {
    val activity = LocalContext.current as Activity
    var videoSize by remember { mutableStateOf<IntSize?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var quality by remember { mutableStateOf(TvLink.mirrorQuality) }
    var attempt by remember { mutableIntStateOf(0) }

    BackHandler(onBack = onExit)

    // Follow the TV's orientation and use the whole phone screen while mirroring.
    val landscape = videoSize?.let { it.width >= it.height } ?: true
    DisposableEffect(landscape) {
        activity.requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
        onDispose { }
    }
    DisposableEffect(Unit) {
        val insets = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        insets.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insets.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            insets.show(WindowInsetsCompat.Type.systemBars())
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    fun restart(newQuality: MirrorQuality = quality) {
        TvLink.mirrorQuality = newQuality
        quality = newQuality
        videoSize = null
        error = null
        attempt++
    }

    val video: @Composable (Modifier) -> Unit = { modifier ->
        Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
            key(quality, attempt) {
                val main = remember { Handler(Looper.getMainLooper()) }
                val listener = remember {
                    object : ScrcpyMirror.Listener {
                        override fun onVideoSize(width: Int, height: Int) {
                            main.post { videoSize = IntSize(width, height) }
                        }

                        override fun onFailed(message: String) {
                            main.post { error = message }
                        }
                    }
                }
                val size = videoSize
                AndroidView(
                    factory = { context ->
                        MirrorSurfaceView(context) { ScrcpyMirror(session, TvLink.scrcpyServer(), quality, listener) }
                    },
                    update = { view ->
                        view.videoWidth = size?.width ?: 0
                        view.videoHeight = size?.height ?: 0
                    },
                    modifier = Modifier.aspectRatio(size?.let { it.width.toFloat() / it.height } ?: (16f / 9f)),
                )
            }
            val message = error
            when {
                message != null -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                    Text(message, color = Color.White, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(onClick = { restart() }) { Text("重试", color = Color.White) }
                }
                videoSize == null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Color.White)
                    Spacer(Modifier.height(12.dp))
                    Text("连接中…", color = Color.White)
                }
            }
        }
    }

    val qualityChips: @Composable () -> Unit = {
        MirrorQuality.ALL.forEach { q ->
            FilterChip(
                selected = q == quality,
                onClick = { if (q != quality) restart(q) },
                label = { Text(q.label) },
            )
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (landscape) {
            Row(Modifier.fillMaxSize().safeDrawingPadding()) {
                video(Modifier.weight(1f).fillMaxHeight())
                Column(
                    Modifier.fillMaxHeight().width(88.dp).padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceEvenly,
                ) {
                    ToolButton(Icons.Default.Close, "关闭电视画面", onExit)
                    qualityChips()
                    NavKeys()
                }
            }
        } else {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ToolButton(Icons.Default.Close, "关闭电视画面", onExit)
                    Spacer(Modifier.weight(1f))
                    qualityChips()
                }
                video(Modifier.weight(1f).fillMaxWidth())
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.SpaceEvenly) { NavKeys() }
            }
        }
    }
}

@Composable
private fun NavKeys() {
    ToolButton(Icons.AutoMirrored.Filled.ArrowBack, "返回") { TvLink.key(KeyEvent.KEYCODE_BACK) }
    ToolButton(Icons.Default.Home, "主页") { TvLink.key(KeyEvent.KEYCODE_HOME) }
    ToolButton(Icons.Default.Menu, "菜单") { TvLink.key(KeyEvent.KEYCODE_MENU) }
}

@Composable
private fun ToolButton(icon: ImageVector, description: String, onClick: () -> Unit) {
    // The default ripple is nearly invisible on black, so show a white disc while pressed and fade
    // it out afterwards; even a quick tap stays visible for a moment.
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val background by animateColorAsState(
        targetValue = if (pressed) Color.White.copy(alpha = 0.3f) else Color.Transparent,
        animationSpec = tween(durationMillis = if (pressed) 0 else 220),
        label = "pressed",
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(48.dp).clip(CircleShape).background(background)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                // Same light tick as the remote page's keys.
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
    ) { Icon(icon, contentDescription = description, tint = Color.White) }
}
