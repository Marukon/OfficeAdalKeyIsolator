package io.github.marukon.adalkeyisolator

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AccountManagerCallback
import android.accounts.AccountManagerFuture
import android.accounts.AuthenticatorDescription
import android.accounts.OnAccountsUpdateListener
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.content.pm.VersionedPackage
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class AccountIsolator(
    private val module: XposedModule,
    private val hookHealth: HookHealthTracker,
    private val logBoth: (priority: Int, msg: String, tr: Throwable?) -> Unit,
    private val recordError: (msg: String, tr: Throwable?) -> Unit,
    private val onFirstIntercept: () -> Unit
) {

    val hookCount = AtomicInteger(0)
    val sharedPrefBlocks = AtomicInteger(0)
    val tokenShareBlocks = AtomicInteger(0)
    val brokerBlocks = AtomicInteger(0)
    val accountMgrRewrites = AtomicInteger(0)

    private val apiHits = ConcurrentHashMap<String, AtomicInteger>()
    private val firstInterceptLogged = AtomicBoolean(false)
    private val accountListDepth = ThreadLocal.withInitial { 0 }
    private val listenerLock = Any()
    private val listenerWrappers = IdentityHashMap<OnAccountsUpdateListener, OnAccountsUpdateListener>()
    private val wrapperSet = Collections.newSetFromMap(IdentityHashMap<OnAccountsUpdateListener, Boolean>())

    private enum class BlockKind {
        NONE,
        SHARED_PREF,
        TOKEN_SHARE,
        BROKER
    }

    fun totalIntercepts(): Int =
        sharedPrefBlocks.get() + tokenShareBlocks.get() + brokerBlocks.get() + accountMgrRewrites.get()

    fun summaryString(): String {
        val base = "SharedPref=${sharedPrefBlocks.get()}, TokenShare=${tokenShareBlocks.get()}, " +
            "Broker=${brokerBlocks.get()}, AcctMgr=${accountMgrRewrites.get()}"
        val apiBreakdown = apiHits.entries
            .sortedBy { it.key }
            .joinToString(", ") { "${it.key}=${it.value.get()}" }
        return if (apiBreakdown.isEmpty()) base else "$base | API: $apiBreakdown"
    }

    private fun recordIntercept(kind: BlockKind, apiTag: String, detail: String) {
        when (kind) {
            BlockKind.SHARED_PREF -> sharedPrefBlocks.incrementAndGet()
            BlockKind.TOKEN_SHARE -> tokenShareBlocks.incrementAndGet()
            BlockKind.BROKER -> brokerBlocks.incrementAndGet()
            BlockKind.NONE -> return
        }
        apiHits.computeIfAbsent(apiTag) { AtomicInteger(0) }.incrementAndGet()
        if (firstInterceptLogged.compareAndSet(false, true)) {
            logBoth(Log.INFO, "Account isolation active ($kind/$apiTag): $detail", null)
            onFirstIntercept()
        }
    }

    private fun recordAccountMgrRewrite(detail: String) {
        accountMgrRewrites.incrementAndGet()
        apiHits.computeIfAbsent("acctMgr") { AtomicInteger(0) }.incrementAndGet()
        if (firstInterceptLogged.compareAndSet(false, true)) {
            logBoth(Log.INFO, "Account isolation active (AccountManager): $detail", null)
            onFirstIntercept()
        }
    }

    private fun hiddenPackagesFor(
        activePkg: String,
        fullIsolation: Boolean,
        peerTargets: Set<String>
    ): Set<String> {
        val hidden = HashSet<String>()
        if (fullIsolation) {
            hidden.addAll(BROKER_PACKAGES)
            for (pkg in OFFICE_SIBLING_PACKAGES) {
                if (pkg != activePkg) hidden.add(pkg)
            }
        } else {
            for (pkg in peerTargets) {
                if (pkg != activePkg) hidden.add(pkg)
            }
        }
        return hidden
    }

    private fun blockKindForPackage(pkg: String): BlockKind =
        if (pkg in BROKER_PACKAGES) BlockKind.BROKER else BlockKind.SHARED_PREF

    fun installSystemHooks(activePkg: String, mode: IsolationMode, isolatedPeers: Set<String>) {
        if (mode == IsolationMode.OFF) return
        val fullIsolation = mode == IsolationMode.FULL_ISOLATION
        val peerTargets = isolatedPeers.filterTo(HashSet()) { it != activePkg }
        if (!fullIsolation && peerTargets.isEmpty()) return

        val hiddenPackages = hiddenPackagesFor(activePkg, fullIsolation, peerTargets)
        val accountSuffix = "$ACCOUNT_SUFFIX_MARKER$activePkg"
        hookPackageManager(activePkg, fullIsolation, peerTargets, hiddenPackages)
        hookContextImpl(activePkg, fullIsolation, peerTargets, hiddenPackages)
        hookContentResolver(fullIsolation, hiddenPackages)
        hookAccountManager(fullIsolation, accountSuffix)
        logBoth(
            Log.INFO,
            "Account isolation hooks installed (${hookCount.get()} methods, mode=${mode.wireValue}, hidden=$hiddenPackages) for $activePkg",
            null
        )
    }

    fun installAppHooks(activePkg: String, mode: IsolationMode, classLoader: ClassLoader): Int {
        if (mode != IsolationMode.FULL_ISOLATION) return 0
        var added = 0
        if (!hookHealth.isOk(HookHealthTracker.TARGET_SHARED_PREF_SERVICE)) {
            runCatching {
                val sharedPrefSvc = classLoader.loadClass(CLS_SHARED_PREF_SERVICE)
                val onBind = sharedPrefSvc.getDeclaredMethod("onBind", Intent::class.java)
                module.hook(onBind).intercept {
                    recordIntercept(BlockKind.SHARED_PREF, "inBind", "inbound SharedPrefService.onBind blocked in $activePkg")
                    null
                }
                hookCount.incrementAndGet()
                hookHealth.record(HookHealthTracker.TARGET_SHARED_PREF_SERVICE, HookStatus.OK, "1 method")
                added++
            }.onFailure {
                val reason = DiagnosticSanitizer.formatThrowable(it)
                hookHealth.record(HookHealthTracker.TARGET_SHARED_PREF_SERVICE, HookStatus.FAILED, reason)
                recordError("Failed to hook SharedPrefService.onBind: $reason", it)
            }
        }
        if (!hookHealth.isOk(HookHealthTracker.TARGET_TOKEN_SHARING_SERVICE)) {
            runCatching {
                val tokenShareSvc = classLoader.loadClass(CLS_TOKEN_SHARING_SERVICE)
                val onBind = tokenShareSvc.getDeclaredMethod("onBind", Intent::class.java)
                module.hook(onBind).intercept {
                    recordIntercept(BlockKind.TOKEN_SHARE, "inBind", "inbound TokenSharingService.onBind blocked in $activePkg")
                    null
                }
                hookCount.incrementAndGet()
                hookHealth.record(HookHealthTracker.TARGET_TOKEN_SHARING_SERVICE, HookStatus.OK, "1 method")
                added++
            }.onFailure {
                val reason = DiagnosticSanitizer.formatThrowable(it)
                hookHealth.record(HookHealthTracker.TARGET_TOKEN_SHARING_SERVICE, HookStatus.FAILED, reason)
                recordError("Failed to hook TokenSharingService.onBind: $reason", it)
            }
        }
        if (added > 0) {
            logBoth(Log.INFO, "Hooked $added inbound sync services for $activePkg", null)
        }
        return added
    }

    private fun classifyServiceIntent(
        intent: Intent?,
        activePkg: String,
        fullIsolation: Boolean,
        peerTargets: Set<String>
    ): BlockKind {
        if (intent == null) return BlockKind.NONE
        val action = intent.action
        val cls = intent.component?.className
        val targetPkg = intent.`package` ?: intent.component?.packageName

        if (fullIsolation) {
            if (targetPkg != null && targetPkg in BROKER_PACKAGES) {
                return BlockKind.BROKER
            }
            if (action != null && action in BROKER_SERVICE_ACTIONS) {
                return BlockKind.BROKER
            }
            if (action == ACTION_SHARED_PREF_BIND || cls == CLS_SHARED_PREF_SERVICE) {
                if (targetPkg == null || targetPkg != activePkg) {
                    return BlockKind.SHARED_PREF
                }
            }
            if (action == ACTION_TOKEN_SHARING || cls == CLS_TOKEN_SHARING_SERVICE) {
                if (targetPkg == null || targetPkg != activePkg) {
                    return BlockKind.TOKEN_SHARE
                }
            }
            return BlockKind.NONE
        }

        // PEER_GUARD: only isolate communication targeting isolated peer packages
        if (targetPkg != null && targetPkg in peerTargets) {
            if (action == ACTION_SHARED_PREF_BIND || cls == CLS_SHARED_PREF_SERVICE) {
                return BlockKind.SHARED_PREF
            }
            if (action == ACTION_TOKEN_SHARING || cls == CLS_TOKEN_SHARING_SERVICE) {
                return BlockKind.TOKEN_SHARE
            }
        }
        return BlockKind.NONE
    }

    private fun classifyResolvedService(
        ri: ResolveInfo?,
        intent: Intent?,
        activePkg: String,
        fullIsolation: Boolean,
        peerTargets: Set<String>
    ): BlockKind {
        val svcInfo = ri?.serviceInfo ?: return BlockKind.NONE
        val svcPkg = svcInfo.packageName
        val svcCls = svcInfo.name
        val action = intent?.action

        if (fullIsolation) {
            if (svcPkg in BROKER_PACKAGES || (action != null && action in BROKER_SERVICE_ACTIONS)) {
                return BlockKind.BROKER
            }
            if ((action == ACTION_SHARED_PREF_BIND || svcCls == CLS_SHARED_PREF_SERVICE) && svcPkg != activePkg) {
                return BlockKind.SHARED_PREF
            }
            if ((action == ACTION_TOKEN_SHARING || svcCls == CLS_TOKEN_SHARING_SERVICE) && svcPkg != activePkg) {
                return BlockKind.TOKEN_SHARE
            }
            return BlockKind.NONE
        }

        if (svcPkg in peerTargets) {
            if (action == ACTION_SHARED_PREF_BIND || svcCls == CLS_SHARED_PREF_SERVICE) {
                return BlockKind.SHARED_PREF
            }
            if (action == ACTION_TOKEN_SHARING || svcCls == CLS_TOKEN_SHARING_SERVICE) {
                return BlockKind.TOKEN_SHARE
            }
        }
        return BlockKind.NONE
    }

    private fun classifyAuthority(
        authority: String?,
        fullIsolation: Boolean,
        hiddenPackages: Set<String>
    ): BlockKind {
        if (authority.isNullOrEmpty()) return BlockKind.NONE
        if (fullIsolation) {
            if (authority.endsWith(BROKER_AUTHORITY_SUFFIX)) return BlockKind.BROKER
            if (BROKER_PACKAGES.any { pkg -> authority == pkg || authority.startsWith("$pkg.") }) {
                return BlockKind.BROKER
            }
        }
        for (pkg in hiddenPackages) {
            if (authority == pkg ||
                authority.startsWith("$pkg.") ||
                authority.endsWith(".$pkg") ||
                authority.contains(".$pkg.")
            ) {
                return blockKindForPackage(pkg)
            }
        }
        return BlockKind.NONE
    }

    private fun hookPackageManager(
        activePkg: String,
        fullIsolation: Boolean,
        peerTargets: Set<String>,
        hiddenPackages: Set<String>
    ) {
        runCatching {
            val pmClass = Class.forName("android.app.ApplicationPackageManager")
            var hooked = 0

            pmClass.declaredMethods.filter { m ->
                (m.name == "queryIntentServices" || m.name == "queryIntentServicesAsUser") &&
                    m.parameterTypes.firstOrNull() == Intent::class.java
            }.forEach { method ->
                module.hook(method).intercept { chain ->
                    val intent = chain.getArg(0) as? Intent
                    val preKind = classifyServiceIntent(intent, activePkg, fullIsolation, peerTargets)
                    val explicitTarget = intent?.`package` ?: intent?.component?.packageName
                    if (preKind == BlockKind.BROKER ||
                        (preKind != BlockKind.NONE && explicitTarget != null && explicitTarget != activePkg)
                    ) {
                        recordIntercept(preKind, "querySvc", "queryIntentServices short-circuited ${intent?.action ?: intent?.component}")
                        return@intercept ArrayList<ResolveInfo>()
                    }
                    val res = chain.proceed()
                    if (res is List<*>) {
                        var filtered = false
                        val kept = ArrayList<Any?>(res.size)
                        for (item in res) {
                            val ri = item as? ResolveInfo
                            val kind = classifyResolvedService(ri, intent, activePkg, fullIsolation, peerTargets)
                            if (kind != BlockKind.NONE) {
                                filtered = true
                                recordIntercept(kind, "querySvc", "queryIntentServices filtered ${ri?.serviceInfo?.packageName}/${ri?.serviceInfo?.name}")
                            } else {
                                kept.add(item)
                            }
                        }
                        if (filtered) kept else res
                    } else {
                        res
                    }
                }
                hooked++
            }

            pmClass.declaredMethods.filter { m ->
                (m.name == "resolveService" || m.name == "resolveServiceAsUser") &&
                    m.parameterTypes.firstOrNull() == Intent::class.java
            }.forEach { method ->
                module.hook(method).intercept { chain ->
                    val intent = chain.getArg(0) as? Intent
                    val preKind = classifyServiceIntent(intent, activePkg, fullIsolation, peerTargets)
                    if (preKind != BlockKind.NONE) {
                        recordIntercept(preKind, "resolveSvc", "resolveService blocked ${intent?.action ?: intent?.component}")
                        return@intercept null
                    }
                    val res = chain.proceed() as? ResolveInfo ?: return@intercept null
                    val postKind = classifyResolvedService(res, intent, activePkg, fullIsolation, peerTargets)
                    if (postKind != BlockKind.NONE) {
                        recordIntercept(postKind, "resolveSvc", "resolveService filtered ${res.serviceInfo?.packageName}")
                        null
                    } else {
                        res
                    }
                }
                hooked++
            }

            pmClass.declaredMethods.filter { m ->
                (m.name == "queryIntentContentProviders" || m.name == "queryIntentContentProvidersAsUser") &&
                    m.parameterTypes.firstOrNull() == Intent::class.java
            }.forEach { method ->
                module.hook(method).intercept { chain ->
                    val res = chain.proceed()
                    if (res is List<*>) {
                        var filtered = false
                        val kept = ArrayList<Any?>(res.size)
                        for (item in res) {
                            val pi = (item as? ResolveInfo)?.providerInfo
                            val kind = when {
                                pi == null -> BlockKind.NONE
                                pi.packageName in hiddenPackages -> blockKindForPackage(pi.packageName)
                                else -> classifyAuthority(pi.authority, fullIsolation, hiddenPackages)
                            }
                            if (kind != BlockKind.NONE) {
                                filtered = true
                                recordIntercept(kind, "queryProv", "queryIntentContentProviders filtered ${pi?.packageName}/${pi?.authority}")
                            } else {
                                kept.add(item)
                            }
                        }
                        if (filtered) kept else res
                    } else {
                        res
                    }
                }
                hooked++
            }

            pmClass.declaredMethods.filter { m ->
                (m.name == "resolveContentProvider" || m.name == "resolveContentProviderAsUser") &&
                    m.parameterTypes.firstOrNull() == String::class.java
            }.forEach { method ->
                module.hook(method).intercept { chain ->
                    val authority = chain.getArg(0) as? String
                    val preKind = classifyAuthority(authority, fullIsolation, hiddenPackages)
                    if (preKind != BlockKind.NONE) {
                        recordIntercept(preKind, "resolveProv", "resolveContentProvider blocked $authority")
                        return@intercept null
                    }
                    val res = chain.proceed() as? ProviderInfo ?: return@intercept null
                    val postKind = when {
                        res.packageName in hiddenPackages -> blockKindForPackage(res.packageName)
                        else -> classifyAuthority(res.authority, fullIsolation, hiddenPackages)
                    }
                    if (postKind != BlockKind.NONE) {
                        recordIntercept(postKind, "resolveProv", "resolveContentProvider filtered ${res.packageName}")
                        null
                    } else {
                        res
                    }
                }
                hooked++
            }

            pmClass.declaredMethods.filter { m ->
                (m.name == "getPackageInfo" || m.name == "getPackageInfoAsUser" ||
                    m.name == "getApplicationInfo" || m.name == "getApplicationInfoAsUser") &&
                    (m.parameterTypes.firstOrNull() == String::class.java ||
                        m.parameterTypes.firstOrNull() == VersionedPackage::class.java)
            }.forEach { method ->
                module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                    .intercept { chain ->
                        val targetPkg = runCatching {
                            when (val arg0 = chain.getArg(0)) {
                                is String -> arg0
                                is VersionedPackage -> arg0.packageName
                                else -> null
                            }
                        }.getOrNull()
                        if (targetPkg != null && targetPkg in hiddenPackages) {
                            runCatching {
                                recordIntercept(blockKindForPackage(targetPkg), "pkgInfo", "${method.name} hid $targetPkg")
                            }
                            throw PackageManager.NameNotFoundException("Isolated by OfficeAdalKeyIsolator: $targetPkg")
                        }
                        chain.proceed()
                    }
                hooked++
            }

            pmClass.declaredMethods.filter { m ->
                (m.name == "getServiceInfo" || m.name == "getProviderInfo") &&
                    m.parameterTypes.firstOrNull() == ComponentName::class.java
            }.forEach { method ->
                module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                    .intercept { chain ->
                        val cn = runCatching { chain.getArg(0) as? ComponentName }.getOrNull()
                        val targetPkg = cn?.packageName
                        if (targetPkg != null && targetPkg in hiddenPackages) {
                            runCatching {
                                recordIntercept(blockKindForPackage(targetPkg), "compInfo", "${method.name} hid ${cn.flattenToShortString()}")
                            }
                            throw PackageManager.NameNotFoundException("Isolated by OfficeAdalKeyIsolator: $targetPkg")
                        }
                        chain.proceed()
                    }
                hooked++
            }

            pmClass.declaredMethods.filter { m ->
                m.name == "getInstalledPackages" || m.name == "getInstalledPackagesAsUser" ||
                    m.name == "getInstalledApplications" || m.name == "getInstalledApplicationsAsUser"
            }.forEach { method ->
                module.hook(method).intercept { chain ->
                    val res = chain.proceed()
                    if (res is List<*>) {
                        var filtered = false
                        val kept = ArrayList<Any?>(res.size)
                        for (item in res) {
                            val pkgName = when (item) {
                                is PackageInfo -> item.packageName
                                is ApplicationInfo -> item.packageName
                                else -> null
                            }
                            if (pkgName != null && pkgName in hiddenPackages) {
                                filtered = true
                                recordIntercept(blockKindForPackage(pkgName), "installedPkgs", "${method.name} hid $pkgName")
                            } else {
                                kept.add(item)
                            }
                        }
                        if (filtered) kept else res
                    } else {
                        res
                    }
                }
                hooked++
            }

            runCatching {
                val getPkgsForUid = pmClass.getDeclaredMethod("getPackagesForUid", Int::class.javaPrimitiveType)
                module.hook(getPkgsForUid).intercept { chain ->
                    val uid = chain.getArg(0) as? Int
                    val res = chain.proceed()
                    if (uid == Process.myUid() && res is Array<*>) {
                        if (fullIsolation && res.size > 1) {
                            recordIntercept(BlockKind.SHARED_PREF, "pkgsUid", "getPackagesForUid($uid) narrowed to [$activePkg]")
                            arrayOf(activePkg)
                        } else if (!fullIsolation && hiddenPackages.isNotEmpty()) {
                            val kept = res.filterIsInstance<String>().filter { it !in hiddenPackages }
                            if (kept.size < res.size) {
                                recordIntercept(BlockKind.SHARED_PREF, "pkgsUid", "getPackagesForUid($uid) excluded isolated peers")
                                kept.toTypedArray()
                            } else {
                                res
                            }
                        } else {
                            res
                        }
                    } else {
                        res
                    }
                }
                hooked++
            }

            hookCount.addAndGet(hooked)
            if (hooked > 0) {
                hookHealth.record(HookHealthTracker.TARGET_PACKAGE_MANAGER, HookStatus.OK, "$hooked methods")
            } else {
                hookHealth.record(
                    HookHealthTracker.TARGET_PACKAGE_MANAGER,
                    HookStatus.FAILED,
                    "NoSuchMethodException: no PackageManager methods matched"
                )
            }
        }.onFailure {
            val reason = DiagnosticSanitizer.formatThrowable(it)
            hookHealth.record(HookHealthTracker.TARGET_PACKAGE_MANAGER, HookStatus.FAILED, reason)
            recordError("Failed to hook ApplicationPackageManager: $reason", it)
        }
    }

    private fun hookContextImpl(
        activePkg: String,
        fullIsolation: Boolean,
        peerTargets: Set<String>,
        hiddenPackages: Set<String>
    ) {
        runCatching {
            val ctxImplClass = Class.forName("android.app.ContextImpl")
            var hooked = 0

            val bindCommonMethods = ctxImplClass.declaredMethods.filter { m ->
                m.name == "bindServiceCommon" && m.parameterTypes.firstOrNull() == Intent::class.java
            }
            val bindTargets = if (bindCommonMethods.isNotEmpty()) {
                bindCommonMethods
            } else {
                ctxImplClass.declaredMethods.filter { m ->
                    (m.name.startsWith("bindService") || m.name == "bindIsolatedService") &&
                        m.parameterTypes.firstOrNull() == Intent::class.java &&
                        m.returnType == Boolean::class.javaPrimitiveType
                }
            }
            bindTargets.forEach { method ->
                module.hook(method).intercept { chain ->
                    val intent = chain.getArg(0) as? Intent
                    val kind = classifyServiceIntent(intent, activePkg, fullIsolation, peerTargets)
                    if (kind != BlockKind.NONE) {
                        recordIntercept(kind, "bindSvc", "${method.name} blocked ${intent?.action ?: intent?.component}")
                        false
                    } else {
                        chain.proceed()
                    }
                }
                hooked++
            }

            ctxImplClass.declaredMethods.filter { m ->
                (m.name == "createPackageContext" || m.name == "createPackageContextAsUser") &&
                    m.parameterTypes.firstOrNull() == String::class.java
            }.forEach { method ->
                module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                    .intercept { chain ->
                        val targetPkg = runCatching { chain.getArg(0) as? String }.getOrNull()
                        if (targetPkg != null && targetPkg != activePkg && targetPkg in hiddenPackages) {
                            runCatching {
                                recordIntercept(blockKindForPackage(targetPkg), "pkgCtx", "${method.name} blocked $targetPkg")
                            }
                            throw PackageManager.NameNotFoundException("Isolated by OfficeAdalKeyIsolator: $targetPkg")
                        }
                        chain.proceed()
                    }
                hooked++
            }

            hookCount.addAndGet(hooked)
            if (hooked > 0) {
                hookHealth.record(HookHealthTracker.TARGET_CONTEXT_IMPL, HookStatus.OK, "$hooked methods")
            } else {
                hookHealth.record(
                    HookHealthTracker.TARGET_CONTEXT_IMPL,
                    HookStatus.FAILED,
                    "NoSuchMethodException: no ContextImpl methods matched"
                )
            }
        }.onFailure {
            val reason = DiagnosticSanitizer.formatThrowable(it)
            hookHealth.record(HookHealthTracker.TARGET_CONTEXT_IMPL, HookStatus.FAILED, reason)
            recordError("Failed to hook ContextImpl: $reason", it)
        }
    }

    private fun hookContentResolver(
        fullIsolation: Boolean,
        hiddenPackages: Set<String>
    ) {
        runCatching {
            val crClass = ContentResolver::class.java
            var hooked = 0

            crClass.declaredMethods.filter { m ->
                m.name in CONTENT_RESOLVER_METHODS &&
                    (m.parameterTypes.firstOrNull() == Uri::class.java ||
                        m.parameterTypes.firstOrNull() == String::class.java)
            }.forEach { method ->
                val isIntReturn = method.returnType == Int::class.javaPrimitiveType
                module.hook(method).intercept { chain ->
                    val arg0 = chain.getArg(0)
                    val authority = when (arg0) {
                        is Uri -> arg0.authority
                        is String -> arg0
                        else -> null
                    }
                    val kind = classifyAuthority(authority, fullIsolation, hiddenPackages)
                    if (kind != BlockKind.NONE) {
                        recordIntercept(kind, "resolver", "ContentResolver.${method.name} blocked $authority")
                        if (isIntReturn) 0 else null
                    } else {
                        chain.proceed()
                    }
                }
                hooked++
            }

            hookCount.addAndGet(hooked)
            if (hooked > 0) {
                hookHealth.record(HookHealthTracker.TARGET_CONTENT_RESOLVER, HookStatus.OK, "$hooked methods")
            } else {
                hookHealth.record(
                    HookHealthTracker.TARGET_CONTENT_RESOLVER,
                    HookStatus.FAILED,
                    "NoSuchMethodException: no ContentResolver methods matched"
                )
            }
        }.onFailure {
            val reason = DiagnosticSanitizer.formatThrowable(it)
            hookHealth.record(HookHealthTracker.TARGET_CONTENT_RESOLVER, HookStatus.FAILED, reason)
            recordError("Failed to hook ContentResolver: $reason", it)
        }
    }

    private fun toIsolatedAccount(account: Account, accountSuffix: String): Account {
        if (account.type == OFFICE_ACCOUNT_TYPE && !account.name.endsWith(accountSuffix)) {
            recordAccountMgrRewrite("namespaced ${account.type} -> *${accountSuffix}")
            return Account("${account.name}$accountSuffix", account.type)
        }
        return account
    }

    private fun unwrapIsolatedAccount(account: Account, accountSuffix: String): Account {
        if (account.type == OFFICE_ACCOUNT_TYPE && account.name.endsWith(accountSuffix)) {
            return Account(account.name.removeSuffix(accountSuffix), account.type)
        }
        return account
    }

    private fun filterAccounts(
        accounts: Array<Account>?,
        fullIsolation: Boolean,
        accountSuffix: String
    ): Array<Account> {
        if (accounts == null) return emptyArray()
        val kept = ArrayList<Account>(accounts.size)
        var changed = false
        for (acc in accounts) {
            if (fullIsolation) {
                when {
                    acc.type in BLOCKED_EXTERNAL_ACCOUNT_TYPES -> {
                        changed = true
                        recordAccountMgrRewrite("hid external account type ${acc.type}")
                    }
                    acc.type == OFFICE_ACCOUNT_TYPE -> {
                        if (acc.name.endsWith(accountSuffix)) {
                            changed = true
                            kept.add(unwrapIsolatedAccount(acc, accountSuffix))
                        } else {
                            changed = true
                            recordAccountMgrRewrite("hid peer/shared $OFFICE_ACCOUNT_TYPE account")
                        }
                    }
                    else -> kept.add(acc)
                }
            } else {
                // PEER_GUARD: keep all normal shared accounts; only hide isolated peer slots containing "@@"
                if (acc.type == OFFICE_ACCOUNT_TYPE && acc.name.contains(ACCOUNT_SUFFIX_MARKER)) {
                    changed = true
                    recordAccountMgrRewrite("hid isolated peer slot in $OFFICE_ACCOUNT_TYPE")
                } else {
                    kept.add(acc)
                }
            }
        }
        return if (changed) kept.toTypedArray() else accounts
    }

    private class ImmediateEmptyAccountsFuture : AccountManagerFuture<Array<Account>> {
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
        override fun isCancelled(): Boolean = false
        override fun isDone(): Boolean = true
        override fun getResult(): Array<Account> = emptyArray()
        override fun getResult(timeout: Long, unit: TimeUnit?): Array<Account> = emptyArray()
    }

    private inner class WrappedAccountsFuture(
        private val delegate: AccountManagerFuture<Array<Account>>,
        private val fullIsolation: Boolean,
        private val accountSuffix: String
    ) : AccountManagerFuture<Array<Account>> {
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = delegate.cancel(mayInterruptIfRunning)
        override fun isCancelled(): Boolean = delegate.isCancelled
        override fun isDone(): Boolean = delegate.isDone
        override fun getResult(): Array<Account> = filterAccounts(delegate.result, fullIsolation, accountSuffix)
        override fun getResult(timeout: Long, unit: TimeUnit?): Array<Account> =
            filterAccounts(delegate.getResult(timeout, unit), fullIsolation, accountSuffix)
    }

    private inner class WrappedSingleAccountFuture(
        private val delegate: AccountManagerFuture<Account>,
        private val accountSuffix: String
    ) : AccountManagerFuture<Account> {
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = delegate.cancel(mayInterruptIfRunning)
        override fun isCancelled(): Boolean = delegate.isCancelled
        override fun isDone(): Boolean = delegate.isDone
        override fun getResult(): Account = unwrapIsolatedAccount(delegate.result, accountSuffix)
        override fun getResult(timeout: Long, unit: TimeUnit?): Account =
            unwrapIsolatedAccount(delegate.getResult(timeout, unit), accountSuffix)
    }

    private fun wrapAccountsFuture(
        delegate: AccountManagerFuture<Array<Account>>,
        fullIsolation: Boolean,
        accountSuffix: String
    ): AccountManagerFuture<Array<Account>> =
        if (delegate is WrappedAccountsFuture) delegate else WrappedAccountsFuture(delegate, fullIsolation, accountSuffix)

    private fun wrapSingleAccountFuture(
        delegate: AccountManagerFuture<Account>,
        accountSuffix: String
    ): AccountManagerFuture<Account> =
        if (delegate is WrappedSingleAccountFuture) delegate else WrappedSingleAccountFuture(delegate, accountSuffix)

    private fun hookAccountManager(fullIsolation: Boolean, accountSuffix: String) {
        runCatching {
            val amClass = AccountManager::class.java
            var hooked = 0

            if (fullIsolation) {
                amClass.declaredMethods.filter { m ->
                    m.name == "getAuthenticatorTypes" || m.name == "getAuthenticatorTypesAsUser"
                }.forEach { method ->
                    module.hook(method).intercept { chain ->
                        val res = chain.proceed()
                        if (res is Array<*>) {
                            var filtered = false
                            val kept = ArrayList<AuthenticatorDescription>(res.size)
                            for (item in res) {
                                val desc = item as? AuthenticatorDescription ?: continue
                                if (desc.type in BLOCKED_EXTERNAL_ACCOUNT_TYPES || desc.packageName in BROKER_PACKAGES) {
                                    filtered = true
                                    recordIntercept(BlockKind.BROKER, "authTypes", "getAuthenticatorTypes hid ${desc.type} (${desc.packageName})")
                                } else {
                                    kept.add(desc)
                                }
                            }
                            if (filtered) kept.toTypedArray() else res
                        } else {
                            res
                        }
                    }
                    hooked++
                }
            }

            amClass.declaredMethods.filter { m ->
                m.name == "getAccounts" ||
                    m.name == "getAccountsByType" ||
                    m.name == "getAccountsByTypeForPackage" ||
                    m.name == "getAccountsByTypeAsUser"
            }.forEach { method ->
                val firstIsString = method.parameterTypes.firstOrNull() == String::class.java
                module.hook(method).intercept { chain ->
                    val prevDepth = accountListDepth.get() ?: 0
                    if (prevDepth > 0) {
                        return@intercept chain.proceed()
                    }
                    if (fullIsolation && firstIsString) {
                        val type = chain.getArg(0) as? String
                        if (type != null && type in BLOCKED_EXTERNAL_ACCOUNT_TYPES) {
                            recordAccountMgrRewrite("${method.name}($type) -> empty")
                            return@intercept emptyArray<Account>()
                        }
                    }
                    accountListDepth.set(prevDepth + 1)
                    try {
                        val res = chain.proceed()
                        if (res is Array<*>) {
                            @Suppress("UNCHECKED_CAST")
                            filterAccounts(res as Array<Account>, fullIsolation, accountSuffix)
                        } else {
                            res
                        }
                    } finally {
                        accountListDepth.set(prevDepth)
                    }
                }
                hooked++
            }

            amClass.declaredMethods.filter { m ->
                m.name == "getAccountsAndVisibilityForPackage"
            }.forEach { method ->
                module.hook(method).intercept { chain ->
                    val prevDepth = accountListDepth.get() ?: 0
                    if (prevDepth > 0) {
                        return@intercept chain.proceed()
                    }
                    val type = chain.getArg(1) as? String
                    if (fullIsolation && type != null && type in BLOCKED_EXTERNAL_ACCOUNT_TYPES) {
                        recordAccountMgrRewrite("getAccountsAndVisibilityForPackage($type) -> empty")
                        return@intercept emptyMap<Account, Int>()
                    }
                    accountListDepth.set(prevDepth + 1)
                    try {
                        val res = chain.proceed()
                        if (res is Map<*, *>) {
                            val kept = LinkedHashMap<Account, Any?>()
                            var changed = false
                            for ((k, v) in res) {
                                val acc = k as? Account ?: continue
                                if (fullIsolation) {
                                    when {
                                        acc.type in BLOCKED_EXTERNAL_ACCOUNT_TYPES -> {
                                            changed = true
                                            recordAccountMgrRewrite("hid external account in visibility map: ${acc.type}")
                                        }
                                        acc.type == OFFICE_ACCOUNT_TYPE -> {
                                            changed = true
                                            if (acc.name.endsWith(accountSuffix)) {
                                                kept[unwrapIsolatedAccount(acc, accountSuffix)] = v
                                            }
                                        }
                                        else -> kept[acc] = v
                                    }
                                } else {
                                    if (acc.type == OFFICE_ACCOUNT_TYPE && acc.name.contains(ACCOUNT_SUFFIX_MARKER)) {
                                        changed = true
                                        recordAccountMgrRewrite("hid isolated peer slot in visibility map")
                                    } else {
                                        kept[acc] = v
                                    }
                                }
                            }
                            if (changed) kept else res
                        } else {
                            res
                        }
                    } finally {
                        accountListDepth.set(prevDepth)
                    }
                }
                hooked++
            }

            amClass.declaredMethods.filter { m ->
                m.name == "getAccountsByTypeAndFeatures" &&
                    m.parameterTypes.size >= 3 &&
                    m.parameterTypes[0] == String::class.java &&
                    m.parameterTypes[2] == AccountManagerCallback::class.java
            }.forEach { method ->
                module.hook(method).intercept { chain ->
                    val type = chain.getArg(0) as? String
                    val newArgs = chain.args.toTypedArray()
                    @Suppress("UNCHECKED_CAST")
                    val origCb = newArgs[2] as? AccountManagerCallback<Array<Account>>
                    if (fullIsolation && type != null && type in BLOCKED_EXTERNAL_ACCOUNT_TYPES) {
                        recordAccountMgrRewrite("getAccountsByTypeAndFeatures($type) short-circuited")
                        val emptyFuture = ImmediateEmptyAccountsFuture()
                        if (origCb != null) {
                            val handler = if (newArgs.size >= 4) newArgs[3] as? Handler else null
                            val postHandler = handler ?: Handler(Looper.getMainLooper())
                            postHandler.post { origCb.run(emptyFuture) }
                        }
                        return@intercept emptyFuture
                    }
                    if (origCb != null) {
                        newArgs[2] = AccountManagerCallback<Array<Account>> { future ->
                            origCb.run(wrapAccountsFuture(future, fullIsolation, accountSuffix))
                        }
                    }
                    val res = chain.proceed(newArgs)
                    @Suppress("UNCHECKED_CAST")
                    val future = res as? AccountManagerFuture<Array<Account>>
                    if (future != null) wrapAccountsFuture(future, fullIsolation, accountSuffix) else res
                }
                hooked++
            }

            if (fullIsolation) {
                amClass.declaredMethods.filter { m ->
                    m.name in ACCOUNT_FIRST_ARG_METHODS &&
                        m.parameterTypes.firstOrNull() == Account::class.java
                }.forEach { method ->
                    hookAccountFirstArgMethod(method, accountSuffix)
                    hooked++
                }

                amClass.declaredMethods.filter { m ->
                    m.name == "invalidateAuthToken" &&
                        m.parameterTypes.firstOrNull() == String::class.java
                }.forEach { method ->
                    module.hook(method).intercept { chain ->
                        val type = chain.getArg(0) as? String
                        if (type != null && type in BLOCKED_EXTERNAL_ACCOUNT_TYPES) {
                            recordAccountMgrRewrite("invalidateAuthToken($type) ignored")
                            null
                        } else {
                            chain.proceed()
                        }
                    }
                    hooked++
                }
            }

            amClass.declaredMethods.filter { m ->
                m.name == "addOnAccountsUpdatedListener" &&
                    m.parameterTypes.firstOrNull() == OnAccountsUpdateListener::class.java
            }.forEach { method ->
                val hasTypesArg = method.parameterTypes.size >= 4 &&
                    method.parameterTypes[3] == Array<String>::class.java
                module.hook(method).intercept { chain ->
                    val origListener = chain.getArg(0) as? OnAccountsUpdateListener ?: return@intercept chain.proceed()
                    val alreadyWrapped = synchronized(listenerLock) { origListener in wrapperSet }
                    if (alreadyWrapped) {
                        return@intercept chain.proceed()
                    }
                    val wrapper = synchronized(listenerLock) {
                        listenerWrappers.getOrPut(origListener) {
                            val w = OnAccountsUpdateListener { accounts ->
                                origListener.onAccountsUpdated(filterAccounts(accounts, fullIsolation, accountSuffix))
                            }
                            wrapperSet.add(w)
                            w
                        }
                    }
                    val newArgs = chain.args.toTypedArray()
                    newArgs[0] = wrapper
                    if (fullIsolation && hasTypesArg) {
                        @Suppress("UNCHECKED_CAST")
                        val types = newArgs[3] as? Array<String>
                        if (types != null) {
                            newArgs[3] = types.filter { it !in BLOCKED_EXTERNAL_ACCOUNT_TYPES }.toTypedArray()
                        }
                    }
                    chain.proceed(newArgs)
                }
                hooked++
            }

            amClass.declaredMethods.filter { m ->
                m.name == "removeOnAccountsUpdatedListener" &&
                    m.parameterTypes.firstOrNull() == OnAccountsUpdateListener::class.java
            }.forEach { method ->
                module.hook(method).intercept { chain ->
                    val origListener = chain.getArg(0) as? OnAccountsUpdateListener ?: return@intercept chain.proceed()
                    val wrapper = synchronized(listenerLock) {
                        listenerWrappers.remove(origListener)?.also { wrapperSet.remove(it) }
                    }
                    if (wrapper != null) {
                        val newArgs = chain.args.toTypedArray()
                        newArgs[0] = wrapper
                        chain.proceed(newArgs)
                    } else {
                        chain.proceed()
                    }
                }
                hooked++
            }

            hookCount.addAndGet(hooked)
            if (hooked > 0) {
                hookHealth.record(HookHealthTracker.TARGET_ACCOUNT_MANAGER, HookStatus.OK, "$hooked methods")
            } else {
                hookHealth.record(
                    HookHealthTracker.TARGET_ACCOUNT_MANAGER,
                    HookStatus.FAILED,
                    "NoSuchMethodException: no AccountManager methods matched"
                )
            }
        }.onFailure {
            val reason = DiagnosticSanitizer.formatThrowable(it)
            hookHealth.record(HookHealthTracker.TARGET_ACCOUNT_MANAGER, HookStatus.FAILED, reason)
            recordError("Failed to hook AccountManager: $reason", it)
        }
    }

    private fun hookAccountFirstArgMethod(method: Method, accountSuffix: String) {
        val isRename = method.name == "renameAccount"
        module.hook(method).intercept { chain ->
            val acc = chain.getArg(0) as? Account ?: return@intercept chain.proceed()
            if (acc.type == OFFICE_ACCOUNT_TYPE) {
                val isolated = toIsolatedAccount(acc, accountSuffix)
                val newArgs = chain.args.toTypedArray()
                newArgs[0] = isolated
                if (isRename && newArgs.size >= 2) {
                    val newName = newArgs[1] as? String
                    if (newName != null && !newName.endsWith(accountSuffix)) {
                        newArgs[1] = "$newName$accountSuffix"
                    }
                    if (newArgs.size >= 3) {
                        @Suppress("UNCHECKED_CAST")
                        val origCb = newArgs[2] as? AccountManagerCallback<Account>
                        if (origCb != null) {
                            newArgs[2] = AccountManagerCallback<Account> { future ->
                                origCb.run(wrapSingleAccountFuture(future, accountSuffix))
                            }
                        }
                    }
                }
                val res = chain.proceed(newArgs)
                if (isRename) {
                    @Suppress("UNCHECKED_CAST")
                    val future = res as? AccountManagerFuture<Account>
                    if (future != null) wrapSingleAccountFuture(future, accountSuffix) else res
                } else {
                    res
                }
            } else {
                chain.proceed()
            }
        }
    }

    companion object {
        private const val OFFICE_ACCOUNT_TYPE = "com.microsoft.office"
        private const val ACCOUNT_SUFFIX_MARKER = "@@"

        private const val ACTION_SHARED_PREF_BIND = "com.microsoft.office.plat.sharedprefservice.BIND"
        private const val CLS_SHARED_PREF_SERVICE = "com.microsoft.office.plat.sharedprefservice.SharedPrefService"

        private const val ACTION_TOKEN_SHARING = "com.microsoft.tokenshare.TokenSharingService"
        private const val CLS_TOKEN_SHARING_SERVICE = "com.microsoft.tokenshare.TokenSharingService"

        private const val BROKER_AUTHORITY_SUFFIX = ".microsoft.identity.broker"

        private val BROKER_SERVICE_ACTIONS = setOf(
            "com.microsoft.identity.client.MicrosoftAuth",
            "com.microsoft.workaccount.BrokerAccount",
            "com.microsoft.identity.client.DeviceRegistration",
        )

        private val BROKER_PACKAGES = setOf(
            "com.azure.authenticator",
            "com.microsoft.windowsintune.companyportal",
            "com.microsoft.appmanager",
            "com.microsoft.intune",
        )

        private val OFFICE_SIBLING_PACKAGES = setOf(
            "com.microsoft.office.excel",
            "com.microsoft.office.word",
            "com.microsoft.office.powerpoint",
            "com.microsoft.office.onenote",
            "com.microsoft.office.officehubrow",
        )

        private val BLOCKED_EXTERNAL_ACCOUNT_TYPES = setOf(
            "com.microsoft.workaccount",
            "com.microsoft.workaccount.authapp",
            "com.microsoft.msa.authapp",
            "com.microsoft.entra",
            "com.microsoft.authapppassthroughbackup",
            "com.microsoft.skydrive",
            "com.microsoft.skydrive.v2",
            "com.microsoft.emmx",
            "com.microsoft.office.outlook.USER_ACCOUNT",
        )

        private val CONTENT_RESOLVER_METHODS = setOf(
            "call",
            "query",
            "insert",
            "update",
            "delete",
            "acquireContentProviderClient",
            "acquireUnstableContentProviderClient",
        )

        private val ACCOUNT_FIRST_ARG_METHODS = setOf(
            "addAccountExplicitly",
            "blockingGetAuthToken",
            "clearPassword",
            "confirmCredentials",
            "getAccountVisibility",
            "getAuthToken",
            "getPackagesAndVisibilityForAccount",
            "getPassword",
            "getUserData",
            "hasFeatures",
            "isCredentialsUpdateSuggested",
            "notifyAccountAuthenticated",
            "peekAuthToken",
            "removeAccount",
            "removeAccountExplicitly",
            "renameAccount",
            "setAccountVisibility",
            "setAuthToken",
            "setPassword",
            "setUserData",
            "startUpdateCredentialsSession",
            "updateCredentials",
        )
    }
}
