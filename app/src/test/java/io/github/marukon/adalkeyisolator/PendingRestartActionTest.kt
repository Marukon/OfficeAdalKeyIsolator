package io.github.marukon.adalkeyisolator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingRestartActionTest {

    @Test
    fun needsRestartMatchesVerifiedIsolationOrRunningVersionMismatch() {
        assertTrue(
            PendingRestartAction.needsRestart(
                signatureVerified = true,
                isoMismatch = true,
                hasRunningProcess = true,
                verMismatch = false,
            )
        )
        assertTrue(
            PendingRestartAction.needsRestart(
                signatureVerified = true,
                isoMismatch = false,
                hasRunningProcess = true,
                verMismatch = true,
            )
        )
        assertFalse(
            PendingRestartAction.needsRestart(
                signatureVerified = true,
                isoMismatch = false,
                hasRunningProcess = false,
                verMismatch = true,
            )
        )
        assertFalse(
            PendingRestartAction.needsRestart(
                signatureVerified = false,
                isoMismatch = true,
                hasRunningProcess = true,
                verMismatch = true,
            )
        )
        assertFalse(
            PendingRestartAction.needsRestart(
                signatureVerified = true,
                isoMismatch = false,
                hasRunningProcess = true,
                verMismatch = false,
            )
        )
    }

    @Test
    fun quickAppInfoOnlyShowsWhenPendingAndCollapsed() {
        assertTrue(PendingRestartAction.shouldShowQuickAppInfo(needsRestart = true, isExpanded = false))
        assertFalse(PendingRestartAction.shouldShowQuickAppInfo(needsRestart = true, isExpanded = true))
        assertFalse(PendingRestartAction.shouldShowQuickAppInfo(needsRestart = false, isExpanded = false))
        assertFalse(PendingRestartAction.shouldShowQuickAppInfo(needsRestart = false, isExpanded = true))
    }

    @Test
    fun resolveBannerActionHandlesZeroOneAndMultipleTargets() {
        assertEquals(
            RestartBannerAction.None,
            PendingRestartAction.resolveBannerAction(emptyList())
        )

        val word = PendingRestartTarget("com.microsoft.office.word", "Microsoft Word")
        assertEquals(
            RestartBannerAction.OpenSingle(word),
            PendingRestartAction.resolveBannerAction(listOf(word))
        )

        val excel = PendingRestartTarget("com.microsoft.office.excel", "Microsoft Excel")
        assertEquals(
            RestartBannerAction.ShowPicker(listOf(word, excel)),
            PendingRestartAction.resolveBannerAction(listOf(word, excel))
        )
    }
}
