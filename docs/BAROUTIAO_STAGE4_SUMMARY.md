# 腕阅（WatchReader）扒肉条 4 阶段结项归档总结

> 归档日期：2026-12-29  
> 阶段范围：`v3.0.7`（`versionCode = 51`）→ `v3.1.6`（`versionCode = 58`）  
> 基线提交：`7daa0d2`（分支 `origin/perf/smartstack-and-legado-js`）  
> 模板规范：遵循 `docs/RELEASE_ANNOUNCEMENT_TEMPLATE.md`

---

## 一、版本与技术规格表

| 项目 | 规格说明 |
| --- | --- |
| 应用名称 | 腕阅（WatchReader） |
| 阶段里程碑 | 扒肉条 4 阶段（`v3.0.7` → `v3.1.6`） |
| 版本号 / Build | `v3.1.6`（`versionCode = 58`） |
| 包名 | `com.watchreader` |
| 最低 SDK | API `24`（Android `7.0 Nougat`） |
| 目标 / 编译 SDK | API `34`（Android `14`） |
| CPU 架构支持 | `arm64-v8a` / `armeabi-v7a` / `x86` / `x86_64` |
| 系统与框架要求 | 零 GMS（无需谷歌框架），纯 Compose Foundation 零 Wear Compose 依赖，纯 Android APK（不支持原生鸿蒙 `.hap` / LiteOS） |
| 正式签名校验 | `apksigner` V1/V2/V3 通过（正式证书指纹 `ef5829bfe0525f94d570fc917f9372079df029fb6a9771ba5f0b98040e83fdd1`，同证书无损覆盖升级） |
| 包体大小 / SHA-256 | `2,289,720` bytes（约 `2.18 MB`） / `bfc0a14e9702f50c12c1a41821ef024599f3eb39a250d595be1d4764447e5251` |
| 线上更新清单 | `https://github.com/jehzgebzh/WatchReader/releases/latest/download/latest.json` |
| GitHub Release | `https://github.com/jehzgebzh/WatchReader/releases/tag/v3.1.6` |
| 本地签名包归档 | `C:\Users\chenqi\Desktop\应用\`（按版本号排列 `v2.0.0` → `v3.1.6`，共 `39` 个正式签名包） |
| 质量与测试基线 | `139/139` 单元测试全通过（28 个测试类，0 失败 / 0 错误 / 0 Kotlin 编译警告）；`lintVitalRelease` 通过 |

---

## 二、阶段功能交付清单表

| 模块 | 核心改动与新增能力 | 状态 |
| --- | --- | --- |
| **阅读核心** | 新增仿真书籍翻页效果（`BookPageTurnPhysics` + `BookPageTurnViewport`，保留滚动模式 `LazyColumn` 100% 不变）：支持手指跟手拖拽翻页/取消回弹、点击/表冠/侧键翻页、连续快速翻页即时打断、弧形纸页翻卷边缘/书脊高光/投影与暗场层次；打通在线与本地书籍全链路「自由选章」（`ChapterPickerHelper` + 升级版目录页）：支持按章名实时检索、直达章号跳转（`520`/`第520章`/`#520`）、手表免打字快捷跳转栏（`首章 / 当前 / 50% / 末章 / 正倒序 / ±10 / ±100`）、在线刷新目录/换源与本地重新分章；强化目录空列表与加载失败状态机（取消竞态加载任务、空目录自动刷新、非粘滞错误态与一键重试兜底） | ✅ 已完成 |
| **UI 与交互** | 首页全面重构为 **5 页横置翻页式中心**（`HorizontalPager` + `HomeCrownPagerStepper` 表冠逐页切换，跨页跳转后记忆当前页位）：首页（第 0 页）独立专用于「看书」（继续阅读卡片直达选章 + 我的书架），其余功能按职责清晰划分为 4 页（`功能 1/4 找书与书源`、`功能 2/4 导书与缓存`、`功能 3/4 表冠与设备`、`功能 4/4 工具与更新`）；全应用剩余 11 个可滚动页面与菜单弹窗全部升级为 Vsync 单帧合并表冠滚动；书架每本书（在线+本地）及阅读器顶/底栏、菜单、报错页全部提供一键「选章」入口；全方位根治滑动卡顿：预烘焙 `drawWithCache` 零逐帧 Shader、纯 2D GPU `translationX` + OLED 单片黑幕零离屏 FBO、全局关闭 Overscroll 过滚、调优 Pager 惯性阈值、扁平零着色器 OLED 卡片与零分配文本 fast-path | ✅ 已完成 |
| **搜书与浏览器** | 彻底修复「强制抓取」把推荐榜、同站其他小说、首页/404 广告页当正文抓回的问题：`WebBookExtractor` 主动剔除推荐/排行/简介/评论/模板块，禁止兜底抓取原始 `doc.body()`，新增 `refineToTightestProseContainer` 精准收敛最紧正文容器、`verifyPageMatchesOriginalBook` 校对原书名/域名防劫持与错书、`isLikelyNonChapterJunk` 拦截垃圾页；`LegadoSourceProvider` 用白名单 `findChapterTextInJson` 替换原始最长字段盲猜，并将原书名与章节名贯通 `BookRepository` 与 `OnlineSearchEngine` | ✅ 已完成 |
| **传书与工具** | 桌面发包与本地归档流程统一升级：整理并归档 `v2.0.0` → `v3.1.6` 共 39 个正式签名 APK 至 `C:\Users\chenqi\Desktop\应用\`（按 `v{versionName}_code{versionCode}_WatchReader-signed.apk` 版本号有序排列）；`tools/release-publisher/publish_release.ps1` 的 `-CopyToDesktop` 参数改为自动同步到该目录，并与 GitHub Releases + 源码仓保持双通道同步 | ✅ 已完成 |
| **线上更新** | 根治华为手表 OTA 升级误报「安装包签名证书与当前应用不一致，无法无损升级」的 Bug：暂存包名由 `.apk.staged` 改为标准 `.apk` 后缀（`watchreader-update-staged.apk`，兼容华为 `HwPackageParser`）；在 `WatchUpdateManager` 实现 **4 层 APK 证书校验链**（`GET_SIGNING_CERTIFICATES \| GET_SIGNATURES` 及 `flags = 0` 兜底 → 合并新旧签名集 → 纯 Java `JarFile` V1 证书 SHA-256 解析 → `manifest.signerSha256` 联合校验，真假签名仍严格拒绝并输出 8 位指纹诊断）；支持复用已校验安装包并在更新页新增「切换系统安装器重试」按钮 | ✅ 已完成 |
| **品牌与设备适配** | 深度完成 5 页横置首页的**圆表几何适配**：在 `ScreenShapeSpec` / `RoundScreenGeometry` 中增加圆弦安全边距参数（`homeHeaderTopDp`/`homeHeaderHorizontalInsetDp`/`homeContentHorizontalDp`/`homeContentBottomDp`）并联动三档边距模式；圆表底部采用贴合圆形表圈弧线的弧形页码圆点指示器（Canvas 脏区缩减约 90%），并对 `<= 200dp` 小圆表自动启用紧凑排版；通过数学几何单测证明 6 种主流圆表尺寸（`360px`..`480px`）× 3 档边距全部 100% 严格落于表盘圆内；持续保留首页绿色作者署名 `@b站叫我陈大爷就好` 与 `不可商用！！！纯为爱发电！！！` | ✅ 已完成 |

---

## 三、阶段小版本演进与核心验证数据

### 3.1 版本演进表

| 版本 | versionCode | Commit | 核心内容 | APK 大小 | SHA-256 前 12 位 |
| --- | --- | --- | --- | --- | --- |
| `v3.0.7` | `51` | `e091612` | 强抓正文防串书/防推荐页/防跨域劫持 + JSON 正文字段白名单 | `2,244,468 B` | `44788d4c9d10` |
| `v3.1.0` | `52` | `8025129` | 仿真书籍翻页效果（滚动不变）+ 独立功能页表冠浏览 + 全应用表冠单帧合并流畅优化 | `2,274,263 B` | `5bbef60cc8a9` |
| `v3.1.1` | `53` | `a0ddade` | 首页改为 5 页横置翻页式结构（首页独立看书 + 4 页功能分组） | `2,273,258 B` | `6757c90119d5` |
| `v3.1.2` | `54` | `72300f2` | 5 页横置首页圆表深度适配（圆弦安全区 + 底部表圈弧形指示器 + 小圆表紧凑排版） | `2,277,272 B` | `8f3324e404bd` |
| `v3.1.3` | `55` | `9c70577` | 全方位滑动卡顿根治（零逐帧 Shader + 零离屏 FBO + 零过滚 + 扁平 OLED 卡片） | `2,278,156 B` | `ff0cf9994941` |
| `v3.1.4` | `56` | `7cabc26` | 修复华为手表 OTA 误报签名不一致（`.apk` 暂存名 + 4 层证书解析 + 系统安装器重试） | `2,279,288 B` | `8b4188d763b0` |
| `v3.1.5` | `57` | `7daa0d2` | 在线与本地书架自由选章（章名检索 / 直达章号 / 免打字快跳 / 全入口直达） | `2,286,575 B` | `9ec3f222fe66` |
| `v3.1.6` | `58` | `7daa0d2` | 补强在线与本地目录为空/加载失败时的状态机与恢复兜底，补齐 6 组选章单测 | `2,289,720 B` | `bfc0a14e9702` |

> 注：提交 `be682cd` 同步将发包脚本 `-CopyToDesktop` 输出目录与全部历史正式签名包统一归档至 `C:\Users\chenqi\Desktop\应用\`。

### 3.2 核心自动化验证与性能基线

- **全量回归**：`139/139` 单元测试（28 个测试类）+ `lintVitalRelease` 全部通过（0 失败 / 0 错误 / 0 Kotlin 编译警告）。
- **翻页物理与零分配基准**（`BookPageTurnAndFeaturePagerTest`）：10,000 帧连续原生字段物理计算无对象分配，满足手表 60fps 滑动预算。
- **圆表几何数学证明**（`BookPageTurnAndFeaturePagerTest`）：覆盖 `360px` / `390px` / `416px` / `454px` / `466px` / `480px` 共 6 种圆形表盘 × `COMPACT / BALANCED / COMFORT` 3 档边距，`isRectInsideCircle` 全部严格为 `true`。
- **华为 OTA 签名解析实测**（`OnlineUpdateEngineTest`）：覆盖真实签名 APK 的 `JarFile` V1 证书提取、华为 OEM 返回空签名时走 SHA-256 + `manifest.signerSha256` 放行路径，以及真实证书篡改时的严格拒绝路径。
- **自由选章与空/失败目录恢复**（`ChapterPickerHelperTest`）：覆盖 6 组用例——中文/数字/井号章号直达、关键词筛选与正倒序定位、免打字步进与百分比跳转、在线空目录自动刷新、在线加载失败非粘滞错误态、本地无章节重分章引导。

---

## 四、标准更新公告文本（直接复制发布）

```markdown
【腕阅 WatchReader】v3.1.6 更新公告（扒肉条 4 阶段）

📦 版本信息
- 版本号：v3.1.6（Build 58）
- 包名：com.watchreader
- 最低系统：Android 7.0（API 24，零 GMS 依赖，不支持原生鸿蒙 .hap）
- CPU 架构：arm64-v8a / armeabi-v7a / x86 / x86_64
- 更新方式：手表内「线上自主更新」一键在线升级 / GitHub Releases 下载覆盖安装（同签名无损保留书架与进度）

✨ 本次重点更新
1. 【核心新增】阅读器翻页模式新增仿真书籍翻页效果（跟手拖拽/回弹/纸页卷边与投影，原有滚动阅读模式完整保留）；在线与本地书架全面支持「自由选章」——支持章名搜索、直达章号、免打字快跳栏（首章/当前/50%/末章/正倒序/±10/±100），并补齐目录为空或加载失败时的自动刷新、在线换源与本地重分章兜底。
2. 【体验重构】首页升级为 5 页横置翻页式中心：第 1 页独立专用于「看书」（继续阅读直达选章 + 我的书架），其余功能清晰归入 4 个独立页面且支持表冠流畅切页；全方位根治滑动卡顿（零逐帧 Shader、纯 2D GPU 平移零离屏 FBO、全局禁用过滚抖动、全应用表冠 Vsync 单帧合并与扁平 OLED 卡片）。
3. 【搜书与工具】彻底修复强制抓取正文时误抓推荐榜、其他小说或 404 广告页的问题（原书名/域名双重校验 + 最紧正文容器收敛 + JSON 正文字段白名单）；本地发包脚本支持同步归档正式签名包至桌面应用目录并按版本号自动排序。
4. 【设备适配】针对圆形手表深度重构 5 页横置首页的圆弦安全边距与底部表圈弧形页码圆点指示器，自动适配 360px–480px 全尺寸圆表与小表盘紧凑布局，边缘零裁切。
5. 【问题修复】彻底修复华为手表线上更新误报「签名证书不一致」的问题（采用标准 .apk 暂存名 + 4 层 APK 签名校验链 + 切换系统安装器重试），139 条单元测试与 lintVitalRelease 零警告全通过。

⚠️ 升级与使用说明
- 本版本采用正式签名，旧版用户可直接在线更新或覆盖安装，原有本地书籍、在线书架、阅读进度与链接备忘均完整保留。
- 华为手表若当前版本低于 v3.1.4，因旧版内校验器仍为旧逻辑，请先用 v3.1.6 正式签名包手动覆盖安装一次（同签名无损保留数据），升级至 v3.1.4 及以上后即可正常使用手表内一键线上更新。

👤 作者：@b站叫我陈大爷就好
⚠️ 声明：不可商用！！！纯为爱发电！！！
```

---

## 五、下阶段（扒肉条 5 阶段）衔接备忘

- **当前基线**：代码仓 `origin/perf/smartstack-and-legado-js`、GitHub Releases `v3.1.6`（`versionCode = 58`）与本地 `C:\Users\chenqi\Desktop\应用\`（39 个签名包）三端完全一致；下一版本号 `versionCode` 从 `59` 起步。
- **性能红线（持续守护）**：
  1. 禁止在 `drawWithContent` / `Canvas` 逐帧创建 `Brush.horizontalGradient` / `Brush.verticalGradient`，一律在 `Modifier.drawWithCache` 预烘焙后用 `withTransform` 复用。
  2. 禁止在手表复杂整页容器滑动期使用 `rotationY` 或 `alpha < 1f`（会触发全屏离屏 FBO `saveLayer` 掉帧），统一使用 2D `translationX` + OLED 单片黑色遮罩。
  3. 保持 `LocalOverscrollConfiguration provides null` 全局禁用过滚着色器，避免低端手表边缘回弹卡顿。
- **双通道发包约定**：继续统一执行 `tools/release-publisher/publish_release.ps1 -Target GitHubRelease -GitHubRepo "jehzgebzh/WatchReader" -CopyToDesktop -ChangelogFile <utf8-file>`，同时更新 GitHub Releases、本地 `C:\Users\chenqi\Desktop\应用\` 与 `origin/perf/smartstack-and-legado-js`，严守不入库 `keystore/` 与 `keystore.properties`。
