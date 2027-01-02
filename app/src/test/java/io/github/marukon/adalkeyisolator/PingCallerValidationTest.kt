package io.github.marukon.adalkeyisolator

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PingCallerValidationTest {

    private val expectedPkg = "io.github.marukon.adalkeyisolator"

    @Test
    fun acceptsExpectedPackageOnApi34Plus() {
        assertTrue(
            IsolationConfig.isAuthorizedPingCaller(
                expectedPackage = expectedPkg,
                tokenCreatorPackage = expectedPkg,
                sentFromPackage = expectedPkg,
                requireSentFromPackage = true
            )
        )
    }

    @Test
    fun acceptsExpectedTokenWhenSentFromPackageUnavailableOnApi33() {
        assertTrue(
            IsolationConfig.isAuthorizedPingCaller(
                expectedPackage = expectedPkg,
                tokenCreatorPackage = expectedPkg,
                sentFromPackage = null,
                requireSentFromPackage = false
            )
        )
    }

    @Test
    fun rejectsMissingTokenOnApi34Plus() {
        assertFalse(
            IsolationConfig.isAuthorizedPingCaller(
                expectedPackage = expectedPkg,
                tokenCreatorPackage = null,
                sentFromPackage = expectedPkg,
                requireSentFromPackage = true
            )
        )
    }

    @Test
    fun rejectsMissingTokenOnApi33() {
        assertFalse(
            IsolationConfig.isAuthorizedPingCaller(
                expectedPackage = expectedPkg,
                tokenCreatorPackage = null,
                sentFromPackage = null,
                requireSentFromPackage = false
            )
        )
    }

    @Test
    fun rejectsWrongTokenPackage() {
        assertFalse(
            IsolationConfig.isAuthorizedPingCaller(
                expectedPackage = expectedPkg,
                tokenCreatorPackage = "com.example.attacker",
                sentFromPackage = expectedPkg,
                requireSentFromPackage = true
            )
        )
        assertFalse(
            IsolationConfig.isAuthorizedPingCaller(
                expectedPackage = expectedPkg,
                tokenCreatorPackage = "com.example.attacker",
                sentFromPackage = null,
                requireSentFromPackage = false
            )
        )
    }

    @Test
    fun rejectsNullOrWrongSentFromPackageOnApi34Plus() {
        assertFalse(
            IsolationConfig.isAuthorizedPingCaller(
                expectedPackage = expectedPkg,
                tokenCreatorPackage = expectedPkg,
                sentFromPackage = null,
                requireSentFromPackage = true
            )
        )
        assertFalse(
            IsolationConfig.isAuthorizedPingCaller(
                expectedPackage = expectedPkg,
                tokenCreatorPackage = expectedPkg,
                sentFromPackage = "com.example.attacker",
                requireSentFromPackage = true
            )
        )
    }

    @Test
    fun rejectsWrongSentFromPackageEvenWhenNotRequired() {
        assertFalse(
            IsolationConfig.isAuthorizedPingCaller(
                expectedPackage = expectedPkg,
                tokenCreatorPackage = expectedPkg,
                sentFromPackage = "com.example.attacker",
                requireSentFromPackage = false
            )
        )
    }

    @Test
    fun rejectsBlankExpectedPackage() {
        assertFalse(
            IsolationConfig.isAuthorizedPingCaller(
                expectedPackage = "",
                tokenCreatorPackage = "",
                sentFromPackage = "",
                requireSentFromPackage = true
            )
        )
    }
}
