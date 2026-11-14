package dev.tvlink.ui

import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import dev.tvlink.AerialAdb
import dev.tvlink.BuildConfig
import dev.tvlink.Diag
import dev.tvlink.Diagnostics
import dev.tvlink.LinkState
import dev.tvlink.TvLink
import dev.tvlink.TvSurvey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Top bar "⋮" menu. On the remote screen ([onOpenApps] given): "应用管理", and "开机自动打开 ADB" when
 * the Aerial launcher is on the TV (see [AerialAdb]). In diagnostic builds (-Pdiagnostics=true) also
 * "读取电视信息" (read-only TV survey) and "导出诊断日志".
 */
@Composable
fun OverflowMenu(onOpenApps: (() -> Unit)? = null) {
    if (onOpenApps == null && !BuildConfig.DIAGNOSTICS) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, contentDescription = "更多") }
    val session = (TvLink.state.collectAsState().value as? LinkState.Connected)?.session
    val connected = session != null
    // Aerial's keep_adb, null when Aerial is not on the TV. Read again each time the menu opens:
    // Aerial ends it by itself when ADB is switched off in the TV's settings.
    var keepAdb by remember(session) { mutableStateOf<Boolean?>(null) }
    var keepAdbBusy by remember { mutableStateOf(false) }
    if (onOpenApps != null && session != null) {
        LaunchedEffect(session, open) {
            if (open || keepAdb == null) {
                keepAdb = withContext(Dispatchers.IO) { runCatching { AerialAdb.read(session) }.getOrNull() }
            }
        }
    }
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
            val keep = keepAdb
            if (session != null && keep != null) {
                DropdownMenuItem(
                    text = { Text("开机自动打开 ADB") },
                    trailingIcon = { Switch(checked = keep, onCheckedChange = null, modifier = Modifier.scale(0.8f)) },
                    enabled = !keepAdbBusy,
                    onClick = {
                        keepAdbBusy = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching { AerialAdb.set(session, !keep) }.getOrElse { Result.failure(it) }
                            }
                            keepAdbBusy = false
                            result.onSuccess {
                                keepAdb = it
                                val text = if (it) "已开启，开机后自动打开 ADB" else "已关闭"
                                Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                            }.onFailure {
                                Diag.w("AerialAdb", "set failed", it)
                                Toast.makeText(context, "设置失败：${it.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                )
            }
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
