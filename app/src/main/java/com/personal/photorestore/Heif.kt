package com.personal.photorestore

import java.io.*

/** Only rewrite a local, single-extent Exif item. No image or codec offsets move. */
object Heif {
    private fun RandomAccessFile.uint(n: Int): Long {
        require(n in 0..8)
        var value = 0L
        repeat(n) { value = (value shl 8) + readUnsignedByte() }
        require(value >= 0)
        return value
    }

    private fun RandomAccessFile.put(n: Int, value: Long) {
        require(n in 1..8 && value >= 0 && (n == 8 || value shr (8 * n) == 0L))
        for (i in n - 1 downTo 0) writeByte((value shr (8 * i)).toInt())
    }

    fun edit(file: File, replace: (ByteArray) -> ByteArray) {
        RandomAccessFile(file, "rw").use { r ->
            val roots = r.boxes()
            require(roots.last().end == r.length() && roots.none { it.type == "mpvd" })
            r.seek(roots.last().start)
            require(r.readInt() != 0)
            val meta = roots.single { it.type == "meta" }
            val boxes = r.boxes(meta.body + 4, meta.end)
            val info = boxes.single { it.type == "iinf" }
            r.seek(info.body)
            val id =
                r.boxes(info.body + if (r.readByte().toInt() == 0) 6 else 8, info.end)
                    .mapNotNull {
                        if (it.type != "infe") return@mapNotNull null
                        r.seek(it.body)
                        val version = r.readUnsignedByte()
                        if (version !in 2..3) return@mapNotNull null
                        r.skipBytes(3)
                        val id = r.uint(if (version == 2) 2 else 4)
                        if (r.uint(2) == 0L && r.readInt() == 0x45786966) id else null
                    }
                    .singleOrNull() ?: error("HEIF 缺少可编辑的单一 Exif 项")
            val loc = boxes.single { it.type == "iloc" }
            r.seek(loc.body)
            val version = r.readUnsignedByte()
            require(version in 0..2)
            r.skipBytes(3)
            val a = r.readUnsignedByte()
            val b = r.readUnsignedByte()
            val os = a shr 4
            val ls = a and 15
            val bs = b shr 4
            val ix = if (version > 0) b and 15 else 0
            val ids = if (version == 2) 4 else 2
            val count = r.uint(ids)
            require(count in 1..65535)
            repeat(count.toInt()) {
                val item = r.uint(ids)
                val method = if (version > 0) r.uint(2) else 0L
                val ref = r.uint(2)
                val base = r.uint(bs)
                val ext = r.readUnsignedShort()
                if (item != id) {
                    r.seek(r.filePointer + ext * (ix + os + ls))
                    require(r.filePointer <= loc.end)
                } else {
                    require(method == 0L && ref == 0L && ext == 1)
                    r.uint(ix)
                    val field = r.filePointer
                    val pos = r.uint(os) + base
                    val len = r.uint(ls)
                    require(
                        r.filePointer <= loc.end &&
                            len in 12..65525 &&
                            roots.any { it.type == "mdat" && pos >= it.body && pos + len <= it.end }
                    )
                    r.seek(pos)
                    val skip = r.uint(4)
                    require(skip <= len - 12)
                    r.skipBytes(skip.toInt())
                    val data = ByteArray((len - skip - 4).toInt()).also { r.readFully(it) }
                    require(
                        data.take(2) == listOf<Byte>(73, 73) || data.take(2) == listOf<Byte>(77, 77)
                    )
                    val fresh = replace(data)
                    val start = r.length()
                    r.seek(start)
                    r.writeInt(fresh.size + 12)
                    r.writeBytes("mdat")
                    r.writeInt(0)
                    r.write(fresh)
                    r.seek(field)
                    r.put(os, start + 8 - base)
                    r.put(ls, fresh.size + 4L)
                    return
                }
            }
            error("找不到 Exif 位置")
        }
    }
}
