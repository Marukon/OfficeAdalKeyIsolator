package io.github.marukon.adalkeyisolator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HookHealthTest {

    @Test
    fun r8MinifiedMissingFactoryBecomesFallbackWhenOtherMsalHooksSucceed() {
        val tracker = HookHealthTracker()
        val reportedFailures = mutableListOf<String>()

        tracker.recordMsalOutcomes(
            outcomes = mapOf(
                HookHealthTracker.TARGET_MSAL_FACTORY to MsalHookOutcome.ClassMissing(
                    ClassNotFoundException("KeyStoreBackedSecretKeyProviderFactory")
                ),
                HookHealthTracker.TARGET_MSAL_KEYSTORE_PROVIDER to MsalHookOutcome.Succeeded("1 hooks"),
                HookHealthTracker.TARGET_MSAL_WRAPPED_PROVIDER to MsalHookOutcome.Succeeded("1 hooks"),
            ),
            anyMsalHookActive = true,
            onFailure = { target, _, _ -> reportedFailures.add(target) }
        )

        val byTarget = tracker.snapshot().associateBy { it.target }
        assertEquals(HookStatus.FALLBACK, byTarget[HookHealthTracker.TARGET_MSAL_FACTORY]?.status)
        assertEquals(HookStatus.OK, byTarget[HookHealthTracker.TARGET_MSAL_KEYSTORE_PROVIDER]?.status)
        assertEquals(HookStatus.OK, byTarget[HookHealthTracker.TARGET_MSAL_WRAPPED_PROVIDER]?.status)
        assertTrue(reportedFailures.isEmpty())
    }

    @Test
    fun noSuchMethodExceptionInMsalFactoryIsClassifiedAsFailedEvenWhenOtherProvidersSucceed() {
        val tracker = HookHealthTracker()
        val reportedFailures = mutableListOf<String>()

        tracker.recordMsalOutcomes(
            outcomes = mapOf(
                HookHealthTracker.TARGET_MSAL_FACTORY to MsalHookOutcome.Failed(
                    NoSuchMethodException("create(String, String, Context)")
                ),
                HookHealthTracker.TARGET_MSAL_KEYSTORE_PROVIDER to MsalHookOutcome.Succeeded("2 hooks"),
                HookHealthTracker.TARGET_MSAL_WRAPPED_PROVIDER to MsalHookOutcome.Succeeded("1 hooks"),
            ),
            anyMsalHookActive = true,
            onFailure = { target, _, _ -> reportedFailures.add(target) }
        )

        val byTarget = tracker.snapshot().associateBy { it.target }
        val factory = byTarget[HookHealthTracker.TARGET_MSAL_FACTORY]!!
        assertEquals(HookStatus.FAILED, factory.status)
        assertTrue(factory.reason.startsWith("NoSuchMethodException"))
        assertEquals(listOf(HookHealthTracker.TARGET_MSAL_FACTORY), reportedFailures)
    }

    @Test
    fun allMissingMsalClassesAreClassifiedAsFailed() {
        val tracker = HookHealthTracker()

        tracker.recordMsalOutcomes(
            outcomes = mapOf(
                HookHealthTracker.TARGET_MSAL_FACTORY to MsalHookOutcome.ClassMissing(ClassNotFoundException("Factory")),
                HookHealthTracker.TARGET_MSAL_KEYSTORE_PROVIDER to MsalHookOutcome.ClassMissing(ClassNotFoundException("Provider")),
                HookHealthTracker.TARGET_MSAL_WRAPPED_PROVIDER to MsalHookOutcome.ClassMissing(ClassNotFoundException("Wrapped")),
            ),
            anyMsalHookActive = false
        )

        val records = tracker.snapshot()
        assertEquals(3, records.size)
        assertTrue(records.all { it.status == HookStatus.FAILED })
    }

    @Test
    fun okStatusIsNeverDowngradedBySubsequentClassLoaderFailure() {
        val tracker = HookHealthTracker()
        tracker.record(HookHealthTracker.TARGET_SHARED_PREF_SERVICE, HookStatus.OK, "1 method")
        tracker.record(HookHealthTracker.TARGET_SHARED_PREF_SERVICE, HookStatus.FAILED, "ClassNotFoundException")

        val record = tracker.snapshot().single()
        assertEquals(HookStatus.OK, record.status)
        assertEquals("1 method", record.reason)
    }

    @Test
    fun codecRoundTripAndEmptyLegacySupportAndLengthBound() {
        assertTrue(HookHealthCodec.decode(null).isEmpty())
        assertTrue(HookHealthCodec.decode("").isEmpty())

        val input = listOf(
            HookHealthRecord(HookHealthTracker.TARGET_KEYSTORE, HookStatus.OK, "12 methods"),
            HookHealthRecord(HookHealthTracker.TARGET_MSAL_FACTORY, HookStatus.FALLBACK, "ClassNotFoundException (fallback active)"),
            HookHealthRecord(HookHealthTracker.TARGET_SHARED_PREF_SERVICE, HookStatus.FAILED, "NoSuchMethodException: onBind"),
        )
        val encoded = HookHealthCodec.encode(input)
        val decoded = HookHealthCodec.decode(encoded)
        assertEquals(input, decoded)

        val hugeList = (1..200).map { i ->
            HookHealthRecord("HookTarget_$i", HookStatus.FAILED, "NoSuchMethodException: " + "a".repeat(100))
        }
        val bounded = HookHealthCodec.encode(hugeList)
        assertTrue(bounded.length <= HookHealthCodec.MAX_SERIALIZED_LENGTH)
        assertTrue(HookHealthCodec.decode(bounded).isNotEmpty())
    }
}
