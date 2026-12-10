package com.kadaliao.kaixinguo.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

class FollowUpsTest {
    @Test
    fun recognizesSeasonSuffixesWithoutConfusingDifferentShows() {
        assertEquals(3, followUpSeasonNumber("持械入宋：第三季"))
        assertEquals(4, followUpSeasonNumber("持械入宋 第 4 部"))
        assertEquals("持械入宋", followUpRootTitle("持械入宋：第三季"))
        assertTrue(followUpSameSeriesTitle("持械入宋：第一季", "持械入宋 第三季"))
        assertTrue(followUpSameSeriesTitle("浅浅归聿", "浅浅归聿第二季"))
        assertFalse(followUpSameSeriesTitle("浅浅归聿", "浅浅归来第二季"))
        assertEquals(null, followUpSeasonNumber("浅浅归聿"))
    }

    @Test
    fun followUpsAndDismissedNoticesSurviveReloadAndDeduplicate() {
        val folder = Files.createTempDirectory("kaixinguo-follow-ups").toFile()
        try {
            val store = FollowUps(folder)
            val followUp = FollowUp(
                seriesID = "root-id",
                title = "短剧名",
                cover = "https://example.invalid/cover.jpg",
                seasons = listOf(FollowUpSeason("root-id", "短剧名", 1, 12)),
                initialized = true,
                addedAt = Instant.parse("2026-12-10T00:00:00Z"),
            )
            assertTrue(store.add(followUp))
            assertTrue(store.isFollowing("root-id"))
            store.flush()

            val notice = FollowUpNotice(
                key = "online:season-2",
                rootSeriesID = "root-id",
                targetSeriesID = "season-2",
                title = "短剧名第二季",
                message = "第二季已上线",
                createdAt = Instant.parse("2026-12-10T01:00:00Z"),
            )
            val reloaded = FollowUps(folder)
            assertEquals(1, reloaded.items.size)
            assertEquals("短剧名", reloaded.items.single().title)
            reloaded.queueNotices(listOf(notice, notice))
            reloaded.flush()
            assertEquals(1, FollowUps(folder).notices.size)

            val dismissed = FollowUps(folder)
            dismissed.dismissNotices(listOf(notice.key))
            dismissed.flush()
            val nextLaunch = FollowUps(folder)
            nextLaunch.queueNotices(listOf(notice))
            nextLaunch.flush()
            assertTrue(nextLaunch.notices.isEmpty())
            assertTrue(nextLaunch.removeBySeriesID("season-2"))
            nextLaunch.flush()
            assertTrue(FollowUps(folder).items.isEmpty())
        } finally {
            folder.deleteRecursively()
        }
    }
}
