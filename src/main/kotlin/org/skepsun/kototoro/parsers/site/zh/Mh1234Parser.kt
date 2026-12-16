@file:OptIn(org.skepsun.kototoro.parsers.InternalParsersApi::class)

package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import org.jsoup.nodes.Document
import org.skepsun.kototoro.parsers.InternalParsersApi
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.parseRaw
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet

/**
 * 漫画1234（m.wmh1234.com）
 */
@ContentSourceParser("MH1234", "漫画1234", "zh")
internal class Mh1234Parser(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.MH1234, pageSize = 20) {

    override val configKeyDomain = org.skepsun.kototoro.parsers.config.ConfigKey.Domain("m.wmh1234.com")
    override val availableSortOrders: Set<SortOrder> =
        EnumSet.of(SortOrder.UPDATED, SortOrder.NEWEST, SortOrder.POPULARITY)

    private val categoryTags: List<ContentTag> = TAGS.zip(CATEGORY_PARAMS).map { (title, param) ->
        ContentTag(title, CATEGORY_PREFIX + param, source)
    }
    private val typeTags: List<ContentTag> = TYPE_OPTIONS.map { ContentTag(it.second, TYPE_PREFIX + it.first, source) }
    private val statusTags: List<ContentTag> = STATUS_OPTIONS.map { ContentTag(it.second, STATUS_PREFIX + it.first, source) }
    private val regionTags: List<ContentTag> = REGION_OPTIONS.map { ContentTag(it.second, REGION_PREFIX + it.first, source) }

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isMultipleTagsSupported = true,
        )

    override suspend fun getFilterOptions(): ContentListFilterOptions =
        ContentListFilterOptions(
            availableTags = (categoryTags + typeTags + statusTags + regionTags).toSet(),
            tagGroups = listOf(
                ContentTagGroup("题材", categoryTags.toSet()),
                ContentTagGroup("类型", typeTags.toSet()),
                ContentTagGroup("状态", statusTags.toSet()),
                ContentTagGroup("地区", regionTags.toSet()),
            ),
            availableContentRating = EnumSet.of(ContentRating.SAFE, ContentRating.SUGGESTIVE, ContentRating.ADULT),
        )

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", UserAgents.CHROME_DESKTOP)
        .add("Referer", "https://${domain}/")
        .build()

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val selection = filter.toSelection()
        if (!filter.query.isNullOrEmpty()) {
            return search(filter.query!!, page, order)
        }
        val path = if (page <= 1) {
            if (selection.category.isNotEmpty()) "/category/${selection.category}/" else "/category/"
        } else {
            if (selection.category.isNotEmpty()) "/category/${selection.category}/page/$page" else "/category/page/$page"
        }
        val url = "https://${domain}$path"
        val resp = webClient.httpGet(url, getRequestHeaders())
        if (!resp.isSuccessful) return emptyList()
        return parseList(resp.parseHtml())
    }

    private suspend fun search(keyword: String, page: Int, order: SortOrder): List<Content> {
        val path = if (page <= 1) "/search" else "/search/page/$page"
        val url = "https://${domain}$path?key=${keyword.urlEncoded()}"
        val resp = webClient.httpGet(url, getRequestHeaders())
        if (!resp.isSuccessful) return emptyList()
        return parseSearchList(resp.parseHtml())
    }

    internal fun parseSearchList(doc: Document): List<Content> {
        // 无匹配时站点只在「推荐漫画」区块 (section.comic-section) 渲染卡片：没有结果卡片，
        // 直接解析会把固定推荐内容当成搜索结果。排除推荐区块即可得到真实结果。
        doc.select("section.comic-section").forEach { it.remove() }
        return parseList(doc)
    }

    private fun parseList(doc: Document): List<Content> {
        val cards = doc.select("article.comic-card")
        return cards.mapNotNull { card ->
            val anchor = card.selectFirst("a.comic-card__link") ?: return@mapNotNull null
            val id = anchor.attr("href").substringAfterLast("/").substringBefore(".html")
            val title = card.selectFirst(".comic-card__title")?.text()?.trim().orEmpty()
            val cover = card.selectFirst(".comic-card__image")?.let { it.attr("data-src").ifEmpty { it.attr("src") } }
            if (id.isEmpty() || title.isEmpty()) return@mapNotNull null
            Content(
                id = generateUid(id),
                url = id,
                publicUrl = "https://${domain}/comic/$id.html",
                coverUrl = cover,
                title = title,
                altTitles = emptySet(),
                rating = org.skepsun.kototoro.parsers.model.RATING_UNKNOWN,
                tags = emptySet(),
                authors = emptySet(),
                state = null,
                source = source,
                contentRating = ContentRating.SAFE,
            )
        }
    }

    override suspend fun getDetails(manga: Content): Content {
        val detailUrl = "https://${domain}/comic/${manga.url}.html"
        val resp = webClient.httpGet(detailUrl, getRequestHeaders())
        if (!resp.isSuccessful) return manga
        val doc = resp.parseHtml()
        val title = doc.selectFirst("#mintWorkTitle, .comic-hero__title")?.text()?.trim().orEmpty()
            .ifEmpty { manga.title }
        val cover = doc.selectFirst(".mint-work-cover, .comic-hero__image")?.let {
            it.attr("data-src").ifEmpty { it.attr("src") }
        }
            ?: manga.coverUrl
        val desc = doc.selectFirst("#mintIntroPanel, .comic-desc")?.text()?.trim().orEmpty()
        
        val metaItems = doc.select(".comic-hero__meta .meta-item")
        val modernMeta = doc.select(".mint-work-info > p")
        val author = modernMeta.firstOrNull()?.text()?.removeSuffix(" 著")?.trim()
            ?: metaItems.select(":contains(作者)").text().substringAfter("作者：").trim()
        val genres = modernMeta.getOrNull(1)?.clone()?.apply { select(".mint-tag").remove() }?.text()
            ?: metaItems.select(":contains(题材)").text().substringAfter("题材：")
        val tagsFromPage = genres.split(Regex("\\s+")).filter { it.isNotEmpty() }

        val chapters = parseChapters(doc, manga)
        val tagSet = buildSet {
            tagsFromPage.forEach { add(ContentTag(it, it, source)) }
        }
        return manga.copy(
            title = title,
            coverUrl = cover,
            description = desc.ifEmpty { manga.description },
            authors = if (author.isNotEmpty()) setOf(author) else manga.authors,
            tags = if (tagSet.isNotEmpty()) tagSet else manga.tags,
            chapters = chapters,
            contentRating = manga.contentRating ?: ContentRating.SAFE,
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        // 章节可能直接指向 /comic/{漫画}/{章节}.html（2026-12 起），也可能还是 /go/<token> 跳转页；
        // 页面 JS 再转到外部阅读器 reader.hqread.cc。
        // 图片在阅读器页面以 img.reader-image[data-src] 提供。
        // 旧数据的 chapter.url 是 /go/ 的 token（base64 章节 id）。
        val goUrl = when {
            chapter.url.startsWith("http://") || chapter.url.startsWith("https://") -> chapter.url
            chapter.url.startsWith("/comic/") -> "https://${domain}${chapter.url}"
            else -> "https://${domain}/go/${chapter.url.trim('/')}"
        }
        val goResp = webClient.httpGet(goUrl, getRequestHeaders())
        if (!goResp.isSuccessful) return emptyList()
        val readerUrl = parseReaderUrl(goResp.parseRaw()) ?: return emptyList()
        val readerResp = webClient.httpGet(readerUrl, readerHeaders(goUrl))
        if (!readerResp.isSuccessful) return emptyList()
        val doc = readerResp.parseHtml()
        val images = doc.select("img.reader-image")
        val pageHeaders = mapOf(
            "Referer" to readerUrl,
            "User-Agent" to UserAgents.CHROME_DESKTOP,
        )
        return images.mapIndexedNotNull { index, img ->
            val full = img.attr("data-src").ifEmpty { img.attr("src") }
            if (full.isEmpty()) return@mapIndexedNotNull null
            ContentPage(
                id = generateUid("$full-$index"),
                url = full,
                preview = full,
                headers = pageHeaders,
                source = source,
            )
        }
    }

    private fun readerHeaders(referer: String): Headers = Headers.Builder()
        .add("User-Agent", UserAgents.CHROME_DESKTOP)
        .add("Referer", referer)
        .build()

    private fun parseReaderUrl(goHtml: String): String? {
        // 优先 JS location.replace("...")，其次 noscript meta refresh 里的 url=...
        return Regex("""location\.replace\("([^"]+)"\)""").find(goHtml)?.groupValues?.get(1)
            ?: Regex("""(?:url=)("?)([^"'\s>]+)\1""")
                .find(goHtml)?.groupValues?.get(2)
            ?.takeIf { it.startsWith("http") }
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url

    private fun parseChapters(doc: Document, manga: Content): List<ContentChapter> {
        // 新版目录倒序输出，恢复阅读顺序；旧版结构仍用于其他站点布局。
        // 2026-12 起章节链接改为 /comic/{漫画}/{章节}.html；旧版仍是 /go/<token>。
        val modernItems = doc.select(".mint-chapter-grid a[href]")
        val items = if (modernItems.isNotEmpty()) modernItems.reversed() else doc.select(".chapter-list .chapter-item")
        if (items.isEmpty()) return emptyList()
        var chapterNumber = 0
        return items.mapIndexedNotNull { _, a ->
            val href = a.attr("href")
            val isGoLink = href.startsWith("/go/")
            val isComicLink = MODERN_CHAPTER_PATH.matches(href)
            // 另有 APP 观看等占位项，需过滤
            if (!isGoLink && !isComicLink) return@mapIndexedNotNull null
            val chapterUrl = if (isGoLink) href.substringAfter("/go/").trim('/') else href
            if (chapterUrl.isEmpty()) return@mapIndexedNotNull null
            val chapName = a.selectFirst(".chapter-title")?.text()?.trim() ?: a.text().trim()
            chapterNumber += 1
            ContentChapter(
                id = generateUid("$chapterUrl-${manga.id}"),
                // 站点是单一翻译、无分组语义：branch 保持 null（应用按系统默认语言合并展示）；
                // 新版存章节页路径，旧版存 token，getPages 两种都能重建跳转地址
                url = chapterUrl,
                title = chapName.ifEmpty { "Ch $chapterNumber" },
                number = chapterNumber.toFloat(),
                volume = 0,
                scanlator = null,
                uploadDate = 0,
                branch = null,
                source = source,
            )
        }
    }

    private fun ContentListFilter.toSelection(): FilterSelection {
        var category = ""
        var type = DEFAULT_TYPE
        var status = DEFAULT_STATUS
        var region = DEFAULT_REGION
        tags.forEach { tag ->
            when {
                tag.key.startsWith(CATEGORY_PREFIX) -> category = tag.key.removePrefix(CATEGORY_PREFIX)
                tag.key.startsWith(TYPE_PREFIX) -> type = tag.key.removePrefix(TYPE_PREFIX)
                tag.key.startsWith(STATUS_PREFIX) -> status = tag.key.removePrefix(STATUS_PREFIX)
                tag.key.startsWith(REGION_PREFIX) -> region = tag.key.removePrefix(REGION_PREFIX)
            }
        }
        return FilterSelection(category, type, status, region)
    }

    private fun SortOrder.toSortParam(): String = when (this) {
        SortOrder.POPULARITY, SortOrder.POPULARITY_ASC -> "click"
        SortOrder.NEWEST, SortOrder.NEWEST_ASC, SortOrder.ADDED, SortOrder.ADDED_ASC -> "post"
        else -> "update"
    }


    private data class FilterSelection(
        val category: String,
        val type: String,
        val status: String,
        val region: String,
    )

    private companion object {
        private const val CATEGORY_PREFIX = "cat:"
        private const val TYPE_PREFIX = "type:"
        private const val STATUS_PREFIX = "status:"
        private const val REGION_PREFIX = "region:"
        private const val DEFAULT_TYPE = "-全部"
        private const val DEFAULT_STATUS = "-全部"
        private const val DEFAULT_REGION = "-全部"
        private val MODERN_CHAPTER_PATH = Regex("""/comic/\d+/\d+\.html""")

        val TYPE_OPTIONS = listOf(
            "-全部" to "-全部",
            "ertong-儿童漫画" to "ertong-儿童漫画",
            "shaonian-少年漫画" to "shaonian-少年漫画",
            "shaonv-少女漫画" to "shaonv-少女漫画",
            "qingnian-青年漫画" to "qingnian-青年漫画",
            "bailingmanhua-白领漫画" to "bailingmanhua-白领漫画",
            "tongrenmanhua-同人漫画" to "tongrenmanhua-同人漫画",
        )

        val STATUS_OPTIONS = listOf(
            "-全部" to "-全部",
            "wanjie-已完结" to "wanjie-已完结",
            "lianzai-连载中" to "lianzai-连载中",
        )

        val REGION_OPTIONS = listOf(
            "-全部" to "-全部",
            "rhmh-日韩" to "rhmh-日韩",
            "dlmh-大陆" to "dlmh-大陆",
            "gtmh-港台" to "gtmh-港台",
            "taiwan-台湾" to "taiwan-台湾",
            "ommh-欧美" to "ommh-欧美",
            "hanguo-韩国" to "hanguo-韩国",
            "qtmg-其他" to "qtmg-其他",
        )

        val TAGS = listOf(
            "全部", "少年热血", "武侠格斗", "科幻魔幻", "竞技体育", "爆笑喜剧", "侦探推理", "恐怖灵异", "耽美人生",
            "少女爱情", "恋爱生活", "生活漫画", "战争漫画", "故事漫画", "其他漫画", "爱情", "唯美", "武侠", "玄幻",
            "后宫", "治愈", "励志", "古风", "校园", "虐心", "魔幻", "冒险", "欢乐向", "节操", "悬疑", "历史", "职场",
            "神鬼", "明星", "穿越", "百合", "西方魔幻", "纯爱", "音乐舞蹈", "轻小说", "侦探", "伪娘", "仙侠", "四格",
            "剧情", "萌系", "东方", "性转换", "宅系", "美食", "脑洞", "惊险", "爆笑", "都市", "蔷薇", "恋爱", "格斗",
            "科幻", "魔法", "奇幻", "热血", "其他", "搞笑", "生活", "恐怖", "架空", "竞技", "战争", "搞笑喜剧", "青春",
            "浪漫", "爽流", "神话", "轻松", "日常", "家庭", "婚姻", "动作", "战斗", "异能", "内涵", "同人", "惊奇",
            "正剧", "推理", "宠物", "温馨", "异世界", "颜艺", "惊悚", "舰娘","机战", "彩虹", "耽美", "轻松搞笑",
            "修真恋爱架空", "复仇", "霸总", "段子", "逆袭", "烧脑", "娱乐圈", "纠结", "感动", "豪门", "体育", "机甲",
            "末世", "灵异", "僵尸", "宫廷", "权谋", "未来", "科技", "商战", "乡村", "震撼", "游戏", "重口味", "血腥",
            "逗比", "丧尸", "神魔", "修真", "社会", "召唤兽", "装逼", "新作", "漫改", "真人", "运动", "高智商", "悬疑推理",
            "机智", "史诗", "萝莉", "宫斗", "御姐", "恶搞", "精品", "日更", "小说改编", "防疫", "吸血", "暗黑", "总裁",
            "重生", "大女主", "系统", "神仙", "末日", "怪物", "妖怪", "修仙", "宅斗", "神豪", "高甜", "电竞", "豪快",
            "猎奇", "多世界", "性转", "少女", "改编", "女生", "乙女", "男生", "兄弟情", "智斗", "少男", "连载", "奇幻冒险",
            "古风穿越", "浪漫爱情", "古装", "幽默搞笑", "偶像", "小僵尸", "BL", "少年", "橘味", "情感", "经典",
            "腹黑", "都市大女主", "致郁", "美少女", "少儿", "暖萌", "长条", "限制级", "知音漫客", "氪金", "独家",
            "亲情", "现代", "武侠仙侠", "西幻", "超级英雄", "女神", "幻想", "欧风", "养成", "动作冒险", "GL", "橘调",
            "悬疑灵异", "古代宫廷", "欧式宫廷", "游戏竞技", "橘系", "奇幻爱情", "架空世界", "ゆり", "福瑞", "秀吉", "现代言情",
            "古代言情", "豪门总裁", "现言萌宝", "玄幻言情", "虐渣", "团宠", "古言萌宝", "现言甜宠", "古言脑洞", "AA", "金手指",
            "玄幻脑洞", "都市脑洞", "甜宠", "伦理", "生存", "TL", "悬疑脑洞", "黑暗", "独特", "成长", "幻想言情", "直播",
            "游戏体育", "现言脑洞", "音乐", "双男主", "迪化", "LGBTQ+", "正能量", "军事", "ABO", "悬疑恐怖",
            "玄幻科幻", "投稿", "种田", "经营", "反套路", "无节操", "强强", "克苏鲁", "无敌流", "冒险热血", "畅销",
            "大人系", "宅向", "萌娃", "宠兽", "异形", "撒糖", "诡异", "言情", "西方", "滑稽搞笑", "同居", "人外",
            "白切黑", "并肩作战", "救赎", "戏精", "美强惨", "非人类", "原创", "黑白漫", "无限流",
            "升级", "爽", "轻橘", "女帝", "偏执", "自由", "星际", "可盐可甜", "反差萌", "聪颖", "智商在线",
            "倔强", "狼人", "欢喜冤家", "吸血鬼", "萌宠", "学校", "台湾作品", "彩色", "武术", "短篇", "契约", "魔王",
            "无敌", "美女", "暧昧", "网游", "宅男", "追逐梦想", "冒险奇幻", "疯批", "中二", "召唤", "法宝", "钓系", "鬼怪",
            "占有欲", "阳光", "元气", "强制爱", "黑道", "马甲", "阴郁", "忧郁", "哲理", "病娇", "喜剧", "江湖恩怨",
            "相爱相杀", "萌", "SM", "精选", "生子", "年下", "18+限制", "日久生情", "梦想", "多攻", "竹马", "骨科", "gnbq"
        )

        val CATEGORY_PARAMS = listOf(
            "", "shaonianrexue", "wuxiagedou", "kehuanmohuan", "jingjitiyu", "baoxiaoxiju", "zhentantuili", "kongbulingyi",
            "danmeirensheng", "shaonvaiqing", "lianaishenghuo", "shenghuomanhua", "zhanzhengmanhua", "gushimanhua",
            "qitamanhua", "aiqing", "weimei", "wuxia", "xuanhuan", "hougong", "zhiyu", "lizhi", "gufeng", "xiaoyuan", "nuexin",
            "mohuan", "maoxian", "huanlexiang", "jiecao", "xuanyi", "lishi", "zhichang", "shengui", "mingxing", "chuanyue",
            "baihe", "xifangmohuan", "chunai", "yinyuewudao", "qingxiaoshuo", "zhentan", "weiniang", "xianxia", "sige", "juqing",
            "mengxi", "dongfang", "xingzhuanhuan", "zhaixi", "meishi", "naodong", "jingxian", "baoxiao", "dushi", "qiangwei",
            "lianai", "gedou", "kehuan", "mofa", "qihuan", "rexue", "qita", "gaoxiao", "shenghuo", "kongbu", "jiakong", "jingji",
            "zhanzheng", "gaoxiaoxiju", "qingchun", "langman", "shuangliu", "shenhua", "qingsong", "richang", "jiating", "hunyin",
            "dongzuo", "zhandou", "yineng", "neihan", "tongren", "jingqi", "zhengju", "tuili", "chongwu", "wenxin", "yishijie",
            "yanyi", "jingsong", "jianniang", "jizhan", "caihong", "danmei", "qingsonggaoxiao", "xiuzhenlianaijiakong", "fuchou",
            "bazong", "duanzi", "nixi", "shaonao", "yulequan", "jiujie", "gandong", "haomen", "tiyu", "jijia", "moshi", "lingyi",
            "jiangshi", "gongting", "quanmou", "weilai", "keji", "shangzhan", "xiangcun", "zhenhan", "youxi",
            "zhongkouwei", "xuexing", "doubi", "sangshi", "shenmo", "xiuzhen", "shehui", "zhaohuanshou", "zhuangbi",
            "xinzuo", "mangai", "zhenren", "yundong", "gaozhishang", "xuanyituili", "jizhi", "shishi", "luoli","gongdou",
            "yujie", "egao", "jingpin", "rigeng", "xiaoshuogaibian", "fangyi", "xixie", "anhei", "zongcai", "zhongsheng",
            "danvzhu", "xitong", "shenxian", "mori", "guaiwu", "yaoguai", "xiuxian", "zhaidou", "shenhao", "gaotian",
            "dianjing", "haokuai", "lieqi", "duoshijie", "xingzhuan", "shaonv", "gaibian", "nvsheng", "yinv", "nansheng",
            "xiongdiqing", "zhidou", "shaonan", "lianzai", "qihuanmaoxian", "gufengchuanyue", "langmanaiqing", "guzhuang",
            "youmogaoxiao", "ouxiang", "xiaojiangshi", "BL", "shaonian", "juwei", "qinggan", "jingdian",
            "fuhei", "dushidanvzhu", "zhiyu2", "meishaonv", "shaoer", "nuanmeng", "changtiao", "xianzhiji", "zhiyinmanke",
            "kejin", "dujia", "qinqing", "xiandai", "wuxiaxianxia", "xihuan", "chaojiyingxiong", "nvshen", "huanxiang",
            "oufeng", "yangcheng", "dongzuomaoxian", "GL", "judiao", "xuanyilingyi", "gudaigongting", "oushigongting",
            "youxijingji", "juxi", "qihuanaiqing", "jiakongshijie", "unknown", "furui", "xiuji", "xiandaiyanqing", "gudaiyanqing",
            "haomenzongcai", "xianyanmengbao", "xuanhuanyanqing", "nuezha", "tuanchong", "guyanmengbao", "xianyantianchong",
            "guyannaodong", "AA", "jinshouzhi", "xuanhuannaodong", "dushinaodong", "tianchong", "lunli", "shengcun", "TL",
            "xuanyinaodong", "heian", "dute", "chengzhang", "huanxiangyanqing", "zhibo", "youxitiyu", "xianyannaodong",
            "yinyue", "shuangnanzhu", "dihua", "LGBTQ", "zhengnengliang", "junshi", "ABO", "xuanyikongbu", "xuanhuankehuan", "tougao",
            "zhongtian", "jingying", "fantaolu", "wujiecao", "qiangqiang", "kesulu", "wudiliu", "maoxianrexue", "changxiao",
            "darenxi", "zhaixiang", "mengwa", "chongshou", "yixing", "satang", "guiyi", "yanqing", "xifang", "huajigaoxiao", "tongju",
            "renwai", "baiqiehei", "bingjianzuozhan", "jiushu", "xijing", "meiqiangcan", "feirenlei", "yuanchuang", "heibaiman",
            "wuxianliu", "shengji", "shuang", "qingju", "nvdi", "pianzhi", "ziyou", "xingji", "keyanketian", "fanchameng", "congying",
            "zhishangzaixian", "juejiang", "langren", "huanxiyuanjia", "xixiegui", "mengchong", "xuexiao", "taiwanzuopin", "caise",
            "wushu", "duanpian", "qiyue", "mowang", "wudi", "meinv", "aimei", "wangyou", "zhainan", "zhuizhumengxiang", "maoxianqihuan",
            "fengpi", "zhonger", "zhaohuan", "fabao", "diaoxi", "guiguai", "zhanyouyu", "yangguang", "yuanqi", "qiangzhiai", "heidao",
            "majia", "yinyu", "youyu", "zheli", "bingjiao", "xiju", "jianghuenyuan", "xiangaixiangsha", "meng", "SM", "jingxuan", "shengzi",
            "nianxia", "18xianzhi", "rijiushengqing", "mengxiang", "duogong", "zhuma", "guke", "gnbq"
        )
    }
}
