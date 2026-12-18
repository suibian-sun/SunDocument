package com.suibian.sunfile

import com.suibian.sunfile.data.EditorDrafts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** 编辑器草稿元信息的编解码：恢复草稿时靠它确认路径与编码没有串 */
class EditorDraftTest {

    @Test
    fun `key 稳定且不同路径不冲突`() {
        val a = EditorDrafts.keyOf("/sdcard/a.txt")
        assertEquals(a, EditorDrafts.keyOf("/sdcard/a.txt"))
        assertEquals(32, a.length)
        assertNotEquals(a, EditorDrafts.keyOf("/sdcard/b.txt"))
    }

    @Test
    fun `meta 往返保持一致`() {
        val meta = EditorDrafts.Meta("/sdcard/note.md", "GB18030", "CRLF", 1_700_000_000_000L)
        val parsed = EditorDrafts.parseMeta(EditorDrafts.encodeMeta(meta))
        assertNotNull(parsed)
        assertEquals(meta, parsed)
    }

    @Test
    fun `非法或损坏的 meta 返回 null`() {
        assertNull(EditorDrafts.parseMeta(""))
        assertNull(EditorDrafts.parseMeta("v1\n/a.txt\nUTF-8"))
        assertNull(EditorDrafts.parseMeta("v2\n/a.txt\nUTF-8\nLF\n123"))
        assertNull(EditorDrafts.parseMeta("v1\n/a.txt\nUTF-8\nLF\nabc"))
    }

    @Test
    fun `路径里的换行不会破坏 meta 结构`() {
        val meta = EditorDrafts.Meta("/sdcard/a\nb.txt", "UTF-8", "LF", 42L)
        val parsed = EditorDrafts.parseMeta(EditorDrafts.encodeMeta(meta))
        assertNotNull(parsed)
        assertEquals(5, EditorDrafts.encodeMeta(meta).split('\n').size)
        assertEquals("LF", parsed!!.newline)
    }
}
