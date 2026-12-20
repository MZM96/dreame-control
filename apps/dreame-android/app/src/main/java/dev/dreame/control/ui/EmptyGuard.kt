package dev.dreame.control.ui

/** Explicit auto-empty interlocks. Read-only observations; no firmware override. */
internal class EmptyGuard(v: List<Long>) {
    init { require(v.size == 8) }
    val state = v[0]; val error = v[1]; val charging = v[2]; val task = v[3]
    val wash = v[4]; val availability = v[5]; val empty = v[6]; val bag = v[7]
    fun summary() = "状态=$state ${if (error == 114L && state != 4L) "提示=114（清洁拖布）" else "故障=$error"} 充电=$charging 任务=$task 回洗=$wash 集尘可用=$availability 集尘=$empty 尘袋=$bag"
    fun checkSafe() {
        // 114 is a maintenance reminder, not a reason to stop an otherwise safe auto-empty.
        // Keep the error-state, dust bag, availability, wash and task checks below unchanged.
        check(error == 0L || (error in listOf(68L, 114L) && state != 4L)) { "故障或未知：$error" }
        check(bag == 0L) { "尘袋异常或未知：$bag" }
        check(availability in 0L..1L) { "集尘过度使用、不可用或未知：$availability" }
        check(empty in 0L..1L) { "集尘未执行或状态异常：$empty" }
        check(wash == 0L && charging in 1L..3L && task >= 0L && state in listOf(0L, 6L, 13L, 22L, 34L)) { "基站或机器状态不适合集尘" }
    }
    fun ready() = empty == 0L && availability == 1L && task == 0L && charging in listOf(1L,3L) && state in listOf(0L,6L,13L)
}
internal class EmptyRoundTracker {
    var seenActive = false
        private set
    private var endSamples = 0
    fun observe(s: EmptyGuard): Boolean {
        s.checkSafe()
        if (s.empty == 1L) seenActive = true
        endSamples = if (seenActive && s.ready()) endSamples + 1 else 0
        return endSamples >= 2
    }
}
