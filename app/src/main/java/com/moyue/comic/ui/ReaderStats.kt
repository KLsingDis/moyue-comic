package com.moyue.comic.ui

/**
 * 最近一页的渲染统计，只给设置页的诊断面板读。
 *
 * 放 object 而不是存 Prefs：这些是「本次运行」的瞬时值，落盘没意义，
 * 而且写 SharedPreferences 会带来 IO 抖动 —— 阅读器翻页路径上一个字都不能多写。
 */
object ReaderStats {

    /** 上一页「解码 + 裁白边 + 精确缩放」总耗时（毫秒），-1 表示还没读过页 */
    @Volatile
    var lastDecodeMs: Long = -1L

    /** 上一页最终位图尺寸 */
    @Volatile
    var lastPageW: Int = 0
    @Volatile
    var lastPageH: Int = 0

    /** 上一页是否真的裁掉了白边 */
    @Volatile
    var lastCropped: Boolean = false

    /** 上一页锐化耗时（毫秒），0 = 这一页没有锐化 */
    @Volatile
    var lastSharpenMs: Long = 0L

    fun describe(): String {
        val ms = lastDecodeMs
        if (ms < 0) return "—"
        val crop = if (lastCropped) " · cropped" else ""
        val sharp = if (lastSharpenMs > 0) " · sharpen ${lastSharpenMs}ms" else ""
        return "${ms}ms · ${lastPageW}×${lastPageH}$crop$sharp"
    }
}
