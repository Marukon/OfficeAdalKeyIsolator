package io.github.marukon.adalkeyisolator

import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.security.KeyStore
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MainHook : XposedModule() {

    private val bootHooked = AtomicBoolean(false)
    private val appHooked = AtomicBoolean(false)
    private val firstRewriteLogged = AtomicBoolean(false)
    @Volatile
    private var providerVisible: Boolean? = null
    private val hookedClassLoaders = Collections.newSetFromMap(IdentityHashMap<ClassLoader, Boolean>())
    private val msalHookLabels = CopyOnWriteArraySet<String>()
    private val hookHealth = HookHealthTracker()

    private val bootHookCount = AtomicInteger(0)
    private val msalHookCount = AtomicInteger(0)
    private val rewriteCount = AtomicInteger(0)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var targetPackage: String? = null

    @Volatile
    private var cachedVersionName: String = ""

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var isolationMode: IsolationMode = IsolationMode.OFF

    @Volatile
    private var isolatedPeersSignature: String = ""

    private val accountIsolator: AccountIsolator by lazy {
        AccountIsolator(
            module = this,
            hookHealth = hookHealth,
            logBoth = { priority, msg, tr -> logBoth(priority, msg, tr) },
            recordError = { msg, tr -> recordError(msg, tr) },
            onFirstIntercept = { reportStatusAsync(targetPackage) }
        )
    }

    private fun readIsolatedPackages(): Set<String> = runCatching {
        IsolationConfig.resolveIsolatedPackages(getRemotePreferences(IsolationConfig.PREF_MODULE_CONFIG))
    }.onFailure {
        logBoth(Log.WARN, "Failed to read remote preferences: ${it.message}", it)
    }.getOrDefault(emptySet())

    override fun onPackageReady(param: PackageReadyParam) {
        super.onPackageReady(param)
        val pkg = param.packageName
        if (pkg == "system" || pkg == "android") return

        if (targetPackage == null && param.isFirstPackage) {
            targetPackage = pkg
        }
        val activePkg = targetPackage ?: pkg
        val isolatedAlias = "${ADAL_KEY_ALIAS}_$activePkg"

        if (param.isFirstPackage && bootHooked.compareAndSet(false, true)) {
            hookAndroidKeyStore(isolatedAlias)
            val isolatedPackages = readIsolatedPackages()
            val mode = IsolationConfig.computeMode(activePkg, isolatedPackages)
            isolationMode = mode
            isolatedPeersSignature = IsolationConfig.formatPeerSignature(isolatedPackages)
            if (mode != IsolationMode.OFF) {
                accountIsolator.installSystemHooks(activePkg, mode, isolatedPackages)
            }
        }
        if (appHooked.compareAndSet(false, true)) {
            hookApplicationOnCreate(activePkg)
        }
        hookMicrosoftProviders(activePkg, isolatedAlias, param.classLoader)
    }

    private fun onAliasRewritten(isolatedAlias: String) {
        rewriteCount.incrementAndGet()
        if (firstRewriteLogged.compareAndSet(false, true)) {
            logBoth(Log.INFO, "Rewriting alias '$ADAL_KEY_ALIAS' -> '$isolatedAlias'")
            reportStatusAsync(targetPackage)
        }
    }

    private fun proceedWithReplacedAlias(
        chain: XposedInterface.Chain,
        argIndex: Int,
        isolatedAlias: String,
        requireAndroidKeyStore: Boolean = false
    ): Any? {
        if (requireAndroidKeyStore) {
            val ks = chain.thisObject as? KeyStore ?: return chain.proceed()
            if (!ANDROID_KEY_STORE.equals(ks.type, ignoreCase = true)) {
                return chain.proceed()
            }
        }
        val raw = chain.getArg(argIndex) as? String
        if (raw == ADAL_KEY_ALIAS) {
            onAliasRewritten(isolatedAlias)
            val newArgs = chain.args.toTypedArray()
            newArgs[argIndex] = isolatedAlias
            return chain.proceed(newArgs)
        }
        return chain.proceed()
    }

    private fun hookApplicationOnCreate(pkg: String) {
        runCatching {
            val onCreateMethod = Application::class.java.getDeclaredMethod("onCreate")
            hook(onCreateMethod).intercept { chain ->
                val result = chain.proceed()
                val app = chain.thisObject as? Application
                if (app != null && appContext == null) {
                    val ctx = app.applicationContext ?: app
                    appContext = ctx
                    cachedVersionName = runCatching {
                        ctx.packageManager.getPackageInfo(
                            pkg,
                            PackageManager.PackageInfoFlags.of(0L)
                        ).versionName.orEmpty()
                    }.getOrDefault("")
                    registerPingReceiver(app, pkg)
                    reportStatusAsync(pkg)
                }
                result
            }
        }.onFailure {
            recordError("Application.onCreate hook failed: ${it.message}")
        }
    }

    private fun registerPingReceiver(app: Application, pkg: String) {
        if (Application.getProcessName() != pkg) return
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val callerToken = runCatching {
                        intent?.getParcelableExtra(
                            IsolationConfig.EXTRA_CALLER_TOKEN,
                            PendingIntent::class.java
                        )
                    }.getOrNull()
                    val isApi34Plus = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                    val senderPkg = if (isApi34Plus) sentFromPackage else null
                    if (!IsolationConfig.isAuthorizedPingCaller(
                            expectedPackage = BuildConfig.APPLICATION_ID,
                            tokenCreatorPackage = callerToken?.creatorPackage,
                            sentFromPackage = senderPkg,
                            requireSentFromPackage = isApi34Plus
                        )
                    ) {
                        return
                    }
                    setResult(Activity.RESULT_OK, pkg, buildStatusBundle(pkg))
                }
            }
            app.registerReceiver(
                receiver,
                IntentFilter(IsolationConfig.ACTION_PING),
                IsolationConfig.PERMISSION_PING,
                null,
                Context.RECEIVER_EXPORTED
            )
        }.onFailure {
            recordError("Ping receiver failed: ${it.message}", it)
        }
    }

    private fun buildStatusBundle(pkgName: String): Bundle {
        val ctx = appContext
        if (cachedVersionName.isEmpty() && ctx != null) {
            cachedVersionName = runCatching {
                ctx.packageManager.getPackageInfo(
                    pkgName,
                    PackageManager.PackageInfoFlags.of(0L)
                ).versionName.orEmpty()
            }.getOrDefault("")
        }
        val msalSummary = if (msalHookLabels.isEmpty()) {
            "none"
        } else {
            msalHookLabels.sorted().joinToString(", ")
        }
        val isoActive = isolationMode != IsolationMode.OFF
        return Bundle().apply {
            putInt(StatusProvider.KEY_BOOT_HOOK_COUNT, bootHookCount.get())
            putInt(StatusProvider.KEY_MSAL_HOOK_COUNT, msalHookCount.get())
            putInt(StatusProvider.KEY_REWRITE_COUNT, rewriteCount.get())
            putString(StatusProvider.KEY_PROCESS_NAME, Application.getProcessName())
            putString(StatusProvider.KEY_VERSION_NAME, cachedVersionName)
            putString(StatusProvider.KEY_HOOK_DETAILS, "KeyStore=${bootHookCount.get()} | MSAL=[$msalSummary]")
            putString(StatusProvider.KEY_ERROR, DiagnosticSanitizer.sanitizeError(lastError))
            putString(StatusProvider.KEY_HOOK_HEALTH, hookHealth.serialize())
            putBoolean(
                StatusProvider.KEY_ACCOUNT_ISOLATION_ENABLED,
                isolationMode == IsolationMode.FULL_ISOLATION
            )
            putString(StatusProvider.KEY_ISOLATION_MODE, isolationMode.wireValue)
            putString(StatusProvider.KEY_ISOLATED_PEERS_SIGNATURE, isolatedPeersSignature)
            putInt(
                StatusProvider.KEY_SSO_HOOK_COUNT,
                if (isoActive) accountIsolator.hookCount.get() else 0
            )
            putInt(
                StatusProvider.KEY_SSO_BLOCK_COUNT,
                if (isoActive) accountIsolator.totalIntercepts() else 0
            )
            putString(
                StatusProvider.KEY_SSO_DETAILS,
                if (isoActive) accountIsolator.summaryString() else ""
            )
        }
    }

    private fun canReachStatusProvider(ctx: Context): Boolean {
        providerVisible?.let { return it }
        synchronized(this) {
            providerVisible?.let { return it }
            val resolved = runCatching {
                ctx.packageManager.resolveContentProvider(
                    StatusProvider.AUTHORITY,
                    PackageManager.ComponentInfoFlags.of(0L)
                )
            }.getOrNull()
            return (resolved != null).also { providerVisible = it }
        }
    }

    private fun reportStatusAsync(pkg: String?) {
        val ctx = appContext ?: return
        val pkgName = pkg ?: return
        if (Application.getProcessName() != pkgName) return
        if (!canReachStatusProvider(ctx)) return
        Thread({
            runCatching {
                ctx.contentResolver.call(
                    Uri.parse("content://${StatusProvider.AUTHORITY}"),
                    StatusProvider.METHOD_REPORT,
                    pkgName,
                    buildStatusBundle(pkgName)
                )
            }
        }, "AdalKeyStatusReporter").apply {
            isDaemon = true
            start()
        }
    }

    private fun recordError(msg: String, tr: Throwable? = null) {
        val sanitizedMsg = DiagnosticSanitizer.sanitizeError(msg)
        if (sanitizedMsg.isNotEmpty()) {
            val combined = if (lastError.isNullOrEmpty()) sanitizedMsg else "$lastError; $sanitizedMsg"
            lastError = DiagnosticSanitizer.sanitizeError(combined)
        }
        logBoth(Log.ERROR, sanitizedMsg.ifEmpty { msg }, tr)
    }

    private fun hookAndroidKeyStore(isolatedAlias: String) {
        runCatching {
            val aliasMethods = KeyStore::class.java.declaredMethods.filter { m ->
                m.name in KEYSTORE_ALIAS_METHODS && m.parameterTypes.firstOrNull() == String::class.java
            }
            if (aliasMethods.isEmpty()) {
                throw NoSuchMethodException("No java.security.KeyStore alias methods matched")
            }
            aliasMethods.forEach { method ->
                hook(method).intercept { chain ->
                    proceedWithReplacedAlias(chain, 0, isolatedAlias, requireAndroidKeyStore = true)
                }
            }
            bootHookCount.addAndGet(aliasMethods.size)
            hookHealth.record(HookHealthTracker.TARGET_KEYSTORE, HookStatus.OK, "${aliasMethods.size} methods")
            logBoth(Log.INFO, "Hooked KeyStore (${aliasMethods.size} methods) -> $isolatedAlias")
        }.onFailure {
            val reason = DiagnosticSanitizer.formatThrowable(it)
            hookHealth.record(HookHealthTracker.TARGET_KEYSTORE, HookStatus.FAILED, reason)
            recordError("Failed to hook java.security.KeyStore: $reason", it)
        }

        runCatching {
            val keyGenBuilder = Class.forName("android.security.keystore.KeyGenParameterSpec\$Builder")
            val ctors = keyGenBuilder.declaredConstructors.filter { c ->
                c.parameterTypes.firstOrNull() == String::class.java
            }
            if (ctors.isEmpty()) {
                throw NoSuchMethodException("No KeyGenParameterSpec.Builder constructors matched")
            }
            ctors.forEach { ctor ->
                hook(ctor).intercept { chain ->
                    proceedWithReplacedAlias(chain, 0, isolatedAlias)
                }
            }
            bootHookCount.addAndGet(ctors.size)
            hookHealth.record(HookHealthTracker.TARGET_KEYGEN_BUILDER, HookStatus.OK, "${ctors.size} ctors")
            logBoth(Log.INFO, "Hooked KeyGenParameterSpec.Builder (${ctors.size} ctors)")
        }.onFailure {
            val reason = DiagnosticSanitizer.formatThrowable(it)
            hookHealth.record(HookHealthTracker.TARGET_KEYGEN_BUILDER, HookStatus.FAILED, reason)
            recordError("Failed to hook KeyGenParameterSpec.Builder: $reason", it)
        }

        runCatching {
            @Suppress("DEPRECATION")
            val keyPairBuilder = Class.forName("android.security.KeyPairGeneratorSpec\$Builder")
            val setAlias = keyPairBuilder.getDeclaredMethod("setAlias", String::class.java)
            hook(setAlias).intercept { chain ->
                proceedWithReplacedAlias(chain, 0, isolatedAlias)
            }
            bootHookCount.incrementAndGet()
            hookHealth.record(HookHealthTracker.TARGET_KEYPAIR_BUILDER, HookStatus.OK, "1 method")
            logBoth(Log.INFO, "Hooked KeyPairGeneratorSpec.Builder.setAlias")
        }.onFailure {
            if (it is ClassNotFoundException || it is NoClassDefFoundError || it is NoSuchMethodException) {
                hookHealth.record(
                    HookHealthTracker.TARGET_KEYPAIR_BUILDER,
                    HookStatus.FALLBACK,
                    "${it.javaClass.simpleName} (legacy API unavailable)"
                )
                logBoth(Log.WARN, "KeyPairGeneratorSpec.Builder.setAlias unavailable", it)
            } else {
                val reason = DiagnosticSanitizer.formatThrowable(it)
                hookHealth.record(HookHealthTracker.TARGET_KEYPAIR_BUILDER, HookStatus.FAILED, reason)
                recordError("Failed to hook KeyPairGeneratorSpec.Builder.setAlias: $reason", it)
            }
        }
    }

    private fun hookGetAliasMethod(
        cls: Class<*>,
        isolatedAlias: String,
        label: String
    ): Int {
        val method = runCatching { cls.getDeclaredMethod("getAlias") }.getOrNull() ?: return 0
        if (method.returnType != String::class.java) return 0
        hook(method).intercept { chain ->
            val res = chain.proceed()
            if (res == ADAL_KEY_ALIAS) {
                onAliasRewritten(isolatedAlias)
                isolatedAlias
            } else {
                res
            }
        }
        msalHookLabels.add("$label.getAlias")
        return 1
    }

    private fun hookMicrosoftProviders(pkg: String, isolatedAlias: String, classLoader: ClassLoader) {
        synchronized(hookedClassLoaders) {
            if (!hookedClassLoaders.add(classLoader)) return
        }

        var count = 0
        val outcomes = LinkedHashMap<String, MsalHookOutcome>()

        val factoryClass = try {
            classLoader.loadClass(CLS_PROVIDER_FACTORY)
        } catch (t: ClassNotFoundException) {
            outcomes[HookHealthTracker.TARGET_MSAL_FACTORY] = MsalHookOutcome.ClassMissing(t)
            null
        } catch (t: NoClassDefFoundError) {
            outcomes[HookHealthTracker.TARGET_MSAL_FACTORY] = MsalHookOutcome.ClassMissing(t)
            null
        }
        if (factoryClass != null) {
            runCatching {
                val createMethod = factoryClass.getDeclaredMethod(
                    "create",
                    String::class.java,
                    String::class.java,
                    Context::class.java
                )
                hook(createMethod).intercept { chain ->
                    proceedWithReplacedAlias(chain, 0, isolatedAlias)
                }
                msalHookLabels.add("Factory.create")
                count++
                outcomes[HookHealthTracker.TARGET_MSAL_FACTORY] = MsalHookOutcome.Succeeded("1 method")
            }.onFailure {
                outcomes[HookHealthTracker.TARGET_MSAL_FACTORY] = MsalHookOutcome.Failed(it)
            }
        }

        val providerClass = try {
            classLoader.loadClass(CLS_KEYSTORE_PROVIDER)
        } catch (t: ClassNotFoundException) {
            outcomes[HookHealthTracker.TARGET_MSAL_KEYSTORE_PROVIDER] = MsalHookOutcome.ClassMissing(t)
            null
        } catch (t: NoClassDefFoundError) {
            outcomes[HookHealthTracker.TARGET_MSAL_KEYSTORE_PROVIDER] = MsalHookOutcome.ClassMissing(t)
            null
        }
        if (providerClass != null) {
            runCatching {
                var providerHooks = 0
                providerClass.declaredConstructors.filter { c ->
                    val types = c.parameterTypes
                    types.size >= 2 && types[0] == Context::class.java && types[1] == String::class.java
                }.forEach { ctor ->
                    hook(ctor).intercept { chain ->
                        proceedWithReplacedAlias(chain, 1, isolatedAlias)
                    }
                    msalHookLabels.add("KeyStoreProvider(ctor)")
                    providerHooks++
                }
                providerHooks += hookGetAliasMethod(providerClass, isolatedAlias, "KeyStoreProvider")
                if (providerHooks > 0) {
                    count += providerHooks
                    outcomes[HookHealthTracker.TARGET_MSAL_KEYSTORE_PROVIDER] =
                        MsalHookOutcome.Succeeded("$providerHooks hooks")
                } else {
                    outcomes[HookHealthTracker.TARGET_MSAL_KEYSTORE_PROVIDER] =
                        MsalHookOutcome.Failed(NoSuchMethodException("No KeyStoreProvider ctor or getAlias()"))
                }
            }.onFailure {
                outcomes[HookHealthTracker.TARGET_MSAL_KEYSTORE_PROVIDER] = MsalHookOutcome.Failed(it)
            }
        }

        val wrappedClass = try {
            classLoader.loadClass(CLS_WRAPPED_PROVIDER)
        } catch (t: ClassNotFoundException) {
            outcomes[HookHealthTracker.TARGET_MSAL_WRAPPED_PROVIDER] = MsalHookOutcome.ClassMissing(t)
            null
        } catch (t: NoClassDefFoundError) {
            outcomes[HookHealthTracker.TARGET_MSAL_WRAPPED_PROVIDER] = MsalHookOutcome.ClassMissing(t)
            null
        }
        if (wrappedClass != null) {
            runCatching {
                var wrappedHooks = 0
                wrappedClass.declaredConstructors.filter { c ->
                    c.parameterTypes.firstOrNull() == String::class.java
                }.forEach { ctor ->
                    hook(ctor).intercept { chain ->
                        proceedWithReplacedAlias(chain, 0, isolatedAlias)
                    }
                    msalHookLabels.add("WrappedProvider(ctor)")
                    wrappedHooks++
                }
                wrappedHooks += hookGetAliasMethod(wrappedClass, isolatedAlias, "WrappedProvider")
                if (wrappedHooks > 0) {
                    count += wrappedHooks
                    outcomes[HookHealthTracker.TARGET_MSAL_WRAPPED_PROVIDER] =
                        MsalHookOutcome.Succeeded("$wrappedHooks hooks")
                } else {
                    outcomes[HookHealthTracker.TARGET_MSAL_WRAPPED_PROVIDER] =
                        MsalHookOutcome.Failed(NoSuchMethodException("No WrappedProvider ctor or getAlias()"))
                }
            }.onFailure {
                outcomes[HookHealthTracker.TARGET_MSAL_WRAPPED_PROVIDER] = MsalHookOutcome.Failed(it)
            }
        }

        if (count > 0) {
            msalHookCount.addAndGet(count)
            logBoth(Log.INFO, "Hooked $count MSAL KeyProvider entry points for $pkg -> $isolatedAlias")
        }

        hookHealth.recordMsalOutcomes(
            outcomes = outcomes,
            anyMsalHookActive = msalHookCount.get() > 0 || count > 0,
        ) { target, tr, reason ->
            recordError("MSAL $target hook failed: $reason", tr)
        }

        if (isolationMode != IsolationMode.OFF) {
            accountIsolator.installAppHooks(pkg, isolationMode, classLoader)
        }
    }

    private fun logBoth(priority: Int, msg: String, tr: Throwable? = null) {
        if (tr != null) {
            log(priority, TAG, msg, tr)
            Log.println(priority, TAG, "$msg\n${Log.getStackTraceString(tr)}")
        } else {
            log(priority, TAG, msg)
            Log.println(priority, TAG, msg)
        }
    }

    companion object {
        private const val TAG = "OfficeAdalKeyIsolator"
        private const val ADAL_KEY_ALIAS = "AdalKey"
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"

        private const val CLS_PROVIDER_FACTORY =
            "com.microsoft.identity.common.crypto.KeyStoreBackedSecretKeyProviderFactory"
        private const val CLS_KEYSTORE_PROVIDER =
            "com.microsoft.identity.common.crypto.KeyStoreBackedSecretKeyProvider"
        private const val CLS_WRAPPED_PROVIDER =
            "com.microsoft.identity.common.crypto.AndroidWrappedKeyProvider"

        private val KEYSTORE_ALIAS_METHODS = setOf(
            "containsAlias",
            "deleteEntry",
            "getEntry",
            "setEntry",
            "getKey",
            "setKeyEntry",
            "getCertificate",
            "getCertificateChain",
            "setCertificateEntry",
            "isKeyEntry",
            "isCertificateEntry",
            "getCreationDate",
        )
    }
}
