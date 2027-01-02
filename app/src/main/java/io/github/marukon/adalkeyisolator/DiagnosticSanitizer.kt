package io.github.marukon.adalkeyisolator

object DiagnosticSanitizer {
    const val MAX_REASON_LENGTH = 120
    const val MAX_ERROR_LENGTH = 400

    private val ISOLATED_ACCOUNT_REGEX = Regex("""[^\s,;:'"()\[\]]+@@[A-Za-z0-9._-]+""")
    private val EMAIL_REGEX = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
    private val JWT_REGEX = Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b""")
    private val BEARER_REGEX = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{6,}""")
    private val SECRET_KV_REGEX = Regex(
        """(?i)\b(access_token|refresh_token|id_token|auth_token|token|secret|password|account_name|account|upn|login_hint)\s*([:=])\s*([^\s,;'"&)}\]]+)"""
    )
    private val USER_PATH_REGEX = Regex(
        """(?:/data/user(?:_de)?/\d+|/storage/emulated/\d+|/mnt/user/\d+|/Users/[^/\s]+|/home/[^/\s]+)(?:/[^\s,;:'"()\[\]]*)?"""
    )
    private val WHITESPACE_RUN_REGEX = Regex("""\s+""")

    fun sanitizeInline(raw: String?, maxLength: Int = MAX_REASON_LENGTH): String {
        if (raw.isNullOrBlank()) return ""
        val singleLine = raw
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace('|', '/')
        val redacted = redactSensitive(singleLine)
            .replace(WHITESPACE_RUN_REGEX, " ")
            .trim()
        return truncate(redacted, maxLength)
    }

    fun sanitizeError(raw: String?, maxLength: Int = MAX_ERROR_LENGTH): String =
        sanitizeInline(raw, maxLength)

    fun formatThrowable(t: Throwable, maxLength: Int = MAX_REASON_LENGTH): String {
        val typeName = t.javaClass.simpleName.ifBlank { t.javaClass.name }
        val message = sanitizeInline(t.message, maxLength)
        val combined = if (message.isEmpty()) typeName else "$typeName: $message"
        return truncate(combined, maxLength)
    }

    fun sanitizeReport(raw: String): String {
        if (raw.isEmpty()) return ""
        return raw.lineSequence()
            .joinToString("\n") { line -> redactSensitive(line) }
    }

    private fun redactSensitive(input: String): String {
        var out = input
        out = ISOLATED_ACCOUNT_REGEX.replace(out, "<redacted-account>")
        out = EMAIL_REGEX.replace(out, "<redacted-email>")
        out = JWT_REGEX.replace(out, "<redacted-token>")
        out = BEARER_REGEX.replace(out, "Bearer <redacted-token>")
        out = SECRET_KV_REGEX.replace(out) { m -> "${m.groupValues[1]}${m.groupValues[2]}<redacted>" }
        out = USER_PATH_REGEX.replace(out, "<redacted-path>")
        return out
    }

    private fun truncate(text: String, maxLength: Int): String {
        if (maxLength <= 0 || text.length <= maxLength) return text
        if (maxLength <= 3) return text.take(maxLength)
        return text.take(maxLength - 3).trimEnd() + "..."
    }
}
