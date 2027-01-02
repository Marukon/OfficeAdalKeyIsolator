package io.github.marukon.adalkeyisolator

internal object CardSummaryHelper {

    fun isPendingRestart(
        signatureVerified: Boolean,
        isoMismatch: Boolean,
        verMismatch: Boolean,
        isRunning: Boolean
    ): Boolean = signatureVerified && (isoMismatch || (isRunning && verMismatch))

    fun formatVersionMismatchSummary(isRunning: Boolean): String = if (isRunning) {
        "应用已更新，请强行停止后重新打开"
    } else {
        "应用已更新，重新打开后将刷新状态"
    }

    fun formatIsoMismatchSummary(expectedModeLabel: String): String =
        "策略已切换为「$expectedModeLabel」，请强行停止后重新打开"

    fun formatRunningHealthySummary(reportedIsoMode: String): String = when (reportedIsoMode) {
        "isolated" -> "运行中 · 独立账户保护已生效"
        "peer_guard" -> "运行中 · 共享账户防串号已生效"
        else -> "运行中 · 共享账户保护已生效"
    }

    fun formatRunningPartialHookSummary(): String =
        "运行中 · 部分保护已生效，点击查看详情"

    fun formatWaitingReceiptSummary(): String =
        "运行中 · 等待状态回执，点击刷新探测"

    fun formatIdleVerifiedSummary(): String =
        "当前未运行 · 上次运行状态正常"

    fun formatIdleReadySummary(): String =
        "尚未运行 · 打开一次即可验证"
}
