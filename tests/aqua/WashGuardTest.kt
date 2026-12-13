package dev.dreame.control.ui

fun main() {
    fun sample(state: Long = 6, base: Long = 0, error: Long = 0, clean: Long = 0, dirty: Long = 0, water: Long = 0, charging: Long = 1, task: Long = 0) =
        WashGuard(listOf(state,error,charging,task,base,water,clean,dirty))
    val idle = sample(); val wash = sample(state=9,base=1); val dry=sample(state=8,base=2)
    val tests = linkedMapOf<String, () -> Unit>(
        "ready at dock" to { check(idle.ready()); check(dry.ready()) },
        "stale idle cannot count" to { val t=WashRoundTracker(); repeat(10){check(!t.observe(idle))} },
        "wash plus two ready samples" to { val t=WashRoundTracker(); check(!t.observe(wash));check(!t.observe(idle));check(t.observe(dry)) },
        "interrupted completion resets count" to { val t=WashRoundTracker();check(!t.observe(wash));check(!t.observe(idle));check(!t.observe(wash));check(!t.observe(idle));check(t.observe(idle)) },
        "fault blocks" to { check(runCatching{sample(error=4).checkSafe()}.isFailure) },
        "Aqua10 actual idle snapshot 68 permits start" to { val s=sample(state=13,error=68); s.checkSafe(); check(s.ready()) },
        "68 still blocks in error state" to { check(runCatching{sample(state=4,error=68).checkSafe()}.isFailure) },
        "68 does not bypass tank protection" to { check(runCatching{sample(state=13,error=68,dirty=1).checkSafe()}.isFailure) },
        "68 does not bypass unknown state" to { check(runCatching{sample(state=-1,error=68).checkSafe()}.isFailure) },
        "68 at completion counts only after washing" to { val t=WashRoundTracker(); val s=sample(state=13,error=68); check(!t.observe(s));check(!t.observe(wash));check(!t.observe(s));check(t.observe(s)) },
        "unknown reading blocks" to { check(runCatching{sample(water=-1).checkSafe()}.isFailure) },
        "water shortage blocks" to { check(runCatching{sample(clean=2).checkSafe()}.isFailure) },
        "dirty tank blocks" to { check(runCatching{sample(dirty=1).checkSafe()}.isFailure) },
        "water warning blocks" to { check(runCatching{sample(water=5).checkSafe()}.isFailure) },
        "off dock cannot start" to { check(!sample(charging=2).ready()) },
        "active task cannot start" to { check(!sample(task=1).ready()) },
        "paused wash blocks" to { check(runCatching{sample(state=21,base=4).checkSafe()}.isFailure) },
        "short snapshot rejected" to { check(runCatching{WashGuard(listOf(1L))}.isFailure) },
        "fault during round aborts" to { val t=WashRoundTracker();t.observe(wash);check(runCatching{t.observe(sample(dirty=1))}.isFailure) }
    )
    tests.forEach{ (name,test) -> test(); println("PASS $name") }; println("${tests.size} / ${tests.size} passed")
}
