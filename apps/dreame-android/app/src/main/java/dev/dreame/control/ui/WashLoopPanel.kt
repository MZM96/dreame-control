package dev.dreame.control.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dreame.control.Dreame
import dev.dreame.control.WashLoopService
import kotlinx.coroutines.*

@Composable
internal fun WashLoopPanel(dreame: Dreame) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val active by dreame.washLoopActive.collectAsStateWithLifecycle()
    val progress by dreame.washLoopProgress.collectAsStateWithLifecycle()
    val stopping by dreame.washLoopStop.collectAsStateWithLifecycle()
    val busy by dreame.busy.collectAsStateWithLifecycle()
    var diagnostic by remember { mutableStateOf("") }
    var diagnosticText by remember { mutableStateOf("") }
    var reading by remember { mutableStateOf(false) }
    var count by remember { mutableStateOf(1) }
    var ask by remember { mutableStateOf(false) }
    Section("高级滚筒清洗 V0.5（实验）")
    Text("启动后可返回桌面、切换应用或锁屏，通知栏显示进度。请在现场监督。强制停止应用或系统终止进程后不会自动恢复。")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
        listOf(1, 3, 5).forEach { n ->
            OutlinedButton(onClick = { count = n }, enabled = !active) { Text(if ((if (active) progress.target else count) == n) "✓ ${n}次" else "${n}次") }
        }
    }
    if (!progress.empty) Text("已完成 ${progress.completed} / ${if (progress.target > 0) progress.target else count} 轮 · ${progress.text}")
    OutlinedButton(enabled = !active && !reading && busy.isEmpty(), onClick = {
        val r = dreame.robot ?: return@OutlinedButton
        reading = true
        scope.launch {
            try {
                val s = withTimeout(25_000) { WashGuard(r.washLoopGuard()) }
                diagnostic = s.summary()
                diagnosticText = runCatching { s.checkSafe(); if (s.ready()) "状态允许启动" else "状态读取成功；未处于基站待机" }.getOrElse { it.message ?: "状态未知" }
            } catch (e: TimeoutCancellationException) {
                diagnosticText = "诊断读取超时"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { diagnosticText = "诊断读取失败" }
            finally { reading = false }
        }
    }) { Text(if (reading) "读取中…" else "只读诊断") }
    if (diagnosticText.isNotBlank() && !active) Text(diagnosticText)
    val shown = if (!progress.empty && (active || diagnostic.isBlank())) progress.diagnostic else diagnostic
    if (shown.isNotBlank()) Text(shown)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { ask = true }, enabled = !active && !reading && busy.isEmpty()) { Text("开始循环") }
        OutlinedButton(onClick = { dreame.washLoopStop.value = true }, enabled = active && !progress.empty && !stopping) { Text("本轮后停止") }
    }
    if (ask) AlertDialog(onDismissRequest = { ask = false }, title = { Text("确认后台循环清洗") },
        text = { Text("请检查清水、污水箱、基站及滚筒，确保现场有人。最多清洗 $count 次；可以离开页面，通知栏可停止后续循环。") },
        confirmButton = { TextButton(onClick = {
            ask = false
            diagnostic = ""; diagnosticText = ""
            WashLoopService.start(context, dreame, count)
        }) { Text("开始") } },
        dismissButton = { TextButton(onClick = { ask = false }) { Text("取消") } })
}
