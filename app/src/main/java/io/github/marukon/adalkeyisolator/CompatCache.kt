package io.github.marukon.adalkeyisolator

data class PackageFingerprint(
    val uid: Int,
    val longVersionCode: Long,
    val lastUpdateTime: Long,
)

data class InstalledPackageMeta(
    val fingerprint: PackageFingerprint?,
    val uid: Int,
    val versionName: String,
)

data class InspectionOutcome<T>(
    val result: T,
    val cacheable: Boolean,
)

data class ResolveResult<T>(
    val value: T,
    val fromCache: Boolean,
)

class CompatCache<T> {

    private data class Entry<T>(
        val fingerprint: PackageFingerprint,
        val value: T,
    )

    private val lock = Any()
    private val entries = HashMap<String, Entry<T>>()

    fun get(pkg: String, fingerprint: PackageFingerprint): T? = synchronized(lock) {
        val entry = entries[pkg]
        if (entry != null && entry.fingerprint == fingerprint) {
            entry.value
        } else {
            null
        }
    }

    fun put(pkg: String, fingerprint: PackageFingerprint, value: T) {
        synchronized(lock) {
            entries[pkg] = Entry(fingerprint, value)
        }
    }

    fun remove(pkg: String) {
        synchronized(lock) {
            entries.remove(pkg)
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    fun size(): Int = synchronized(lock) { entries.size }

    fun resolve(
        pkg: String,
        meta: InstalledPackageMeta?,
        retryIncomplete: Boolean = false,
        isIncomplete: (T) -> Boolean = { false },
        notInstalledResult: () -> T,
        inspect: (InstalledPackageMeta) -> InspectionOutcome<T>,
    ): ResolveResult<T> {
        if (meta == null) {
            remove(pkg)
            return ResolveResult(value = notInstalledResult(), fromCache = false)
        }

        val fingerprint = meta.fingerprint
        if (fingerprint != null) {
            val cached = get(pkg, fingerprint)
            if (cached != null && (!retryIncomplete || !isIncomplete(cached))) {
                return ResolveResult(value = cached, fromCache = true)
            }
        }

        val outcome = inspect(meta)
        if (outcome.cacheable && fingerprint != null) {
            put(pkg, fingerprint, outcome.result)
        } else {
            remove(pkg)
        }
        return ResolveResult(value = outcome.result, fromCache = false)
    }
}
