package dev.caraalink.service

/**
 * 点“开始连接”后，系统往往还会补送一次“车机已插入”。两次说的是同一根线，
 * 照单全收就会把刚连上的会话停掉重来，车机上表现为第一次连接闪一下就退出。
 */
object DuplicateStart {
    const val WINDOW_MS = 5_000L

    /** [detached]：这次会话开始后线被拔过，再插入就是一次新的连接。 */
    fun shouldIgnore(sessionAlive: Boolean, sameAccessory: Boolean, detached: Boolean, sessionAgeMs: Long): Boolean =
        sessionAlive && sameAccessory && !detached && sessionAgeMs in 0 until WINDOW_MS
}
