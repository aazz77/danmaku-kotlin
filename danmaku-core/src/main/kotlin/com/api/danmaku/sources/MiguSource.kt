package com.api.danmaku.sources

import com.api.danmaku.DanmakuCandidate
import com.api.danmaku.DanmakuEpisodeLink
import com.api.danmaku.DanmakuHttpClient
import com.api.danmaku.DanmakuHttpOptions
import com.api.danmaku.DanmakuPlatform
import com.api.danmaku.DanmakuRange
import com.api.danmaku.RawDanmakuComment
import com.api.danmaku.runPool
import com.api.danmaku.segmentIndices
import com.api.danmaku.timeToSeconds
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil

/**
 * 咪咕视频弹幕源，移植自 huangxd-/danmu_api/sources/migu.js。
 *
 * 流程：open-search POST 搜索 → content-info 详情展开分集 →
 * 按 30s 分片请求 barrage v2 列表（AES-256-ECB 解密）。
 */
class MiguSource(private val http: DanmakuHttpClient) : DanmakuSource {
    override val platform = DanmakuPlatform.MIGU

    override suspend fun search(keyword: String): List<DanmakuCandidate> {
        return try {
            val payload = JSONObject(
                mapOf(
                    "appVersion" to "6.1.1.00",
                    "ct" to 101,
                    "isCorrectWord" to 1,
                    "k" to keyword,
                    "mediaSource" to 9000000,
                    "packId" to MIGU_PACK_ID,
                    "pageIdx" to 1,
                    "pageSize" to 20,
                    "sid" to MIGU_SID,
                    "copyrightTerminal" to 3,
                    "searchScene" to 2,
                    "uiVersion" to "A3.26.0",
                ),
            )
            val data = http.postJson(
                "https://jadeite.migu.cn/search/v3/open-search",
                payload.toString(),
                DanmakuHttpOptions(
                    timeoutMs = 8000,
                    headers = mapOf(
                        "Accept-Language" to "zh-CN,zh;q=0.9",
                        "Origin" to "https://www.miguvideo.com",
                        "Referer" to "https://www.miguvideo.com/",
                        "appId" to "miguvideo",
                        "terminalId" to "www",
                    ),
                ),
            ).data ?: return emptyList()
            val contentList = data.optJSONObject("body")?.optJSONArray("contentInfoList") ?: return emptyList()
            val results = mutableListOf<DanmakuCandidate>()
            val seen = mutableSetOf<String>()
            fun isTruthy(value: Any?): Boolean = when (value) {
                is Boolean -> value
                is Number -> value.toDouble() != 0.0
                is String -> value == "1" || value.equals("true", ignoreCase = true)
                else -> false
            }
            fun collect(asset: JSONObject?) {
                if (asset == null || !isTruthy(asset.opt("isLong"))) return
                val epId = asset.optJSONObject("extraData")?.optJSONArray("episodes")?.optString(0)?.takeIf { it.isNotEmpty() }
                    ?: asset.opt("pID")?.toString()
                    ?: return
                if (epId.isEmpty() || !seen.add(epId)) return
                val title = asset.optString("name").trim()
                if (title.isEmpty()) return
                val yearText = asset.opt("year")?.toString()?.trim().orEmpty()
                results.add(DanmakuCandidate(
                    id = "migu:$epId",
                    platform = platform,
                    title = title,
                    year = yearText.takeIf { Regex("[12][890]\\d\\d").matches(it) }?.toIntOrNull(),
                    type = asset.optString("contDisplayName").ifEmpty { null },
                    mediaId = epId,
                ))
            }
            for (i in 0 until contentList.length()) {
                val block = contentList.optJSONObject(i) ?: continue
                collect(block.optJSONObject("shortMediaAsset"))
                val cluster = block.optJSONObject("mediaClusterInfo")?.optJSONArray("mediaAssetList")
                if (cluster != null) {
                    for (j in 0 until cluster.length()) collect(cluster.optJSONObject(j))
                }
            }
            results
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun episodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink> =
        fetchEpisodes(candidate.mediaId)

    private suspend fun fetchEpisodes(itemId: String): List<DanmakuEpisodeLink> {
        return try {
            val data = http.getJson(
                "https://v3-sc.miguvideo.com/program/v4/cont/content-info/$itemId/1",
                DanmakuHttpOptions(timeoutMs = 8000),
            ).data?.optJSONObject("body")?.optJSONObject("data") ?: return emptyList()
            val datas = data.optJSONArray("datas")
            if (datas != null) {
                val out = mutableListOf<DanmakuEpisodeLink>()
                for (i in 0 until datas.length()) {
                    val ep = datas.optJSONObject(i) ?: continue
                    val pId = ep.opt("pID")?.toString() ?: continue
                    if (pId.isEmpty()) continue
                    out.add(DanmakuEpisodeLink(
                        number = i + 1,
                        title = ep.optString("name").ifEmpty { "第${i + 1}集" },
                        url = "migu:$pId",
                    ))
                }
                out
            } else {
                val pId = data.optJSONObject("playing")?.opt("pID")?.toString().orEmpty()
                if (pId.isEmpty()) emptyList()
                else listOf(DanmakuEpisodeLink(number = 1, title = data.optString("name").ifEmpty { "正片" }, url = "migu:$pId"))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun comments(episodeUrl: String, range: DanmakuRange?): List<RawDanmakuComment> {
        val itemId = episodeUrl.removePrefix("migu:").trim()
        if (itemId.isEmpty()) return emptyList()
        return try {
            val detail = http.getJson(
                "https://v3-sc.miguvideo.com/program/v4/cont/content-info/$itemId/1",
                DanmakuHttpOptions(timeoutMs = 8000),
            ).data?.optJSONObject("body")?.optJSONObject("data")
            val durationSec = detail?.let {
                val raw = it.optJSONObject("playing")?.opt("duration")
                when (raw) {
                    is Number -> raw.toDouble()
                    is String -> if (raw.toDoubleOrNull() != null && raw.contains(".")) raw.toDoubleOrNull() else timeToSeconds(raw)
                    else -> 0.0
                }
            } ?: 0.0
            if (durationSec <= 0) return emptyList()
            val epsId = detail?.opt("epsID")?.toString()?.takeIf { it.isNotEmpty() && it != "null" } ?: itemId

            val segments = segmentIndices(ceil(durationSec / 30.0).toInt(), 30_000L, range)
            val urls = segments.map { i ->
                val start = i * 30
                val end = minOf(start + 30, ceil(durationSec).toInt())
                "https://webapi.miguvideo.com/gateway/live_barrage/videox/barrage/v2/list/$epsId/$itemId/$start/$end/020"
            }
            val chunks = runPool(urls, 6) { url, _ ->
                try {
                    val res = http.request(url, DanmakuHttpOptions(
                        timeoutMs = 6000,
                        headers = mapOf("appCode" to "migu_pc_tv"),
                    ))
                    if (res.status !in 200..299 || res.text.isEmpty()) return@runPool emptyList<RawDanmakuComment>()
                    val decrypted = MiguCipher.decryptSegment(res.text)
                    val result = JSONObject(decrypted).optJSONObject("body")?.optJSONArray("result")
                    parseMiguItems(result)
                } catch (_: Exception) {
                    emptyList()
                }
            }
            chunks.filterNotNull().flatten()
        } catch (_: Exception) {
            emptyList()
        }
    }

    companion object {
        private const val MIGU_PACK_ID =
            "1002581,1002601,1003861,1003862,1003863,1003864,1003865,1003866,1004041,1004121,1004261,1004262,1004281,1004321,1004262,1004281,1004322,1004261,1004421,1004422,1002781,1004301,1004641,1004761,1005061,1005261,1005301,1005321,1005361,1005362,1005341,1005342,1005521,1005722,1005721,1015749,1015761,1015760,1015762,1015763,1015768,1015786,1015790,1015812,1015813,1015814,1015815,1015816,1015817,1015820,1015819,1015821"
        private const val MIGU_SID =
            "1X4A395AL3XS3UV5MT8PQ1L5JUYK6KFM8VKDSDD48S5Y7YX5WY1MOUHRT6512988"
        private const val BASE64_PATTERN = "^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$"

        fun parseMiguItems(list: JSONArray?): List<RawDanmakuComment> {
            if (list == null) return emptyList()
            val out = mutableListOf<RawDanmakuComment>()
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val text = item.optString("msg").trim()
                if (text.isEmpty()) continue
                val time = item.opt("playtime")?.toString()?.toDoubleOrNull() ?: continue
                if (time.isNaN() || time < 0) continue
                out.add(RawDanmakuComment(
                    time = time,
                    mode = 1,
                    color = com.api.danmaku.parseColorInt(item.optString("textcolor")),
                    text = text,
                    likes = item.opt("praiseCount")?.toString()?.toIntOrNull() ?: 0,
                ))
            }
            return out
        }

        fun isBase64(text: String): Boolean =
            text.length % 4 == 0 && Regex(BASE64_PATTERN).matches(text)
    }
}

/** 咪咕弹幕网关 AES 解密，移植自 danmu_api/utils/migu-util.js。 */
internal object MiguCipher {
    private const val DEFAULT_GATEWAY_KEY = "vwwLu7e6ug4HAQMAug8CsA8HD7oHDwuxAg4HAQG6DLA="
    private val KEY_NIBBLE_SUBSTITUTION = intArrayOf(3, 5, 7, 0, 15, 10, 13, 1, 11, 14, 4, 6, 9, 12, 8, 2)

    private fun deriveGatewayKey(encodedKey: String): ByteArray {
        val sourceKey = CryptoSupport.base64Decode(encodedKey.trim())
        require(sourceKey.size == 32) { "Error Key" }
        val key = ByteArray(sourceKey.size)
        for (i in sourceKey.indices) {
            val value = sourceKey[i].toInt() and 0xFF
            key[i] = (((KEY_NIBBLE_SUBSTITUTION[value ushr 4] shl 4)
                or KEY_NIBBLE_SUBSTITUTION[value and 0x0f]).toByte())
        }
        return key
    }

    /** 解密咪咕弹幕分片（AES-256-ECB + PKCS7），返回解密后的 JSON 文本。 */
    fun decryptSegment(encrypted: String): String {
        val compact = encrypted.replace(Regex("\\s+"), "")
        val cipherBytes = CryptoSupport.base64Decode(compact)
        require(cipherBytes.isNotEmpty() && cipherBytes.size % 16 == 0) { "Error decrypting cipher text 2" }
        val decrypted = CryptoSupport.aesEcbDecryptPkcs7(cipherBytes, deriveGatewayKey(DEFAULT_GATEWAY_KEY))
        return String(decrypted, Charsets.UTF_8)
    }
}
