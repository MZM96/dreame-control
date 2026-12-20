package dev.dreame.control.ui

/** Unknown or unsupported telemetry fails closed. */
internal class WashGuard(v: List<Long>) {
    init { require(v.size == 8) { "状态字段数量错误" } }
    val state = v[0]; val error = v[1]; val charging = v[2]; val task = v[3]
    val base = v[4]; val water = v[5]; val clean = v[6]; val dirty = v[7]
    fun summary() = "状态=$state ${if (error == 114L && state != 4L) "提示=114（清洁拖布）" else "故障=$error"} 充电=$charging 任务=$task 基站=$base 缺水=$water 清水箱=$clean 污水箱=$dirty"
    fun checkSafe() {
        // Known reminder 114 (CleanMopPad) is non-blocking only outside the robot error state.
        // Keep the raw code visible and all water, station and state interlocks below intact.
        check(error == 0L || (error in listOf(68L, 114L) && state != 4L)) { "故障状态 $error（-1 表示无法读取）" }
        check(water in 0L..1L && clean == 0L && dirty == 0L) { "水箱异常或未知：$water/$clean/$dirty" }
        check(base in listOf(0L, 1L, 2L, 3L, 5L) && state in listOf(0L, 6L, 8L, 9L, 10L, 13L, 19L, 20L)) { "未知运行状态：$state/$base" }
        check(charging in 1L..3L && task >= 0L) { "充电或任务状态未知" }
    }
    fun ready() = task == 0L && charging in listOf(1L, 3L) &&
        ((base == 0L && state in listOf(0L, 6L, 13L)) || (base == 2L && state == 8L))
    fun washing() = base == 1L && state == 9L
}
internal class WashRoundTracker {
    var seenWash = false
        private set
    private var endSamples = 0
    fun observe(s: WashGuard): Boolean {
        s.checkSafe()
        if (s.washing()) seenWash = true
        endSamples = if (seenWash && s.ready()) endSamples + 1 else 0
        return endSamples >= 2
    }
}
