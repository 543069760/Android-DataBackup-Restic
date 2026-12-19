package com.xayah.feature.setup.page.two

import java.util.UUID

/**
 * 「用空密码打开已有仓库」的确认门控（纯 Kotlin，不依赖 Android，可直接做单元测试）。
 *
 * 引导页里所有打开已有仓库的入口（已有仓库模式、全新模式自动探测复用、ViewModel 内部兜底）
 * 都会先经过 [request]：
 * - 空密码：只挂起为带唯一 [Pending.attemptId] 的请求，不执行任何仓库 I/O，等待 UI 展示 10 秒无密码确认框；
 * - [confirm] 必须携带当前挂起请求的 attemptId，并且只有 `canStart` 真正抢占到执行权时才一次性消费；
 * - [cancel] 也必须携带 attemptId，只能让同一请求失效，不会误杀后来挂起的新请求；
 * - 非空密码直接放行并清掉旧挂起，避免确认了 A 却打开 B。
 *
 * 所有状态转换都在同一把锁内完成；UI 的确认/取消走同步方法，避免两个异步协程乱序导致
 * "已经取消却仍被确认打开"。
 */
internal class PasswordlessOpenGate(
    private val newAttemptId: () -> String = { UUID.randomUUID().toString() },
) {
    data class Pending(val attemptId: String, val repoPath: String)

    sealed interface Decision {
        /** 当前已有操作在进行或仓库已可用，忽略本次请求。 */
        data object Ignore : Decision

        /** 空密码且未经确认：请求已挂起，等用户走完倒计时确认。 */
        data class AwaitConfirmation(val pending: Pending) : Decision

        /** 可以立即执行打开。 */
        data object Proceed : Decision
    }

    @Volatile
    var pending: Pending? = null
        private set

    @Synchronized
    fun request(
        repoPath: String,
        password: String,
        canStart: Boolean,
        reserve: () -> Boolean = { true },
    ): Decision {
        if (!canStart) return Decision.Ignore
        if (password.isEmpty()) {
            val request = Pending(attemptId = newAttemptId(), repoPath = repoPath)
            pending = request
            return Decision.AwaitConfirmation(request)
        }
        // 非空密码无需确认，但执行权必须在同一把锁内抢占：先清 pending 再出锁抢 inFlight
        // 会被并发请求插队，导致本请求被静默丢弃或界面残留过期确认框。
        if (!reserve()) return Decision.Ignore
        pending = null
        return Decision.Proceed
    }

    /**
     * 非「打开已有仓库」的仓库操作（新建、删除）开始前调用：
     * 与 [request]/[confirm] 共用同一把锁抢占执行权，并清掉已不可能再执行的挂起请求。
     */
    @Synchronized
    fun reserveExclusive(reserve: () -> Boolean): Boolean {
        if (!reserve()) return false
        pending = null
        return true
    }

    /**
     * 用户已确认无密码打开：attemptId 匹配且 [canStart] 成功（如抢占 inFlight）时才返回挂起请求并清空。
     * 不匹配、重复确认或当前无法开始都返回 null；无法开始时保留挂起，用户可稍后重试或取消，不会静默丢弃。
     */
    @Synchronized
    fun confirm(attemptId: String, canStart: () -> Boolean = { true }): Pending? {
        val request = pending ?: return null
        if (request.attemptId != attemptId) return null
        if (!canStart()) return null
        pending = null
        return request
    }

    /** 仅当 attemptId 是当前挂起请求时取消；返回是否真的撤销了请求。 */
    @Synchronized
    fun cancel(attemptId: String): Boolean {
        val request = pending ?: return false
        if (request.attemptId != attemptId) return false
        pending = null
        return true
    }
}
