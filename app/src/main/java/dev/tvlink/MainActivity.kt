package dev.tvlink

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyCharacterMap
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.IntentCompat
import dev.tvlink.ui.TvLinkApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        Diag.i("MainActivity", "onCreate" + if (savedInstanceState != null) " (recreated)" else "")
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { TvLinkApp() }
        if (savedInstanceState == null) handleApkIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        TvLink.onForeground()
    }

    override fun onStop() {
        TvLink.onBackground()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleApkIntent(intent)
    }

    private fun handleApkIntent(intent: Intent?) {
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
        if (uri != null) TvLink.installFromUri(uri)
    }

    /** While connected, the phone's physical volume keys control the TV's volume. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        // Injected keys (e.g. when the "TV" is this phone) must not be forwarded again, or they loop.
        val physical = event.deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD
        if (physical && TvLink.session != null && (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (event.action == KeyEvent.ACTION_DOWN) TvLink.key(code)
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
