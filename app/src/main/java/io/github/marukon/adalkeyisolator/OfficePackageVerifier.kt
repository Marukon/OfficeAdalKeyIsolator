package io.github.marukon.adalkeyisolator

import android.content.pm.PackageManager

object OfficePackageVerifier {

    /**
     * Official Microsoft Office Android signing certificate SHA-256 digests
     * published in Microsoft's Digital Asset Links (.well-known/assetlinks.json)
     * for com.microsoft.office.{word,excel,powerpoint,onenote,officehubrow}.
     */
    val ALLOWED_SIGNING_CERT_SHA256_HEX: List<String> = listOf(
        "B9:25:13:6F:3E:A7:C0:A1:95:16:90:A1:AB:31:39:10:DA:81:F4:09:94:A8:53:42:EC:62:28:88:F1:28:70:51",
        "1F:B4:DE:76:0F:40:F3:0E:66:D3:08:51:8A:1B:D9:D1:4E:F1:41:1B:FF:A9:D6:76:28:76:B6:02:66:1D:54:ED",
    )

    private val allowedDigests: List<ByteArray> = ALLOWED_SIGNING_CERT_SHA256_HEX.map(::decodeSha256Hex)

    fun isVerifiedOfficePackage(pm: PackageManager, pkg: String): Boolean {
        return isVerifiedOfficePackage(pkg) { targetPkg, digest ->
            runCatching {
                pm.hasSigningCertificate(targetPkg, digest, PackageManager.CERT_INPUT_SHA256)
            }.getOrDefault(false)
        }
    }

    internal fun isVerifiedOfficePackage(
        pkg: String,
        hasSigningCertificate: (String, ByteArray) -> Boolean,
    ): Boolean {
        if (pkg !in StatusProvider.TARGET_PACKAGE_SET) return false
        return allowedDigests.any { digest ->
            runCatching { hasSigningCertificate(pkg, digest.copyOf()) }.getOrDefault(false)
        }
    }

    internal fun decodeSha256Hex(hex: String): ByteArray {
        val normalized = hex.replace(":", "").replace(" ", "").trim()
        require(normalized.length == 64) {
            "SHA-256 hex digest must be 64 hex characters, got ${normalized.length}"
        }
        return ByteArray(32) { i ->
            val hi = Character.digit(normalized[i * 2], 16)
            val lo = Character.digit(normalized[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character in SHA-256 digest" }
            ((hi shl 4) or lo).toByte()
        }
    }
}
