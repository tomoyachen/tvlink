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
        var mirroring by rememberSaveable { mutableStateOf(false) }
        // Declared before the screens so the TV picture's own back handler (and sheets) win over it.
        DoubleBackToExit()
        when (val s = state) {
            is LinkState.Connected -> {
                if (mirroring) {
                    MirrorScreen(s.session, onExit = { mirroring = false })
                } else {
                    RemoteScreen(s.session, install, onMirror = { mirroring = true })
                }
                TvKeyboard(s.session)
            }
            else -> {
                // Leaving the connection also leaves mirroring.
                if (mirroring) LaunchedEffect(Unit) { mirroring = false }
                DevicesScreen(s, install)
            }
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
