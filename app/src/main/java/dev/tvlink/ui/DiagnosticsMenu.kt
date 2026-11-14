package dev.tvlink.ui

import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.tvlink.BuildConfig
import dev.tvlink.Diag
import dev.tvlink.Diagnostics
import kotlinx.coroutines.launch

/**
 * Top bar overflow menu: "导出诊断日志" shares the phone and TV logs as one text file.
 * Only in diagnostic builds (-Pdiagnostics=true); regular builds show no menu.
 */
@Composable
fun DiagnosticsMenu() {
    if (!BuildConfig.DIAGNOSTICS) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, contentDescription = "更多") }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        DropdownMenuItem(
            text = { Text("导出诊断日志") },
            onClick = {
                open = false
                Toast.makeText(context, "正在收集日志…", Toast.LENGTH_SHORT).show()
                scope.launch {
                    try {
                        context.startActivity(Diagnostics.shareIntent(context))
                    } catch (e: Exception) {
                        Diag.w("Diagnostics", "export failed", e)
                        Toast.makeText(context, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            },
        )
    }
}
