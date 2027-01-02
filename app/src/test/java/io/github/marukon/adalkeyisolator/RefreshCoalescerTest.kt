package io.github.marukon.adalkeyisolator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RefreshCoalescerTest {

    @Test
    fun overlappingRequestsCoalesceIntoSingleFollowUpWithMergedFlags() {
        val dispatched = mutableListOf<Pair<RefreshRequest, () -> Unit>>()
        val coalescer = RefreshCoalescer { req, onComplete ->
            dispatched.add(req to onComplete)
        }

        // First request starts immediately
        coalescer.request(RefreshRequest(pingRunning = false, retryIncomplete = false))
        assertEquals(1, dispatched.size)
        assertTrue(coalescer.isInFlight())

        // Five overlapping requests while first is in flight
        coalescer.request(RefreshRequest(pingRunning = true, retryIncomplete = false))
        coalescer.request(RefreshRequest(pingRunning = false, retryIncomplete = false))
        coalescer.request(RefreshRequest(pingRunning = false, retryIncomplete = true))
        coalescer.request(RefreshRequest(pingRunning = true, retryIncomplete = false))
        coalescer.request(RefreshRequest(pingRunning = false, retryIncomplete = false))

        // Still only 1 dispatched so far
        assertEquals(1, dispatched.size)

        // Complete first run -> triggers exactly one coalesced follow-up with merged flags
        dispatched[0].second.invoke()
        assertEquals(2, dispatched.size)
        assertEquals(RefreshRequest(pingRunning = true, retryIncomplete = true), dispatched[1].first)

        // Complete second run -> idle
        dispatched[1].second.invoke()
        assertEquals(2, dispatched.size)
        assertFalse(coalescer.isInFlight())
    }

    @Test
    fun cancelDropsPendingFollowUpAndIgnoresSubsequentRequests() {
        val dispatched = mutableListOf<Pair<RefreshRequest, () -> Unit>>()
        val coalescer = RefreshCoalescer { req, onComplete ->
            dispatched.add(req to onComplete)
        }

        coalescer.request(RefreshRequest(pingRunning = true))
        coalescer.request(RefreshRequest(pingRunning = true))
        assertEquals(1, dispatched.size)

        coalescer.cancel()
        assertFalse(coalescer.isInFlight())

        // Completing the already-started run must not dispatch pending follow-up
        dispatched[0].second.invoke()
        assertEquals(1, dispatched.size)

        // Requests after cancel are ignored
        coalescer.request(RefreshRequest(pingRunning = true))
        assertEquals(1, dispatched.size)
    }

    @Test
    fun coldStartOnCreateAndOnServiceBindLoadsEachApkAtMostOnceAndResumeLoadsZero() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val cache = CompatCache<Int>()
            val packages = listOf(
                "com.microsoft.office.officehubrow",
                "com.microsoft.office.word",
                "com.microsoft.office.excel",
                "com.microsoft.office.powerpoint",
                "com.microsoft.office.onenote",
            )
            val metaByPkg = packages.mapIndexed { i, pkg ->
                pkg to InstalledPackageMeta(
                    fingerprint = PackageFingerprint(10000 + i, 1600L + i, 170000L + i),
                    uid = 10000 + i,
                    versionName = "16.0.$i",
                )
            }.toMap()

            val createPackageContextCalls = AtomicInteger(0)
            val getIconCalls = AtomicInteger(0)
            val pingCalls = AtomicInteger(0)
            val uiRenderCalls = AtomicInteger(0)
            val firstScanEntered = CountDownLatch(1)
            val allowFirstScanToFinish = CountDownLatch(1)
            val coldStartDone = CountDownLatch(2)
            val resumeDone = CountDownLatch(3)

            val coalescer = RefreshCoalescer { req, onComplete ->
                executor.execute {
                    try {
                        for (pkg in packages) {
                            cache.resolve(
                                pkg = pkg,
                                meta = metaByPkg[pkg],
                                retryIncomplete = req.retryIncomplete,
                                notInstalledResult = { 0 },
                                inspect = {
                                    firstScanEntered.countDown()
                                    allowFirstScanToFinish.await(5, TimeUnit.SECONDS)
                                    getIconCalls.incrementAndGet()
                                    createPackageContextCalls.incrementAndGet()
                                    InspectionOutcome(4, cacheable = true)
                                },
                            )
                        }
                        if (req.pingRunning) {
                            pingCalls.incrementAndGet()
                        }
                        uiRenderCalls.incrementAndGet()
                    } finally {
                        onComplete()
                        coldStartDone.countDown()
                        resumeDone.countDown()
                    }
                }
            }

            // Simulate cold start: onCreate + overlapping onServiceBind
            coalescer.request(RefreshRequest(pingRunning = true))
            assertTrue(firstScanEntered.await(5, TimeUnit.SECONDS))
            coalescer.request(RefreshRequest(pingRunning = true)) // onServiceBind while scan #1 is in flight
            allowFirstScanToFinish.countDown()

            assertTrue(coldStartDone.await(5, TimeUnit.SECONDS))
            assertEquals("Cold start should load each APK ClassLoader once", packages.size, createPackageContextCalls.get())
            assertEquals("Cold start should load each APK icon once", packages.size, getIconCalls.get())
            assertEquals(2, pingCalls.get())
            assertEquals(2, uiRenderCalls.get())

            // Simulate returning from system App Info (onResume) with unchanged APKs
            coalescer.request(RefreshRequest(pingRunning = true))
            assertTrue(resumeDone.await(5, TimeUnit.SECONDS))

            assertEquals("onResume must not invoke createPackageContext for unchanged APKs", packages.size, createPackageContextCalls.get())
            assertEquals("onResume must not invoke getApplicationIcon for unchanged APKs", packages.size, getIconCalls.get())
            assertEquals("onResume must still ping installed targets", 3, pingCalls.get())
            assertEquals("onResume must still update UI cards", 3, uiRenderCalls.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun benchmarkColdScanVsCachedResumeShowsLargeLatencyDrop() {
        val cache = CompatCache<Int>()
        val packages = listOf(
            "com.microsoft.office.officehubrow",
            "com.microsoft.office.word",
            "com.microsoft.office.excel",
            "com.microsoft.office.powerpoint",
            "com.microsoft.office.onenote",
        )
        val metaByPkg = packages.mapIndexed { i, pkg ->
            pkg to InstalledPackageMeta(
                fingerprint = PackageFingerprint(10000 + i, 1600L + i, 170000L + i),
                uid = 10000 + i,
                versionName = "16.0.$i",
            )
        }.toMap()

        // Simulate realistic multi-DEX ClassLoader + icon decode cost (12ms per Office APK)
        fun runRefresh(): Long {
            val startNs = System.nanoTime()
            for (pkg in packages) {
                cache.resolve(
                    pkg = pkg,
                    meta = metaByPkg[pkg],
                    notInstalledResult = { 0 },
                    inspect = {
                        Thread.sleep(12)
                        InspectionOutcome(4, cacheable = true)
                    },
                )
            }
            return (System.nanoTime() - startNs) / 1_000_000L
        }

        val coldRunMs = runRefresh()
        val cachedRunsMs = CopyOnWriteArrayList<Long>()
        repeat(5) {
            cachedRunsMs.add(runRefresh())
        }
        val avgCachedMs = cachedRunsMs.average()

        println(
            "CompatCache benchmark: coldRun=${coldRunMs}ms, " +
                "cachedRuns=${cachedRunsMs}ms, avgCached=${"%.2f".format(avgCachedMs)}ms"
        )

        assertTrue("Expected cold run >= 50ms, was ${coldRunMs}ms", coldRunMs >= 50L)
        assertTrue(
            "Expected cached resume (${avgCachedMs}ms) to be dramatically faster than cold run (${coldRunMs}ms)",
            avgCachedMs < coldRunMs / 10.0,
        )
    }
}
