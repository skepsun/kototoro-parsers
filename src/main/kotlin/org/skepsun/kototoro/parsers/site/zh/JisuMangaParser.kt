package org.skepsun.kototoro.parsers.site.zh

import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.model.ContentParserSource

/**
 * 极速漫画（www.1kkk.com），与动漫屋共享 DM5 标准站点结构。
 */
@ContentSourceParser("JISUMANGA", "极速漫画", "zh")
internal class JisuMangaParser(context: ContentLoaderContext) :
    Dm5StandardSiteParser(context, ContentParserSource.JISUMANGA) {

    override val configKeyDomain = ConfigKey.Domain("www.1kkk.com", "1kkk.com")
}
