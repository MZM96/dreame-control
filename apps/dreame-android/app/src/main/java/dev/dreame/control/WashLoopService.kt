package dev.dreame.control

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.dreame.control.ui.EmptyGuard
import dev.dreame.control.ui.EmptyRoundTracker
import dev.dreame.control.ui.WashGuard
import dev.dreame.control.ui.WashRoundTracker
import kotlinx.coroutines.*
import uniffi.dreame_ffi.StationAction

data class WashLoopProgress(val target: Int = 0, val completed: Int = 0, val text: String = "待机", val diagnostic: String = "", val empty: Boolean = false)

/** Explicitly started bounded foreground service; never restarts after a process death. */
class WashLoopService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val dreame get() = (application as DreameApp).dreame
    private var job: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var ownsLoop = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (ownsLoop) dreame.washLoopStop.value = true else stopSelf()
            return START_NOT_STICKY
        }
        if (ownsLoop) return START_NOT_STICKY
        val target = intent?.getIntExtra("count", 0) ?: 0
        val r = dreame.robot
        val empty = intent?.getBooleanExtra("empty", false) == true
        val valid = if (empty) target in 1..3 && dreame.features.value.autoEmpty && dreame.features.value.selfWash
            else target in listOf(1, 3, 5) && dreame.features.value.selfWash
        if (!dreame.washLoopActive.value || !valid || r == null) {
            if (dreame.washLoopActive.value) {
                ownsLoop = true
                update("无法启动后台任务")
            }
            stopSelf()
            return START_NOT_STICKY
        }
        ownsLoop = true
        try {
            val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            ServiceCompat.startForeground(this, ID, notification(), type)
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AquaAdvanced:WashLoop")
                .apply { setReferenceCounted(false); acquire(47 * 60_000L) }
        } catch (_: Exception) {
            update("后台服务启动失败，未发送清洗指令")
            stopSelf()
            return START_NOT_STICKY
        }
        job = scope.launch {
            var stage = "初始化"
            try {
                fun assertDevice() {
                    check(dreame.robot === r) { "设备连接已更换" }
                }
                fun stopped() = dreame.washLoopStop.value
                suspend fun snapshot(): WashGuard {
                    assertDevice()
                    val fields = withTimeoutOrNull(25_000) { r.washLoopGuard() } ?: run {
                        // One bounded read-only retry; no station command is resent.
                        delay(1_000)
                        assertDevice()
                        withTimeout(15_000) { r.washLoopGuard() }
                    }
                    return WashGuard(fields).also {
                        assertDevice()
                        dreame.washLoopProgress.value = dreame.washLoopProgress.value.copy(diagnostic = it.summary())
                        it.checkSafe()
                    }
                }
                if (empty) {
                    suspend fun emptySnapshot(): EmptyGuard {
                        assertDevice()
                        val fields = withTimeoutOrNull(25_000) { r.emptyLoopGuard() } ?: run {
                            // One bounded retry of telemetry only; never repeat an empty command.
                            delay(1_000)
                            assertDevice()
                            withTimeout(15_000) { r.emptyLoopGuard() }
                        }
                        return EmptyGuard(fields).also {
                            assertDevice()
                            dreame.washLoopProgress.value = dreame.washLoopProgress.value.copy(diagnostic = it.summary())
                            it.checkSafe()
                        }
                    }
                    withTimeout(15 * 60_000L) {
                        repeat(target) { index ->
                            if (stopped()) return@withTimeout
                            stage = "第 ${index + 1} 次集尘前检查"
                            check(emptySnapshot().ready()) { "基站未就绪或集尘不可用" }
                            if (stopped()) return@withTimeout
                            assertDevice()
                            update("启动第 ${index + 1}/$target 次集尘")
                            stage = "第 ${index + 1} 次集尘指令"
                            val emptyAck = withTimeoutOrNull(25_000) { r.stationLoop(StationAction.EMPTY_BIN); true } ?: false
                            if (!emptyAck) update("集尘回执超时；仅观察实际集尘状态，不重发")
                            stage = "第 ${index + 1} 次集尘启动确认"
                            val tracker = EmptyRoundTracker()
                            withTimeout(180_000L) {
                                val start = android.os.SystemClock.elapsedRealtime()
                                while (true) {
                                    stage = if (tracker.seenActive) "第 ${index + 1} 次集尘结束确认" else "第 ${index + 1} 次集尘启动确认"
                                    val s = emptySnapshot()
                                    val done = tracker.observe(s)
                                    if (!tracker.seenActive) check(android.os.SystemClock.elapsedRealtime() - start < 45_000L) { "未确认集尘启动；不重发" }
                                    update(if (stopped()) "本轮结束后停止" else if (tracker.seenActive) "集尘中/确认结束" else "等待集尘启动")
                                    if (done) break
                                    delay(1_500L)
                                }
                            }
                            dreame.washLoopProgress.value = dreame.washLoopProgress.value.copy(completed = index + 1)
                            update("已完成 ${index + 1} 次集尘")
                            if (stopped()) return@withTimeout
                            if (index + 1 < target) {
                                // Conservative experimental floor, not a manufacturer duty-cycle rating.
                                stage = "第 ${index + 1} 次集尘后冷却"
                                repeat(12) { tick ->
                                    if (stopped()) return@withTimeout
                                    update("冷却中 · 剩余 ${120 - tick * 10} 秒")
                                    delay(10_000L)
                                    if (stopped()) return@withTimeout
                                    check(emptySnapshot().ready()) { "冷却期间状态变化；不再启动" }
                                }
                            }
                        }
                    }
                    update(if (stopped()) "已停止后续集尘" else "已完成 ${dreame.washLoopProgress.value.completed} 次集尘")
                    return@launch
                }
                val research = dreame.washResearchEnabled.value
                val researchStart = android.os.SystemClock.elapsedRealtime()
                var lastResearch = -60_000L
                suspend fun researchSample(round: Int, phase: String, s: WashGuard, force: Boolean = false, settings: Boolean = false) {
                    if (!research) return
                    val elapsed = android.os.SystemClock.elapsedRealtime() - researchStart
                    if (!force && elapsed - lastResearch < 15_000L) return
                    lastResearch = elapsed
                    val values = try {
                        withTimeoutOrNull(5_000L) { r.washResearch(settings).joinToString(" ") } ?: "optional_timeout"
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { "optional_read_failed" }
                    dreame.appendWashResearch("t=${elapsed / 1000}s round=$round phase=$phase state=${s.state} base=${s.base} error=${s.error} $values")
                }
                if (research) {
                    dreame.washResearchLog.value = emptyList()
                    stage = "清洗研究基线读取"
                    val baseline = snapshot()
                    researchSample(0, "settings", baseline, force = true, settings = true)
                    researchSample(0, "baseline", baseline, force = true)
                }
                withTimeout(45 * 60_000L) {
                    repeat(target) { index ->
                        if (stopped()) return@withTimeout
                        stage = "第 ${index + 1} 轮启动前检查"
                        var s = snapshot()
                        check(s.ready()) { "机器未在基站待机，或已有任务" }
                        if (stopped()) return@withTimeout
                        if (s.base == 2L) {
                            assertDevice()
                            update("停止本轮前的烘干")
                            stage = "第 ${index + 1} 轮停止烘干指令"
                            val stoppedAck = withTimeoutOrNull(25_000) { r.stationLoop(StationAction.STOP_DRYING); true } ?: false
                            if (!stoppedAck) update("停止烘干回执超时；仅确认状态，不重发")
                            stage = "第 ${index + 1} 轮确认烘干结束"
                            withTimeout(60_000) {
                                do { s = snapshot(); if (s.base == 2L) delay(3_000) } while (s.base == 2L)
                            }
                            check(s.ready() && s.base == 0L) { "烘干后未进入待机" }
                        }
                        if (stopped()) return@withTimeout
                        assertDevice()
                        update("启动第 ${index + 1} / $target 轮")
                        stage = "第 ${index + 1} 轮清洗指令"
                        val washAck = withTimeoutOrNull(25_000) { r.stationLoop(StationAction.WASH_MOP); true } ?: false
                        if (!washAck) update("清洗回执超时；仅观察是否已经启动，不重发")
                        val tracker = WashRoundTracker()
                        var firstActive: Long? = null
                        var firstReady: Long? = null
                        withTimeout(12 * 60_000L) {
                            val start = android.os.SystemClock.elapsedRealtime()
                            while (true) {
                                stage = if (tracker.seenWash) "第 ${index + 1} 轮清洗结束确认" else "第 ${index + 1} 轮清洗启动确认"
                                s = snapshot()
                                val ended = tracker.observe(s)
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (s.washing()) {
                                    if (firstActive == null) firstActive = now
                                    firstReady = null
                                } else if (tracker.seenWash && s.ready()) {
                                    if (firstReady == null) firstReady = now
                                } else {
                                    firstReady = null
                                }
                                researchSample(index + 1, if (ended) "end" else if (s.washing()) "wash" else "transition", s, force = ended)
                                if (!tracker.seenWash) check(android.os.SystemClock.elapsedRealtime() - start < 90_000L) { "未确认清洗启动；不会重发指令" }
                                update(if (stopped()) "本轮结束后停止" else "第 ${index + 1} 轮：" + if (tracker.seenWash) "清洗中/确认结束" else "等待启动")
                                if (ended) break
                                delay(4_000)
                            }
                        }
                        dreame.washLoopProgress.value = dreame.washLoopProgress.value.copy(completed = index + 1)
                        if (research) {
                            val a = firstActive
                            val b = firstReady
                            val seconds = if (a != null && b != null) ((b - a) / 1000).toString() else "unknown"
                            dreame.appendWashResearch("round=${index + 1} observed_wash_seconds=$seconds (sampled estimate)")
                        }
                        update("已完成 ${index + 1} 轮")
                        if (stopped()) return@withTimeout
                        if (index + 1 < target) delay(10_000)
                    }
                    if (stopped()) return@withTimeout
                    stage = "最终烘干前检查"
                    val last = snapshot()
                    if (stopped()) return@withTimeout
                    check(last.ready()) { "最后一轮后基站状态变化；未启动烘干" }
                    if (last.base == 0L) {
                        assertDevice()
                        stage = "最终烘干指令"
                        withTimeout(25_000) { r.stationLoop(StationAction.DRY_MOP) }
                    }
                }
                update(if (stopped()) "已停止后续循环" else "完成 ${dreame.washLoopProgress.value.completed} 轮，已保留或请求烘干")
            } catch (e: TimeoutCancellationException) {
                update("超时（$stage）：已停止后续指令，请查看机器状态")
            } catch (e: CancellationException) {
                update("后台任务已取消，不再发送指令")
                throw e
            } catch (e: Exception) {
                update(if (e is IllegalStateException) "已停止：${e.message ?: "状态不符合要求"}" else "读取或发送失败（$stage）：已停止后续指令")
            } finally {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val p = dreame.washLoopProgress.value
        val open = PendingIntent.getActivity(this, 310, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 311, Intent(this, WashLoopService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("${if (p.empty) "循环集尘" else "滚筒循环清洗"} ${p.completed}/${p.target}")
            .setContentText(p.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(p.text))
            .setProgress(p.target.coerceAtLeast(1), p.completed, false)
            .setContentIntent(open)
            .addAction(0, "本轮后停止", stop)
            .setOngoing(true).setOnlyAlertOnce(true).build()
    }

    private fun update(text: String) {
        dreame.washLoopProgress.value = dreame.washLoopProgress.value.copy(text = text)
        runCatching { getSystemService(NotificationManager::class.java).notify(ID, notification()) }
    }

    override fun onDestroy() {
        scope.cancel()
        wake?.let { if (it.isHeld) it.release() }
        if (ownsLoop) {
            dreame.washLoopActive.value = false
            dreame.washLoopStop.value = false
            dreame.onServiceDone()
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "aqua_wash_loop"
        private const val ID = 310
        private const val STOP = "dev.dreame.control.aquaadvanced.STOP_LOOP"
        fun start(context: Context, dreame: Dreame, count: Int, empty: Boolean = false) {
            val valid = if (empty) count in 1..3 && dreame.features.value.autoEmpty && dreame.features.value.selfWash else count in listOf(1, 3, 5) && dreame.features.value.selfWash
            if (dreame.washLoopActive.value || !dreame.foreground || dreame.busy.value.isNotEmpty() || dreame.robot == null || !valid) return
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "基站循环任务", NotificationManager.IMPORTANCE_LOW))
            if (!Notifier.allowed(context) || !manager.areNotificationsEnabled() || manager.getNotificationChannel(CHANNEL).importance == NotificationManager.IMPORTANCE_NONE) {
                dreame.washLoopProgress.value = WashLoopProgress(count, text = "请在系统设置中开启本应用的通知权限及滚筒循环清洗通知", empty = empty)
                return
            }
            dreame.washLoopProgress.value = WashLoopProgress(count, text = "正在启动后台服务", empty = empty)
            dreame.washLoopStop.value = false
            dreame.washLoopActive.value = true
            try {
                ContextCompat.startForegroundService(context, Intent(context, WashLoopService::class.java).putExtra("count", count).putExtra("empty", empty))
            } catch (_: Exception) {
                dreame.washLoopActive.value = false
                dreame.washLoopProgress.value = WashLoopProgress(count, text = "无法启动后台服务", empty = empty)
            }
        }
    }
}
