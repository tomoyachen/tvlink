package dev.tvlink.ui

import android.app.Activity
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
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
        var page by rememberSaveable { mutableStateOf(Page.Remote) }
        // Declared before the screens so the TV picture's own back handler (and sheets) win over it.
        DoubleBackToExit()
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
            when {
                page == Page.Mirror && connected != null ->
                    key(connected) { MirrorScreen(connected, onExit = { page = Page.Remote }) }
                page == Page.Apps -> AppsScreen(connected, onBack = { page = Page.Remote })
                else -> RemoteScreen(
                    remoteSession, install,
                    onMirror = { page = Page.Mirror },
                    onOpenApps = { page = Page.Apps },
                    reconnecting = connected == null,
                )
            }
            if (connected != null) TvKeyboard(connected)
        } else {
            // Leaving the connection also leaves the TV picture and app pages.
            if (page != Page.Remote) LaunchedEffect(Unit) { page = Page.Remote }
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
            Toast.makeText(context, "再滑一次退出", Toast.LENGTH_SHORT).show()
        }
    }
}

private const val EXIT_WINDOW_MS = 2_000L


/** Screens shown while connected. */
private enum class Page { Remote, Mirror, Apps }
