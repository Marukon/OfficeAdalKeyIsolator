package io.github.marukon.adalkeyisolator

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.transition.TransitionManager
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class MainActivity : AppCompatActivity() {

    private lateinit var llRootContent: LinearLayout
    private lateinit var tvVersionBadge: TextView
    private lateinit var btnRefresh: MaterialButton
    private lateinit var flHeroIconBg: FrameLayout
    private lateinit var ivHeroIcon: ImageView
    private lateinit var tvStatus: TextView
    private lateinit var tvHookSummary: TextView
    private lateinit var tvStatVerified: TextView
    private lateinit var tvStatIsolated: TextView
    private lateinit var tvStatActivity: TextView
    private lateinit var btnRequestScope: MaterialButton
    private lateinit var cardRestartBanner: MaterialCardView
    private lateinit var tvRestartBannerTitle: TextView
    private lateinit var btnPresetAllShared: MaterialButton
    private lateinit var btnPresetAllIsolated: MaterialButton
    private lateinit var llInstalledList: LinearLayout
    private lateinit var tvNoInstalled: TextView
    private lateinit var cardUninstalled: MaterialCardView
    private lateinit var tvUninstalledHeader: TextView
    private lateinit var ivUninstalledChevron: ImageView
    private lateinit var tvUninstalledBody: TextView
    private lateinit var cardGuide: MaterialCardView
    private lateinit var ivGuideChevron: ImageView
    private lateinit var tvGuideBody: TextView

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val compatCacheStore = CompatCache<CompatCheckResult>()
    private val refreshCoalescer = RefreshCoalescer { req, onComplete ->
        executeRefresh(req, onComplete)
    }

    @Volatile
    private var xposedService: XposedService? = null

    private val isolatedPackages = LinkedHashSet<String>()
    private var compatCache: Map<String, CompatCheckResult> = emptyMap()
    private val expandedPackages = mutableSetOf<String>()
    private var uninstalledExpanded = false
    private var guideExpanded = false
    private var skipNextResumeRefresh = false

    data class CompatCheckResult(
        val installed: Boolean,
        val uid: Int = -1,
        val versionName: String = "",
        val appIcon: Drawable? = null,
        val matchedItems: Int = 0,
        val totalItems: Int = 4,
        val variantLabel: String = "",
        val missingDetails: List<String> = emptyList()
    )

    private enum class HealthState {
        ISOLATED_OK,
        FULL_SUCCESS,
        READY,
        WARN,
        ERROR,
        DISCONNECTED
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        llRootContent = findViewById(R.id.llRootContent)
        tvVersionBadge = findViewById(R.id.tvVersionBadge)
        btnRefresh = findViewById(R.id.btnRefresh)
        flHeroIconBg = findViewById(R.id.flHeroIconBg)
        ivHeroIcon = findViewById(R.id.ivHeroIcon)
        tvStatus = findViewById(R.id.tvStatus)
        tvHookSummary = findViewById(R.id.tvHookSummary)
        tvStatVerified = findViewById(R.id.tvStatVerified)
        tvStatIsolated = findViewById(R.id.tvStatIsolated)
        tvStatActivity = findViewById(R.id.tvStatActivity)
        btnRequestScope = findViewById(R.id.btnRequestScope)
        cardRestartBanner = findViewById(R.id.cardRestartBanner)
        tvRestartBannerTitle = findViewById(R.id.tvRestartBannerTitle)
        btnPresetAllShared = findViewById(R.id.btnPresetAllShared)
        btnPresetAllIsolated = findViewById(R.id.btnPresetAllIsolated)
        llInstalledList = findViewById(R.id.llInstalledList)
        tvNoInstalled = findViewById(R.id.tvNoInstalled)
        cardUninstalled = findViewById(R.id.cardUninstalled)
        tvUninstalledHeader = findViewById(R.id.tvUninstalledHeader)
        ivUninstalledChevron = findViewById(R.id.ivUninstalledChevron)
        tvUninstalledBody = findViewById(R.id.tvUninstalledBody)
        cardGuide = findViewById(R.id.cardGuide)
        ivGuideChevron = findViewById(R.id.ivGuideChevron)
        tvGuideBody = findViewById(R.id.tvGuideBody)

        applySystemBarInsets()

        tvVersionBadge.text = "v${BuildConfig.VERSION_NAME}"
        tintPill(tvVersionBadge, R.color.surface_tonal, R.color.text_secondary)

        btnRefresh.setOnClickListener { refreshAll(pingRunning = true, retryIncomplete = true) }
        btnRequestScope.setOnClickListener { requestMissingScopes() }
        btnPresetAllShared.setOnClickListener { applyPreset(isolateAll = false) }
        btnPresetAllIsolated.setOnClickListener { applyPreset(isolateAll = true) }

        cardUninstalled.setOnClickListener {
            TransitionManager.beginDelayedTransition(llRootContent)
            uninstalledExpanded = !uninstalledExpanded
            tvUninstalledBody.visibility = if (uninstalledExpanded) View.VISIBLE else View.GONE
            ivUninstalledChevron.animate().rotation(if (uninstalledExpanded) 180f else 0f).setDuration(180).start()
        }

        cardGuide.setOnClickListener {
            TransitionManager.beginDelayedTransition(llRootContent)
            guideExpanded = !guideExpanded
            tvGuideBody.visibility = if (guideExpanded) View.VISIBLE else View.GONE
            ivGuideChevron.animate().rotation(if (guideExpanded) 180f else 0f).setDuration(180).start()
        }

        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(service: XposedService) {
                xposedService = service
                val loaded = runCatching {
                    IsolationConfig.resolveIsolatedPackages(
                        service.getRemotePreferences(IsolationConfig.PREF_MODULE_CONFIG)
                    )
                }.getOrDefault(emptySet())
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    isolatedPackages.clear()
                    isolatedPackages.addAll(loaded)
                    updateHeaderStatus(service)
                    refreshAll(pingRunning = true)
                }
            }

            override fun onServiceDied(service: XposedService) {
                xposedService = null
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    showDisconnected()
                    renderCards()
                }
            }
        })

        skipNextResumeRefresh = true
        refreshAll(pingRunning = true)
    }

    private fun applySystemBarInsets() {
        val baseLeft = llRootContent.paddingLeft
        val baseTop = llRootContent.paddingTop
        val baseRight = llRootContent.paddingRight
        val baseBottom = llRootContent.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(llRootContent) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }
    }

    override fun onResume() {
        super.onResume()
        if (skipNextResumeRefresh) {
            skipNextResumeRefresh = false
            return
        }
        refreshAll(pingRunning = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        refreshCoalescer.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
    }

    private fun installedTargetPackages(): List<Pair<String, String>> =
        TARGET_PACKAGES.filter { (pkg, _) -> compatCache[pkg]?.installed == true }

    private fun applyPreset(isolateAll: Boolean) {
        val service = xposedService
        if (service == null) {
            Toast.makeText(this, R.string.toast_connect_lsp_first, Toast.LENGTH_SHORT).show()
            return
        }
        val targetSet = if (isolateAll) {
            installedTargetPackages().mapTo(LinkedHashSet()) { it.first }
        } else {
            emptySet()
        }
        if (targetSet == isolatedPackages) return
        persistIsolatedPackages(service, targetSet)
    }

    private fun setPackageIsolated(pkg: String, isolated: Boolean): Boolean {
        val service = xposedService
        if (service == null) {
            Toast.makeText(this, R.string.toast_connect_lsp_first, Toast.LENGTH_SHORT).show()
            return false
        }
        val next = LinkedHashSet(isolatedPackages)
        if (isolated) next.add(pkg) else next.remove(pkg)
        return persistIsolatedPackages(service, next)
    }

    private fun persistIsolatedPackages(service: XposedService, next: Set<String>): Boolean {
        val saved = runCatching {
            service.getRemotePreferences(IsolationConfig.PREF_MODULE_CONFIG)
                .edit()
                .putStringSet(IsolationConfig.KEY_ISOLATED_PACKAGES, HashSet(next))
                .putBoolean(IsolationConfig.KEY_ACCOUNT_ISOLATION_ENABLED, next.isNotEmpty())
                .apply()
            true
        }.getOrDefault(false)
        return if (saved) {
            isolatedPackages.clear()
            isolatedPackages.addAll(next)
            Toast.makeText(this, R.string.toast_isolation_saved_restart, Toast.LENGTH_LONG).show()
            renderCards()
            true
        } else {
            Toast.makeText(this, R.string.toast_isolation_save_failed, Toast.LENGTH_SHORT).show()
            false
        }
    }

    private fun updateHeaderStatus(service: XposedService) {
        val scope = runCatching { service.scope }.getOrDefault(emptyList())
        val installed = installedTargetPackages()
        val enabledInstalled = installed.count { (pkg, _) -> pkg in scope }

        if (compatCache.isEmpty()) {
            tvStatus.text = getString(R.string.status_checking)
            tintHeroIcon(R.color.surface_tonal, R.color.text_muted)
            btnRequestScope.visibility = View.GONE
            return
        }

        if (installed.isEmpty()) {
            tvStatus.text = getString(R.string.status_connected_none, service.apiVersion)
            tintHeroIcon(R.color.status_ready_bg, R.color.status_ready_fg)
            btnRequestScope.visibility = View.GONE
            return
        }

        tvStatus.text = getString(
            R.string.status_connected_installed,
            service.apiVersion,
            enabledInstalled,
            installed.size
        )
        val hasMissing = enabledInstalled < installed.size
        if (hasMissing) {
            tintHeroIcon(R.color.status_warn_bg, R.color.status_warn_fg)
            btnRequestScope.visibility = View.VISIBLE
            btnRequestScope.isEnabled = true
        } else {
            tintHeroIcon(R.color.status_ok_bg, R.color.status_ok_fg)
            btnRequestScope.visibility = View.GONE
        }
    }

    private fun showDisconnected() {
        tvStatus.text = getString(R.string.status_disconnected)
        tvHookSummary.text = getString(R.string.status_disconnected_sub)
        tintHeroIcon(R.color.status_warn_bg, R.color.status_warn_fg)
        btnRequestScope.visibility = View.GONE
    }

    private fun tintHeroIcon(@ColorRes bgRes: Int, @ColorRes fgRes: Int) {
        flHeroIconBg.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
        ivHeroIcon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, fgRes))
    }

    private fun requestMissingScopes() {
        val service = xposedService ?: return
        val scope = runCatching { service.scope }.getOrDefault(emptyList())
        val missing = installedTargetPackages()
            .map { it.first }
            .filter { pkg -> pkg !in scope }
        if (missing.isEmpty()) return

        service.requestScope(missing, object : XposedService.OnScopeEventListener {
            override fun onScopeRequestApproved(approved: MutableList<String>) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    updateHeaderStatus(service)
                    renderCards()
                }
            }

            override fun onScopeRequestFailed(message: String) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    renderCards()
                }
            }
        })
    }

    private fun refreshAll(pingRunning: Boolean, retryIncomplete: Boolean = false) {
        refreshCoalescer.request(
            RefreshRequest(
                pingRunning = pingRunning,
                retryIncomplete = retryIncomplete,
            )
        )
    }

    private fun executeRefresh(request: RefreshRequest, onComplete: () -> Unit) {
        try {
            executor.execute {
                try {
                    val startMs = SystemClock.elapsedRealtime()
                    val results = LinkedHashMap<String, CompatCheckResult>(TARGET_PACKAGES.size)
                    var cacheHits = 0
                    var cacheMisses = 0
                    var notInstalled = 0
                    for ((pkg, _) in TARGET_PACKAGES) {
                        val resolved = inspectTargetCompatibility(pkg, request.retryIncomplete)
                        results[pkg] = resolved.value
                        when {
                            !resolved.value.installed -> notInstalled++
                            resolved.fromCache -> cacheHits++
                            else -> cacheMisses++
                        }
                    }
                    val elapsedMs = SystemClock.elapsedRealtime() - startMs
                    Log.d(
                        TAG,
                        "refreshAll completed in ${elapsedMs}ms " +
                            "(hits=$cacheHits, misses=$cacheMisses, notInstalled=$notInstalled, " +
                            "ping=${request.pingRunning}, retryIncomplete=${request.retryIncomplete})"
                    )
                    mainHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        compatCache = results
                        val service = xposedService
                        if (service != null) updateHeaderStatus(service) else showDisconnected()
                        if (request.pingRunning) {
                            pingInstalledTargets(results)
                        }
                        renderCards()
                    }
                } finally {
                    onComplete()
                }
            }
        } catch (_: RejectedExecutionException) {
            onComplete()
        }
    }

    private fun pingInstalledTargets(results: Map<String, CompatCheckResult>) {
        for ((pkg, compat) in results) {
            if (!compat.installed) continue
            runCatching {
                val intent = Intent(IsolationConfig.ACTION_PING).setPackage(pkg)
                sendOrderedBroadcast(
                    intent,
                    null,
                    object : BroadcastReceiver() {
                        override fun onReceive(context: Context?, intent: Intent?) {
                            if (isFinishing || isDestroyed) return
                            if (resultCode == RESULT_OK) {
                                val extras = getResultExtras(false)
                                if (extras != null) {
                                    StatusProvider.saveReport(this@MainActivity, pkg, extras)
                                    renderCards()
                                }
                            }
                        }
                    },
                    mainHandler,
                    0,
                    null,
                    null
                )
            }
        }
    }

    private fun inspectTargetCompatibility(
        pkg: String,
        retryIncomplete: Boolean = false,
    ): ResolveResult<CompatCheckResult> {
        val pm = packageManager
        val appInfo = try {
            pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
        } catch (_: Throwable) {
            null
        }
        val pkgInfo = if (appInfo != null) {
            try {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }

        val meta = appInfo?.let { info ->
            InstalledPackageMeta(
                fingerprint = pkgInfo?.let {
                    PackageFingerprint(
                        uid = info.uid,
                        longVersionCode = it.longVersionCode,
                        lastUpdateTime = it.lastUpdateTime,
                    )
                },
                uid = info.uid,
                versionName = pkgInfo?.versionName.orEmpty(),
            )
        }

        return compatCacheStore.resolve(
            pkg = pkg,
            meta = meta,
            retryIncomplete = retryIncomplete,
            isIncomplete = { it.matchedItems < it.totalItems },
            notInstalledResult = { CompatCheckResult(installed = false) },
            inspect = { installedMeta ->
                val resolvedAppInfo = appInfo!!
                val appIcon = runCatching { pm.getApplicationIcon(resolvedAppInfo) }.getOrNull()

                val targetCtx = runCatching {
                    createPackageContext(
                        pkg,
                        Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
                    )
                }.getOrNull()

                val cl = targetCtx?.classLoader
                if (cl == null) {
                    InspectionOutcome(
                        result = CompatCheckResult(
                            installed = true,
                            uid = installedMeta.uid,
                            versionName = installedMeta.versionName,
                            appIcon = appIcon,
                            matchedItems = 0,
                            totalItems = 4,
                            missingDetails = listOf("无法加载目标 ClassLoader (createPackageContext 返回空)")
                        ),
                        cacheable = false,
                    )
                } else {
                    val missing = mutableListOf<String>()
                    var matched = 0
                    var usedR8Fallback = false

                    val hasFactory = runCatching {
                        val cls = cl.loadClass("com.microsoft.identity.common.crypto.KeyStoreBackedSecretKeyProviderFactory")
                        cls.getDeclaredMethod("create", String::class.java, String::class.java, Context::class.java)
                        true
                    }.getOrDefault(false)
                    val hasEncManager = runCatching {
                        cl.loadClass("com.microsoft.identity.common.crypto.AndroidAuthSdkStorageEncryptionManager")
                        true
                    }.getOrDefault(false)
                    if (hasFactory || hasEncManager) {
                        matched++
                        if (!hasFactory) usedR8Fallback = true
                    } else {
                        missing.add("KeyStoreBackedSecretKeyProviderFactory.create / AndroidAuthSdkStorageEncryptionManager")
                    }

                    val providerCheck = inspectProviderClass(
                        cl = cl,
                        className = "com.microsoft.identity.common.crypto.KeyStoreBackedSecretKeyProvider",
                        ctorMatcher = { types -> types.size >= 2 && types[0] == Context::class.java && types[1] == String::class.java }
                    )
                    when (providerCheck) {
                        ProviderMatch.CTOR -> matched++
                        ProviderMatch.GET_ALIAS -> {
                            matched++
                            usedR8Fallback = true
                        }
                        ProviderMatch.MISSING -> missing.add("KeyStoreBackedSecretKeyProvider (ctor / getAlias)")
                    }

                    val wrappedCheck = inspectProviderClass(
                        cl = cl,
                        className = "com.microsoft.identity.common.crypto.AndroidWrappedKeyProvider",
                        ctorMatcher = { types -> types.firstOrNull() == String::class.java }
                    )
                    when (wrappedCheck) {
                        ProviderMatch.CTOR -> matched++
                        ProviderMatch.GET_ALIAS -> {
                            matched++
                            usedR8Fallback = true
                        }
                        ProviderMatch.MISSING -> missing.add("AndroidWrappedKeyProvider (ctor / getAlias)")
                    }

                    val storageHelperOk = runCatching {
                        cl.loadClass("com.microsoft.aad.adal.StorageHelper")
                        true
                    }.getOrDefault(false)
                    if (storageHelperOk) matched++ else missing.add("StorageHelper")

                    val variantLabel = when {
                        matched < 4 -> "兼容检测不完整 ($matched/4)"
                        usedR8Fallback -> "R8 精简签名 (getAlias + KeyStore)"
                        else -> "标准 MSAL 签名 (Factory + Ctor + getAlias)"
                    }

                    InspectionOutcome(
                        result = CompatCheckResult(
                            installed = true,
                            uid = installedMeta.uid,
                            versionName = installedMeta.versionName,
                            appIcon = appIcon,
                            matchedItems = matched,
                            totalItems = 4,
                            variantLabel = variantLabel,
                            missingDetails = missing
                        ),
                        cacheable = true,
                    )
                }
            }
        )
    }

    private enum class ProviderMatch { CTOR, GET_ALIAS, MISSING }

    private fun inspectProviderClass(
        cl: ClassLoader,
        className: String,
        ctorMatcher: (Array<Class<*>>) -> Boolean
    ): ProviderMatch {
        val cls = runCatching { cl.loadClass(className) }.getOrNull() ?: return ProviderMatch.MISSING
        if (cls.declaredConstructors.any { ctorMatcher(it.parameterTypes) }) {
            return ProviderMatch.CTOR
        }
        val hasGetAlias = runCatching {
            val m = cls.getDeclaredMethod("getAlias")
            m.returnType == String::class.java
        }.getOrDefault(false)
        return if (hasGetAlias) ProviderMatch.GET_ALIAS else ProviderMatch.MISSING
    }

    private fun renderCards() {
        llInstalledList.removeAllViews()
        val service = xposedService
        val scope = runCatching { service?.scope }.getOrNull().orEmpty()
        val runningTargets: List<HookedTarget> = runCatching {
            service?.runningTargets
        }.getOrNull().orEmpty()
        val statusPrefs = getSharedPreferences(StatusProvider.PREF_HOOK_STATUS, Context.MODE_PRIVATE)
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val inflater = LayoutInflater.from(this)

        val installedList = mutableListOf<Pair<String, String>>()
        val uninstalledList = mutableListOf<Pair<String, String>>()
        for (entry in TARGET_PACKAGES) {
            if (compatCache[entry.first]?.installed == true) {
                installedList.add(entry)
            } else {
                uninstalledList.add(entry)
            }
        }

        val canToggle = service != null && installedList.isNotEmpty()
        btnPresetAllShared.isEnabled = canToggle && isolatedPackages.isNotEmpty()
        btnPresetAllIsolated.isEnabled = canToggle && installedList.any { (pkg, _) -> pkg !in isolatedPackages }

        val expectedPeerSig = IsolationConfig.formatPeerSignature(isolatedPackages)
        var fullSuccessCount = 0
        var totalRewrites = 0
        var totalSsoBlocks = 0
        var pendingRestartCount = 0

        for ((pkg, label) in installedList) {
            val compat = compatCache[pkg] ?: continue
            val inScope = service != null && pkg in scope
            val procTargets = runningTargets.filter {
                it.processName == pkg || it.processName.startsWith("$pkg:")
            }

            val updatedAt = statusPrefs.getLong("${pkg}_updated_at", 0L)
            val hasReceipt = updatedAt > 0L
            val bootHooks = statusPrefs.getInt("${pkg}_boot_hooks", 0)
            val msalHooks = statusPrefs.getInt("${pkg}_msal_hooks", 0)
            val rewrites = statusPrefs.getInt("${pkg}_rewrite_count", 0)
            val reportedVer = statusPrefs.getString("${pkg}_version", "").orEmpty()
            val hookDetails = statusPrefs.getString("${pkg}_hook_details", "").orEmpty()
            val err = statusPrefs.getString("${pkg}_error", "").orEmpty()
            val reportedIsoMode = statusPrefs.getString("${pkg}_isolation_mode", "").orEmpty().ifEmpty {
                if (statusPrefs.getBoolean("${pkg}_account_isolation_enabled", false)) "isolated" else "off"
            }
            val reportedPeersSig = statusPrefs.getString("${pkg}_isolated_peers_sig", "").orEmpty()
            val ssoHooks = statusPrefs.getInt("${pkg}_sso_hooks", 0)
            val ssoBlocks = statusPrefs.getInt("${pkg}_sso_blocks", 0)
            val ssoDetails = statusPrefs.getString("${pkg}_sso_details", "").orEmpty()

            val expectedMode = IsolationConfig.computeMode(pkg, isolatedPackages)
            val isConfiguredIsolated = pkg in isolatedPackages
            val verMismatch = hasReceipt && reportedVer.isNotEmpty() && compat.versionName.isNotEmpty() && reportedVer != compat.versionName
            val modeMismatch = reportedIsoMode != expectedMode.wireValue ||
                (expectedMode == IsolationMode.PEER_GUARD && reportedPeersSig != expectedPeerSig)
            val isoMismatch = service != null && procTargets.isNotEmpty() && hasReceipt && !verMismatch && modeMismatch

            if (hasReceipt && !verMismatch) {
                totalRewrites += rewrites
                if (reportedIsoMode != "off") totalSsoBlocks += ssoBlocks
            }
            if (isoMismatch || (procTargets.isNotEmpty() && verMismatch)) {
                pendingRestartCount++
            }

            val receiptOk = hasReceipt && err.isEmpty() && !verMismatch && bootHooks > 0 && msalHooks > 0
            val compatOk = compat.matchedItems == compat.totalItems
            val shortVer = compat.versionName.ifEmpty { "?" }

            val (state, badgeText, summarySub) = when {
                service == null -> Triple(
                    HealthState.DISCONNECTED,
                    "未连接 LSP",
                    "v$shortVer · 请在 LSPosed 中启用模块"
                )
                err.isNotEmpty() -> Triple(
                    HealthState.ERROR,
                    "Hook 报错",
                    "v$shortVer · 点击展开查看报错"
                )
                !inScope -> Triple(
                    HealthState.WARN,
                    "未勾选作用域",
                    "v$shortVer · 请点击上方补齐作用域"
                )
                !compatOk -> Triple(
                    HealthState.ERROR,
                    "兼容 ${compat.matchedItems}/${compat.totalItems}",
                    "v$shortVer · 部分签名缺失"
                )
                verMismatch -> Triple(
                    HealthState.WARN,
                    "需重启刷新",
                    "v$shortVer · 回执属于旧版 $reportedVer"
                )
                isoMismatch -> Triple(
                    HealthState.WARN,
                    "需重启生效",
                    "v$shortVer · 策略变更为「${modeDisplayLabel(expectedMode)}」，请强行停止重启"
                )
                procTargets.isNotEmpty() && receiptOk -> {
                    fullSuccessCount++
                    val pidStr = procTargets.joinToString(",") { it.pid.toString() }
                    when (reportedIsoMode) {
                        "isolated" -> Triple(
                            HealthState.ISOLATED_OK,
                            "独立账户",
                            "v$shortVer · PID $pidStr · 密钥 $rewrites · 拦截 $ssoBlocks"
                        )
                        "peer_guard" -> Triple(
                            HealthState.FULL_SUCCESS,
                            "共享 · 防串号",
                            "v$shortVer · PID $pidStr · 密钥 $rewrites · 隔离 $ssoBlocks"
                        )
                        else -> Triple(
                            HealthState.FULL_SUCCESS,
                            "共享账户",
                            "v$shortVer · PID $pidStr · 密钥改写 $rewrites 次"
                        )
                    }
                }
                procTargets.isNotEmpty() && hasReceipt && bootHooks > 0 && msalHooks == 0 -> Triple(
                    HealthState.WARN,
                    "仅底层生效",
                    "v$shortVer · KeyStore $bootHooks (MSAL 0)"
                )
                procTargets.isNotEmpty() -> Triple(
                    HealthState.READY,
                    "等待回执",
                    "v$shortVer · PID ${procTargets.first().pid} · 点击刷新探测"
                )
                receiptOk -> {
                    fullSuccessCount++
                    Triple(
                        if (isConfiguredIsolated) HealthState.ISOLATED_OK else HealthState.READY,
                        if (isConfiguredIsolated) "独立账户 · 就绪" else "共享账户 · 就绪",
                        "v$shortVer · 未运行 · 上次改写 $rewrites 次"
                    )
                }
                else -> Triple(
                    HealthState.READY,
                    if (isConfiguredIsolated) "独立账户 · 待启动" else "已勾选就绪",
                    "v$shortVer · 打开一次即可验证"
                )
            }

            val card = inflater.inflate(R.layout.item_target_card, llInstalledList, false) as MaterialCardView
            val ivAppIcon = card.findViewById<ImageView>(R.id.ivAppIcon)
            val tvAppName = card.findViewById<TextView>(R.id.tvAppName)
            val ivChevron = card.findViewById<ImageView>(R.id.ivChevron)
            val vDot = card.findViewById<View>(R.id.vDot)
            val tvBadge = card.findViewById<TextView>(R.id.tvBadge)
            val tvSummarySub = card.findViewById<TextView>(R.id.tvSummarySub)
            val llSwitchContainer = card.findViewById<LinearLayout>(R.id.llSwitchContainer)
            val swIsolateApp = card.findViewById<MaterialSwitch>(R.id.swIsolateApp)
            val tvSwitchLabel = card.findViewById<TextView>(R.id.tvSwitchLabel)
            val llDetails = card.findViewById<LinearLayout>(R.id.llDetails)
            val tvChipCompat = card.findViewById<TextView>(R.id.tvChipCompat)
            val tvChipKey = card.findViewById<TextView>(R.id.tvChipKey)
            val tvChipSso = card.findViewById<TextView>(R.id.tvChipSso)
            val tvDetailMeta = card.findViewById<TextView>(R.id.tvDetailMeta)
            val llErrorBox = card.findViewById<LinearLayout>(R.id.llErrorBox)
            val tvErrorTitle = card.findViewById<TextView>(R.id.tvErrorTitle)
            val tvErrorCopyHint = card.findViewById<TextView>(R.id.tvErrorCopyHint)
            val tvErrorText = card.findViewById<TextView>(R.id.tvErrorText)
            val btnAppInfo = card.findViewById<MaterialButton>(R.id.btnAppInfo)
            val btnCopyReport = card.findViewById<MaterialButton>(R.id.btnCopyReport)

            if (compat.appIcon != null) {
                ivAppIcon.setImageDrawable(compat.appIcon)
            } else {
                ivAppIcon.setImageResource(R.mipmap.ic_launcher)
            }
            tvAppName.text = label
            tvBadge.text = badgeText
            tvSummarySub.text = summarySub

            val (bgRes, fgRes) = when (state) {
                HealthState.ISOLATED_OK -> R.color.status_iso_bg to R.color.status_iso_fg
                HealthState.FULL_SUCCESS -> R.color.status_ok_bg to R.color.status_ok_fg
                HealthState.READY -> R.color.status_ready_bg to R.color.status_ready_fg
                HealthState.WARN -> R.color.status_warn_bg to R.color.status_warn_fg
                HealthState.ERROR -> R.color.status_err_bg to R.color.status_err_fg
                HealthState.DISCONNECTED -> R.color.status_idle_bg to R.color.status_idle_fg
            }
            tintPill(tvBadge, bgRes, fgRes)
            vDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, fgRes))

            swIsolateApp.setOnCheckedChangeListener(null)
            swIsolateApp.isEnabled = service != null
            swIsolateApp.isChecked = isConfiguredIsolated
            tvSwitchLabel.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (isConfiguredIsolated && service != null) R.color.status_iso_fg else R.color.text_muted
                )
            )
            var revertingSwitch = false
            swIsolateApp.setOnCheckedChangeListener { _, checked ->
                if (revertingSwitch) return@setOnCheckedChangeListener
                if (!setPackageIsolated(pkg, checked)) {
                    revertingSwitch = true
                    swIsolateApp.isChecked = pkg in isolatedPackages
                    revertingSwitch = false
                }
            }
            llSwitchContainer.setOnClickListener {
                if (swIsolateApp.isEnabled) {
                    swIsolateApp.toggle()
                } else {
                    Toast.makeText(this, R.string.toast_connect_lsp_first, Toast.LENGTH_SHORT).show()
                }
            }

            tvChipCompat.text = "兼容 ${compat.matchedItems}/${compat.totalItems}"
            tvChipKey.text = "密钥改写 $rewrites"
            tvChipSso.text = when (reportedIsoMode) {
                "isolated" -> "独立拦截 $ssoBlocks"
                "peer_guard" -> "防串号 $ssoBlocks"
                else -> "同步未拦"
            }

            val scopeText = if (service == null) "未知 (LSPosed 未连接)" else if (inScope) "已勾选" else "未勾选"
            val procText = when {
                service == null -> "未知"
                procTargets.isNotEmpty() -> "运行中 [" + procTargets.joinToString(", ") { "${it.pid} (${it.state.name})" } + "]"
                else -> "当前未运行（冷启动按作用域注入）"
            }
            val compatText = if (compatOk) {
                "${compat.matchedItems}/${compat.totalItems} · ${compat.variantLabel}"
            } else {
                "${compat.matchedItems}/${compat.totalItems} 部分缺失"
            }
            val accountIsoText = when {
                isoMismatch -> "配置已变更（目标=${modeDisplayLabel(expectedMode)}，运行中=${wireModeDisplayLabel(reportedIsoMode)}），请强行停止重启"
                hasReceipt && reportedIsoMode != "off" -> {
                    val ssoSuffix = if (ssoDetails.isNotEmpty()) " [$ssoDetails]" else ""
                    "${wireModeDisplayLabel(reportedIsoMode)} (Hook $ssoHooks 处 · 拦截 $ssoBlocks 次)$ssoSuffix"
                }
                else -> "${modeDisplayLabel(expectedMode)}（冷启动生效）"
            }
            val receiptText = if (hasReceipt) {
                val t = timeFmt.format(Date(updatedAt))
                val detailSuffix = if (hookDetails.isNotEmpty()) "\n挂载详情: $hookDetails" else ""
                when {
                    err.isNotEmpty() -> "Hook 报错 ($t)$detailSuffix"
                    verMismatch -> "回执属于旧版本 $reportedVer ($t)，请重启"
                    else -> "实测正常 ($t): KeyStore $bootHooks 处 + MSAL $msalHooks 处 | 改写 $rewrites 次$detailSuffix"
                }
            } else {
                "尚无进程回执（启用作用域后打开一次 $label 即可生成）"
            }

            val detailText = buildString {
                append("包名: $pkg (UID ${compat.uid})\n")
                append("版本: ${compat.versionName.ifEmpty { "unknown" }}\n")
                append("隔离别名: AdalKey_$pkg\n")
                append("作用域: $scopeText\n")
                append("进程状态: $procText\n")
                append("代码兼容: $compatText\n")
                append("账户策略: $accountIsoText\n")
                append("进程回执: $receiptText")
            }
            tvDetailMeta.text = detailText

            val errorReasons = buildList {
                if (err.isNotEmpty()) add("Hook 报错: $err")
                if (!compatOk) add("缺失签名 (${compat.matchedItems}/${compat.totalItems}): ${compat.missingDetails.joinToString(", ")}")
                if (verMismatch) add("版本不一致: 回执为 $reportedVer，当前已安装 ${compat.versionName}")
                if (isoMismatch) add("策略待生效: 请点击下方「应用信息」强行停止 $label 并重新打开")
            }

            if (errorReasons.isNotEmpty()) {
                val errBody = errorReasons.joinToString("\n")
                val fullErrorCopy = "$label ($pkg v${compat.versionName})\n$errBody"
                llErrorBox.visibility = View.VISIBLE
                val errBg = if (err.isNotEmpty() || !compatOk) R.color.status_err_bg else R.color.status_warn_bg
                val errFg = if (err.isNotEmpty() || !compatOk) R.color.status_err_fg else R.color.status_warn_fg
                llErrorBox.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, errBg))
                tvErrorTitle.setTextColor(ContextCompat.getColor(this, errFg))
                tvErrorCopyHint.setTextColor(ContextCompat.getColor(this, errFg))
                tvErrorText.setTextColor(ContextCompat.getColor(this, errFg))
                tvErrorText.text = errBody
                llErrorBox.setOnClickListener {
                    copyToClipboard("OfficeAdalKeyIsolator Error", fullErrorCopy, R.string.toast_error_copied)
                }
            } else {
                llErrorBox.visibility = View.GONE
            }

            val fullReportCopy = buildString {
                append("=== $label ===\n")
                append(detailText)
                if (errorReasons.isNotEmpty()) {
                    append("\n异常详情:\n")
                    append(errorReasons.joinToString("\n"))
                }
            }
            btnAppInfo.setOnClickListener { openAppDetails(pkg) }
            btnCopyReport.setOnClickListener {
                copyToClipboard("OfficeAdalKeyIsolator Report", fullReportCopy, R.string.toast_report_copied)
            }

            val initiallyExpanded = pkg in expandedPackages
            llDetails.visibility = if (initiallyExpanded) View.VISIBLE else View.GONE
            ivChevron.rotation = if (initiallyExpanded) 180f else 0f

            card.setOnClickListener {
                TransitionManager.beginDelayedTransition(llRootContent)
                val nowExpanded = if (pkg in expandedPackages) {
                    expandedPackages.remove(pkg)
                    false
                } else {
                    expandedPackages.add(pkg)
                    true
                }
                llDetails.visibility = if (nowExpanded) View.VISIBLE else View.GONE
                ivChevron.animate().rotation(if (nowExpanded) 180f else 0f).setDuration(180).start()
            }

            llInstalledList.addView(card)
        }

        val installedIsolatedCount = installedList.count { (pkg, _) -> pkg in isolatedPackages }
        if (installedList.isEmpty()) {
            tvNoInstalled.visibility = View.VISIBLE
            tvStatVerified.text = "0/0"
            tvStatIsolated.text = "0"
            tvStatActivity.text = "0/0"
            if (service != null) {
                tvHookSummary.text = "当前设备未检测到 Office 目标应用"
            }
        } else {
            tvNoInstalled.visibility = View.GONE
            tvStatVerified.text = "$fullSuccessCount/${installedList.size}"
            tvStatIsolated.text = installedIsolatedCount.toString()
            tvStatActivity.text = "$totalRewrites / $totalSsoBlocks"
            if (service != null) {
                tvHookSummary.text = if (installedIsolatedCount > 0) {
                    "独立账户 $installedIsolatedCount 个 · 其余共享（已启用防串号保护）"
                } else {
                    "全部使用默认共享账户（已隔离 AdalKey 密钥防掉登录）"
                }
            }
        }

        if (pendingRestartCount > 0) {
            cardRestartBanner.visibility = View.VISIBLE
            tvRestartBannerTitle.text = getString(R.string.restart_banner_title, pendingRestartCount)
        } else {
            cardRestartBanner.visibility = View.GONE
        }

        if (uninstalledList.isNotEmpty()) {
            cardUninstalled.visibility = View.VISIBLE
            tvUninstalledHeader.text = "未安装的 Office 目标 (${uninstalledList.size})"
            tvUninstalledBody.text = uninstalledList.joinToString("\n") { (pkg, label) -> "• $label ($pkg)" }
            tvUninstalledBody.visibility = if (uninstalledExpanded) View.VISIBLE else View.GONE
            ivUninstalledChevron.rotation = if (uninstalledExpanded) 180f else 0f
        } else {
            cardUninstalled.visibility = View.GONE
        }
    }

    private fun modeDisplayLabel(mode: IsolationMode): String = when (mode) {
        IsolationMode.FULL_ISOLATION -> "独立账户"
        IsolationMode.PEER_GUARD -> "共享账户（防串号）"
        IsolationMode.OFF -> "共享账户"
    }

    private fun wireModeDisplayLabel(wire: String): String = when (wire) {
        "isolated" -> "独立账户"
        "peer_guard" -> "共享账户（防串号）"
        else -> "共享账户"
    }

    private fun openAppDetails(pkg: String) {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", pkg, null)
                }
            )
        }
    }

    private fun tintPill(view: TextView, @ColorRes bgRes: Int, @ColorRes fgRes: Int) {
        view.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
        view.setTextColor(ContextCompat.getColor(this, fgRes))
    }

    private fun copyToClipboard(label: String, text: String, toastResId: Int) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, toastResId, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "MainActivity"

        private val TARGET_PACKAGES = listOf(
            "com.microsoft.office.officehubrow" to "Microsoft 365 (Copilot)",
            "com.microsoft.office.word" to "Microsoft Word",
            "com.microsoft.office.excel" to "Microsoft Excel",
            "com.microsoft.office.powerpoint" to "Microsoft PowerPoint",
            "com.microsoft.office.onenote" to "Microsoft OneNote",
        )
    }
}
