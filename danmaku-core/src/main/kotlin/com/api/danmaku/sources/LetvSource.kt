package com.api.danmaku.sources

import com.api.danmaku.DanmakuCandidate
import com.api.danmaku.DanmakuEpisodeLink
import com.api.danmaku.DanmakuHttpClient
import com.api.danmaku.DanmakuHttpOptions
import com.api.danmaku.DanmakuPlatform
import com.api.danmaku.DanmakuRange
import com.api.danmaku.RawDanmakuComment
import com.api.danmaku.parseColorInt
import com.api.danmaku.runPool
import com.api.danmaku.segmentIndices
import org.json.JSONObject
import kotlin.math.ceil

/**
 * 乐视视频弹幕源，移植自 huangxd-/danmu_api/sources/leshi.js。
 *
 * 流程：so.le.com 网页搜索（HTML data-info 属性解析）→
 * www.le.com 作品页解析剧集列表（vplay 链接）→
 * hd-my.le.com/danmu/list 按 300s 分片拉取（JSONP 解析）。
 */
class LetvSource(private val http: DanmakuHttpClient) : DanmakuSource {
    override val platform = DanmakuPlatform.LETV

    /** 弹幕位置映射：4=滚动 3=底部 1=顶部 2=其他（滚动）。 */
    private val positionMap = mapOf(4 to 1, 3 to 4, 1 to 5, 2 to 1)

    override suspend fun search(keyword: String): List<DanmakuCandidate> {
        return try {
            val params = mapOf(
                "wd" to keyword,
                "from" to "pc",
                "ref" to "click",
                "click_area" to "search_button",
                "query" to keyword,
                "is_default_query" to "0",
                "module" to "search_rst_page",
            )
            val query = params.entries.joinToString("&") {
                "${java.net.URLEncoder.encode(it.key, "UTF-8")}=${java.net.URLEncoder.encode(it.value, "UTF-8")}"
            }
            val res = http.request(
                "https://so.le.com/s?$query",
                DanmakuHttpOptions(
                    timeoutMs = 15000,
                    headers = mapOf(
                        "User-Agent" to BROWSER_UA,
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
                        "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
                        "Referer" to "https://so.le.com/",
                        "Upgrade-Insecure-Requests" to "1",
                        "Sec-Fetch-Dest" to "document",
                        "Sec-Fetch-Mode" to "navigate",
                        "Sec-Fetch-Site" to "same-origin",
                    ),
                ),
            )
            if (res.status !in 200..299 || res.text.isEmpty()) return emptyList()
            parseSearchHtml(res.text)
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun episodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink> =
        fetchEpisodes(candidate.mediaId)

    private suspend fun fetchEpisodes(pid: String): List<DanmakuEpisodeLink> {
        return try {
            val urlsToTry = listOf(
                "https://www.le.com/tv/$pid.html",
                "https://www.le.com/comic/$pid.html",
                "https://www.le.com/playlet/$pid.html",
                "https://www.le.com/movie/$pid.html",
            )
            var html: String? = null
            for (url in urlsToTry) {
                try {
                    val res = http.request(url, DanmakuHttpOptions(timeoutMs = 10000))
                    if (res.status == 200 && res.text.isNotEmpty()) {
                        html = res.text
                        break
                    }
                } catch (_: Exception) {
                    continue
                }
            }
            val htmlContent = html ?: return emptyList()
            parseEpisodesFromHtml(htmlContent, pid)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseEpisodesFromHtml(htmlContent: String, mediaId: String): List<DanmakuEpisodeLink> {
        val container = CONTAINER_PATTERNS.firstNotNullOfOrNull { pattern -> pattern.find(htmlContent)?.value }
        val candidates: List<String> = if (container != null) {
            val col4 = COL_4_REGEX.findAll(container).toList()
            if (col4.isNotEmpty()) {
                val dlElements = col4.mapNotNull { DL_TEMP_REGEX.find(it.value)?.value }
                if (dlElements.isNotEmpty()) dlElements else DL_TEMP_BROADER_REGEX.findAll(container).map { it.value }.toList()
            } else {
                DL_TEMP_REGEX.findAll(container).map { it.value }.toList().ifEmpty {
                    DL_TEMP_BROADER_REGEX.findAll(container).map { it.value }.toList()
                }
            }
        } else {
            emptyList()
        }
        if (candidates.isNotEmpty()) {
            val episodes = extractEpisodes(candidates, mediaId)
            if (episodes.isNotEmpty()) return episodes
        }
        // 兜底：直接匹配全文中的 vplay 链接
        val episodes = mutableListOf<DanmakuEpisodeLink>()
        for (m in VPLAY_FALLBACK_REGEX.findAll(htmlContent)) {
            val vid = m.groupValues[1]
            episodes.add(DanmakuEpisodeLink(
                number = episodes.size + 1,
                title = "第${episodes.size + 1}集",
                url = "leshi:$vid",
            ))
        }
        return episodes
    }

    private fun extractEpisodes(elements: List<String>, mediaId: String): List<DanmakuEpisodeLink> {
        val episodes = mutableListOf<DanmakuEpisodeLink>()
        for (element in elements) {
            try {
                val linkMatch = VPLAY_LINK_REGEX.find(element) ?: continue
                val vid = linkMatch.groupValues[2]

                var title = ""
                val titleMatch = D_TIT_REGEX.find(element)
                if (titleMatch != null) {
                    title = (titleMatch.groupValues[1].ifEmpty { titleMatch.groupValues[2] }).trim()
                }
                if (title.isEmpty()) {
                    val alt = ALT_TITLE_REGEX.find(element) ?: ALT_TITLE2_REGEX.find(element)
                    if (alt != null) title = alt.groupValues[1].trim()
                }
                if (title.isEmpty()) {
                    val dd = DD_CNT_REGEX.find(element)
                    if (dd != null) title = dd.groupValues[1].trim()
                }
                if (title.isEmpty()) {
                    val linkText = LINK_TEXT_REGEX.find(element)
                    if (linkText != null) title = linkText.groupValues[1].trim()
                }
                if (title.isEmpty()) {
                    val numMatch = EP_NUM_REGEX.find(element)
                    title = if (numMatch != null) {
                        val num = numMatch.groupValues[1].ifEmpty { numMatch.groupValues[2] }
                        "第${num}集"
                    } else {
                        "第${episodes.size + 1}集"
                    }
                }
                if (PREVIEW_REGEX.containsMatchIn(title)) continue
                episodes.add(DanmakuEpisodeLink(
                    number = episodes.size + 1,
                    title = title,
                    url = "leshi:$vid",
                ))
            } catch (_: Exception) {
                continue
            }
        }
        return episodes
    }

    override suspend fun comments(episodeUrl: String, range: DanmakuRange?): List<RawDanmakuComment> {
        val vid = episodeUrl.removePrefix("leshi:").trim().takeIf { it.isNotEmpty() }
            ?: return emptyList()
        return try {
            val durationSec = fetchVideoDuration(vid)
            if (durationSec <= 0) return emptyList()
            val segments = segmentIndices(ceil(durationSec / 300.0).toInt(), 300_000L, range)
            val now = System.currentTimeMillis()
            val chunks = runPool(segments, 6) { i, _ ->
                try {
                    val start = i * 300
                    val end = minOf((i + 1) * 300, ceil(durationSec).toInt())
                    val url = "https://hd-my.le.com/danmu/list?vid=$vid&start=${start + 5}&amount=2000&callback=vjs_$now"
                    val res = http.request(url, DanmakuHttpOptions(
                        timeoutMs = 8000,
                        headers = mapOf(
                            "Content-Type" to "application/json",
                            "User-Agent" to BROWSER_UA,
                        ),
                    ))
                    if (res.status !in 200..299 || res.text.isEmpty()) {
                        return@runPool emptyList<RawDanmakuComment>()
                    }
                    parseDanmuSegment(res.text)
                } catch (_: Exception) {
                    emptyList<RawDanmakuComment>()
                }
            }
            chunks.filterNotNull().flatten()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun fetchVideoDuration(vid: String): Double {
        return try {
            val res = http.request(
                "https://www.le.com/ptv/vplay/$vid.html",
                DanmakuHttpOptions(timeoutMs = 10000),
            )
            if (res.status == 200 && res.text.isNotEmpty()) {
                val text = res.text
                val hms = DURATION_HMS_REGEX.find(text)
                if (hms != null) {
                    return hms.groupValues[1].toInt() * 3600 +
                        hms.groupValues[2].toInt() * 60 +
                        hms.groupValues[3].toInt().toDouble()
                }
                val ms = DURATION_MS_REGEX.find(text)
                if (ms != null) {
                    return ms.groupValues[1].toInt() * 60 + ms.groupValues[2].toInt().toDouble()
                }
                val plain = DURATION_PLAIN_REGEX.find(text)
                if (plain != null) return plain.groupValues[1].toDouble()
            }
            2400.0
        } catch (_: Exception) {
            2400.0
        }
    }

    companion object {
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"

        private val TYPE_MAP = mapOf("tv" to "电视剧", "movie" to "电影", "cartoon" to "动漫", "comic" to "动漫")

        private val DATA_INFO_REGEX =
            Regex("""<div class="So-detail[^"]*"[^>]*data-info="(\{.*?\})"[^>]*>""")
        private val JS_KEY_REGEX = Regex("([{,])(\\w+):")
        private val H1_TITLE_REGEX = Regex("<h1>[\\s\\S]*?<a[^>]*title=\"([^\"]*)\"[^>]*>")
        private val YEAR_LABEL_REGEX = Regex("<b>(?:年份|上映时间)：</b>[\\s\\S]*?>?(\\d{4})</a>")
        private val YEAR_HREF_REGEX = Regex("_y(\\d{4})_")
        private val YEAR_PLAIN_REGEX = Regex("(\\d{4})")

        private val CONTAINER_PATTERNS = listOf(
            Regex("<div class=\"show_cnt twxj-[^\"]*\">[\\s\\S]*?</div>\\s*</div>\\s*</div>"),
            Regex("<div class=\"show_cnt sjxj-[^\"]*\">[\\s\\S]*?</div>\\s*</div>\\s*</div>"),
            Regex("<div class=\"show_play first_videolist[\\s\\S]*?</div>\\s*</div>\\s*</div>"),
        )
        private val COL_4_REGEX = Regex("<div class=\"col_4\"[^>]*>[\\s\\S]*?</div>")
        private val DL_TEMP_REGEX = Regex("<dl class=\"dl_temp\">[\\s\\S]*?</dl>")
        private val DL_TEMP_BROADER_REGEX = Regex("<dl[^>]*class=\"[^\"]*dl_temp[^\"]*\"[^>]*>[\\s\\S]*?</dl>")
        private val VPLAY_LINK_REGEX = Regex("<a[^>]+href=\"(//www\\.le\\.com/ptv/vplay/(\\d+)\\.html)\"[^>]*>")
        private val VPLAY_FALLBACK_REGEX = Regex("https://www\\.le\\.com/ptv/vplay/(\\d+)\\.html")
        private val D_TIT_REGEX = Regex("<dt class=\"d_tit\">[\\s\\n\\r]*<a[^>]*title=\"([^\"]*)\"[^>]*>([^<]*)</a>")
        private val ALT_TITLE_REGEX = Regex("<a[^>]*title=\"([^\"]*)\"[^>]*>[\\s\\S]*?<dt class=\"d_tit\">")
        private val ALT_TITLE2_REGEX = Regex("<dt class=\"d_tit\">[\\s\\S]*?<a[^>]*title=\"([^\"]*)\"")
        private val DD_CNT_REGEX = Regex("<dd class=\"d_cnt\"[^>]*>([^<]*)")
        private val LINK_TEXT_REGEX = Regex("<a[^>]*title=\"[^\"]*\"[^>]*>([^<]*)")
        private val EP_NUM_REGEX = Regex("第(\\d+)集|(\\d+)(?:\\s*预告)?")
        private val PREVIEW_REGEX = Regex("预告|Preview|preview")

        private val DURATION_HMS_REGEX = Regex("duration['\"]?\\s*:\\s*['\"]?(\\d{2}):(\\d{2}):(\\d{2})['\"]?")
        private val DURATION_MS_REGEX = Regex("duration['\"]?\\s*:\\s*['\"]?(\\d{2}):(\\d{2})['\"]?")
        private val DURATION_PLAIN_REGEX = Regex("duration['\"]?\\s*:\\s*['\"]?(\\d+)['\"]?")
        private val JSONP_REGEX = Regex("vjs_\\d+\\((.*)\\)", RegexOption.DOT_MATCHES_ALL)

        /**
         * 解析搜索 HTML 中的 data-info 属性（JS 对象字面量 → JSON），
         * 并从对应 HTML 块中提取标题与年份。
         */
        fun parseSearchHtml(htmlContent: String): List<DanmakuCandidate> {
            val results = mutableListOf<DanmakuCandidate>()
            val seen = mutableSetOf<String>()
            for (match in DATA_INFO_REGEX.findAll(htmlContent)) {
                try {
                    var dataInfoStr = match.groupValues[1]
                        .replace("'", "\"")
                    dataInfoStr = JS_KEY_REGEX.replace(dataInfoStr, "$1\"$2\":")
                    val dataInfo = JSONObject(dataInfoStr)

                    val pid = dataInfo.optString("pid").trim()
                    if (pid.isEmpty() || !seen.add(pid)) continue
                    val mediaTypeStr = dataInfo.optString("type")

                    // 提取对应的 HTML 块用于标题/年份解析
                    val startPos = match.range.first
                    var endPos = -1
                    for (endPattern in listOf("</div>\n\t</div>", "</div>\n</div>", "</div></div>")) {
                        val pos = htmlContent.indexOf(endPattern, startPos)
                        if (pos != -1) {
                            endPos = pos
                            break
                        }
                    }
                    if (endPos == -1) {
                        val next = htmlContent.indexOf("<div class=\"So-detail", startPos + 100)
                        if (next == -1) continue
                        endPos = next
                    }
                    val htmlBlock = htmlContent.substring(startPos, endPos)

                    var title = ""
                    val h1 = H1_TITLE_REGEX.find(htmlBlock)
                    if (h1 != null && h1.groupValues[1].isNotEmpty()) {
                        title = h1.groupValues[1].trim()
                    }
                    if (title.isEmpty()) {
                        val keyWord = dataInfo.optString("keyWord")
                        if (keyWord.isNotEmpty()) {
                            title = keyWord.replace(Regex("[^\\u4e00-\\u9fa5a-zA-Z0-9]"), "").trim()
                        }
                    }
                    if (title.isEmpty()) continue

                    var year: Int? = null
                    val yearMatch = YEAR_LABEL_REGEX.find(htmlBlock)
                        ?: YEAR_HREF_REGEX.find(htmlBlock)
                        ?: YEAR_PLAIN_REGEX.find(dataInfo.optString("keyWord"))
                    if (yearMatch != null) {
                        year = yearMatch.groupValues[1].toIntOrNull()
                    }

                    val total = dataInfo.optString("total")
                    val episodeCount = total.takeIf { it.matches(Regex("\\d+")) }?.toIntOrNull() ?: 0

                    results.add(DanmakuCandidate(
                        id = "leshi:$pid",
                        platform = DanmakuPlatform.LETV,
                        title = title,
                        year = year,
                        type = TYPE_MAP[mediaTypeStr] ?: "电视剧",
                        episodeCount = episodeCount.takeIf { it > 0 },
                        mediaId = pid,
                    ))
                } catch (_: Exception) {
                    continue
                }
            }
            return results
        }

        /** 解析单段弹幕响应（JSONP），返回标准化弹幕列表。 */
        fun parseDanmuSegment(text: String): List<RawDanmakuComment> {
            val json = JSONP_REGEX.find(text)?.groupValues?.get(1)
                ?: if (text.trimStart().startsWith("{")) text else return emptyList()
            return parseDanmuJson(json)
        }

        fun parseDanmuJson(json: String): List<RawDanmakuComment> {
            val data = JSONObject(json)
            if (data.optInt("code", -1) != 200) return emptyList()
            val list = data.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
            return parseDanmuItems(list)
        }

        fun parseDanmuItems(list: org.json.JSONArray?): List<RawDanmakuComment> {
            if (list == null) return emptyList()
            val out = mutableListOf<RawDanmakuComment>()
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val text = item.optString("txt").trim()
                if (text.isEmpty()) continue
                val time = item.opt("start")?.toString()?.toDoubleOrNull() ?: continue
                if (time.isNaN() || time < 0) continue
                val position = item.opt("position")?.toString()?.toIntOrNull()
                val mode = if (position == null) 1 else (POSITION_MAP[position] ?: 1)
                out.add(RawDanmakuComment(
                    time = time,
                    mode = mode,
                    color = parseColorInt(item.optString("color").ifEmpty { "FFFFFF" }),
                    text = text,
                    likes = 0,
                ))
            }
            return out
        }

        /** 弹幕位置映射，与 JS 版 positionMap 一致。 */
        internal val POSITION_MAP: Map<Int, Int> = mapOf(4 to 1, 3 to 4, 1 to 5, 2 to 1)
    }
}
