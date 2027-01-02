package io.github.marukon.adalkeyisolator

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CardSummaryHelperTest {

    @Test
    fun isPendingRestart_trueForIsoMismatchWhenVerified() {
        assertTrue(
            CardSummaryHelper.isPendingRestart(
                signatureVerified = true,
                isoMismatch = true,
                verMismatch = false,
                isRunning = true
            )
        )
    }

    @Test
    fun isPendingRestart_trueForRunningVersionMismatchWhenVerified() {
        assertTrue(
            CardSummaryHelper.isPendingRestart(
                signatureVerified = true,
                isoMismatch = false,
                verMismatch = true,
                isRunning = true
            )
        )
    }

    @Test
    fun isPendingRestart_falseForStoppedVersionMismatch() {
        assertFalse(
            CardSummaryHelper.isPendingRestart(
                signatureVerified = true,
                isoMismatch = false,
                verMismatch = true,
                isRunning = false
            )
        )
    }

    @Test
    fun isPendingRestart_falseWhenSignatureUnverified() {
        assertFalse(
            CardSummaryHelper.isPendingRestart(
                signatureVerified = false,
                isoMismatch = true,
                verMismatch = true,
                isRunning = true
            )
        )
    }

    @Test
    fun isPendingRestart_falseWhenHealthy() {
        assertFalse(
            CardSummaryHelper.isPendingRestart(
                signatureVerified = true,
                isoMismatch = false,
                verMismatch = false,
                isRunning = true
            )
        )
    }

    @Test
    fun collapsedSummaries_excludeInternalDiagnosticJargon() {
        val summaries = listOf(
            CardSummaryHelper.formatVersionMismatchSummary(isRunning = true),
            CardSummaryHelper.formatVersionMismatchSummary(isRunning = false),
            CardSummaryHelper.formatIsoMismatchSummary("独立账户"),
            CardSummaryHelper.formatIsoMismatchSummary("共享账户（防串号）"),
            CardSummaryHelper.formatIsoMismatchSummary("共享账户"),
            CardSummaryHelper.formatRunningHealthySummary("isolated"),
            CardSummaryHelper.formatRunningHealthySummary("peer_guard"),
            CardSummaryHelper.formatRunningHealthySummary("off"),
            CardSummaryHelper.formatRunningPartialHookSummary(),
            CardSummaryHelper.formatWaitingReceiptSummary(),
            CardSummaryHelper.formatIdleVerifiedSummary(),
            CardSummaryHelper.formatIdleReadySummary()
        )

        val forbiddenTokens = listOf("PID", "KeyStore", "MSAL")
        for (summary in summaries) {
            for (token in forbiddenTokens) {
                assertFalse("Collapsed summary '$summary' should not contain '$token'", summary.contains(token, ignoreCase = true))
            }
        }
    }

    @Test
    fun isoMismatchSummary_includesForceStopInstructionAndModeLabel() {
        val summary = CardSummaryHelper.formatIsoMismatchSummary("共享账户（防串号）")
        assertTrue(summary.contains("共享账户（防串号）"))
        assertTrue(summary.contains("强行停止"))
        assertTrue("Summary should stay concise for two-line 360dp cards", summary.length <= 32)
    }
}
