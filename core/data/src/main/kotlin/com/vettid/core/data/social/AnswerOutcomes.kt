package com.vettid.core.data.social

/** (GC #20099) Which listed request's row says what its last answer came to. Pure. */
internal object AnswerOutcomes {
    /**
     * The outcome noted for each request in [list]; a request the vault referred again (it `replaces` another) that this phone
     * has not answered since says [AnswerOutcome.ASKED_AGAIN].
     */
    fun shown(noted: Map<String, AnswerOutcome>, list: List<Approval>): Map<String, AnswerOutcome> = buildMap {
        for (a in list) {
            val outcome = noted[a.key] ?: AnswerOutcome.ASKED_AGAIN.takeIf { referredAgain(a) }
            if (outcome != null) put(a.key, outcome)
        }
    }

    private fun referredAgain(a: Approval): Boolean =
        (a as? Approval.DeviceRequest)?.let { d -> d.replaces != null && d.replaces != d.id } == true
}
