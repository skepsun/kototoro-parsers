# 酷番 / 午夜TV / Yelive 直播 接口备忘

记录三套站点在 2026-11 逆向得到的接口约定，供解析器维护时对照。线上验证脚本见
`src/test/kotlin/org/skepsun/kototoro/parsers/site/zh/{Kubb,Wuye,Yelive}IntegrationTest.kt`。

三站在中国大陆均被 Cloudflare 拦截（`www.kubb.tv` / `www.wuye.tv` 直接访问返回 403 硬阻断），
只有 `zh.yelive.tv` 用完整浏览器 UA 可直连，验证时统一走代理。

## 1. 酷番系（kubb.tv / wuye.tv）

同一套 Angular 应用 + 同一后端，`cinema` 区分主站与成人分站：

| 站点 | cinema | 主域 | 接口子域 |
| --- | --- | --- | --- |
| kubb.tv | 1 | `www.kubb.tv` | `m10.kubb.tv`（`/api`、`/v3`） |
| wuye.tv | 2 | `www.wuye.tv` | `api8.wuye.tv`（`/api`、`/v3`） |

### 签名

```
vv  = md5(publicKey + "&" + lowercase(query) + "&" + privateKey)
url = base + path + "?" + query + "&vv=" + vv + "&pub=" + publicKey
```

- `query` 必须保持请求时的原始顺序，参与签名的是整体小写后的字符串。
- 密钥对随首页 HTML 内联在 `pConfig` 中：`{"publicKey":"...","privateKey":"..."}`
  （wuye 的 `privateKey` 是单元素数组）。首页位置：
  `https://<主域>/` → 正则 `"pConfig":\{"publicKey":"([^"]+)"` / `"privateKey":(?:\[)?"([^"]+)"`。
- 页面里也出现过更长的动态 `pub`，但用静态密钥算出的签名同样被接受，无需保持会话。
- `/api`、`/v3` 路径若缺少 `v=1`，App 会补上；解析器统一显式带上 `v=1` 参与签名。

### 用到的接口

| 用途 | 地址 | 关键参数 |
| --- | --- | --- |
| 首页列表 | `{api}/list/index` | `cinema,page,cid,size,isn=0,isfree=-1` |
| 最新 | `{api}/list/GetLastAdd` | `cinema,page,size` |
| 搜索 | `{api}/list/Search` | `cinema,tags,orderby=0,page,size,desc=0,cid,label,year,language,region,isserial=-1` |
| 区域 | `{api}/home/getmyregion` | `cinema` → `info[0].applyCountry` |
| 详情 | `{v3}/video/detail` | `cinema,id=视频key,region,device=1,player=CkPlayer,tech=HLS,country=HU,lang=cns` |
| 剧集 | `{v3}/video/languagesplaylist` | `cinema,vid=视频key,cid=详情里的cid,lsk=1,taxis=0` → `info[0].playList[]` |
| 播放 | `{v3}/video/play` | `cinema,id,a,usersign=1,region,device=1,isMasterSupport=1` → `info[0].flvPathList[]` |

- `cid` 必须是点分形式（如 `0,1,4`），传 `1` 之类会返回空列表。顶级分类：
  `0,1,3` 电影、`0,1,4` 电视剧、`0,1,5` 综艺、`0,1,6` 动漫、`0,1,7` 纪录片、
  `0,1,8` 短剧、`0,1,95` 体育、`0,1,100` 游戏。
- `video/play` 的 `a`：剧集用 `0`，单片用 `1`。用错会返回 `code=1 视频不存在`，
  所以解析器先按 `a=0` 请求，失败再退到 `a=1`。
- `region` 取自 `home/getmyregion`；`detail` 用两位国家码（如 `US`），
  `play` 在站点自己的请求里出现过 `GL.`（带点）这种写法，两种都能成功。
- 单片视频的 `languagesplaylist` 只返回一条「预览」，它和视频 key + `a=1`
  返回的是同一路流，所以按「没有剧集」处理，统一成一条播放源。
- 站点对未解锁的付费内容（`isFree=false`，`unlockGold` 为所需金币）只下发
  **约 2 分钟的试看片段**：实测免费条目 HLS 时长 125 分钟，付费条目仅 2.0～2.2 分钟。
  解析器不做绕过，只在章节标题写成「预览（需 N 金币解锁）」并加「需付费」标签。
- `flvPathList[]` 同时给出 `result`（HLS 时是 m3u8，`isHls=true`）和 `dashResult`，
  m3u8 走 `pipecdn.vip`，mp4 走 `global-cdn.me`。解析器优先返回 HLS 线路。

## 2. Yelive 直播（zh.yelive.tv）

Stripchat 白标站（`WHITE_LABEL_ID=yelivetv`、`CANONICAL=https://stripchat.com`）。

| 用途 | 地址 | 说明 |
| --- | --- | --- |
| 列表 | `/api/front/v2/models?primaryTag=girls&limit=N&offset=M` | 返回多个推荐分组，首个分组是地理位置固定的推荐位 |
| 搜索 | `/api/front/v4/models/search/suggestion?query=&limit=&primaryTag=` | 只有 suggestion 接口可用 |
| 模型详情 | `/api/front/models/{id}` | 只返回 id/username/isLive 等基础字段 |
| 直播流 | `/api/front/v2/models/{id}/cam` | `cam.streamName`，需要登录态才能拿到 |
| HLS | `https://edge-hls.doppiocdn.net/hls/{streamName}/master/{streamName}.m3u8` | 站点模板 `hlsStreamUrlTemplate` |

- 列表和搜索的 `offset` 实际不生效（返回的第一页模型固定），因此解析器只加载第一页，
  并把各推荐分组去重合并。
- 头像/预览图的相对路径需要拼 `https://static-proxy.strpst.com`。
- 详情优先用 `/api/front/models/{id}`（冷启动也可靠），开播状态与流名再补一次
  `/api/front/v2/models/{id}/cam`（`cam.isCamAvailable` / `cam.streamName`）；
  只有用户名（旧数据、搜索结果）时退回搜索建议接口按用户名精确匹配。
- `streamName` 在列表数据里通常等于模型 id，解析器优先用列表里的字段。
