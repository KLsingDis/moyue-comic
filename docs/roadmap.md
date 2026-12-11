# 墨阅漫画（Moyue Comic）工程路线图（Roadmap）

## 里程碑总览

| 版本 | 里程碑 | 核心目标 | 退出标准 | 状态 |
|---|---|---|---|---|
| v1.3.x | 画质与入口统一 | 解决 1:1 贴图密度错位、统一 `ArchiveRouter` 路由、自适应裁边 2.0 与安全分段 | 真机 `geometry-check` 1:1 通过、`crop-check` 三档不吃内容 | 已完成 |
| v1.4.x | 书架效率与按书记忆 | 按书裁边与手动编辑器、目录级扫描过滤、冷启动快照、永久删除文件、`.debug` 包名隔离 | 全量单测通过、`signature-check` 覆盖安装校验通过 | 已完成 |
| v1.5.0 | 对标升级与工程化门禁 | 全屏沉浸阅读（`ReaderTapZones` 固定横三段 + 分段常驻按钮）、Crop 3.0、线性光缩放、双页拆分、双指缩放、缩略图网格、书架搜索筛选排序、7Z/CB7 支持、并发与权限缺陷修复、统一 `gate.ps1` 门禁 | `scripts/gate.ps1 -Release` 全绿、`scripts/dev/reader-gate.ps1` 全绿（单测 ≥180 / 0 失败 / 4 跳过 + 真机 ≥3 条仪器测试）、真机覆盖安装启动零崩溃 | 进行中 |

## 工程化基线（v1.5.0 起强制）

1. **开发与提交**：所有改动先过 `scripts/gate.ps1`，再按功能域拆分为语义化提交，禁止 `git add .`。
2. **文档同步**：改动阅读管线、格式解码、存储策略或书架核心逻辑时，同步更新对应 `docs/` 模块设计文档与 `CHANGELOG.md`。
3. **发版门禁**：统一经 `scripts/release.ps1` 发布，强制校验证书指纹（`d9ba8894…581ff7`）与包名（`com.moyue.comic`）。

## 当前迭代条目（v1.5.0 · UI 适配）

| 条目 | 内容 | 退出判据 |
|---|---|---|
| UI 适配 | 100% / 130% / 150% × {中文, 日文} 六组合下，8 个页面与 6 个浮层都不裁切、不省略、可点（可点高度 ≥ 40dp） | `scripts/dev/ui-fit-gate.ps1` `[A1]`..`[A7]` 全绿；`build/fit` 48 张实机截图 |
| 对话框统一 | `showMoyueDialog` + `Ui.mkDialogScrollHost`，四处 `setView` 正文可滚，底部全黑 chip | `[A1]` 静态不变量 + `[A4]` 真机仪器测试 |
| 真机门禁 | `UiFitTest` 12 例（8 页面 × 6 浮层 × 6 组合），进程内遍历 `decorView` | `[A4]` tests ≥ 15 / 0 失败 / 0 跳过（含既有 `ReaderImmersiveTest` 3 例） |

