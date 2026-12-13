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
internal fun EmptyLoopPanel(dreame: Dreame) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val active by dreame.washLoopActive.collectAsStateWithLifecycle()
    val progress by dreame.washLoopProgress.collectAsStateWithLifecycle()
    val stopping by dreame.washLoopStop.collectAsStateWithLifecycle()
    val busy by dreame.busy.collectAsStateWithLifecycle()
    var count by remember { mutableStateOf(1) }
    var ask by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var diagnostic by remember { mutableStateOf("") }
    Section("自动重复集尘（实验）")
    Text("每次集尘自然结束后冷却至少120秒，再启动下一次。最多3次，不绕过固件保护。请在现场监督。")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
        (1..3).forEach { n ->
            OutlinedButton(onClick = { count = n }, enabled = !active) {
                Text(if ((if (active && progress.empty) progress.target else count) == n) "✓ ${n}次" else "${n}次")
            }
        }
    }
    if (progress.empty) Text("已完成 ${progress.completed}/${progress.target} 次 · ${progress.text}")
    OutlinedButton(enabled = !active && !reading && busy.isEmpty(), onClick = {
        val r = dreame.robot ?: return@OutlinedButton
        reading = true
        scope.launch {
            try {
                val s = withTimeout(25_000) { EmptyGuard(r.emptyLoopGuard()) }
                diagnostic = s.summary() + " · " + runCatching { s.checkSafe(); if (s.ready()) "可以启动" else "未就绪" }.getOrElse { it.message ?: "异常" }
            } catch (e: TimeoutCancellationException) { diagnostic = "读取超时" }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { diagnostic = "诊断读取失败" }
            finally { reading = false }
        }
    }) { Text("集尘只读诊断") }
    if (progress.empty && progress.diagnostic.isNotBlank()) Text(progress.diagnostic)
    if (diagnostic.isNotBlank()) Text(diagnostic)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { ask = true }, enabled = !active && !reading && busy.isEmpty()) { Text("开始重复集尘") }
        OutlinedButton(onClick = { dreame.washLoopStop.value = true }, enabled = active && progress.empty && !stopping) { Text("本轮后停止") }
    }
    if (ask) AlertDialog(onDismissRequest = { ask = false }, title = { Text("确认重复集尘") },
        text = { Text("请确认尘袋安装正常、风道无堵塞并在现场监督。将最多执行 $count 次，每次自然停机并冷却。") },
        confirmButton = { TextButton(onClick = { ask = false; diagnostic = ""; WashLoopService.start(context, dreame, count, empty = true) }) { Text("开始") } },
        dismissButton = { TextButton(onClick = { ask = false }) { Text("取消") } })
}
