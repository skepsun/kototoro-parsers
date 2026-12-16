package org.skepsun.kototoro.parsers.site.zh

import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentType

/**
 * 叽哔动漫 — 直连，来自叽哔动漫，导航：https://www.jibi.cc/
 */
@ContentSourceParser(
    name = "JIBI",
    title = "叽哔动漫",
    locale = "zh",
    type = ContentType.VIDEO,
)
internal class Jibi(
    context: ContentLoaderContext,
) : MxproCmsVideoParser(
    context = context,
    source = ContentParserSource.JIBI,
    siteHost = "www.jibi.cc",
) {
    override val addHeadersToVideo = mapOf("referer" to "")
}
