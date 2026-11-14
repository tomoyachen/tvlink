package dev.tvlink.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import dev.tvlink.ConnectionService
import dev.tvlink.LinkState
import dev.tvlink.TvLink
import dev.tvlink.TvSession

@Composable
fun TvLinkApp() {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val colors = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    LaunchedEffect(Unit) {
        TvLink.messages.collect { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
    }
    MaterialTheme(colorScheme = colors) {
        val state by TvLink.state.collectAsState()
        val install by TvLink.install.collectAsState()
        var mirroring by rememberSaveable { mutableStateOf(false) }
        // Declared before the screens so the TV picture's own back handler (and sheets) win over it.
        DoubleBackToExit()
        AskNotificationPermissionOnce(connected = state is LinkState.Connected)
        // While a dropped connection is being restored, keep showing the remote (dimmed) rather
        // than flashing to the device list; mirroring resumes on the new session afterwards.
        val reconnectingFrom = when (val s = state) {
            is LinkState.Connecting -> s.previous
            is LinkState.Failed -> s.previous?.takeIf { s.dropped }
            else -> null
        }
        val connected = (state as? LinkState.Connected)?.session
        // One call site for the remote whether connected or reconnecting, so Compose keeps the
        // same screen (no teardown and rebuild) when the session underneath it is replaced.
        val remoteSession = connected ?: reconnectingFrom
        if (remoteSession != null) {
            if (mirroring && connected != null) {
                key(connected) { MirrorScreen(connected, onExit = { mirroring = false }) }
            } else {
                RemoteScreen(remoteSession, install, onMirror = { mirroring = true }, reconnecting = connected == null)
            }
            if (connected != null) TvKeyboard(connected)
        } else {
            // Leaving the connection also leaves mirroring.
            if (mirroring) LaunchedEffect(Unit) { mirroring = false }
            DevicesScreen(state, install)
        }
    }
}

/** Pops up the phone keyboard whenever a text field on the TV gets focus. */
@Composable
private fun TvKeyboard(session: TvSession) {
    val input = session.remoteInput.collectAsState().value ?: return
    val field = input.field.collectAsState().value ?: return
    var dismissedId by remember { mutableStateOf(-1L) }
    if (field.id != dismissedId) InputSheet(field, input, onDismiss = { dismissedId = field.id })
}

/** A single back swipe on the main screens only warns; a second one within [EXIT_WINDOW_MS] exits. */
@Composable
private fun DoubleBackToExit() {
    val context = LocalContext.current
    var lastBackAt by remember { mutableLongStateOf(0L) }
    BackHandler {
        val now = SystemClock.uptimeMillis()
        if (now - lastBackAt < EXIT_WINDOW_MS) {
            (context as Activity).finish()
        } else {
            lastBackAt = now
            Toast.makeText(context, "再次侧滑退出应用", Toast.LENGTH_SHORT).show()
        }
    }
}

private const val EXIT_WINDOW_MS = 2_000L

/**
 * The "已连接" notification of the connection service needs this permission on Android 13+.
 * Asked once, at the first connection; without it the service still keeps the connection alive.
 */
@Composable
private fun AskNotificationPermissionOnce(connected: Boolean) {
    if (Build.VERSION.SDK_INT < 33) return
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // The service posted its notification before the permission existed, and the system
        // dropped it; post it again now that it can be shown.
        if (granted) TvLink.session?.let { ConnectionService.start(context, it.info.model) }
    }
    LaunchedEffect(connected) {
        if (!connected) return@LaunchedEffect
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (granted || prefs.getBoolean("asked_notifications", false)) return@LaunchedEffect
        prefs.edit().putBoolean("asked_notifications", true).apply()
        launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
