package com.suibian.sunfile.data

import android.content.Context
import android.os.Build
import com.suibian.sunfile.util.Fmt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 本机 MCP 服务：只监听 127.0.0.1，外部设备连不上。
 *
 * 走 JSON-RPC 2.0 over HTTP，实现 initialize / tools/list / tools/call 三个方法，
 * 工具直接复用应用自己的文件层（有 Root 时自动走 shell，能读写 /data 等目录）。
 * 给 AI 客户端一个能真正操作手机文件的入口，而不是只能看的界面。
 */
object Mcp {

    data class Log(val time: Long, val method: String, val detail: String, val ok: Boolean, val ms: Long)

    data class Status(
        val running: Boolean = false,
        val port: Int = 8686,
        val token: String = "",
        val requests: Int = 0,
        val lastError: String? = null,
        val logs: List<Log> = emptyList(),
        val policy: McpPolicy = McpPolicy()
    )

    private const val PREFS = "sunfile_mcp"
    private const val MAX_BODY = 4 * 1024 * 1024
    private const val MAX_LOG = 60

    private val _state = MutableStateFlow(Status())
    val state: StateFlow<Status> = _state

    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val workers = Executors.newFixedThreadPool(3)
    private val counter = AtomicInteger(0)
    @Volatile private var stopped = true

    // ---------------- 生命周期 ----------------

    fun autoStart(context: Context) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val policy = loadPolicy(sp)
        val port = sp.getInt("port", 8686)
        val token = sp.getString("token", "") ?: ""
        if (!sp.getBoolean("enabled", false)) {
            // 即使服务没开，也要把上次保存的端口 / 令牌 / 策略读回来，
            // 否则重启应用后打开 MCP 页面看到的是一份空白策略，一改就把旧规则覆盖了
            _state.value = _state.value.copy(port = port, token = token, policy = policy)
            return
        }
        start(context, port, token, policy)
    }

    fun loadPolicy(sp: android.content.SharedPreferences): McpPolicy = McpPolicy(
        bindLan = sp.getBoolean("bind_lan", false),
        readOnly = sp.getBoolean("read_only", false),
        allowRootShell = sp.getBoolean("allow_root_shell", false),
        allowPaths = McpRules.parseLines(sp.getString("allow_paths", "") ?: ""),
        denyPaths = McpRules.parseLines(sp.getString("deny_paths", "") ?: ""),
        disabledCategories = sp.getStringSet("disabled_cats", emptySet())?.toSet() ?: emptySet()
    )

    private fun savePolicy(sp: android.content.SharedPreferences, p: McpPolicy) {
        sp.edit()
            .putBoolean("bind_lan", p.bindLan)
            .putBoolean("read_only", p.readOnly)
            .putBoolean("allow_root_shell", p.allowRootShell)
            .putString("allow_paths", p.allowPaths.joinToString("\n"))
            .putString("deny_paths", p.denyPaths.joinToString("\n"))
            .putStringSet("disabled_cats", p.disabledCategories)
            .apply()
    }

    fun currentPolicy(context: Context): McpPolicy =
        loadPolicy(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE))

    fun start(context: Context, port: Int, token: String, policy: McpPolicy? = null): Boolean {
        stop()
        val app = context.applicationContext
        val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pol = policy ?: loadPolicy(sp)
        if (pol.bindLan && token.isBlank()) {
            _state.value = _state.value.copy(
                running = false, port = port, token = token, policy = pol,
                lastError = "局域网访问必须设置访问令牌"
            )
            sp.edit().putBoolean("enabled", false).apply()
            return false
        }
        return runCatching {
            val socket = ServerSocket()
            socket.reuseAddress = true
            val host = if (pol.bindLan) "0.0.0.0" else "127.0.0.1"
            socket.bind(InetSocketAddress(InetAddress.getByName(host), port), 16)
            socket.soTimeout = 0
            server = socket
            stopped = false
            _state.value = _state.value.copy(
                running = true, port = port, token = token, lastError = null,
                logs = emptyList(), policy = pol
            )
            sp.edit()
                .putBoolean("enabled", true).putInt("port", port).putString("token", token).apply()
            savePolicy(sp, pol)
            acceptThread = Thread({ acceptLoop(app, socket) }, "mcp-accept").also {
                it.isDaemon = true
                it.start()
            }
            true
        }.getOrElse {
            _state.value = _state.value.copy(running = false, lastError = it.message ?: "启动失败")
            false
        }
    }

    fun stop() {
        stopped = true
        runCatching { server?.close() }
        server = null
        acceptThread = null
        _state.value = _state.value.copy(running = false)
    }

    fun setEnabled(context: Context, enabled: Boolean, port: Int, token: String) {
        if (enabled) start(context, port, token) else {
            stop()
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("enabled", false).apply()
        }
    }

    /** 更新访问令牌；停止状态下也落盘，运行中则立即用新令牌重启 */
    fun setToken(context: Context, token: String) {
        val app = context.applicationContext
        val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit().putString("token", token).apply()
        val old = _state.value
        if (old.running) {
            start(app, old.port, token)
        } else {
            _state.value = old.copy(token = token)
        }
    }

    /** 更新访问策略并立即生效（运行中会用新策略重启监听） */
    fun setPolicy(context: Context, policy: McpPolicy) {
        val app = context.applicationContext
        val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        savePolicy(sp, policy)
        val old = _state.value
        if (old.running) {
            val token = old.token.ifBlank { sp.getString("token", "") ?: "" }
            val port = old.port.takeIf { it in 1024..65535 } ?: sp.getInt("port", 8686)
            start(app, port, token, policy)
        } else {
            _state.value = old.copy(policy = policy)
        }
    }

    fun newToken(): String {
        val chars = "abcdefghijkmnpqrstuvwxyz23456789"
        return (1..18).map { chars.random() }.joinToString("")
    }

    // ---------------- HTTP 层 ----------------

    private fun acceptLoop(context: Context, socket: ServerSocket) {
        while (!stopped) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            workers.execute { runCatching { handle(context, client) } }
        }
    }

    private fun handle(context: Context, client: Socket) {
        client.use { c ->
            c.soTimeout = 10_000
            val input = BufferedInputStream(c.getInputStream())
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty().split(" ")
            if (requestLine.size < 2) return
            val method = requestLine[0]
            val target = requestLine[1]
            var length = 0
            var auth = ""
            lines.drop(1).forEach { line ->
                val i = line.indexOf(':')
                if (i > 0) {
                    val k = line.substring(0, i).trim().lowercase(Locale.US)
                    val v = line.substring(i + 1).trim()
                    if (k == "content-length") length = v.toIntOrNull() ?: 0
                    if (k == "authorization") auth = v
                }
            }
            if (length > MAX_BODY) {
                respond(c, 413, "application/json", errorJson(null, -32600, "请求体过大"))
                return
            }
            val body = if (length > 0) readBody(input, length) else ByteArray(0)

            if (method == "OPTIONS") {
                respond(c, 204, "text/plain; charset=utf-8", "")
                return
            }
            // 鉴权放在最前面：即使只是 GET 探测接口，也不该在局域网里被随意读取
            val token = _state.value.token
            if (token.isNotEmpty()) {
                val given = auth.removePrefix("Bearer ").trim()
                if (given != token) {
                    log("HTTP", "鉴权失败", false, 0)
                    respond(c, 401, "application/json", errorJson(null, -32001, "token 无效"))
                    return
                }
            }
            if (method == "GET") {
                val pol = _state.value.policy
                val info = "SunDocument MCP\n" +
                    "endpoint: http://${if (pol.bindLan) "0.0.0.0" else "127.0.0.1"}:${_state.value.port}/mcp\n" +
                    "auth: Bearer <token>\n" +
                    "bind: ${if (pol.bindLan) "lan" else "localhost"}\n" +
                    "read_only: ${pol.readOnly}\n" +
                    "tools: ${TOOLS.count { pol.categoryEnabled(it.category) }}\n"
                respond(c, 200, "text/plain; charset=utf-8", info)
                return
            }
            if (method != "POST") {
                respond(c, 405, "text/plain; charset=utf-8", "只接受 POST /mcp")
                return
            }
            if (target.trimEnd('/').let { it != "/mcp" && it != "" }) {
                respond(c, 404, "text/plain; charset=utf-8", "未知路径 $target")
                return
            }

            val started = System.currentTimeMillis()
            val text = String(body, Charsets.UTF_8)
            val req = runCatching { LenientJson(text).parse() as? Map<*, *> }.getOrNull()
            if (req == null) {
                respond(c, 200, "application/json", errorJson(null, -32700, "JSON 解析失败"))
                return
            }
            val id = req["id"]
            val name = req["method"] as? String ?: ""
            if (id == null) {
                log(name, "通知", true, System.currentTimeMillis() - started)
                respond(c, 202, "text/plain; charset=utf-8", "")
                return
            }
            val result = runCatching { dispatch(context, name, req["params"] as? Map<*, *> ?: emptyMap<Any, Any>()) }
            val elapsed = System.currentTimeMillis() - started
            result.onSuccess { payload ->
                log(name, detailOf(name, req["params"] as? Map<*, *>), true, elapsed)
                respond(c, 200, "application/json", """{"jsonrpc":"2.0","id":${json(id)},"result":$payload}""")
            }.onFailure {
                log(name, it.message ?: "失败", false, elapsed)
                respond(
                    c, 200, "application/json",
                    """{"jsonrpc":"2.0","id":${json(id)},"error":{"code":-32603,"message":${json(it.message ?: "内部错误")}}}"""
                )
            }
        }
    }

    private fun readHead(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        var last4 = 0
        while (out.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else String(out.toByteArray(), Charsets.UTF_8)
            out.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun readBody(input: BufferedInputStream, length: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(length, MAX_BODY))
        val buf = ByteArray(8192)
        var left = length
        while (left > 0) {
            val read = input.read(buf, 0, minOf(buf.size, left))
            if (read < 0) break
            out.write(buf, 0, read)
            left -= read
        }
        return out.toByteArray()
    }

    private fun respond(c: Socket, code: Int, type: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $code ${reason(code)}\r\n" +
            "Content-Type: $type\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Access-Control-Allow-Headers: Authorization, Content-Type, Mcp-Protocol-Version\r\n" +
            "Access-Control-Allow-Methods: POST, GET, OPTIONS\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        runCatching {
            c.getOutputStream().apply {
                write(header.toByteArray(Charsets.UTF_8))
                write(bytes)
                flush()
            }
        }
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"
        202 -> "Accepted"
        204 -> "No Content"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        else -> "OK"
    }

    // ---------------- JSON-RPC ----------------

    private fun dispatch(context: Context, method: String, params: Map<*, *>): String = when (method) {
        "initialize" -> {
            val v = params["protocolVersion"] as? String ?: "2024-11-05"
            """{"protocolVersion":${json(v)},"capabilities":{"tools":{"listChanged":false}},"serverInfo":{"name":"SunDocument","version":"${com.suibian.sunfile.BuildConfig.VERSION_NAME}"}}"""
        }
        "ping" -> "{}"
        "tools/list" -> {
            val pol = _state.value.policy
            """{"tools":[${TOOLS.filter { pol.categoryEnabled(it.category) }.joinToString(",") { it.schema }}]}"""
        }
        "tools/call" -> {
            val name = params["name"] as? String ?: ""
            val args = params["arguments"] as? Map<*, *> ?: emptyMap<Any, Any>()
            val tool = TOOLS.firstOrNull { it.name == name } ?: error("未知工具 $name")
            McpRules.toolBlocked(tool.name, tool.category, tool.write, args, _state.value.policy)?.let {
                throw SecurityException("已拒绝：$it")
            }
            val output = runCatching { tool.run(context, args) }
            output.fold(
                onSuccess = { """{"content":[{"type":"text","text":${json(it)}}],"isError":false}""" },
                onFailure = { """{"content":[{"type":"text","text":${json(it.message ?: "执行失败")}}],"isError":true}""" }
            )
        }
        "resources/list", "prompts/list" -> """{"${method.substringBefore('/')}":[]}"""
        else -> throw IllegalArgumentException("未实现的方法 $method")
    }

    private fun errorJson(id: Any?, code: Int, message: String): String =
        """{"jsonrpc":"2.0","id":${json(id)},"error":{"code":$code,"message":${json(message)}}}"""

    private fun detailOf(method: String, params: Map<*, *>?): String {
        if (params == null) return ""
        if (method == "tools/call") {
            val name = params["name"] as? String ?: ""
            val args = params["arguments"] as? Map<*, *> ?: return name
            val arg = args["path"] ?: args["root"] ?: args["command"]
            return if (arg != null) "$name  ${arg}" else name
        }
        return ""
    }

    private fun log(method: String, detail: String, ok: Boolean, ms: Long) {
        counter.incrementAndGet()
        val entry = Log(System.currentTimeMillis(), method, detail, ok, ms)
        val old = _state.value
        _state.value = old.copy(
            requests = old.requests + 1,
            logs = (listOf(entry) + old.logs).take(MAX_LOG)
        )
    }

    // ---------------- 工具 ----------------

    private class Tool(
        val name: String,
        val category: String,
        val write: Boolean = false,
        val description: String,
        val props: String,
        val required: List<String> = emptyList(),
        val run: (Context, Map<*, *>) -> String
    ) {
        val schema: String
            get() = """{"name":${json(name)},"description":${json(description)},"inputSchema":{"type":"object","properties":$props,"required":[${required.joinToString(",") { json(it) }}]}}"""
    }

    private fun readCapped(input: java.io.InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(max, 1 shl 20))
        val buf = ByteArray(8192)
        var total = 0
        while (total < max) {
            val n = input.read(buf, 0, minOf(buf.size, max - total))
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun textOrBase64(bytes: ByteArray): String {
        if (bytes.isEmpty()) return "(空)"
        val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
        val binary = text.any { it.code < 9 } || text.count { it == '\uFFFD' } > 4
        return if (binary) "base64:\n" + Base64.getEncoder().encodeToString(bytes) else text
    }

    private val TOOLS = listOf(
        Tool(
            "device_info", "files",
            description = "设备与应用信息：型号、系统版本、存储占用、当前工作目录",
            props = "{}"
        ) { ctx, _ ->
            val stat = File("/").let { android.os.StatFs(it.path) }
            buildString {
                appendLine("model: ${Build.MANUFACTURER} ${Build.MODEL}")
                appendLine("android: ${Build.VERSION.RELEASE} (sdk ${Build.VERSION.SDK_INT})")
                appendLine("abi: ${Build.SUPPORTED_ABIS.joinToString()}")
                appendLine("root: ${if (Shell.rootAvailable) "可用" else "不可用"}")
                appendLine("storage: ${Fmt.size(stat.blockCountLong * stat.blockSizeLong)} 总 / ${Fmt.size(stat.availableBlocksLong * stat.blockSizeLong)} 可用")
                append("app_dir: ${ctx.filesDir.parentFile?.absolutePath}")
            }
        },
        Tool(
            "list_dir", "files",
            description = "列出目录内容。未授权目录会自动尝试用 Root shell 读取",
            props = """{"path":{"type":"string","description":"绝对路径，默认 /"}}"""
        ) { _, args ->
            val path = str(args, "path") ?: "/"
            val dir = File(path)
            val items = dir.listFiles()?.toList()
            if (items != null) {
                val sorted = items.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
                sorted.take(500).joinToString("\n") { f ->
                    val kind = if (f.isDirectory) "d" else "-"
                    "%s %10d %s %s".format(Locale.US, kind, if (f.isDirectory) 0L else f.length(), time(f.lastModified()), f.name)
                }.ifEmpty { "(空目录)" }
            } else {
                val out = Shell.sh("ls -la ${Shell.q(path)} 2>&1")
                val text = (out.out + out.err).trim()
                if (!out.ok) error("无法读取 $path：${text.ifEmpty { "权限不足" }}")
                text.ifEmpty { "(空目录)" }
            }
        },
        Tool(
            "read_file", "files",
            description = "读取文本文件；二进制文件返回 base64",
            props = """{"path":{"type":"string"},"max_bytes":{"type":"integer","description":"默认 262144"}}""",
            required = listOf("path")
        ) { _, args ->
            val path = str(args, "path") ?: error("缺少 path")
            val max = (num(args, "max_bytes") ?: 262_144).coerceIn(1, 4 * 1024 * 1024)
            val file = File(path)
            if (!file.exists()) error("文件不存在：$path")
            val bytes = if (file.canRead()) {
                file.inputStream().use { input -> readCapped(input, max) }
            } else {
                Shell.readAll(path, max.toLong())
            }
            if (bytes.isEmpty()) return@Tool "(空文件)"
            val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
            val binary = text.any { it.code < 9 } || text.count { it == '\uFFFD' } > 4
            if (binary) "base64:\n" + Base64.getEncoder().encodeToString(bytes)
            else if (file.length() > max) text + "\n…（已截断，共 ${Fmt.size(file.length())}）"
            else text
        },
        Tool(
            "write_file", "write", write = true,
            description = "写入文本文件（覆盖）。content 以 base64: 开头时按 base64 解码",
            props = """{"path":{"type":"string"},"content":{"type":"string"}}""",
            required = listOf("path", "content")
        ) { _, args ->
            val path = str(args, "path") ?: error("缺少 path")
            val content = str(args, "content") ?: ""
            val file = File(path)
            val bytes = decodeContent(content)
            SpaceGuard.require(file.parentFile ?: File("/"), bytes.size.toLong(), "写入")
            val ok = if (file.parentFile?.canWrite() != false) {
                runCatching { file.writeBytes(bytes); true }.getOrDefault(false)
            } else false
            if (!ok) {
                val temp = File.createTempFile("mcp", ".bin")
                temp.writeBytes(bytes)
                val moved = Shell.sh("mkdir -p ${Shell.q(file.parent.orEmpty())} && cp ${Shell.q(temp.absolutePath)} ${Shell.q(path)} && chmod 644 ${Shell.q(path)}")
                temp.delete()
                if (!moved.ok) error("写入失败：${(moved.out + moved.err).trim()}")
            }
            "已写入 $path · ${Fmt.size(file.length().takeIf { it > 0 } ?: content.length.toLong())}"
        },
        Tool(
            "file_info", "files",
            description = "文件详情：大小、时间、权限、是否可读",
            props = """{"path":{"type":"string"}}""",
            required = listOf("path")
        ) { _, args ->
            val path = str(args, "path") ?: error("缺少 path")
            val f = File(path)
            val mode = Shell.modeOf(path)
            buildString {
                appendLine("path: ${f.absolutePath}")
                appendLine("exists: ${f.exists()}")
                appendLine("type: ${if (f.isDirectory) "目录" else "文件"}")
                if (f.exists()) {
                    appendLine("size: ${Fmt.size(if (f.isDirectory) FileRepo.dirSize(f) else f.length())}")
                    appendLine("mtime: ${time(f.lastModified())}")
                }
                appendLine("readable: ${f.canRead()}  writable: ${f.canWrite()}")
                if (mode != null) append("mode: $mode")
            }
        },
        Tool(
            "search", "files",
            description = "按名称递归搜索，可选内容包含",
            props = """{"root":{"type":"string"},"query":{"type":"string"},"contains":{"type":"string"},"limit":{"type":"integer","description":"默认 100"}}""",
            required = listOf("root", "query")
        ) { _, args ->
            val root = File(str(args, "root") ?: "/")
            val q = (str(args, "query") ?: "").lowercase()
            val contains = str(args, "contains")
            val limit = (num(args, "limit") ?: 100).coerceIn(1, 500)
            if (!root.exists()) error("路径不存在")
            val hits = ArrayList<String>()
            val stack = ArrayDeque<File>().apply { add(root) }
            var scanned = 0
            while (stack.isNotEmpty() && hits.size < limit && scanned < 200_000) {
                val dir = stack.removeLast()
                val list = dir.listFiles() ?: continue
                for (f in list) {
                    scanned++
                    if (f.name.lowercase().contains(q)) hits.add(f.absolutePath)
                    if (f.isDirectory && !f.name.startsWith(".")) stack.add(f)
                    if (contains != null && f.isFile && f.length() < 2 * 1024 * 1024) {
                        val text = runCatching { f.readText() }.getOrDefault("")
                        if (text.contains(contains, true)) hits.add(f.absolutePath + "  (内容命中)")
                    }
                    if (hits.size >= limit) break
                }
            }
            if (hits.isEmpty()) "没有匹配项（扫描 $scanned 项）" else hits.distinct().joinToString("\n") + "\n\n共 ${hits.distinct().size} 项"
        },
        Tool(
            "file_hash", "files",
            description = "计算文件的 SHA-256 与大小",
            props = """{"path":{"type":"string"}}""",
            required = listOf("path")
        ) { _, args ->
            val path = str(args, "path") ?: error("缺少 path")
            val f = File(path)
            if (!f.isFile) error("文件不存在：$path")
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            val hex = md.digest().joinToString("") { "%02x".format(it) }
            "sha256: $hex\nsize: ${f.length()} (${Fmt.size(f.length())})"
        },
        Tool(
            "text_diff", "files",
            description = "对比两个文本文件，输出逐行差异（最多展示 300 行）",
            props = """{"path_a":{"type":"string"},"path_b":{"type":"string"}}""",
            required = listOf("path_a", "path_b")
        ) { _, args ->
            val a = File(str(args, "path_a") ?: error("缺少 path_a"))
            val b = File(str(args, "path_b") ?: error("缺少 path_b"))
            if (!a.isFile || !b.isFile) error("文件不存在")
            val rows = Diff.lines(FileRepo.readText(a), FileRepo.readText(b))
            val (add, del, same) = Diff.stats(rows)
            buildString {
                appendLine("+$add -$del =$same")
                rows.take(300).forEach { r ->
                    val sign = when (r.op) {
                        Diff.Op.ADD -> "+"
                        Diff.Op.DEL -> "-"
                        Diff.Op.SAME -> " "
                    }
                    appendLine("$sign ${r.text}")
                }
                if (rows.size > 300) append("… 已截断，共 ${rows.size} 行差异（含相同行）")
            }
        },
        Tool(
            "archive_list", "archive",
            description = "列出压缩包内容（zip / 7z / rar / tar 族）",
            props = """{"path":{"type":"string"}}""",
            required = listOf("path")
        ) { _, args ->
            val path = str(args, "path") ?: error("缺少 path")
            val items = FileRepo.archiveEntries(File(path))
            items.take(500).joinToString("\n") { "${if (it.isDir) "d" else "-"} ${"%10d".format(Locale.US, it.size)}  ${it.name}" }
        },
        Tool(
            "archive_read", "archive",
            description = "读取压缩包内单个条目；文本直接返回，二进制返回 base64",
            props = """{"path":{"type":"string"},"entry":{"type":"string"},"password":{"type":"string"},"max_bytes":{"type":"integer","description":"默认 262144"}}""",
            required = listOf("path", "entry")
        ) { _, args ->
            val path = str(args, "path") ?: error("缺少 path")
            val entry = str(args, "entry") ?: error("缺少 entry")
            val max = (num(args, "max_bytes") ?: 262_144).coerceIn(1, 4 * 1024 * 1024)
            textOrBase64(Archives.readEntry(File(path), entry, max.toLong(), str(args, "password")))
        },
        Tool(
            "archive_extract", "archive", write = true,
            description = "解压压缩包（条目留空则全部解压）到指定目录",
            props = """{"path":{"type":"string"},"dest":{"type":"string"},"entry":{"type":"string"},"password":{"type":"string"}}""",
            required = listOf("path", "dest")
        ) { _, args ->
            val path = str(args, "path") ?: error("缺少 path")
            val dest = File(str(args, "dest") ?: error("缺少 dest")).apply { mkdirs() }
            val entry = str(args, "entry")
            val pw = str(args, "password")
            if (entry != null) {
                val out = Archives.extractEntry(File(path), entry, dest, pw)
                "已解压到 ${out.absolutePath}"
            } else {
                val n = Archives.extractAll(File(path), dest, pw)
                "已解压 $n 个条目到 ${dest.absolutePath}"
            }
        },
        Tool(
            "shell", "shell", write = true,
            description = "执行 shell 命令（应用 uid；as_root 需要单独授权）",
            props = """{"command":{"type":"string"},"as_root":{"type":"boolean"}}""",
            required = listOf("command")
        ) { _, args ->
            val cmd = str(args, "command") ?: error("缺少 command")
            val root = (args["as_root"] as? Boolean) == true
            val result = Shell.runScript(cmd, asRoot = root && Shell.rootAvailable, timeoutMs = 30_000)
            buildString {
                val text = (result.out + result.err).trim()
                if (text.isNotEmpty()) appendLine(text)
                append("exit ${result.code}")
            }
        },
        Tool(
            "copy_path", "write", write = true,
            description = "复制文件或目录",
            props = """{"from":{"type":"string"},"to":{"type":"string"},"move":{"type":"boolean"}}""",
            required = listOf("from", "to")
        ) { _, args ->
            val from = str(args, "from") ?: error("缺少 from")
            val to = str(args, "to") ?: error("缺少 to")
            val move = (args["move"] as? Boolean) == true
            if (!File(from).exists() && !Shell.sh("test -e ${Shell.q(from)}").ok) error("源不存在：$from")
            val ok = if (move) Shell.move(from, to) else Shell.copy(from, to)
            if (!ok) error("操作失败，检查权限") else "完成 → $to"
        },
        Tool(
            "read_package", "apk",
            description = "读取 APK 基本信息：包名、版本、SDK、权限数、组件数",
            props = """{"path":{"type":"string"}}""",
            required = listOf("path")
        ) { ctx, args ->
            val path = str(args, "path") ?: error("缺少 path")
            val info = ctx.packageManager.getPackageArchiveInfo(path, 0) ?: error("不是可解析的 APK")
            val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            buildString {
                appendLine("package: ${info.packageName}")
                appendLine("version: ${info.versionName} ($code)")
                appendLine("sdk: ${info.applicationInfo?.minSdkVersion} → ${info.applicationInfo?.targetSdkVersion}")
                appendLine("permissions: ${info.requestedPermissions?.size ?: 0}")
                append("activities: ${info.activities?.size ?: 0}  services: ${info.services?.size ?: 0}")
            }
        },
        Tool(
            "apk_manifest", "apk",
            description = "反编译 APK 的 AndroidManifest.xml 为可读 XML 文本",
            props = """{"path":{"type":"string"}}""",
            required = listOf("path")
        ) { _, args ->
            val path = str(args, "path") ?: error("缺少 path")
            val xml = ZipFile(File(path)).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml") ?: error("APK 内缺少 AndroidManifest.xml")
                val bytes = zip.getInputStream(entry).use { readCapped(it, 8 * 1024 * 1024) }
                Axml.decode(bytes)
            }
            if (xml.length > 200_000) xml.take(200_000) + "\n…（已截断）" else xml
        },
        Tool(
            "apk_resources", "apk",
            description = "读取 APK 的 resources.arsc 资源表，可按类型/名称/值关键字过滤",
            props = """{"path":{"type":"string"},"query":{"type":"string"},"limit":{"type":"integer","description":"默认 200"}}""",
            required = listOf("path")
        ) { _, args ->
            val path = str(args, "path") ?: error("缺少 path")
            val limit = (num(args, "limit") ?: 200).coerceIn(1, 1000)
            val bytes = ZipFile(File(path)).use { zip ->
                val entry = zip.getEntry("resources.arsc") ?: error("APK 内缺少 resources.arsc")
                zip.getInputStream(entry).use { readCapped(it, 64 * 1024 * 1024) }
            }
            val table = Arsc.parse(bytes)
            if (table.error != null) error("资源表解析失败：${table.error}")
            val q = (str(args, "query") ?: "").trim()
            val hits = if (q.isEmpty()) table.entries else table.entries.filter {
                it.kind.contains(q, true) || it.name.contains(q, true) || it.text.contains(q, true)
            }
            buildString {
                appendLine("packages: ${table.packages.joinToString()}")
                appendLine("entries: ${table.entries.size}  matched: ${hits.size}")
                hits.take(limit).forEach { e ->
                    val cfg = if (e.config.isNotEmpty()) " [${e.config}]" else ""
                    appendLine("0x%08x %s/%s%s = %s".format(Locale.US, e.resId, e.kind, e.name, cfg, e.text))
                }
                if (hits.size > limit) append("… 还有 ${hits.size - limit} 条，可用 query 缩小范围")
            }
        },
        Tool(
            "apk_classes", "apk",
            description = "列出或搜索 APK 内的类/方法/字段（按 dex 索引，不生成 smali）",
            props = """{"path":{"type":"string"},"query":{"type":"string"},"limit":{"type":"integer","description":"默认 200"}}""",
            required = listOf("path")
        ) { _, args ->
            val path = str(args, "path") ?: error("缺少 path")
            val q = str(args, "query")?.lowercase()
            val limit = (num(args, "limit") ?: 200).coerceIn(1, 1000)
            ZipFile(File(path)).use { zip ->
                val dexNames = ArrayList<String>()
                val en = zip.entries()
                while (en.hasMoreElements()) {
                    val n = en.nextElement().name
                    if (Regex("^classes\\d*\\.dex$").matches(n)) dexNames.add(n)
                }
                dexNames.sort()
                if (dexNames.isEmpty()) error("APK 内没有 dex 文件")
                val out = ArrayList<String>()
                var classes = 0
                var methods = 0
                for (name in dexNames) {
                    val entry = zip.getEntry(name) ?: continue
                    val bytes = zip.getInputStream(entry).use { readCapped(it, 64 * 1024 * 1024) }
                    val dex = runCatching { DexIndex.read(bytes) }
                        .getOrElse { error("解析 $name 失败：${it.message}") }
                    classes += dex.classes.size
                    for (c in dex.classes) {
                        methods += c.methods.size
                        if (q == null) {
                            out.add(c.name)
                        } else if (c.name.lowercase().contains(q)) {
                            out.add(c.name)
                        } else {
                            val m = c.methods.filter {
                                it.name.contains(q, true) || it.descriptor.contains(q, true)
                            }
                            if (m.isNotEmpty()) {
                                out.add("${c.name}: " + m.take(5).joinToString(", ") { "${it.name}${it.descriptor}" })
                            } else {
                                val f = c.fields.filter { it.name.contains(q, true) }
                                if (f.isNotEmpty()) out.add("${c.name}: " + f.take(5).joinToString(", ") { it.name })
                            }
                        }
                        if (out.size > limit + 200) break
                    }
                    if (out.size > limit + 200) break
                }
                buildString {
                    appendLine("classes: $classes  methods: $methods  dex: ${dexNames.size}")
                    out.take(limit).forEach { appendLine(it) }
                    if (out.size > limit) append("… 已截断，共命中 ${out.size} 条")
                }
            }
        },
        Tool(
            "apk_sign", "apk", write = true,
            description = "用应用内置密钥重签名 APK，输出到同目录的 xxx-signed.apk",
            props = """{"path":{"type":"string"}}""",
            required = listOf("path")
        ) { ctx, args ->
            val path = str(args, "path") ?: error("缺少 path")
            val f = File(path)
            if (!f.isFile) error("APK 不存在：$path")
            SpaceGuard.require(f.parentFile ?: File("/"), f.length() + 1024 * 1024, "重签名")
            val r = ApkSign.signToSibling(ctx, f)
            if (!r.ok) error("重签名失败：${r.message}")
            "已重签名 → ${r.output?.absolutePath ?: "?"}"
        }
    )

    /** 给测试用的工具清单（名称 + schema） */
    internal fun toolSchemas(): List<Pair<String, String>> = TOOLS.map { it.name to it.schema }

    // ---------------- 小工具 ----------------

    private fun str(args: Map<*, *>, key: String): String? = (args[key] as? String)?.takeIf { it.isNotBlank() }

    private fun num(args: Map<*, *>, key: String): Int? = when (val v = args[key]) {
        is Number -> v.toInt()
        is String -> v.toIntOrNull()
        else -> null
    }

    private fun decodeContent(content: String): ByteArray =
        if (content.startsWith("base64:")) runCatching {
            Base64.getDecoder().decode(content.removePrefix("base64:").trim())
        }.getOrDefault(ByteArray(0)) else content.toByteArray(Charsets.UTF_8)

    private fun time(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ms))

    internal fun json(v: Any?): String = when (v) {
        null -> "null"
        is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
        is Boolean, is Number -> v.toString()
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") { "${json(it.key)}:${json(it.value)}" }
        is List<*> -> v.joinToString(",", "[", "]") { json(it) }
        else -> json(v.toString())
    }
}
