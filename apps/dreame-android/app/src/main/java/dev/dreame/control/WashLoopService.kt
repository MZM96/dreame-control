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
import dev.dreame.control.ui.WashGuard
import dev.dreame.control.ui.WashRoundTracker
import kotlinx.coroutines.*
import uniffi.dreame_ffi.StationAction

data class WashLoopProgress(val target: Int = 0, val completed: Int = 0, val text: String = "待机", val diagnostic: String = "")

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
        if (!dreame.washLoopActive.value || target !in listOf(1, 3, 5) || r == null || !dreame.features.value.selfWash) {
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
            try {
                fun assertDevice() {
                    check(dreame.robot === r) { "设备连接已更换" }
                }
                fun stopped() = dreame.washLoopStop.value
                suspend fun snapshot(): WashGuard {
                    assertDevice()
                    return withTimeout(25_000) { WashGuard(r.washLoopGuard()) }.also {
                        assertDevice()
                        dreame.washLoopProgress.value = dreame.washLoopProgress.value.copy(diagnostic = it.summary())
                        it.checkSafe()
                    }
                }
                withTimeout(45 * 60_000L) {
                    repeat(target) { index ->
                        if (stopped()) return@withTimeout
                        var s = snapshot()
                        check(s.ready()) { "机器未在基站待机，或已有任务" }
                        if (stopped()) return@withTimeout
                        if (s.base == 2L) {
                            assertDevice()
                            update("停止本轮前的烘干")
                            withTimeout(25_000) { r.station(StationAction.STOP_DRYING) }
                            withTimeout(60_000) {
                                do { delay(3_000); s = snapshot() } while (s.base == 2L)
                            }
                            check(s.ready() && s.base == 0L) { "烘干后未进入待机" }
                        }
                        if (stopped()) return@withTimeout
                        assertDevice()
                        update("启动第 ${index + 1} / $target 轮")
                        withTimeout(25_000) { r.station(StationAction.WASH_MOP) }
                        val tracker = WashRoundTracker()
                        withTimeout(12 * 60_000L) {
                            val start = android.os.SystemClock.elapsedRealtime()
                            while (true) {
                                delay(4_000)
                                s = snapshot()
                                val ended = tracker.observe(s)
                                if (!tracker.seenWash) check(android.os.SystemClock.elapsedRealtime() - start < 90_000L) { "未收到洗涤启动确认" }
                                update(if (stopped()) "本轮结束后停止" else "第 ${index + 1} 轮：" + if (tracker.seenWash) "清洗中/确认结束" else "等待启动")
                                if (ended) break
                            }
                        }
                        dreame.washLoopProgress.value = dreame.washLoopProgress.value.copy(completed = index + 1)
                        update("已完成 ${index + 1} 轮")
                        if (stopped()) return@withTimeout
                        if (index + 1 < target) delay(10_000)
                    }
                    if (stopped()) return@withTimeout
                    val last = snapshot()
                    if (stopped()) return@withTimeout
                    check(last.ready()) { "最后一轮后基站状态变化；未启动烘干" }
                    if (last.base == 0L) {
                        assertDevice()
                        withTimeout(25_000) { r.station(StationAction.DRY_MOP) }
                    }
                }
                update(if (stopped()) "已停止后续循环" else "完成 ${dreame.washLoopProgress.value.completed} 轮，已保留或请求烘干")
            } catch (e: TimeoutCancellationException) {
                update("超时：已停止后续指令，请查看机器状态")
            } catch (e: CancellationException) {
                update("后台任务已取消，不再发送指令")
                throw e
            } catch (e: Exception) {
                update(if (e is IllegalStateException) "已停止：${e.message ?: "状态不符合要求"}" else "读取或发送失败：已停止后续指令")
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
            .setContentTitle("滚筒循环清洗 ${p.completed}/${p.target}")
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
        fun start(context: Context, dreame: Dreame, count: Int) {
            if (dreame.washLoopActive.value || !dreame.foreground || dreame.busy.value.isNotEmpty() || dreame.robot == null || count !in listOf(1, 3, 5)) return
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "滚筒循环清洗", NotificationManager.IMPORTANCE_LOW))
            if (!Notifier.allowed(context) || !manager.areNotificationsEnabled() || manager.getNotificationChannel(CHANNEL).importance == NotificationManager.IMPORTANCE_NONE) {
                dreame.washLoopProgress.value = WashLoopProgress(count, text = "请在系统设置中开启本应用的通知权限及滚筒循环清洗通知")
                return
            }
            dreame.washLoopProgress.value = WashLoopProgress(count, text = "正在启动后台服务")
            dreame.washLoopStop.value = false
            dreame.washLoopActive.value = true
            try {
                ContextCompat.startForegroundService(context, Intent(context, WashLoopService::class.java).putExtra("count", count))
            } catch (_: Exception) {
                dreame.washLoopActive.value = false
                dreame.washLoopProgress.value = WashLoopProgress(count, text = "无法启动后台服务")
            }
        }
    }
}
