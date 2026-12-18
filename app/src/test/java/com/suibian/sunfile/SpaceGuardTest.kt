package com.suibian.sunfile

import com.suibian.sunfile.data.SpaceGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** 存储写满时的预检与报错文案 */
class SpaceGuardTest {

    @Test
    fun `所需空间包含最小余量`() {
        // 小文件也至少留 8MB 余量，避免把分区压到 100%
        assertEquals(1024L + 8L * 1024 * 1024, SpaceGuard.required(1024))
        // 大文件按 3% 留余量
        val big = 1024L * 1024 * 1024
        assertEquals(big + (big * 0.03).toLong(), SpaceGuard.required(big))
        assertEquals(0L, SpaceGuard.required(0))
    }

    @Test
    fun `空间充足不提示`() {
        assertNull(SpaceGuard.shortfallMessage(1024, 100L * 1024 * 1024, "解压"))
        assertNull(SpaceGuard.shortfallMessage(0, 0, "解压"))
    }

    @Test
    fun `空间不足给出可读提示`() {
        val msg = SpaceGuard.shortfallMessage(
            500L * 1024 * 1024,
            10L * 1024 * 1024,
            "解压"
        )
        assertNotNull(msg)
        assertTrue(msg!!.contains("存储空间不足"))
        assertTrue(msg.contains("解压"))
        assertTrue(msg.contains("当前可用"))
        assertTrue(msg.contains("清理"))
    }

    @Test
    fun `识别底层磁盘满异常`() {
        assertTrue(SpaceGuard.isNoSpace(IOException("write failed: ENOSPC (No space left on device)")))
        assertTrue(SpaceGuard.isNoSpace(RuntimeException("wrapper", IOException("No space left on device"))))
        assertTrue(SpaceGuard.isNoSpace(IOException("存储空间已满，压缩中断。请清理空间后重试。")))
        assertTrue(!SpaceGuard.isNoSpace(IOException("Permission denied")))
    }

    @Test
    fun `磁盘满异常翻译成中文`() {
        val e = SpaceGuard.friendly(IOException("write failed: ENOSPC"), "压缩")
        assertEquals("存储空间已满，压缩中断。请清理空间后重试。", e.message)
        val other = IOException("Permission denied")
        assertEquals(other, SpaceGuard.friendly(other, "压缩"))
    }
}
