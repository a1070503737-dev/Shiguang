package com.personal.photorestore

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc
import java.io.*
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import org.apache.commons.compress.archivers.zip.ZipFile

fun safePath(s: String) =
    s.split('/', '\\')
        .filter { it.isNotBlank() && it != "." && it != ".." }
        .joinToString("/") { clean(it) }

fun clean(s: String) =
    s.replace(Regex("""[\u0000-\u001f\\/:*?"<>|]"""), "_").trim().trim('.').take(70).ifEmpty {
        "未命名"
    }

fun documentId(s: String) = runCatching { Docs.getTreeDocumentId(Uri.parse(s)) }.getOrDefault("")

fun covered(path: String, root: String) =
    root.isNotBlank() && (path == root || path.startsWith(root.trimEnd('/') + "/"))

fun checkSpace(available: Long, needed: Long) {
    check(needed >= 0 && available - 32L * 1024 * 1024 >= needed) { "剩余空间不足，需另留 32 MB 安全空间" }
}

fun checkGrant(granted: Boolean) {
    if (!granted) throw SecurityException("授权失效，请重新选择文件夹或压缩包")
}

class Sources(private val c: Context) : Closeable {
    private val resolver = c.contentResolver
    private val archives = linkedMapOf<String, ZipFile>()

    @Synchronized
    private fun archive(uri: String): ZipFile =
        archives.getOrPut(uri) {
            val input =
                ParcelFileDescriptor.AutoCloseInputStream(
                    resolver.openFileDescriptor(Uri.parse(uri), "r") ?: error("无法打开 ZIP")
                )
            try {
                @Suppress("DEPRECATION") ZipFile(input.channel)
            } catch (e: Exception) {
                input.close()
                error("ZIP 无法随机访问或损坏，请复制至本机后再试 · " + e.message)
            }
        }

    override fun close() {
        archives.values.forEach { runCatching { it.close() } }
        archives.clear()
    }

    fun open(e: Entry): InputStream {
        if (e.zip == "")
            return resolver.openInputStream(Uri.parse(e.uri)) ?: error("无法读取 " + e.name)
        val z = archive(e.uri)
        val x = z.getEntry(e.zip) ?: error("ZIP 条目已失效")
        return object : CheckedInputStream(z.getInputStream(x), CRC32()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n < 0) check(checksum.value == x.crc) { "ZIP 校验失败" }
                return n
            }
        }
    }

    fun copy(e: Entry, file: File) {
        checkSpace(file.parentFile!!.usableSpace, e.bytes)
        open(e).use { src ->
            file.outputStream().use { out ->
                val buf = ByteArray(131072)
                var count = 0L
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    count += n
                    require(e.bytes <= 0 || count <= e.bytes) { "大小与索引不一致" }
                    out.write(buf, 0, n)
                }
                check(e.bytes <= 0 || count == e.bytes) { "文件已变化或不完整" }
            }
        }
    }

    suspend fun enumerate(o: Options, emit: suspend (Entry) -> Unit) {
        val skip = documentId(o.output)
        val visited = hashSetOf<String>()
        suspend fun zip(uri: String, root: String) {
            val items = archive(uri).entries
            val names = hashSetOf<String>()
            while (items.hasMoreElements()) {
                val item = items.nextElement()
                if (item.isDirectory || item.isUnixSymlink) continue
                val name = item.name.substringAfterLast('/')
                if (kind(name) == "") continue
                require(names.add(item.name)) { "ZIP 内有重复路径，无法安全区分" }
                emit(
                    Entry(
                        key = uri + "#" + item.name,
                        uri = uri,
                        zip = item.name,
                        dir = root + "/" + safePath(item.name.substringBeforeLast('/', "")),
                        name = name,
                        bytes = item.size.coerceAtLeast(0),
                    )
                )
            }
        }
        suspend fun tree(base: Uri, id: String, path: String) {
            if (
                !visited.add(base.authority + ":" + id) ||
                    (base.authority == Uri.parse(o.output).authority && covered(id, skip)) ||
                    listOf("primary:Pictures/拾光", "primary:Movies/拾光", "primary:Download/拾光归档")
                        .any { covered(id, it) }
            )
                return
            val children = Docs.buildChildDocumentsUriUsingTree(base, id)
            val dirs = mutableListOf<Pair<String, String>>()
            val cols =
                arrayOf(
                    Doc.COLUMN_DOCUMENT_ID,
                    Doc.COLUMN_DISPLAY_NAME,
                    Doc.COLUMN_MIME_TYPE,
                    Doc.COLUMN_SIZE,
                )
            val cursor = resolver.query(children, cols, null, null, null) ?: error("目录不可用，请检查存储设备")
            cursor.use {
                while (it.moveToNext()) {
                    val key = it.getString(0)
                    val name = it.getString(1) ?: continue
                    val uri = Docs.buildDocumentUriUsingTree(base, key).toString()
                    when {
                        it.getString(2) == Doc.MIME_TYPE_DIR -> dirs.add(key to name)
                        name.ext() == "zip" -> zip(uri, uri + "|" + name.stem())
                        kind(name) != "" ->
                            emit(
                                Entry(
                                    key = base.authority + ":" + key,
                                    uri = uri,
                                    dir = path,
                                    name = name,
                                    bytes = it.getLong(3).coerceAtLeast(0),
                                )
                            )
                    }
                }
            }
            for ((key, name) in dirs) tree(base, key, "$path/$name")
        }
        for (s in o.sources) {
            val uri = Uri.parse(s)
            checkGrant(
                resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
            )
            if (Docs.isTreeUri(uri)) {
                val root = documentId(s)
                require(
                    o.output == "" ||
                        uri.authority != Uri.parse(o.output).authority ||
                        !covered(root, skip)
                ) {
                    "源目录不能位于输出目录内"
                }
                tree(uri, root, s + "|" + root.substringAfterLast('/').substringAfterLast(':'))
            } else zip(s, s + "|")
        }
    }
}
