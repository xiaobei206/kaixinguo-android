package com.kadaliao.kaixinguo.model

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.coroutines.cancellation.CancellationException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedTest {
    @Test
    fun cancelledInitialRefreshRestoresRetryableEmptyState() = runBlocking {
        val feed = Feed(
            scope = CoroutineScope(coroutineContext + Job()),
            fetch = { _: String ->
                throw CancellationException("test cancels first refresh")
            },
        )

        try {
            feed.refresh(merging = false)
        } catch (_: CancellationException) {
            // Expected: an initial refresh must not leave started=true with no cards.
        }

        assertFalse(feed.loading)
        assertFalse(feed.started)
        assertTrue(feed.cards.isEmpty())
        assertTrue(feed.wantsMore)
    }
}
