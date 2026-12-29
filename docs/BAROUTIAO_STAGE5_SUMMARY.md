# 腕阅（WatchReader）扒肉条 5 阶段结项归档总结

> 归档日期：2026-12-29  
> 阶段范围：`v3.1.7`（`versionCode = 59`）→ `v3.2.4`（`versionCode = 67`）  
> 源码分支：`origin/perf/smartstack-and-legado-js`  
> 模板规范：遵循 `docs/RELEASE_ANNOUNCEMENT_TEMPLATE.md`

---

## 一、版本与技术规格表

| 项目 | 规格说明 |
| --- | --- |
| 应用名称 | 腕阅（WatchReader） |
| 阶段里程碑 | 扒肉条 5 阶段（`v3.1.7` → `v3.2.4`） |
| 版本号 / Build | `v3.2.4`（`versionCode = 67`） |
| 包名 | `com.watchreader` |
| 最低 SDK | API `24`（Android `7.0 Nougat`） |
| 目标 / 编译 SDK | API `34`（Android `14`） |
| CPU 架构支持 | `arm64-v8a` / `armeabi-v7a` / `x86` / `x86_64` |
| 系统与框架要求 | 零 GMS（无需谷歌框架），纯 Compose Foundation 零 Wear Compose 依赖，**零系统 WebView 硬依赖**（内置原生网页引擎），纯 Android APK（不支持原生鸿蒙 `.hap` / LiteOS） |
| 正式签名校验 | `apksigner` V1/V2/V3 通过（正式证书指纹 `ef5829bfe0525f94d570fc917f9372079df029fb6a9771ba5f0b98040e83fdd1`，同证书无损覆盖升级） |
| 包体大小 / SHA-256 | `2,398,390` bytes（约 `2.29 MB`） / `439babac0125ea23e0dce1bd79d378648894a40b46b4b5cd028d68c34bac150f` |
| 线上更新清单 | `https://github.com/jehzgebzh/WatchReader/releases/latest/download/latest.json` |
| GitHub Release | `https://github.com/jehzgebzh/WatchReader/releases/tag/v3.2.4` |
| 本地签名包归档 | `C:\Users\chenqi\Desktop\应用\`（按版本号有序排列 `v2.0.0` → `v3.2.4`，共 `48` 个正式签名包） |
| 质量与测试基线 | `170/170` 单元测试全通过（31 个测试类，0 失败 / 0 错误 / 0 Kotlin 编译警告）；`lintVitalRelease` 通过 |

---

## 二、阶段功能交付清单表

| 模块 | 核心改动与新增能力 | 状态 |
| --- | --- | --- |
| **阅读核心** | `PageSplitter` 升级 `ThreadLocal<TextPaint>` 消除高频分字分配；`CrownEventBus.collectCoalescedScrollDeltas` 改为单持久化帧排空协程降低 GC 抖动；保留仿真翻页与滚动阅读 60fps 零卡顿体验；网页目录抓取支持**一键下载全部目录章节**并采用磁盘流式写入（抓取千章长篇内存恒定 `< 64 KB`，自动分章入架） | ✅ 已完成 |
| **UI 与交互** | 全套纯 GPU `graphicsLayer` 动效体系（`WatchMotion.kt`：触控弹性按压、开关/进度、弹窗入场、页面切换与低配降级自动切换）；书源管理页新增**置顶本地搜源与 `.zip/.json` 压缩包检索**（`LocalSourceSearchHelper`）并彻底修复 `360px` 小圆表顶栏与窄屏按钮裁切；零 WebView 浏览器新增 `360px` 小圆表 `2×2` 多引擎切换栏、翻页自动回收位图（上限 6 张）与并发防竞态加载取消 | ✅ 已完成 |
| **搜书与浏览器** | **彻底解决华为 Watch 4 最新鸿蒙 4 砍掉系统 WebView 服务导致的网页与登录不可用问题**：全新零 WebView 原生网页引擎（`NativeWebEngine` + `NativeWebBrowserView`），纯 Compose 渲染标题/分段正文/按需下采样插图/上下页目录与 `<form>` 搜索登录；实现**多引擎容灾搜书**（`自动 / 必应 / 搜狗 / 百度 / DDG` 429 限流与人机校验自动切换 + 实时标出命中/跳过引擎 + 一键重搜）、必应 `/ck/a` Base64 与 DuckDuckGo 跳转解包、HTML `<meta refresh>` / JS `location.href` / 必应 `var u` 自动跟随；补齐完整 **RFC 6265 Cookie 引擎**（302 多跳实时携 Cookie、`Path`/缺省路径/`Domain`/`Max-Age` 优先于 `Expires`、手表重启磁盘持久化与过期自动清理）；网页抓取全链路透传 Cookie + 防盗链 Referer + JSON-LD 深层兜底，目录识别页新增「直接下载全部目录（共 N 章）」解除 150 章上限 | ✅ 已完成 |
| **传书与工具** | 手表端新增**本地可读目录保存与管理安装包**（`ApkInstallerHelper.saveApkToReadableLocalDir`，API 24–28 直写 / API 29–34 零权限 `MediaStore.Downloads` 写入 `/sdcard/Download/WatchReader/`，本地文件页新增「已存安装包」管理与导出）；Wi-Fi 无线助手新增 `POST /api/sources/login-cookie` 与手机端「同步Cookie / 已登录」入口，实现复杂 JS/滑块书源的手机辅助双通道免 WebView 登录 | ✅ 已完成 |
| **线上更新** | 线上更新页新增「仅下载保存安装包到本地目录」及本地已存 APK 管理；全应用 4 处 APK 安装入口（OTA 更新、WebView 下载、本地文件、浏览器下载）全面检测鸿蒙 4 无未知来源安装权限并明确提示可读本地路径 `/sdcard/Download/WatchReader/...`；WebView 状态检测全异步化（严格信任 `WebView.getCurrentWebViewPackage()`，杜绝装了 `org.bromite.webview` 却被鸿蒙白名单拦截的假绿灯误判，并具备运行时异常自纠错） | ✅ 已完成 |
| **品牌与设备适配** | 覆盖 `360px`–`480px` 圆形手表全矩阵（含 `CustomLinksScreen`、`WebBookBrowserScreen`、`ReaderScreen` 表冠弧条、`SourceManagerScreen` 置顶搜源、`NativeWebBrowserView` 多引擎栏）零边缘裁切；`SourceHttpClient` 绑定有界连接池与非主线程空闲连接回收；10 秒 120Hz 低配表冠压测与 18 组圆屏几何矩阵单测全绿；保留首页绿色署名 `@b站叫我陈大爷就好` 与 `不可商用！！！纯为爱发电！！！` | ✅ 已完成 |

---

## 三、阶段小版本演进与核心验证数据

### 3.1 版本演进表

| 版本 | versionCode | Commit | 核心内容 | APK 大小 | SHA-256 前 12 位 |
| --- | --- | --- | --- | --- | --- |
| `v3.1.7` | `59` | `6a294b0` | 手表端下载并保存安装包到可读本地目录 + 本地文件页已存安装包管理 | `2,302,422 B` | `395ab7624fc1` |
| `v3.1.8` | `60` | `c4c593e` | 鸿蒙 4 无权限明确提示本地 APK 路径 + 消除 WebView 假就绪误判 + 全局主线程减负 | `2,319,092 B` | `58643ca4106c` |
| `v3.1.9` | `61` | `62004fb` | 全套生动 GPU 动效与低配降级 + 圆表安全区修复 + 书源管理置顶搜索与本地压缩包检索 | `2,348,139 B` | `fab7df287f65` |
| `v3.1.10` | `62` | `c093a13` | 修复 360px 小圆表书源管理置顶搜索栏与顶栏裁切，补齐 360px 几何锁定单测 | `2,349,099 B` | `2fad6c741ec1` |
| `v3.2.0` | `63` | `f8cebe2` | **华为 Watch 4 方案 A 落地**：零 WebView 原生网页渲染器 + 表单搜索登录 + Wi-Fi 助手同步书源 Cookie | `2,374,805 B` | `daf55f091f43` |
| `v3.2.1` | `64` | `2d40d5a` | RFC 6265 `Set-Cookie`（`Path`/`Max-Age`/`Expires`）+ 302 链实时携 Cookie + 手表重启 Cookie 持久化 | `2,379,466 B` | `96ac26fb83b7` |
| `v3.2.2` | `65` | `5947e48` | 网页搜书与抓取全链路加固：多引擎容灾搜书 + 必应/DDG 跳转解包 + JS/Meta 自动跟随 + Cookie/Referer 深层抓取 | `2,388,768 B` | `dedd715b055e` |
| `v3.2.3` | `66` | `3304583` | 自动模式命中/跳过引擎可视化 + 一键切换引擎重搜 + 位图/并发竞态优化 + 360px 2×2 引擎栏 | `2,394,865 B` | `51a9194b2d68` |
| `v3.2.4` | `67` | 本次归档 | 搜书浏览器新增「直接下载全部目录（共 N 章）」解除 150 章上限 + 零 OOM 流式写入 | `2,398,390 B` | `439babac0125` |

### 3.2 核心自动化验证基线

- **全量回归**：`170/170` 单元测试（31 个测试类，较 4 阶段净增 `31` 条核心单测）+ `lintVitalRelease` 全部通过，0 失败 / 0 错误 / 0 Kotlin 编译警告。
- **零 WebView 与 Cookie 全链路验证**（`NativeWebEngineTest`，共 9 条端到端回环测试）：
  - HTML 块/插图/翻页/下载链接优先级解析；
  - 带 CSRF 与无 CSRF 隐藏字段表单登录 + `302` 跳转链实时携 Cookie；
  - 双跳 `302` 中 `Path` 边界（`/vip` 不泄露至 `/vip2`）、缺省路径、RFC 1123 `Expires`、`Max-Age` 优先及撤销；
  - 模拟手表进程重启后浏览器与书源登录态持久化存活且短效 Cookie 自动清理；
  - Wi-Fi 助手 `POST /api/sources/login-cookie` 同步闭环；
  - 必应 `/ck/a` Base64 & DuckDuckGo 链接解包与导航杂项过滤；
  - 多引擎搜书遇到 `HTTP 429` 限流与人机校验页自动切换并回传命中/跳过引擎；
  - `JS → Meta` 链式跳转单页正文抓取保存与 180 章全目录零 OOM 流式下载。
- **低配动效与圆表几何验证**（`WatchMotionAndPerfFallbackTest` / `BookPageTurnAndFeaturePagerTest` / `LocalSourceSearchHelperTest`）：覆盖低配降级、10 秒 120Hz 表冠帧合批、360px–480px 圆屏安全区（含 360px 书源置顶搜索）及本地搜源排序。

---

## 四、标准更新公告文本（直接复制发布）

```markdown
【腕阅 WatchReader】v3.2.4 更新公告（扒肉条 5 阶段）

📦 版本信息
- 版本号：v3.2.4（Build 67）
- 包名：com.watchreader
- 最低系统：Android 7.0（API 24，零 GMS 依赖，不支持原生鸿蒙 .hap）
- CPU 架构：arm64-v8a / armeabi-v7a / x86 / x86_64
- 更新方式：手表内「线上自主更新」一键在线升级 / GitHub Releases 下载覆盖安装（同签名无损保留书架与进度）

✨ 本次重点更新
1. 【核心新增】彻底攻克华为 Watch 4（最新鸿蒙 4 砍掉系统 WebView）网页与登录不可用难题：内置全新零 WebView 原生 Compose 网页引擎（包体仅 ~2.29MB），支持原生浏览网页正文/按需插图/翻页、免 WebView 表单搜索与登录，以及手机 Wi-Fi 助手一键同步书源 Cookie；搜书浏览器目录识别新增「直接下载全部目录（共 N 章）」，解除旧版 150 章上限并采用零 OOM 磁盘流式写入。
2. 【体验重构】引入全套纯 GPU 弹性动效体系（低配手表自动降级保 60fps）；书源管理页新增置顶本地搜源与 `.zip/.json` 压缩包内检索；多引擎搜书（自动/必应/搜狗/百度）遇到 429 限流或人机校验自动容灾切换，实时标出当前命中与跳过的引擎且支持一键切换重搜。
3. 【搜书与工具】全面加固网页搜书与抓取链路：自动解包必应 /ck/a Base64 与 DuckDuckGo 跳转链接、过滤搜索页杂项、自动跟随 `<meta refresh>` / JS 跳转页，全链路透传 RFC 6265 持久化 Cookie（重启手表不掉登录态）与防盗链 Referer，并启用 JSON-LD/内嵌脚本深层正文兜底；手表端支持将安装包保存到可读本地目录 `/sdcard/Download/WatchReader/` 并统一管理。
4. 【设备适配】全面适配 360px–480px 圆表安全区（修复 360px 小圆表书源置顶搜索栏与 2×2 多引擎栏防裁切）；鸿蒙 4 禁止未知来源安装时所有安装入口均明确展示本地 APK 路径，消除第三方 WebView 被系统白名单拦截时的假就绪误判。
5. 【问题修复】修复 302 登录后跳转鉴权页 401、Set-Cookie 路径越权与过期未撤销、独立浏览器重启丢 Cookie、翻页位图缓存未释放与弱网并发乱序覆盖问题，170 条单元测试与 lintVitalRelease 零警告全通过。

⚠️ 升级与使用说明
- 本版本采用正式签名，旧版用户可直接在线更新或覆盖安装，原有本地书籍、在线书架、阅读进度与链接备忘均完整保留。
- 若华为 Watch 4（鸿蒙 4）遇到系统弹窗“不允许安装未知来源应用”，请使用更新页「仅下载保存安装包到本地目录」保存至 `/sdcard/Download/WatchReader/` 后通过电脑/手机工具箱侧载覆盖安装；安装后搜书浏览器与书源登录已原生支持零 WebView 运行。

👤 作者：@b站叫我陈大爷就好
⚠️ 声明：不可商用！！！纯为爱发电！！！
```
