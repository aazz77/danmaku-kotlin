package com.api.danmaku

import com.api.danmaku.sources.DanmakuSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchBudgetTest {

    private class FakeSource(
        override val platform: DanmakuPlatform,
        private val delayMs: Long,
        private val title: String,
    ) : DanmakuSource {
        override suspend fun search(keyword: String): List<DanmakuCandidate> {
            if (delayMs > 0) delay(delayMs)
            return listOf(
                DanmakuCandidate(
                    id = "${platform.id}:$title",
                    platform = platform,
                    title = title,
                    mediaId = "m-$title",
                ),
            )
        }

        override suspend fun episodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink> = emptyList()

        override suspend fun comments(episodeUrl: String, range: DanmakuRange?): List<RawDanmakuComment> = emptyList()
    }

    @Test
    fun `slow source is dropped by per-source search budget`() = runTest {
        val fast = FakeSource(DanmakuPlatform.TENCENT, 10, "快源结果")
        // 模拟慢源（如埋堆堆风控重试）挂起 60 秒
        val slow = FakeSource(DanmakuPlatform.MAIDUIDUI, 60_000, "慢源结果")
        val service = DanmakuService(
            adapters = mapOf(
                DanmakuPlatform.TENCENT to fast,
                DanmakuPlatform.MAIDUIDUI to slow,
            ),
        )

        val t0 = testScheduler.currentTime
        val results = service.searchCandidates("测试关键词")
        val elapsed = testScheduler.currentTime - t0

        // 全局搜索耗时被单源 5s 预算封顶，且慢源超时后不返回结果、不阻塞其它源
        assertTrue("搜索应在 5s 预算内返回，实际虚拟耗时 ${elapsed}ms", elapsed <= 5_000)
        assertEquals(listOf("快源结果"), results.map { it.title })
    }
}
