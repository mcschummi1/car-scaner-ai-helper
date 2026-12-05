package com.sebialex.agent.obd.diag

/**
 * Validates the structured part of an AI diagnostic answer (especially from small on-device
 * models): an acceptable answer lists likely causes and a check, and - unless the model is
 * really tiny - a verification target. Pure Kotlin, unit-testable.
 */
object DiagOutputValidator {

    /**
     * @param tier "tiny", "small" or anything else ("full"): tiny answers may skip the
     *             verification target without being rejected.
     * @return human-readable problems; empty when the answer is acceptable.
     */
    fun validate(answer: String, tier: String = "full"): List<String> {
        val problems = ArrayList<String>()
        if (answer.isBlank()) return listOf("answer is empty")
        val lower = answer.lowercase()
        val hasCauses = listOf("cause", "likely", "probable", "suspect").any { it in lower }
        if (!hasCauses) problems += "no likely causes listed"
        val hasCheck = listOf("check", "inspect", "clean", "measure", "test").any { it in lower }
        if (!hasCheck) problems += "no inspection or test step"
        if (tier != "tiny") {
            val hasVerify = listOf("verify", "confirm", "after the fix", "should read", "expected value").any { it in lower }
            if (!hasVerify) problems += "no post-fix verification target"
        }
        return problems
    }
}
