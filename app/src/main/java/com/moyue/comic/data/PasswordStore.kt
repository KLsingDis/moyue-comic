package com.moyue.comic.data

/**
 * 压缩包密码，**只放内存**。
 *
 * 为什么不做持久化：本产品的隐私承诺是「不写用户内容、不联网」，密码属于用户凭据，
 * 一旦落盘就要额外做加密与清除策略。折中方案是进程内记住，退出即失效——
 * 阅读一次会话足够用，重启后重新输入一次成本可接受。
 */
object PasswordStore {

    private val mem = HashMap<String, String>()

    fun get(packageId: String): String? = synchronized(mem) { mem[packageId] }

    fun put(packageId: String, password: String) {
        if (packageId.isEmpty() || password.isEmpty()) return
        synchronized(mem) { mem[packageId] = password }
    }

    fun remove(packageId: String) {
        synchronized(mem) { mem.remove(packageId) }
    }

    fun count(): Int = synchronized(mem) { mem.size }

    fun clear() = synchronized(mem) { mem.clear() }
}
