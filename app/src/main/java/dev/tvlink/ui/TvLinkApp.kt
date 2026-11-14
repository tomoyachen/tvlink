package dev.tvlink.ui

import android.os.Build
import android.widget.Toast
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
