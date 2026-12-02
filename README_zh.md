<div align="center">

# 墨阅漫画（Moyue Comic）

**专为墨水屏设备打造的极简、纯离线本地漫画阅读器。**

[![Release](https://img.shields.io/github/v/release/KLsingDis/moyue-comic?style=flat-square)](https://github.com/KLsingDis/moyue-comic/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-black.svg?style=flat-square)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Android%207.0%2B%20(API%2024%2B)-lightgrey.svg?style=flat-square)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9.24-7F52FF.svg?style=flat-square)](https://kotlinlang.org)
[![Offline Only](https://img.shields.io/badge/Network-无%20INTERNET%20权限-000000.svg?style=flat-square)](app/src/main/AndroidManifest.xml)

[English](README.md) | **简体中文**

</div>

---

## 项目简介

**墨阅漫画（Moyue Comic）** 是一款面向墨水屏 Android 平板及电纸书设备（如 BOOX / Onyx、掌阅、Meebook、Bigme 等）开源的本地漫画阅读器。应用直接随机访问本地压缩包而不解压重打包，采用无动画纯黑白高对比度界面，且**不声明 `INTERNET` 网络权限**。

## 核心特性

- **多作品包自动拆分为虚拟系列（`U1`）**：当单个压缩包内包含多部或多卷作品时，自动通过顶层子目录（`P1`）或文件名前缀聚类（`P2`）在书架拆分为独立卡片，各自独立记录阅读进度。
- **封面底部叠加进度条（`U2`）**：进度条直接绘制在书架封面图底部，不额外占用排版行高，兼顾信息密度与墨水屏观感。
- **包内文件树逐文件浏览（`U3`）**：支持直接进入压缩包逐级浏览目录与图片，带自然排序、面包屑与已读角标，全程不解压（`ArchiveTreeActivity`，可在设置页开关，默认开启）。
- **零解压随机访问（ZIP / CBZ / CBR / RAR4 / PDF）**：
  - **ZIP / CBZ**：直接读取中央目录实现单页随机访问，百兆合集包毫秒级完成索引。
  - **CBR / RAR4**：基于 `junrar 7.5.5` 实现逐卷合并（支持 `.rar + .r00`、`.partN.rar`、`.000.rar` 三套分卷命名）、固实包提示，以及纯内存密码管理与错误页就地重试。
  - **PDF**：内置基于 `PdfRenderer` 的单页渲染支持。
- **最小权限与 SAF 按需导入**：支持全文件访问（`MANAGE_EXTERNAL_STORAGE`）与单目录授权（SAF）。SAF 模式下默认启用按需导入（`SafIndexer`），首次扫描仅生成占位卡，实现书架秒开。
- **墨水屏深度适配**：纯黑白配色、关闭窗口与控件过渡动画、通过反射调用 Onyx/BOOX 厂商全刷接口（支持关闭 / 每 10 页 / 每 6 页 / 每页），并提供可选的黑白闪屏兜底。
- **多语言国际化支持**：完整适配 **English**、**简体中文**、**繁體中文** 与 **日本語**，并在设置页内置实时语言切换（跟随系统或手动指定）。
- **绝对本地隐私**：清单中不申请 `INTERNET` 权限；本地诊断埋点仅以白名单字段写入应用私有 `events.log`（绝不记录文件名与路径），仅支持用户主动通过 `FileProvider` 导出。

## 技术栈

| 项目 | 规格 |
|---|---|
| 应用包名 | `com.moyue.comic` |
| 当前版本 | `1.3.1`（`versionCode = 6`） |
| 开发语言 | Kotlin `1.9.24`（纯代码构建 UI，无 XML 布局与 ViewBinding） |
| Android SDK | `minSdk = 24` / `targetSdk = 34` / `compileSdk = 34` |
| 构建工具 | Android Gradle Plugin `8.5.2` / Gradle `8.7` / JDK `17` |
| 核心依赖 | AndroidX (`core-ktx`, `appcompat`, `material`, `recyclerview`, `documentfile`), `kotlinx-coroutines-android`, `junrar 7.5.5` |

## 快速开始

### 直接安装 APK

前往 [Releases](https://github.com/KLsingDis/moyue-comic/releases) 页面下载已签名的正式版 APK 安装使用。

### 从源码构建

#### 环境要求
- **JDK 17**
- **Android SDK**（Platform 34 及 Build-Tools 34.0.0）

#### 1. 克隆仓库
```bash
git clone https://github.com/KLsingDis/moyue-comic.git
cd moyue-comic
```

#### 2. 配置本地 SDK 路径
在项目根目录创建 `local.properties`：
```properties
sdk.dir=/path/to/your/android-sdk
```

#### 3. 运行单元测试
```bash
# 运行内置 58 项归档用例 + 25 项画质用例（4 项真实样本用例默认跳过）
./gradlew testReleaseUnitTest --tests "com.moyue.comic.*Test"

# 如需附加本地真实漫画包回归测试（4 项），可通过 -PsamplesDir 指定样本目录：
./gradlew testReleaseUnitTest --tests "com.moyue.comic.*Test" -PsamplesDir="/path/to/your/comics"
```

#### 4. 构建 Release APK
```bash
# 如需自定义签名，请先复制模板为 keystore.properties 并填入密钥信息
cp keystore.properties.example keystore.properties

./gradlew assembleRelease
# 构建产物路径：app/build/outputs/apk/release/app-release.apk
```
> 若未配置 `keystore.properties`，`assembleRelease` 会构建未签名的 Release 包，方便 Fork 后直接验证编译。

维护者也可以用环境变量签名（`MOYUE_RELEASE_KEYSTORE`、`MOYUE_RELEASE_STORE_PASSWORD`、`MOYUE_RELEASE_KEY_ALIAS`、`MOYUE_RELEASE_KEY_PASSWORD`），并用 `.\scripts\release.ps1 -VersionName x.y.z -VersionCode n` 一键发版；脚本会校验证书指纹与历史版本一致，避免老用户无法覆盖安装。完整的构建与发版约定见 [`AGENTS.md`](AGENTS.md)。

## 项目结构

```text
moyue-comic/
├── app/
│   ├── build.gradle.kts
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml       # 组件声明与 FileProvider（无 INTERNET 权限）
│       │   ├── java/com/moyue/comic/
│       │   │   ├── App.kt
│       │   │   ├── model/Models.kt       # 系列、条目、进度与错误状态模型
│       │   │   ├── data/                 # 扫描、页源(ZIP/RAR/PDF)、RarVolumes、SAF、CoverLoader、ProgressStore、Analytics
│       │   │   └── ui/                   # 8 个纯代码 Activity + CoverView + EinkRefresh
│       │   └── res/                      # 黑白墨水屏主题、文案、图标与 FileProvider 配置
│       └── test/                         # 单元测试与 RAR4/RAR5 测试资源
├── docs/                                 # 产品需求文档(PRD)、交互原型、埋点方案与竞品分析
├── tools/make_rar4.py                    # RAR4 漫画测试样本生成器
├── CHANGELOG.md
├── keystore.properties.example
└── LICENSE
```

## 测试与验证情况

- **JVM 单元测试（共 62 项）**：
  - `ArchiveSplitTest`（11 项）：P1/P2/P3 拆分策略、阈值控制、leftover 兜底不丢页、中文路径及数字卷号识别。
  - `PixelMathTest`（25 项）：等比适配、`inSampleSize` 两条不变量（不小于目标、不超过目标 2 倍）、白边检测与对比度矩阵边界。
  - `RarChainTest`（15 项）：普通、固实、文件加密、头加密、错密码、RAR5 识别、损坏头、多卷合并及缺卷拦截。
  - `RarMangaTest`（7 项）：自造 CBR 单卷端到端读取、自然页序、`.r00` 与 `.000.rar` 分卷及跨卷条目完整提取。
  - `RealArchiveTest`（4 项，默认跳过）：真实样本零丢页、索引耗时、自然排序与图像字节头校验（通过 `-PsamplesDir` 挂载样本运行）。
- **Android 14 运行时实测验证**：
  - 已验证书架多作品虚拟系列拆分（同包角标）、实拍封面缩略图缓存、U2 封面底部进度条及强杀冷重启后的进度持久化。
  - 已验证阅读器连续快速翻页解码、U3 包内文件树自然序展示、Android 端 `junrar` CBR/RAR 解码、设置页面及本地 `events.log` 落盘。
  - *注*：真实 Onyx/BOOX 墨水屏硬件上的厂商反射全刷命中率需后续在真机设备进一步实测。

## 已知限制

1. **暂不支持 RAR5**：受限于纯 Java 解码库 `junrar 7.5.5`，遇到 RAR5 会通过文件头签名明确提示 `UNSUPPORTED` 并引导转换 CBZ，不再误报为损坏。
2. **SAF 模式下的分卷 RAR**：SAF 单目录模式仅物化当前打开的单个文件，兄弟卷不在缓存目录，因此分卷 RAR 建议使用全文件访问模式，并确保各分卷放在同一目录。
3. **加密 ZIP 压缩包**：Java 标准 `ZipFile` 不支持密码加密 ZIP，加密压缩包目前仅支持 RAR4 / CBR。
4. **厂商全刷接口**：全刷反射桥主要面向 Onyx/BOOX 机型；其他品牌机型自动降级为常规重绘，或可在设置中手动开启「黑白闪屏」兜底。

## 设计文档

- [产品需求文档 PRD v2](docs/PRD-v2.md)
- [可交互原型 L3](docs/原型-L3.html)
- [埋点与验证方案](docs/埋点与验证方案-v1.md)
- [竞品分析](docs/竞品分析-v1.md)

## 参与贡献

欢迎提交 Issue 反馈问题或建议，也欢迎直接发起 Pull Request 共同完善墨阅漫画。

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。
