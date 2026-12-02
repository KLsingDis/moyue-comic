package com.moyue.comic

import android.app.Application
import android.content.Context

/**
 * 全局 Application。
 *
 * 存在的唯一理由：分卷 RAR 的拼合、缓存目录定位这类动作发生在数据层深处
 * （ArchiveEngine / RarEngine 没有也不该有 Activity 上下文），
 * 给它一个进程级 Context 比到处传参更不容易漏。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        private var instance: App? = null

        /** 拿不到时抛异常：调用点都在 UI 已启动之后，真拿不到说明进程初始化有问题 */
        val ctx: Context get() = requireNotNull(instance) { "App 尚未初始化" }

        /** 允许降级：缓存类能力拿不到上下文时静默跳过，不影响主流程 */
        fun ctxOrNull(): Context? = instance
    }
}
