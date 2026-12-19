package run.freefall.android

/** Platform-neutral question/answer contract. Wire adapters must normalize to 0..1. */
enum class DecisionQuestion(val wireName: String) {
    DONE("step_done"), RISK("risk"), REPLAN("needs_replan"), ADDRESSED("addressed_to_agent")
}

object DecisionPolicy {
    private fun policy(kind: String,value: Double?): Boolean =
        RustBrain.call("op" to "policy","kind" to kind,"value" to value?.takeIf { it.isFinite() }) as Boolean
    fun valid(value: Double?) = policy("valid",value)
    fun earlyDone(value: Double?) = policy("early_done",value)
    fun verifiedDone(value: Double?) = policy("verified_done",value)
    fun replan(value: Double?) = policy("replan",value)
    fun askRisk(value: Double?) = policy("ask_risk",value)
}
