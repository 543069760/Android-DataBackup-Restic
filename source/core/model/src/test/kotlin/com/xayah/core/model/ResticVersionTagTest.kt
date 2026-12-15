package com.xayah.core.model

import com.xayah.core.model.restic.ResticNoteTag
import com.xayah.core.model.restic.ResticVersionTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 备份版本 tag 的编解码规则。
 *
 * 版本号来自系统的 `versionName`，而 `versionName` 是应用自己声明的任意字符串，
 * 因此必须按**不可信输入**处理：它可能含逗号、换行、引号，也可能极长。
 */
class ResticVersionTagTest {

    @Test
    fun `普通版本号原样保留`() {
        assertEquals("8.0.49", ResticVersionTag.of("8.0.49", 8049))
        assertEquals("ver:8.0.49", ResticVersionTag.toTag("8.0.49", 8049))
    }

    @Test
    fun `版本名为空时回退版本码`() {
        assertEquals("8049", ResticVersionTag.of(null, 8049))
        assertEquals("8049", ResticVersionTag.of("", 8049))
        assertEquals("8049", ResticVersionTag.of("   ", 8049))
    }

    @Test
    fun `版本名与版本码都缺失时返回null`() {
        assertNull(ResticVersionTag.of(null, 0))
        assertNull(ResticVersionTag.of("", 0))
        assertNull(ResticVersionTag.toTag(null, 0))
    }

    @Test
    fun `同时存在时以版本名为主不拼接版本码`() {
        // 列表只展示一行，拼接会让本已较长的字符串更易超宽
        assertEquals("8.0.49", ResticVersionTag.of("8.0.49", 8049))
    }

    @Test
    fun `逗号被剔除`() {
        assertEquals("123", ResticVersionTag.of("1,2,3", 0))
    }

    @Test
    fun `换行与引号反斜杠被剔除`() {
        assertEquals("1.0", ResticVersionTag.of("1\n.0", 0))
        assertEquals("1.0", ResticVersionTag.of("1\t.0", 0))
        assertEquals("1.0", ResticVersionTag.of("\"1.0\"", 0))
        assertEquals("10", ResticVersionTag.of("1\\0", 0))
    }

    @Test
    fun `控制字符被剔除`() {
        assertEquals("1.0", ResticVersionTag.of("1\u0000.0", 0))
        assertEquals("1.0", ResticVersionTag.of("1\u007F.0", 0))
    }

    @Test
    fun `超长版本号被截断`() {
        val long = "1".repeat(ResticVersionTag.MAX_LENGTH + 30)
        assertEquals(ResticVersionTag.MAX_LENGTH, ResticVersionTag.of(long, 0)!!.length)
    }

    @Test
    fun `仅由禁止字符组成视为无版本`() {
        assertNull(ResticVersionTag.of(",,,", 0))
    }

    @Test
    fun `可从批量tag中还原版本`() {
        val tags = listOf("user_0-com.example.app-1768755852316-apk", "ver:8.0.49", "note:换机前")
        assertEquals("8.0.49", ResticVersionTag.fromTags(tags))
        assertEquals("换机前", ResticNoteTag.fromTags(tags))
    }

    @Test
    fun `无版本tag时返回null`() {
        assertNull(ResticVersionTag.fromTags(listOf("user_0-com.example.app-1768755852316-apk")))
        assertNull(ResticVersionTag.fromTags(listOf("ver:")))
        assertNull(ResticVersionTag.fromTags(emptyList()))
    }

    @Test
    fun `版本tag与备注tag互不干扰`() {
        assertTrue(ResticVersionTag.isVersionTag("ver:1.0"))
        assertFalse(ResticVersionTag.isVersionTag("note:abc"))
        assertFalse(ResticNoteTag.isNoteTag("ver:1.0"))
        // 两者前缀不同，不会互相遮蔽
        assertNotEqualsPrefix()
    }

    private fun assertNotEqualsPrefix() {
        assertFalse(ResticVersionTag.PREFIX == ResticNoteTag.PREFIX)
    }
}