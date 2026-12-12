# 墨阅漫画（Moyue Comic）

## 项目定位

面向墨水屏（E-Ink）设备的极简纯离线本地漫画阅读器，Android 7.0+。
不声明 `INTERNET` 权限，直接随机访问本地压缩包（ZIP/CBZ/CBR/RAR4/PDF）而不解压。
正式发布仓库：https://github.com/KLsingDis/moyue-comic

## 如何运行

构建环境（本机已就绪，路径固定）：

| 项 | 路径 / 值 |
|---|---|
| JDK 17 | `C:\Users\KLsing\AppData\Local\Temp\opencode\android-build\jdk17` |
| Android SDK | `C:\Users\KLsing\AppData\Local\Temp\opencode\android-build\sdk` |
| 已装组件 | `platforms;android-34`、`build-tools;34.0.0`、`platform-tools` |
| Gradle | wrapper 8.7（首次会从腾讯镜像拉取，`services.gradle.org` 极慢） |

本机 `JAVA_HOME` 与系统 `PATH` 里**没有** java，每次构建必须先设环境变量：

```powershell
$env:JAVA_HOME = "C:\Users\KLsing\AppData\Local\Temp\opencode\android-build\jdk17"
$env:ANDROID_HOME = "C:\Users\KLsing\AppData\Local\Temp\opencode\android-build\sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
```

本机已把这两条路径写进用户级环境变量 `MOYUE_JAVA_HOME` / `MOYUE_ANDROID_SDK`，
`scripts/release.ps1` 会在 `JAVA_HOME` 为空时自动取用，所以**发版只需一条命令**，不必手动 export。

常用命令：

```powershell
.\gradlew.bat --no-daemon --console=plain testReleaseUnitTest      # 全量单测
.\gradlew.bat --no-daemon --console=plain assembleDebug            # 调试包
.\gradlew.bat --no-daemon --console=plain assembleRelease          # 发布包（需签名环境变量）
```

产物：`app/build/outputs/apk/debug/app-debug.apk`、`app/build/outputs/apk/release/app-release.apk`。
`local.properties` 指向上述临时 SDK，已被 `.gitignore` 忽略，不要提交。

## 技术栈

- Kotlin `1.9.24` + 纯代码构建 UI（**无 XML 布局、无 ViewBinding**）
- Android Gradle Plugin `8.5.2` / Gradle `8.7` / JDK `17`
- `minSdk 24` / `targetSdk 34` / `compileSdk 34`
- 关键依赖：`junrar 7.5.5`（RAR4）、`slf4j-nop`（吞掉 junrar 日志，墨水屏上不刷屏）、AndroidX、Material

## 目录与约定

```
app/src/main/java/com/moyue/comic/
├── App.kt
├── model/Models.kt          数据模型（Series / Entry / Progress / ErrKind）
├── data/                    数据层
│   ├── ArchiveEngine.kt     打包识别、虚拟系列拆分、单本直读判定、包中包识别与解出
│   ├── PageSource.kt        ZIP / RAR / PDF 统一解码接口
│   ├── RarEngine.kt         junrar 封装（分卷、固实、加密、条目流）
│   ├── RarVolumes.kt        分卷命名识别
│   ├── PixelMath.kt         画质数学（fitSize / sampleSize / contentRect 三档裁边 / contrastMatrix）
│   ├── PageImage.kt         裁白边 + 精确缩放 + 采样参数
│   ├── UiScale.kt           PPI 归一与缩放档位
│   ├── SafScanner.kt / SafIndexer.kt   SAF 扫描与按需导入
│   ├── SubArchiveCache.kt   包中包按需解出（200MB 单包上限 / 512MB LRU）
│   ├── BookmarkStore.kt     书签（按作品存一组页码）
│   ├── CropConfig.kt        裁边纯数学（优先链 / 留白 / 比例↔像素 / 签名）
│   ├── CropStore.kt         按书裁边与留白（单 JSON + 缓存 + commit）
│   ├── ScanFilter.kt        目录级扫描过滤（编码 / 生效集合 / 摘要 / 后代判定）
│   ├── ShelfCodec.kt        书架快照编解码（TSV + URL 编码，纯 JVM）
│   ├── ShelfCache.kt        快照落盘（filesDir/gzip + 原子写 + 签名校验）
│   ├── CoverLoader.kt / ProgressStore.kt / Prefs.kt / Analytics.kt
└── ui/                      8 个全代码构建的 Activity
    ├── ArchiveRouter.kt     点包后的唯一分岔口（单本直读 / 网格 / 错误页）
    ├── LibraryActivity.kt   书架（加载骨架 + 快照复用 + 长按菜单）
    ├── BrowseActivity.kt    文件夹浏览
    ├── WorksGridActivity.kt 包内作品封面网格（替代已删的文件树）
    ├── SeriesActivity.kt    作品详情页（仅长按「作品详情」进入）
    ├── ReaderActivity.kt    阅读器（布局 / 等测量渲染 / 解码链路 / 长按菜单 / 本书裁剪）
    ├── CropEditorDialog.kt  手动裁剪编辑器（整页预览 + 框线 overlay + 四作用域）
    ├── SettingsActivity.kt  设置页（含阅读画质 + 设备诊断面板）
    ├── ErrorActivity.kt     错误页（带 ErrKind，重试走 ArchiveRouter）
    ├── Ui.kt                dp()/sp() 统一出口 + 通用控件
    ├── EinkRefresh.kt       厂商全刷反射（Onyx/BOOX/小米）
    ├── ScaleGate.kt         缩放档位变更触发 recreate
    └── ReaderStats.kt       解码耗时与尺寸统计
```

硬性约定：

- **所有尺寸必须走 `dp()` / `sp()`**，不得直接读 `resources.displayMetrics.density`；否则墨水屏虚报 `densityDpi=160` 时界面会只有设计稿一半大小。
- **图片区高度 = 窗口 − 顶栏**；工具栏显隐用 `INVISIBLE` 不用 `GONE`（`GONE` 会改变图片区高度导致重排闪动）。
- **解码采样两条不变量**（`PixelMathTest` 钉死）：解码结果不小于目标尺寸、不超过目标 2 倍。
- 绘制前必须精确缩放到目标像素，`ImageView` 侧 1:1 贴图；不要让 `FIT_CENTER` 做任意倍率缩放（会糊）。
- **`setImageBitmap` 前必须 `bmp.setDensity(resources.displayMetrics.densityDpi)`**：`BitmapDrawable` 会按 `densityDpi / bitmap.density` 再缩放一次（解码位图默认密度 = `ro.sf.lcd_density`，本机 212 vs 自报 densityDpi 300 → 暗中放大 1.415×，右下被裁 + 双线性发糊）。1.3.7 的根因，全工程唯一 `setImageBitmap` 在 `ReaderActivity.render()`。
- **所有入口共用 `ArchiveRouter`**：点包后去哪只由 `ui/ArchiveRouter.openPackage()` 判定（单本直读 / 多作品网格 / 错误页）。不要在新页面里另写一套判据——1.3.3 就是因为三处各判一次而不一致。
- **删磁盘文件只有一个入口**：书架长按「删除文件」→ 二次确认 → 清进度/书签/裁边/封面。它和「从书架移除」（只 `Prefs.hide`、不动文件）是两条路径，文案与行为都不许互相顶替；删除粒度恒为整个物理包。
- 新增文案必须同步 5 个 `strings.xml`（`values` / `values-zh` / `values-zh-rTW` / `values-zh-rHK` / `values-ja`），条目数保持一致；改完必须跑 `powershell -NoProfile -ExecutionPolicy Bypass -File scripts\dev\strings-check.ps1`（名称 / 数量 / printf 占位符三重校验，不一致 `exit 1`）。
- 任何「画面不完整 / 发糊」反馈，先跑 `scripts\dev\geometry-check.ps1` 判定是否为绘制层（1:1、右列完整），再谈解码 / 裁边；裁边相关改动必须过 `crop-check.ps1` 三档 + 全量单测。
- 纯代码构建的 `RecyclerView`，行根必须显式 `RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)`。默认 `WRAP_CONTENT` 会让行根只有内容宽，内部 `weight=1` 分不到剩余空间（1.3.8「进入」chip 每行参差的根因），点击热区也会缩成文字宽。
- 版本号只在 `app/build.gradle.kts` 的 `versionCode` / `versionName` 维护。
- **debug 变体必须带 `.debug` 包名**（`applicationIdSuffix` + `versionNameSuffix`）：debug 用 SDK 的 `debug.keystore`，与正式证书不是一张；同包名会让「adb 装过调试包」变成正式包永远覆盖不上（`INSTALL_FAILED_UPDATE_INCOMPATIBLE`，两种包界面一模一样）。设备报「签名不一致」先跑 `scripts\dev\signature-check.ps1 -Apk <apk> -Device`，处置见 `docs/签名不一致排查与修复-v1.md`。Android 8.1 不支持 v3 密钥轮换，已装 debug 包的设备只能卸载重装。

## 发版与签名

**签名密钥（严禁重新生成新密钥）**：

| 项 | 值 |
|---|---|
| 证书主体 | `CN=Moyue Comic, OU=Mobile, O=Moyue, L=Guangzhou, ST=Guangdong, C=CN` |
| 证书 SHA-256 | `d9ba889495d9d40ae9572a4e1455b9c24b789c9ae1aa26b8b3ac8324d2581ff7` |
| alias | `moyue` |
| 主密钥 | `C:\Users\KLsing\keys\moyue-release.keystore` |
| 本机仓库副本 | `app/keystore/moyue-release.keystore`（与主密钥同一文件；**被 `.gitignore` 忽略，不随仓库分发**） |

> 密钥文件本身**不在版本库里**（`*.keystore` / `app/keystore/` 均已忽略）。新机器 / 新 agent 必须由维护者通过离线渠道提供 keystore 与口令，再运行 `scripts\set-release-env.ps1`。找不到密钥时不要「重新生成」——那会让老用户永远无法覆盖安装。

`v1.2.1` / `v1.3.0` / `v1.3.1` 都由这张证书签发。**换证书等于老用户无法覆盖安装**，`scripts/release.ps1` 会在发布前校验证书指纹并在不匹配时中止。

口令通过**用户级环境变量**提供，不落盘、不入库：

```
MOYUE_RELEASE_KEYSTORE          密钥文件绝对路径
MOYUE_RELEASE_STORE_PASSWORD    keystore 密码
MOYUE_RELEASE_KEY_ALIAS         key alias（moyue）
MOYUE_RELEASE_KEY_PASSWORD      alias 密钥密码
```

- 首次配置：`powershell -File scripts\set-release-env.ps1`（口令输入不回显，写入 HKCU）。
- 已配置过的机器：`scripts/release.ps1` 会自动把 User 作用域的值搬进当前进程，不需要手动 export。
- `app/build.gradle.kts` 的读取优先级：**环境变量 → `keystore.properties` → 空**。三者都没有时 `assembleRelease` 产出未签名包，保证 fork 能直接编译。
- 密钥文件查找顺序：`MOYUE_RELEASE_KEYSTORE` → 仓库内 `app/keystore/moyue-release.keystore` → `~/keys/moyue-release.keystore`。

一键发版：

```powershell
.\scripts\release.ps1 -VersionName 1.3.3 -VersionCode 8
```

脚本会依次：

1. 准备环境（`MOYUE_JAVA_HOME` / `local.properties` 兜底 JDK 与 SDK）；
2. 检查分支必须是 `main`、tag 不存在、工作区干净、`origin` 可达（提前失败，别等构建完才炸）；
3. 若版本号与参数不一致，改写 `app/build.gradle.kts` 并**自动提交**（`chore: release vX.Y.Z`），保持工作区干净；
4. 跑 `testReleaseUnitTest` + `assembleRelease`；
5. **校验证书 SHA-256 必须等于 `d9ba8894…581ff7`**，不等即中止；
5.1 用 `aapt dump badging` 确认包名正好是 `com.moyue.comic`（防止误发 `.debug` 调试变体，那会变成另一个应用）；
6. 打 tag → 推送 → 创建 GitHub Release → 上传 APK（附件名 `MoyueComic-v{版本}-release.apk`）；
7. 输出 APK 大小与 SHA-256（并写进 Release 正文）。

常用开关：`-SkipPublish`（只出包）、`-SkipBuild`（用已有 APK）、`-SkipPush`（本地演练）、`-ReleaseNotesFile <path>`（自定义说明，缺省从 `CHANGELOG.md` 摘对应版本段落）。

发布渠道只有 GitHub Releases。`gh` CLI 未安装，脚本走 GitHub REST API，token 从 `git credential fill` 读取。
`*.apk` 已被 `.gitignore` 忽略，APK 只作为 Release 附件，绝不提交到源码仓库。

## 当前状态与下一步

- 当前版本 `1.5.1`（`versionCode = 19`），已发布：https://github.com/KLsingDis/moyue-comic/releases/tag/v1.5.1 （APK SHA-256 `ed997313…12d6ec`，6.03 MB），上一版：https://github.com/KLsingDis/moyue-comic/releases/tag/v1.5.0
- 单测：12 个测试类 **196 个用例通过 / 0 失败**（共 200 个，其中 4 个 `RealArchiveTest` 需真实样本包，默认跳过，`-PsamplesDir=...` 可启用）。
- 1.5.1 做真机 UI 验收并补上 1.5.0 说明里未随包的沉浸式：固定横三段点击（左/中/右 = 上一页/菜单/下一页）、分段页右下角常驻「▼/▲」只换段不翻页、全站可点 ≥40dp、对话框可滚 + 黑 chip 统一；新增 `scripts/dev/ui-fit-gate.ps1`（`[A1]`..`[A7]`）、`UiFitTest` 12 例与 48 张实机截图（`build/fit/`）。真机 EPD106A（Android 8.1 / 758×1024）15 例 0 失败 0 跳过，`ui-fit-gate: PASS`，任务单 `20261210-2213-ui-fit-sweep` 已 `passed`。踩坑：`executeShellCommand(...).close()` 不读输出会让 `pm grant` 吃 SIGPIPE（12 例全红）；PS 5.1 把字符串管道喂给 `git credential fill` 会丢协议行，`release.ps1` 已改临时文件 + `cmd` 重定向。
- 已完成：虚拟系列拆分（U1）、封面进度条（U2）、包内作品封面网格（U3）、ZIP/RAR4/PDF 零解压随机访问、SAF 按需导入、RAR 分卷与密码、墨水屏厂商全刷、五语言 i18n、书签、书架置顶与移除记录、按书裁边/留白/手动裁剪（1.4.0）、目录级扫描过滤（1.4.1）、冷启动快照与书架删除文件（1.4.2）。
- 1.3.1 修复真机（小米阅读器 6"/1024×768/212PPI/Android 8.1）三个问题：顶栏遮挡、UI 颗粒感、画面发糊。方案见 `docs/墨水屏画质修复方案-v1.md`。
- 1.3.2 做阅读清晰度二轮：对比度四档（默认轻度）、页面适配「整页 / 适应宽度」、分步减半、`sp()` 取整；翻页链路改单 Job 取消 + 预取下一页 + 页码后置（R4）。方案见同文档第 10 节。
- 1.3.3 修两项真机反馈：①**快速退出丢进度**——`onStop`/`onPause`/`onDestroy` 三处兜底且走 `commit()` 同步写，`onDestroy` 抢在 `source.close()` 之前，翻页节流 3s→1s；②**点压缩包默认直读**——判定放在点击时，行标签统一「打开」。
- 1.3.4 做入口重构 + 裁边保守化：①**裁边误裁**——旧包围盒 + 整行均值判白会越过浅色内容，改逐边向内扫描 + 逐行计数判白（≥99% 纸白才算白边，碰到内容即停），单边上限 15% / 保留面积 ≥60% 两道护栏，三档「关闭 / 保守 / 标准」默认保守；②**文件树删除**——`ArchiveTreeActivity` 连同 `needsTreeEntry`、`Prefs.enterArchiveTree`、设置项与 9 条文案全删；③**`ArchiveRouter` 统一路由**——单本直读阅读器、多作品进 `WorksGridActivity` 封面网格、纯包中包进网格并按需解出（`SubArchiveCache`，200MB 单包上限 / 512MB LRU）；④**长按菜单**（阅读页与书架卡片）；⑤**书架加载骨架**（静态、不转圈）。方案见 `docs/入口与裁边改造方案-v1.md`。
- 1.3.5 修两项真机反馈：①**画面还少一截**——1.3.4 的「≥99% 纸白」留了 1% 允差，3px 浅灰线稿只占 0.8%，被当成白边跨过。现改**零容忍判白**（一个非纸白像素即停）、`PAPER_LUMA` 236→250、扫描宽 240→360、单边上限 10%/20%、「内容框任一轴 <25% 即整页不裁」取代旧的面积护栏（旧护栏会让四边各 10% 白边的正常页无法裁边）、**默认关闭**并换 key `render_crop_v2` 作废旧值；②**返回键位置统一**——新增 `Ui.mkBackChip` / `mkHeader(title, onBack, backLabel)`，返回固定顶栏最左（旧写法被 `weight=1` 挤到右上角）；浏览页「返回上级」同位置、到书库根即退出；错误页删底部重复返回并包 `ScrollView`。方案见同文档第 9 节。
- 1.3.6 做画质三轮（**收回降采样损失**）：①**解码 `RGB_565`→`ARGB_8888`**——565 灰度只有 32 级，解码量化一次再撞面板 16 级灰就是二次量化，中间调发脏；代价每页位图 +1.7MB；②**新增锐化**（`PixelMath.sharpen`，3×3 高斯反锐化掩模 `[1 2 1;2 4 2;1 2 1]/16`，三档关闭/轻 0.35/强 0.7，**默认轻**）——只算亮度、带阈值 6（低于阈值的纸纹/网点不放大）、只在 `srcW/dstW ≥ 1.3` 时执行、作用在**已是显示尺寸**的位图上（代价只跟屏幕像素数有关，3 行滚动缓冲约 18KB）；③**适配默认仍整页**（调研 KOReader/Mihon 均默认整页，拖动手感差于字小）；④设置页新增锐化三档，`Prefs.K_SHARPEN="render_sharpen"`，`renderSignature` 加锐化参、诊断面板显示 `sharpen Nms`。方案见 `docs/画质同类产品调研与1.3.6方案.md` 与 `docs/墨水屏画质修复方案-v1.md` 第 11 节。
- 1.3.7 修「画面发糊 + 右边一列被裁」的**真正根因**（USB 真机调试坐实）：`ImageView.setImageBitmap` 把位图包成 `BitmapDrawable`，按 `densityDpi(300) / bitmap.density(ro.sf.lcd_density=212) = 1.415` 暗中放大——右约 30% 与底部被裁、任意倍率双线性放大糊掉细线。前三轮在「位图内容」上做功，损失发生在最后绘制的环节。修复：`setImageBitmap` 前 `bmp.setDensity(displayMetrics.densityDpi)`（一行，`ReaderActivity.render()`）。验证：自制 758×1424 网格包实测，修复前竖线间距 141.3px 且右列裁出屏，修复后精确 100px、右列完整；kakao 真页右列标题完整、细字 1:1 锐利。方案与排查过程见 `docs/墨水屏画质修复方案-v1.md` 第 12 节；真机调试入口 `scripts/dev-adb.ps1`。
- 1.3.8 修「裁剪有问题」并落地适应宽度分页 + Crop 2.0：①**适应宽度竖三段分页**——溢出不再靠盲拖，段边界优先吸附横向白沟（`PixelMath.gutterBands` / `segmentStarts`，末段恒露出页底），上/中/下点击分别上一段 / 工具栏 / 下一段（末段即下一页），顶栏页码后显示 `▼/▲`，段号随页持久化（退出重进恢复）；②**Crop 2.0**——四边 2% 环带 p90 纸色自适应 `T=clamp(P-8,232,250)`（P<235 回退 250），标准档 8 邻域剔除孤立点，取消单边 10%/20% 上限改双轴内容占比（保守 50% / 标准 35%），默认仍「关闭」。真机三档均不吃内容；标准档对 2×2 灰尘未比保守档多裁（360px 缩略图双线性把灰尘连成片），按安全侧接受，见 `docs/裁白边最大化方案-v1.md` §10；③**UI 收口**——浏览 / 书架 `RecyclerView` 行根显式 `MATCH_PARENT`（修 chip 参差与点击热区）、标题 `ellipsize`、返回 chip 固定左上、页码 13sp、设置 chip 10dp、授权主按钮；④**防复发门禁**——`geometry-check` / `crop-check` / `tap-text` / `strings-check`，完整根因表与反例验收见 `docs/复盘-裁剪复发-2026-12-03.md`。
- 1.3.9 修「画面裁切还是有问题」，分页改为**只在安全切点下刀**：①**根因**——1.3.8 除「窗口内吸附白沟」外还有等分兜底，找不到沟就在任意行硬切（kakao p9 第 2 段从面板正中开始）；「末段恒为页高 − 视口高」还会让相邻段重叠、同批面板显示两次；②**候选仅两类且必须横贯整幅宽**——整行零墨连续 ≥3 行的纸白带（上下 4 行内需有一侧墨量 ≥50% 宽，修掉 ment p6 免责竖排页被从句中劈开），或整行墨量 ≥80% / 最长暗段 ≥70% 宽 / 厚度 ≤ w/24 且上下 3 行 <60% 宽的面板横框线；③**DP 选段**——段高 > 视口罚 8/px、不足罚 0.35/px、每切点罚 45（黑框 +20）、段短于 120 行或段内无墨不成立，「有沟就切、切完都装得下、没沟就一段」是同一代价函数的自然结果；④**无安全切点整页缩小**（`chunkScale` 下限 0.667），有切点 scale=1；⑤**每段独立显示**——段装得下顶对齐、余白留页尾，`clipBounds` 裁到段高，切点在 `PageImage.prepare` 后台算好、预取携带，段号恢复条件改为「传入页 == 存页」。真机验证 ment p6/p12、hanae p2/p10、kakao p9/p10、agata p7/p8/p9/p12。方案见 `docs/裁白边最大化方案-v1.md` §11。
- 1.4.0 落地按书裁边 + 手动裁剪：①`CropStore`（`moyue_crop` 单 JSON + 缓存 + `commit()`，键 `pkg:seriesId`）按书记忆档位与留白，优先链 `本页 > 奇数/偶数页 > 全部 > 本书档位 > 全局`；②留白 0/5/10/20% 在自动检测到的白边上**只扩不缩**，手动框不受影响；③`CropEditorDialog` 全屏编辑器：整页预览不裁边、框外不画遮罩、四角/边中点拖动抬手落定、四边 ±1%/±5% 步进、四作用域，框存**整页比例**；④长按菜单「裁剪与留白」+ 本书对话框（档位/留白/手动裁剪本页/恢复本页自动/清除本书裁边）；⑤诊断面板「裁边」原因码；⑥全局默认仍 off，Crop 2.0 判据未改。方案与实施记录见 `docs/自动与手动裁剪方案-v1.md` §11。
- 1.4.1 落地目录级扫描过滤：①`ScanFilter` + `Prefs` 名单（`(root,key)`，文件绝对路径 / SAF document uri）为黑名单，`ArchiveEngine.collect` 与 `SafScanner.walk` **遍历时直接剪枝**（真剪枝，不扫完再滤），文件模式也跳 `.` 开头目录；②浏览页长按文件夹排除/恢复，已排除目录仍可见并标「· 已排除」；③书架计数「已排除 M 个文件夹」、空态、刷新 chip、改名单立即重扫；④设置页名单逐条/全部恢复 + 空态 + 换根后的「其他书库」分组；⑤换根不清名单、只对当前根生效；单本仍沿用「从书架移除」。方案与实施记录见 `docs/扫描过滤方案-v1.md` §14。
- 1.4.2 做冷启动快照 + 书架删除文件：①**冷启动先出书架**——`ShelfCodec`/`ShelfCache` 把上次扫描结果（含 entries）落盘到 `filesDir/shelf_snapshot`（gzip + 临时文件 rename），启动先画快照再后台重扫，结果一致不重绘（墨水屏不白闪）；签名 `root|virtual|threshold|lazy|排除名单摘要`，任一变化直接真实扫描；SAF 惰性模式把已索引作品灌回 `SafIndexer`；②**删除文件（永久）**——书架长按新增入口，二次确认后真删磁盘 / SAF 文档，粒度是整个物理包（多作品包确认文案写明「共 N 部作品」），成功后 `purgePackage` 清进度 / 已读 / 书签 / 裁边 / 置顶隐藏 / 封面 / SAF 索引 / 内存表；③**SAF 写权限**——选取器补 `FLAG_GRANT_WRITE_URI_PERMISSION`、只取系统实授的位，老只读授权提示重新授权，API ≤28 补 `WRITE_EXTERNAL_STORAGE`；④封面磁盘缓存命中改线程池解码。方案与验证清单见 `docs/冷启动快照与删除文件方案-v1.md`。
- 已知限制：RAR5 不支持（引导转 CBZ）；SAF 模式下分卷 RAR 的兄弟卷不可见；加密 ZIP 不支持；内层包 >200MB 不自动解出。
- 1.4.2 安装报「签名不一致」已定位并修复：14 个历史 Release APK 证书逐个校验，全部是 `d9ba8894…581ff7`，发版链路没问题；设备上那个「1.3.9」是 `dev-adb.ps1 -Action install` 装进去的 debug 包（`CN=Android Debug`，`7baa8f10…`），与正式包同名顶位，界面分不出来。修法：debug 变体改包名 `com.moyue.comic.debug` + 版本号 `-debug`、`dev-adb.ps1` 默认只碰 debug 包（`-Release` 才碰正式包）、新增 `scripts/dev/signature-check.ps1`（一条命令判断证书与能否覆盖安装）、`release.ps1` 加包名门禁。Android 8.1 不支持 v3 密钥轮换，已装 debug 包的设备只能卸载重装（进度/书签/裁边会清，漫画文件不动）。见 `docs/签名不一致排查与修复-v1.md`。
- 未做抖动（dithering）：16 级灰 + A7 上收益不抵噪点；锐化已于 1.3.6 补上。
- 边角情形：若设备连 `xdpi` 也虚报（诊断面板显示倍率 ×1.00 但屏幕确实是 212PPI），自动归一失效，需在设置页手动选 130%。
- 已真机验证（1.3.7，USB adb 实测）：网格 1:1（间距精确 100px）、右列不再被裁、kakao 真页细字/网点锐利、「画面发糊」「右边少一截」两项反馈闭环。
- 已真机验证（1.3.8，USB adb 实测）：适应宽度分页段号「第 4 / 4 页 · 1/2」→ `2/2` 与 `▲` 正确；停在第 2 段退出重进仍恢复 `2/2`；整页模式段数恒 1；裁边三档均不吃内容（浅灰线、成片脏点、灰纸保留；P1 白边 58→9px）；浏览页行根满宽、chip 固定 `x=658..728`；书架列表行点击热区覆盖整行；返回 chip 高 62px、页码 13sp、设置 chip 62px。
- 已真机验证（1.3.9，USB adb 实测，裁边关闭）：ment p6 免责竖排页不再劈开、单页完整；ment p12 `1/2` 顶部城景面板与 `2/2` 下方两格各自完整且不重叠；hanae p2（1873 行超长页）无切点 → scale 0.667、两次段内拖动到底整页完整；hanae p10 `2/2` 退出重进恢复 `10 / 208 · 2/2`；kakao p9/p10、agata p7/p8/p9/p12 两段完整，切点 628r/613p/815r/308p。验收截图 `build/dev/v139_*.png`。
- 已知边界（1.3.9）：离线统计 agata/hanae/ment 共 7 个原 1.3.8 切页因邻近内容护栏不再切（agata 4/156、ment 1/25、hanae 2/67），均已抽样确认安全；无安全切点的超长页最多缩到 0.667，余下靠段内拖动。
- 已知边界（1.3.8）：裁边标准档对 2×2 灰尘未比保守档多裁（360px 缩略图双线性把灰尘连成片，8 邻域剔除不触发），按「宁可少裁」接受，未改面积阈值；详见 `docs/裁白边最大化方案-v1.md` §10。
- 已真机验证（1.4.1，USB adb 实测，crop-check 758×780 样张）：三档基线与 1.3.9 判据一致——P1 58/58→9/8、P2 39→9（3px 浅灰线留在最左）、P3/P4 78→74（裁 L≈13/R≈75 后 fitWidth 放大 1.13×，脏点仍在最左）、标准档与保守档逐项相同；P5 手动框 10% 得 `0/0/48/48`（减 47px 居中偏移即 1px），框外 30px 黑块消失、框内细框完整；退出到浏览页重进同页读数不变（持久化 OK），返回第 4 页仍是 78/78（「仅本页」隔离 OK）。口径与完整数据见 `docs/自动与手动裁剪方案-v1.md` §11.3。
- 已知边界（1.4.1 踩坑）：`packageId = sha1(路径|大小|mtime)`，重新 push 同一路径的 CBZ 会换 packageId，旧书的手动框/进度读不到——不是丢数据，是「换了本书」；测手动框必须 push 之后再录。
- 待真机验证（1.4.2 已发版，设备未连接尚未测，下一轮优先补）：①杀进程重开后书架与封面先出现、骨架不再停数秒；②换书库根 / 改拆分 / 排除目录后不展示旧快照；③快照损坏 / 空书架回退真实扫描；④SAF 惰性冷启动卡不退回「待导入」；⑤普通目录删除文件二次确认、整包多作品一起消失；⑥删除后进度 / 书签 / 裁边 / 置顶 / 封面全部清空；⑦SAF 老只读授权删除时提示重新授权；⑧「从书架移除」行为不变。清单见 `docs/冷启动快照与删除文件方案-v1.md` §4.2。
- 待真机验证（1.4.0 遗留）：ment p12 / hanae p2 手动框后分页重算与段号回 1、灰纸样张留白 0/10/20 观感、kakao 奇偶框翻页交替、应用后翻下一页再翻回不用旧预取图、步进连点 10 次无全刷闪、拖动残影观感。
- 待真机验证（1.3.6 遗留）：同一页开关锐化对比（气泡细字、网点页是否出白边光晕）、灰底扫描件是否出「沙砾」、中间调渐变台阶是否比 1.3.5 少、连翻 20 页是否卡顿、诊断面板 `sharpen` 耗时 ≤50ms、连翻 100 页是否 OOM。
- 待真机验证（1.3.4 遗留）：裁边保守档是否还吃内容（重点看「左下侧浅色网点」页）、三档观感对比、合集封面网格是否显示封面、包中包解出与 >200MB 提示、书架骨架是否替代白屏、长按菜单是否误触、移除记录后从浏览页能否恢复。
- 待真机验证（1.3.3 遗留）：快速退出（返回即杀进程）后进度是否保住。
- 待真机验证（1.3.2 遗留）：「整页 + 轻度」与「适应宽度 + 轻度」手感对比、设置页诊断面板四行数据（面板/窗口尺寸、dpi、倍率、页面解码耗时）。

## 环境注意（踩过的坑）

- **本机控制台是 GBK**：PowerShell 直接 `Get-Content` 读中文会乱码，不代表文件损坏。读写中文必须用 read/edit 工具，或在脚本里显式指定 UTF-8。
- **`.ps1` 里出现中文时必须存成 UTF-8 with BOM**：PowerShell 5.1 把无 BOM 的 UTF-8 当 ANSI 读，中文字节会把引号吞掉，脚本直接解析失败（表现为莫名其妙的 `缺少终止符`）。`release.ps1` / `dev-adb.ps1` / `scripts\dev\signature-check.ps1` 都带 BOM。
- **`gradle.properties` 不要加 `-Dfile.encoding=UTF-8`**：Windows 中文路径下会导致 TestWorker `ClassNotFoundException`。
- `gradle.properties` 必须保留 `android.overridePathCheck=true`（中文工程路径必需）。
- `services.gradle.org` 极慢，Gradle 发行版走腾讯镜像；`settings.gradle.kts` 已把阿里云 Maven 放在 `google()` 之前。
- 构建结束必须看 `$LASTEXITCODE`：`--console=plain` 下失败信息可能被大量 warning 淹没。
