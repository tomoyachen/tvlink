package dev.tvlink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.tvlink.InstallState
import dev.tvlink.InstallState.Phase
import dev.tvlink.TvLink

@Composable
fun InstallCard(state: InstallState, modifier: Modifier = Modifier) {
    val failed = state.phase == Phase.Failed
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(state.apk.title, style = MaterialTheme.typography.titleMedium)
            state.apk.packageName?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            when (state.phase) {
                Phase.WaitingForTv -> Text("连接电视后自动安装")
                Phase.Uploading -> {
                    Text("传输中 ${(state.progress * 100).toInt()}%")
                    LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                }
                Phase.Installing -> {
                    Text("安装中…")
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Phase.Done -> Text("安装成功")
                Phase.Failed -> Text("安装失败：${state.message}", style = MaterialTheme.typography.bodySmall)
            }
            val busy = state.phase == Phase.Uploading || state.phase == Phase.Installing
            if (!busy) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.phase == Phase.Done && state.apk.packageName != null) {
                        Button(onClick = TvLink::launchInstalled) { Text("打开") }
                    }
                    TextButton(onClick = TvLink::dismissInstall) { Text(if (state.phase == Phase.WaitingForTv) "取消" else "关闭") }
                }
            }
        }
    }
}
