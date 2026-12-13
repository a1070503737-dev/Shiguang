package com.personal.photorestore

import android.graphics.Bitmap
import android.media.*
import androidx.exifinterface.media.ExifInterface as Exif
import java.io.*
import java.nio.ByteBuffer
import java.time.*
import java.util.Locale
import kotlin.math.abs

fun jpegBody(input: InputStream): String {
    val r = DataInputStream(input.buffered())
    require(r.readUnsignedShort() == 0xffd8)
    while (true) {
        val marker = r.readUnsignedShort()
        require(marker in 0xff01..0xfffe)
        if (marker == 0xffda) return r.digest()
        r.advance((r.readUnsignedShort() - 2).toLong())
    }
}

class Writer(private val e: Entry, private val o: Options) {
    private val time = e.ms?.takeUnless { e.source == ORIGINAL && e.xmp == null }
    private val location = o.flag("gps", true) && e.lat != null && e.lon != null
    private val desc = o.flag("desc", true) && e.description.isNotBlank()

    private fun edit(ex: Exif) {
        if (time != null) {
            val zone = runCatching { ZoneOffset.of(e.zone) }.getOrDefault(null) ?: o.zone
            val dt = Instant.ofEpochMilli(time).atZone(zone)
            val offset = dt.offset.id.replace("Z", "+00:00")
            val sub = String.format(Locale.US, "%03d", dt.nano / 1000000)
            for (tag in listOf("Original", "Digitized", "")) {
                ex.setAttribute("DateTime" + tag, dt.format(EXIF_FMT))
                ex.setAttribute("OffsetTime" + tag, offset)
                ex.setAttribute("SubSecTime" + tag, sub)
            }
        }
        if (location) {
            ex.setLatLong(e.lat!!, e.lon!!)
            e.alt?.let { ex.setAltitude(it) }
        }
        if (desc) {
            if (e.description.all { it.code in 32..126 })
                ex.setAttribute(Exif.TAG_IMAGE_DESCRIPTION, e.description)
            else {
                // ExifInterface's string setter serializes XMP as US-ASCII.
                val escaped = buildString {
                    e.description.codePoints().forEach { cp -> append("&#").append(cp).append(';') }
                }
                val data =
                    """<rdf:Description rdf:about="" xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:description><rdf:Alt><rdf:li xml:lang="x-default">$escaped</rdf:li></rdf:Alt></dc:description></rdf:Description>"""
                val before = ex.getAttributeBytes(Exif.TAG_XMP)?.toString(Charsets.UTF_8)
                require(before == null || before.all { it.code < 128 }) {
                    "原始 XMP 包含非 ASCII 文本，避免损坏"
                }
                require(before == null || ("</rdf:RDF>" in before && "dc:description" !in before)) {
                    "已有 XMP 描述冲突"
                }
                ex.setAttribute(
                    Exif.TAG_XMP,
                    before?.replace("</rdf:RDF>", data + "</rdf:RDF>")
                        ?: """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">$data</rdf:RDF></x:xmpmeta>""",
                )
            }
        }
        ex.saveAttributes()
    }

    private fun checkPhoto(file: File) {
        val ex = Exif(file)
        if (time != null) check(ex.time(o.zone) == time) { "EXIF 时间或时区回读不符" }
        if (location) {
            val xy = ex.latLong ?: error("GPS 缺失")
            check(abs(xy[0] - e.lat!!) < 0.00001 && abs(xy[1] - e.lon!!) < 0.00001) { "GPS 回读不符" }
            e.alt?.let { check(abs(ex.getAltitude(Double.NaN) - it) < 0.1) { "海拔回读不符" } }
        }
        if (desc && ex.getAttribute(Exif.TAG_IMAGE_DESCRIPTION) != e.description) {
            val reader = android.util.Xml.newPullParser()
            reader.setInput(ex.getAttributeBytes(Exif.TAG_XMP)!!.inputStream(), "UTF-8")
            var found = false
            while (reader.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (
                    reader.eventType == org.xmlpull.v1.XmlPullParser.TEXT &&
                        reader.text == e.description
                )
                    found = true
            }
            check(found) { "描述回读不符" }
        }
        (small { file.inputStream() } ?: error("照片无法解码")).recycle()
    }

    private fun tiff(file: File, data: ByteArray): ByteArray {
        val tmp = File.createTempFile("exif", ".jpg", file.parentFile)
        try {
            val image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            val bytes =
                ByteArrayOutputStream()
                    .also { image.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    .toByteArray()
            image.recycle()
            DataOutputStream(tmp.outputStream()).use {
                it.writeShort(0xffd8)
                it.writeShort(0xffe1)
                it.writeShort(data.size + 8)
                it.writeBytes("Exif\u0000\u0000")
                it.write(data)
                it.write(bytes, 2, bytes.size - 2)
            }
            edit(Exif(tmp))
            DataInputStream(tmp.inputStream()).use {
                require(it.readInt() == 0xffd8ffe1.toInt())
                val len = it.readUnsignedShort() - 8
                it.skipBytes(6)
                return ByteArray(len).also { a -> it.readFully(a) }
            }
        } finally {
            tmp.delete()
        }
    }

    fun write(file: File): String {
        if (e.ambiguous || e.suggest != null) error("匹配待确认")
        if (e.embedded) {
            val start = Motion.offset(file)
            videoFrame(file, start)
            if (time != null || location || desc) {
                require(e.name.ext() in listOf("jpg", "jpeg")) { "动态容器受保护" }
                val hash =
                    file.inputStream().use {
                        it.advance(start)
                        it.digest()
                    }
                val still = File(file.parentFile, "only.jpg")
                file.inputStream().use { src ->
                    still.outputStream().use { src.copyBytes(it, start) }
                }
                RandomAccessFile(still, "r").use {
                    it.seek(it.length() - 2)
                    require(it.readUnsignedShort() == 0xffd9) { "动态照片含额外数据" }
                }
                edit(Exif(still))
                file.inputStream().use { src ->
                    src.advance(start)
                    FileOutputStream(still, true).use { src.copyTo(it, 131072) }
                }
                val pos = Motion.offset(still)
                check(
                    still.inputStream().use {
                        it.advance(pos)
                        it.digest()
                    } == hash
                )
                checkPhoto(still)
                videoFrame(still, pos)
                check(still.renameTo(file))
            }
            return "已有动态照片 · 视频帧已验证"
        }
        if (time == null && !location && !desc) {
            if (e.kind == "P") (small { file.inputStream() } ?: error("无法解码")).recycle()
            else videoFrame(file)
            return if (e.ms == null) "时间未知 · 未改写" else "沿用原始时间"
        }
        if (e.kind == "V") {
            require(e.name.ext() in listOf("mp4", "mov", "m4v", "3gp")) { "不支持安全修改此视频" }
            if (time != null) Movie.patch(file, time)
            QuickTime.write(file, QuickTime.fields(e, location, desc))
            val got = videoFrame(file)
            if (time != null) check(got != null && abs(got - time) < 1000) { "视频系统时间回读不符" }
            return "视频标签和解码验证通过"
        }
        val jpg = e.name.ext() in listOf("jpg", "jpeg")
        val before = if (jpg) file.inputStream().use(::jpegBody) else null
        when (e.name.ext()) {
            "heic",
            "heif",
            "avif" ->
                try {
                    Heif.edit(file) { tiff(file, it) }
                } catch (missing: IllegalStateException) {
                    if (!missing.message.orEmpty().contains("缺少可编辑")) throw missing
                    val tmp = File(file.parentFile, "new.jpg")
                    val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                    tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    bitmap.recycle()
                    edit(Exif(tmp))
                    DataInputStream(tmp.inputStream()).use { r ->
                        require(r.readInt() == 0xffd8ffe1.toInt())
                        val len = r.readUnsignedShort() - 8
                        r.skipBytes(6)
                        val bytes = ByteArray(len + 4)
                        r.readFully(bytes, 4, len)
                        IsoItems.add(file, "Exif", bytes)
                    }
                }
            "jpg",
            "jpeg",
            "png",
            "webp" -> {
                if (jpg)
                    RandomAccessFile(file, "r").use {
                        it.seek(it.length() - 2)
                        require(it.readUnsignedShort() == 0xffd9) { "附加数据受保护" }
                        val head = ByteArray(minOf(1048576L, it.length()).toInt())
                        it.seek(0)
                        it.readFully(head)
                        val s = head.toString(Charsets.ISO_8859_1)
                        require(!Motion.protected(s) && "MPF\u0000" !in s && "hdrgm:" !in s) {
                            "多图或动态容器受保护"
                        }
                    }
                edit(Exif(file))
            }
            else -> error("当前格式仅保留原件")
        }
        if (jpg) check(file.inputStream().use(::jpegBody) == before) { "图像压缩数据变化" }
        checkPhoto(file)
        return "元数据回读通过"
    }
}

fun remux(input: File, out: File) {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(input.path)
        val formats = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
        fun mime(f: MediaFormat) = f.getString(MediaFormat.KEY_MIME).orEmpty()
        val video = formats.single { mime(it).startsWith("video/") }
        require(mime(video) in listOf("video/avc", "video/hevc", "video/av01")) { "需转码，原件已保留" }
        val mux = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val tracks = mutableMapOf<Int, Int>()
            formats.forEachIndexed { i, f ->
                if (f == video || mime(f) == "audio/mp4a-latm") {
                    tracks[i] = mux.addTrack(f)
                    extractor.selectTrack(i)
                } else require(!mime(f).startsWith("audio/")) { "音轨需要转码" }
            }
            if (video.containsKey(MediaFormat.KEY_ROTATION))
                mux.setOrientationHint(video.getInteger(MediaFormat.KEY_ROTATION))
            mux.start()
            var buf = ByteBuffer.allocateDirect(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            while (extractor.sampleTrackIndex >= 0) {
                val size = extractor.sampleSize
                require(size in 0..16777216) { "单帧过大" }
                if (size > buf.capacity()) buf = ByteBuffer.allocateDirect(size.toInt())
                buf.clear()
                val len = extractor.readSampleData(buf, 0)
                if (len < 0) break
                info.set(
                    0,
                    len,
                    extractor.sampleTime,
                    extractor.sampleFlags and MediaCodec.BUFFER_FLAG_KEY_FRAME,
                )
                mux.writeSampleData(tracks.getValue(extractor.sampleTrackIndex), buf, info)
                extractor.advance()
            }
            mux.stop()
        } finally {
            mux.release()
        }
    } finally {
        extractor.release()
    }
    videoFrame(out)
}
