package com.moyue.comic.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.moyue.comic.model.ErrKind
import com.moyue.comic.model.VirtualSeries
import java.util.concurrent.Executors

/**
 * SAF 按需导入 / 索引。
 *
 * 背景：SAF 只给输入流，而本产品的所有性能设计（ZipFile 中央目录、PDF fd、RAR 条目 seek）
 * 都建立在「可随机访问的本地文件」上，所以必须有一次「导入」。
 * 全量导入的问题不是慢一点，而是**首扫时间与库里包的总量成正比**——囤积者的库里可能有几十 GB。
 *
 * 因此改成按需：
 *  - 首扫只读目录元数据，书架立刻可用（占位卡）；
 *  - 用户点开某个包时才导入 + 索引，成本只跟这一个包有关；
 *  - 单线程串行，避免几个包同时拷贝把 I/O 打满；
 *  - 索引结果在内存里按 packageId 缓存，回书架不会退回占位。
 */
object SafIndexer {

    private val pool = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private val inflight = HashSet<String>()
    private val indexed = HashMap<String, List<VirtualSeries>>()

    fun cached(packageId: String): List<VirtualSeries>? =
        synchronized(indexed) { indexed[packageId] }

    fun remember(list: List<VirtualSeries>) {
        val pid = list.firstOrNull()?.packageId ?: return
        synchronized(indexed) { indexed[pid] = list }
    }

    fun clear() = synchronized(indexed) { indexed.clear() }

    /** 包被删除后丢掉内存索引，避免重扫时把已删的条目又放回书架 */
    fun forget(packageId: String) {
        synchronized(indexed) { indexed.remove(packageId) }
    }

    /**
     * 导入并索引一个 SAF 包。
     * @param cb 主线程回调：成功给 series 列表，失败给错误码（[ErrKind] 名）
     */
    fun index(ctx: Context, pending: VirtualSeries, cb: (List<VirtualSeries>?, String?) -> Unit) {
        val app = ctx.applicationContext
        synchronized(inflight) {
            if (!inflight.add(pending.packageId)) return
        }
        pool.execute {
            var out: List<VirtualSeries>? = null
            var err: String? = null
            try {
                val local = SafScanner.materializeUri(app, pending.packagePath)
                if (local == null) {
                    err = ErrKind.DAMAGED.name
                } else {
                    out = ArchiveEngine.openSeries(
                        local,
                        Prefs.virtualSeries(app),
                        Prefs.threshold(app),
                        VirtualSeries.SOURCE_SAF,
                        pending.packagePath
                    )
                    remember(out)
                }
            } catch (e: ArchiveException) {
                err = e.kind.name
            } catch (e: Exception) {
                err = ErrKind.DAMAGED.name
            } finally {
                synchronized(inflight) { inflight.remove(pending.packageId) }
            }
            val result = out
            val fail = err
            main.post { cb(result, fail) }
        }
    }
}
