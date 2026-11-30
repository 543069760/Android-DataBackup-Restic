package com.xayah.core.common.util

/**
 * 云端 remote（后端存储目录）的两种形态及其转换。
 *
 * 统一约定：**用户书写与界面展示一律从根开始**（`/backup/app/`），与桌面端文件管理器的
 * 习惯一致，不允许出现 `backup/app/` 这种「从当前目录算起」的相对写法。
 *
 * 之所以还要区分两种形态：
 * - **存储/展示形态** 以 `/` 开头且以 `/` 结尾（`/backup/app/`）。目录在 S3 前缀、
 *   WebDAV collection、POSIX 路径里都以 `/` 结尾，尾部分隔符本身就是「这是目录」的语义。
 * - **键/前缀形态** 去掉首尾 `/`（`backup/app`）。历史数据（picker 时代写入的
 *   `CloudEntity.remote` 与备份记录里的 `backupDir`）、客户端列目录用的路径、以及
 *   S3 对象键，都是这种写法。
 *
 * 两种形态互转是幂等的，所以新旧账户数据可以共存：存储值升级成带 `/` 之后，按
 * [toKey] 取键仍然与旧记录完全一致。带首 `/` 只影响 restic 仓库根的拼装——
 * OpenDAL 系（S3/AWS/OSS/OBS/WebDAV）由 opendal 归一化时去掉，传统文件系统
 * （SFTP/FTP）保留为「从根算起」的绝对路径。
 */
object RemotePathUtil {
    /** 手输 remote 路径的校验结果；`null` 表示通过。 */
    enum class InvalidReason {
        /** 规范化后为空：等同于没有填写任何目录（只填一个分隔符也归到这里）。 */
        EMPTY,

        /** 没有以 `/` 开头：应用只接受从存储根目录算起的路径，避免相对路径歧义。 */
        MISSING_LEADING_SLASH,

        /** 没有以 `/` 结尾，无法声明「这是一个目录」。 */
        MISSING_TRAILING_SLASH,

        /** 出现了连续分隔符（`/a//b/`、`///`），中间没有实际目录。 */
        EMPTY_SEGMENT,

        /** 某一级不是真实目录名：`.`、`..` 或包含通配符等非法字符。 */
        ILLEGAL_SEGMENT,
    }

    /**
     * 把 picker 生成的 `pathString` 或用户手输归一化成目录存储形态。
     *
     * 处理反斜杠转正斜杠、丢弃空段与 `.`、`..` 回退一级；结果一律以 `/` 开头并以 `/`
     * 结尾（`/backup/app/`）。结果为空串表示「后端根」（尚未选择具体目录）。picker 与
     * 手输共用这一条规则，保证同一个目录只有一种字符串表示。
     *
     * 注意这是**规范化**而非**校验**：`/a//b/` 会被合并成 `/a/b/`。手输场景必须先过
     * [invalidReasonOf]，否则用户打错的分隔符会被静默吃掉。
     */
    fun toStoredDirectoryPath(raw: String): String {
        val segments = ArrayDeque<String>()
        for (segment in raw.trim().replace('\\', '/').split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeLast()
                else -> segments.addLast(segment)
            }
        }
        return if (segments.isEmpty()) "" else segments.joinToString("/", prefix = "/", postfix = "/")
    }

    /**
     * 路径前缀与数据库键使用的形态：去掉首尾 `/`，与历史数据保持逐字节一致。
     *
     * 首 `/` 必须一起去掉：历史账户存的是 `backup/app/`（无首 `/`），新账户存的是
     * `/backup/app/`，两者取键都是 `backup/app`，才能命中同一批历史备份记录。
     */
    fun toKey(path: String): String = path.trim().trimStart('/').trimEnd('/')

    /**
     * 严格校验手输的 remote 路径，要求「从根开始、每一级都是真实目录名」。
     *
     * 只做规范化会把 `/a//b/` 这类带多余分隔符的写法洗成看似合法的路径，用户输入错误
     * 的分隔符或占位符时就无法察觉；这里逐段检查首尾分隔符、空段、`.`/`..` 与跨协议
     * 非法字符，确保通过校验的值在 S3 前缀、WebDAV collection、SMB/FTP/SFTP 目录上都成立。
     */
    fun invalidReasonOf(raw: String): InvalidReason? {
        val path = raw.trim().replace('\\', '/')
        if (path.isEmpty()) return InvalidReason.EMPTY
        if (!path.startsWith("/")) return InvalidReason.MISSING_LEADING_SLASH
        if (!path.endsWith("/")) return InvalidReason.MISSING_TRAILING_SLASH
        // 只填一个分隔符表示根目录，不是「某个目录」，不能当有效值保存。
        // 必须在取 body 之前判掉，否则 substring(1, 0) 会抛越界异常。
        if (path.length == 1) return InvalidReason.EMPTY

        val body = path.substring(1, path.length - 1)
        if (body.isEmpty()) return InvalidReason.EMPTY
        for (segment in body.split('/')) {
            when {
                segment.isEmpty() -> return InvalidReason.EMPTY_SEGMENT
                segment == "." || segment == ".." -> return InvalidReason.ILLEGAL_SEGMENT
                segment.any { it.isIllegalSegmentChar() } -> return InvalidReason.ILLEGAL_SEGMENT
            }
        }
        return null
    }

    /**
     * 段内不允许出现的字符。
     *
     * 控制字符会让路径在日志/命令行里不可见；其余是 Windows/SMB 的保留字符，S3 虽然允许
     * 把它们当对象名，但同一个账户换成 SMB/FTP 就必然失败，因此统一拒绝。
     */
    private fun Char.isIllegalSegmentChar(): Boolean =
        this < ' ' || this == '\u007F' || this in ILLEGAL_CHARS

    private const val ILLEGAL_CHARS = "*?\"<>|:"
}