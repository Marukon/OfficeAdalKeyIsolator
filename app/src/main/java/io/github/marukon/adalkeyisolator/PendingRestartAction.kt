package io.github.marukon.adalkeyisolator

data class PendingRestartTarget(
    val packageName: String,
    val label: String,
)

sealed class RestartBannerAction {
    data object None : RestartBannerAction()
    data class OpenSingle(val target: PendingRestartTarget) : RestartBannerAction()
    data class ShowPicker(val targets: List<PendingRestartTarget>) : RestartBannerAction()
}

object PendingRestartAction {
    fun needsRestart(
        signatureVerified: Boolean,
        isoMismatch: Boolean,
        hasRunningProcess: Boolean,
        verMismatch: Boolean,
    ): Boolean = signatureVerified && (isoMismatch || (hasRunningProcess && verMismatch))

    fun shouldShowQuickAppInfo(
        needsRestart: Boolean,
        isExpanded: Boolean,
    ): Boolean = needsRestart && !isExpanded

    fun resolveBannerAction(targets: List<PendingRestartTarget>): RestartBannerAction = when (targets.size) {
        0 -> RestartBannerAction.None
        1 -> RestartBannerAction.OpenSingle(targets.first())
        else -> RestartBannerAction.ShowPicker(targets.toList())
    }
}
