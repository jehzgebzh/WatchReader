# 预置 Legado 书源包（敏感内容清洗与可解析性修复）

WatchReader v2.2.6（versionCode 31）在 APK 内打包了经过离线安全与可解析性审计的 Legado 书源。原始输入为 `bookSource (2).json`（670 条），清洗后写入 475 条纯文本、结构完整且不含明显成人内容的来源。

## 清洗规则

`tools/sanitize_book_sources.py` 对每条书源按以下顺序检查，命中即移除：

1. **敏感内容**：在书源的名称、注释、分组、URL 及规则文本中检查成人和色情相关词；命中 19 条。
2. **不可解析来源**：
   - `bookSourceType != 0` 的非文本来源（漫画、听书、视频等）57 条；
   - 缺少 `searchUrl`、`ruleSearch.bookList`、`ruleToc.chapterList` 或 `ruleContent.content` 的文本来源 1 条；
   - 依赖无头 WebView 或 `loginCheckJs`，WatchReader 的纯 HTTP/Rhino 沙箱无法执行的来源 118 条。

合计移除 195 条，保留 475 条。保留项逐条通过 `SourceDeduplicator.auditSourceIntegrity`，仅包含可搜、可拉目录、可读正文的文本来源；未保留原始 670 条中的任何敏感/不可解析配置。

## 升级与默认状态

- 首次启动会在后台把 475 条写入 `book_sources`，`type=LEGADO`；默认全部停用，可在「书源管理」按需启用，或使用「全部启用」。
- 如果已经安装并写入过上一版 670 条预置包，新版本通过 `removed_v1_hashes.txt` 中 195 个 URL 的 SHA-256 精准清理旧包条目，不影响用户自行导入的其它 Legado 书源。
- 书源管理页的「补全预置书源（475）」只补入缺失项，不会重新启用或覆盖已有项。
- 迁移完成后用 SharedPreferences 标记，后续进入搜书、书源管理等页面不再全表读取预置书源规则。

## 数据来源

- 输入文件：`C:\Users\chenqi\Desktop\bookSource (2).json`
- APK 资源：`app/src/main/assets/book_sources/bookSource.json`
- 输入 SHA-256：`3a25e8a53a565e85a5afc58bc54e54f26be55184a533098ff1d938b2181de18b`
- 清洗脚本：`tools/sanitize_book_sources.py`
- 审计报告：工作区根目录 `bookSource.gemini-safe.audit.json`

此处的“敏感测试”采用可重复的离线词表与规则审计（本机没有可调用的 Gemini 检测接口）；不保证第三方模型的判定完全一致，也不保证每个站点的内容合法性或长期可用性。抓取仍遵守广告过滤与付费墙停止逻辑。
