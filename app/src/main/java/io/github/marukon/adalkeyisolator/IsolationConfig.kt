package io.github.marukon.adalkeyisolator

import android.content.SharedPreferences

enum class IsolationMode(val wireValue: String) {
    OFF("off"),
    PEER_GUARD("peer_guard"),
    FULL_ISOLATION("isolated");

    companion object {
        fun fromWire(wire: String?): IsolationMode = when (wire) {
            FULL_ISOLATION.wireValue -> FULL_ISOLATION
            PEER_GUARD.wireValue -> PEER_GUARD
            else -> OFF
        }
    }
}

object IsolationConfig {
    const val ACTION_PING = "io.github.marukon.adalkeyisolator.ACTION_PING"
    const val PERMISSION_PING = "io.github.marukon.adalkeyisolator.permission.PING_STATUS"
    const val EXTRA_CALLER_TOKEN = "io.github.marukon.adalkeyisolator.EXTRA_CALLER_TOKEN"
    const val PREF_MODULE_CONFIG = "module_config"
    const val KEY_ACCOUNT_ISOLATION_ENABLED = "account_isolation_enabled"
    const val KEY_ISOLATED_PACKAGES = "isolated_packages"

    fun isAuthorizedPingCaller(
        expectedPackage: String,
        tokenCreatorPackage: String?,
        sentFromPackage: String?,
        requireSentFromPackage: Boolean
    ): Boolean {
        if (expectedPackage.isBlank()) return false
        if (tokenCreatorPackage != expectedPackage) return false
        if (requireSentFromPackage) {
            return sentFromPackage == expectedPackage
        }
        return sentFromPackage == null || sentFromPackage == expectedPackage
    }

    fun resolveIsolatedPackages(prefs: SharedPreferences): Set<String> {
        return if (prefs.contains(KEY_ISOLATED_PACKAGES)) {
            prefs.getStringSet(KEY_ISOLATED_PACKAGES, emptySet())
                ?.filterTo(LinkedHashSet()) { it in StatusProvider.TARGET_PACKAGE_SET }
                .orEmpty()
        } else if (prefs.getBoolean(KEY_ACCOUNT_ISOLATION_ENABLED, false)) {
            StatusProvider.TARGET_PACKAGE_SET
        } else {
            emptySet()
        }
    }

    fun computeMode(pkg: String, isolatedPackages: Set<String>): IsolationMode = when {
        pkg in isolatedPackages -> IsolationMode.FULL_ISOLATION
        isolatedPackages.isNotEmpty() -> IsolationMode.PEER_GUARD
        else -> IsolationMode.OFF
    }

    fun formatPeerSignature(isolatedPackages: Set<String>): String =
        isolatedPackages.sorted().joinToString(",")
}
