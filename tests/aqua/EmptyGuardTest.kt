package dev.dreame.control.ui
fun main() {
    fun sample(state: Long = 13, error: Long = 68, charging: Long = 1, task: Long = 0, wash: Long = 0, availability: Long = 1, empty: Long = 0, bag: Long = 0) =
        EmptyGuard(listOf(state,error,charging,task,wash,availability,empty,bag))
    val idle = sample()
    val active = sample(state=22,empty=1,availability=0)
    check(idle.ready()); idle.checkSafe()
    val t = EmptyRoundTracker()
    repeat(5) { check(!t.observe(idle)) }
    check(!t.observe(active)); check(!t.observe(idle)); check(t.observe(idle))
    for (s in listOf(sample(availability=2),sample(bag=1),sample(bag=-1),sample(error=4),sample(state=4),sample(empty=2),sample(wash=1))) {
        check(runCatching { s.checkSafe() }.isFailure)
    }
    check(!sample(charging=2).ready())
    check(!sample(task=1).ready())
    check(!sample(availability=0).ready())
    println("Empty guard regression checks passed")
}
