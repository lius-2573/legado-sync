package io.legado.app.help

/** Never keep raw server URLs, request headers, or multi-line exception bodies in the journal. */
internal object SyncLogPolicy {
    private val url = Regex("(?i)\\b(?:https?|davs?)://\\S+")
    private val secret = Regex("(?i)(?:authorization|password|token|cookie|密码)\\s*[:=].*")
    private val controls = Regex("[\\p{Cc}\\p{Cf}]+")

    fun label(value: String?): String = controls.replace(value.orEmpty(), " ").trim().take(48)

    fun message(value: String): String {
        val line = value.lineSequence().first().take(256)
        return controls.replace(secret.replace(url.replace(line, "…"), "…"), " ").trim().take(128)
    }

    // Keep the newest entry first. Identical polls replace rather than fill the journal.
    fun prepend(log: String, time: Long, message: String): String {
        val lines = log.lineSequence().filter { it.isNotBlank() }
        val skip = if (lines.firstOrNull()?.substringAfter('\t') == message) 1 else 0
        return (sequenceOf("$time\t$message") + lines.drop(skip)).take(80).joinToString("\n")
    }
}
