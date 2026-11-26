# 全源搜索真实性审计（2026-10-25）

针对「看似可以搜索，但返回的全是固定的无关内容」这个问题，对仓库内 95 个已注册源做了统一检索审计，
修复了 6 个假搜索源，并把 1 个网站完全不支持搜索的源如实降级。本文记录方法、结论、修复与未验证项。

## 结论摘要

| 结论 | 数量 | 说明 |
| --- | ---: | --- |
| 搜索正常（垃圾查询为空、真实标题能命中） | 40 | 见文末清单 |
| 未声明搜索（本来就不提供搜索） | 4 | DDMANHUA、GUFENGMANHUA、HENTAICOSPLAY、LIGHTNOVEL_WIKI |
| 站点侧兜底（解析器无法区分真假结果） | 1 | TUKU |
| 待复核（客户端过滤，请求里检测不到关键字） | 1 | HITOMILA |
| 本次修复的假搜索 | 6 | GODA、MH1234、PORN3DX、PORN3DX_IMAGE、ROYALROAD、LANRARAGI |
| 因网络/反爬未能验证 | 49 | 26 连接超时、13 TLS 重置、3 次 403、2 次 CloudFlare 挑战、1 审计超时、4 其它 |

## 审计方法

审计实现为 `AllSourcesSearchAuditTest`（`SEARCH_AUDIT=1` 显式启用，普通 `./gradlew test` 离线跳过）。
每个源走四步：

1. **浏览**：空过滤器取列表，作为基准 URL 集合。
2. **垃圾查询 A / B**：两个互不相同、不可能存在的关键字（如 `a5fGdqZ9`、`qzxvbnmkjhgfdsprt`）。
3. **真实查询**：取浏览首项的标题（完整标题、截断版本、首个单词逐个尝试），命中即停。

证据来自两层：

- **结果层**：每步返回的 URL 集合，用于比较「A=B」「A=浏览」。
- **请求层**：`MangaLoaderContext` 的拦截器记录每步真实发出的 URL（带 `@source` 标签），
  用于判断关键字是否真的被发送——这能区分「网站忽略参数」和「解析器根本没带参数」。

判定规则：

| 判定 | 条件 |
| --- | --- |
| `FAKE_BROWSE` | 两次垃圾查询结果相同且等于浏览列表 |
| `FAKE_FIXED` | 两次垃圾查询结果相同但不等于浏览列表 |
| `FAKE_NOT_SENT` | 结果固定且请求中不含关键字 |
| `SUSPICIOUS_VARYING` | 结果随查询变化，但垃圾查询也有结果 |
| `OK` | 垃圾查询均为空且真实标题能命中 |
| `ERROR` / `TIMEOUT` | 浏览或搜索请求失败 / 审计超时 |

## 已修复的假搜索

| 源 | 症状 | 根因 | 修复 |
| --- | --- | --- | --- |
| GODA | 任意关键字都返回同一批作品 | 无匹配时站点仍返回 200，正文是「暫無漫畫」空态 + 「您可能喜歡」推荐卡片，解析器把推荐卡当结果 | 识别空态标题，命中直接返回空列表 |
| MH1234 | 任意关键字都返回同样的 6 部推荐 | 无匹配时结果区为空，卡片只出现在「推荐漫画」区块 `section.comic-section` | 搜索解析前移除推荐区块 |
| PORN3DX / PORN3DX_IMAGE | 返回首页画廊 | 首页的 `searchQuery` 参数被站点忽略，真实搜索在独立路由 | 有查询时改用 `/search?q=` |
| ROYALROAD | 返回与浏览相同的列表 | 站点搜索表单使用 `title` 参数，`q` 被忽略 | 改用 `title=` |
| LANRARAGI | 搜索无意义（永远返回全量存档的前 N 条） | 之前完全没发搜索请求，只在本地切分全量列表 | 改用 `/api/search?filter=` 服务端检索 |
| LIGHTNOVEL_WIKI | 任意关键字都返回全量 72 本目录（无匹配时正文仍是全量，仅状态码 404） | `/books` 忽略所有 `q[...]` 查询参数，站点没有可用的搜索 | 如实设置 `isSearchSupported = false`，并在非 2xx 时返回空 |

修复后的复测（同一审计脚本）：

| 源 | 修复前 | 修复后 |
| --- | --- | --- |
| GODA | 垃圾查询返回 14 条推荐 | 垃圾查询 0 条，真实查询「元尊」30 条 |
| MH1234 | 垃圾查询返回 6 条推荐 | 垃圾查询 0 条，真实查询「影侍」1 条 |
| PORN3DX / PORN3DX_IMAGE | 垃圾查询返回 10 条首页内容 | 垃圾查询 0 条，真实查询 30 条 |
| ROYALROAD | 垃圾查询返回 20 条浏览列表 | 垃圾查询 0 条，真实查询「RUSH」20 条 |
| LANRARAGI | 垃圾查询返回 10 条存档 | 垃圾查询 0 条，真实查询 1 条 |

## 站点侧问题（解析器已尽力，仍需跟进）

- **TUKU**：`/list/<关键字>` 对任何关键字都返回整库列表，页面标题写死「共有10000个结果」，
  垃圾查询稳定返回 21 条、真实查询也能命中。解析器无法从页面区分「真结果」和「兜底全库」，
  只能在站点修好该接口后复测。
- **MHKAMI**：`m.mhkami.com/search?searchkey=...` 307 跳转到 `baidu.com`，搜索链路已断，
  需要确认站点是否更换域名或加了反爬。
- **BAIHEHUI（百合会）**：搜索 302 跳到 `/user/login`，未登录拿不到结果；这是账号权限限制，
  不绕过。
- **BILINOVEL**：`search.html?searchkey=` 对真实标题返回空响应体（HTTP 200，0 字节），
  与哔哩轻小说移动站的既有反爬一致，需要浏览器态 Cookie 才能搜索。

## 待复核清单（判定 OK，但真实标题 0 命中）

这 13 个源垃圾查询都返回 0 条（未被判为假搜索），但用自家列表标题复搜没有命中，原因分三类：

| 源 | 域名 | 浏览条数 | 复搜关键字 | 原因 |
| --- | --- | ---: | --- | --- |
| BILINOVEL | www.bilinovel.com | 30 | 探索者 | 搜索接口返回空响应体 |
| BAIHEHUI | www.yamibo.com | 50 | 刘小姐 | 搜索跳转登录页 |
| MHKAMI | m.mhkami.com | 48 | 心动频率~ | 搜索 307 跳 baidu |
| ANIMESHENTAI | animeshentai.biz | 20 | NTR Kish | 返回 6 条但无目标，命名/别名差异待查 |
| DMBUS | dmbus.cc | 36 | 借命灯 | 搜索需要精确标题，待查 |
| FANTUAN | acgfta.com | 24 | 战车椅子 | 搜索路径与站点模板不一致，待查 |
| UZVOD | uzvod.com | 24 | 朱色的面具 | 播放类站点按英文名/别名索引，待查 |
| ANIWORLD | aniworld.to | 108 | （未取到） | 首项标题不含可检索片段 |
| FANQIE | www.fqdm.cc | 0 | — | 浏览列表本身为空，站点结构可能已变 |
| JIBI | www.jibi.cc | 0 | — | 浏览列表本身为空 |
| MEMO | memojav.com | 0 | — | 浏览列表本身为空 |
| NOVELCOOL | www.novelcool.com | 0 | — | 浏览列表本身为空 |
| NOVELFULL | novelfull.net | 0 | — | 浏览列表本身为空 |

## 未能验证的 49 个源

审计期间的失败分布（49 个源）：26 次连接超时、13 次 TLS 连接被重置、3 次 403、2 次 CloudFlare 挑战、
1 次整体审计超时（`WNACG`）、1 次证书链错误、1 次需浏览器完成验证码（`BAOZIMH`）、1 次 404（`FEIFEIMANHUA`）、
1 次不支持的操作、1 次连接拒绝。
这些是站点侧反爬或本机网络不可达，与解析器逻辑无关，需要在可访问网络下重跑。
逐源明细见 `build/reports/search-audit/search-audit.md`。

## 验证

```bash
# 静态编译
./gradlew compileKotlin --no-daemon

# 假搜索回归测试（离线夹具，5 个用例）
./gradlew test --tests "org.skepsun.kototoro.parsers.site.zh.FakeSearchGuardTest" --no-daemon

# 全源在线审计（默认跳过，需显式开启）
SEARCH_AUDIT=1 SEARCH_AUDIT_CONCURRENCY=8 SEARCH_AUDIT_TIMEOUT_SEC=150 \
  ./gradlew cleanTest test \
  --tests "org.skepsun.kototoro.parsers.site.all.AllSourcesSearchAuditTest" --no-daemon
```

- `FakeSearchGuardTest`：5/5 通过。夹具位于 `src/test/resources/fixtures/search/`，
  覆盖 GODA 与 MH1234 的空态/正常结果结构，以及 LIGHTNOVEL_WIKI 不声明搜索的约束。
- 全量 `./gradlew test`：`BUILD FAILED`，32 个用例失败，全部是联网用例——
  `ContentParserTest`（只参数化 WNACG、COPYMANGA 两个源）、`BuonduaTest`、`CopyContentAuthTest`、
  `CopyContentImageLoadTest`、`CopyContentXigelideTest`、`WnacgReadTest`、`WnacgReadFlowTest`，
  失败原因为 `SocketTimeoutException` / `UncompletedCoroutinesError`（站点不可达）。
  本次改动的 6 个解析器都没有失败的用例。
- 审计产物：`build/reports/search-audit/search-audit.tsv`（逐源全部指标）、
  `search-audit.md`（可读报告）、`progress.tsv`（断点进度，审计中断后可续跑）。

## 后续建议

1. 在能连通的网络下重跑审计，把 49 个未验证源补齐；`progress.tsv` 支持续跑。
2. 站点侧兜底（TUKU）与需登录/需浏览器的源（BAIHEHUI、BILINOVEL、MHKAMI）按源单独修复，
   不要用客户端启发式去「猜」结果的真实性。
3. 新增源时把「垃圾查询返回空」纳入集成测试，避免再次出现忽略关键词却声明支持搜索的解析器。

## 2026-11-20 复核：COSXPLAY / PO85 / XANIMU

起因：用户反馈这三个源的搜索「基本都只返回固定的列表」，要求确认站点是否真的不支持搜索，
不支持就关闭搜索能力。

本机无法直连这三个域名（本地 DNS 被污染到 sinkhole IP，用 DoH 取到真实 IP 后仍是 Cloudflare
托管校验 403），所以改用 Wayback 快照核对站点自身协议与搜索结果页结构。

**结论：三者都真实支持搜索，未关闭搜索能力。** 真正的缺陷在搜索分页形态，已修。

站点侧证据（快照 2025-11 ~ 2026-11）：

- COSXPLAY：`/?s=asuka` 返回 200，`<title>You searched for asuka | CosXplay.com</title>`，
  结果区标题 `asuka Porn (215 Videos)`，首页搜索表单本身就是 `GET /` + `name="s"`；
  卡片为 `div.video-block[data-post-id]` > `a.thumb` + `span.title` + `img.video-img[data-src]`，
  与 `Cosxplay.parseList` 的选择器一致，前两张卡片标题均命中 asuka。
- XANIMU：同一 WP-Script 模板，`?s=meru the succubus` → `(6 videos found)`、
  `?s=Lili tekken` → `(56 Videos)`，命中数随关键词变化，卡片结构与 `Xanimu.parseList` 一致。
- PO85：`https://www.85po.com/search/トイレ/` 返回 200，`<title>トイレ的搜索結果</title>`、
  `h1 搜索影片： トイレ`，40 个 `a[href*='/v/']` 卡片，与 `Po85.parseList` 的复合选择器一致；
  CDX 里该路径有 3442 条 200 快照，路径式搜索路由是站点主路由而非我们猜测。

修掉的缺陷（分页，不是搜索能力）：

- COSXPLAY：搜索结果页自身的翻页链接是 `/page/2/?s=<q>&filter=<sort>`。旧实现拼
  `?s=<q>&page=2`，`page` 在 WP 搜索上下文里不生效，第 2 页起拿回同一批条目。
  现在 page>1 走 `/page/N/?s=<q>`。
- XANIMU：同一模板，旧实现拼 `&paged=N`，同样改为 `/page/N/?s=<q>`。
- PO85：保留 KVS 路径式 `/search/<q>/<n>/`（与站点 `/latest-updates/99/` 的翻页同构），
  另修关键词落在路径段时空格编码：`URLEncoder` 的 `+` 在路径里是字面加号，改为 `%20`。

验证：新增离线用例固定 URL 形态——`CosxplayTest` 5 例、`XanimuTest` 3 例、`Po85Test` 4 例，
`./gradlew test --tests "*CosxplayTest" --tests "*XanimuTest" --tests "*Po85Test"` 全绿。

顺带修掉的排序谎报（COSXPLAY）：

- 站点排序条只有四项，且都对应真实的 `?filter=` 参数（CDX 存档计数：
  `?filter=popular` 256、`?filter=latest` 257、`?filter=most-viewed` 275、`?filter=longest` 246）；
  Popular 是默认态，站点自己的链接就是裸 `/`。
- 旧实现把 `SortOrder.ALPHABETICAL` 映射成 `longest`，等于把「按时长」当「按字母」暴露给用户。
  `SortOrder` 没有 Longest 取值，因此不再暴露该排序：`availableSortOrders` 收敛为
  `POPULARITY`(popular) / `UPDATED`(latest) / `RATING`(most-viewed)，无法识别的 order 回落裸 `/`（站点默认）。
  代价是「Longest」这一站点能力目前无法从客户端选中，需要模型层新增 SortOrder 取值才能支持。

遗留：真机联网复核仍缺（本机过不去 Cloudflare），可用 `SEARCH_AUDIT=1` 重跑
`AllSourcesSearchAuditTest` 或真机搜索这两个关键词确认。

## 2026-11-21 复核二：用户反馈仍然「搜索结果总是同一批」

上一轮修复只动了翻页 URL 形态，结论来自 Wayback 存档，没有真机复核，因此不能排除下面两种仍然存在的原因：

1. **关键词没生效**：站点对当前的请求形态（UA/Referer/Cloudflare 后）根本没带查询，返回的是浏览/推荐流；
2. **关键词生效但翻页重复**：搜索结果第 2 页与第 1 页相同（翻页参数不被识别，或 offset→page 换算错页）。

这次不再靠猜，改为把判定写进在线用例（`SEARCH_AUDIT` 之外的单源快速判定，约 10 秒/源）：

```bash
COSXPLAY_INTEGRATION_TEST=1 ./gradlew test --tests "*CosxplayIntegrationTest"
XANIMU_INTEGRATION_TEST=1 ./gradlew test --tests "*XanimuIntegrationTest"
PO85_INTEGRATION_TEST=1 ./gradlew test --tests "*Po85IntegrationTest"
```

每个用例都会打印 browse / 两个不同关键词的总数与前三标题，并按下面两条断言失败：
`search results depend on the keyword`（关键词是否真的生效）与
`search pagination returns a different page`（第 2 页是否与第 1 页重复）。
失败信息里带着实际标题，可以直接看出站点返回了什么。

本轮同时修掉一个与「翻页没变化」直接相关的真实缺陷：

- **PO85 的 `pageSize` 与站点每页条数不一致**（旧值 30，站点每页 40）。`Paginator` 用
  `offset / pageSize` 反推页码，当一页返回 40 条而 `pageSize=30` 时，第二次请求 offset=40 被算成
  第 3 页，第 2 页被跳过；跳页后拿到的条目与前一批没有交集或直接为空，体验上就是「翻页没反应」。
  现在 `pageSize = 40`，并在 `getListPage` 里把结果截断到 `pageSize`，保证 `offset→page` 恒等式成立。

验证：`./gradlew test --tests "*Po85Test" --tests "*CosxplayTest" --tests "*XanimuTest"` 全绿；
`compileTestKotlin` 通过；在线用例仍待真机/可出网环境执行。

## 2026-11-21 复核三：拿到用户浏览器另存的真实搜索页后按 DOM 改解析器

沙箱没有外网，因此改用用户在浏览器里另存的搜索页（关键词 `huge tits` / `台湾`，含第 1、2 页）离线核对，
结论不再依赖存档和猜测。

**CosXplay / XAnimu（WP-Script 主题）**

- 结果卡片确实是 `.video-block`，搜索页每页 **47（CosXplay）/ 48（XAnimu）** 条，页标题 `h1` 是
  `huge tits Porn (299 Videos)` 这种带命中数的形态；两个关键词、两页的条目都不同 —— URL 形态
  （`?s=` / `/page/N/?s=`）与选择器都是对的，上一轮的翻页修复有效。
- 真实缺陷是 `pageSize = 24` 与站点每页条数不符：解析器只返回前 24 条就 `break`，每页第 25 条之后
  的条目永远拿不到；若改成不截断，`Paginator` 的 `offset / pageSize` 又会对不上。现统一
  `pageSize = 48`（覆盖 47/48 两种页长），保留「满 pageSize 即停」的保护。
- 另外加了 0 命中保护。用户确认线上行为：无命中时标题显示 `(0 Videos)`，页面照旧铺一张看起来
  随机的作品网格——而主题里这张网格和真实结果用的是同一套 `.video-block`，所以「换关键词还是同一批」
  的实际来源就是它。判定见 `util/WpScript.kt` 的 `Document.wpScriptSearchHasNoHits()`：
  `<body class="search-no-results">`（WordPress 标准体类）或标题命中数为 0 命中任一即返回空列表；
  两个信号都读不到时保持原有行为，不额外过滤。
  已用用户另存的 0 命中页（`?s=wodedd`）核对：`<body class="search search-no-results ...">`、
  `h1` 为 `wodedd Porn (0 Videos)`，而结果网格 `.video-loop` 里仍有 60 张带 `data-post-id` 的
  `.video-block`——结构上与正常搜索页一致，所以只能靠这两个信号判定。裁剪后的夹具
  `fixtures/cosxplay/search_no_results.html` + `CosxplayTest` 两条用例（无命中返回空、浏览流不受影响）
  把这条行为固定下来；`parseList(doc, filter)` 也因此从 `getListPage` 里拆出来便于离线测试。

**85PO（KVS）**：两个独立的真实缺陷

1. 旧选择器 `.video-item, .thumb-block, .card, a[href*='/v/']` 会把页头下拉里的 `.drop-card`
   （每页恒定的 6 个推荐卡片）当成搜索结果，于是任何关键词、任何页码的**头 6 条都一样**。
   现在只从列表容器取卡片：`#list_videos_videos_list_search_result_items`（或 `.list-videos`）
   里的 `a[href*='/v/']`，并显式移除 `.drop-card`。
2. 搜索翻页不在 URL 路径里。真实分页是 KVS 的 AJAX 块：`href` 恒为 `.../#search`，
   `data-action="ajax"`、`data-block-id="list_videos_videos_list_search_result"`，页码在
   `data-parameters="q:...;category_ids:;sort_by:;from_videos+from_albums:2"` 里。
   旧的 `/search/<关键词>/2/` 是路径形态，站点不认，第 2 页请求等于又请求了一次第 1 页。
   现在解析结果页时把分页参数抄进 `searchPagination`，第 2 页起直接用站点自己的参数拼
   `?mode=async&function=get_block&block_id=...&from_videos=N&from_albums=N`
   （还没见过分页 DOM 时按同一取值约定兜底），并补上 `X-Requested-With: XMLHttpRequest`。
3. 站点搜索页实测每页 **24** 条，`pageSize` 随之从 40 改为 24 并截断结果。

离线夹具与用例：`src/test/resources/fixtures/po85/search.html`（最小化重建：页头 `.drop-card`、
3 个 `.item`、带 `data-parameters` 的分页），`Po85Test` 覆盖条目范围、分页 URL、关键词切换与
`pageSize`，全部离线可跑。WP-Script 两站的 0 命中行为只能在线复核，仍靠
`COSXPLAY_INTEGRATION_TEST=1` / `XANIMU_INTEGRATION_TEST=1` 的在线用例。
