package com.xayah.core.model.restic

/**
 * 备份版本信息 tag 的唯一编解码入口。
 *
 * 与 [ResticNoteTag] 的差异：
 * - 备注是**用户可编辑**的，会随「改备注」重写快照；
 * - 版本号是**备份时从系统读取**的事实数据，写入后再不修改，只为回溯「这次备份的是
 *   哪个版本」。因此不存在编辑入口，也不需要幂等比较。
 *
 * 设计约束与备注一致（参见 [ResticNoteTag] 的说明），因为二者都作为 restic tag 落盘：
 *
 * 1. **必须带独立命名空间前缀**。`parseAppsDb` 判定业务 tag 用
 *    `parts[0].startsWith("user_")`，版本 tag 若不以自身前缀打头就会被误判；
 *    前缀选 `ver:`，与 `note:` 互不干扰。
 *
 * 2. **必须过滤分隔符**。rustic `StringList::from_str` 按 `,` 切分，一条 tag 含逗号
 *    会被拆成多条；换行/控制字符会破坏 `tags_flat` 解析，反斜杠与双引号在 JSON
 *    序列化中易出意外。版本号虽来自系统（通常很干净），但 `versionName` 由应用自己
 *    声明，可以是任意字符串，因此必须按不可信输入处理。
 *
 * 3. **只是批次属性**。与备注一样只写在批次的 apk 快照上，读取侧扫描整组 tags 取首个
 *    `ver:` 即可还原，不必逐条冗余。
 */
object ResticVersionTag {
    /** 版本 tag 前缀，形如 `ver:8.0.49` */
    const val PREFIX = "ver:"

    /**
     * 版本号最大长度（字符）。
     *
     * versionName 无长度上限，个别应用会塞进很长的构建标记。这里截断，避免 tag 过长
     * 影响仓库体积与列表展示；列表侧另有滚动展示，超长不会显示异常。
     */
    const val MAX_LENGTH = 64

    /** 与 [ResticNoteTag] 相同的禁止字符集，理由见类注释。 */
    private val FORBIDDEN = Regex("[,\"\\\\`\u0000-\u001F\u007F]")

    /** 输入/来源串清理：剔除禁止字符并截断到 [MAX_LENGTH]。 */
    fun filter(raw: String): String = raw.replace(FORBIDDEN, "").take(MAX_LENGTH).trim()

    /**
     * 把版本信息规整成可安全落盘的文本；返回 null 表示无版本信息。
     *
     * 空串、纯空白、仅由禁止字符组成都视为「无版本」，返回 null，
     * 调用方据此不写入 tag —— 历史备份与异常数据因此表现为「不显示」，天然兼容。
     */
    fun sanitize(raw: String?): String? {
        if (raw == null) return null
        return filter(raw).ifEmpty { null }
    }

    /**
     * 由版本名 + 版本码构造 tag 文本。
     *
     * 优先 `versionName`（如 `8.0.49`），为空时回退 `versionCode`（如 `8049`），
     * 二者都没有则返回 null。同时给出时以 `versionName` 为主、不拼接版本码 ——
     * 列表/详情只展示一行，拼接会让本已较长的字符串更易超宽。
     */
    fun of(versionName: String?, versionCode: Long): String? {
        sanitize(versionName)?.let { return it }
        return if (versionCode > 0) versionCode.toString() else null
    }

    /** 规整并加前缀，得到可直接塞进 tags 列表的版本 tag；无内容返回 null。 */
    fun toTag(versionName: String?, versionCode: Long): String? =
        of(versionName, versionCode)?.let { PREFIX + it }

    /** 从一批 tag 中取出版本原文（已去掉前缀）；无版本信息返回 null。 */
    fun fromTags(tags: List<String>): String? = tags
        .firstOrNull { it.startsWith(PREFIX) && it.length > PREFIX.length }
        ?.removePrefix(PREFIX)
        ?.takeIf { it.isNotBlank() }

    /** 判断某条 tag 是否为版本 tag（供解析侧排除用）。 */
    fun isVersionTag(tag: String): Boolean = tag.startsWith(PREFIX)
}