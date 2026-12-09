package com.moyue.comic.ui

import android.content.Context
import android.content.Intent
import com.moyue.comic.data.Analytics
import com.moyue.comic.data.ArchiveEngine
import com.moyue.comic.data.ArchiveException
import com.moyue.comic.data.PasswordStore
import com.moyue.comic.data.Prefs
import com.moyue.comic.data.SeriesRepo
import com.moyue.comic.data.SourceResolver
import com.moyue.comic.model.VirtualSeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 点一个包之后的**唯一**分岔口。
 *
 * 1.3.3 的规则是「包中包/多作品才进文件树」，1.3.4 把文件树整个删掉，改成：
 *
 *  - 单本 → 直接进阅读器（有进度接着上次那页）；
 *  - 多作品 → 进 [WorksGridActivity] 封面网格，一屏看清都是什么；
 *  - 纯包中包（顶层没有图，里面才有书）→ 同样进网格，卡片是内层包；
 *  - 什么都开不出来 → 错误页。
 *
 * 判定必须**先开包**（只有开包才知道里面几本），所以这个函数是 suspend 的，
 * 且只能放在点击时调，绝不能放进列表渲染循环里 —— 一屏几十个包就是几十次磁盘 IO。
 */
object ArchiveRouter {

    sealed class Outcome {
        /** 要启动的页面（已经带好参数） */
        data class Go(val intent: Intent) : Outcome()

        /** 开不出来：交给错误页，kind 是 [com.moyue.comic.model.ErrKind] 名 */
        data class Fail(val kind: String) : Outcome()
    }

    /**
     * 打开一个物理包。
     *
     * @param startIndex -1 表示「按进度自动决定」
     */
    suspend fun openPackage(
        ctx: Context,
        packagePath: String,
        sourceType: String,
        startIndex: Int = -1
    ): Outcome {
        var errKind = "DAMAGED"
        val (local, series) = withContext(Dispatchers.IO) {
            val file = try {
                SourceResolver.resolve(ctx, packagePath, sourceType)
            } catch (e: ArchiveException) {
                errKind = e.kind.name
                null
            } catch (e: Exception) {
                null
            }
            if (file == null) return@withContext Pair(null, emptyList<VirtualSeries>())
            val list = try {
                ArchiveEngine.openSeries(
                    file, Prefs.virtualSeries(ctx), Prefs.threshold(ctx),
                    sourceType, packagePath
                )
            } catch (e: ArchiveException) {
                errKind = e.kind.name
                emptyList<VirtualSeries>()
            } catch (e: Exception) {
                emptyList<VirtualSeries>()
            }
            Pair(file, list)
        } ?: Pair(null, emptyList<VirtualSeries>())

        if (local == null && series.isEmpty()) return Outcome.Fail(errKind)

        // 从浏览页再点一次 = 用户想要它回来：取消书架上的隐藏
        Prefs.unhide(ctx, series.firstOrNull()?.packageId ?: "")

        val single = ArchiveEngine.directReadTarget(series)
        if (single != null) {
            SeriesRepo.putAll(series)
            Analytics.log(ctx, "archive_direct_read",
                "src" to sourceType, "fmt" to single.format, "works" to series.size)
            val i = Intent(ctx, ReaderActivity::class.java)
                .putExtra("seriesId", single.seriesId)
            if (startIndex >= 0) i.putExtra("startIndex", startIndex)
            return Outcome.Go(i)
        }

        // 多作品、纯包中包、或者「拆出来是空的但里面有包」：都交给网格，
        // 让用户自己挑具体哪一本；网格里再决定是直读还是继续往下钻。
        val hasInner = withContext(Dispatchers.IO) {
            local != null && try {
                ArchiveEngine.hasInnerArchives(local)
            } catch (e: Exception) {
                false
            }
        }
        if (series.isEmpty() && !hasInner) return Outcome.Fail(errKind)

        Analytics.log(ctx, "archive_open_grid",
            "src" to sourceType, "works" to series.size, "inner" to hasInner)
        return Outcome.Go(
            Intent(ctx, WorksGridActivity::class.java)
                .putExtra("packagePath", packagePath)
                .putExtra("sourceType", sourceType)
        )
    }

    /** 直接阅读一本已在仓库里的作品（书架卡片、网格卡片、详情页按钮共用） */
    fun readIntent(ctx: Context, s: VirtualSeries, startIndex: Int = -1): Intent {
        SeriesRepo.put(s)
        Prefs.unhide(ctx, s.packageId)
        val i = Intent(ctx, ReaderActivity::class.java).putExtra("seriesId", s.seriesId)
        if (startIndex >= 0) i.putExtra("startIndex", startIndex)
        return i
    }

    /** 该作品的起始页（1-based 进度 → 0-based index）；没有进度给 0 */
    fun startIndexOf(ctx: Context, s: VirtualSeries): Int {
        val p = com.moyue.comic.data.ProgressStore.getWork(ctx, s.packageId, s.seriesId)
        return if (p != null && p.hasProgress) (p.pageIndex - 1).coerceAtLeast(0) else 0
    }

    fun errorIntent(
        ctx: Context,
        kind: String,
        packagePath: String,
        sourceType: String,
        packageId: String = ""
    ): Intent {
        val pid = packageId.ifEmpty {
            if (sourceType == VirtualSeries.SOURCE_SAF) ArchiveEngine.safPackageId(packagePath)
            else ArchiveEngine.packageId(File(packagePath), sourceType, packagePath)
        }
        return Intent(ctx, ErrorActivity::class.java)
            .putExtra("kind", kind)
            .putExtra("packagePath", packagePath)
            .putExtra("sourceType", sourceType)
            .putExtra("packageId", pid)
    }

    /** 内层包密码：与外层包同密码时直接沿用（常见于整套打包时统一加密） */
    fun passwordFor(ctx: Context, packageId: String): String? = PasswordStore.get(packageId)
}
