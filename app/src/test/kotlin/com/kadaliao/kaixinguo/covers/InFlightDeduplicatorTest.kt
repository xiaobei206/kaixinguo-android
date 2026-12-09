package com.kadaliao.kaixinguo.covers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InFlightDeduplicatorTest {
    @Test
    fun cancelledWaiterDoesNotLeakSharedLoadAndFailureCanBeRetried() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dedup = InFlightDeduplicator<String, String>(backgroundScope, dispatcher)
        val cache = HashMap<String, String>()
        var attempts = 0
        val gate = CompletableDeferred<String?>()

        val caller = launch(dispatcher) {
            dedup.getOrLoad(
                key = "k1",
                readCache = { cache["k1"] },
                writeCache = { cache["k1"] = it },
                load = {
                    attempts++
                    gate.await()
                },
            )
        }
        runCurrent()
        assertEquals(1, dedup.inFlightCount)
        caller.cancel()
        runCurrent()
        assertEquals(1, dedup.inFlightCount)
        gate.complete(null)
        runCurrent()
        assertEquals(0, dedup.inFlightCount)
        assertNull(cache["k1"])

        val retry = dedup.getOrLoad(
            key = "k1",
            readCache = { cache["k1"] },
            writeCache = { cache["k1"] = it },
            load = {
                attempts++
                "loaded-bitmap"
            },
        )
        assertEquals("loaded-bitmap", retry)
        assertEquals("loaded-bitmap", cache["k1"])
        assertEquals(0, dedup.inFlightCount)
        assertEquals(2, attempts)
    }
}
