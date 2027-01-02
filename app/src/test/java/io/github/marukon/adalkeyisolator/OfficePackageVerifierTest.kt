package io.github.marukon.adalkeyisolator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficePackageVerifierTest {

    @Test
    fun allowedMicrosoftDigestsMatchAllTargetPackages() {
        val allowedBytes = OfficePackageVerifier.ALLOWED_SIGNING_CERT_SHA256_HEX.map {
            OfficePackageVerifier.decodeSha256Hex(it)
        }
        assertTrue(allowedBytes.size >= 2)

        for (pkg in StatusProvider.TARGET_PACKAGE_SET) {
            for (expectedDigest in allowedBytes) {
                val verified = OfficePackageVerifier.isVerifiedOfficePackage(pkg) { targetPkg, candidateDigest ->
                    targetPkg == pkg && candidateDigest.contentEquals(expectedDigest)
                }
                assertTrue("Expected $pkg to verify against allowed Microsoft digest", verified)
            }
        }
    }

    @Test
    fun mismatchedDigestIsRejected() {
        val attackerDigest = OfficePackageVerifier.decodeSha256Hex(
            "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99"
        )
        val verified = OfficePackageVerifier.isVerifiedOfficePackage("com.microsoft.office.word") { _, candidate ->
            candidate.contentEquals(attackerDigest)
        }
        assertFalse(verified)
    }

    @Test
    fun nonTargetPackageIsRejectedEvenWithAllowedDigest() {
        val verified = OfficePackageVerifier.isVerifiedOfficePackage("com.example.attacker") { _, _ -> true }
        assertFalse(verified)
    }

    @Test
    fun missingPackageOrExceptionFailsClosed() {
        val missing = OfficePackageVerifier.isVerifiedOfficePackage("com.microsoft.office.excel") { _, _ -> false }
        assertFalse(missing)

        val throwing = OfficePackageVerifier.isVerifiedOfficePackage("com.microsoft.office.excel") { _, _ ->
            throw SecurityException("Package query denied")
        }
        assertFalse(throwing)
    }

    @Test
    fun decodeSha256HexParsesValidDigests() {
        val bytes = OfficePackageVerifier.decodeSha256Hex(
            "B9:25:13:6F:3E:A7:C0:A1:95:16:90:A1:AB:31:39:10:DA:81:F4:09:94:A8:53:42:EC:62:28:88:F1:28:70:51"
        )
        assertEquals(32, bytes.size)
        assertEquals(0xB9.toByte(), bytes[0])
        assertEquals(0x51.toByte(), bytes[31])
    }

    @Test(expected = IllegalArgumentException::class)
    fun decodeSha256HexRejectsWrongLength() {
        OfficePackageVerifier.decodeSha256Hex("ABCD")
    }

    @Test(expected = IllegalArgumentException::class)
    fun decodeSha256HexRejectsInvalidHexChar() {
        OfficePackageVerifier.decodeSha256Hex("Z".repeat(64))
    }
}
