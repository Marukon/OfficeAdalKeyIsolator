package io.github.marukon.adalkeyisolator

data class EnvironmentInfo(
    val manufacturer: String,
    val model: String,
    val androidRelease: String,
    val sdkInt: Int,
    val moduleVersionName: String,
    val moduleVersionCode: Int,
    val lsposedConnected: Boolean,
    val lsposedApiVersion: Int?,
    val scopeState: String,
    val isolationPolicy: String,
    val generatedAt: String,
)

data class AppDiagnosticInfo(
    val label: String,
    val packageName: String,
    val versionName: String,
    val signatureVerified: Boolean,
    val scopeText: String,
    val processText: String,
    val compatText: String,
    val isolationPolicyText: String,
    val receiptText: String,
    val hookHealth: List<HookHealthRecord>,
    val errorReasons: List<String>,
)

object DiagnosticReportBuilder {

    fun buildEnvironmentHeader(env: EnvironmentInfo): String = buildString {
        appendLine("=== OfficeAdalKeyIsolator Diagnostic Report ===")
        appendLine("Generated: ${env.generatedAt}")
        appendLine("Device: ${env.manufacturer} ${env.model}")
        appendLine("Android: ${env.androidRelease} (SDK ${env.sdkInt})")
        appendLine("Module: v${env.moduleVersionName} (${env.moduleVersionCode})")
        val lspText = if (env.lsposedConnected && env.lsposedApiVersion != null) {
            "Connected (API ${env.lsposedApiVersion})"
        } else {
            "Disconnected"
        }
        appendLine("LSPosed: $lspText")
        appendLine("Scope: ${env.scopeState}")
        appendLine("Isolation Policy: ${env.isolationPolicy}")
    }.trimEnd()

    fun buildAppSection(app: AppDiagnosticInfo): String = buildString {
        appendLine("=== ${app.label} ===")
        appendLine("Package: ${app.packageName}")
        appendLine("Version: ${app.versionName.ifEmpty { "unknown" }}")
        appendLine("Isolated Alias: AdalKey_${app.packageName}")
        appendLine("Scope: ${app.scopeText}")
        appendLine("Process: ${app.processText}")
        appendLine("Compatibility: ${app.compatText}")
        appendLine("Account Policy: ${app.isolationPolicyText}")
        appendLine("Receipt: ${app.receiptText}")
        if (app.hookHealth.isNotEmpty()) {
            appendLine("Hook Health:")
            for (record in app.hookHealth) {
                val suffix = if (record.reason.isNotBlank()) " - ${record.reason}" else ""
                appendLine("  - [${record.status.wireValue}] ${record.target}$suffix")
            }
        }
        if (app.errorReasons.isNotEmpty()) {
            appendLine("Issues:")
            for (reason in app.errorReasons) {
                appendLine("  - $reason")
            }
        }
    }.trimEnd()

    fun buildSingleAppReport(env: EnvironmentInfo, app: AppDiagnosticInfo): String {
        val raw = buildString {
            appendLine(buildEnvironmentHeader(env))
            appendLine()
            append(buildAppSection(app))
        }
        return DiagnosticSanitizer.sanitizeReport(raw)
    }

    fun buildMultiAppReport(env: EnvironmentInfo, apps: List<AppDiagnosticInfo>): String {
        val raw = buildString {
            appendLine(buildEnvironmentHeader(env))
            appendLine()
            if (apps.isEmpty()) {
                append("Installed Office Targets: none")
            } else {
                appendLine("Installed Office Targets: ${apps.size}")
                for (app in apps) {
                    appendLine()
                    appendLine(buildAppSection(app))
                }
            }
        }.trimEnd()
        return DiagnosticSanitizer.sanitizeReport(raw)
    }
}
