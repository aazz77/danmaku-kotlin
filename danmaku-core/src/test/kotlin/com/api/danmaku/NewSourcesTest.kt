package com.api.danmaku

import com.api.danmaku.sources.CryptoSupport
import com.api.danmaku.sources.HanjutvSource
import com.api.danmaku.sources.LetvSource
import com.api.danmaku.sources.MaiduiduiSource
import com.api.danmaku.sources.MiguCipher
import com.api.danmaku.sources.MiguSource
import com.api.danmaku.sources.RenrenSource
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class NewSourcesTest {
    // ---------- 咪咕 ----------

    private fun deriveMiguKey(encodedKey: String): ByteArray {
        val substitution = intArrayOf(3, 5, 7, 0, 15, 10, 13, 1, 11, 14, 4, 6, 9, 12, 8, 2)
        val source = java.util.Base64.getDecoder().decode(encodedKey)
        require(source.size == 32)
        return ByteArray(source.size) { i ->
            val v = source[i].toInt() and 0xFF
            ((substitution[v ushr 4] shl 4) or substitution[v and 0x0f]).toByte()
        }
    }

    private fun encryptMiguSegment(json: String): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(deriveMiguKey(
            "vwwLu7e6ug4HAQMAug8CsA8HD7oHDwuxAg4HAQG6DLA="), "AES"))
        return java.util.Base64.getEncoder().encodeToString(cipher.doFinal(json.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun `migu decrypts segment payload and parses comments`() {
        val payload = JSONObject().apply {
            put("body", JSONObject().apply {
                put("result", JSONArray().apply {
                    put(JSONObject().apply {
                        put("cid", "c1")
                        put("playtime", "12.34")
                        put("msg", "前菜有点咸")
                        put("textcolor", "#FF8800")
                        put("praiseCount", 5)
                    })
                })
            })
        }
        val encrypted = encryptMiguSegment(payload.toString())
        val decrypted = MiguCipher.decryptSegment(encrypted)
        val result = JSONObject(decrypted).optJSONObject("body")!!.optJSONArray("result")!!
        val comments = MiguSource.parseMiguItems(result)
        assertEquals(1, comments.size)
        assertEquals(12.34, comments[0].time, 1e-9)
        assertEquals("前菜有点咸", comments[0].text)
        assertEquals(0xFF8800, comments[0].color)
        assertEquals(5, comments[0].likes)
    }

    @Test
    fun `migu parse skips malformed items`() {
        val items = JSONArray().apply {
            put(JSONObject().apply { put("msg", "无时间") })
            put(JSONObject().apply { put("playtime", "3.5"); put("msg", "") })
            put(JSONObject().apply { put("playtime", "4.5"); put("msg", "有效弹幕"); put("textcolor", "invalid") })
        }
        val comments = MiguSource.parseMiguItems(items)
        assertEquals(1, comments.size)
        assertEquals("有效弹幕", comments[0].text)
        assertEquals(0xFFFFFF, comments[0].color)
    }

    // ---------- 人人视频 ----------

    @Test
    fun `renren tv sign is a stable md5`() {
        // 签名串固定可复算：md5("/qwtv/search" + "t" + ts + 排序参数 + secret)
        val sign = RenrenSource.renrenTvSign("/qwtv/search", 1700000000000L, mapOf(
            "searchWord" to "蜡笔小新", "num" to "30", "searchNext" to "", "well" to "match",
        ))
        assertEquals(32, sign.length)
        // 同参数不同顺序结果一致（排序）
        val sign2 = RenrenSource.renrenTvSign("/qwtv/search", 1700000000000L, mapOf(
            "well" to "match", "num" to "30", "searchNext" to "", "searchWord" to "蜡笔小新",
        ))
        assertEquals(sign, sign2)
    }

    @Test
    fun `renren autoDecode handles plain and encrypted payloads`() {
        val plain = JSONObject().apply { put("code", "0000"); put("data", 1) }.toString()
        val decoded = RenrenSource.autoDecode(plain)
        assertTrue(decoded is JSONObject)
        assertEquals("0000", (decoded as JSONObject).optString("code"))

        val key = "3b744389882a4067".toByteArray(Charsets.UTF_8)
        val encrypt = Cipher.getInstance("AES/ECB/PKCS5Padding")
        encrypt.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        val encrypted = java.util.Base64.getEncoder().encodeToString(
            encrypt.doFinal("""{"code":"0000","encrypted":true}""".toByteArray(Charsets.UTF_8)))
        val decodedEnc = RenrenSource.autoDecode(encrypted)
        assertTrue(decodedEnc is JSONObject)
        assertTrue((decodedEnc as JSONObject).optBoolean("encrypted"))
    }

    @Test
    fun `renren comment parser applies ad offset and drops negatives`() {
        val list = JSONArray().apply {
            put(JSONObject().apply {
                put("d", "广告后第一条")
                put("p", "10.00,1,25,16777215,0,0,uid,cid1")
            })
            put(JSONObject().apply {
                put("content", "会被偏移剔除")
                put("p", "3.00,4,25,65280,0,0,uid,cid2")
            })
            put(JSONObject().apply {
                put("d", "无效p")
                put("p", "bad")
            })
        }
        val comments = RenrenSource.parseRenrenComments(list, 5.0)
        assertEquals(1, comments.size)
        assertEquals(5.0, comments[0].time, 1e-9)
        assertEquals(1, comments[0].mode)
        assertEquals(16777215, comments[0].color)
        assertEquals("广告后第一条", comments[0].text)
    }

    // ---------- 韩剧TV ----------

    @Test
    fun `hanjutv encrypted payload round trip`() {
        val source = HanjutvSource(DanmakuHttpClient())
        val uid = "TestUid0123456789AB"
        val ts = "1700000000"
        val key = CryptoSupport.md5(uid + ts)
        val mix = CryptoSupport.md5(key + "34F9Q53w/HJW8E6Q")
        val payloadJson = JSONObject().apply {
            put("seriesList", JSONArray().apply { put(JSONObject().apply { put("sid", "s1"); put("name", "测试剧") }) })
        }.toString()
        val cipherText = CryptoSupport.aesCbcEncryptPkcs7ToBase64(
            payloadJson,
            mix.substring(0, 16).toByteArray(Charsets.UTF_8),
            mix.substring(16, 32).toByteArray(Charsets.UTF_8),
        )
        val envelope = JSONObject().apply { put("data", cipherText); put("ts", ts) }
        val decoded = source.decodeEncryptedPayload(envelope, uid)
        assertEquals("测试剧", decoded.optJSONArray("seriesList")!!.optJSONObject(0)!!.optString("name"))
    }

    @Test
    fun `hanjutv passthrough when data is not a string`() {
        val source = HanjutvSource(DanmakuHttpClient())
        val payload = JSONObject().apply { put("rescode", 0); put("data", JSONObject().apply { put("ok", 1) }) }
        assertEquals(0, source.decodeEncryptedPayload(payload, "uid").optInt("rescode"))
    }

    // ---------- 乐视视频 ----------

    @Test
    fun `leshi parses search html data-info blocks`() {
        val html = """
            <div class="So-detail first" data-info="{pid:'10026580',type:'tv',total:'30',keyWord:'潜伏 2016 电视剧'}">
              <div class="item">
                <h1><a href="//www.le.com/tv/10026580.html" title="潜伏">潜伏</a></h1>
                <b>年份：</b><a href="x_y2016_z.html">2016</a>
              </div>
            </div>
            <div class="So-detail" data-info="{pid:'10026581',type:'movie',total:'1',keyWord:'潜伏电影版'}">
              <div class="item"><h1><a title="潜伏电影版">潜伏电影版</a></h1></div>
            </div>
        """.trimIndent()
        val candidates = LetvSource.parseSearchHtml(html)
        assertEquals(2, candidates.size)
        assertEquals("潜伏", candidates[0].title)
        assertEquals("10026580", candidates[0].mediaId)
        assertEquals(2016, candidates[0].year)
        assertEquals("电视剧", candidates[0].type)
        assertEquals(30, candidates[0].episodeCount)
        assertEquals("潜伏电影版", candidates[1].title)
        assertEquals("电影", candidates[1].type)
    }

    @Test
    fun `leshi parses danmu segment jsonp with position mapping`() {
        val jsonp = """vjs_1700000000000({"code":200,"data":{"list":[
            {"id":"d1","start":"5.00","position":"4","color":"FF8800","txt":"滚动弹幕"},
            {"id":"d2","start":6.5,"position":1,"color":"#FFFFFF","txt":"顶部弹幕"},
            {"id":"d3","start":7,"position":3,"color":"65280","txt":"底部弹幕"},
            {"id":"d4","start":8,"position":"bad","color":"","txt":"默认滚动"}
        ]}})"""
        val comments = LetvSource.parseDanmuSegment(jsonp)
        assertEquals(4, comments.size)
        assertEquals(5.0, comments[0].time, 1e-9)
        assertEquals(1, comments[0].mode) // position 4 -> 滚动
        assertEquals(0xFF8800, comments[0].color)
        assertEquals(5, comments[1].mode) // position 1 -> 顶部
        assertEquals(0xFFFFFF, comments[1].color)
        assertEquals(4, comments[2].mode) // position 3 -> 底部
        assertEquals(1, comments[3].mode) // 非法 position -> 默认滚动
        assertEquals(0xFFFFFF, comments[3].color)
    }

    @Test
    fun `leshi danmu rejects wrong code and malformed jsonp`() {
        assertEquals(0, LetvSource.parseDanmuSegment("""vjs_1({"code":500,"data":{"list":[]}})""").size)
        assertEquals(0, LetvSource.parseDanmuSegment("不是 JSONP").size)
        // 纯 JSON 响应也支持
        val pureJson = """{"code":200,"data":{"list":[{"start":1.5,"position":2,"color":"FFFFFF","txt":"纯JSON"}]}}"""
        val comments = LetvSource.parseDanmuSegment(pureJson)
        assertEquals(1, comments.size)
        assertEquals(1.5, comments[0].time, 1e-9)
    }

    // ---------- 埋堆堆 ----------

    @Test
    fun `maiduidui envelope sign is deterministic md5 of sorted data`() {
        val body = JSONObject().apply {
            put("vodUuid", "abc123"); put("hasIntroduction", 0)
        }
        val envelope = MaiduiduiSource.buildAppEnvelope(
            "/api/vod/listVodSactions.action", body, "AABBCCDD00112233AABBCCDD00112233", 1700000000000L,
        )
        val expectedRaw = "os:Android|version:5.8.71|action:/api/vod/listVodSactions.action" +
            "|time:1700000000000|appToken:|privateKey:" +
            "e1be6b4cf4021b3d181170d1879a530a9e4130b69032144d5568abfd6cd6c1c2" +
            "|data:hasIntroduction=0&vodUuid=abc123&"
        assertEquals(CryptoSupport.md5(expectedRaw), envelope.optString("sign"))
        assertEquals("AABBCCDD00112233AABBCCDD00112233", envelope.optString("deviceNum"))
        assertEquals("APP", envelope.optString("terminalType"))
        // data 顺序无关：不同插入序产生相同签名
        val body2 = JSONObject().apply {
            put("hasIntroduction", 0); put("vodUuid", "abc123")
        }
        val envelope2 = MaiduiduiSource.buildAppEnvelope(
            "/api/vod/listVodSactions.action", body2, "AABBCCDD00112233AABBCCDD00112233", 1700000000000L,
        )
        assertEquals(envelope.optString("sign"), envelope2.optString("sign"))
    }

    @Test
    fun `maiduidui parses barrage list items with hex color fallback`() {
        val barrageList = JSONArray().apply {
            put(JSONObject().apply {
                put("uuid", 111); put("times", 12.34); put("color", "#FF8800"); put("content", "粤语弹幕")
            })
            put(JSONObject().apply {
                put("uuid", 222); put("times", 13.0); put("color", "bad-color"); put("content", "无效颜色")
            })
            put(JSONObject().apply {
                put("uuid", 333); put("times", "bad"); put("content", "无效时间")
            })
            put(JSONObject().apply {
                put("uuid", 444); put("times", 14.5); put("color", ""); put("content", "")
            })
        }
        val parsed = MaiduiduiSource.parseBarrageList(barrageList)
        assertEquals(2, parsed.size)
        val first = parsed[0].second
        assertEquals(12.34, first.time, 1e-9)
        assertEquals(0xFF8800, first.color)
        assertEquals("粤语弹幕", first.text)
        assertEquals(1, first.mode)
        assertEquals(16777215, parsed[1].second.color) // 无效颜色 -> 白色
    }

    @Test
    fun `maiduidui comments rejects malformed episode url`() = kotlinx.coroutines.test.runTest {
        val source = MaiduiduiSource(DanmakuHttpClient())
        assertEquals(0, source.comments("不是mdd链接", null).size)
        assertEquals(0, source.comments("mdd:", null).size)
    }

    @Test
    fun `autoDecode rejects non-base64 garbage`() {
        assertNull(RenrenSource.autoDecode("这不是任何已知格式!!!"))
    }
}
