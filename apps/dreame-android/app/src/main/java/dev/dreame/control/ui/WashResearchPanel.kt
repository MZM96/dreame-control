package dev.dreame.control.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dreame.control.Dreame
import kotlinx.coroutines.*

@Composable
internal fun WashResearchPanel(dreame: Dreame) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val enabled by dreame.washResearchEnabled.collectAsStateWithLifecycle()
    val active by dreame.washLoopActive.collectAsStateWithLifecycle()
    val busy by dreame.busy.collectAsStateWithLifecycle()
    val log by dreame.washResearchLog.collectAsStateWithLifecycle()
    var reading by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    Section("污水检测研究（只读）")
    Text("尚未识别真实浑浊度字段。采样不会改变清洗设置、次数或停止条件。仅记录已知候选属性和相对时间；记录保存在本次应用进程内。")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Switch(checked = enabled, onCheckedChange = { dreame.washResearchEnabled.value = it }, enabled = !active && !reading)
        Text("下次滚筒循环自动采样")
    }
    OutlinedButton(enabled = !active && !reading && busy.isEmpty(), onClick = {
        val r = dreame.robot ?: return@OutlinedButton
        reading = true; copied = false
        scope.launch {
            try {
                for (settings in listOf(true, false)) {
                    val data = withTimeoutOrNull(8_000L) { r.washResearch(settings).joinToString(" ") } ?: "optional_timeout"
                    dreame.appendWashResearch("manual ${if (settings) "settings" else "candidate"} $data")
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { dreame.appendWashResearch("manual read_failed") }
            finally { reading = false }
        }
    }) { Text(if (reading) "读取中" else "读取当前候选字段") }
    Text("记录 ${log.size} 条（最多240条）；missing/非零code不是零浑浊度。")
    log.takeLast(3).forEach { Text(it) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = log.isNotEmpty(), onClick = {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Aqua wash research", log.joinToString("\n")))
            copied = true
        }) { Text(if (copied) "已复制（可再复制）" else "复制全部记录") }
        OutlinedButton(enabled = !active && !reading && log.isNotEmpty(), onClick = { dreame.washResearchLog.value = emptyList(); copied = false }) { Text("清空记录") }
    }
}
