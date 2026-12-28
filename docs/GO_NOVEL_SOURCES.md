# go-novel-dl 原生书源（首批）

WatchReader 内置了从 [go-novel-dl](https://github.com/guohuiyuan/go-novel-dl) 迁移的首批 **6 个**书源。搜索、目录、正文解析全部在 `GoNovelSourceProvider` 中用 Kotlin + Jsoup 实现，通过 `SourceHttpClient` 发 HTTP 请求；不需要用户粘贴 JSON、安装 Legado 规则或启用 WebView。

## 已内置

| go-novel-dl 的站点 key | WatchReader 中显示的名称 | 默认地址 | 能力 |
| --- | --- | --- | --- |
| `biquge345` | 笔趣阁·345（go-novel-dl） | `https://www.xbiquge345.com` | 搜索、目录、正文 |
| `biquge5` | 笔趣阁·biquge5（go-novel-dl） | `https://www.biquge5.com` | 搜索、分页目录、分页正文 |
| `fsshu` | 笔趣阁·fsshu（go-novel-dl） | `https://www.fsshu.com` | 搜索、分页目录、分页正文 |
| `aaatxt` | 3A电子书（go-novel-dl） | `http://www.aaatxt.com` | 搜索、目录、正文 |
| `linovel` | 轻之文库（go-novel-dl） | `https://www.linovel.net` | 搜索、分卷目录、正文 |
| `shuhaige` | 书海阁（go-novel-dl） | `https://www.shuhaige.net` | 搜索、目录、分页正文 |

## 如何生效

- `SourceRepository.ensureDefaultPublicOpdsSeeded()` 在搜书、书源管理、主页、Wi-Fi 助手等入口加载时执行；首次安装会写入，以上版本升级后会补齐 6 个内置来源。
- 书源类型为 `GO_NOVEL`，与 OPDS、Legado、WebDAV 一样保存在 `book_sources` 表中，可直接在书源管理里启用、停用、设为默认源和删除。
- 书源管理页提供「添加 go-novel-dl 书源（6 个）」修复入口；「恢复内置中文与公版书源」也会恢复这些来源。
- 书源名称保留 `go-novel-dl` 后缀，站点 key 与上游 `internal/site/registry.go` 一致，便于溯源。

## 范围说明

- 上游当前注册 41 个站点；首批实现 **6 个**可完成“搜索 → 目录 → 正文”的站点。其余站点涉及登录/Cookie、动态签名、加密正文、WAF、浏览器验证或独立发现页等未迁移逻辑，因此不会在应用中伪装成可用书源。
- 不支持付费墙或登录绕过，正文抓取仍会经过 `PaywallDetector` 检查。
- `biquge5` / `fsshu` 与部分来源可能较慢；`OnlineSearchEngine` 为 `GO_NOVEL` 分配了 32 秒单源超时，`SourceHttpClient` 支持每次请求单独设置超时。
- 站点模板可能随时改版；`GoNovelSourceProviderTest` 用各站点的 HTML 片段覆盖搜索、目录、分页正文解析。上游来源与默认站点记录于提交 `262264c`（2026-12-25）。

## 继续添加站点

1. 在 `GoNovelSourceCatalog.entries` 添加条目并保持 `key` 等于 go-novel-dl 的注册 key。
2. 在 `GoNovelSourceProvider` 的 `search` / `fetchToc` / `fetchChapterContent` 分支实现站点解析，优先复用 `parse...` 内部函数。
3. 在 `GoNovelSourceProviderTest` 添加对应的 HTML 片段测试；不要加入依赖真实网络的单元测试。
