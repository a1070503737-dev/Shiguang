package com.personal.photorestore

import android.content.*
import android.net.Uri
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as Col
import android.webkit.MimeTypeMap
import java.io.*
import kotlin.math.abs

fun uniqueName(name: String, used: (String) -> Boolean): String {
    var next = name
    var n = 0
    val mp =
        name.stem().endsWith("MP") && name.ext() in listOf("jpg", "jpeg", "heic", "heif", "avif")
    val base = if (mp) name.stem().dropLast(2) else name.stem()
    while (used(next)) next = base + " (" + (++n) + ")" + (if (mp) "MP" else "") + "." + name.ext()
    return next
}

fun Entry.folder(o: Options) =
    when {
        ambiguous || suggest != null -> "待确认"
        ms == null -> UNKNOWN
        else ->
            when (o.num("group")) {
                1 -> safePath(dir.substringAfter('|'))
                2 -> ms.display(o.zone, "uuuu")
                3 -> ms.display(o.zone, "uuuu/MM/dd")
                4 -> ""
                else -> ms.display(o.zone, "uuuu/MM")
            }
    }

fun Entry.base(o: Options): String {
    val raw = clean(name.stem())
    if (ms == null) return raw
    return when (o.num("rename")) {
        1 -> ms.display(o.zone, "uuuuMMdd_HHmmss")
        2 -> ms.display(o.zone, "uuuu-MM-dd_HH-mm-ss")
        3 -> ms.display(o.zone, "uuuuMMdd_HHmmss") + "_" + raw
        else -> raw
    }
}

fun reuse(old: Save?, hash: String, verified: Boolean) = old != null && old.hash == hash && verified

class Output(val c: Context, val db: Catalog, val o: Options) {
    private val r = c.contentResolver
    private val dirs = mutableMapOf<String, Uri>()
    private val names = mutableMapOf<Uri, MutableMap<String, Uri>>()

    private fun children(dir: Uri): MutableMap<String, Uri> =
        names.getOrPut(dir) {
            val result = mutableMapOf<String, Uri>()
            r.query(
                    Docs.buildChildDocumentsUriUsingTree(dir, Docs.getDocumentId(dir)),
                    arrayOf(Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )!!
                .use {
                    while (it.moveToNext()) result[it.getString(1).key()] =
                        Docs.buildDocumentUriUsingTree(dir, it.getString(0))
                }
            result
        }

    private fun directory(path: String) =
        dirs.getOrPut(path) {
            val root = Uri.parse(o.output)
            var parent = Docs.buildDocumentUriUsingTree(root, Docs.getTreeDocumentId(root))
            for (part in path.split('/').filter { it.isNotBlank() }) {
                val map = children(parent)
                parent =
                    map.getOrPut(part.key()) {
                        Docs.createDocument(r, parent, Doc.MIME_TYPE_DIR, part)
                            ?: error("无法创建 " + part)
                    }
            }
            parent
        }

    private fun digest(uri: Uri) = r.openInputStream(uri)!!.use { it.digest() }

    private fun publish(uri: Uri, ms: Long?): String {
        val values =
            ContentValues().apply {
                put(Col.IS_PENDING, 0)
                ms?.let { put(Col.DATE_TAKEN, it) }
            }
        check(r.update(uri, values, null, null) == 1) { "媒体库发布失败" }
        if (ms == null) return ""
        val got =
            runCatching {
                    r.query(uri, arrayOf(Col.DATE_TAKEN), null, null, null)?.use {
                        if (it.moveToFirst()) it.getLong(0) else null
                    }
                }
                .getOrNull()
        return if (got != null && abs(got - ms) < 1000) "" else "媒体库 DATE_TAKEN 待核对"
    }

    suspend fun put(
        e: Entry,
        file: File,
        name: String,
        dir: String,
        token: String,
        ms: Long? = null,
        archive: Boolean = false,
    ): Save {
        val video = kind(name) == "V"
        val path =
            (if (archive) "Download/拾光归档"
            else if (o.output != "") "拾光" else if (video) "Movies/拾光" else "Pictures/拾光") +
                (if (dir.isBlank()) "" else "/" + safePath(dir)) +
                "/"
        val viaStore = archive || o.output.isEmpty()
        val hash = file.sha()
        val uid =
            (o.output + "|" + e.key + "|" + token + "|" + path + "|" + name)
                .byteInputStream()
                .digest()
        val old = db.recordFor(uid)
        if (
            old != null &&
                reuse(
                    old,
                    hash,
                    runCatching { digest(Uri.parse(old.uri)) == hash }.getOrDefault(false),
                )
        ) {
            val warning =
                if (!old.complete && viaStore) publish(Uri.parse(old.uri), ms) else old.warning
            return old.copy(complete = true, warning = warning).also { db.record(it) }
        }
        val mime =
            when (name.ext()) {
                "mov" -> "video/quicktime"
                "json" -> "application/json"
                "xmp" -> "application/rdf+xml"
                "csv" -> "text/csv"
                "heic" -> "image/heic"
                "avif" -> "image/avif"
                "dng" -> "image/x-adobe-dng"
                else ->
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.ext())
                        ?: if (video) "video/" + name.ext() else "image/" + name.ext()
            }
        var actual = name
        val uri =
            if (viaStore) {
                checkSpace(c.filesDir.usableSpace, file.length())
                val collection =
                    when {
                        archive -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
                        video -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    }
                actual =
                    uniqueName(name) { n ->
                        r.query(
                                collection,
                                arrayOf(Col._ID),
                                Col.RELATIVE_PATH + "=? AND " + Col.DISPLAY_NAME + "=?",
                                arrayOf(path, n),
                                null,
                            )
                            ?.use { it.moveToFirst() } == true
                    }
                r.insert(
                    collection,
                    ContentValues().apply {
                        put(Col.DISPLAY_NAME, actual)
                        put(Col.RELATIVE_PATH, path)
                        put(Col.IS_PENDING, 1)
                        put(Col.MIME_TYPE, mime)
                        ms?.let { put(Col.DATE_TAKEN, it) }
                    },
                ) ?: error("MediaStore 无法创建副本")
            } else {
                val parent = directory(path)
                val list = children(parent)
                actual = uniqueName(name) { it.key() in list }
                val child = Docs.createDocument(r, parent, mime, actual) ?: error("无法创建输出")
                require(child !in list.values && child.toString() != e.uri) { "存储提供方返回已存在文件，已停止" }
                list[actual.key()] = child
                child
            }
        val pending = Save(uid, uri.toString(), path + actual, hash)
        db.record(pending)
        try {
            r.openOutputStream(uri, "w")!!.use { dst ->
                file.inputStream().use { it.copyTo(dst, 131072) }
            }
            check(digest(uri) == hash) { "输出副本 SHA-256 校验失败" }
            val warning = if (viaStore) publish(uri, ms) else "自选目录 · 媒体库索引待系统扫描"
            return pending.copy(complete = true, warning = warning).also { db.record(it) }
        } catch (t: Throwable) {
            if (viaStore) runCatching { r.delete(uri, null, null) }
            throw t
        }
    }
}
