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
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/**
 * 埋堆堆弹幕源，移植自 huangxd-/danmu_api/sources/maiduidui.js。
 *
 * 协议逆向自埋堆堆 Android 5.8.71：mob 域 App 签名 POST（MD5 私钥签名）为主通道，
 * www 网页搜索接口为搜索兜底（按出口 IP 限流，403 后熔断 90 秒）。
 * deviceNum 为上游风控唯一开关：进程内复用随机生成号，msgType=1001 时自动换号重试一次。
 *
 * 流程：搜索（App native → 网页兜底）→ listVodSactions 分集（30 分钟缓存）→
 * vodBarrage396 按 60s 窗口拉取弹幕（uuid 去重）。
 */
class MaiduiduiSource(private val http: DanmakuHttpClient) : DanmakuSource {
    override val platform = DanmakuPlatform.MAIDUIDUI

    // ---------------- 签名与信封 ----------------

    /** App 接口统一 POST：msgType=1001（deviceNum 被拉黑）时换号重试一次。 */
    private suspend fun postApp(urlSuffix: String, dataBody: JSONObject, timeoutMs: Long = 8000): JSONObject? {
        for (attempt in 0 until 2) {
            val payload = buildAppEnvelope(urlSuffix, dataBody, deviceNum(), System.currentTimeMillis())
            val res = try {
                http.request(
                    "$DOMAIN$urlSuffix",
                    DanmakuHttpOptions(
                        method = "POST",
                        body = payload.toString(),
                        timeoutMs = timeoutMs,
                        headers = mapOf(
                            "user-agent" to APP_USER_AGENT,
                            "Content-Type" to "application/json",
                            "version" to APP_VERSION,
                            "Referer" to "mdd",
                        ),
                    ),
                )
            } catch (_: Exception) {
                return null
            }
            if (res.status !in 200..299 || res.text.isEmpty()) return null
            val data = try {
                JSONObject(res.text)
            } catch (_: Exception) {
                return null
            }
            if (msgTypeOf(data) == 1001 && attempt == 0) {
                rotateDevice()
                continue
            }
            return data
        }
        return null
    }

    // ---------------- 搜索 ----------------

    override suspend fun search(keyword: String): List<DanmakuCandidate> {
        return try {
            searchNative(keyword) ?: searchWeb(keyword) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 原生 App 搜索：/searchApi/search/getAllSearchResult4820.action。 */
    private suspend fun searchNative(keyword: String): List<DanmakuCandidate>? {
        val urlSuffix = "/searchApi/search/getAllSearchResult4820.action"
        val data = postApp(urlSuffix, JSONObject(mapOf("keyWord" to keyword))) ?: return null
        if (msgTypeOf(data) != 0) return null
        val groups = data.optJSONArray("data") ?: return null
        val out = mutableListOf<DanmakuCandidate>()
        for (i in 0 until groups.length()) {
            val group = groups.optJSONObject(i) ?: continue
            mapSearchItems(group.optJSONArray("vodList"), out)
        }
        return out.ifEmpty { null }
    }

    /** 网页搜索兜底：/oweApi/search/searchAllResultNew，按 IP 限流。 */
    private suspend fun searchWeb(keyword: String): List<DanmakuCandidate>? {
        if (System.currentTimeMillis() < webSearchCooldownUntil.get()) return null
        val time = System.currentTimeMillis()
        val raw = "time:$time|privateKey:$WEB_SEARCH_KEY|data:keyWord=$keyword&"
        val payload = JSONObject(
            mapOf(
                "time" to time,
                "sign" to CryptoSupport.md5(raw),
                "data" to JSONObject(mapOf("keyWord" to keyword)),
                "reqEncrypt" to 0,
                "respEncrypt" to 0,
            ),
        )
        val headers = mapOf(
            "Accept" to "application/json, text/plain, */*",
            "Accept-Language" to "zh-CN,zh;q=0.9",
            "Cache-Control" to "no-cache",
            "Content-Type" to "application/json",
            "Origin" to WEB_SEARCH_ORIGIN,
            "Pragma" to "no-cache",
            "Referer" to "$WEB_SEARCH_ORIGIN/search?q=${java.net.URLEncoder.encode(keyword, "UTF-8")}",
            "User-Agent" to WEB_SEARCH_USER_AGENT,
        )
        var data: JSONObject? = null
        for (attempt in 0 until SEARCH_EMPTY_RETRY_DELAYS_MS.size + 1) {
            if (attempt > 0) delay(SEARCH_EMPTY_RETRY_DELAYS_MS[attempt - 1])
            val res = try {
                http.request(
                    WEB_SEARCH_URL,
                    DanmakuHttpOptions(method = "POST", body = payload.toString(), timeoutMs = 8000, headers = headers),
                )
            } catch (_: Exception) {
                return null
            }
            if (res.status == 403) {
                // 按出口 IP 限流：立即熔断 90 秒
                webSearchCooldownUntil.set(System.currentTimeMillis() + WEB_SEARCH_COOLDOWN_MS)
                return null
            }
            if (res.status !in 200..299 || res.text.isEmpty()) return null
            data = try {
                JSONObject(res.text)
            } catch (_: Exception) {
                return null
            }
            if (msgTypeOf(data) != 0) return null
            val resultList = data.optJSONObject("data")?.optJSONArray("searchResultList")
                ?: return null
            val hasItems = (0 until resultList.length()).any { i ->
                val typeItem = resultList.optJSONObject(i)
                val rd = typeItem?.optJSONArray("resultData")
                rd != null && rd.length() > 0
            }
            if (hasItems) {
                val out = mutableListOf<DanmakuCandidate>()
                for (i in 0 until resultList.length()) {
                    val typeItem = resultList.optJSONObject(i) ?: continue
                    mapSearchItems(typeItem.optJSONArray("resultData"), out)
                }
                return out.ifEmpty { null }
            }
        }
        return null
    }

    /** 搜索条目（原生 vodList / 网页 resultData 同构）映射为候选：仅保留剧集/电影/综艺。 */
    private fun mapSearchItems(vodList: JSONArray?, out: MutableList<DanmakuCandidate>) {
        if (vodList == null) return
        for (i in 0 until vodList.length()) {
            val vod = vodList.optJSONObject(i) ?: continue
            val name = vod.optString("name").trim()
            val uuid = vod.optString("uuid").trim()
            if (name.isEmpty() || uuid.isEmpty()) continue
            val vodTypeRaw = vod.opt("vodType") ?: continue
            val vodType = when (vodTypeRaw) {
                is Number -> vodTypeRaw.toInt()
                is String -> vodTypeRaw.trim().takeIf { it.isNotEmpty() }?.toIntOrNull() ?: continue
                else -> continue
            }
            val type = VOD_TYPE_MAP[vodType] ?: continue
            val yearText = vod.optString("yearName").trim()
            out.add(DanmakuCandidate(
                id = "maiduidui:$uuid",
                platform = platform,
                title = name,
                year = yearText.takeIf { it.matches(Regex("\\d{4}")) }?.toIntOrNull(),
                type = type,
                mediaId = uuid,
            ))
        }
    }

    // ---------------- 分集 ----------------

    override suspend fun episodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink> {
        val sactions = fetchSactions(candidate.mediaId) ?: return emptyList()
        val out = mutableListOf<DanmakuEpisodeLink>()
        for (i in 0 until sactions.length()) {
            val ep = sactions.optJSONObject(i) ?: continue
            val uuid = ep.optString("uuid").trim()
            if (uuid.isEmpty()) continue
            val title = ep.optString("name").trim().ifEmpty { "第${i + 1}集" }
            out.add(DanmakuEpisodeLink(
                number = i + 1,
                title = title,
                url = "mdd:${candidate.mediaId}:$uuid",
            ))
        }
        return out
    }

    /** 分集列表（30 分钟缓存）：getEpisodes 与 comments 的时长查询共用。 */
    private suspend fun fetchSactions(vodUuid: String): JSONArray? {
        val cached = episodesCache[vodUuid]
        if (cached != null && System.currentTimeMillis() - cached.first < EPISODES_CACHE_TTL_MS) {
            return cached.second
        }
        val data = postApp(
            "/api/vod/listVodSactions.action",
            JSONObject(mapOf("hasIntroduction" to 0, "vodUuid" to vodUuid)),
        ) ?: return null
        if (msgTypeOf(data) != 0) return null
        val sactions = data.optJSONArray("data") ?: return null
        if (sactions.length() > 0) {
            episodesCache[vodUuid] = System.currentTimeMillis() to sactions
        }
        return sactions
    }

    // ---------------- 弹幕 ----------------

    override suspend fun comments(episodeUrl: String, range: DanmakuRange?): List<RawDanmakuComment> {
        val parts = episodeUrl.removePrefix("mdd:").split(":")
        if (parts.size < 2) return emptyList()
        val vodUuid = parts[0].trim()
        val sactionUuid = parts[1].trim()
        if (vodUuid.isEmpty() || sactionUuid.isEmpty()) return emptyList()
        return try {
            val sactions = fetchSactions(vodUuid)
            val duration = sactions?.let { arr ->
                for (i in 0 until arr.length()) {
                    val ep = arr.optJSONObject(i) ?: continue
                    if (ep.optString("uuid") == sactionUuid) {
                        return@let when (val d = ep.opt("duration")) {
                            is Number -> d.toDouble()
                            is String -> d.toDoubleOrNull() ?: 0.0
                            else -> 0.0
                        }
                    }
                }
                0.0
            } ?: 0.0
            if (duration <= 0) return emptyList()
            val segments = segmentIndices(ceil(duration / 60.0).toInt(), 60_000L, range)
            val chunks = runPool(segments, 4) { segStart, _ ->
                fetchDanmuSegment(vodUuid, sactionUuid, segStart * 60)
            }
            // 60s 窗口 [times-4, times+55] 存在 4 秒重叠，按 uuid 去重
            val seenUuid = mutableSetOf<String>()
            chunks.filterNotNull().flatten().filter { item ->
                val key = item.third
                if (key.isEmpty()) true else seenUuid.add(key)
            }.map { it.second }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun fetchDanmuSegment(
        vodUuid: String,
        sactionUuid: String,
        times: Int,
    ): List<Triple<Int, RawDanmakuComment, String>> {
        return try {
            val data = postApp(
                "/api/barrage/vodBarrage396.action",
                JSONObject(
                    mapOf(
                        "sactionUuid" to sactionUuid,
                        "times" to times,
                        "vodUuid" to vodUuid,
                    ),
                ),
            ) ?: return emptyList()
            if (msgTypeOf(data) != 0) return emptyList()
            val arr = data.optJSONArray("data") ?: return emptyList()
            val out = mutableListOf<Triple<Int, RawDanmakuComment, String>>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val barrageList = item.optJSONArray("barrageList") ?: continue
                out.addAll(parseBarrageList(barrageList))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    companion object {
        private const val DOMAIN = "https://mob.mddcloud.com.cn"
        private const val APP_VERSION = "5.8.71"
        private const val APP_PRIVATE_KEY =
            "e1be6b4cf4021b3d181170d1879a530a9e4130b69032144d5568abfd6cd6c1c2"
        private const val APP_USER_AGENT = "Mdd/$APP_VERSION (Android+34+)"
        private const val WEB_SEARCH_URL = "https://www.mddcloud.com.cn/oweApi/search/searchAllResultNew"
        private const val WEB_SEARCH_KEY =
            "8a4af424bd714be5b2baacbe3cf5bbbe0131effeb92e99356ef1662884558f28"
        private const val WEB_SEARCH_ORIGIN = "https://www.mddcloud.com.cn"
        private const val WEB_SEARCH_USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
        // JS 原版为空结果风控设计了 [1000, 2500, 5000, 8000] 四轮退避（合计 16.5s），
        // 但该重试挂在默认搜索路径上会拖慢所有无埋堆堆资源的剧集搜索，这里压缩为一次快速重试。
        private val SEARCH_EMPTY_RETRY_DELAYS_MS = longArrayOf(600)
        private const val WEB_SEARCH_COOLDOWN_MS = 90_000L
        private const val EPISODES_CACHE_TTL_MS = 30 * 60_000L

        /** vodType 数字到类型名：0=剧集 1=电影 2=综艺；3(短视频/花絮)等过滤。 */
        private val VOD_TYPE_MAP = mapOf(0 to "剧集", 1 to "电影", 2 to "综艺")

        // 进程内复用的设备号（真机为设备标识 MD5 大写 32 位 hex）
        private val deviceNumRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
        private val webSearchCooldownUntil = AtomicLong(0)
        private val episodesCache = ConcurrentHashMap<String, Pair<Long, JSONArray>>()

        @Synchronized
        private fun deviceNum(): String {
            deviceNumRef.get()?.let { return it }
            val generated = generateDeviceNum()
            deviceNumRef.set(generated)
            return generated
        }

        @Synchronized
        private fun rotateDevice() {
            deviceNumRef.set(generateDeviceNum())
        }

        private fun generateDeviceNum(): String {
            val bytes = CryptoSupport.randomBytes(16)
            return bytes.joinToString("") { "%02X".format(it) }
        }

        private fun msgTypeOf(data: JSONObject): Int = when (val v = data.opt("msgType")) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull() ?: -1
            else -> -1
        }

        /** data 按 key 字母序拼接（不 URL 编码），与真机签名串一致。 */
        internal fun buildQueryStringRaw(body: JSONObject): String {
            val sorted = body.keys().asSequence().toSortedSet()
            return sorted.joinToString("&") { key -> "$key=${body.opt(key)}" }
        }

        /** 构造带 MD5 签名的 App 请求信封。 */
        internal fun buildAppEnvelope(urlSuffix: String, dataBody: JSONObject, deviceNum: String, time: Long): JSONObject {
            val raw = "os:Android|version:$APP_VERSION|action:$urlSuffix" +
                "|time:$time|appToken:|privateKey:$APP_PRIVATE_KEY" +
                "|data:${buildQueryStringRaw(dataBody)}&"
            return JSONObject(
                mapOf(
                    "channel" to "1000",
                    "data" to dataBody,
                    "deviceNum" to deviceNum,
                    "deviceType" to 0,
                    "jsonSign" to 0,
                    "os" to "Android",
                    "sign" to CryptoSupport.md5(raw),
                    "sourceVersion" to 0,
                    "terminalType" to "APP",
                    "thirdStatus" to 0,
                    "time" to time,
                    "version" to APP_VERSION,
                    "visitorStatus" to 0,
                ),
            )
        }

        /** 解析 barrageList 条目：Triple(顺序, 弹幕, uuid 去重键)。 */
        fun parseBarrageList(barrageList: JSONArray?): List<Triple<Int, RawDanmakuComment, String>> {
            if (barrageList == null) return emptyList()
            val out = mutableListOf<Triple<Int, RawDanmakuComment, String>>()
            for (i in 0 until barrageList.length()) {
                val item = barrageList.optJSONObject(i) ?: continue
                val text = item.optString("content").trim()
                if (text.isEmpty()) continue
                val times = item.opt("times")?.toString()?.toDoubleOrNull() ?: continue
                if (times.isNaN() || times < 0) continue
                val uuid = item.opt("uuid")?.toString() ?: ""
                out.add(Triple(
                    i,
                    RawDanmakuComment(
                        time = times,
                        mode = 1,
                        color = parseColorInt(item.optString("color")),
                        text = text,
                        likes = 0,
                    ),
                    uuid,
                ))
            }
            return out
        }
    }
}
