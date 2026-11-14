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
import dev.tvlink.AerialState
import dev.tvlink.BuildConfig
import dev.tvlink.Diag
import dev.tvlink.Diagnostics
import dev.tvlink.LinkState
import dev.tvlink.TvLink
import dev.tvlink.TvSession
import dev.tvlink.TvSurvey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Top bar "⋮" menu. On the remote screen ([onOpenApps] given, [tv] the TV it shows): "应用管理", and
 * "开机自动打开 ADB" when the Aerial launcher is on the TV (see [dev.tvlink.AerialAdb]). In diagnostic builds (-Pdiagnostics=true) also
 * "读取电视信息" (read-only TV survey) and "导出诊断日志".
 */
@Composable
fun OverflowMenu(onOpenApps: (() -> Unit)? = null, tv: TvSession? = null) {
    if (onOpenApps == null && !BuildConfig.DIAGNOSTICS) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, contentDescription = "更多") }
    val session = (TvLink.state.collectAsState().value as? LinkState.Connected)?.session
    val connected = session != null
    // The TV shown on the remote (its session is the dropped one while reconnecting).
    val aerial = tv?.aerial?.collectAsState()?.value ?: AerialState.Unknown
    var keepAdbBusy by remember { mutableStateOf(false) }
    if (open && session != null) LaunchedEffect(session) { withContext(Dispatchers.IO) { session.refreshAerial() } }
    // Settled when the menu opens and kept while it is open: a popup stays where it opened, so an
    // item coming or going while it is open would leave the menu misplaced.
    val showKeepAdb = remember(open) { aerial is AerialState.Present }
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
            if (showKeepAdb) {
                val keep = (aerial as? AerialState.Present)?.keepAdb == true
                DropdownMenuItem(
                    text = { Text("开机自动打开 ADB") },
                    trailingIcon = { Switch(checked = keep, onCheckedChange = null, modifier = Modifier.scale(0.8f)) },
                    enabled = session != null && aerial is AerialState.Present && !keepAdbBusy,
                    onClick = {
                        val s = session ?: return@DropdownMenuItem
                        keepAdbBusy = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { s.setKeepAdb(!keep) }
                            keepAdbBusy = false
                            result.onSuccess {
                                Toast.makeText(context, if (it) "已开启，开机后自动打开 ADB" else "已关闭", Toast.LENGTH_LONG).show()
                            }.onFailure {
                                Diag.w("AerialAdb", "set failed", it)
                                if (s.aerial.value == AerialState.Absent) {
                                    open = false
                                    Toast.makeText(context, "电视上已没有 Aerial", Toast.LENGTH_LONG).show()
                                } else {
                                    Toast.makeText(context, "设置失败：${it.message}", Toast.LENGTH_LONG).show()
                                }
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
