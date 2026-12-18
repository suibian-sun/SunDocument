package com.suibian.sunfile.data

import android.content.Context
import java.io.File
import java.security.MessageDigest

/** 一份未保存的编辑器草稿（与 [com.suibian.sunfile.vm.EditorState] 解耦，方便单测编码逻辑） */
data class EditorDraft(
    val path: String,
    val text: String,
    val encoding: String,
    val newline: String,
    val savedAt: Long
) {
    val chars: Int get() = text.length
}

/**
 * 编辑器草稿：为「保留文件」提供兜底。
 *
 * 关闭编辑器时选择保留草稿（或应用被系统杀掉），改动会落到应用私有目录；
 * 下次打开同一个文件时检测到草稿与磁盘内容不同，就询问是否恢复。
 * 草稿只存私有目录，不写公共存储，卸载应用即销毁。
 */
object EditorDrafts {

    private const val DIR = "editor_drafts"
    private const val VERSION = "v1"

    data class Meta(val path: String, val encoding: String, val newline: String, val savedAt: Long)

    fun keyOf(path: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    fun encodeMeta(meta: Meta): String = listOf(
        VERSION,
        meta.path.replace('\n', ' ').replace('\r', ' '),
        meta.encoding,
        meta.newline,
        meta.savedAt.toString()
    ).joinToString("\n")

    fun parseMeta(raw: String): Meta? {
        val lines = raw.split('\n')
        if (lines.size < 5 || lines[0] != VERSION) return null
        val savedAt = lines[4].trim().toLongOrNull() ?: return null
        return Meta(
            path = lines[1],
            encoding = lines[2].ifBlank { "UTF-8" },
            newline = if (lines[3] == "CRLF") "CRLF" else "LF",
            savedAt = savedAt
        )
    }

    private fun dir(context: Context): File = File(context.filesDir, DIR).apply { mkdirs() }

    fun save(
        context: Context,
        file: File,
        text: String,
        encoding: String,
        newline: String,
        savedAt: Long = System.currentTimeMillis()
    ): Boolean = runCatching {
        val key = keyOf(file.absolutePath)
        val d = dir(context)
        val draft = File(d, "$key.draft")
        val meta = File(d, "$key.meta")
        val tmp = File(d, "$key.draft.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(draft)) {
            draft.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
        meta.writeText(
            encodeMeta(Meta(file.absolutePath, encoding, newline, savedAt)),
            Charsets.UTF_8
        )
        true
    }.getOrDefault(false)

    fun load(context: Context, file: File): EditorDraft? = runCatching {
        val key = keyOf(file.absolutePath)
        val d = dir(context)
        val metaFile = File(d, "$key.meta")
        val draftFile = File(d, "$key.draft")
        if (!metaFile.exists() || !draftFile.exists()) return@runCatching null
        val meta = parseMeta(metaFile.readText(Charsets.UTF_8)) ?: return@runCatching null
        if (meta.path != file.absolutePath) return@runCatching null
        val text = draftFile.readText(Charsets.UTF_8)
        EditorDraft(meta.path, text, meta.encoding, meta.newline, meta.savedAt)
    }.getOrNull()

    fun clear(context: Context, file: File) {
        runCatching {
            val key = keyOf(file.absolutePath)
            val d = dir(context)
            File(d, "$key.draft").delete()
            File(d, "$key.meta").delete()
            File(d, "$key.draft.tmp").delete()
        }
    }
}
