package jp.n624.takupoke.core.mapping

/** Only lesson times still require a school account. Reject old selection masks. */
@JvmInline
value class AccountDataSelection(val rawValue: Int) {
    val isValid get() = this == times
    val scope get() = if (isValid) "openid mapping.read" else ""

    fun acceptsAssurance(acr: String, amr: List<String>) =
        isValid && acr == STRICT && amr == listOf("microsoft")

    companion object {
        const val STRICT = "urn:takunin:assurance:strict"
        val times = AccountDataSelection(4)
    }
}
