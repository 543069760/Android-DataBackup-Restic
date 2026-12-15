package com.xayah.feature.main.restore

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 备注写入的唯一入口与状态源。
 *
 * 为什么必须是应用级单例：
 *
 * 1. **写入不能绑定页面生命周期**。改备注是「写新快照 + 删旧快照」的远程操作，
 *    云端可达数秒。之前把协程挂在详情页的 `rememberCoroutineScope()` 上，用户返回列表
 *    时详情页被销毁，协程随之取消 —— 仓库可能已写入一半，页面状态也全丢，
 *    再次进入详情页拿着旧 snapshot id 编辑必然失败。
 *
 * 2. **详情页与列表页是兄弟路由**，各自持有独立 ViewModel，没有共享的父作用域。
 *    用 `SavedStateHandle` 传 `ResticBackupGroup` 会直接崩溃（它既不是 Parcelable
 *    也不是 Serializable），所以需要一个两侧都能观察的公共状态源。
 *
 * 3. **幂等**：同一批次写入进行中时，后续请求直接忽略，避免重复点击产生多条新快照、
 *    或两条写入互相覆盖导致 id 混乱。
 *
 * 状态模型：
 * - [running] 正在写入的 key 集合 → 详情页与列表行据此显示 loading 并禁用编辑；
 * - [groups] 每个 key 最近一次成功写入后的分组（持久保留，不消费）→ 详情页与列表页
 *   都用 `groups[key] ?: 各自初值` 派生展示数据。这样即便写入期间来回导航，
 *   再次进入详情页仍能拿到最新快照 id，天然幂等；
 * - [failed] 失败标记，由详情页消费后弹提示。
 */
@Singleton
class ResticNoteWriteCoordinator @Inject constructor() {

    /** 独立于任何页面/ViewModel 的作用域：页面销毁不会取消正在进行的写入。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _running = MutableStateFlow<Set<String>>(emptySet())
    val running: StateFlow<Set<String>> = _running.asStateFlow()

    private val _groups = MutableStateFlow<Map<String, ResticBackupGroup>>(emptyMap())
    val groups: StateFlow<Map<String, ResticBackupGroup>> = _groups.asStateFlow()

    private val _failed = MutableStateFlow<Set<String>>(emptySet())

    /** 该批次是否正在写入备注。 */
    fun isRunning(key: String): Boolean = _running.value.contains(key)

    /**
     * 提交一次备注写入。
     *
     * @param key 批次标识（见 [ResticBackupGroup.noteKey]）
     * @param block 实际写入；返回 null 表示失败
     * @return true = 已接受；false = 该批次已有写入在进行，本次被幂等忽略
     */
    fun submit(key: String, block: suspend () -> GroupNoteUpdate?): Boolean {
        if (isRunning(key)) return false
        _running.update { it + key }
        scope.launch {
            val result = runCatching { block() }.getOrNull()
            if (result != null) {
                _groups.update { it + (key to result.group) }
            } else {
                _failed.update { it + key }
            }
            _running.update { it - key }
        }
        return true
    }

    /** 详情页读取一次失败标记（读完即清除），返回 true 表示需要弹失败提示。 */
    fun consumeFailure(key: String): Boolean {
        if (!_failed.value.contains(key)) return false
        _failed.update { it - key }
        return true
    }
}