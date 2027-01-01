package com.api.danmaku.sources

import com.api.danmaku.DanmakuCandidate
import com.api.danmaku.DanmakuEpisodeLink
import com.api.danmaku.DanmakuHttpClient
import com.api.danmaku.DanmakuHttpOptions
import com.api.danmaku.DanmakuPlatform
import com.api.danmaku.DanmakuRange
import com.api.danmaku.RawDanmakuComment
import com.api.danmaku.encodeQueryComponent
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject

/**
 * 韩剧TV弹幕源，移植自 huangxd-/danmu_api/sources/hanjutv.js 与 hanjutv-util.js。
 *
 * 双端协议：
 *   - 韩小圈 (HXQ)：hxqapi.hiyun.tv，移动端 AES-CBC uk/sign 头，弹幕经 playItem/list 分页；
 *   - 极速版 (TV)：api.xiawen.tv，ZTV 端 AES-CBC di/rp 头，弹幕经 bulletchat/episode/get 分页，
 *     响应体可能为 AES-CBC base64 密文，按 uid/ts 派生密钥解密。
 * 搜索合并双端结果，标题完全一致的条目配对成 merged 候选；分集按序号合并两端的 pid/eid。
 */
class HanjutvSource(private val http: DanmakuHttpClient) : DanmakuSource {
    override val platform = DanmakuPlatform.HANJUTV

    // ---------- 身份与加密头 ----------

    private class TvIdentity(val uid: String, val oa: String, val sessionInitTs: Long)
    private class MobileIdentity(val uid: String, val said: String, val oa: String, val installTs: Long)

    private fun newMobileIdentity(): MobileIdentity = MobileIdentity(
        uid = CryptoSupport.randomFrom(UID_CHARSET, 20),
        said = CryptoSupport.randomFrom("0123456789abcdef", 16),
        oa = CryptoSupport.randomFrom("0123456789abcdef", 16),
        installTs = System.currentTimeMillis() - INSTALL_AGE_MS,
    )

    private fun newTvIdentity(): TvIdentity = TvIdentity(
        uid = CryptoSupport.randomFrom(UID_CHARSET, 20),
        oa = CryptoSupport.randomFrom("0123456789abcdef", 16),
        sessionInitTs = System.currentTimeMillis(),
    )

    /** 移动端搜索头（对应 buildHanjutvSearchHeaders）。 */
    private fun buildMobileHeaders(identity: MobileIdentity, requestTs: Long): Map<String, String> {
        val uidMd5 = CryptoSupport.md5(identity.uid)
        val uk = CryptoSupport.aesCbcEncryptPkcs7ToBase64(
            identity.uid, UK_KEY.toByteArray(Charsets.UTF_8), UK_IV.toByteArray(Charsets.UTF_8),
        )
        val signPayload = JSONObject().apply {
            put("emu", 0); put("ou", 0); put("it", identity.installTs); put("iit", identity.installTs)
            put("bs", 0); put("uid", identity.uid); put("pc", 0); put("tm", 81)
            put("d8m", "0,0,0,0,0,0,0,4"); put("md", MOBILE_MODEL); put("maker", MOBILE_MAKER)
            put("osv", MOBILE_OSV); put("br", 95); put("rpc", 0); put("scc", 2); put("plc", 6)
            put("toc", 19); put("tsc", 10); put("ts", requestTs); put("pa", 1); put("crec", 0)
            put("nw", 2); put("px", "0"); put("isp", ""); put("ai", identity.said); put("oa", identity.oa)
            put("dpc", 0); put("dsc", 0); put("qpc", 0); put("apad", 0); put("pk", MOBILE_PACKAGE)
        }
        val sign = CryptoSupport.aesCbcEncryptPkcs7ToBase64(
            signPayload.toString(),
            uidMd5.substring(0, 16).toByteArray(Charsets.UTF_8),
            uidMd5.substring(16, 32).toByteArray(Charsets.UTF_8),
        )
        return mapOf(
            "app" to "hj",
            "ch" to MOBILE_CHANNEL,
            "said" to identity.said,
            "uk" to uk,
            "vn" to MOBILE_VERSION,
            "sign" to sign,
            "User-Agent" to MOBILE_UA,
            "vc" to MOBILE_VC,
            "Accept-Encoding" to "gzip",
            "Connection" to "Keep-Alive",
        )
    }

    /** ZTV 端请求头（对应 buildLiteHeaders）。 */
    private fun buildTvHeaders(identity: TvIdentity, requestTs: Long): Map<String, String> {
        val uidMd5 = CryptoSupport.md5(identity.uid)
        val rpPayload = JSONObject().apply {
            put("emu", 0); put("ou", 0); put("it", identity.sessionInitTs); put("iit", identity.sessionInitTs)
            put("bs", 0); put("uid", identity.uid); put("isp", ""); put("pc", 0); put("tm", 50)
            put("d8m", "0,0,0,0,0,0,14,7"); put("md", TV_MODEL); put("dn", ""); put("osv", "16")
            put("br", 50); put("rpc", 0); put("scc", 1); put("plc", 1); put("toc", 5); put("tsc", 7)
            put("ts", requestTs); put("nw", 2); put("px", "0"); put("ai", TV_SAID); put("oa", identity.oa)
            put("dpc", 0); put("dsc", 0); put("qpc", 0); put("apad", 0)
        }
        val di = CryptoSupport.aesCbcEncryptPkcs7ToBase64(
            identity.uid, UK_KEY.toByteArray(Charsets.UTF_8), UK_IV.toByteArray(Charsets.UTF_8),
        )
        val rp = CryptoSupport.aesCbcEncryptPkcs7ToBase64(
            rpPayload.toString(),
            uidMd5.substring(0, 16).toByteArray(Charsets.UTF_8),
            uidMd5.substring(16, 32).toByteArray(Charsets.UTF_8),
        )
        return mapOf(
            "version" to "a_22570",
            "version-name" to "1.7.2",
            "channel" to "xiaomi",
            "app-type" to "ztv",
            "User-Agent" to TV_UA,
            "said" to TV_SAID,
            "di" to di,
            "token" to "",
            "uid" to "",
            "rp" to rp,
            "Accept-Encoding" to "gzip",
            "Connection" to "Keep-Alive",
        )
    }

    /** ZTV 端 GET 并自动解密响应（对应 tvGet）。 */
    private suspend fun tvGet(identity: TvIdentity, path: String): JSONObject? {
        val resp = http.getJson("$TV_HOST$path", DanmakuHttpOptions(
            timeoutMs = 10_000,
            headers = buildTvHeaders(identity, System.currentTimeMillis()),
        ))
        return resp.data?.let { decodeEncryptedPayload(it, identity.uid) }
    }

    /** 响应体解密（对应 decodeHanjutvEncryptedPayload），供单测验证。 */
    internal fun decodeEncryptedPayload(payload: JSONObject, uid: String): JSONObject {
        val dataField = payload.opt("data")
        if (dataField !is String || dataField.isEmpty()) return payload
        val ts = payload.opt("ts")?.toString().orEmpty()
        var key = payload.optString("key")
        if (key.isEmpty() && uid.isNotEmpty() && ts.isNotEmpty()) key = CryptoSupport.md5("$uid$ts")
        require(key.isNotEmpty()) { "缺少解密 key，且无法通过 uid+ts 推导" }
        val mix = CryptoSupport.md5(key + RESPONSE_SECRET)
        val plain = CryptoSupport.aesCbcDecryptNoPadding(
            CryptoSupport.base64Decode(dataField),
            mix.substring(0, 16).toByteArray(Charsets.UTF_8),
            mix.substring(16, 32).toByteArray(Charsets.UTF_8),
        )
        val cleaned = String(plain, Charsets.UTF_8).replace(Regex("[\\u0000-\\u001f\\u007f-\\u009f]"), "").trim()
        return JSONObject(cleaned)
    }

    // ---------- 搜索 ----------

    override suspend fun search(keyword: String): List<DanmakuCandidate> {
        val key = keyword.trim()
        if (key.isEmpty()) return emptyList()

        // 移动端(HXQ) 与 TV(ZTV) 双端点并行查询：互不依赖，避免串行叠加延迟
        val (s5List, tvList) = coroutineScope {
            val s5 = async {
                runCatching { searchS5(key) }.getOrDefault(emptyList())
            }
            val tv = async {
                runCatching { searchTvApi(key) }.getOrDefault(emptyList())
            }
            s5.await() to tv.await()
        }

        val merged = mergeSearchCandidates(s5List, tvList)
        // 双端均无关键词命中时丢弃疑似推荐流结果
        val matched = merged.any {
            it.title.contains(key) || it.aliases.any { a -> a.contains(key) }
        }
        if (merged.isNotEmpty() && !matched) return emptyList()
        return merged
    }

    private fun normalizeSearchItems(items: JSONArray?): List<Pair<String, JSONObject>> {
        if (items == null) return emptyList()
        val out = mutableListOf<Pair<String, JSONObject>>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val sid = listOf("sid", "seriesId", "id", "series_id")
                .firstNotNullOfOrNull { item.opt(it)?.toString()?.takeIf { v -> v.isNotEmpty() && v != "null" } }
                ?: continue
            val name = listOf("name", "title", "seriesName", "showName")
                .firstNotNullOfOrNull { item.optString(it).takeIf { v -> v.isNotEmpty() } }
                ?: continue
            out.add(sid to item)
        }
        return out
    }

    private fun extractSearchList(data: JSONObject): JSONArray? =
        data.optJSONObject("seriesData")?.optJSONArray("seriesList")
            ?: data.optJSONArray("seriesList")
            ?: data.optJSONObject("seriesData")?.optJSONArray("series")

    private suspend fun searchS5(keyword: String): List<Pair<String, JSONObject>> {
        val identity = newMobileIdentity()
        val appHeaders = mapOf(
            "vc" to MOBILE_VC, "vn" to MOBILE_VERSION, "ch" to MOBILE_CHANNEL, "app" to "hj",
            "User-Agent" to MOBILE_UA, "Accept-Encoding" to "gzip",
        )
        // warmup：configs 校验移动端身份
        runCatching {
            val warm = http.getJson("$APP_HOST/api/common/configs", DanmakuHttpOptions(timeoutMs = 4000, headers = appHeaders))
            val warmData = warm.data
            if (warmData?.optInt("rescode", -1) != 0) throw IllegalStateException("configs 响应异常")
        }
        val resp = http.getJson(
            "$APP_HOST/api/search/s5?k=${encodeQueryComponent(keyword)}&srefer=search_input&type=0&page=1",
            DanmakuHttpOptions(timeoutMs = 10_000, headers = buildMobileHeaders(identity, System.currentTimeMillis())),
        )
        val payload = resp.data ?: return emptyList()
        val code = payload.opt("rescode") ?: payload.opt("code")
        if (code != null && (code.toString().toDoubleOrNull() ?: -1.0) != 0.0) return emptyList()
        val data = if (payload.opt("data") is String) decodeEncryptedPayload(payload, identity.uid) else payload
        return normalizeSearchItems(extractSearchList(data))
    }

    private suspend fun searchTvApi(keyword: String): List<Pair<String, JSONObject>> {
        val identity = newTvIdentity()
        val data = tvGet(identity, "/api/v1/aggregate/search?key=${encodeQueryComponent(keyword)}&scope=101&page=1")
            ?: return emptyList()
        return normalizeSearchItems(extractSearchList(data))
    }

    /** 标题完全一致的双端条目配对成 merged 候选，其余按端独立保留。 */
    private fun mergeSearchCandidates(
        s5List: List<Pair<String, JSONObject>>,
        tvList: List<Pair<String, JSONObject>>,
    ): List<DanmakuCandidate> {
        val out = mutableListOf<DanmakuCandidate>()
        val tvRemaining = tvList.toMutableList()
        for ((sid, item) in s5List) {
            val name = listOf("name", "title", "seriesName", "showName")
                .firstNotNullOfOrNull { item.optString(it).takeIf { v -> v.isNotEmpty() } } ?: continue
            val paired = tvRemaining.firstOrNull { (tvSid, tvItem) ->
                val tvName = listOf("name", "title", "seriesName", "showName")
                    .firstNotNullOfOrNull { tvItem.optString(it).takeIf { v -> v.isNotEmpty() } }
                tvName == name && tvSid != sid
            }
            if (paired != null) {
                tvRemaining.remove(paired)
                out.add(DanmakuCandidate(
                    id = "hanjutv:merge:$sid|${paired.first}",
                    platform = platform,
                    title = name,
                    type = item.optString("category").ifEmpty { paired.second.optString("category") }.ifEmpty { "韩剧" },
                    mediaId = sid,
                    extra = mapOf("hxq" to sid, "tv" to paired.first),
                ))
            } else {
                out.add(DanmakuCandidate(
                    id = "hanjutv:hxq:$sid",
                    platform = platform,
                    title = name,
                    type = item.optString("category").ifEmpty { "韩剧" },
                    mediaId = sid,
                    extra = mapOf("hxq" to sid),
                ))
            }
        }
        for ((sid, item) in tvRemaining) {
            val name = listOf("name", "title", "seriesName", "showName")
                .firstNotNullOfOrNull { item.optString(it).takeIf { v -> v.isNotEmpty() } } ?: continue
            out.add(DanmakuCandidate(
                id = "hanjutv:tv:$sid",
                platform = platform,
                title = name,
                type = item.optString("category").ifEmpty { "韩剧" },
                mediaId = sid,
                extra = mapOf("tv" to sid),
            ))
        }
        return out
    }

    // ---------- 分集 ----------

    override suspend fun episodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink> {
        val hxqSid = candidate.extra["hxq"] ?: ""
        val tvSid = candidate.extra["tv"] ?: (if (candidate.id.startsWith("hanjutv:tv:")) candidate.mediaId else "")
        val hxqEps = if (hxqSid.isNotEmpty()) fetchHxqEpisodes(hxqSid) else emptyList()
        val tvEps = if (tvSid.isNotEmpty()) fetchTvEpisodes(tvSid) else emptyList()

        return when {
            hxqEps.isNotEmpty() && tvEps.isNotEmpty() -> mergeEpisodeLists(hxqEps, tvEps)
            hxqEps.isNotEmpty() -> hxqEps.map { (serial, pid, title) ->
                DanmakuEpisodeLink(serial, buildEpisodeTitle(serial, title), "hanjutv:hxq:$pid")
            }
            else -> tvEps.map { (serial, eid, title) ->
                DanmakuEpisodeLink(serial, buildEpisodeTitle(serial, title), "hanjutv:tv:$eid")
            }
        }
    }

    private fun buildEpisodeTitle(serialNo: Int, rawTitle: String): String {
        val title = rawTitle.trim()
        return if (title.isEmpty()) "第${serialNo}集" else "第${serialNo}集：$title"
    }

    private data class HjEpisode(val serialNo: Int, val id: String, val title: String)

    private fun normalizeEpisodes(items: JSONArray?, idKeys: List<String>): List<HjEpisode> {
        if (items == null) return emptyList()
        val out = mutableListOf<HjEpisode>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val episodeId = idKeys.firstNotNullOfOrNull { key ->
                item.opt(key)?.toString()?.takeIf { v -> v.isNotEmpty() && v != "null" }
            } ?: continue
            val serial = listOf("serialNo", "serial_no", "sort", "sortNo", "num", "episodeNo")
                .firstNotNullOfOrNull { item.opt(it)?.toString()?.toIntOrNull()?.takeIf { v -> v > 0 } }
                ?: (out.size + 1)
            val title = listOf("title", "name", "programName", "episodeTitle")
                .firstNotNullOfOrNull { item.optString(it).takeIf { v -> v.isNotEmpty() } } ?: ""
            out.add(HjEpisode(serial, episodeId, title))
        }
        return out.sortedBy { it.serialNo }
    }

    private suspend fun fetchHxqEpisodes(sid: String): List<HjEpisode> {
        val appHeaders = mapOf(
            "vc" to MOBILE_VC, "vn" to MOBILE_VERSION, "ch" to MOBILE_CHANNEL, "app" to "hj",
            "User-Agent" to MOBILE_UA, "Accept-Encoding" to "gzip",
        )
        val attempts = listOf< suspend () -> JSONArray? >(
            {
                http.getJson("$APP_HOST/api/series/detail?sid=$sid", DanmakuHttpOptions(timeoutMs = 10_000, headers = appHeaders))
                    .data?.optJSONObject("data")?.optJSONArray("playItems")
            },
            {
                http.getJson(
                    "$APP_HOST/api/series2/episodes?sid=$sid&refer=${encodeQueryComponent(DEFAULT_REFER)}",
                    DanmakuHttpOptions(timeoutMs = 10_000, headers = appHeaders),
                ).data?.let { it.optJSONArray("programs") ?: it.optJSONArray("episodes") ?: it.optJSONArray("qxkPrograms") }
            },
            {
                http.getJson("$APP_HOST/api/series/programs_v2?sid=$sid", DanmakuHttpOptions(timeoutMs = 10_000, headers = appHeaders))
                    .data?.let { data ->
                        JSONArray().apply {
                            data.optJSONArray("programs")?.let { arr -> for (i in 0 until arr.length()) put(arr.opt(i)) }
                            data.optJSONArray("qxkPrograms")?.let { arr -> for (i in 0 until arr.length()) put(arr.opt(i)) }
                        }
                    }
            },
        )
        for (attempt in attempts) {
            val items = runCatching { attempt() }.getOrNull() ?: continue
            val eps = normalizeEpisodes(items, listOf("pid", "programId", "episodeId", "id"))
            if (eps.isNotEmpty()) return eps
        }
        return emptyList()
    }

    private suspend fun fetchTvEpisodes(sid: String): List<HjEpisode> {
        val identity = newTvIdentity()
        val data = runCatching { tvGet(identity, "/api/v1/series/detail/query?sid=$sid") }.getOrNull() ?: return emptyList()
        return normalizeEpisodes(data.optJSONArray("episodes"), listOf("eid", "pid", "id", "episodeId"))
    }

    private fun mergeEpisodeLists(hxq: List<HjEpisode>, tv: List<HjEpisode>): List<DanmakuEpisodeLink> {
        val serials = (hxq.map { it.serialNo } + tv.map { it.serialNo }).distinct().sorted()
        return serials.mapNotNull { serial ->
            val h = hxq.firstOrNull { it.serialNo == serial }
            val t = tv.firstOrNull { it.serialNo == serial }
            val title = buildEpisodeTitle(serial, h?.title ?: t?.title ?: "")
            val url = when {
                h != null && t != null -> "hanjutv:merge:${h.id}|${t.id}"
                h != null -> "hanjutv:hxq:${h.id}"
                t != null -> "hanjutv:tv:${t.id}"
                else -> return@mapNotNull null
            }
            DanmakuEpisodeLink(number = serial, title = title, url = url)
        }
    }

    // ---------- 弹幕 ----------

    override suspend fun comments(episodeUrl: String, range: DanmakuRange?): List<RawDanmakuComment> {
        val body = episodeUrl.removePrefix("hanjutv:").trim()
        val refs = mutableListOf<Pair<String, Boolean>>() // id to preferTv
        when {
            body.startsWith("merge:") -> {
                val parts = body.removePrefix("merge:").split("|", limit = 2)
                if (parts.size == 2) {
                    refs.add(parts[0] to false)
                    refs.add(parts[1] to true)
                }
            }
            body.startsWith("tv:") -> refs.add(body.removePrefix("tv:") to true)
            body.startsWith("hxq:") -> refs.add(body.removePrefix("hxq:") to false)
            else -> refs.add(body to false)
        }
        val out = mutableListOf<RawDanmakuComment>()
        for ((id, preferTv) in refs) {
            if (id.isEmpty()) continue
            val list = if (preferTv) fetchTvDanmu(id) else fetchHxqDanmu(id)
            out.addAll(list)
        }
        return out
    }

    private fun parseCommentItems(list: JSONArray?): List<RawDanmakuComment> {
        if (list == null) return emptyList()
        val out = mutableListOf<RawDanmakuComment>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val text = item.optString("con").trim()
            if (text.isEmpty()) continue
            val tMs = item.opt("t")?.toString()?.toDoubleOrNull() ?: continue
            if (tMs < 0) continue
            val tp = item.opt("tp")?.toString()?.toIntOrNull() ?: 1
            out.add(RawDanmakuComment(
                time = tMs / 1000.0,
                mode = if (tp == 2) 5 else com.api.danmaku.normalizeMode(tp),
                color = com.api.danmaku.parseColorInt(item.opt("sc")?.toString() ?: ""),
                text = text,
                likes = item.opt("lc")?.toString()?.toIntOrNull() ?: 0,
            ))
        }
        return out
    }

    /** 韩小圈弹幕：playItem/list 60s 窗口分页，双弹幕域名回退。 */
    private suspend fun fetchHxqDanmu(pid: String): List<RawDanmakuComment> {
        val headers = mapOf(
            "Content-Type" to "application/json",
            "User-Agent" to DANMU_UA,
        )
        for (host in DANMU_HOSTS) {
            try {
                var prevId = 0L
                var fromAxis = 0L
                var toAxis = DANMU_WINDOW_MS
                var pageCount = 0
                val collected = mutableListOf<RawDanmakuComment>()
                val seen = mutableSetOf<String>()
                while (fromAxis < MAX_AXIS && pageCount < 240) {
                    pageCount++
                    val resp = http.getJson(
                        "$host/api/danmu/playItem/list?pid=$pid&prevId=$prevId&fromAxis=$fromAxis&toAxis=$toAxis&offset=0",
                        DanmakuHttpOptions(timeoutMs = 10_000, headers = headers),
                    )
                    val data = resp.data?.optJSONObject("data")
                    val page = data?.optJSONArray("danmus")
                    collected.addAll(parseCommentItems(page))
                    val marker = "$fromAxis:${prevId}"
                    val nextAxis = data?.opt("nextAxis")?.toString()?.toDoubleOrNull() ?: MAX_AXIS.toDouble()
                    if (!seen.add(marker) || nextAxis <= fromAxis || nextAxis >= MAX_AXIS) break
                    val lastId = data?.opt("lastId")?.toString()?.toDoubleOrNull()?.toLong() ?: prevId
                    if (lastId > prevId) prevId = lastId
                    fromAxis = nextAxis.toLong()
                    val hasMore = data?.opt("more")?.toString() == "1" || data?.optBoolean("more") == true
                    if (!hasMore && (page == null || page.length() == 0)) break
                    if (!hasMore) toAxis = fromAxis + DANMU_WINDOW_MS
                }
                if (collected.isNotEmpty()) return collected
            } catch (_: Exception) { /* 换下一域名 */ }
        }
        return emptyList()
    }

    /** ZTV 端弹幕：bulletchat/episode/get 分页。 */
    private suspend fun fetchTvDanmu(eid: String): List<RawDanmakuComment> {
        val identity = newTvIdentity()
        var prevId = 0L
        var fromAxis = 0L
        var pageCount = 0
        val collected = mutableListOf<RawDanmakuComment>()
        val seen = mutableSetOf<String>()
        while (fromAxis < MAX_AXIS && pageCount < 120) {
            pageCount++
            val data = runCatching {
                tvGet(identity, "/api/v1/bulletchat/episode/get?eid=$eid&prevId=$prevId&fromAxis=$fromAxis&toAxis=$MAX_AXIS&offset=0")
            }.getOrNull() ?: break
            collected.addAll(parseCommentItems(data.optJSONArray("bulletchats")))
            val marker = "$fromAxis:${prevId}"
            val nextAxis = data.opt("nextAxis")?.toString()?.toDoubleOrNull() ?: MAX_AXIS.toDouble()
            if (!seen.add(marker) || nextAxis <= fromAxis || nextAxis >= MAX_AXIS) break
            val lastId = data.opt("lastId")?.toString()?.toDoubleOrNull()?.toLong() ?: prevId
            if (lastId > prevId) prevId = lastId
            fromAxis = nextAxis.toLong()
            val hasMore = data.opt("more")?.toString() == "1" || data.optBoolean("more")
            if (!hasMore && (data.optJSONArray("bulletchats")?.length() ?: 0) == 0) break
        }
        return collected
    }

    companion object {
        private const val APP_HOST = "https://hxqapi.hiyun.tv"
        private const val TV_HOST = "https://api.xiawen.tv"
        private val DANMU_HOSTS = listOf(APP_HOST, "https://hxqapi.zmdcq.com")
        private const val DEFAULT_REFER =
            "2JGztvGjRVpkxcr0T4ZWG2k+tOlnHmDGUNMwAGSeq548YV2FMbs0h0bXNi6DJ00L"
        private const val DANMU_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/91.0.4472.124 Safari/537.36"

        private const val MOBILE_VERSION = "6.8.2"
        private const val MOBILE_VC = "a_8280"
        private const val MOBILE_CHANNEL = "xiaomi"
        private const val MOBILE_MODEL = "Redmi Note 12"
        private const val MOBILE_MAKER = "Xiaomi"
        private const val MOBILE_OSV = "14"
        private const val MOBILE_UA = "HanjuTV/$MOBILE_VERSION ($MOBILE_MODEL; Android $MOBILE_OSV; Scale/2.00)"
        private const val MOBILE_PACKAGE = "com.babycloud.hanju"
        private const val INSTALL_AGE_MS = 14L * 24 * 60 * 60 * 1000

        private const val TV_UA = "ZTV/1.7.2 (23127PN0CC; Android 16; Scale/2.00)"
        private const val TV_MODEL = "23127PN0CC"
        private const val TV_SAID = "fb3597b87601d5a7"

        private const val UID_CHARSET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        private const val UK_KEY = "f349wghhe784tqwh"
        private const val UK_IV = "d3w8hf94fidk38lk"
        private const val RESPONSE_SECRET = "34F9Q53w/HJW8E6Q"

        private const val MAX_AXIS = 100_000_000L
        private const val DANMU_WINDOW_MS = 60_000L
    }
}
