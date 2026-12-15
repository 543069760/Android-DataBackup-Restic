package com.xayah.core.model

import com.xayah.core.model.restic.ResticNoteTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 备注字符规整规则。
 *
 * 这些约束都对应真实会出问题的场景（详见 [ResticNoteTag] 的注释），
 * 任何一条回退都会让云端仓库出现难以排查的解析异常。
 */
class ResticNoteTagTest {

    @Test
    fun `逗号被剔除而不是替换`() {
        assertEquals("换机前的微信重要", ResticNoteTag.filterInput("换机前的微信,重要"))
        // sanitize 走同一条过滤链
        assertEquals("换机前的微信重要", ResticNoteTag.sanitize("换机前的微信,重要"))
    }

    @Test
    fun `换行与制表被剔除`() {
        assertEquals("第一行第二行", ResticNoteTag.sanitize("第一行\n第二行"))
        assertEquals("ab", ResticNoteTag.filterInput("a\tb"))
        assertEquals("ab", ResticNoteTag.filterInput("a\rb"))
    }

    @Test
    fun `引号与反斜杠被剔除`() {
        assertEquals("note", ResticNoteTag.filterInput("\"note\""))
        assertEquals("ab", ResticNoteTag.filterInput("a\\b"))
        assertEquals("ab", ResticNoteTag.filterInput("a`b"))
    }

    @Test
    fun `控制字符被剔除`() {
        assertEquals("ab", ResticNoteTag.filterInput("a\u0000b"))
        assertEquals("ab", ResticNoteTag.filterInput("a\u001Fb"))
        assertEquals("ab", ResticNoteTag.filterInput("a\u007Fb"))
    }

    @Test
    fun `正常内容与emoji完整保留`() {
        val text = "换机前的微信 backup-2024 (重要) ✅"
        assertEquals(text, ResticNoteTag.filterInput(text))
    }

    @Test
    fun `超长输入被截断到上限`() {
        val long = "备".repeat(ResticNoteTag.MAX_LENGTH + 20)
        assertEquals(ResticNoteTag.MAX_LENGTH, ResticNoteTag.filterInput(long).length)
    }

    @Test
    fun `空白输入视为无备注`() {
        assertNull(ResticNoteTag.sanitize(""))
        assertNull(ResticNoteTag.sanitize("   "))
        assertNull(ResticNoteTag.sanitize(",,,,"))
        assertNull(ResticNoteTag.sanitize(null))
    }

    @Test
    fun `首尾空白被去掉但中间空格保留`() {
        assertEquals("换机前 的微信", ResticNoteTag.sanitize("  换机前 的微信  "))
    }

    @Test
    fun `加前缀后可被原样还原`() {
        val tag = ResticNoteTag.toTag("换机前")!!
        assertEquals("note:换机前", tag)
        assertEquals("换机前", ResticNoteTag.fromTags(listOf("user_0-x-1-apk", tag)))
        assertNull(ResticNoteTag.toTag(",,,"))
    }

    @Test
    fun `备注tag可与业务tag区分`() {
        assertEquals(true, ResticNoteTag.isNoteTag("note:abc"))
        assertEquals(false, ResticNoteTag.isNoteTag("user_0-pkg-1-apk"))
    }
}