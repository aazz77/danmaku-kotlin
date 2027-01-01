package com.api.danmaku

import com.api.danmaku.sources.HanjutvSource
import com.api.danmaku.sources.LetvSource
import com.api.danmaku.sources.MaiduiduiSource
import com.api.danmaku.sources.MiguSource
import com.api.danmaku.sources.RenrenSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 在线实测探针：LIVE=1 时执行，直接请求真实接口验证新增源。
 * 常规构建（未设置 LIVE）自动跳过，不影响 CI。
 */
class DanmakuLiveProbeTest {
    private fun liveEnabled() = System.getenv("LIVE_DANMAKU") == "1"

    private fun report(tag: String, candidates: List<DanmakuCandidate>, links: List<DanmakuEpisodeLink>, comments: List<RawDanmakuComment>) {
        println("[$tag] 候选=${candidates.size} 分集=${links.size} 弹幕=${comments.size}")
        candidates.take(3).forEach { println("[$tag] 候选: ${it.title} (${it.year ?: "-"}, ${it.type ?: "-"}) id=${it.id}") }
        links.take(3).forEach { println("[$tag] 分集: #${it.number} ${it.title} -> ${it.url.take(60)}") }
        comments.take(3).forEach { println("[$tag] 弹幕: t=${it.time}s mode=${it.mode} ${it.text.take(24)}") }
    }

    @Test
    fun `probe migu`() = runBlocking {
        assumeTrue(liveEnabled())
        val source = MiguSource(DanmakuHttpClient())
        val candidates = source.search("斗罗大陆")
        val links = candidates.firstOrNull()?.let { source.episodes(it) } ?: emptyList()
        val comments = if (links.isNotEmpty()) source.comments(links[0].url, null) else emptyList()
        report("migu", candidates, links, comments)
        assertTrue("咪咕搜索应有结果", candidates.isNotEmpty())
        println("[migu] 实测完成（弹幕接口本身数据稀疏，不强制断言弹幕量）")
    }

    @Test
    fun `probe renren`() = runBlocking {
        assumeTrue(liveEnabled())
        val source = RenrenSource(DanmakuHttpClient())
        val candidates = source.search("狂飙")
        val links = candidates.firstOrNull()?.let { source.episodes(it) } ?: emptyList()
        val comments = if (links.isNotEmpty()) source.comments(links[0].url, null) else emptyList()
        report("renren", candidates, links, comments)
        println("[renren] 实测完成（结果可能受端点可用性影响，不强制断言）")
    }

    @Test
    fun `probe hanjutv`() = runBlocking {
        assumeTrue(liveEnabled())
        val source = HanjutvSource(DanmakuHttpClient())
        val candidates = source.search("请回答1988")
        val links = candidates.firstOrNull()?.let { source.episodes(it) } ?: emptyList()
        val comments = if (links.isNotEmpty()) source.comments(links[0].url, null) else emptyList()
        report("hanjutv", candidates, links, comments)
        println("[hanjutv] 实测完成（结果可能受端点可用性影响，不强制断言）")
    }

    @Test
    fun `probe leshi`() = runBlocking {
        assumeTrue(liveEnabled())
        val source = LetvSource(DanmakuHttpClient())
        val candidates = source.search("潜伏")
        val links = candidates.firstOrNull()?.let { source.episodes(it) } ?: emptyList()
        val comments = if (links.isNotEmpty()) source.comments(links[0].url, null) else emptyList()
        report("leshi", candidates, links, comments)
        println("[leshi] 实测完成（结果可能受端点可用性影响，不强制断言）")
    }

    @Test
    fun `probe maiduidui`() = runBlocking {
        assumeTrue(liveEnabled())
        val source = MaiduiduiSource(DanmakuHttpClient())
        val candidates = source.search("使徒行者")
        val links = candidates.firstOrNull()?.let { source.episodes(it) } ?: emptyList()
        val comments = if (links.isNotEmpty()) source.comments(links[0].url, null) else emptyList()
        report("maiduidui", candidates, links, comments)
        println("[maiduidui] 实测完成（结果可能受端点可用性影响，不强制断言）")
    }
}
