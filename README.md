# 墨阅漫画（Moyue Comic）

极简黑白、专为**墨水屏设备**设计的 Android 本地漫画阅读器。不解压、不重打包、**不申请网络权限**（无 `INTERNET` 权限），直接随机访问本地漫画压缩包。

## 核心特性

- **U1 · 多作品包自动拆分为虚拟系列**：当一个压缩包内打包了多位/多卷作品时（支持顶层子目录 P1 与文件名前缀 P2 识别），自动在书架上拆成多个系列卡，进度各自独立记录，互不覆盖。
- **U2 · 封面底部叠加进度条**：进度条直接绘制在封面底部，不额外占用屏幕行高，一目了然。
- **U3 · 进压缩包逐文件浏览**：内置包内文件树浏览器（`ArchiveTreeActivity`），支持面包屑导航、自然序排序、已读角标与逐图点读（可在设置中关闭，默认开启）。
- **零解压直读（ZIP / CBZ / CBR / RAR / PDF）**：
  - **ZIP / CBZ**：基于中央目录直接随机访问单页，百兆大包毫秒级索引。
  - **CBR / RAR4**：基于 `junrar 7.5.5` 实现逐卷合并（支持 `.rar+.r00`、`.partN.rar`、`.000.rar` 三套分卷命名）、内存密码管理与固实包提示；RAR5 会明确提示转 CBZ 而不误报损坏。
- **SAF 单目录最小权限与按需导入**：支持全文件访问（`MANAGE_EXTERNAL_STORAGE`）与单目录授权（SAF）；SAF 默认开启按需导入，首扫仅生成占位卡实现书架秒开。
- **墨水屏优化**：纯黑白高对比度 UI、无动画、支持 Onyx/BOOX 厂商全刷反射桥（关闭 / 每 10 页 / 每 6 页 / 每页）与可选黑白闪屏兜底。
- **绝对本地隐私**：AndroidManifest 不声明 `INTERNET` 权限；本地诊断事件记录在应用私有目录 `events.log`（仅含白名单枚举与数值字段，不含文件名与路径），支持主动导出分享。

## 工程技术栈

| 项 | 规格 |
|---|---|
| 包名 | `com.moyue.comic` |
| 当前版本 | `1.2.1`（`versionCode = 4`） |
| 开发语言 | Kotlin 1.9.24（纯代码构建 UI，无 XML 布局与 ViewBinding） |
| Android SDK | `minSdk = 24` / `targetSdk = 34` / `compileSdk = 34` |
| 构建工具 | AGP 8.5.2 / Gradle 8.7 / JDK 17 |
| 核心依赖 | AndroidX (`core-ktx`, `appcompat`, `recyclerview`, `documentfile`), `junrar 7.5.5` |

## 快速构建与测试

### 1. 环境要求
- JDK 17
- Android SDK Platform 34 & Build-Tools 34.0.0
- 配置 `local.properties` 指向本地 Android SDK：
  ```properties
  sdk.dir=/path/to/android-sdk
  ```

### 2. 运行单元测试
```bash
# 运行内置单元测试（构造包拆分、RAR 分卷/密码链路、自造 RAR4 漫画样本共 30 项）
./gradlew testReleaseUnitTest --tests "com.moyue.comic.*Test"

# 若需附加本地真实漫画包回归测试（7 项），可通过 -PsamplesDir 指定目录：
./gradlew testReleaseUnitTest --tests "com.moyue.comic.*Test" -PsamplesDir="/path/to/your/comics"
```

### 3. 构建 APK
```bash
# 未配置签名时将构建未签名的 Release 包；如需签名，请先复制 keystore.properties.example 为 keystore.properties
cp keystore.properties.example keystore.properties
./gradlew assembleRelease
# 产物位置：app/build/outputs/apk/release/app-release.apk
```

## 验证覆盖情况

- **JVM 单元测试（37 项全通过）**：
  - `ArchiveSplitTest`（11 项）：P1/P2/P3 拆分规则、阈值、leftover 兜底、中文条目名、数字卷号识别。
  - `RarChainTest`（15 项）：普通/固实/文件加密/头加密/错密码/RAR5/损坏包/分卷合并与缺卷检测。
  - `RarMangaTest`（7 项）：自造 RAR4 漫画包单卷与分卷端到端读取、跨卷页完整提取。
  - `RealArchiveTest`（4 项）：真实漫画包零丢页、索引耗时、自然排序与图像头校验（可通过 `-PsamplesDir` 挂载本地样本执行）。
- **Android 14 运行时验证（已实测通过）**：
  - 书架多作品包虚拟系列拆分（同包角标）、实拍封面缩略图缓存、U2 底部进度条与冷重启持久化。
  - 阅读器连续快速翻页防串图解码与 `n6` 全刷埋点触发。
  - U3 包内文件树自然序展示与 CBR/RAR4 Android 端 `junrar` 实机解码。
  - 权限引导页、设置页与本地埋点 `events.log` 落盘。

## 目录结构

```text
moyue-comic/
├── app/
│   ├── build.gradle.kts
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── java/com/moyue/comic/
│       │   │   ├── App.kt
│       │   │   ├── model/Models.kt
│       │   │   ├── data/               # 扫描、页源(ZIP/RAR/PDF)、分卷、密码、SAF、封面、进度、埋点
│       │   │   └── ui/                 # 8 个页面 + CoverView + EinkRefresh
│       │   └── res/
│       └── test/                       # 单元测试与 RAR 测试资源
├── docs/                               # 产品需求(PRD)、原型、埋点方案与竞品分析
├── tools/make_rar4.py                  # RAR4 测试样本生成器
├── keystore.properties.example         # 签名配置模板
├── CHANGELOG.md
└── LICENSE
```

## 设计文档

- [产品需求文档 PRD v2](docs/PRD-v2.md)
- [交互原型 L3](docs/原型-L3.html)
- [埋点与验证方案](docs/埋点与验证方案-v1.md)
- [竞品分析](docs/竞品分析-v1.md)

## 已知限制

1. **RAR5 暂不支持**：受限于纯 Java 库 `junrar 7.5.5`，RAR5 会明确提示不支持并引导转 CBZ。
2. **SAF 模式下分卷 RAR**：由于 SAF 仅物化当前选中文件，分卷 RAR 请优先使用全文件访问模式，且各分卷需位于同一目录。
3. **ZIP 密码包**：Java 标准 `ZipFile` 不支持传统/AES 加密 ZIP，加密包建议使用无密码 ZIP 或 RAR4。
4. **墨水屏全刷**：厂商接口基于反射调用（主要适配 Onyx/BOOX），其余机型自动退化为普通重绘或开启可选黑白闪屏兜底。

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。
