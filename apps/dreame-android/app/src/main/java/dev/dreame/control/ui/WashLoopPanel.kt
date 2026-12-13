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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dreame.control.Dreame
import kotlinx.coroutines.*
import uniffi.dreame_ffi.StationAction

/** Experimental foreground-only loop. Never resumes automatically. */
@Composable
internal fun WashLoopPanel(dreame: Dreame) {
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val active by dreame.washLoopActive.collectAsStateWithLifecycle()
    val busy by dreame.busy.collectAsStateWithLifecycle()
    var diagnostic by remember { mutableStateOf("") }
    var reading by remember { mutableStateOf(false) }
    var count by remember { mutableStateOf(1) }
    var completed by remember { mutableStateOf(0) }
    var text by remember { mutableStateOf("待机") }
    var stop by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf(false) }
    var task by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(active, view) {
        val before = view.keepScreenOn
        if (active) view.keepScreenOn = true
        onDispose { view.keepScreenOn = before }
    }
    DisposableEffect(Unit) { onDispose { task?.cancel() } }
    fun launchLoop() {
        if (dreame.washLoopActive.value || reading || dreame.busy.value.isNotEmpty() || !dreame.foreground) return
        val r = dreame.robot ?: return
        val target = count
        completed = 0; stop = false
        dreame.washLoopActive.value = true
        task = scope.launch {
            try {
                fun assertForeground() {
                    check(dreame.foreground && dreame.robot === r) { "页面离开或设备已更换" }
                }
                suspend fun snapshot(): WashGuard {
                    assertForeground()
                    return withTimeout(25_000) { WashGuard(r.washLoopGuard()) }.also {
                        assertForeground()
                        diagnostic = it.summary()
                        it.checkSafe()
                    }
                }
                withTimeout(45 * 60_000L) {
                    repeat(target) { index ->
                        if (stop) return@withTimeout
                        var s = snapshot()
                        check(s.ready()) { "机器未在基站待机，或已有任务" }
                        if (stop) return@withTimeout
                        if (s.base == 2L) {
                            assertForeground()
                            text = "停止本轮前的烘干"
                            withTimeout(25_000) { r.station(StationAction.STOP_DRYING) }
                            withTimeout(60_000) {
                                do { delay(3_000); s = snapshot() } while (s.base == 2L)
                            }
                            check(s.ready() && s.base == 0L) { "烘干后未进入待机" }
                        }
                        if (stop) return@withTimeout
                        assertForeground()
                        text = "启动第 ${index + 1} / $target 轮"
                        withTimeout(25_000) { r.station(StationAction.WASH_MOP) }
                        val tracker = WashRoundTracker()
                        withTimeout(12 * 60_000L) {
                            val start = android.os.SystemClock.elapsedRealtime()
                            while (true) {
                                delay(4_000)
                                s = snapshot()
                                val ended = tracker.observe(s)
                                if (!tracker.seenWash) check(android.os.SystemClock.elapsedRealtime() - start < 90_000L) { "未收到洗涤启动确认" }
                                text = if (stop) "本轮结束后停止" else "第 ${index + 1} 轮：" + if (tracker.seenWash) "清洗中/确认结束" else "等待启动"
                                if (ended) break
                            }
                        }
                        completed++
                        if (stop) return@withTimeout
                        if (index + 1 < target) delay(10_000)
                    }
                    val last = snapshot()
                    if (stop) return@withTimeout
                    check(last.ready()) { "最后一轮后基站状态变化；未启动烘干" }
                    if (last.base == 0L) {
                        assertForeground()
                        withTimeout(25_000) { r.station(StationAction.DRY_MOP) }
                    }
                }
                text = if (stop) "已停止后续循环（保留机器当前动作）" else "完成 $completed 轮，已保留或请求烘干"
            } catch (e: TimeoutCancellationException) {
                text = "超时：已停止后续指令，请查看机器状态"
            } catch (e: CancellationException) {
                text = "已停止后续指令"
                throw e
            } catch (e: Exception) {
                text = if (e is IllegalStateException) "已停止：${e.message ?: "状态不符合要求"}" else "读取或发送失败：已停止后续指令，请检查机器"
            } finally {
                dreame.washLoopActive.value = false
            }
        }
    }
    Section("高级滚筒清洗 V0.2.1（实验）")
    Text("保持此页面在前台并在现场监督。离开页面不再启动新一轮。停止按钮不会强制中断已开始的清洗。")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
        listOf(1, 3, 5).forEach { n ->
            OutlinedButton(onClick = { count = n }, enabled = !active) { Text(if (count == n) "✓ ${n}次" else "${n}次") }
        }
    }
    Text("已完成 $completed / $count 轮 · $text")
    OutlinedButton(enabled = !active && !reading && busy.isEmpty(), onClick = {
        val r = dreame.robot ?: return@OutlinedButton
        reading = true
        scope.launch {
            try {
                val s = withTimeout(25_000) { WashGuard(r.washLoopGuard()) }
                diagnostic = s.summary()
                text = runCatching { s.checkSafe(); if (s.ready()) "状态允许启动" else "状态读取成功；未处于基站待机" }.getOrElse { it.message ?: "状态未知" }
            } catch (e: TimeoutCancellationException) {
                text = "诊断读取超时"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { text = "诊断读取失败" }
            finally { reading = false }
        }
    }) { Text(if (reading) "读取中…" else "只读诊断") }
    if (diagnostic.isNotBlank()) Text(diagnostic)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { ask = true }, enabled = !active && !reading && busy.isEmpty()) { Text("开始循环") }
        OutlinedButton(onClick = { stop = true; text = "停止后续循环" }, enabled = active && !stop) { Text("本轮后停止") }
    }
    if (ask) AlertDialog(onDismissRequest = { ask = false }, title = { Text("确认循环清洗") },
        text = { Text("请检查清水、污水箱、基站及滚筒，确保现场有人。将最多清洗 $count 次。") },
        confirmButton = { TextButton(onClick = { ask = false; launchLoop() }) { Text("开始") } },
        dismissButton = { TextButton(onClick = { ask = false }) { Text("取消") } })
}
