package com.personal.photorestore

import java.io.*
import java.security.MessageDigest

fun InputStream.digest(): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(131072)
    while (true) {
        val n = read(buf)
        if (n < 0) break
        md.update(buf, 0, n)
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

fun File.sha() = inputStream().use { it.digest() }

fun InputStream.copyBytes(out: OutputStream, count: Long) {
    var left = count
    val b = ByteArray(131072)
    while (left > 0) {
        val n = read(b, 0, minOf(b.size.toLong(), left).toInt())
        check(n > 0) { "媒体数据被截断" }
        out.write(b, 0, n)
        left -= n
    }
}

fun InputStream.head(limit: Int): ByteArray {
    val buf = ByteArray(limit)
    var pos = 0
    while (pos < limit) {
        val n = read(buf, pos, limit - pos)
        if (n <= 0) break
        pos += n
    }
    return if (pos == limit) buf else buf.copyOf(pos)
}

fun InputStream.advance(count: Long) {
    var left = count
    while (left > 0) {
        val k = skip(left)
        if (k > 0) left -= k
        else {
            check(read() >= 0)
            left--
        }
    }
}

data class Box(val start: Long, val body: Long, val end: Long, val type: String)

fun RandomAccessFile.boxes(start: Long = 0, end: Long = length()): List<Box> {
    var p = start
    val list = ArrayList<Box>()
    while (p + 8 <= end) {
        seek(p)
        val n = readInt().toLong() and 0xffffffffL
        val name = ByteArray(4).also { readFully(it) }.toString(Charsets.ISO_8859_1)
        val len =
            when (n) {
                0L -> end - p
                1L -> readLong()
                else -> n
            }
        require(len >= filePointer - p && len <= end - p && list.size < 50000) { "无效媒体容器 $name" }
        list += Box(p, filePointer, p + len, name)
        p += len
    }
    return list
}

private const val MAC_EPOCH = 2082844800L

object Movie {
    private fun headers(r: RandomAccessFile): List<Box> {
        val result = mutableListOf<Box>()
        fun visit(list: List<Box>, depth: Int) {
            require(depth <= 5)
            for (b in list) when (b.type) {
                "moov",
                "trak",
                "mdia" -> visit(r.boxes(b.body, b.end), depth + 1)
                "mvhd",
                "tkhd",
                "mdhd" -> result.add(b)
            }
        }
        visit(r.boxes(), 0)
        check(result.count { it.type == "mvhd" } == 1 && result.any { it.type == "mdhd" }) {
            "缺少视频时间头"
        }
        return result
    }

    fun date(file: File): Long? =
        RandomAccessFile(file, "r").use { r ->
            val b = headers(r).first { it.type == "mvhd" }
            r.seek(b.body)
            val v = r.readUnsignedByte()
            r.skipBytes(3)
            val sec = if (v == 1) r.readLong() else r.readInt().toLong() and 0xffffffffL
            if (sec == 0L) null else (sec - MAC_EPOCH) * 1000
        }

    fun patch(file: File, ms: Long) {
        val value = Math.floorDiv(ms, 1000) + MAC_EPOCH
        RandomAccessFile(file, "rw").use { r ->
            for (b in headers(r)) {
                r.seek(b.body)
                val v = r.readUnsignedByte()
                require(
                    v in 0..1 &&
                        value > 0 &&
                        (v == 1 || value <= 0xffffffffL) &&
                        b.end - b.body >= if (v == 1) 20 else 12
                ) {
                    "容器不支持该日期"
                }
                r.seek(b.body + 4)
                if (v == 1) r.writeLong(value) else r.writeInt(value.toInt())
            }
        }
        check(date(file) == (value - MAC_EPOCH) * 1000) { "视频头时间回读不符" }
    }

    fun verify(file: File, start: Long = 0) {
        RandomAccessFile(file, "r").use {
            val boxes = it.boxes(start)
            require(
                boxes.first().type == "ftyp" &&
                    boxes.any { b -> b.type == "moov" } &&
                    boxes.any { b -> b.type == "mdat" && b.end > b.body } &&
                    boxes.last().end == file.length()
            ) {
                "视频结构不完整"
            }
        }
    }
}

object Motion {
    const val XMP = "http://ns.adobe.com/xap/1.0/\u0000"
    private val hints =
        Regex(
            """(?i)(?:MotionPhoto(?:Version|_Data)?|MicroVideo(?:Offset)?|MotionPhotoVideo|MotionPhoto_Data|mpvd|SEFT)"""
        )

    fun protected(header: String) = hints.containsMatchIn(header)

    fun size(text: String): Long? {
        val tag = Regex("""<[^>]*:Semantic\s*=\s*['"]MotionPhoto['"][^>]*>""").find(text)?.value
        val len =
            tag?.let { Regex(""":Length\s*=\s*['"](\d+)""").find(it) }
                ?: Regex(""":MicroVideoOffset=['"](\d+)""").find(text)
        return len?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 16 }
    }

    fun xml(len: Long, us: Long) =
        """<rdf:Description rdf:about="" xmlns:Camera="http://ns.google.com/photos/1.0/camera/" xmlns:Container="http://ns.google.com/photos/1.0/container/" xmlns:Item="http://ns.google.com/photos/1.0/container/item/" Camera:MotionPhoto="1" Camera:MotionPhotoVersion="1" Camera:MotionPhotoPresentationTimestampUs="$us"><Container:Directory><rdf:Seq><rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Padding="0"/></rdf:li><rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="$len"/></rdf:li></rdf:Seq></Container:Directory></rdf:Description>"""

    private fun segment(out: DataOutputStream, data: String) {
        val bytes = (XMP + data).toByteArray()
        require(bytes.size <= 65533) { "XMP 空间不足" }
        out.writeShort(0xffe1)
        out.writeShort(bytes.size + 2)
        out.write(bytes)
    }

    private fun rebuild(jpg: File, out: File, add: String?) {
        jpg.inputStream().buffered().use { input ->
            DataInputStream(input).use { src ->
                DataOutputStream(out.outputStream().buffered()).use { dst ->
                    require(src.readUnsignedShort() == 0xffd8)
                    dst.writeShort(0xffd8)
                    var seen = false
                    while (true) {
                        val code = src.readUnsignedShort()
                        require(code in 0xff01..0xfffe)
                        if (code == 0xffda) {
                            if (!seen && add != null)
                                segment(
                                    dst,
                                    """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">$add</rdf:RDF></x:xmpmeta>""",
                                )
                            dst.writeShort(code)
                            src.copyTo(dst, 131072)
                            break
                        }
                        val bytes =
                            ByteArray(src.readUnsignedShort() - 2).also { src.readFully(it) }
                        val data = if (code == 0xffe1) bytes.toString(Charsets.UTF_8) else ""
                        if (data.startsWith(XMP)) {
                            require(!seen && "</rdf:RDF>" in data) { "无法安全合并已有 XMP" }
                            seen = true
                            val old = data.removePrefix(XMP)
                            if (add != null) {
                                require(!protected(old) && ":Directory" !in old) { "已有动态或多图目录" }
                                segment(dst, old.replace("</rdf:RDF>", add + "</rdf:RDF>"))
                            } else {
                                val cleaned =
                                    old.replace(
                                        Regex(
                                            """<rdf:Description rdf:about="" xmlns:Camera="http://ns.google.com/photos/1.0/camera/"[^>]*>[\s\S]*?</rdf:Description>"""
                                        ),
                                        "",
                                    )
                                require(!protected(cleaned)) { "暂不支持拆分此 XMP 版本" }
                                segment(dst, cleaned)
                            }
                        } else {
                            dst.writeShort(code)
                            dst.writeShort(bytes.size + 2)
                            dst.write(bytes)
                        }
                    }
                }
            }
        }
    }

    fun join(jpg: File, mp4: File, out: File, us: Long = -1) {
        Movie.verify(mp4)
        RandomAccessFile(jpg, "r").use {
            it.seek(it.length() - 2)
            require(it.readUnsignedShort() == 0xffd9) { "照片含附加数据，保留原件" }
        }
        rebuild(jpg, out, xml(mp4.length(), us))
        FileOutputStream(out, true).use { dst -> mp4.inputStream().use { it.copyTo(dst, 131072) } }
        val start = offset(out)
        check(
            out.inputStream().use {
                it.advance(start)
                it.digest()
            } == mp4.sha()
        ) {
            "内嵌视频校验失败"
        }
    }

    fun offset(file: File): Long {
        RandomAccessFile(file, "r").use { r ->
            r.seek(4)
            if (r.readInt() == 0x66747970) {
                val boxes = r.boxes()
                val last = boxes.last()
                require(last.type == "mpvd" && last.end == r.length())
                Movie.verify(file, last.body)
                return last.body
            }
        }
        val len =
            file.inputStream().use { size(it.head(2 * 1024 * 1024).toString(Charsets.ISO_8859_1)) }
                ?: error("未找到视频目录")
        val pos = file.length() - len
        require(pos > 2)
        Movie.verify(file, pos)
        return pos
    }

    fun extract(file: File, dest: File) {
        val start = offset(file)
        file.inputStream().use {
            it.advance(start)
            dest.outputStream().use { out -> it.copyTo(out, 131072) }
        }
        Movie.verify(dest)
    }

    fun split(file: File, jpg: File, mp4: File) {
        extract(file, mp4)
        val tmp = File.createTempFile("still", ".jpg", jpg.parentFile)
        try {
            file.inputStream().use { input ->
                tmp.outputStream().use { input.copyBytes(it, file.length() - mp4.length()) }
            }
            RandomAccessFile(tmp, "r").use {
                it.seek(it.length() - 2)
                require(it.readUnsignedShort() == 0xffd9)
            }
            rebuild(tmp, jpg, null)
        } finally {
            tmp.delete()
        }
    }
}
