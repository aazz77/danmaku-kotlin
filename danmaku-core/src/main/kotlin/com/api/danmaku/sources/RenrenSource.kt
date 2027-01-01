package com.api.danmaku.sources

import com.api.danmaku.DanmakuCandidate
import com.api.danmaku.DanmakuEpisodeLink
import com.api.danmaku.DanmakuHttpClient
import com.api.danmaku.DanmakuHttpOptions
import com.api.danmaku.DanmakuPlatform
import com.api.danmaku.DanmakuRange
import com.api.danmaku.RawDanmakuComment
import com.api.danmaku.buildQueryString
import com.api.danmaku.encodeQueryComponent
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject

/**
 * 人人视频弹幕源，移植自 huangxd-/danmu_api/sources/renren.js。
 *
 * 集成 TV / Mac / Win / Web 四端协议，按 端 回退：
 *   搜索:  TV → MAC → WIN → WEB
 *   详情:  WEB → TV → MAC → WIN
 *   弹幕:  TV → MAC → WIN → WEB
 * TV 端接口需要 md5 业务签名；网页端接口需要 HMAC-SHA256 的 x-ca-sign。
 * 弹幕为整集静态 JSON（可能是 AES-128-ECB base64 密文），带前置广告时长偏移。
 */
class RenrenSource(private val http: DanmakuHttpClient) : DanmakuSource {
    override val platform = DanmakuPlatform.RENREN

    // ---------- AliID 指纹（TV 端校验用） ----------

    private val aliIdLock = Any()
    private var aliId: String = newTvAliId()
    private var aliIdRequestCount: Int = 0
    private var aliIdRotationThreshold: Int = 30 + CryptoSupport.randomInt(31)

    private fun newTvAliId(): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        return "aY" + CryptoSupport.randomFrom(chars, 22)
    }

    private fun newMacAliId(): String {
        val hex = "0123456789ABCDEF"
        val uuid = CryptoSupport.randomFrom(hex, 8) + "-" + CryptoSupport.randomFrom(hex, 4) + "-4" +
            CryptoSupport.randomFrom(hex, 3) + "-" + CryptoSupport.randomFrom(hex, 4) + "-" + CryptoSupport.randomFrom(hex, 12)
        return uuid
    }

    private fun newWinAliId(): String =
        CryptoSupport.randomFrom("0123456789abcdef", 32).uppercase()

    private fun nextAliId(): String = synchronized(aliIdLock) {
        if (aliIdRequestCount >= aliIdRotationThreshold) {
            aliId = newTvAliId()
            aliIdRequestCount = 0
            aliIdRotationThreshold = 30 + CryptoSupport.randomInt(31)
        }
        aliIdRequestCount++
        aliId
    }

    // ---------- 签名 ----------

    /** TV 端 md5 业务签名，对应 danmu_api 的 generateSign。 */
    private fun generateTvSign(path: String, timestamp: Long, params: Map<String, String>): String =
        renrenTvSign(path, timestamp, params)

    /** 网页端 x-ca-sign，对应 danmu_api 的 buildSignedHeaders。 */
    private fun generateWebSign(
        aliId: String,
        timestamp: Long,
        path: String,
        sortedQuery: String,
    ): String {
        val signStr = "GET\naliId:$aliId\nct:$WEB_CLIENT_TYPE\ncv:$WEB_CLIENT_VERSION\nt:$timestamp\n$path?$sortedQuery"
        return CryptoSupport.hmacSha256Base64(WEB_SIGN_SECRET, signStr)
    }

    private fun buildSignedWebHeaders(path: String, params: Map<String, String>): Pair<String, Map<String, String>> {
        val deviceId = CryptoSupport.randomFrom("abcdefghijklmnopqrstuvwxyz0123456789", 8).uppercase()
        val sortedQuery = params.toSortedMap().entries.joinToString("&") { (k, v) ->
            "${encodeQueryComponent(k)}=${encodeQueryComponent(v)}"
        }
        val nowMs = System.currentTimeMillis()
        val headers = mapOf(
            "clientVersion" to WEB_CLIENT_VERSION,
            "deviceId" to deviceId,
            "clientType" to WEB_CLIENT_TYPE,
            "t" to nowMs.toString(),
            "aliId" to deviceId,
            "umid" to deviceId,
            "token" to "",
            "cv" to WEB_CLIENT_VERSION,
            "ct" to WEB_CLIENT_TYPE,
            "uet" to "9",
            "x-ca-sign" to generateWebSign(deviceId, nowMs, path, sortedQuery),
            "Accept" to "application/json",
            "Origin" to WEB_ORIGIN,
            "Referer" to "$WEB_ORIGIN/",
        )
        return sortedQuery to headers
    }

    private fun tvHeaders(timestamp: Long, sign: String): Map<String, String> = mapOf(
        "clientVersion" to TV_VERSION,
        "p" to "Android",
        "deviceid" to TV_DEVICE_ID,
        "token" to "",
        "aliid" to nextAliId(),
        "umid" to "",
        "clienttype" to TV_CLIENT_TYPE,
        "pkt" to TV_PKT,
        "t" to timestamp.toString(),
        "sign" to sign,
        "isAgree" to "1",
        "et" to "2",
        "Accept-Encoding" to "gzip",
        "User-Agent" to TV_USER_AGENT,
    )

    // ---------- 搜索 ----------

    override suspend fun search(keyword: String): List<DanmakuCandidate> {
        // 四级策略（TV→MAC→WIN→WEB）并行发起，按优先级取首个非 null 结果；
        // 原先串行降级在最坏情况下要叠加 4 次请求超时（约 20s）。
        return coroutineScope {
            val strategies: List<suspend (String) -> List<DanmakuCandidate>?> = listOf(
                ::searchTv, ::searchMac, ::searchWin, ::searchWeb,
            )
            val deferreds = strategies.map { strategy ->
                async {
                    try { strategy(keyword) } catch (_: Exception) { null }
                }
            }
            var found: List<DanmakuCandidate>? = null
            for (deferred in deferreds) {
                val result = try { deferred.await() } catch (_: Exception) { null }
                if (result != null) {
                    found = result
                    break
                }
            }
            deferreds.forEach { it.cancel() }
            found ?: emptyList()
        }
    }

    private fun normalizeRenrenItem(item: JSONObject): DanmakuCandidate {
        val title = item.optString("title").replace(Regex("<[^>]+>"), "").replace(":", "：").trim()
        val highlights = item.optJSONObject("highlights")
        val aliases = mutableListOf<String>()
        highlights?.optString("alias")?.takeIf { it.isNotEmpty() }?.split(",")?.forEach {
            aliases.add(it.trim().replace(Regex("<[^>]+>"), ""))
        }
        highlights?.optString("original_name")?.takeIf { it.isNotEmpty() }?.let {
            val original = it.replace(Regex("<[^>]+>"), "").trim()
            if (original.isNotEmpty() && !aliases.contains(original)) aliases.add(original)
        }
        val type = item.optString("classify").ifEmpty { item.optString("cat") }.ifEmpty { "Renren" }
        return DanmakuCandidate(
            id = "renren:${item.opt("id")}",
            platform = platform,
            title = title,
            year = item.opt("year")?.toString()?.trim()?.toIntOrNull(),
            type = type,
            episodeCount = item.opt("episodeTotal")?.toString()?.toIntOrNull()?.takeIf { it > 0 },
            mediaId = item.opt("id")?.toString().orEmpty(),
            aliases = aliases,
        )
    }

    /** TV 端搜索 /qwtv/search。 */
    private suspend fun searchTv(keyword: String): List<DanmakuCandidate>? {
        val timestamp = System.currentTimeMillis()
        val path = "/qwtv/search"
        val params = mapOf("searchWord" to keyword, "num" to "30", "searchNext" to "", "well" to "match")
        val sign = generateTvSign(path, timestamp, params)
        val query = params.entries.joinToString("&") { "${it.key}=${encodeQueryComponent(it.value)}" }
        val resp = http.getJson("https://$TV_HOST$path?$query", DanmakuHttpOptions(
            timeoutMs = 5000,
            headers = tvHeaders(timestamp, sign),
        ))
        val data = resp.data ?: return null
        if (data.optString("code") != "0000") return null
        val list = data.optJSONArray("data") ?: return emptyList()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it)?.let(::normalizeRenrenItem) }
    }

    /** Mac 端搜索 /search/v5/season。 */
    private suspend fun searchMac(keyword: String): List<DanmakuCandidate>? {
        val query = buildQueryString(mapOf(
            "keywords" to keyword, "order" to "match", "search_after" to "", "size" to 20,
        ))
        val resp = http.getJson("https://$MAC_HOST/search/v5/season?$query", DanmakuHttpOptions(
            timeoutMs = 5000,
            headers = mapOf(
                "aliId" to newMacAliId(),
                "ct" to MAC_CLIENT_TYPE,
                "cv" to MAC_VERSION,
                "token" to "",
                "Accept" to "*/*",
                "User-Agent" to MAC_USER_AGENT,
            ),
        ))
        val data = resp.data ?: return null
        if (data.optString("code") != "0000") return null
        val list = data.optJSONArray("data") ?: return emptyList()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it)?.let(::normalizeRenrenItem) }
    }

    /** Win 端搜索 /search/comprehensive/precise-mixed（需展平 seasonList/fuzzySeasonList/seriesList）。 */
    private suspend fun searchWin(keyword: String): List<DanmakuCandidate>? {
        val query = buildQueryString(mapOf(
            "keywords" to keyword, "searchAfter" to "", "size" to 30,
        ))
        val resp = http.getJson("https://$WIN_HOST/search/comprehensive/precise-mixed?$query", DanmakuHttpOptions(
            timeoutMs = 5000,
            headers = mapOf(
                "aliId" to newWinAliId(),
                "ct" to WIN_CLIENT_TYPE,
                "cv" to WIN_VERSION,
                "token" to "",
                "Content-Type" to "application/json",
                "User-Agent" to WIN_USER_AGENT,
            ),
        ))
        val data = resp.data ?: return null
        if (data.optString("code") != "0000") return null
        val payload = data.optJSONObject("data") ?: return emptyList()
        val out = mutableListOf<DanmakuCandidate>()
        fun append(list: JSONArray?) {
            if (list == null) return
            for (i in 0 until list.length()) list.optJSONObject(i)?.let { out.add(normalizeRenrenItem(it)) }
        }
        append(payload.optJSONArray("seasonList"))
        append(payload.optJSONArray("fuzzySeasonList"))
        val seriesList = payload.optJSONArray("seriesList")
        if (seriesList != null) {
            for (i in 0 until seriesList.length()) {
                append(seriesList.optJSONObject(i)?.optJSONArray("seasonList"))
            }
        }
        return out
    }

    /** 网页端搜索 /m-station/search/drama（x-ca-sign 签名 + 可能耗时 aesDecode）。 */
    private suspend fun searchWeb(keyword: String): List<DanmakuCandidate>? {
        val params = mapOf(
            "keywords" to keyword, "size" to "20", "order" to "match",
            "search_after" to "", "isExecuteVipActivity" to "true",
        )
        val (sortedQuery, headers) = buildSignedWebHeaders("/m-station/search/drama", params)
        val resp = http.request("https://$WEB_HOST/m-station/search/drama?$sortedQuery", DanmakuHttpOptions(
            timeoutMs = 5000,
            headers = headers,
        ))
        if (resp.text.isEmpty()) return null
        val decoded = autoDecode(resp.text) as? JSONObject ?: return emptyList()
        val list = decoded.optJSONObject("data")?.optJSONArray("searchDramaList")
            ?: decoded.optJSONArray("searchDramaList")
            ?: return emptyList()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it)?.let(::normalizeRenrenItem) }
    }

    // ---------- 详情 & 分集 ----------

    /** 详情封装：episodeList → 分集链接；dramaInfo 补全年份/类型。 */
    private suspend fun fetchEpisodes(seriesId: String): List<DanmakuEpisodeLink> {
        var detail: JSONObject? = null
        for (strategy in listOf(
            ::detailWeb, ::detailTv, ::detailGatewayMac, ::detailGatewayWin,
        )) {
            detail = try { strategy(seriesId) } catch (_: Exception) { null }
            if (detail != null) break
        }
        detail ?: return emptyList()
        val episodeList = detail.optJSONArray("episodeList") ?: return emptyList()
        val dramaInfo = detail.optJSONObject("dramaInfo")
        val out = mutableListOf<DanmakuEpisodeLink>()
        for (i in 0 until episodeList.length()) {
            val ep = episodeList.optJSONObject(i) ?: continue
            val epSid = ep.optString("sid").trim()
            if (epSid.isEmpty()) continue
            val no = ep.opt("episodeNo")?.toString()?.toIntOrNull() ?: (i + 1)
            val title = ep.optString("title").ifEmpty { "第%02d集".format(no) }
            out.add(DanmakuEpisodeLink(
                number = no,
                title = title,
                url = "renren:$seriesId-$epSid",
            ))
        }
        // 详情补全的原始名/类型挂在第一个链接上没有通道，这里仅返回分集。
        // (dramaInfo 的 enName/year/dramaType 主要用于 danmu_api 的候选元数据补全，
        //  Kotlin 版由 DanmakuMatcher 的标题打分承担。)
        return out
    }

    override suspend fun episodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink> =
        fetchEpisodes(candidate.mediaId)

    private suspend fun requestTvApi(host: String, path: String, params: Map<String, String>): JSONObject? {
        val timestamp = System.currentTimeMillis()
        val sign = generateTvSign(path, timestamp, params)
        val query = params.entries.joinToString("&") { "${it.key}=${encodeQueryComponent(it.value)}" }
        val resp = http.getJson("https://$host$path?$query", DanmakuHttpOptions(
            timeoutMs = 5000,
            headers = tvHeaders(timestamp, sign),
        ))
        val data = resp.data ?: return null
        if ((data.optString("msg").ifEmpty { data.optString("message") }).contains("该剧暂不可播")) return null
        if (data.optString("code") != "0000") return null
        val payload = data.optJSONObject("data") ?: return null
        if (payload.optJSONArray("episodeList") == null) return null
        return payload
    }

    private suspend fun detailTv(seriesId: String): JSONObject? = requestTvApi(TV_HOST, "/qwtv/drama/details", mapOf(
        "isAgeLimit" to "false",
        "seriesId" to seriesId,
        "episodeId" to "",
        "clarity" to "HD",
        "caption" to "0",
        "hevcOpen" to "1",
    ))

    private suspend fun detailGatewayMac(seriesId: String): JSONObject? = requestTvApi(MAC_HOST, "/qwtv/drama/details", mapOf(
        "isAgeLimit" to "false",
        "seriesId" to seriesId,
        "episodeId" to "",
        "clarity" to "HD",
        "caption" to "0",
        "hevcOpen" to "1",
    ))

    private suspend fun detailGatewayWin(seriesId: String): JSONObject? = requestTvApi(WIN_HOST, "/qwtv/drama/details", mapOf(
        "isAgeLimit" to "false",
        "seriesId" to seriesId,
        "episodeId" to "",
        "clarity" to "HD",
        "caption" to "0",
        "hevcOpen" to "1",
    ))

    private suspend fun detailWeb(seriesId: String): JSONObject? {
        val params = mapOf(
            "hsdrOpen" to "0", "isAgeLimit" to "0", "dramaId" to seriesId, "hevcOpen" to "1",
        )
        val (sortedQuery, headers) = buildSignedWebHeaders("/m-station/drama/page", params)
        val resp = http.request("https://$WEB_HOST/m-station/drama/page?$sortedQuery", DanmakuHttpOptions(
            timeoutMs = 5000,
            headers = headers,
        ))
        if (resp.text.isEmpty()) return null
        val decoded = autoDecode(resp.text) as? JSONObject ?: return null
        val data = decoded.optJSONObject("data") ?: return null
        val episodeList = data.optJSONArray("episodeList") ?: return null
        if (episodeList.length() == 0) return null
        return data
    }

    // ---------- 弹幕 ----------

    override suspend fun comments(episodeUrl: String, range: DanmakuRange?): List<RawDanmakuComment> {
        val composite = episodeUrl.removePrefix("renren:").trim()
        val parts = composite.split("-", limit = 2)
        if (parts.size != 2) return emptyList()
        val seriesId = parts[0]
        val realEpisodeId = parts[1]

        // 前置广告时长：从详情接口 watchInfo 读取 startingLength / openingLength。
        var adOffsetSec = 0.0
        try {
            val detail = detailTvWithEpisode(seriesId, realEpisodeId) ?: detailWeb(seriesId)
            if (detail != null) {
                val watchInfo = detail.optJSONObject("watchInfo")
                if (watchInfo != null) {
                    val playInfo = watchInfo.optJSONObject("m3u8") ?: watchInfo.optJSONObject("tria4kPlayInfo") ?: JSONObject()
                    val starting = playInfo.opt("startingLength")?.toString()?.toIntOrNull() ?: 0
                    val opening = playInfo.opt("openingLength")?.toString()?.toIntOrNull() ?: 0
                    adOffsetSec = (if (starting > 0) starting else opening) / 1000.0
                }
            }
        } catch (_: Exception) { /* 广告时长获取失败不影响弹幕 */ }

        val tierFetchers = listOf<suspend (String) -> JSONArray?>(
            ::danmuTv,
            { epId -> danmuStandard(MAC_DANMU_HOST, epId, mapOf(
                "User-Agent" to MAC_USER_AGENT, "Accept" to "*/*",
            )) },
            { epId -> danmuStandard(WIN_DANMU_HOST, epId, mapOf(
                "User-Agent" to WIN_USER_AGENT,
            )) },
            { epId -> danmuStandard(WEB_DANMU_HOST, epId, mapOf(
                "Accept" to "application/json",
                "Origin" to WEB_ORIGIN,
                "Referer" to "$WEB_ORIGIN/",
            )) },
        )
        for (fetcher in tierFetchers) {
            val list = try { fetcher(realEpisodeId) } catch (_: Exception) { null } ?: continue
            return parseRenrenComments(list, adOffsetSec)
        }
        return emptyList()
    }

    private suspend fun danmuTv(realEpisodeId: String): JSONArray? {
        val timestamp = System.currentTimeMillis()
        val path = "/v1/produce/danmu/EPISODE/$realEpisodeId"
        val sign = generateTvSign(path, timestamp, emptyMap())
        val resp = http.request("https://$TV_DANMU_HOST$path", DanmakuHttpOptions(
            timeoutMs = 6000,
            headers = tvHeaders(timestamp, sign),
        ))
        return parseDanmuListResponse(resp.status, resp.text)
    }

    private suspend fun danmuStandard(host: String, realEpisodeId: String, headers: Map<String, String>): JSONArray? {
        val resp = http.request("https://$host/v1/produce/danmu/EPISODE/$realEpisodeId", DanmakuHttpOptions(
            timeoutMs = 6000,
            headers = headers,
        ))
        return parseDanmuListResponse(resp.status, resp.text)
    }

    /** 弹幕响应：数组 / {data:[...]}；404 + Document not found = 该集确实无弹幕（返回空数组）。 */
    private suspend fun parseDanmuListResponse(status: Int, text: String): JSONArray? {
        if (status == 404) {
            val payload = runCatching { JSONObject(text) }.getOrNull()
            return if (payload?.optString("error") == "Document not found") JSONArray() else null
        }
        if (status !in 200..299 || text.isEmpty()) return null
        val decoded = autoDecode(text) ?: return null
        return when {
            decoded is JSONArray -> decoded
            decoded is JSONObject && decoded.opt("data") is JSONArray -> decoded.optJSONArray("data")
            else -> JSONArray()
        }
    }

    /**
     * 人人视频响应可能是 AES-128-ECB base64 密文（对应 danmu_api 的 autoDecode）。
     * 先按 JSON 解析，失败则尝试 AES 解密。
     */
    private suspend fun detailTvWithEpisode(seriesId: String, episodeId: String): JSONObject? =
        requestTvApi(TV_HOST, "/qwtv/drama/details", mapOf(
            "isAgeLimit" to "false",
            "seriesId" to seriesId,
            "episodeId" to episodeId,
            "clarity" to "HD",
            "caption" to "0",
            "hevcOpen" to "1",
        ))

    companion object {
        private const val AES_KEY = "3b744389882a4067"

        /** TV 端 md5 业务签名（对应 generateSign），供单测验证。 */
        internal fun renrenTvSign(path: String, timestamp: Long, params: Map<String, String>): String {
            val sorted = params.toSortedMap().entries.joinToString("") { (k, v) -> "$k$v" }
            return CryptoSupport.md5("$path" + "t" + timestamp + sorted + TV_SECRET_KEY)
        }

        /** 人人视频响应可能是 AES-128-ECB base64 密文（对应 autoDecode），供单测验证。 */
        internal fun autoDecode(text: String): Any? {
            val trimmed = text.trim()
            runCatching { return JSONObject(trimmed) }
            runCatching { return JSONArray(trimmed) }
            return runCatching {
                val cipher = CryptoSupport.base64Decode(trimmed)
                val plain = CryptoSupport.aesEcbDecryptPkcs7(cipher, AES_KEY.toByteArray(Charsets.UTF_8))
                val plainText = String(plain, Charsets.UTF_8)
                runCatching { JSONObject(plainText) }.getOrElse { JSONArray(plainText) }
            }.getOrNull()
        }

        /** p 字段解析：timestamp,mode,size,color,... + 广告偏移，供单测验证。 */
        internal fun parseRenrenComments(list: JSONArray, adOffsetSec: Double): List<RawDanmakuComment> {
            val out = mutableListOf<RawDanmakuComment>()
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val text = (item.optString("d").ifEmpty { item.optString("content") }).trim()
                if (text.isEmpty()) continue
                val p = item.optString("p")
                if (p.isEmpty()) continue
                val parts = p.split(",")
                if (parts.size < 4) continue
                val timestamp = parts[0].toDoubleOrNull() ?: 0.0
                val mode = parts[1].trim().toIntOrNull()?.let { com.api.danmaku.normalizeMode(it) } ?: 1
                val color = parts[3].trim().toIntOrNull()?.takeIf { it in 0..0xFFFFFF } ?: 0xFFFFFF
                val t = timestamp - adOffsetSec
                if (t < 0) continue
                out.add(RawDanmakuComment(time = t, mode = mode, color = color, text = text))
            }
            return out
        }

        // TV 端
        private const val TV_HOST = "api.gorafie.com"
        private const val TV_DANMU_HOST = "static-dm.qwdjapp.com"
        private const val TV_VERSION = "1.2.2"
        private const val TV_USER_AGENT = "okhttp/3.12.13"
        private const val TV_CLIENT_TYPE = "android_qwtv_RRSP"
        private const val TV_PKT = "rrmj"
        private const val TV_SECRET_KEY = "cf65GPholnICgyw1xbrpA79XVkizOdMq"
        private const val TV_DEVICE_ID = "tWEtIN7JG2DTDkBBigvj6A%3D%3D"

        // Mac 端
        private const val MAC_HOST = "api.cluuid.cn"
        private const val MAC_DANMU_HOST = "static-dm.lequkeji.com"
        private const val MAC_VERSION = "1.2.3"
        private const val MAC_USER_AGENT =
            "%E4%BA%BA%E4%BA%BA%E8%A7%86%E9%A2%91%20for%20Mac/1.0 CFNetwork/3860.600.21 Darwin/25.5.0"
        private const val MAC_CLIENT_TYPE = "mac_rrsp"

        // Win 端
        private const val WIN_HOST = "api.pleasfun.com"
        private const val WIN_DANMU_HOST = "static-dm.lequkeji.com"
        private const val WIN_VERSION = "1.24.2"
        private const val WIN_USER_AGENT = "Boost.Beast/351"
        private const val WIN_CLIENT_TYPE = "win_rrsp_gw"

        // Web 端
        private const val WEB_HOST = "api.yichengwlkj.com"
        private const val WEB_DANMU_HOST = "static-dm.yichengwlkj.com"
        private const val WEB_CLIENT_TYPE = "web_pc"
        private const val WEB_CLIENT_VERSION = "1.0.0"
        private const val WEB_ORIGIN = "https://rrsp.com.cn"
        private const val WEB_SIGN_SECRET = "ES513W0B1CsdUrR13Qk5EgDAKPeeKZY"
    }
}
