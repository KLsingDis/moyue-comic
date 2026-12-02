# 更新日志（Changelog）

## [1.3.0] - 2026-12-02

### 新增
- **多语言国际化（i18n）支持**：完整支持 **English**（默认回退）、**简体中文**（`zh`）、**繁體中文**（`zh-TW` / `zh-HK`）与 **日本語**（`ja`），抽离全部页面与弹窗提示文案至多语言资源。
- **应用内语言切换**：在设置页顶部新增语言选择器（跟随系统 / 简体中文 / 繁體中文 / English / 日本語），基于 `AppCompatDelegate.setApplicationLocales` 支持 Android 13+ 系统级单应用语言联动及 Android 7–12 自动持久化。

## [1.2.1] - 2026-12-02

### 修复与重构
- **RAR 分卷重构**：放弃字节拼接方案，改为逐卷打开 `Archive` 并合并条目表（以 `splitBefore` 去重）；新增支持 WinRAR `-vn` 数字分卷（`.000.rar` / `.001.rar`），屏蔽非首卷单独入库。
- **RAR5 明确引导**：通过文件签名识别 RAR5，提示 `UNSUPPORTED` 并引导转换 CBZ，不再误报为“文件损坏”。
- **RAR 密码注入修复**：改为在 `Archive` 构造阶段传入密码，并补充头部加密标记（`MHD_PASSWORD`）识别与错误页就地重试。
- **P2 多作品拆分修复**：保留数字卷号前缀、为拆出作品生成独立 `titleOverride` 与 `seriesId`，并保留低于阈值的 leftover 组不丢页。
- **Windows 非 ASCII 路径构建兼容**：在 `gradle.properties` 中启用 `android.overridePathCheck=true`，移除导致 `@argfile` 编码错位的 Daemon `-Dfile.encoding=UTF-8`。

## [1.2.0] - 2026-12-02

### 新增
- **SAF 按需导入（默认开启）**：首次扫描仅读取目录元数据生成占位卡，点开时按需单线程导入并按 `packageId` 缓存；修复 SAF `packageId` 掺入复制时间导致进度丢失的问题。
- **墨水屏厂商全刷桥**：反射调用 Onyx/BOOX `EpdController`（支持关闭 / 每 10 页 / 每 6 页 / 每页），无公开接口时自动退化并支持可选黑白闪屏兜底。
- **分卷与缺卷错误页引导**：新增 `MULTIVOLUME` 错误态提示。

## [1.1.0] - 2026-12-02

### 新增
- **CBR/RAR 解码**：接入 `junrar 7.5.5`，统一 `PageSource` 抽象（ZIP/RAR/PDF 共享 U1/U2/U3 能力）。
- **SAF 单目录授权**：支持仅授权单个目录并惰性导入缓存（单包 2GB / 总量 3GB LRU）。
- **实拍封面缩略图**：异步解码首页缩放保存为 JPEG（256MB 磁盘缓存），防 `RecyclerView` 串图。
- **纯本地埋点与诊断导出**：无 `INTERNET` 权限，事件写入应用私有 `events.log`，支持通过 `FileProvider` 导出。

## [1.0.0] - 2026-12-02

### 初始 MVP
- 纯代码构建黑白高对比度墨水屏 UI（无 XML 布局、无过渡动画）。
- ZIP/CBZ 中央目录直接随机访问（不解压不重打包）。
- U1 多作品包虚拟系列识别（P1 顶层子目录 / P2 文件名前缀 / P3 单作品）。
- U2 书架封面底部叠加进度条与独立进度持久化（`ProgressStore`）。
- U3 包内文件树浏览（默认开启，可在设置切换）。
