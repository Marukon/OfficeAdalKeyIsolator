package io.github.marukon.adalkeyisolator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticSanitizerTest {

    @Test
    fun redactsEmailsIsolatedAccountsTokensAndUserPaths() {
        val raw = buildString {
            append("Failed for alice.smith@contoso.com ")
            append("slot=bob.jones@fabrikam.org@@com.microsoft.office.word ")
            append("Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c ")
            append("refresh_token=super_secret_refresh_12345 ")
            append("path=/data/user/0/com.microsoft.office.word/files/token.bin ")
            append("ext=/storage/emulated/0/Download/secret.txt")
        }

        val sanitized = DiagnosticSanitizer.sanitizeReport(raw)

        assertFalse(sanitized.contains("alice.smith@contoso.com"))
        assertFalse(sanitized.contains("bob.jones@fabrikam.org"))
        assertFalse(sanitized.contains("eyJhbGciOi"))
        assertFalse(sanitized.contains("super_secret_refresh_12345"))
        assertFalse(sanitized.contains("/data/user/0/"))
        assertFalse(sanitized.contains("/storage/emulated/0/"))
        assertTrue(sanitized.contains("<redacted-email>"))
        assertTrue(sanitized.contains("<redacted-account>"))
        assertTrue(sanitized.contains("Bearer <redacted-token>"))
        assertTrue(sanitized.contains("refresh_token=<redacted>"))
        assertTrue(sanitized.contains("<redacted-path>"))
    }

    @Test
    fun preservesPackageNamesAndExceptionTypes() {
        val raw = "NoSuchMethodException: com.microsoft.office.word AdalKey_com.microsoft.office.word SharedPrefService.onBind"
        val sanitized = DiagnosticSanitizer.sanitizeInline(raw)
        assertEquals(raw, sanitized)
    }

    @Test
    fun boundsInlineReasonsAndStripsNewlinesAndPipes() {
        val longMsg = "NoSuchMethodException: " + "x".repeat(300) + "\nline2|pipe"
        val sanitized = DiagnosticSanitizer.sanitizeInline(longMsg)
        assertTrue(sanitized.length <= DiagnosticSanitizer.MAX_REASON_LENGTH)
        assertTrue(sanitized.endsWith("..."))
        assertFalse(sanitized.contains('\n'))
        assertFalse(sanitized.contains('|'))
    }

    @Test
    fun formatThrowableIncludesExceptionTypeAndSanitizedMessage() {
        val ex = NoSuchMethodException("Missing method for user@example.com in /data/user/10/com.microsoft.office.word/cache")
        val formatted = DiagnosticSanitizer.formatThrowable(ex)
        assertTrue(formatted.startsWith("NoSuchMethodException: "))
        assertFalse(formatted.contains("user@example.com"))
        assertFalse(formatted.contains("/data/user/10/"))
    }
}
