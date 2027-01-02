package io.github.marukon.adalkeyisolator

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process

class StatusProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (!isAuthorizedReportCaller(
                method = method,
                arg = arg,
                hasExtras = extras != null,
                callingUid = Binder.getCallingUid(),
                myUid = Process.myUid(),
                packagesForUid = { uid -> ctx.packageManager.getPackagesForUid(uid) },
                isVerifiedPackage = { pkg -> OfficePackageVerifier.isVerifiedOfficePackage(ctx.packageManager, pkg) },
            )
        ) {
            return null
        }

        saveReport(ctx, arg!!, extras!!)
        return Bundle().apply { putBoolean("ok", true) }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        const val AUTHORITY = "io.github.marukon.adalkeyisolator.status"
        const val METHOD_REPORT = "report"
        const val PREF_HOOK_STATUS = "hook_status"

        const val KEY_BOOT_HOOK_COUNT = "boot_hooks"
        const val KEY_MSAL_HOOK_COUNT = "msal_hooks"
        const val KEY_REWRITE_COUNT = "rewrite_count"
        const val KEY_PROCESS_NAME = "process_name"
        const val KEY_VERSION_NAME = "version_name"
        const val KEY_HOOK_DETAILS = "hook_details"
        const val KEY_ERROR = "error"
        const val KEY_ACCOUNT_ISOLATION_ENABLED = "account_isolation_enabled"
        const val KEY_ISOLATION_MODE = "isolation_mode"
        const val KEY_ISOLATED_PEERS_SIGNATURE = "isolated_peers_sig"
        const val KEY_SSO_HOOK_COUNT = "sso_hooks"
        const val KEY_SSO_BLOCK_COUNT = "sso_blocks"
        const val KEY_SSO_DETAILS = "sso_details"
        const val KEY_HOOK_HEALTH = "hook_health"

        val TARGET_PACKAGE_SET = setOf(
            "com.microsoft.office.excel",
            "com.microsoft.office.word",
            "com.microsoft.office.powerpoint",
            "com.microsoft.office.onenote",
            "com.microsoft.office.officehubrow",
        )

        internal fun isAuthorizedReportCaller(
            method: String,
            arg: String?,
            hasExtras: Boolean,
            callingUid: Int,
            myUid: Int,
            packagesForUid: (Int) -> Array<String>?,
            isVerifiedPackage: (String) -> Boolean,
        ): Boolean {
            if (method != METHOD_REPORT || arg.isNullOrBlank() || !hasExtras) return false
            if (arg !in TARGET_PACKAGE_SET) return false
            if (callingUid != myUid) {
                val pkgs = packagesForUid(callingUid) ?: return false
                if (arg !in pkgs) return false
                if (!isVerifiedPackage(arg)) return false
            }
            return true
        }

        fun saveReport(ctx: Context, pkg: String, extras: Bundle) {
            val prefs = ctx.getSharedPreferences(PREF_HOOK_STATUS, Context.MODE_PRIVATE)
            val prevVersion = prefs.getString("${pkg}_version", "").orEmpty()
            val prevRewrites = prefs.getInt("${pkg}_rewrite_count", 0)
            val prevSsoBlocks = prefs.getInt("${pkg}_sso_blocks", 0)
            val prevIsoMode = prefs.getString("${pkg}_isolation_mode", "").orEmpty()
            val newRewrites = extras.getInt(KEY_REWRITE_COUNT, 0)
            val bootCount = extras.getInt(KEY_BOOT_HOOK_COUNT, 0)
            val msalCount = extras.getInt(KEY_MSAL_HOOK_COUNT, 0)
            val processName = extras.getString(KEY_PROCESS_NAME).orEmpty()
            val versionName = extras.getString(KEY_VERSION_NAME).orEmpty()
            val hookDetails = extras.getString(KEY_HOOK_DETAILS).orEmpty()
            val error = DiagnosticSanitizer.sanitizeError(extras.getString(KEY_ERROR))
            val hookHealth = HookHealthCodec.sanitizeSerialized(extras.getString(KEY_HOOK_HEALTH))
            val isoEnabled = extras.getBoolean(KEY_ACCOUNT_ISOLATION_ENABLED, false)
            val isoMode = extras.getString(KEY_ISOLATION_MODE).orEmpty().ifEmpty {
                if (isoEnabled) "isolated" else "off"
            }
            val isolatedPeersSig = extras.getString(KEY_ISOLATED_PEERS_SIGNATURE).orEmpty()
            val ssoHooks = extras.getInt(KEY_SSO_HOOK_COUNT, 0)
            val newSsoBlocks = extras.getInt(KEY_SSO_BLOCK_COUNT, 0)
            val ssoDetails = extras.getString(KEY_SSO_DETAILS).orEmpty()

            val versionChanged = prevVersion.isNotEmpty() && versionName.isNotEmpty() && prevVersion != versionName
            val effectiveRewrites = if (versionChanged) {
                newRewrites
            } else {
                maxOf(prevRewrites, newRewrites)
            }
            val effectiveSsoBlocks = if (isoMode == "off" || versionChanged || prevIsoMode != isoMode || newSsoBlocks > 0) {
                newSsoBlocks
            } else {
                prevSsoBlocks
            }

            prefs.edit()
                .putInt("${pkg}_boot_hooks", bootCount)
                .putInt("${pkg}_msal_hooks", msalCount)
                .putInt("${pkg}_rewrite_count", effectiveRewrites)
                .putString("${pkg}_process", processName)
                .putString("${pkg}_version", versionName)
                .putString("${pkg}_hook_details", hookDetails)
                .putString("${pkg}_error", error)
                .putString("${pkg}_hook_health", hookHealth)
                .putBoolean("${pkg}_account_isolation_enabled", isoMode == "isolated")
                .putString("${pkg}_isolation_mode", isoMode)
                .putString("${pkg}_isolated_peers_sig", isolatedPeersSig)
                .putInt("${pkg}_sso_hooks", ssoHooks)
                .putInt("${pkg}_sso_blocks", effectiveSsoBlocks)
                .putString("${pkg}_sso_details", ssoDetails)
                .putLong("${pkg}_updated_at", System.currentTimeMillis())
                .apply()
        }
    }
}
