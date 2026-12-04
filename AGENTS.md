# Repository Guidelines

本文件是本仓库的代理协作约定。通用贡献要求以 `CONTRIBUTING.md` 为准；开始修改前，应先阅读与任务相关的现有解析器、模型和工具函数，避免复制已有能力。

## 项目结构

- `src/main/kotlin/org/skepsun/kototoro/parsers/core/`：解析器基类与核心契约。
- `src/main/kotlin/org/skepsun/kototoro/parsers/model/`：内容、章节、页面、筛选及来源模型。
- `src/main/kotlin/org/skepsun/kototoro/parsers/site/<language>/`：按语言组织的站点解析器；中文源位于 `site/zh/`。
- `src/main/kotlin/org/skepsun/kototoro/parsers/util/`：网络、JSoup、JSON 等共享工具，优先复用这里的扩展。
- `src/test/kotlin/`：JUnit 5 测试，目录结构应与主代码对应。
- `src/test/resources/fixtures/`：可重复运行的离线 HTML/JSON 测试夹具。
- `kototoro-parsers-ksp/`：解析器注解处理与来源清单生成逻辑。
- `.github/summary.yaml`：KSP 生成的来源摘要；增删解析器后检查其变化。

## 构建与测试

使用仓库自带的 Gradle Wrapper。CI 使用 Temurin JDK 21 运行 Gradle，库的 JVM toolchain 目标为 8。

```bash
./gradlew compileKotlin --no-daemon
./gradlew test --no-daemon
./gradlew test --tests "org.skepsun.kototoro.parsers.site.zh.ParserNameTest" --no-daemon
./gradlew generateTestsReport --no-daemon
```

- 小范围改动先运行对应测试类，再按风险扩大到完整 `test` 或 `check`。
- 新站点至少覆盖列表、详情/章节、阅读页解析，以及站点特有的解密或 URL 处理。
- 默认测试必须离线、确定且可重复；将最小化且脱敏的响应保存到 `src/test/resources/fixtures/`。
- 真实网络测试命名为 `*IntegrationTest.kt`，使用 `@EnabledIfEnvironmentVariable` 显式启用。环境变量采用 `<SOURCE>_INTEGRATION_TEST=1`，不得让普通 `test` 隐式访问线上站点。
- `ContentLoaderContextMock` 内置离线护栏：未设置任何 `<SOURCE>_INTEGRATION_TEST=1` 时，访问非回环地址会立刻抛 `IOException` 并提示改用夹具回放，因此忘记加门控的联网测试会当场暴露而不是偶发超时。清点记录见 `docs/test-offline-inventory.md`。
- 在线验证应检查首尾图片可访问及响应类型，但不要把短期章节数量、易变化标题等不必要细节写成脆弱断言。

## 解析器实现约定

- 解析器必须使用 `@MangaSourceParser` 注册唯一、稳定的内部名称，并保持一个以 `MangaLoaderContext` 为唯一主构造参数的类。
- 不要硬编码可变域名。默认域名放在 `configKeyDomain`，请求使用解析器的 `domain`。
- 内容和章节 ID 必须与域名无关；优先用相对 URL 或站点内部 ID 调用 `generateUid`。
- 根据站点分页方式选择 `PagedMangaParser`、`SinglePageMangaParser` 或合适的现有基类。
- `availableSortOrders` 不得为空。只暴露站点真实支持的搜索、筛选和排序，不模拟不存在的能力。
- 优先使用 `util` 包中的 JSoup、网络和 JSON 扩展，以获得统一的空值处理和错误信息。
- 图片链接不能在 `getPages` 中直接得到时，可以返回中间页 URL，并在 `getPageUrl` 中解析最终地址。
- 防盗链、来源 Header 或响应改写统一通过页面 headers 或 `Interceptor` 处理，不把网络细节散落到多个方法。
- 多个同引擎站点存在相同算法时，提取窄职责的共享实现；不要为了单个站点预先设计通用框架。
- 解析失败应提供包含站点和字段上下文的错误，避免无说明的 `!!`、静默空列表或吞掉异常。
- 不绕过账号权限、付费内容或验证码，也不要把 Cookie、Token、个人账号数据及抓包中的敏感信息提交到仓库。

## 新解析器的功能完整性要求

新增解析器时必须按站点真实能力，把「排序 / 标签筛选 / 搜索 / 登录 / 域名与 UA 配置」完整做一遍；只完成列表、详情和阅读页视为未完成。开始实现前先确认每一项在站点上存在还是不存在，并在交付说明里逐项交代结论（已支持 / 站点没有 / 因权限或反爬无法实现及原因）。

- **排序**：抓取站点全部可用的排序方式，映射到 `SortOrder` 并写入 `availableSortOrders`；至少声明站点默认排序，不要只填一个能跑通的 `UPDATED`。若站点默认顺序与任何枚举都不等价，用最接近的枚举并在覆盖 `defaultSortOrder` 时说明。
- **标签与筛选**：`getFilterOptions()` 返回站点真实提供的筛选项——`availableTags`（或 `tagGroups`，分组能更好表达站点结构）、`availableStates`、`availableContentRating`、`availableContentTypes`、`availableDemographics`、`availableLocales`；同时在 `filterCapabilities` 里如实声明 `isMultipleTagsSupported`、`isTagsExclusionSupported`、`isYearSupported`、`isYearRangeSupported`、`isAuthorSearchSupported`、`isOriginalLocaleSupported`。标签 `key` 用站点内部 id 或稳定的 slug，`title` 用站点显示名。
- **搜索**：优先使用站点服务端搜索（表单参数或搜索 API），并设置 `isSearchSupported = true`；若站点允许关键字与筛选/排序组合，再设 `isSearchWithFiltersSupported = true`。不要用「本地切分全量列表」冒充搜索，也不要把站点忽略的参数当成搜索参数。
- **搜索结果兜底要过滤**：有些站点查不到时仍返回 200，正文是空态提示加「你可能喜欢」推荐卡，或直接随机推荐一批作品。这类结果必须在解析时丢弃——先定位并移除推荐区块/空态标记，无命中时返回空列表；不能把推荐内容当作搜索结果返回，也不能因站点给了结果就假定搜索可用。验证方式见 `docs/search-audit-2026-10-25.md`：两个不存在的垃圾关键字都必须返回 0 条，真实标题要能命中；用夹具把「垃圾查询 → 空列表」固化为离线测试。
- **登录**：站点存在账号体系且登录能稳定提升可访问内容（收藏、历史、会员可见章节、搜索权限等）时，实现它。只做浏览器登录用 `ContentParserAuthProvider`（`authUrl`、`isAuthorized()`、`getUsername()`，未登录抛 `AuthRequiredException`）；站点有可用的表单/API 登录时额外实现 `ContentParserCredentialsAuthProvider.login(username, password)`。只做站点真实支持的登录，不绕过付费墙、验证码或权限控制。
- **域名预设与自定义**：`configKeyDomain = ConfigKey.Domain(...)` 要列出已知的可用镜像域名而不是只写一个；请求只用 `domain`，不硬编码。站点有镜像站、图片服务器或多入口时，用 `ConfigKey.PreferredImageServer`、`ConfigKey.PreferredLanguage` 等预设覆盖。
- **UA 与其它可调项**：站点对 UA 敏感时覆盖 `userAgentKey = ConfigKey.UserAgent(UserAgents.<预设>)`（桌面站用 `CHROME_DESKTOP`，移动站用 `CHROME_MOBILE`，需要 WebView 语义时用 `JM_WEBVIEW` 或 `context.getDefaultUserAgent()`），并把该 key 加入 `onCreateConfig`。站点需要 API Key、代理地址、分区等用户可改项时，用 `ConfigKey.Text`/`ConfigKey.Toggle` 暴露并同样在 `onCreateConfig` 注册，不要在代码里写死。
- 上述能力任一项站点确实不具备时，如实留空或设为 `false` 并在交付说明里写明原因；不允许为了看起来完整而声明不存在的能力。

## 代码风格

- 遵循 `.editorconfig`：UTF-8、LF、4 空格缩进、120 字符行宽、Kotlin 尾随逗号。
- 命名遵循 Kotlin 约定：类型使用 `PascalCase`，函数和属性使用 `camelCase`，测试类使用 `*Test` 或 `*IntegrationTest`。
- 保持改动简单且聚焦：优先小型私有函数和已有抽象，不增加无当前用途的配置、依赖或兼容层。
- 注释解释站点协议、混淆或非直观约束，不复述代码；保持所在文件已有的注释语言。
- 未明确必要时不要新增依赖。确需新增时说明为何现有标准库和项目依赖无法满足。

## 工作流与提交

- 工作区可能包含用户改动；修改前后检查 `git status`，只触碰任务范围内的文件，不覆盖或清理无关变更。
- 不提交构建产物、缓存、IDE 配置、凭据、抓包文件或包含个人信息的完整网页快照。
- 除非用户明确要求，否则不要创建/切换分支、提交、推送或改写 Git 历史。
- 提交应保持单一职责，信息简洁准确。交付时报告实际运行的验证命令，以及因网络或环境原因未执行的检查。
