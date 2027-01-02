package io.github.marukon.adalkeyisolator

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusProviderTest {

    private val myUid = 10100
    private val officeUid = 10250
    private val attackerUid = 10300

    @Test
    fun verifiedOfficeCallerIsAuthorized() {
        val allowed = StatusProvider.isAuthorizedReportCaller(
            method = StatusProvider.METHOD_REPORT,
            arg = "com.microsoft.office.word",
            hasExtras = true,
            callingUid = officeUid,
            myUid = myUid,
            packagesForUid = { uid ->
                if (uid == officeUid) arrayOf("com.microsoft.office.word", "com.microsoft.office.excel") else null
            },
            isVerifiedPackage = { pkg -> pkg == "com.microsoft.office.word" },
        )
        assertTrue(allowed)
    }

    @Test
    fun unverifiedCallerSquattingOfficePackageNameIsRejected() {
        val allowed = StatusProvider.isAuthorizedReportCaller(
            method = StatusProvider.METHOD_REPORT,
            arg = "com.microsoft.office.onenote",
            hasExtras = true,
            callingUid = attackerUid,
            myUid = myUid,
            packagesForUid = { uid ->
                if (uid == attackerUid) arrayOf("com.microsoft.office.onenote") else null
            },
            isVerifiedPackage = { false },
        )
        assertFalse(allowed)
    }

    @Test
    fun callerSpoofingAnotherPackageNameIsRejected() {
        val allowed = StatusProvider.isAuthorizedReportCaller(
            method = StatusProvider.METHOD_REPORT,
            arg = "com.microsoft.office.word",
            hasExtras = true,
            callingUid = attackerUid,
            myUid = myUid,
            packagesForUid = { arrayOf("com.example.other") },
            isVerifiedPackage = { true },
        )
        assertFalse(allowed)
    }

    @Test
    fun unknownUidWithNullPackagesIsRejected() {
        val allowed = StatusProvider.isAuthorizedReportCaller(
            method = StatusProvider.METHOD_REPORT,
            arg = "com.microsoft.office.word",
            hasExtras = true,
            callingUid = attackerUid,
            myUid = myUid,
            packagesForUid = { null },
            isVerifiedPackage = { true },
        )
        assertFalse(allowed)
    }

    @Test
    fun nonTargetPackageIsRejectedEvenForSelfUid() {
        val allowed = StatusProvider.isAuthorizedReportCaller(
            method = StatusProvider.METHOD_REPORT,
            arg = "com.example.evil",
            hasExtras = true,
            callingUid = myUid,
            myUid = myUid,
            packagesForUid = { arrayOf("com.example.evil") },
            isVerifiedPackage = { true },
        )
        assertFalse(allowed)
    }

    @Test
    fun selfUidCallForTargetPackageIsAuthorized() {
        val allowed = StatusProvider.isAuthorizedReportCaller(
            method = StatusProvider.METHOD_REPORT,
            arg = "com.microsoft.office.powerpoint",
            hasExtras = true,
            callingUid = myUid,
            myUid = myUid,
            packagesForUid = { null },
            isVerifiedPackage = { false },
        )
        assertTrue(allowed)
    }

    @Test
    fun invalidMethodArgOrMissingExtrasAreRejected() {
        assertFalse(
            StatusProvider.isAuthorizedReportCaller(
                method = "wrong_method",
                arg = "com.microsoft.office.word",
                hasExtras = true,
                callingUid = officeUid,
                myUid = myUid,
                packagesForUid = { arrayOf("com.microsoft.office.word") },
                isVerifiedPackage = { true },
            )
        )
        assertFalse(
            StatusProvider.isAuthorizedReportCaller(
                method = StatusProvider.METHOD_REPORT,
                arg = "",
                hasExtras = true,
                callingUid = officeUid,
                myUid = myUid,
                packagesForUid = { arrayOf("com.microsoft.office.word") },
                isVerifiedPackage = { true },
            )
        )
        assertFalse(
            StatusProvider.isAuthorizedReportCaller(
                method = StatusProvider.METHOD_REPORT,
                arg = "com.microsoft.office.word",
                hasExtras = false,
                callingUid = officeUid,
                myUid = myUid,
                packagesForUid = { arrayOf("com.microsoft.office.word") },
                isVerifiedPackage = { true },
            )
        )
    }
}
