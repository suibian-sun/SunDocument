package com.suibian.sunfile.data

/**
 * MCP 的访问策略。默认保持最保守的姿态：
 * 只监听 127.0.0.1、不开放 Root shell、所有工具可用但受路径规则约束。
 *
 * 这里只放纯逻辑（路径匹配、工具拦截），方便单元测试；真正的网络监听、
 * 持久化与开关在 [Mcp] 里。
 */
data class McpPolicy(
    /** 是否允许局域网设备连接（关闭时只绑 127.0.0.1） */
    val bindLan: Boolean = false,
    /** 只读模式：禁止写入类工具与 shell */
    val readOnly: Boolean = false,
    /** 是否允许 shell 工具使用 as_root=true（独立于 shell 分类开关） */
    val allowRootShell: Boolean = false,
    /** 允许访问的目录前缀；空列表表示不限制 */
    val allowPaths: List<String> = emptyList(),
    /** 禁止访问的目录前缀，优先级高于 allowPaths */
    val denyPaths: List<String> = emptyList(),
    /** 被禁用的工具分类 id，见 [McpRules.CATEGORIES] */
    val disabledCategories: Set<String> = emptySet()
) {
    fun categoryEnabled(id: String): Boolean = id !in disabledCategories
}

object McpRules {

    data class Category(val id: String, val label: String, val hint: String)

    val CATEGORIES = listOf(
        Category("files", "文件读取", "列目录、读文件、搜索、文件详情、哈希、对比、设备信息"),
        Category("write", "文件写入", "写文件、复制/移动"),
        Category("shell", "终端 shell", "执行 shell 命令（只读模式下强制禁用）"),
        Category("archive", "压缩包", "列出/读取/解压压缩包"),
        Category("apk", "APK 与资源", "清单、资源表、类列表、APK 重签名")
    )

    fun categoryLabel(id: String): String =
        CATEGORIES.firstOrNull { it.id == id }?.label ?: id

    /** 归一化路径：去空白、合并重复斜杠、去掉末尾斜杠（根目录保留 /） */
    fun normalize(raw: String): String {
        var p = raw.trim()
        if (p.isEmpty()) return ""
        while (p.contains("//")) p = p.replace("//", "/")
        if (p.length > 1) p = p.trimEnd('/')
        return p.ifEmpty { "/" }
    }

    /** 路径是否落在规则目录下（按目录边界匹配，/data 不会误匹配 /database） */
    fun matches(path: String, rule: String): Boolean {
        val p = normalize(path)
        val r = normalize(rule)
        if (p.isEmpty() || r.isEmpty()) return false
        if (r == "/") return p.startsWith("/")
        return p == r || p.startsWith("$r/")
    }

    fun pathBlocked(path: String, policy: McpPolicy): String? {
        val p = normalize(path)
        if (p.isEmpty()) return null
        policy.denyPaths.firstOrNull { it.isNotBlank() && matches(p, it) }?.let {
            return "路径 $p 命中禁止规则 ${normalize(it)}"
        }
        val allow = policy.allowPaths.filter { it.isNotBlank() }
        if (allow.isNotEmpty() && allow.none { matches(p, it) }) {
            return "路径 $p 不在允许访问的目录内"
        }
        return null
    }

    /** 取出工具参数里的路径，用于套用 allow/deny 规则 */
    fun pathArgs(tool: String, args: Map<*, *>): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        fun add(key: String, default: String? = null) {
            val v = (args[key] as? String)?.takeIf { it.isNotBlank() } ?: default
            if (v != null) out.add(key to v)
        }
        when (tool) {
            "list_dir" -> add("path", "/")
            "search" -> add("root", "/")
            "read_file", "write_file", "file_info", "archive_list", "archive_read",
            "read_package", "apk_manifest", "apk_resources",
            "apk_classes", "apk_sign", "file_hash" -> add("path")
            "archive_extract" -> {
                add("path")
                add("dest")
            }
            "copy_path" -> {
                add("from")
                add("to")
            }
            "text_diff" -> {
                add("path_a")
                add("path_b")
            }
        }
        return out
    }

    /**
     * 工具级检查。返回 null 表示放行，否则返回给调用方看的中文原因。
     */
    fun toolBlocked(
        tool: String,
        category: String,
        write: Boolean,
        args: Map<*, *>,
        policy: McpPolicy
    ): String? {
        if (!policy.categoryEnabled(category)) {
            return "工具分类「${categoryLabel(category)}」已在 MCP 设置中禁用"
        }
        if (policy.readOnly && (write || category == "shell")) {
            return "MCP 当前处于只读模式，禁止执行 $tool"
        }
        if (tool == "shell" && (args["as_root"] as? Boolean) == true && !policy.allowRootShell) {
            return "未授权 Root shell：请在 MCP 设置中单独开启「允许 Root shell」"
        }
        // shell 能执行任意命令，路径规则约束不了它；它由分类开关 / 只读 / root 三项控制。
        if (category != "shell") {
            for ((_, value) in pathArgs(tool, args)) {
                pathBlocked(value, policy)?.let { return it }
            }
        }
        return null
    }

    fun parseLines(raw: String): List<String> =
        raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
}
