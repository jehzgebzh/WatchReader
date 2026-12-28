# 腕阅（WatchReader）扒肉条 2 阶段结项归档 & 下次开发准备手册

> **归档日期**：2026-12-28  
> **阶段跨度**：`v2.0.0` → `v2.5.1`（`versionCode 20 → 43`）  
> **最终基线 Commit**：`86b88fb4ff2f55721c9f536d494c2692ade4f57b`（`v2.5.1` 已发布 GitHub Release）  
> **推送分支**：`origin/perf/smartstack-and-legado-js`（本地 `main` 跟踪此分支）  
> **项目定位**：零 GMS 通用 Android 智能手表离线/在线阅读器（不支持原生鸿蒙 `.hap` / LiteOS）  
> **作者**：`@b站叫我陈大爷就好`（不可商用！！！纯为爱发电！！！）

---

## 一、版本与技术规格表（结项必填）

| 项目 | 规格说明 |
| --- | --- |
| 应用名称 | 腕阅（WatchReader） |
| 阶段里程碑 | 扒肉条 2 阶段（最终结项归档） |
| 版本号 / Build | `v2.5.1`（`versionCode = 43`） |
| 包名 | `com.watchreader` |
| 最低 SDK | API `26`（Android `8.0`） |
| 目标 / 编译 SDK | API `34`（Android `14`） |
| CPU 架构支持 | `arm64-v8a` / `armeabi-v7a` / `x86` / `x86_64` |
| 系统与框架要求 | 零 GMS（无需谷歌框架），纯 Android APK（不支持原生鸿蒙 `.hap` / LiteOS） |
| 正式签名校验 | `apksigner` V1/V2/V3 通过（证书 SHA-256 `ef5829bfe0525f94d570fc917f9372079df029fb6a9771ba5f0b98040e83fdd1`，同证书无损覆盖升级） |
| 包体大小 / SHA-256 | `2,214,103` bytes（约 2.11 MB） / `ac7e6422f1b823a64496cbec339508c4609bca37b9849bd2fabf60db0451d6f7` |
| 线上更新清单 | `https://github.com/jehzgebzh/WatchReader/releases/latest/download/latest.json` |
| GitHub Release | `https://github.com/jehzgebzh/WatchReader/releases/tag/v2.5.1` |
| 自动化测试覆盖 | 20 个测试类 / **89 条单元测试 100% 通过**（`FAILURES=0, ERRORS=0`） |
| 代码资产规模 | 77 个 Kotlin 源码文件（31,278 行）、16 个独立 UI 页面 |

---

## 二、阶段功能交付清单表（结项必填）

| 模块 | 核心改动与新增能力 | 状态 |
| --- | --- | --- |
| 阅读核心 | 后台 O(N) 异步分页消除卡死与 ANR；恢复翻页模式左滑退出；阅读进度多时机自动保存/恢复；本地 TXT/EPUB 与在线书**安全再次分章节**（字节偏移/规范标题/比例三重映射保进度）；自定义在线下载章数（全本/1~2000/非法值安全回退） | ✅ 已完成 |
| UI 与交互 | 全应用 16 页面统一为全宽向下平铺大字布局，彻底解决手表小屏截断与横向按钮溢出；清理首页动画开销与冗余嵌套提升流畅度；首次启动识表卡片确认后永久隐藏；新增独立「书籍」链接展示页与二维码；首页底部新增作者署名及「不可商用！！！纯为爱发电！！！」免责声明 | ✅ 已完成 |
| 搜书与浏览器 | 沙盒 Rhino `@js/<js>` 书源脚本引擎；本地 ZIP/JSON 书源包导入与规则修复；书源登录 & Cookie 持久化；智能去重、离线规则体检、24 源并发限流与轻量化 DB Projection；**原著/外传/同人三类可配选书权重**；**全 11 条书源路径作者名严格精确匹配**；搜完不满**一键手动换源/下一批 24 源**；搜书浏览器解除下载限制、新增主动下载入口（携 Cookie/UA/Referer）与持久化下载记录 | ✅ 已完成 |
| 下载、传书与 WebView | 全链路**暂停、HTTP Range 206 断点续传、切后台/杀进程恢复、4 重字节完整性校验**（200/ETag/长度变化安全回退不拼接坏包）；独立**「WebView 下载」页 + 自主坏包自愈服务**（已有有效包直接装、损坏自动删源换镜重下）；Wi-Fi 助手支持 PDF 转书、手机备忘录批量解析导入「链接备忘」与选书权重同步 | ✅ 已完成 |
| 线上更新 | 电脑端 `tools/release-publisher/publish_release.ps1` 唯一发包入口 + 强制三项自检（完整性/SHA-256、V3 正式证书、包名与版本递增）；手表端内置 `latest.json` 源自主检测、支持断点续传下载与同签名复验，失败自动清理且不损数据 | ✅ 已完成 |
| 品牌与设备适配 | `minSdk` 降至 26，覆盖 OPPO/一加/小米/三星/Pixel/TicWatch 及华为安卓手表（Watch 2/3/4/儿童表安卓容器，不含原生鸿蒙）；修复华为圆屏误判、补全安全区、表冠跨轴与侧键翻页；修复华为手表应用内 APK/WebView 安装（优先 `PackageInstaller.Session` + `ApkInstallStatusReceiver` 拉起确认弹窗 + FileProvider/ClipData 兜底 + 导出 `Download/WatchReader/` 手动安装） | ✅ 已完成 |

---

## 三、标准更新公告文本（直接复制发布）

```markdown
【腕阅 WatchReader】v2.5.1 更新公告（扒肉条 2 阶段结项版）

📦 版本信息
- 版本号：v2.5.1（Build 43）
- 包名：com.watchreader
- 最低系统：Android 8.0（API 26，零 GMS 依赖，不支持原生鸿蒙 .hap）
- CPU 架构：arm64-v8a / armeabi-v7a / x86 / x86_64
- 更新方式：手表内「线上自主更新」一键在线升级 / GitHub Releases 下载覆盖安装（同签名无损保留书架与进度）

✨ 本次重点更新
1. 【核心新增】全链路下载支持暂停、HTTP Range 206 断点续传、杀进程恢复与 4 重完整性校验；新增独立「WebView 下载」页面与自主坏包自愈服务；新增在线搜书原著/外传/同人选书权重、自定义下载章数、作者精确匹配及本地/在线书安全再次分章节。
2. 【体验重构】全应用 16 个页面统一向下平铺大字卡片，消除小屏文字截断与卡顿；首页首启适配确认后不再弹出；新增独立「书籍」链接页及首页「不可商用！！！纯为爱发电！！！」声明。
3. 【搜书与工具】支持 Rhino @js/<js> 书源脚本、本地 ZIP/JSON 书源包导入、登录书源 Cookie 保存、搜后一键手动换源；搜书浏览器解除下载限制，支持主动下载与持久化下载记录；Wi-Fi 助手支持各品牌手机备忘录批量导入「链接备忘」。
4. 【设备适配】深度适配华为安卓手表（Watch 2/3/4/儿童表）及主流圆/方屏安卓表；修复华为手表 WebView 与应用内 APK 安装失败问题，支持 Session 安装、缓存重试与导出手动安装。
5. 【问题修复】修复翻页卡死与左滑返回冲突、全 11 条书源路径作者模糊串源漏洞、断点续传 Content-Length 异常误标完成等关键缺陷。

⚠️ 升级与使用说明
- 本版本采用正式签名，旧版用户可直接在线更新或覆盖安装，原有本地书籍、在线书架、阅读进度与链接备忘均完整保留。
- 如手表无外网或缺少 WebView 组件，可进入独立「WebView 下载」页自主下载安装，或直接使用「无 WebView 极速抓书模式」与「Wi-Fi 无线助手」。

👤 作者：@b站叫我陈大爷就好
⚠️ 声明：不可商用！！！纯为爱发电！！！
```

---

## 四、版本演进流水账（`v2.0.0` → `v2.5.1`）

| 版本 | versionCode | 关键 Commit | 主要交付内容 |
| --- | :---: | --- | --- |
| `v2.0.0` – `v2.2.0` | `20 → 25` | `8c69a31` | 异步分页防卡死、左滑退出、独立书架、空白链接备忘 + Wi-Fi 导入手机备忘录、WebView 缺失引导、电脑端自检发包 + 手表 OTA、华为安卓表基础适配 |
| `v2.2.1` | `26` | `8cec827` | SmartStack 滚动/表冠吸附合并/冷启动优化 |
| `v2.2.2` | `27` | `deedb7f` | 沙盒 Rhino `@js/<js>` Legado 书源脚本引擎 |
| `v2.2.3` | `28` | `9c7f4b2` | 书源智能去重、离线规则体检、24 源并发限流、可筛选换源器 |
| `v2.2.4` – `v2.2.6` | `29 → 31` | `dbd4601` / `f8769e4` / `82baeea` | 紧凑布局调整与全子页面小屏防溢出加固 |
| `v2.2.7` | `32` | `ceec01f` | `BookSourceSummary` 轻量查询与大书源列表懒加载 `configJson` |
| `v2.2.8` – `v2.2.9` | `33 → 34` | `b50e922` / `e2f80ca` | 独立「书籍」链接展示页；全应用统一回切全宽向下平铺大字布局 |
| `v2.3.0` – `v2.3.3` | `35 → 38` | `c629a67` / `5cf39de` / `333a49d` / `572afe6` | 本地 ZIP/JSON 书源压缩包导入、书源登录 Cookie、书籍页公告文案、首页流畅度优化 + 首启卡片永久关闭、浏览器解除下载限制与持久化记录 |
| `v2.4.0` | `39` | `ddd8737` / `421e2f8` | WebView 主动下载、选书权重、全 11 条路径作者精确匹配、自定义下载章数、安全再次分章 |
| `v2.4.1` | `40` | `ebd2594` | 华为手表 WebView/APK 应用内安装修复（`PackageInstaller.Session` + Receiver）、搜后手动换源 |
| `v2.4.2` | `41` | `d055c5e` / `5f55a47` / `093471d` | 全链路暂停/HTTP Range 206 断点续传/进程重启恢复/4 重完整性校验 |
| `v2.5.0` | `42` | `5705bbd` | 独立「WebView 下载」页面与自主坏包自愈后台服务（实网验证坏包自动清理+镜像重下+签名验证） |
| `v2.5.1` | `43` | `86b88fb` | 首页作者署名下方新增「不可商用！！！纯为爱发电！！！」声明 |

---

## 五、核心架构与代码地图（下次开发速查）

### 1. 关键引擎与数据层
- **下载引擎**：`app/src/main/java/com/watchreader/engine/download/ResumableHttpDownloader.kt`（统一 Range 206 续传、断点元信息 `.meta.json`、4 重完整性校验）
- **安装与 OTA**：
  - `engine/update/ApkInstallerHelper.kt`、`engine/update/ApkInstallStatusReceiver.kt`（华为 API 28+ 优先 Session + 确认弹窗拉起 + FileProvider/ClipData + 导出 `Download/WatchReader/`）
  - `engine/update/WatchUpdateManager.kt`（手表端自主 OTA 拉取/续传/校验）
  - `tools/release-publisher/publish_release.ps1`（电脑端唯一发包脚本 + 三项强制自检）
- **WebView 体检与自愈**：
  - `engine/web/WebViewHealthManager.kt`（系统/华为/开源 WebView 状态检测、镜像源配置、安装触发）
  - `engine/web/WebViewDownloadService.kt`（独立前台/后台自主服务，最多 2 次坏包自愈，区分用户取消/空间不足不死循环）
  - `engine/web/BrowserDownloadManager.kt`、`BrowserDownloadHistoryStore.kt`（浏览器下载与历史持久化）
- **搜书、书源与阅读**：
  - `engine/source/OnlineSearchEngine.kt`、`OnlineModels.kt`、`SimilarBookMatcher.kt`（24 源并发限流、三类选书权重、精确作者过滤）
  - `engine/source/LegadoJsEngine.kt`（沙盒 Rhino `@js/<js>` 执行器）
  - `data/repo/BookRepository.kt`、`SourceRepository.kt`（无损再分章、手动换源与未搜批次调度、轻量化 Projection）
  - `data/prefs/ReaderPreferences.kt`（选书权重、自定义下载章数、OTA/WebView 镜像源、首启适配状态）

### 2. 16 个独立 UI 页面（`com.watchreader.ui`）
`HomeHubScreen` · `BookshelfScreen` · `ReaderScreen` · `OnlineSearchScreen` · `SourceManagerScreen` · `WebBookBrowserScreen` · `BrowserSettingsScreen` · `WifiTransferScreen` · `LocalFileBrowserScreen` · `CustomLinksScreen` · `BooksLinkScreen` · `WebViewDownloadScreen` · `AppUpdateScreen` · `StorageManagerScreen` · `DeviceAdaptScreen` · `CrownCalibrationScreen`

### 3. 自动化测试矩阵（20 类 / 89 用例）
- 下载与自愈：`ResumableDownloadTest`、`WebViewAutonomousServiceTest`、`PhoneMemoAndWebViewTest`、`OnlineUpdateEngineTest`
- 书源与搜索：`OnlineBookSourceEngineTest`、`AuthorExactSearchSourcePathsTest`、`SearchWeightsAuthorAndReSplitTest`、`LegadoJsEngineTest`、`SourceArchiveAndLoginTest`、`SourceManagementEnhancementTest`、`SimilarBookMatcherTest`
- 解析与阅读：`TxtBookParserTest`、`EpubBookParserTest`、`LargeBookStressTest`、`WebBookExtractorTest`
- 设备与工具：`HuaweiWatchCompatTest`、`HuaweiInstallAndManualSourceSwitchTest`、`CrownTurnAccumulatorTest`、`WifiAssistantServerTest`、`Baroutiao2EnginesTest`

---

## 六、踩坑与工程避雷指南（务必保留）

1. **华为手表应用内安装**：Android 9+（API 28+）华为表直接走 `PackageInstaller.Session` 时，必须通过 `BroadcastReceiver`（`ApkInstallStatusReceiver`）接收 `STATUS_PENDING_USER_ACTION` 并从 `Intent.EXTRA_INTENT` 拉起系统确认页，否则安装会静默卡住。
2. **单元测试内置 HTTP 服务器**：Android `testDebugUnitTest` 针对 `android.jar` 编译，不可用 `com.sun.net.httpserver.HttpServer`，统一使用项目自带依赖 `fi.iki.elonen.NanoHTTPD` 构造本地真 HTTP/Range 测试。
3. **Windows PowerShell 5.1 编码陷阱**：`Get-Content` 默认按 GBK/ANSI 读取，解析含中文的 UTF-8 `latest.json` 会出错；脚本内统一用 `[System.IO.File]::ReadAllText($path, [System.Text.Encoding]::UTF8) | ConvertFrom-Json`。
4. **Kotlin 2.x Lambda 限制**：不要在 `call.execute().use { ... }` 这类内联 lambda 里直接写 `continue`/`break`，改用局部标志变量 + `return@use`。
5. **WebView 镜像架构差异**：Bromite 同时提供 32 位 `arm_SystemWebView.apk`（53 MB）与 64 位 `arm64_SystemWebView.apk`（99 MB）；Cromite 仅提供 `arm64`（305 MB），32 位 `arm` 路径返回 404，镜像回退链已按 ABI 区分。
6. **签名与安全红线**：
   - `keystore/watchreader-release.jks` 与 `keystore.properties` 严格 gitignore，**绝不提交到 Git**；
   - 不得引入任何 GMS 依赖、原生鸿蒙 `.hap` 工程或版权/违规内置书源包；
   - 默认推送至 `origin/perf/smartstack-and-legado-js`（`origin/main` 分叉于早期 `e8a14ff`，切勿对 `origin/main` 强推）。

---

## 七、下次开发（扒肉条 3 阶段）起步准备清单

### 1. 环境与基线起手式
- **起始版本号**：下一版从 **`versionCode = 44`**（`v2.6.0` 或 `v3.0.0`）递增。
- **标准验证与发包命令**：
  ```powershell
  # 1. 全量单元测试
  .\gradlew.bat testDebugUnitTest --rerun-tasks

  # 2. 电脑端统一发包（含 R8 正式签名 + 三项强制自检 + GitHub Releases + 复制 APK 到桌面）
  powershell -ExecutionPolicy Bypass -File .\tools\release-publisher\publish_release.ps1 `
    -Target GitHubRelease `
    -GitHubRepo "jehzgebzh/WatchReader" `
    -CopyToDesktop `
    -Changelog "本版本更新摘要"
  ```
- **发布后必验项**：检查 `latest.json` 与 APK 直链 HTTP 200、SHA-256 与包体大小一致、推送源码至 `origin/perf/smartstack-and-legado-js`（不执行 `adb install`，留给用户手表 OTA 实测）。

### 2. 建议在扒肉条 3 阶段评估/推进的候选项
1. **Git 分支收敛（可选）**：确认是否将 `perf/smartstack-and-legado-js` 合并或切换为 GitHub 默认主分支，减少后续分支维护心智负担。
2. **手表实机深度体验验收**：重点在华为安卓表 / OPPO / 小米表上验证 `v2.5.1` 的在线 OTA 升级、独立 WebView 下载页自愈安装、以及断网暂停后 Range 206 续传。
3. **阅读体验进阶方向**：
   - 听书 / 离线 TTS 朗读（适配蓝牙耳机 + 后台通知栏控播）；
   - 书签、划线笔记与阅读统计（通过 Wi-Fi 助手导出备份）；
   - 书架分组 / 置顶 / 多端 Wi-Fi 进度与配置备份还原（含书源、选书权重、链接备忘一键打包迁移）；
   - 在线书整本缓存队列可视化管理（复用 `ResumableHttpDownloader` 断点能力与自动预读下一章）。
