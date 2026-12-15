package com.xayah.core.model.restic

/**
 * 用户备注 tag 的唯一编解码入口。
 *
 * 设计约束（均来自真机实测，见 RusticInstrumentedTest 的 note* 用例）：
 *
 * 1. **必须带命名空间前缀**。`parseAppsDb` / `parseFilesDb` 判定业务 tag 的规则是
 *    `parts[0].startsWith("user_")`（包备份）或末段为 `filesbackup|filesconfig`（文件备份）。
 *    备注若整条形如 `user_0-pkg-123-data` 会被解析成一条幽灵备份行，所以备注恒以
 *    [PREFIX] 打头，让 `parts[0]` 永远不是 `user_`。
 *
 * 2. **必须过滤逗号**。rustic 的 `StringList::from_str` 按 `,` 切分，
 *    一条备注会被拆成多个 tag（实测 `备注:a, b` → `[a]` + `[b]`），内容残缺。
 *
 * 3. 备注只是**批次的属性**，不是单条快照的属性。一次应用备份会为每个 DataType
 *    各建一条快照（apk/user/data/config/...），它们共用同一个 `timestamp`；
 *    因此备注只需写在其中一个确定的快照上（本项目取 `apk`），
 *    读取侧用「整组 tags 里找第一个带前缀的」即可还原，不必逐条冗余。
 */
object ResticNoteTag {
    /** 备注 tag 前缀，形如 `note:换机前` */
    const val PREFIX = "note:"

    /** 备注最大长度（字符）。超出截断，避免 tag 过长影响列表展示与仓库体积。 */
    const val MAX_LENGTH = 64

    /**
     * 不允许出现在备注里的字符，输入时即时剔除。
     *
     * 这些字符都会在某个环节出问题，逐条说明：
     *
     * - `,` — rustic `StringList::from_str` 按逗号切分，一条备注会被拆成多个 tag；
     * - 换行 / 回车 / 制表 — tag 是单行字符串，换行会破坏 `tags_flat` 的解析，
     *   且在列表胶囊里显示异常；
     * - `\u0000`-\u001F、`\u007F` — 其余控制字符，一律没有正当用途，且会让 SQLite
     *   / JSON 的文本处理出现不可预期行为；
     * - `"` 与 `\` — restic 把 tags 序列化进 JSON，虽然 serde 会正确转义，但一旦
     *   出现转义异常就会破坏整条快照的解析，禁止比排错更省事；
     * - 全角/半角引号、反引号 — 无技术风险，但与上面统一禁用以保持规则简单可解释。
     *
     * 中英文、数字、常见标点、空格、emoji 全部允许。
     */
    private val FORBIDDEN = Regex("[,\"\\\\`\u0000-\u001F\u007F]")

    /** 输入阶段即用的过滤器：直接删掉不允许的字符，并截断到 [MAX_LENGTH]。 */
    fun filterInput(raw: String): String =
        raw.replace(FORBIDDEN, "").take(MAX_LENGTH)

    /**
     * 把用户输入规整成可安全落盘的备注文本；返回 null 表示「无备注」。
     *
     * 处理：剔除不允许字符 → 去首尾空白 → 截断到 [MAX_LENGTH]。
     */
    fun sanitize(raw: String?): String? {
        if (raw == null) return null
        val cleaned = filterInput(raw).trim()
        return cleaned.ifEmpty { null }
    }

    /** 规整并加前缀，得到可直接塞进 tags 列表的备注 tag；无内容返回 null。 */
    fun toTag(raw: String?): String? = sanitize(raw)?.let { PREFIX + it }

    /** 从一批 tag 中取出备注原文（已去掉前缀）；无备注返回 null。 */
    fun fromTags(tags: List<String>): String? = tags
        .firstOrNull { it.startsWith(PREFIX) && it.length > PREFIX.length }
        ?.removePrefix(PREFIX)
        ?.takeIf { it.isNotBlank() }

    /** 判断某条 tag 是否为备注 tag（供解析侧排除用）。 */
    fun isNoteTag(tag: String): Boolean = tag.startsWith(PREFIX)
}