package io.github.marukon.adalkeyisolator

import java.util.concurrent.ConcurrentHashMap

enum class HookStatus(val wireValue: String) {
    OK("OK"),
    FALLBACK("FALLBACK"),
    FAILED("FAILED");

    companion object {
        fun fromWire(wire: String?): HookStatus? = when (wire?.trim()?.uppercase()) {
            "OK" -> OK
            "FALLBACK" -> FALLBACK
            "FAILED" -> FAILED
            else -> null
        }
    }
}

data class HookHealthRecord(
    val target: String,
    val status: HookStatus,
    val reason: String = "",
)

sealed class MsalHookOutcome {
    data class Succeeded(val detail: String) : MsalHookOutcome()
    data class ClassMissing(val throwable: Throwable) : MsalHookOutcome()
    data class Failed(val throwable: Throwable) : MsalHookOutcome()
}

class HookHealthTracker {
    private val records = ConcurrentHashMap<String, HookHealthRecord>()
    private val missingClassTargets = ConcurrentHashMap.newKeySet<String>()

    fun record(target: String, status: HookStatus, reason: String = "") {
        val cleanTarget = DiagnosticSanitizer.sanitizeInline(target, MAX_TARGET_LENGTH)
        if (cleanTarget.isEmpty()) return
        val cleanReason = DiagnosticSanitizer.sanitizeInline(reason, DiagnosticSanitizer.MAX_REASON_LENGTH)
        records.compute(cleanTarget) { _, existing ->
            if (existing?.status == HookStatus.OK && status != HookStatus.OK) {
                existing
            } else {
                HookHealthRecord(cleanTarget, status, cleanReason)
            }
        }
        if (status == HookStatus.OK) {
            missingClassTargets.remove(cleanTarget)
        }
    }

    fun isOk(target: String): Boolean = records[target]?.status == HookStatus.OK

    fun recordMsalOutcomes(
        outcomes: Map<String, MsalHookOutcome>,
        anyMsalHookActive: Boolean,
        onFailure: (target: String, throwable: Throwable, formattedReason: String) -> Unit = { _, _, _ -> },
    ) {
        val hasSuccess = anyMsalHookActive ||
            outcomes.values.any { it is MsalHookOutcome.Succeeded } ||
            MSAL_TARGETS.any { isOk(it) }

        for ((target, outcome) in outcomes) {
            when (outcome) {
                is MsalHookOutcome.Succeeded -> {
                    record(target, HookStatus.OK, outcome.detail)
                }
                is MsalHookOutcome.Failed -> {
                    missingClassTargets.remove(target)
                    val reason = DiagnosticSanitizer.formatThrowable(outcome.throwable)
                    if (!isOk(target)) {
                        record(target, HookStatus.FAILED, reason)
                        onFailure(target, outcome.throwable, reason)
                    }
                }
                is MsalHookOutcome.ClassMissing -> {
                    if (!isOk(target)) {
                        missingClassTargets.add(target)
                        val typeName = outcome.throwable.javaClass.simpleName.ifBlank { "ClassNotFoundException" }
                        if (hasSuccess) {
                            record(target, HookStatus.FALLBACK, "$typeName (fallback active)")
                        } else {
                            record(target, HookStatus.FAILED, DiagnosticSanitizer.formatThrowable(outcome.throwable))
                        }
                    }
                }
            }
        }

        if (hasSuccess) {
            for (missingTarget in missingClassTargets.toList()) {
                val existing = records[missingTarget]
                if (existing != null && existing.status == HookStatus.FAILED) {
                    val typeName = existing.reason.substringBefore(':').ifBlank { "ClassNotFoundException" }
                    record(missingTarget, HookStatus.FALLBACK, "$typeName (fallback active)")
                }
            }
        }
    }

    fun snapshot(): List<HookHealthRecord> {
        val orderMap = DISPLAY_ORDER.withIndex().associate { it.value to it.index }
        return records.values.sortedWith(
            compareBy<HookHealthRecord> { orderMap[it.target] ?: Int.MAX_VALUE }
                .thenBy { it.target }
        )
    }

    fun serialize(): String = HookHealthCodec.encode(snapshot())

    companion object {
        private const val MAX_TARGET_LENGTH = 64

        const val TARGET_KEYSTORE = "KeyStore"
        const val TARGET_KEYGEN_BUILDER = "KeyGenParameterSpec.Builder"
        const val TARGET_KEYPAIR_BUILDER = "KeyPairGeneratorSpec.Builder.setAlias"
        const val TARGET_MSAL_FACTORY = "Factory.create"
        const val TARGET_MSAL_KEYSTORE_PROVIDER = "KeyStoreProvider"
        const val TARGET_MSAL_WRAPPED_PROVIDER = "WrappedProvider"
        const val TARGET_PACKAGE_MANAGER = "ApplicationPackageManager"
        const val TARGET_CONTEXT_IMPL = "ContextImpl"
        const val TARGET_CONTENT_RESOLVER = "ContentResolver"
        const val TARGET_ACCOUNT_MANAGER = "AccountManager"
        const val TARGET_SHARED_PREF_SERVICE = "SharedPrefService.onBind"
        const val TARGET_TOKEN_SHARING_SERVICE = "TokenSharingService.onBind"

        private val MSAL_TARGETS = setOf(
            TARGET_MSAL_FACTORY,
            TARGET_MSAL_KEYSTORE_PROVIDER,
            TARGET_MSAL_WRAPPED_PROVIDER,
        )

        private val DISPLAY_ORDER = listOf(
            TARGET_KEYSTORE,
            TARGET_KEYGEN_BUILDER,
            TARGET_KEYPAIR_BUILDER,
            TARGET_MSAL_FACTORY,
            TARGET_MSAL_KEYSTORE_PROVIDER,
            TARGET_MSAL_WRAPPED_PROVIDER,
            TARGET_SHARED_PREF_SERVICE,
            TARGET_TOKEN_SHARING_SERVICE,
            TARGET_PACKAGE_MANAGER,
            TARGET_CONTEXT_IMPL,
            TARGET_CONTENT_RESOLVER,
            TARGET_ACCOUNT_MANAGER,
        )
    }
}

object HookHealthCodec {
    const val MAX_SERIALIZED_LENGTH = 4096

    fun encode(records: List<HookHealthRecord>): String {
        if (records.isEmpty()) return ""
        val sb = StringBuilder()
        for (record in records) {
            val target = DiagnosticSanitizer.sanitizeInline(record.target, 64)
            if (target.isEmpty()) continue
            val reason = DiagnosticSanitizer.sanitizeInline(record.reason, DiagnosticSanitizer.MAX_REASON_LENGTH)
            val line = "$target|${record.status.wireValue}|$reason"
            val sepLen = if (sb.isEmpty()) 0 else 1
            if (sb.length + sepLen + line.length > MAX_SERIALIZED_LENGTH) {
                break
            }
            if (sepLen > 0) sb.append('\n')
            sb.append(line)
        }
        return sb.toString()
    }

    fun decode(encoded: String?): List<HookHealthRecord> {
        if (encoded.isNullOrBlank()) return emptyList()
        val result = ArrayList<HookHealthRecord>()
        for (rawLine in encoded.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val firstSep = line.indexOf('|')
            if (firstSep <= 0) continue
            val secondSep = line.indexOf('|', firstSep + 1)
            val target = DiagnosticSanitizer.sanitizeInline(line.substring(0, firstSep), 64)
            val statusStr = if (secondSep > firstSep) {
                line.substring(firstSep + 1, secondSep)
            } else {
                line.substring(firstSep + 1)
            }
            val status = HookStatus.fromWire(statusStr) ?: continue
            val reason = if (secondSep > firstSep && secondSep + 1 < line.length) {
                DiagnosticSanitizer.sanitizeInline(line.substring(secondSep + 1), DiagnosticSanitizer.MAX_REASON_LENGTH)
            } else {
                ""
            }
            if (target.isNotEmpty()) {
                result.add(HookHealthRecord(target, status, reason))
            }
        }
        return result
    }

    fun sanitizeSerialized(encoded: String?): String = encode(decode(encoded))
}
