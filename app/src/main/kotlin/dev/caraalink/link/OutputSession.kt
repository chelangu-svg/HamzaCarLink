package dev.caraalink.link

/** 与车机的一次连接。协议不同，前台服务只需要这两件事。 */
interface OutputSession {
    /** 打开连接，返回 false 表示配件打不开。 */
    fun start(): Boolean
    fun stop()
}
