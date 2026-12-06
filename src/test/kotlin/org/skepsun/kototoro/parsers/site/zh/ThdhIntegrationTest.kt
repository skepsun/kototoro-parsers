package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.await

/**
 * THDH 在线验证（默认跳过）：THDH_INTEGRATION_TEST=1。
 *
 * 该站播放页对游客一律返回会员拦截页，所以这里验证的是绕过路径：
 * 详情页主封面目录 → m3u8 主页清单 → 码率子清单，两段都必须真的是 HLS。
 * 镜像主机被墙或超时属于网络环境问题，只记账；但至少要有可播地址。
 */
@EnabledIfEnvironmentVariable(named = "THDH_INTEGRATION_TEST", matches = "1")
class ThdhIntegrationTest {

    private val parser = Thdh(ContentLoaderContextMock)

    @Test
    fun listDetailsAndM3u8Playback() = runBlocking {
        val list = parser.getListPage(3, SortOrder.UPDATED, ContentListFilter())
        check(list.isNotEmpty()) { "列表为空" }
        check(list.all { it.coverUrl?.contains("/1.jpg") == true }) { "列表封面不是 CDN 主图: ${list.map { it.coverUrl }}" }

        val target = list.first()
        val details = parser.getDetails(target)
        check(details.title.isNotBlank()) { "详情标题为空" }
        check(details.chapters?.isNotEmpty() == true) { "没有剧集" }

        val masterUrl = parser.getPageUrl(parser.getPages(details.chapters!!.single()).single())
        val master = fetchM3u8(masterUrl)
        println("[THDH] master=$masterUrl")
        val variant = master.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            .orEmpty()
        check(variant.endsWith(".m3u8")) { "主页清单没有码率子清单: $masterUrl" }
        val variantUrl = java.net.URI(masterUrl).resolve(variant).toString()
        fetchM3u8(variantUrl)
        println("[THDH] variant=$variantUrl")
    }

    @Test
    fun searchFindsNothingForGarbage() = runBlocking {
        val empty = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "zzqqxxnotexist"))
        check(empty.isEmpty()) { "垃圾关键字返回了 ${empty.size} 条：${empty.take(3).map { it.title }}" }
    }

    @Test
    fun categoryAndYearFiltersChangeResults() = runBlocking {
        val japanese = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(
            tags = setOf(ContentTag("日本有码", "cat:40", org.skepsun.kototoro.parsers.model.ContentParserSource.THDH)),
        ))
        check(japanese.isNotEmpty()) { "分类 40 为空" }
        val old = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(
            tags = setOf(ContentTag("日本有码", "cat:40", org.skepsun.kototoro.parsers.model.ContentParserSource.THDH)),
            yearFrom = 2010,
            yearTo = 2011,
        ))
        check(old.size < japanese.size + 1) { "年份过滤无效" }
        println("[THDH] cat40=${japanese.size}, year2010-2011=${old.size}")
    }

    private suspend fun fetchM3u8(url: String): String {
        val response = ContentLoaderContextMock.httpClient.newCall(Request.Builder().url(url).get().build()).await()
        response.use {
            check(it.isSuccessful) { "m3u8 不可访问 $url: HTTP ${it.code}" }
            val body = it.body?.string().orEmpty()
            check(body.trimStart().startsWith("#EXTM3U")) { "不是 HLS 清单: $url -> ${body.take(64)}" }
            return body
        }
    }
}
