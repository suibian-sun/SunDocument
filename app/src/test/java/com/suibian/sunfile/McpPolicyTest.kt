package com.suibian.sunfile

import com.suibian.sunfile.data.McpPolicy
import com.suibian.sunfile.data.McpRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** MCP 访问策略：路径白名单 / 禁止规则、只读、分类开关与 Root shell 授权 */
class McpPolicyTest {

    @Test
    fun `默认策略不拦截普通路径`() {
        val p = McpPolicy()
        assertNull(McpRules.pathBlocked("/sdcard/a.txt", p))
        assertNull(McpRules.toolBlocked("read_file", "files", false, mapOf("path" to "/sdcard/a.txt"), p))
        assertNull(McpRules.toolBlocked("list_dir", "files", false, emptyMap<String, Any>(), p))
    }

    @Test
    fun `路径按目录边界匹配`() {
        val p = McpPolicy(denyPaths = listOf("/data/data"))
        assertNotNull(McpRules.pathBlocked("/data/data", p))
        assertNotNull(McpRules.pathBlocked("/data/data/com.termux/files", p))
        assertNull(McpRules.pathBlocked("/data/database", p))
        assertNotNull(McpRules.pathBlocked("/data/data/", p))
    }

    @Test
    fun `禁止规则优先于允许列表`() {
        val p = McpPolicy(allowPaths = listOf("/sdcard"), denyPaths = listOf("/sdcard/DCIM"))
        assertNull(McpRules.pathBlocked("/sdcard/Download/a.txt", p))
        assertNotNull(McpRules.pathBlocked("/sdcard/DCIM/private.jpg", p))
        assertNotNull(McpRules.pathBlocked("/data/local/tmp", p))
    }

    @Test
    fun `允许列表非空时拦截列表之外的路径`() {
        val p = McpPolicy(allowPaths = listOf("/sdcard/SunDocument/"))
        assertNull(McpRules.pathBlocked("/sdcard/SunDocument/a.txt", p))
        assertNotNull(McpRules.pathBlocked("/sdcard/Other/a.txt", p))
    }

    @Test
    fun `只读模式禁止写入和 shell 但允许读取`() {
        val p = McpPolicy(readOnly = true)
        assertNull(McpRules.toolBlocked("read_file", "files", false, mapOf("path" to "/sdcard/a"), p))
        assertNotNull(McpRules.toolBlocked("write_file", "write", true, mapOf("path" to "/sdcard/a"), p))
        assertNotNull(McpRules.toolBlocked("copy_path", "write", true, mapOf("from" to "/a", "to" to "/b"), p))
        assertNotNull(McpRules.toolBlocked("shell", "shell", true, mapOf("command" to "id"), p))
        assertNotNull(McpRules.toolBlocked("archive_extract", "archive", true, mapOf("path" to "/a.zip", "dest" to "/sdcard"), p))
    }

    @Test
    fun `禁用分类后该分类工具被拒绝`() {
        val p = McpPolicy(disabledCategories = setOf("apk", "shell"))
        assertNotNull(McpRules.toolBlocked("apk_manifest", "apk", false, mapOf("path" to "/a.apk"), p))
        assertNotNull(McpRules.toolBlocked("shell", "shell", true, mapOf("command" to "id"), p))
        assertNull(McpRules.toolBlocked("read_file", "files", false, mapOf("path" to "/a"), p))
    }

    @Test
    fun `Root shell 需要单独授权`() {
        val off = McpPolicy()
        val msg = McpRules.toolBlocked("shell", "shell", true, mapOf("command" to "id", "as_root" to true), off)
        assertNotNull(msg)
        assertNull(McpRules.toolBlocked("shell", "shell", true, mapOf("command" to "id"), off))
        val on = off.copy(allowRootShell = true)
        assertNull(McpRules.toolBlocked("shell", "shell", true, mapOf("command" to "id", "as_root" to true), on))
    }

    @Test
    fun `路径规则不拦截 shell 但拦截文件工具`() {
        val p = McpPolicy(allowPaths = listOf("/sdcard"))
        assertNull(McpRules.toolBlocked("shell", "shell", true, mapOf("command" to "cat /data/local/tmp"), p))
        assertNotNull(McpRules.toolBlocked("read_file", "files", false, mapOf("path" to "/data/local/tmp"), p))
    }

    @Test
    fun `复制与对比工具的所有路径参数都会被检查`() {
        val p = McpPolicy(denyPaths = listOf("/data"))
        assertNotNull(
            McpRules.toolBlocked("copy_path", "write", true, mapOf("from" to "/sdcard/a", "to" to "/data/a"), p)
        )
        assertNotNull(
            McpRules.toolBlocked("text_diff", "files", false, mapOf("path_a" to "/sdcard/a", "path_b" to "/data/b"), p)
        )
        assertNotNull(
            McpRules.toolBlocked("archive_extract", "archive", true, mapOf("path" to "/sdcard/a.zip", "dest" to "/data/x"), p)
        )
    }

    @Test
    fun `规则解析去掉空行合并重复`() {
        assertEquals(listOf("/sdcard", "/data"), McpRules.parseLines("\n/sdcard\n  \n/data\n/sdcard\n"))
        assertEquals("/sdcard/a", McpRules.normalize("/sdcard//a/"))
        assertEquals("/", McpRules.normalize("/"))
    }
}
