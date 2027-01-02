package io.github.marukon.adalkeyisolator

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticReportBuilderTest {

    private val sampleEnv = EnvironmentInfo(
        manufacturer = "Google",
        model = "Pixel 9",
        androidRelease = "15",
        sdkInt = 35,
        moduleVersionName = "1.4.3",
        moduleVersionCode = 9,
        lsposedConnected = true,
        lsposedApiVersion = 102,
        scopeState = "2/2 enabled",
        isolationPolicy = "isolated=[com.microsoft.office.officehubrow] (1/2)",
        generatedAt = "2027-01-01 23:30:00",
    )

    private val wordApp = AppDiagnosticInfo(
        label = "Microsoft Word",
        packageName = "com.microsoft.office.word",
        versionName = "16.0.18025.20000",
        signatureVerified = true,
        scopeText = "已勾选",
        processText = "运行中 [1234 (ACTIVE)]",
        compatText = "4/4 · R8/混淆版",
        isolationPolicyText = "共享账户（防串号）",
        receiptText = "实测正常",
        hookHealth = listOf(
            HookHealthRecord(HookHealthTracker.TARGET_KEYSTORE, HookStatus.OK, "12 methods"),
            HookHealthRecord(HookHealthTracker.TARGET_MSAL_FACTORY, HookStatus.FALLBACK, "ClassNotFoundException (fallback active)"),
            HookHealthRecord(HookHealthTracker.TARGET_MSAL_KEYSTORE_PROVIDER, HookStatus.OK, "1 hooks"),
        ),
        errorReasons = emptyList(),
    )

    private val copilotApp = AppDiagnosticInfo(
        label = "Microsoft 365 (Copilot)",
        packageName = "com.microsoft.office.officehubrow",
        versionName = "16.0.18025.20000",
        signatureVerified = true,
        scopeText = "已勾选",
        processText = "运行中 [5678 (ACTIVE)]",
        compatText = "4/4 · 标准版",
        isolationPolicyText = "独立账户",
        receiptText = "Hook 报错",
        hookHealth = listOf(
            HookHealthRecord(
                HookHealthTracker.TARGET_SHARED_PREF_SERVICE,
                HookStatus.FAILED,
                "NoSuchMethodException: onBind for jane.doe@contoso.com Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NSJ9.signature123456"
            ),
        ),
        errorReasons = listOf(
            "Hook 报错: failed at /data/user/0/com.microsoft.office.officehubrow/files/secret for jane.doe@contoso.com"
        ),
    )

    @Test
    fun multiAppReportContainsEnvironmentMetadataAllTargetsAndSanitizesSensitiveData() {
        val report = DiagnosticReportBuilder.buildMultiAppReport(sampleEnv, listOf(wordApp, copilotApp))

        assertTrue(report.contains("Device: Google Pixel 9"))
        assertTrue(report.contains("Android: 15 (SDK 35)"))
        assertTrue(report.contains("Module: v1.4.3 (9)"))
        assertTrue(report.contains("LSPosed: Connected (API 102)"))
        assertTrue(report.contains("Scope: 2/2 enabled"))
        assertTrue(report.contains("Isolation Policy: isolated=[com.microsoft.office.officehubrow] (1/2)"))
        assertTrue(report.contains("Installed Office Targets: 2"))
        assertTrue(report.contains("=== Microsoft Word ==="))
        assertTrue(report.contains("=== Microsoft 365 (Copilot) ==="))
        assertTrue(report.contains("[FALLBACK] Factory.create"))
        assertTrue(report.contains("[FAILED] SharedPrefService.onBind"))

        // Verify sanitization
        assertFalse(report.contains("jane.doe@contoso.com"))
        assertFalse(report.contains("eyJhbGciOi"))
        assertFalse(report.contains("/data/user/0/"))
        assertTrue(report.contains("<redacted-email>"))
        assertTrue(report.contains("Bearer <redacted-token>"))
        assertTrue(report.contains("<redacted-path>"))
    }

    @Test
    fun singleAppReportIncludesSameEnvironmentHeader() {
        val header = DiagnosticReportBuilder.buildEnvironmentHeader(sampleEnv)
        val singleReport = DiagnosticReportBuilder.buildSingleAppReport(sampleEnv, wordApp)

        assertTrue(singleReport.startsWith(header))
        assertTrue(singleReport.contains("=== Microsoft Word ==="))
        assertFalse(singleReport.contains("=== Microsoft 365 (Copilot) ==="))
    }
}
