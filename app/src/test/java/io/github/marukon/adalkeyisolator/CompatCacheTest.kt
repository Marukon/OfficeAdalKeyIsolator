package io.github.marukon.adalkeyisolator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class CompatCacheTest {

    private data class FakeResult(
        val installed: Boolean,
        val uid: Int = -1,
        val versionName: String = "",
        val iconToken: Any? = null,
        val matchedItems: Int = 0,
        val totalItems: Int = 4,
    )

    @Test
    fun cacheHitReusesResultAndSkipsIconAndClassLoaderInspection() {
        val cache = CompatCache<FakeResult>()
        val iconLoadCalls = AtomicInteger(0)
        val createPackageContextCalls = AtomicInteger(0)
        val iconObject = Any()

        val meta = InstalledPackageMeta(
            fingerprint = PackageFingerprint(uid = 10123, longVersionCode = 160017500L, lastUpdateTime = 1700000000000L),
            uid = 10123,
            versionName = "16.0.17531.20120",
        )

        val first = cache.resolve(
            pkg = "com.microsoft.office.word",
            meta = meta,
            notInstalledResult = { FakeResult(installed = false) },
            inspect = {
                iconLoadCalls.incrementAndGet()
                createPackageContextCalls.incrementAndGet()
                InspectionOutcome(
                    result = FakeResult(
                        installed = true,
                        uid = it.uid,
                        versionName = it.versionName,
                        iconToken = iconObject,
                        matchedItems = 4,
                    ),
                    cacheable = true,
                )
            },
        )

        val second = cache.resolve(
            pkg = "com.microsoft.office.word",
            meta = meta,
            notInstalledResult = { FakeResult(installed = false) },
            inspect = {
                iconLoadCalls.incrementAndGet()
                createPackageContextCalls.incrementAndGet()
                InspectionOutcome(
                    result = FakeResult(installed = true, matchedItems = 4),
                    cacheable = true,
                )
            },
        )

        assertFalse(first.fromCache)
        assertTrue(second.fromCache)
        assertSame(first.value, second.value)
        assertSame(iconObject, second.value.iconToken)
        assertEquals(1, iconLoadCalls.get())
        assertEquals(1, createPackageContextCalls.get())
    }

    @Test
    fun fingerprintChangesInvalidateOnlyChangedPackage() {
        val cache = CompatCache<FakeResult>()
        val wordPkg = "com.microsoft.office.word"
        val excelPkg = "com.microsoft.office.excel"
        val wordInspects = AtomicInteger(0)
        val excelInspects = AtomicInteger(0)

        fun metaFor(uid: Int, versionCode: Long, lastUpdateTime: Long, versionName: String) = InstalledPackageMeta(
            fingerprint = PackageFingerprint(uid, versionCode, lastUpdateTime),
            uid = uid,
            versionName = versionName,
        )

        val excelMeta = metaFor(10200, 100L, 1000L, "1.0")
        val wordInitial = metaFor(10100, 100L, 1000L, "1.0")

        fun resolvePkg(pkg: String, meta: InstalledPackageMeta, counter: AtomicInteger): ResolveResult<FakeResult> =
            cache.resolve(
                pkg = pkg,
                meta = meta,
                notInstalledResult = { FakeResult(installed = false) },
                inspect = {
                    counter.incrementAndGet()
                    InspectionOutcome(
                        result = FakeResult(installed = true, uid = it.uid, versionName = it.versionName, matchedItems = 4),
                        cacheable = true,
                    )
                },
            )

        // Initial cold scan
        resolvePkg(wordPkg, wordInitial, wordInspects)
        resolvePkg(excelPkg, excelMeta, excelInspects)
        assertEquals(1, wordInspects.get())
        assertEquals(1, excelInspects.get())

        // 1. longVersionCode change on Word only
        val wordNewVersion = resolvePkg(wordPkg, metaFor(10100, 101L, 1000L, "1.1"), wordInspects)
        val excelHit1 = resolvePkg(excelPkg, excelMeta, excelInspects)
        assertFalse(wordNewVersion.fromCache)
        assertEquals("1.1", wordNewVersion.value.versionName)
        assertTrue(excelHit1.fromCache)
        assertEquals(2, wordInspects.get())
        assertEquals(1, excelInspects.get())

        // 2. lastUpdateTime change on Word only
        val wordNewUpdateTime = resolvePkg(wordPkg, metaFor(10100, 101L, 2000L, "1.1"), wordInspects)
        val excelHit2 = resolvePkg(excelPkg, excelMeta, excelInspects)
        assertFalse(wordNewUpdateTime.fromCache)
        assertTrue(excelHit2.fromCache)
        assertEquals(3, wordInspects.get())
        assertEquals(1, excelInspects.get())

        // 3. uid change on Word only (reinstall)
        val wordNewUid = resolvePkg(wordPkg, metaFor(10101, 101L, 2000L, "1.1"), wordInspects)
        val excelHit3 = resolvePkg(excelPkg, excelMeta, excelInspects)
        assertFalse(wordNewUid.fromCache)
        assertEquals(10101, wordNewUid.value.uid)
        assertTrue(excelHit3.fromCache)
        assertEquals(4, wordInspects.get())
        assertEquals(1, excelInspects.get())
    }

    @Test
    fun uninstallEvictsEntryAndReinstallTriggersFreshInspection() {
        val cache = CompatCache<FakeResult>()
        val pkg = "com.microsoft.office.onenote"
        val inspectCalls = AtomicInteger(0)
        val meta = InstalledPackageMeta(
            fingerprint = PackageFingerprint(uid = 10300, longVersionCode = 500L, lastUpdateTime = 5000L),
            uid = 10300,
            versionName = "16.0.500",
        )

        // Installed
        val first = cache.resolve(
            pkg = pkg,
            meta = meta,
            notInstalledResult = { FakeResult(installed = false) },
            inspect = {
                inspectCalls.incrementAndGet()
                InspectionOutcome(FakeResult(installed = true, uid = it.uid, matchedItems = 4), cacheable = true)
            },
        )
        assertTrue(first.value.installed)
        assertEquals(1, cache.size())

        // Uninstalled
        val uninstalled = cache.resolve(
            pkg = pkg,
            meta = null,
            notInstalledResult = { FakeResult(installed = false) },
            inspect = {
                inspectCalls.incrementAndGet()
                InspectionOutcome(FakeResult(installed = true, matchedItems = 4), cacheable = true)
            },
        )
        assertFalse(uninstalled.value.installed)
        assertFalse(uninstalled.fromCache)
        assertEquals(0, cache.size())
        assertEquals(1, inspectCalls.get())

        // Reinstalled even with identical metadata must re-inspect because uninstall evicted cache
        val reinstalled = cache.resolve(
            pkg = pkg,
            meta = meta,
            notInstalledResult = { FakeResult(installed = false) },
            inspect = {
                inspectCalls.incrementAndGet()
                InspectionOutcome(FakeResult(installed = true, uid = it.uid, matchedItems = 4), cacheable = true)
            },
        )
        assertTrue(reinstalled.value.installed)
        assertFalse(reinstalled.fromCache)
        assertEquals(2, inspectCalls.get())
    }

    @Test
    fun transientCreatePackageContextFailureIsNotCachedAndRetriesNextRefresh() {
        val cache = CompatCache<FakeResult>()
        val pkg = "com.microsoft.office.powerpoint"
        val inspectCalls = AtomicInteger(0)
        val meta = InstalledPackageMeta(
            fingerprint = PackageFingerprint(uid = 10400, longVersionCode = 900L, lastUpdateTime = 9000L),
            uid = 10400,
            versionName = "16.0.900",
        )

        // First call simulates null ClassLoader (cacheable = false)
        val failed = cache.resolve(
            pkg = pkg,
            meta = meta,
            notInstalledResult = { FakeResult(installed = false) },
            inspect = {
                inspectCalls.incrementAndGet()
                InspectionOutcome(
                    result = FakeResult(installed = true, uid = it.uid, matchedItems = 0),
                    cacheable = false,
                )
            },
        )
        assertFalse(failed.fromCache)
        assertEquals(0, failed.value.matchedItems)
        assertEquals(0, cache.size())

        // Second call retries and succeeds
        val recovered = cache.resolve(
            pkg = pkg,
            meta = meta,
            notInstalledResult = { FakeResult(installed = false) },
            inspect = {
                inspectCalls.incrementAndGet()
                InspectionOutcome(
                    result = FakeResult(installed = true, uid = it.uid, matchedItems = 4),
                    cacheable = true,
                )
            },
        )
        assertFalse(recovered.fromCache)
        assertEquals(4, recovered.value.matchedItems)
        assertEquals(1, cache.size())

        // Third call hits cache
        val cached = cache.resolve(
            pkg = pkg,
            meta = meta,
            notInstalledResult = { FakeResult(installed = false) },
            inspect = {
                inspectCalls.incrementAndGet()
                InspectionOutcome(FakeResult(installed = true, matchedItems = 4), cacheable = true)
            },
        )
        assertTrue(cached.fromCache)
        assertEquals(2, inspectCalls.get())
    }

    @Test
    fun retryIncompleteReinspectsOnlyIncompleteEntriesWhileReusingCompleteEntries() {
        val cache = CompatCache<FakeResult>()
        val completePkg = "com.microsoft.office.word"
        val incompletePkg = "com.microsoft.office.excel"
        val completeInspects = AtomicInteger(0)
        val incompleteInspects = AtomicInteger(0)

        val completeMeta = InstalledPackageMeta(PackageFingerprint(101, 1L, 10L), 101, "1.0")
        val incompleteMeta = InstalledPackageMeta(PackageFingerprint(102, 1L, 10L), 102, "1.0")

        // Seed cache
        cache.resolve(
            pkg = completePkg,
            meta = completeMeta,
            isIncomplete = { it.matchedItems < it.totalItems },
            notInstalledResult = { FakeResult(false) },
            inspect = {
                completeInspects.incrementAndGet()
                InspectionOutcome(FakeResult(true, matchedItems = 4), cacheable = true)
            },
        )
        cache.resolve(
            pkg = incompletePkg,
            meta = incompleteMeta,
            isIncomplete = { it.matchedItems < it.totalItems },
            notInstalledResult = { FakeResult(false) },
            inspect = {
                incompleteInspects.incrementAndGet()
                InspectionOutcome(FakeResult(true, matchedItems = 2), cacheable = true)
            },
        )

        // Normal resume (retryIncomplete = false) reuses both
        assertTrue(
            cache.resolve(
                pkg = completePkg,
                meta = completeMeta,
                retryIncomplete = false,
                isIncomplete = { it.matchedItems < it.totalItems },
                notInstalledResult = { FakeResult(false) },
                inspect = {
                    completeInspects.incrementAndGet()
                    InspectionOutcome(FakeResult(true, matchedItems = 4), cacheable = true)
                },
            ).fromCache
        )
        assertTrue(
            cache.resolve(
                pkg = incompletePkg,
                meta = incompleteMeta,
                retryIncomplete = false,
                isIncomplete = { it.matchedItems < it.totalItems },
                notInstalledResult = { FakeResult(false) },
                inspect = {
                    incompleteInspects.incrementAndGet()
                    InspectionOutcome(FakeResult(true, matchedItems = 2), cacheable = true)
                },
            ).fromCache
        )

        // Manual refresh (retryIncomplete = true) reuses complete, re-inspects incomplete
        val completeAfterManual = cache.resolve(
            pkg = completePkg,
            meta = completeMeta,
            retryIncomplete = true,
            isIncomplete = { it.matchedItems < it.totalItems },
            notInstalledResult = { FakeResult(false) },
            inspect = {
                completeInspects.incrementAndGet()
                InspectionOutcome(FakeResult(true, matchedItems = 4), cacheable = true)
            },
        )
        val incompleteAfterManual = cache.resolve(
            pkg = incompletePkg,
            meta = incompleteMeta,
            retryIncomplete = true,
            isIncomplete = { it.matchedItems < it.totalItems },
            notInstalledResult = { FakeResult(false) },
            inspect = {
                incompleteInspects.incrementAndGet()
                InspectionOutcome(FakeResult(true, matchedItems = 4), cacheable = true)
            },
        )

        assertTrue(completeAfterManual.fromCache)
        assertFalse(incompleteAfterManual.fromCache)
        assertEquals(1, completeInspects.get())
        assertEquals(2, incompleteInspects.get())
    }

    @Test
    fun regressionUnchangedMetadataTriggersCreatePackageContextAtMostOnceAcrossConsecutiveRefreshes() {
        val cache = CompatCache<FakeResult>()
        val packages = listOf(
            "com.microsoft.office.officehubrow",
            "com.microsoft.office.word",
            "com.microsoft.office.excel",
            "com.microsoft.office.powerpoint",
            "com.microsoft.office.onenote",
        )
        val metadata = packages.mapIndexed { idx, pkg ->
            pkg to InstalledPackageMeta(
                fingerprint = PackageFingerprint(uid = 10500 + idx, longVersionCode = 16000L + idx, lastUpdateTime = 1700000L + idx),
                uid = 10500 + idx,
                versionName = "16.0.$idx",
            )
        }.toMap()

        val createPackageContextPerPkg = packages.associateWith { AtomicInteger(0) }
        val getIconPerPkg = packages.associateWith { AtomicInteger(0) }

        repeat(5) { refreshIndex ->
            for (pkg in packages) {
                val res = cache.resolve(
                    pkg = pkg,
                    meta = metadata[pkg],
                    notInstalledResult = { FakeResult(installed = false) },
                    inspect = {
                        getIconPerPkg.getValue(pkg).incrementAndGet()
                        createPackageContextPerPkg.getValue(pkg).incrementAndGet()
                        InspectionOutcome(FakeResult(installed = true, uid = it.uid, matchedItems = 4), cacheable = true)
                    },
                )
                assertEquals(refreshIndex > 0, res.fromCache)
            }
        }

        for (pkg in packages) {
            assertEquals("Expected createPackageContext once for $pkg", 1, createPackageContextPerPkg.getValue(pkg).get())
            assertEquals("Expected getApplicationIcon once for $pkg", 1, getIconPerPkg.getValue(pkg).get())
        }
    }
}
