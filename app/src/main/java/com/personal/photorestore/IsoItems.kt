package com.personal.photorestore

import java.io.*

/** Append an Exif or MIME item to a still HEIF. Restrict edits to 16-bit item IDs. */
object IsoItems {
    // Our lossless writer leaves the previous metadata box intact as a free box.
    // Reverse only this specific layout and refuse unrecognized containers.
    fun split(input: File, still: File, video: File) {
        Motion.extract(input, video)
        RandomAccessFile(input, "r").use { r ->
            val roots = r.boxes()
            require(roots.takeLast(3).map { it.type } == listOf("mdat", "meta", "mpvd")) {
                "无法安全拆分此 HEIF 版本"
            }
            val xmp = roots[roots.size - 3]
            require(xmp.end - xmp.body in 1..65536)
            r.seek(xmp.body)
            val xml =
                ByteArray((xmp.end - xmp.body).toInt())
                    .also { r.readFully(it) }
                    .toString(Charsets.UTF_8)
            check(Motion.size(xml) == video.length() && "Item:Padding=\"8\"" in xml)
            val previous =
                roots.last {
                    it.type == "free" &&
                        it.end <= xmp.start &&
                        runCatching {
                                r.boxes(it.body + 4, it.end)
                                    .map { b -> b.type }
                                    .containsAll(listOf("iloc", "iinf", "pitm"))
                            }
                            .getOrDefault(false)
                }
            input.inputStream().use { src ->
                still.outputStream().use { src.copyBytes(it, xmp.start) }
            }
            RandomAccessFile(still, "rw").use { f ->
                f.seek(previous.start + 4)
                f.writeBytes("meta")
            }
        }
    }

    private fun payload(block: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().let { buf ->
            DataOutputStream(buf).use { it.block() }
            buf.toByteArray()
        }

    private fun DataOutputStream.box(type: String, body: ByteArray) {
        writeInt(body.size + 8)
        writeBytes(type)
        write(body)
    }

    fun add(file: File, type: String, data: ByteArray) {
        require(type == "Exif" || type == "mime")
        RandomAccessFile(file, "rw").use { r ->
            val roots = r.boxes()
            val start = r.length()
            require(
                start < 0xffffffffL - 16 &&
                    roots.last().end == start &&
                    roots.none { it.type in listOf("mpvd", "moov") }
            )
            r.seek(roots.last().start)
            require(r.readInt() != 0)
            val old = roots.single { it.type == "meta" }
            require(old.end - old.start <= 4 * 1024 * 1024 && old.body - old.start == 8L)
            val children = r.boxes(old.body + 4, old.end)
            require(children.last().end == old.end)
            fun dataOf(b: Box): ByteArray {
                r.seek(b.body)
                return ByteArray((b.end - b.body).toInt()).also { r.readFully(it) }
            }
            val primary = children.single { it.type == "pitm" }
            r.seek(primary.body)
            require(r.readInt() == 0)
            val pid = r.readUnsignedShort()
            val info = children.single { it.type == "iinf" }
            r.seek(info.body)
            require(r.readInt() == 0)
            val count = r.readUnsignedShort()
            val entries = r.boxes(info.body + 6, info.end)
            require(entries.size == count)
            val max =
                entries.maxOf { b ->
                    require(b.type == "infe")
                    r.seek(b.body)
                    require(r.readUnsignedByte() == 2)
                    r.skipBytes(3)
                    val id = r.readUnsignedShort()
                    r.skipBytes(2)
                    val item = ByteArray(4).also { r.readFully(it) }.toString(Charsets.US_ASCII)
                    require(item != type) { "已有同类 HEIF 项，禁止覆盖" }
                    id
                }
            val id = max + 1
            require(id < 65535)
            val loc = children.single { it.type == "iloc" }
            val ref = children.singleOrNull { it.type == "iref" }
            require(children.count { it.type == "iref" } <= 1)
            val body = payload {
                writeInt(0)
                for (child in children) when (child) {
                    info ->
                        box(
                            "iinf",
                            payload {
                                writeInt(0)
                                writeShort(count + 1)
                                write(dataOf(info).drop(6).toByteArray())
                                box(
                                    "infe",
                                    payload {
                                        writeInt(2 shl 24)
                                        writeShort(id)
                                        writeShort(0)
                                        writeBytes(type)
                                        writeByte(0)
                                        if (type == "mime")
                                            writeBytes("application/rdf+xml\u0000\u0000")
                                    },
                                )
                            },
                        )
                    loc ->
                        box(
                            "iloc",
                            payload {
                                r.seek(loc.body)
                                val flags = r.readInt()
                                val v = flags ushr 24
                                val sizes = r.readUnsignedShort()
                                val n = r.readUnsignedShort()
                                val os = sizes ushr 12
                                val ls = (sizes ushr 8) and 15
                                val bs = (sizes ushr 4) and 15
                                val ix = if (v == 1) sizes and 15 else 0
                                require(
                                    v in 0..1 &&
                                        n < 65534 &&
                                        ls in 4..8 &&
                                        (os in 4..8 || bs in 4..8)
                                )
                                fun num(value: Long, width: Int) {
                                    require(width in 0..8)
                                    for (i in width - 1 downTo 0) writeByte(
                                        (value shr (8 * i)).toInt()
                                    )
                                }
                                writeInt(flags)
                                writeShort(sizes)
                                writeShort(n + 1)
                                val orig = dataOf(loc)
                                write(orig, 8, orig.size - 8)
                                writeShort(id)
                                if (v == 1) writeShort(0)
                                writeShort(0)
                                num(if (os < 4) start + 8 else 0, bs)
                                writeShort(1)
                                num(0, ix)
                                num(if (os >= 4) start + 8 else 0, os)
                                num(data.size.toLong(), ls)
                            },
                        )
                    ref -> Unit
                    else -> box(child.type, dataOf(child))
                }
                box(
                    "iref",
                    payload {
                        if (ref == null) writeInt(0)
                        else {
                            r.seek(ref.body)
                            require(r.readInt() == 0)
                            write(dataOf(ref))
                        }
                        box(
                            "cdsc",
                            payload {
                                writeShort(id)
                                writeShort(1)
                                writeShort(pid)
                            },
                        )
                    },
                )
            }
            r.seek(start)
            r.writeInt(8 + data.size)
            r.writeBytes("mdat")
            r.write(data)
            r.writeInt(body.size + 8)
            r.writeBytes("meta")
            r.write(body)
            r.seek(old.start + 4)
            r.writeBytes("free")
        }
    }

    fun motion(still: File, video: File, out: File, mime: String) {
        Movie.verify(video)
        require(video.length() < 0xffffffffL - 8)
        still.copyTo(out)
        val description =
            Motion.xml(video.length(), -1)
                .replace("image/jpeg", mime)
                .replace("Padding=\"0\"", "Padding=\"8\"")
        val xml =
            """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">$description</rdf:RDF></x:xmpmeta>"""
        add(out, "mime", xml.toByteArray())
        DataOutputStream(FileOutputStream(out, true)).use { dst ->
            dst.writeInt((8 + video.length()).toInt())
            dst.writeBytes("mpvd")
            video.inputStream().use { it.copyTo(dst, 131072) }
        }
        val offset = Motion.offset(out)
        check(
            out.inputStream().use {
                it.advance(offset)
                it.digest()
            } == video.sha()
        )
    }
}
