/*
 * 协议事实来自 HyperCar（https://github.com/fw867/hypercar，GPL-3.0），用 Kotlin 重新实现。
 * SPDX-License-Identifier: GPL-3.0-only
 */
package dev.caraalink.carlife

/** 手机车联说的几种 CarLife。小米、OPPO 固定用 4.1；其它品牌的系统组件可能只认旧的明文版本。 */
enum class Dialect(val major: Int, val minor: Int) {
    ENCRYPTED_41(4, 1),
    PLAIN_30(3, 0),
    PLAIN_32(3, 2);

    val plain get() = this != ENCRYPTED_41
}

/**
 * 不知道对方版本时逐个试：4.1 → 3.0 → 3.2 → 再从头来。出过画面就固定下来；
 * 对方已经开始加密认证，说明它就是 4.1，绝不降级到明文。
 */
class DialectPicker(private val automatic: Boolean) {
    var current = Dialect.ENCRYPTED_41
        private set
    private var confirmed = false
    private var failures = 0

    class Round(val picture: Boolean, val authenticated: Boolean, val rejected: Boolean, val negotiating: Boolean)

    /** 一轮连接结束后调用。[Round.negotiating] 表示断在握手阶段，而不是中途掉了某个通道。 */
    fun ended(r: Round) {
        if (!automatic) return
        if (r.authenticated) { select(Dialect.ENCRYPTED_41); confirmed = true; return }
        if (r.picture) { confirmed = true; failures = 0; return }
        failures++
        if (confirmed && !r.rejected && failures < CONFIRMED_TRIES) return
        when (current) {
            Dialect.ENCRYPTED_41 -> if (r.rejected || r.negotiating) select(Dialect.PLAIN_30)
            Dialect.PLAIN_30 -> if (r.rejected || failures >= PLAIN_TRIES) select(Dialect.PLAIN_32)
            Dialect.PLAIN_32 -> if (r.rejected || failures >= PLAIN_TRIES) select(Dialect.ENCRYPTED_41)
        }
    }

    private fun select(d: Dialect) { if (d != current) { current = d; failures = 0 }; confirmed = false }

    private companion object {
        const val PLAIN_TRIES = 2
        const val CONFIRMED_TRIES = 3
    }
}
