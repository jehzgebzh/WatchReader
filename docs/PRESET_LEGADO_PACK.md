# 预置 Legado 书源包

WatchReader v2.2.2 在 APK 内打包了用户提供的 `bookSource.json`（670 条 Legado 书源），由 `BundledLegadoPack` 流式解析，并由 `SourceRepository` 自动写入应用数据库。

## 行为

- 首次启动（或从旧版升级后首次打开）会在后台把包内 670 条书源写入 `book_sources`，`type=LEGADO`，名称、站点地址与规则内容均来自原始 JSON。
- **默认全部停用**，不会改变原有默认书源，也不会让一次聚合搜索同时请求 670 个站点。进入「书源管理」可按需启用；也可点「全部启用」明确开启全部。
- 已有的同站点 Legado 书源会保留用户原来的启用状态与内容，不会被预置包覆盖。
- 书源管理页的「补全预置 Legado 书源（670 个）」用于恢复被删除的预置条目；它只补入缺失项，不会重新启用或覆盖已有项。
- 首次迁移完成后用 SharedPreferences 标记，后续进入搜书、书源管理等页面不再全表读取 5 MB 的书源规则。
- v2.2.2 新增的 Rhino 沙箱可解析 `@js` / `<js>`；`LoginCheckJs`、`webView:true` 等仍不支持的规则会在书源列表保留警告标记，不会被静默移除。

## 数据来源

- 输入文件：`C:\Users\chenqi\Desktop\bookSource.json`
- APK 资源：`app/src/main/assets/book_sources/bookSource.json`
- 条目数：670；站点 URL 去重后 670 个
- SHA-256（与桌面输入文件完全一致）：`3a25e8a53a565e85a5afc58bc54e54f26be55184a533098ff1d938b2181de18b`

本文件仅把用户提供的来源打进软件，不保证每个第三方站点的可用性、内容合法性或长期稳定性；抓取仍遵守广告过滤与付费墙停止逻辑。
