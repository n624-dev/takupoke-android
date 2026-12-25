package jp.n624.takupoke.core.mapping

/** The data sets of one sign-in. */
@JvmInline
value class AccountDataSelection(val rawValue: Int) {
    val isEmpty: Boolean get() = rawValue == 0

    /** Only known data sets, and at least one. */
    val isValid: Boolean get() = !isEmpty && this in all

    operator fun contains(other: AccountDataSelection): Boolean = rawValue and other.rawValue == other.rawValue
    operator fun plus(other: AccountDataSelection) = AccountDataSelection(rawValue or other.rawValue)
    operator fun minus(other: AccountDataSelection) = AccountDataSelection(rawValue and other.rawValue.inv())

    private fun intersects(other: AccountDataSelection): Boolean = rawValue and other.rawValue != 0

    val scope: String
        get() = listOfNotNull(
            "openid",
            "mapping.read".takeIf { intersects(mappings + times) },
            "links.read".takeIf { intersects(links + syllabus) },
        ).joinToString(" ")

    /** Links and syllabus data may be fetched from the school network without a Microsoft sign-in. */
    val permitsSchoolNetwork: Boolean get() = !isEmpty && this in links + syllabus

    fun acceptsAssurance(acr: String, amr: List<String>): Boolean =
        (acr == STRICT && amr == listOf("microsoft")) ||
            (permitsSchoolNetwork && acr == STANDARD && amr == listOf("school_network"))

    companion object {
        const val STANDARD = "urn:takunin:assurance:standard"
        const val STRICT = "urn:takunin:assurance:strict"

        val links = AccountDataSelection(1)
        val mappings = AccountDataSelection(2)
        val times = AccountDataSelection(4)

        /** Syllabus subjects, served with the links permission. */
        val syllabus = AccountDataSelection(8)
        val all = links + mappings + times + syllabus
    }
}
