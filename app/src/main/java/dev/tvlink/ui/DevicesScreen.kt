package dev.tvlink.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.tvlink.InstallState
import dev.tvlink.LanScanner
import dev.tvlink.LinkState
import dev.tvlink.TvDevice
import dev.tvlink.TvLink
import dev.tvlink.parseAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import dev.tvlink.Reachability
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicesScreen(state: LinkState, install: InstallState?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val saved by TvLink.devices.collectAsState()
    var scanning by remember { mutableStateOf(false) }
    var scanned by remember { mutableStateOf<List<String>?>(null) }
    var manual by remember { mutableStateOf("") }

    // Probe saved TVs while this screen is visible, so the dots show whether a tap will connect.
    var statuses by remember { mutableStateOf<Map<String, Reachability>>(emptyMap()) }
    LaunchedEffect(saved) {
        while (true) {
            statuses = saved.map { device ->
                async(Dispatchers.IO) { device.address to LanScanner.probe(device.host, device.port) }
            }.awaitAll().toMap()
            delay(STATUS_REFRESH_MS)
        }
    }

    fun scan() {
        scanning = true
        scope.launch {
            scanned = LanScanner.scan(context)
            scanning = false
        }
    }

    Scaffold(topBar = { TopAppBar(title = { Text("TVLink") }, actions = { DiagnosticsMenu() }) }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (install != null) item { InstallCard(install, Modifier.padding(horizontal = 16.dp)) }

            when (state) {
                is LinkState.Connecting -> item { ConnectingCard(state) }
                is LinkState.Failed -> item { FailedCard(state, onScan = ::scan) }
                else -> Unit
            }

            if (saved.isNotEmpty()) {
                item { SectionTitle("我的电视") }
                items(saved, key = { "saved-" + it.address }) { device ->
                    val status = statuses[device.address]
                    ListItem(
                        leadingContent = { StatusDot(status) },
                        headlineContent = { Text(device.title) },
                        supportingContent = { Text(device.address + " · " + statusLabel(status)) },
                        trailingContent = {
                            IconButton(onClick = { TvLink.forget(device) }) {
                                Icon(Icons.Default.Delete, contentDescription = "删除")
                            }
                        },
                        modifier = Modifier.clickable { TvLink.connect(device) },
                    )
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("局域网设备", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.weight(1f))
                    if (scanning) {
                        CircularProgressIndicator(Modifier.size(20.dp).padding(end = 4.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                    } else {
                        TextButton(onClick = ::scan) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("扫描")
                        }
                    }
                }
            }
            val found = scanned
            when {
                found == null -> Unit
                found.isEmpty() && !scanning -> item { Hint("未发现设备") }
                else -> items(found, key = { "lan-$it" }) { ip ->
                    ListItem(
                        headlineContent = { Text(ip) },
                        modifier = Modifier.clickable { TvLink.connect(TvDevice(ip)) },
                    )
                }
            }

            item { SectionTitle("手动连接") }
            item {
                val target = parseAddress(manual)
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = manual,
                        onValueChange = { manual = it },
                        label = { Text("电视 IP") },
                        placeholder = { Text("192.168.1.8") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { target?.let(TvLink::connect) }),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { target?.let(TvLink::connect) }, enabled = target != null) { Text("连接") }
                }
            }

            if (saved.isEmpty()) {
                item { HorizontalDivider(Modifier.padding(top = 16.dp)) }
                item {
                    Hint(
                        "首次使用\n" +
                            "1. 电视开启 ADB 调试（小米：设置 › 账号与安全 › ADB 调试）\n" +
                            "2. 手机和电视连同一 Wi-Fi\n" +
                            "3. 电视弹窗勾选「一律允许」，点「允许」",
                    )
                }
            }
        }
    }
}

@Composable
private fun ConnectingCard(state: LinkState.Connecting) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(28.dp))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    (if (state.reconnecting) "正在重连 " else "正在连接 ") + state.device.title,
                    style = MaterialTheme.typography.titleSmall,
                )
                if (state.waitingForApproval) {
                    Text("请在电视弹窗中点「允许」", style = MaterialTheme.typography.bodySmall)
                }
            }
            TextButton(onClick = TvLink::cancelConnect) { Text("取消") }
        }
    }
}

@Composable
private fun FailedCard(state: LinkState.Failed, onScan: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("连接失败", style = MaterialTheme.typography.titleSmall)
            Text(state.message, style = MaterialTheme.typography.bodySmall)
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { TvLink.connect(state.device) }) { Text("重试") }
                // The TV may have a new IP after a router restart.
                OutlinedButton(onClick = onScan) { Text("重新扫描") }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
    )
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

private const val STATUS_REFRESH_MS = 5_000L

private val ReadyGreen = Color(0xFF2EA043)
private val RefusedAmber = Color(0xFFD29922)

@Composable
private fun StatusDot(status: Reachability?) {
    val color = when (status) {
        Reachability.Ready -> ReadyGreen
        Reachability.Refused -> RefusedAmber
        Reachability.Offline -> MaterialTheme.colorScheme.outline
        null -> Color.Transparent
    }
    Box(
        Modifier.size(12.dp).clip(CircleShape).background(color)
            .border(1.dp, if (status == null) MaterialTheme.colorScheme.outline else color, CircleShape),
    )
}

private fun statusLabel(status: Reachability?): String = when (status) {
    Reachability.Ready -> "在线"
    Reachability.Refused -> "待机或未开 ADB"
    Reachability.Offline -> "离线"
    null -> "检测中"
}
