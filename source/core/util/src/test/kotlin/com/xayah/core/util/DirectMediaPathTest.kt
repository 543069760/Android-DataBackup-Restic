package com.xayah.core.util

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [PathUtil.toDirectMediaPath] 的边界行为。
 *
 * 这个映射只用于「备份读取侧」：让 tar 与 exists/calculateSize 走 `/data/media/<uid>`
 * 的真实目录，避开 FUSE 在 close()/release 阶段把写回错误上报成 EIO 的问题。
 * 一旦它误改了别的路径，备份落点或归档内相对路径就会跟着变，所以每条边界都钉住。
 */
class DirectMediaPathTest {
    @Test
    fun mapsPrimaryEmulatedPath() {
        assertEquals(
            "/data/media/0/Download",
            PathUtil.toDirectMediaPath("/storage/emulated/0/Download"),
        )
    }

    @Test
    fun mapsSecondaryUsers() {
        assertEquals(
            "/data/media/999/DCIM",
            PathUtil.toDirectMediaPath("/storage/emulated/999/DCIM"),
        )
        assertEquals(
            "/data/media/10/Pictures",
            PathUtil.toDirectMediaPath("/storage/emulated/10/Pictures"),
        )
    }

    @Test
    fun keepsNestedSegmentsUntouched() {
        // 只替换前缀，尾部原样保留（含空格与中文，不做任何规范化）。
        assertEquals(
            "/data/media/0/Download/放根目录/twrp_liuqin_a16_jiemi.img",
            PathUtil.toDirectMediaPath("/storage/emulated/0/Download/放根目录/twrp_liuqin_a16_jiemi.img"),
        )
    }

    @Test
    fun keepsRelativeTraversalAsIs() {
        // 不消解 ".."，避免改动既有语义。
        assertEquals(
            "/data/media/0/a/../b",
            PathUtil.toDirectMediaPath("/storage/emulated/0/a/../b"),
        )
    }

    @Test
    fun leavesExternalStorageAlone() {
        // 外置卡 / OTG 本就是 vfat/exfat 直读，没有 FUSE 这层。
        assertEquals(
            "/mnt/media_rw/E7F9-FA61/backup",
            PathUtil.toDirectMediaPath("/mnt/media_rw/E7F9-FA61/backup"),
        )
    }

    @Test
    fun leavesDataMediaAlone() {
        // 幂等：已经是直读视图时不得二次替换。
        assertEquals(
            "/data/media/0/Download",
            PathUtil.toDirectMediaPath("/data/media/0/Download"),
        )
    }

    @Test
    fun leavesOtherPathsAlone() {
        assertEquals("/data/data/com.example", PathUtil.toDirectMediaPath("/data/data/com.example"))
        assertEquals("/proc/1/root/data/user/0", PathUtil.toDirectMediaPath("/proc/1/root/data/user/0"))
        assertEquals("/sdcard/Download", PathUtil.toDirectMediaPath("/sdcard/Download"))
        assertEquals("", PathUtil.toDirectMediaPath(""))
    }

    @Test
    fun requiresNumericUserIdSegment() {
        // 只有 uid 段才可能映射；非数字段或缺失子路径一律原样返回。
        assertEquals(
            "/storage/emulated/self/Download",
            PathUtil.toDirectMediaPath("/storage/emulated/self/Download"),
        )
        assertEquals(
            "/storage/emulated/0",
            PathUtil.toDirectMediaPath("/storage/emulated/0"),
        )
        // 带尾斜杠时尾部原样保留，映射的是同一个目录。
        assertEquals(
            "/data/media/0/",
            PathUtil.toDirectMediaPath("/storage/emulated/0/"),
        )
    }

    @Test
    fun doesNotMatchLookalikePrefix() {
        // "/storage/emulated0/..." 不是 emulated 根，不能被前缀匹配吃掉。
        assertEquals(
            "/storage/emulated0/Download",
            PathUtil.toDirectMediaPath("/storage/emulated0/Download"),
        )
    }
}