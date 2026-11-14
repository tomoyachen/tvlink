package dev.tvlink.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.tvlink.AerialAdb
import dev.tvlink.AppLevel
import dev.tvlink.Diag
import dev.tvlink.TvApp
import dev.tvlink.TvAppList
import dev.tvlink.TvApps
import dev.tvlink.TvSession
import dev.tvlink.Tweak
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "应用管理": Aerial's "开机自动打开 ADB" (when Aerial is on the TV) and the ad switches ([Tweak]) on top, then the TV's apps in two groups (preinstalled /
 * installed by the user), each with a switch that enables or disables it. Preinstalled apps are
 * offered only if catalogued as safe to turn off ("建议关闭" or optional); system-critical and
 * unknown ones are left out (only counted). On TVs that refuse disabling (Xiaomi's Android 6
 * generation) the lists are shown without switches.
 * [session] is null while the connection is being restored; switches are then inactive.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppsScreen(session: TvSession?, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var apps by remember { mutableStateOf<TvAppList?>(null) }
    var loading by remember { mutableStateOf(false) }
    val busy = remember { mutableStateMapOf<String, Boolean>() }

    fun reload() {
        val s = session ?: return
        loading = true
        scope.launch {
            apps = try {
                withContext(Dispatchers.IO) { TvApps.load(s) }
            } catch (e: CancellationException) {
                throw e // left the page
            } catch (e: Exception) {
                Toast.makeText(context, "读取失败：${e.message}", Toast.LENGTH_LONG).show()
                apps
            }
            loading = false
        }
    }

    fun toggle(app: TvApp, enable: Boolean) {
        val s = session ?: return
        val current = apps ?: return
        busy[app.packageName] = true
        scope.launch {
            val error = try {
                withContext(Dispatchers.IO) { TvApps.setEnabled(s, current, app.packageName, enable) }
            } catch (e: CancellationException) {
                throw e // left the page
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            busy.remove(app.packageName)
            when {
                error == null -> apps = apps?.let { l ->
                    l.copy(apps = l.apps.map { if (it.packageName == app.packageName) it.copy(enabled = enable) else it })
                }
                TvApps.isRefusal(error) -> {
                    apps = apps?.copy(canDisable = false)
                    Toast.makeText(context, "这台电视不允许关闭应用", Toast.LENGTH_LONG).show()
                }
                else -> Toast.makeText(context, "${if (enable) "开启" else "关闭"}失败：$error", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun toggleKeepAdb(keep: Boolean) {
        val s = session ?: return
        busy[KEEP_ADB] = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { AerialAdb.set(s, keep) }.getOrElse { Result.failure(it) } }
            busy.remove(KEEP_ADB)
            result.onSuccess { now -> apps = apps?.copy(keepAdb = now) }.onFailure { e ->
                Diag.w("AerialAdb", "set failed", e)
                // Aerial may have been uninstalled since the page loaded: read again.
                val now = withContext(Dispatchers.IO) { runCatching { AerialAdb.read(s) }.getOrNull() }
                apps = apps?.copy(keepAdb = now)
                Toast.makeText(context, if (now == null) "电视上已没有 Aerial" else "设置失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun toggleTweak(tweak: Tweak, on: Boolean) {
        val s = session ?: return
        val key = "tweak:" + tweak.name
        busy[key] = true
        scope.launch {
            val error = try {
                withContext(Dispatchers.IO) { TvApps.setTweak(s, tweak, on) }
            } catch (e: CancellationException) {
                throw e // left the page
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            busy.remove(key)
            if (error == null) {
                apps = apps?.let { it.copy(tweaks = it.tweaks + (tweak to on)) }
            } else {
                Toast.makeText(context, "设置失败：$error", Toast.LENGTH_LONG).show()
            }
        }
    }

    // Logged to find out what sometimes drops this page mid-load (it then comes back and loads again).
    DisposableEffect(Unit) {
        Diag.i("AppsScreen", "shown")
        onDispose { Diag.i("AppsScreen", "left") }
    }
    LaunchedEffect(session != null) { if (session != null && apps == null) reload() }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") }
                },
                title = {
                    Text(if (session == null) "应用管理 · 正在重连…" else "应用管理")
                },
                actions = {
                    // The list itself shows the progress; refresh just waits.
                    IconButton(onClick = ::reload, enabled = session != null && !loading) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新")
                    }
                },
            )
        },
    ) { padding ->
        val list = apps
        if (list == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                if (loading) CircularProgressIndicator() else Text("未读到应用")
            }
            return@Scaffold
        }
        val (preinstalled, user) = list.apps.partition(TvApps::isPreinstalled)
        val switchable = list.canDisable != false
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            val canSwitch = session != null && !loading
            list.keepAdb?.let { keep ->
                item(key = "header-adb") { Header("ADB") }
                item(key = "keep-adb") {
                    SwitchRow("开机自动打开 ADB", "由 Aerial 桌面在开机后打开", keep, busy[KEEP_ADB] == true, canSwitch) { toggleKeepAdb(it) }
                }
            }
            if (list.tweaks.isNotEmpty()) {
                item(key = "header-tweaks") { Header("去广告") }
                items(Tweak.entries.filter { it in list.tweaks }, key = { "tweak-" + it.name }) { tweak ->
                    SwitchRow(tweak.title, tweak.description, list.tweaks.getValue(tweak), busy["tweak:" + tweak.name] == true, canSwitch) {
                        toggleTweak(tweak, it)
                    }
                }
            }
            item(key = "home") { DefaultHome(list) }
            if (!switchable) {
                item(key = "refused") {
                    Text(
                        "这台电视不允许关闭应用，仅供查看",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp),
                    )
                }
            }
            section("预装应用", preinstalled, preinstalled = true, list, busy, session != null, switchable, ::toggle)
            section("自己装的应用", user, preinstalled = false, list, busy, session != null, switchable, ::toggle)
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.section(
    title: String,
    apps: List<TvApp>,
    preinstalled: Boolean,
    list: TvAppList,
    busy: Map<String, Boolean>,
    connected: Boolean,
    switchable: Boolean,
    onToggle: (TvApp, Boolean) -> Unit,
) {
    val all = apps.map { it to TvApps.advice(it.packageName, preinstalled, list) }
    val (hidden, rows) = all.partition { it.second.level == AppLevel.Protected }
    // Recommended first, then by name.
    val sorted = rows.sortedWith(compareBy({ it.second.level.ordinal }, { it.first.label.lowercase() }))
    val disabled = rows.count { !it.first.enabled }
    item(key = "header-$title") { Header("$title · ${rows.size}" + if (disabled > 0) "（已关闭 $disabled）" else "") }
    items(sorted, key = { it.first.packageName }) { (app, advice) ->
        val working = busy[app.packageName] == true
        ListItem(
            headlineContent = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(app.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (advice.level == AppLevel.Recommended) Tag("建议关闭")
                }
            },
            supportingContent = {
                val lines = listOfNotNull(advice.description.takeIf { it.isNotBlank() }, app.packageName)
                Text(
                    lines.joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            trailingContent = {
                when {
                    working -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    !switchable -> if (!app.enabled) Text("已关闭", style = MaterialTheme.typography.bodySmall)
                    else -> Switch(
                        checked = app.enabled,
                        onCheckedChange = { onToggle(app, it) },
                        enabled = connected,
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (hidden.isNotEmpty()) {
        item(key = "hidden-$title") {
            Text(
                "已隐藏 ${hidden.size} 个系统应用",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

private const val KEEP_ADB = "keep-adb"

@Composable
private fun SwitchRow(title: String, description: String, checked: Boolean, working: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = {
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        },
        trailingContent = {
            if (working) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            } else {
                Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
            }
        },
    )
}

@Composable
private fun Header(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

/** What the Home key opens, as the TV's package manager reports it. */
@Composable
private fun DefaultHome(list: TvAppList) {
    val text = when {
        !list.homeKnown -> "默认桌面：未知"
        list.defaultHome == null -> "默认桌面：未设置"
        else -> "默认桌面：" + (list.apps.firstOrNull { it.packageName == list.defaultHome }?.label ?: list.defaultHome)
    }
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
    )
}

@Composable
private fun Tag(text: String) {
    Surface(shape = RoundedCornerShape(4.dp), color = MaterialTheme.colorScheme.tertiaryContainer) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
        )
    }
}
