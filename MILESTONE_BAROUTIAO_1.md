# 腕阅（WatchReader）—「扒肉条1阶段」里程碑归档

- **里程碑名称**：扒肉条1阶段（Baroutiao Stage 1 / v1.0.0 正式基线）
- **应用版本**：`versionName = 1.0.0-baroutiao1` · `versionCode = 10`
- **包名**：`com.watchreader`（零 GMS 依赖、零厂商私有 SDK）
- **目标设备实测验证**：OPPO Watch 4 Pro（`OWW221` / Android 11 API 30 / `378×496 px @ 320 dpi` / 光学旋转表冠 `pixart_pat9125` / 线性马达 `aw-haptic-hv`），兼容标准 Wear OS 与近原生安卓手表（圆屏 & 方屏自适应）
- **正式发布包**：`releases/WatchReader-v1.0.0-baroutiao1-signed.apk`（`3,480,239 bytes` / 约 `3.32 MB`，R8 混淆压缩，通过 `apksigner` V3 正式验签）
- **安装包 SHA-256**：`C80F548DE90D11B80978BBE8F8606C10678C8E6EE9B6421BFD029709E125AC51`
- **自动化验证**：全量 32 项单元测试通过（含 12MB / 200 章流式分章与随机读取压测 `LargeBookStressTest`），`0` 失败、`0` 编译警告
- **签名证书位置**：`keystore/watchreader-release.jks`（由 `keystore.properties` 自动加载，已加入 `.gitignore`；**扒肉条2阶段必须沿用同一密钥库，确保手表覆盖升级不断数据！**）
- **证书 DN / SHA-256 指纹**：`CN=WatchReader, OU=Baroutiao, O=WatchReader, L=Local, ST=Local, C=CN` · `EF:58:29:BF:E0:52:5F:94:D5:70:FC:91:7F:93:72:07:9D:F0:29:FB:6A:97:71:BA:5F:0B:98:04:0E:83:FD:D1`

---

## 一、扒肉条1阶段已完成功能清单

### 1. 本地阅读引擎与屏幕适配
- **TXT 解析器**（`TxtBookParser`）：自动识别 UTF-8 / UTF-16 / GB18030(GBK)，低内存字节偏移流式分章（已通过 12MB / 200 章大文件压测）。
- **EPUB 解析器**（`EpubBookParser`）：零 WebView，轻量 ZIP + Jsoup 解析 EPUB 2（NCX）与 EPUB 3（NAV）。
- **AMOLED 纯黑护眼排版**：方圆屏动态安全区（`ScreenShapeSpec`），字号/行距/边距可调，新增 **3 档 OLED 护眼文字亮度**（夜间暗灰 / 柔和护眼 / 户外高亮）。
- **本地文件浏览器**（`LocalFileBrowserScreen`）：大字全宽纵向卡片，支持 `存储 / 下载 / 媒体书库(MediaStore) / 应用目录` 及 Android 11 权限兜底。

### 2. 旋转表冠双模式与触觉反馈
- **表冠全局底层拦截**（`MainActivity.dispatchGenericMotionEvent`）：同时适配标准 Wear OS `SOURCE_ROTARY_ENCODER` 与 OPPO Watch 4 Pro 光学表冠 `SOURCE_MOUSE / AXIS_VSCROLL`。
- **双模式自由切换**：
  - **角度翻页模式**：旋转累计角度超过阈值触发单页翻转（支持 `10..3000` 自由调节与独立校准页 `CrownCalibrationScreen`），支持左右滑动翻页与点击热区；
  - **无级滚动看书模式**：独立解耦 `滚动灵敏度 (1..40)` 调节与实时试滑预览框；
  - **方向反转开关** & **线性马达清脆震动反馈**（`AudioAttributes.USAGE_ASSISTANCE_SONIFICATION`）。

### 3. Wi-Fi 局域网四合一手机助手
- **嵌入式 NanoHTTPD 服务**（`WifiAssistantServer`）+ 首屏防遮挡二维码（`WifiTransferScreen`）+ 折叠式跨网段警示徽章（`⚠ 跨网段 ▾`）+ 5 秒心跳检测。
- **手机端离线 H5 四大标签页**（`assets/web/index.html`）：
  1. **传书**：流式上传大体积 `.txt` / `.epub`；
  2. **书源**：导入 Legado JSON / 订阅链接，添加 Legado Web 服务 / OPDS / WebDAV；
  3. **代搜**：手机输入书名/作者/相似内容搜手表书源并一键推书入架；
  4. **网页转书**：手机粘贴公开文章/目录页网址，分析摘要目录并自动分章下载到手表。

### 4. 线上搜书、相似推荐与多源管理
- **Android 11 现代公共根证书补丁**：通过官方 `network_security_config.xml` 内置 10 张 2022–2026 公共 Root CA（`ISRG Root X1/X2`、`SSL.com 2022`、`Certum`、`DigiCert G2/G3` 等），彻底解决老手表 HTTPS 握手失败。
- **内置 9 套合法公版 / 开放 / 免费公众章书源**：
  - 纵横中文网（免费公众章，遇 VIP 自动停止）
  - SF 轻小说（免费公众章，遇 VIP 自动停止）
  - 汉典古籍（搜书名 & 搜作者）
  - 古腾堡工程（Project Gutenberg 二级 OPDS + 简繁扩展检索）
  - 中文维基文库（MediaWiki API 自动转简体）
  - Open Library（开放图书馆）
  - Internet Archive（中文公版书库）
  - Syosetu（日本官方轻小说 API，默认关闭可一键启用）
- **通用协议扩展**：支持用户自行导入 **Legado JSON 核心子集**、**Legado Web 服务伴侣直连（手机开源阅读 App 同步书架）**、**OPDS**、**WebDAV**。
- **相似书名 & 相似内容引擎**（`SimilarBookMatcher`）：支持 4 种搜索模式（`综合 / 作品名 / 作者名 / 相似内容`）、结果匹配标签标注，以及详情页即时推荐 + 跨源一键「找相似书名 / 找相似内容」。
- **默认书源切换开关**：书源管理顶部支持 `单源 ● / ○ 聚合` 开关、`一键换源 ↻`（带震动反馈）、恢复内置源、全开开关。
- **全链路付费墙停止保护**：目录/正文/离线批量下载/网页抓书遇 VIP 或付费墙立即停止，保留已获取免费章节。

### 5. 内置电脑模式搜书浏览器 & 存储清理
- **搜书浏览器**（`WebBookBrowserScreen`）：默认桌面电脑模式（支持顶部 `电脑/手机` 一键切换）、双指捏合 + 底部 `－/＋` 单手自由缩放、表冠滚动、退出彻底销毁 WebView 省电；支持 `抓文` 与 `目录下载`（自动总结摘要与分章打包 `.txt`）。
- **离线缓存与存储管理**：阅读器快捷菜单支持 **缓存后20章 / 缓存后50章**；书架新增 **「存储清理」** 页（`StorageManagerScreen`）可查看占用并一键清空在线章节缓存与浏览器缓存。

---

## 二、数据契约（扒肉条2阶段升级必须遵守）

为确保 **扒肉条2阶段** 覆盖安装时用户的书架、阅读进度、书源、表冠手感设置 100% 无损保留：
1. **签名密钥**：必须继续使用 `WatchReader/keystore/watchreader-release.jks`（`keystore.properties`），`versionCode` 必须 `> 10`（如 `20`）。
2. **Room 数据库**：当前 `AppDatabase` 为 **v2**（表：`books`、`chapters`、`book_sources`、`search_history`）。任何表结构变更必须递增版本号并提供显式 `Migration(2, 3)`，严禁 `fallbackToDestructiveMigration()`。
3. **DataStore 关键偏好 Key（切勿随意改名）**：
   - `crown_page_threshold_v4`（表冠角度翻页阈值 `10..3000`）
   - `crown_scroll_sensitivity_v5`（滚动看书灵敏度 `1..40`）
   - `invert_crown_direction_v3`（表冠方向反转）
   - `text_brightness_level_v1`（OLED 护眼文字亮度 `0..2`）
   - `active_search_source_id_v1`（当前默认搜索书源 ID）

---

## 三、扒肉条2阶段建议规划（备忘）

后续进入 **扒肉条2阶段** 时，可直接在此稳定基线上按需扩展：
- [ ] 阅读进度双向云同步（如 WebDAV 进度同步 / Legado Web `saveBookProgress` 反向回写手机进度）
- [ ] TTS 语音听书（本地 Android TextToSpeech 锁屏后台朗读 + 表冠调音量/快进）
- [ ] 阅读统计、书签与全文关键字搜索（书内搜词跳转）
- [ ] 自动翻页（定时滚屏阅读模式）与更多自定义字体导入（`.ttf`/`.otf`）
- [ ] 蓝牙遥控器 / 耳机按键翻页适配
