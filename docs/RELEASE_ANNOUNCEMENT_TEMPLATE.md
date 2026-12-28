# 腕阅（WatchReader）扒肉条阶段结项表格 & 更新公告固定模板

> 约定：以后每次结束一个「扒肉条 N 阶段」时，固定按以下 **两张总结表格 + 一份更新公告** 输出。

---

## 一、版本与技术规格表（结项必填）

| 项目 | 规格说明 |
| --- | --- |
| 应用名称 | 腕阅（WatchReader） |
| 阶段里程碑 | 扒肉条 {N} 阶段 |
| 版本号 / Build | `v{versionName}`（`versionCode = {versionCode}`） |
| 包名 | `com.watchreader` |
| 最低 SDK | API `{minSdk}`（Android `{minAndroidVersion}`） |
| 目标 / 编译 SDK | API `{targetSdk}`（Android `{targetAndroidVersion}`） |
| CPU 架构支持 | `arm64-v8a` / `armeabi-v7a` / `x86` / `x86_64` |
| 系统与框架要求 | 零 GMS（无需谷歌框架），纯 Android APK（不支持原生鸿蒙 `.hap` / LiteOS） |
| 正式签名校验 | `apksigner` V1/V2/V3 通过（同证书无损覆盖升级） |
| 包体大小 / SHA-256 | `{sizeBytes}` bytes / `{sha256}` |
| 线上更新清单 | `https://github.com/jehzgebzh/WatchReader/releases/latest/download/latest.json` |

---

## 二、阶段功能交付清单表（结项必填）

| 模块 | 核心改动与新增能力 | 状态 |
| --- | --- | --- |
| 阅读核心 | {阅读引擎/翻页/进度/分章改动} | ✅ 已完成 |
| UI 与交互 | {布局/动画/字体/书架改动} | ✅ 已完成 |
| 搜书与浏览器 | {书源/浏览器/下载限制/兜底改动} | ✅ 已完成 |
| 传书与工具 | {Wi-Fi助手/本地文件/备忘/WebView改动} | ✅ 已完成 |
| 线上更新 | {电脑端自检发包/手表端自主OTA改动} | ✅ 已完成 |
| 品牌与设备适配 | {OPPO/华为安卓/圆方屏/表冠/侧键改动} | ✅ 已完成 |

---

## 三、标准更新公告文本（直接复制发布）

```markdown
【腕阅 WatchReader】v{versionName} 更新公告（扒肉条 {N} 阶段）

📦 版本信息
- 版本号：v{versionName}（Build {versionCode}）
- 包名：com.watchreader
- 最低系统：Android {minAndroidVersion}（API {minSdk}，零 GMS 依赖，不支持原生鸿蒙 .hap）
- CPU 架构：arm64-v8a / armeabi-v7a / x86 / x86_64
- 更新方式：手表内「线上自主更新」一键在线升级 / GitHub Releases 下载覆盖安装（同签名无损保留书架与进度）

✨ 本次重点更新
1. 【核心新增】{highlight1}
2. 【体验重构】{highlight2}
3. 【搜书与工具】{highlight3}
4. 【设备适配】{highlight4}
5. 【问题修复】{highlight5}

⚠️ 升级与使用说明
- 本版本采用正式签名，旧版用户可直接在线更新或覆盖安装，原有本地书籍、在线书架、阅读进度与链接备忘均完整保留。
- {extraUsageNote}

👤 作者：@b站叫我陈大爷就好
⚠️ 声明：不可商用！！！纯为爱发电！！！
```
