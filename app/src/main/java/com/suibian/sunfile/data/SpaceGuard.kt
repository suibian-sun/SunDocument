package com.suibian.sunfile.data

import android.os.StatFs
import com.suibian.sunfile.util.Fmt
import java.io.File
import java.io.IOException

/**
 * 写盘前的空间预检。
 *
 * 手机存储写满时，各条路径的表现完全不同：ZIP 写到一半抛 IOException、
 * 下载在 99% 停住、系统只弹一句「No space left on device」，用户无从判断
 * 是哪一步的问题。这里统一在动手前算一次「需要多少 / 还剩多少」，
 * 不够就直接给出可读的中文提示，并且留一点余量避免刚好写满把系统拖垮。
 */
object SpaceGuard {

    /** 最小余量：再小的操作也留 8MB，避免把分区压到 100% 导致系统服务异常 */
    private const val MIN_MARGIN = 8L * 1024 * 1024
    private const val MARGIN_RATIO = 0.03

    /** 预计需要的总字节数（含余量） */
    fun required(needBytes: Long): Long {
        if (needBytes <= 0) return 0
        val margin = maxOf(MIN_MARGIN, (needBytes * MARGIN_RATIO).toLong())
        return needBytes + margin
    }

    /** 目标目录所在分区的可用字节；拿不到返回 null（不阻断操作） */
    fun available(path: String): Long? {
        var p = File(path).absoluteFile
        // 目标目录可能还没创建，向上找到第一个存在的祖先再 statfs
        var guard = 0
        while (!p.exists() && guard++ < 64) {
            p = p.parentFile ?: break
        }
        return runCatching { StatFs(p.absolutePath).availableBytes }.getOrNull()
    }

    /** 空间不足时返回提示文案；够用或无法判断时返回 null */
    fun shortfallMessage(needBytes: Long, freeBytes: Long, label: String): String? {
        val req = required(needBytes)
        if (req <= 0 || freeBytes < 0 || freeBytes >= req) return null
        return "存储空间不足，无法${label}：预计需要 ${Fmt.size(needBytes)}" +
            "（含安全余量后 ${Fmt.size(req)}），当前可用 ${Fmt.size(freeBytes)}。" +
            "请清理一些空间后重试。"
    }

    /** 预检；不足时抛 [IOException]，调用方直接把 message 展示给用户 */
    fun require(dest: File, needBytes: Long, label: String) {
        if (needBytes <= 0) return
        val free = available(dest.absolutePath) ?: return
        shortfallMessage(needBytes, free, label)?.let { throw IOException(it) }
    }

    /** 识别底层抛出的「磁盘满」异常 */
    fun isNoSpace(e: Throwable): Boolean {
        var t: Throwable? = e
        var guard = 0
        while (t != null && guard++ < 8) {
            val msg = t.message.orEmpty()
            if (msg.contains("ENOSPC") ||
                msg.contains("No space left", ignoreCase = true) ||
                msg.contains("磁盘空间不足") ||
                msg.contains("存储空间不足") ||
                msg.contains("空间已满")
            ) return true
            t = t.cause
        }
        return false
    }

    /** 把 ENOSPC 统一翻译成人话，其他异常原样返回 */
    fun friendly(e: Throwable, label: String): Throwable =
        if (isNoSpace(e)) IOException("存储空间已满，${label}中断。请清理空间后重试。") else e

    /** 目录 / 文件卷的总字节数，仅用于估算压缩体积（不缓存，低频调用） */
    fun totalBytes(path: String): Long =
        runCatching { StatFs(path).totalBytes }.getOrDefault(0L)
}
