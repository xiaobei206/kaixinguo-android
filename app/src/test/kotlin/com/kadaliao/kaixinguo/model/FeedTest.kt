package com.kadaliao.kaixinguo.model

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedTest {
    @Test
    fun cancelledInitialRefreshRestoresRetryableEmptyState() = runBlocking {
        val feed = Feed(
            scope = this,
            fetch = { _: String -> awaitCancellation() },
        )
        val refresh = launch { feed.refresh(merging = false) }
        yield()

        assertTrue(feed.started)
        assertTrue(feed.loading)

        refresh.cancelAndJoin()

        assertFalse(feed.loading)
        assertFalse(feed.started)
        assertTrue(feed.cards.isEmpty())
        assertTrue(feed.wantsMore)
    }
    @Test
    fun cancelledInitialLoadMoreRestoresRetryableEmptyState() = runBlocking {
        val job = SupervisorJob()
        val childScope = CoroutineScope(coroutineContext + job)
        val feed = Feed(
            scope = childScope,
            fetch = { _: String -> awaitCancellation() },
        )
        feed.loadMore()
        yield()
        assertTrue(feed.started)
        assertTrue(feed.loading)

        job.cancelAndJoin()

        assertFalse(feed.loading)
        assertFalse(feed.started)
        assertTrue(feed.wantsMore)
    }

}
