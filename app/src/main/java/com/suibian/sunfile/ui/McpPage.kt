package com.suibian.sunfile.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suibian.sunfile.data.Mcp
import com.suibian.sunfile.data.McpPolicy
import com.suibian.sunfile.data.McpRules
import com.suibian.sunfile.ui.theme.Mt
import com.suibian.sunfile.ui.theme.topBarBackground
import com.suibian.sunfile.ui.theme.SunColors
import com.suibian.sunfile.ui.theme.pageBackground
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * MCP 服务页：开关、端口、令牌、访问策略与审计记录。
 *
 * 默认只绑 127.0.0.1；局域网访问需要显式打开且强制要求 Bearer 令牌。
 * 路径白名单 / 禁止规则、工具分类开关、只读模式与 Root shell 授权都在这里控制，
 * 策略变更立即生效（运行中会重启监听）。
 */
@Composable
fun McpPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val status by Mcp.state.collectAsStateWithLifecycle()
    var port by remember { mutableStateOf(status.port.toString()) }
    var token by remember { mutableStateOf(status.token) }
    var copied by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    var policy by remember { mutableStateOf(status.policy) }
    LaunchedEffect(status.policy) { policy = status.policy }
    var allowText by remember { mutableStateOf(status.policy.allowPaths.joinToString("\n")) }
    var denyText by remember { mutableStateOf(status.policy.denyPaths.joinToString("\n")) }

    fun copy(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        copied = label
    }

    fun applyPolicy(next: McpPolicy) {
        policy = next
        scope.launch(Dispatchers.IO) { Mcp.setPolicy(context, next) }
    }

    val localEndpoint = "http://127.0.0.1:${status.port}/mcp"
    val lanUrls = remember(status.policy.bindLan, status.port) {
        if (status.policy.bindLan) lanAddresses(status.port) else emptyList()
    }
    val endpoint = if (status.policy.bindLan && lanUrls.isNotEmpty()) lanUrls.first() else localEndpoint
    val config = """
        {
          "mcpServers": {
            "sundocument": {
              "url": "$endpoint",
              "headers": { "Authorization": "Bearer ${status.token}" }
            }
          }
        }
    """.trimIndent()

    Column(Modifier.fillMaxSize().pageBackground().navigationBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().topBarBackground().statusBarsPadding().height(Mt.BarHeight).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(46.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = SunColors.OnTopBar, modifier = Modifier.size(21.dp))
            }
            Text("MCP 服务", color = SunColors.OnTopBar, fontSize = 16.5.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Switch(
                checked = status.running,
                onCheckedChange = { on ->
                    val p = port.toIntOrNull()?.takeIf { it in 1024..65535 } ?: 8686
                    val t = token.ifBlank { Mcp.newToken() }
                    token = t
                    scope.launch(Dispatchers.IO) {
                        Mcp.setToken(context, t)
                        Mcp.setEnabled(context, on, p, t)
                    }
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = SunColors.Accent,
                    uncheckedThumbColor = SunColors.TextTertiary,
                    uncheckedTrackColor = SunColors.Surface3,
                    uncheckedBorderColor = Color.Transparent
                ),
                modifier = Modifier.padding(end = 10.dp)
            )
        }

        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp)) {
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                when {
                                    status.running -> if (status.policy.bindLan) "运行中 · 局域网可访问" else "运行中 · 仅本机"
                                    status.lastError != null -> "启动失败：${status.lastError}"
                                    else -> "已停止"
                                },
                                color = when {
                                    status.running -> SunColors.Success
                                    status.lastError != null -> SunColors.Danger
                                    else -> SunColors.TextSecondary
                                },
                                fontSize = 13.sp
                            )
                            Text(localEndpoint, color = SunColors.TextTertiary, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        }
                        Text(
                            "复制地址",
                            color = SunColors.Accent,
                            fontSize = 11.5.sp,
                            modifier = Modifier.clickable { copy("endpoint", endpoint) }.padding(8.dp)
                        )
                    }
                    if (lanUrls.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        lanUrls.forEach { url ->
                            Text(url, color = SunColors.TextSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }

            item { McpSection("端口") }
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicTextField(
                        value = port,
                        onValueChange = { input -> port = input.filter { it.isDigit() }.take(5) },
                        singleLine = true,
                        textStyle = TextStyle(color = SunColors.TextPrimary, fontSize = 13.sp, fontFamily = FontFamily.Monospace),
                        cursorBrush = SolidColor(SunColors.Accent),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f).height(40.dp)
                            .background(SunColors.Surface2, RoundedCornerShape(9.dp))
                            .padding(horizontal = 12.dp, vertical = 11.dp)
                    )
                    Text(
                        "应用",
                        color = if (status.running) SunColors.Accent else SunColors.TextTertiary,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .padding(start = 10.dp)
                            .clickable(enabled = status.running) {
                                val p = port.toIntOrNull() ?: return@clickable
                                if (p in 1024..65535) {
                                    scope.launch(Dispatchers.IO) { Mcp.start(context, p, token) }
                                }
                            }
                            .padding(6.dp)
                    )
                }
            }

            item { McpSection("令牌") }
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        token.ifEmpty { "—" },
                        color = SunColors.TextSecondary,
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        "换一个",
                        color = SunColors.Accent,
                        fontSize = 11.5.sp,
                        modifier = Modifier.clickable {
                            val t = Mcp.newToken()
                            token = t
                            scope.launch(Dispatchers.IO) { Mcp.setToken(context, t) }
                        }.padding(8.dp)
                    )
                }
            }

            item { McpSection("访问控制") }
            item {
                McpToggle(
                    title = "局域网访问",
                    hint = "关闭时只监听 127.0.0.1；开启后同一 Wi-Fi 下可用手机 IP 连接（强制要求令牌）",
                    checked = policy.bindLan,
                    onChange = { on ->
                        if (on && token.isBlank()) {
                            val t = Mcp.newToken()
                            token = t
                            scope.launch(Dispatchers.IO) {
                                Mcp.setToken(context, t)
                                Mcp.setPolicy(context, policy.copy(bindLan = true))
                            }
                        } else {
                            applyPolicy(policy.copy(bindLan = on))
                        }
                    }
                )
                McpToggle(
                    title = "只读模式",
                    hint = "禁止写入类工具、解压与 shell，只允许读取和分析",
                    checked = policy.readOnly,
                    onChange = { applyPolicy(policy.copy(readOnly = it)) }
                )
                McpToggle(
                    title = "允许 Root shell",
                    hint = "仅对 shell 的 as_root 生效；关闭时请求 root 会被直接拒绝",
                    checked = policy.allowRootShell,
                    onChange = { applyPolicy(policy.copy(allowRootShell = it)) }
                )
            }

            item { McpSection("工具分类") }
            itemsIndexed(McpRules.CATEGORIES) { _, cat ->
                McpToggle(
                    title = cat.label,
                    hint = cat.hint,
                    checked = policy.categoryEnabled(cat.id),
                    onChange = { on ->
                        val disabled = if (on) policy.disabledCategories - cat.id
                        else policy.disabledCategories + cat.id
                        applyPolicy(policy.copy(disabledCategories = disabled))
                    }
                )
            }

            item { McpSection("路径规则（文件类工具生效，shell 除外）") }
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)) {
                    Text("允许访问的目录（每行一个绝对路径，留空表示不限制）", color = SunColors.TextTertiary, fontSize = 10.sp)
                    Spacer(Modifier.height(5.dp))
                    RuleField(allowText, { allowText = it }, "/sdcard/SunDocument\n/storage/emulated/0/Download")
                    Spacer(Modifier.height(10.dp))
                    Text("禁止访问的目录（优先级高于允许列表）", color = SunColors.TextTertiary, fontSize = 10.sp)
                    Spacer(Modifier.height(5.dp))
                    RuleField(denyText, { denyText = it }, "/data/data/com.bank\n/sdcard/Android/data")
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "保存路径规则",
                        color = SunColors.Accent,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .clickable {
                                val next = policy.copy(
                                    allowPaths = McpRules.parseLines(allowText),
                                    denyPaths = McpRules.parseLines(denyText)
                                )
                                applyPolicy(next)
                                copy("路径规则", "saved")
                            }
                            .padding(vertical = 8.dp)
                    )
                }
            }

            item { McpSection("客户端配置") }
            item {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp)
                        .background(SunColors.Surface2, RoundedCornerShape(10.dp))
                        .padding(12.dp)
                ) {
                    Text(
                        config,
                        color = SunColors.TextSecondary,
                        fontSize = 10.sp,
                        lineHeight = 15.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        "复制配置",
                        color = SunColors.Accent,
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(top = 10.dp).clickable { copy("config", config) }
                    )
                }
            }

            item { McpSection("请求记录") }
            if (status.logs.isEmpty()) {
                item {
                    Text("还没有请求", color = SunColors.TextTertiary, fontSize = 11.5.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
                }
            }
            itemsIndexed(status.logs) { _, log ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 7.dp), verticalAlignment = Alignment.Top) {
                    Text(
                        if (log.ok) "·" else "×",
                        color = if (log.ok) SunColors.Success else SunColors.Danger,
                        fontSize = 13.sp,
                        modifier = Modifier.width(14.dp)
                    )
                    Column(Modifier.weight(1f)) {
                        Text(log.method, color = SunColors.TextPrimary, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
                        if (log.detail.isNotEmpty()) {
                            Text(log.detail, color = SunColors.TextTertiary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Text(
                        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(log.time)),
                        color = SunColors.TextTertiary,
                        fontSize = 9.5.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }

            item {
                Text(
                    if (status.policy.bindLan) {
                        "当前允许局域网访问：请确保 Wi-Fi 可信并保管好令牌；不用时建议关闭开关。"
                    } else {
                        "只监听本机。要在电脑上连接，先执行 adb forward tcp:${status.port} tcp:${status.port}；也可以在「访问控制」里开启局域网访问。"
                    },
                    color = SunColors.TextTertiary,
                    fontSize = 9.5.sp,
                    lineHeight = 14.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp)
                )
            }
        }
    }

    copied?.let { label ->
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Text(
                if (label == "路径规则") "已保存路径规则" else "已复制$label",
                color = SunColors.TextPrimary,
                fontSize = 12.sp,
                modifier = Modifier.padding(bottom = 40.dp)
                    .background(SunColors.Surface4, RoundedCornerShape(8.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            )
        }
        LaunchedEffect(label) {
            kotlinx.coroutines.delay(1600)
            copied = null
        }
    }
}

@Composable
private fun McpToggle(
    title: String,
    hint: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = SunColors.TextPrimary, fontSize = 12.5.sp)
            Text(hint, color = SunColors.TextTertiary, fontSize = 9.5.sp, lineHeight = 13.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = SunColors.Accent,
                uncheckedThumbColor = SunColors.TextTertiary,
                uncheckedTrackColor = SunColors.Surface3,
                uncheckedBorderColor = Color.Transparent
            ),
            modifier = Modifier.padding(start = 8.dp)
        )
    }
}

@Composable
private fun RuleField(value: String, onChange: (String) -> Unit, placeholder: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(72.dp)
            .background(SunColors.Surface2, RoundedCornerShape(9.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            textStyle = TextStyle(
                color = SunColors.TextPrimary,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                fontFamily = FontFamily.Monospace
            ),
            cursorBrush = SolidColor(SunColors.Accent),
            modifier = Modifier.fillMaxSize()
        )
        if (value.isEmpty()) {
            Text(placeholder, color = SunColors.TextTertiary, fontSize = 10.sp, lineHeight = 16.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

private fun lanAddresses(port: Int): List<String> = runCatching {
    val out = ArrayList<String>()
    val interfaces = java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
    for (nif in interfaces) {
        if (!nif.isUp || nif.isLoopback) continue
        val addrs = java.util.Collections.list(nif.inetAddresses)
        for (a in addrs) {
            if (a is java.net.Inet4Address && !a.isLoopbackAddress) {
                out.add("http://${a.hostAddress}:$port/mcp")
            }
        }
    }
    out.distinct()
}.getOrDefault(emptyList())

@Composable
private fun McpSection(title: String) {
    Text(
        title,
        color = SunColors.TextTertiary,
        fontSize = 10.5.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(start = 14.dp, top = 18.dp, bottom = 2.dp)
    )
}
