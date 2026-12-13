package com.personal.photorestore

import java.io.*
import java.util.Locale

/** QuickTime user data. Replace the moov atom without moving any existing media samples. */
object QuickTime {
    fun fields(e: Entry, gps: Boolean, description: Boolean): Map<String, String> = buildMap {
        if (gps && e.lat != null && e.lon != null) {
            val coords = String.format(Locale.US, "%+09.5f%+010.5f", e.lat, e.lon)
            put("©xyz", coords + (e.alt?.let { String.format(Locale.US, "%+.2f", it) } ?: "") + "/")
        }
        if (description && e.description.isNotEmpty()) put("©cmt", e.description)
    }

    fun write(file: File, fields: Map<String, String>) {
        if (fields.isEmpty()) return
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { w ->
            for ((type, text) in fields) {
                val data = text.toByteArray()
                require(data.size < 65536 && type.length == 4)
                w.writeInt(data.size + 12)
                w.writeBytes(type)
                w.writeShort(data.size)
                w.writeShort(0x55c4)
                w.write(data)
            }
        }
        RandomAccessFile(file, "rw").use { r ->
            val roots = r.boxes()
            require(
                roots.last().end == r.length() &&
                    roots.none { it.type == "moof" || it.type == "mfra" }
            ) {
                "分片视频仅支持时间"
            }
            r.seek(roots.last().start)
            require(r.readInt() != 0)
            val moov = roots.single { it.type == "moov" }
            val nodes = r.boxes(moov.body, moov.end)
            val udta = nodes.filter { it.type == "udta" }
            require(
                udta.size <= 1 && nodes.last().end == moov.end && nodes.none { it.type == "mvex" }
            )
            val ud = udta.firstOrNull()
            val children = ud?.let { r.boxes(it.body, it.end) }.orEmpty()
            require(children.none { it.type in fields }) { "已有同类 QuickTime 字段" }
            val newSize = moov.end - moov.body + 8 + bytes.size() + (if (ud == null) 8 else 0)
            require(newSize < Int.MAX_VALUE && (ud == null || ud.body - ud.start == 8L))
            val end = r.length()
            r.seek(end)
            r.writeInt(newSize.toInt())
            r.writeBytes("moov")
            fun copy(start: Long, n: Long) {
                var offset = start
                val buf = ByteArray(65536)
                while (offset < start + n) {
                    val dst = r.filePointer
                    val count = minOf(buf.size.toLong(), start + n - offset).toInt()
                    r.seek(offset)
                    r.readFully(buf, 0, count)
                    r.seek(dst)
                    r.write(buf, 0, count)
                    offset += count
                }
            }
            for (b in nodes) {
                if (b.type != "udta") copy(b.start, b.end - b.start)
                else {
                    r.writeInt((b.end - b.start + bytes.size()).toInt())
                    r.writeBytes("udta")
                    copy(b.body, b.end - b.body)
                    r.write(bytes.toByteArray())
                }
            }
            if (ud == null) {
                r.writeInt(bytes.size() + 8)
                r.writeBytes("udta")
                r.write(bytes.toByteArray())
            }
            check(r.filePointer == end + newSize)
            r.seek(moov.start + 4)
            r.writeBytes("free")
        }
        RandomAccessFile(file, "r").use { r ->
            val m = r.boxes().single { it.type == "moov" }
            val u = r.boxes(m.body, m.end).single { it.type == "udta" }
            val tags = r.boxes(u.body, u.end)
            fields.forEach { (k, v) ->
                val b = tags.single { it.type == k }
                r.seek(b.body)
                val n = r.readUnsignedShort()
                r.skipBytes(2)
                check(ByteArray(n).also { r.readFully(it) }.toString(Charsets.UTF_8) == v) {
                    "视频标签回读失败"
                }
            }
        }
    }
}
