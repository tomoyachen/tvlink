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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.tvlink.BuildConfig
import dev.tvlink.Diag
import dev.tvlink.Diagnostics
import dev.tvlink.LinkState
import dev.tvlink.TvLink
import dev.tvlink.TvSurvey
import kotlinx.coroutines.launch

/**
 * Top bar "⋮" menu. "应用管理" when [onOpenApps] is given (the remote screen); in diagnostic builds
 * (assembleDiag) also "读取电视信息" (read-only TV survey) and "导出诊断日志".
 */
@Composable
fun OverflowMenu(onOpenApps: (() -> Unit)? = null) {
    if (onOpenApps == null && !BuildConfig.DIAGNOSTICS) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, contentDescription = "更多") }
    val connected = TvLink.state.collectAsState().value is LinkState.Connected
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        if (onOpenApps != null) {
            DropdownMenuItem(
                text = { Text("应用管理") },
                enabled = connected,
                onClick = {
                    open = false
                    onOpenApps()
                },
            )
        }
        if (!BuildConfig.DIAGNOSTICS) return@DropdownMenu
        DropdownMenuItem(
            text = { Text("读取电视信息") },
            enabled = connected,
            onClick = {
                open = false
                Toast.makeText(context, "读取中，约半分钟…", Toast.LENGTH_LONG).show()
                scope.launch {
                    try {
                        context.startActivity(TvSurvey.shareIntent(context))
                    } catch (e: Exception) {
                        Diag.w("TvSurvey", "survey failed", e)
                        Toast.makeText(context, "读取失败：${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            },
        )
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
