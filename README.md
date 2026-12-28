# WatchReader（腕阅）

面向通用安卓智能手表（实测适配 **OPPO Watch 4 Pro**，并全面适配 **华为/荣耀安卓手表 Watch 2 / 3 / 4 安卓模式与儿童方屏表**、小米、三星、Pixel、TicWatch 等）的轻量化、零 GMS 依赖离线/在线电子书阅读器。

> **当前里程碑**：`v2.2.0`（**扒肉条 2 阶段**，详见 [docs/BAROUTIAO_STAGE2_SUMMARY.md](docs/BAROUTIAO_STAGE2_SUMMARY.md)）  
> **线上更新发布页**：[GitHub Releases](https://github.com/jehzgebzh/WatchReader/releases)  
> **作者**：`@b站叫我陈大爷就好`

## 版本与技术规格

| 项目 | 规格说明 |
| --- | --- |
| 包名 | `com.watchreader` |
| 最低 SDK | API `26`（Android `8.0 Oreo`） |
| 目标 / 编译 SDK | API `34`（Android `14`） |
| CPU 架构 | `arm64-v8a` / `armeabi-v7a` / `x86` / `x86_64` |
| 框架要求 | 零 GMS（无需谷歌框架），纯 Android APK（不支持原生鸿蒙 `.hap` / LiteOS） |

## 核心特性
- **双格式极速离线阅读**：支持 `TXT`（UTF-8/UTF-16/GB18030 自动识别、按正文智能分章）与 `EPUB`（EPUB 2/3 无 WebView 轻量化解析），后台 O(N) 异步分页、退出自动保存进度、AMOLED 纯黑主题与方圆屏动态安全区。
- **全应用向下平铺 UI**：全应用 12 个页面统一采用全宽向下平铺大字布局，彻底解决手表小屏字体显示不全问题；拆分独立「我的书架」并支持书内检索。
- **表冠双模式与实体侧键交互**：支持「角度阈值翻页 + 左右滑屏翻页」与「无级滚动看书」双模式，支持标准 Wear OS 旋转表冠、OPPO 光学表冠、华为跨轴表冠与物理侧键翻页、线性马达震动反馈。
- **Wi-Fi 无线助手与链接备忘**：扫码支持无线传书、PDF 自动转 TXT/EPUB、文件逐本询问入架、书源管理、网页转书、手机备忘录批量解析导入「链接备忘」页（纯展示复制不跳转），带跨网段/蓝牙代理检测与 Wi-Fi 保活锁。
- **多源搜书、浏览器与无 WebView 兜底**：兼容导入网站/下载站/Legado/OPDS/WebDAV；搜书浏览器采用左下角可校准悬浮菜单、历史记录与严格仅允许 TXT/EPUB 下载，缺少系统 WebView 时支持主动引导安装并自动提供纯 HTTP 极速抓书模式。
- **go-novel-dl 原生书源（首批 6 个）**：内置 Kotlin 纯 HTTP 解析器，启动时自动加入「3A电子书、笔趣阁·345、笔趣阁·biquge5、笔趣阁·fsshu、轻之文库、书海阁」，不依赖 Legado 规则或 WebView。[适配范围](docs/GO_NOVEL_SOURCES.md)
- **预置 Legado 书源包（670 个）**：内置 v2.2.2 的 Rhino 脚本引擎配套书源包，首次启动自动写入书源库并默认停用，避免一次聚合搜索同时请求数百个站点；在书源管理中可按需启用，也可一键补全。[说明](docs/PRESET_LEGADO_PACK.md)
- **线上自主更新体系**：电脑端统一正式签名 + 三项强制自检发包（[tools/release-publisher/publish_release.ps1](tools/release-publisher/publish_release.ps1)），手表端自主拉取 `latest.json` 并执行文件大小、SHA-256、包名、版本号与同证书签名三重复验，支持三层 APK 安装器。

## 构建与正式签名打包

环境要求：JDK 17、Android SDK 34（本地创建 `local.properties` 指向 SDK 路径）。

```powershell
# 运行全部单元测试并编译 Release APK
.\gradlew.bat testDebugUnitTest assembleRelease --no-daemon --console=plain
```

- 正式签名读取根目录 `keystore.properties`（指向 `keystore/watchreader-release.jks`，均已在 `.gitignore` 中排除，不会上传至仓库）。
- 电脑端统一发包与强制自检请使用 `tools/release-publisher/publish_release.ps1`。
