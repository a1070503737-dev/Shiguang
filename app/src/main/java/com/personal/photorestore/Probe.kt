package com.personal.photorestore

import android.content.Context
import android.graphics.*
import android.media.*
import android.net.Uri
import androidx.exifinterface.media.ExifInterface as Exif
import java.io.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale

fun identifier(text: String): String {
    val uuid = """[a-fA-F0-9]{8}-(?:[a-fA-F0-9]{4}-){3}[a-fA-F0-9]{12}"""
    val apple =
        Regex(
            """(?is)(?:Apple iOS|content\.identifier|ContentIdentifier|MediaGroupUUID|MotionPhotoID).{0,4096}?($uuid)"""
        )
    return apple.find(text)?.groupValues?.get(1)?.lowercase().orEmpty()
}

fun hashFrame(bitmap: Bitmap): Long? {
    val thumb = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
    fun grey(x: Int, y: Int): Int {
        val c = thumb.getPixel(x, y)
        return (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10
    }
    var bits = 0L
    for (y in 0..7) for (x in 0..7) bits =
        (bits shl 1) or if (grey(x, y) > grey(x + 1, y)) 1L else 0L
    if (thumb !== bitmap) thumb.recycle()
    return bits.takeIf { java.lang.Long.bitCount(it) in 5..59 }
}

fun small(input: () -> InputStream): Bitmap? {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    input().use { BitmapFactory.decodeStream(it, null, opts) }
    if (opts.outWidth < 1 || opts.outHeight < 1) return null
    opts.inJustDecodeBounds = false
    while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize.coerceAtLeast(1) > 384) opts
        .inSampleSize = opts.inSampleSize.coerceAtLeast(1) * 2
    return input().use { BitmapFactory.decodeStream(it, null, opts) }
}

fun Exif.time(zone: ZoneId): Long? =
    exifDate(
        getAttribute("DateTimeOriginal"),
        getAttribute("OffsetTimeOriginal"),
        getAttribute("SubSecTimeOriginal"),
        zone,
    )
        ?: exifDate(
            getAttribute("DateTimeDigitized"),
            getAttribute("OffsetTimeDigitized"),
            getAttribute("SubSecTimeDigitized"),
            zone,
        )

fun parseVideoTime(s: String?): Long? {
    if (s == null || s.startsWith("19040101") || s.startsWith("19700101T000000")) return null
    return runCatching {
            OffsetDateTime.parse(
                    s,
                    DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss[.SSS]X", Locale.US),
                )
                .toInstant()
                .toEpochMilli()
        }
        .getOrNull()
        ?: runCatching { OffsetDateTime.parse(s).toInstant().toEpochMilli() }.getOrNull()
}

fun <T> retriever(block: (MediaMetadataRetriever) -> T): T {
    val r = MediaMetadataRetriever()
    try {
        return block(r)
    } finally {
        r.release()
    }
}

fun videoFrame(file: File, offset: Long = 0): Long? = retriever { r ->
    FileInputStream(file).use { r.setDataSource(it.fd, offset, file.length() - offset) }
    val duration =
        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
    check(duration > 0) { "没有可播放时长" }
    val frame =
        r.getScaledFrameAtTime(duration * 500, MediaMetadataRetriever.OPTION_CLOSEST, 160, 160)
            ?: error("无法解码视频帧")
    frame.recycle()
    parseVideoTime(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE))
}

fun probe(c: Context, src: Sources, e: Entry, o: Options): Entry {
    if (e.kind == "J" || e.kind == "X") {
        val data = src.open(e).use { it.head(524289) }
        if (data.size > 524288) return e.copy(note = "边车文件超过 512 KiB，原样归档")
        val raw = data.toString(Charsets.UTF_8)
        if (e.kind == "X") {
            val time =
                Regex("""(?:DateTimeOriginal|CreateDate)[="'>\s]+([0-9T:Z+.-]+)""")
                    .find(raw)
                    ?.groupValues
                    ?.get(1)
            return e.copy(
                original =
                    parseVideoTime(time)
                        ?: runCatching {
                                LocalDateTime.parse(time).atZone(o.zone).toInstant().toEpochMilli()
                            }
                            .getOrNull(),
                link = identifier(raw),
            )
        }
        val m = Meta.read(raw)
        return e.copy(
            title = m.title.take(500),
            taken = m.taken,
            created = m.created,
            lat = m.lat,
            lon = m.lon,
            alt = m.alt,
            description = m.description.take(8000),
            favorite = m.favorite,
            note = m.error,
        )
    }
    val head = src.open(e).use { it.head(262144) }.toString(Charsets.ISO_8859_1)
    if (e.kind == "P") {
        val exif = runCatching { src.open(e).use { Exif(it) } }.getOrNull()
        val rotate = exif?.rotationDegrees
        val b = small { src.open(e) }
        val w = exif?.getAttributeInt("ImageWidth", 0) ?: 0
        val h = exif?.getAttributeInt("ImageLength", 0) ?: 0
        val swap = rotate == 90 || rotate == 270
        val hash = b?.let { hashFrame(it) }
        val sample =
            b?.let {
                    val bytes = java.nio.ByteBuffer.allocate(it.byteCount)
                    it.copyPixelsToBuffer(bytes)
                    bytes.array().inputStream().digest()
                }
                .orEmpty()
        b?.recycle()
        return e.copy(
            original = exif?.time(o.zone),
            width = if (swap) h else w,
            height = if (swap) w else h,
            hash = hash,
            pixels = sample,
            zone = exif?.getAttribute("OffsetTimeOriginal").orEmpty(),
            model = exif?.getAttribute("Model").orEmpty(),
            link = identifier(head),
            embedded =
                Motion.protected(head) || Motion.protected(exif?.getAttribute("Xmp").orEmpty()),
        )
    }
    val tmp = if (e.zip != "") File.createTempFile("vid", ".tmp", c.cacheDir) else null
    try {
        if (tmp != null) src.copy(e, tmp)
        return retriever { r ->
            if (tmp != null) r.setDataSource(tmp.path) else r.setDataSource(c, Uri.parse(e.uri))
            fun int(k: Int) = r.extractMetadata(k)?.toIntOrNull() ?: 0
            val ms = int(MediaMetadataRetriever.METADATA_KEY_DURATION)
            val w = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val h = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            val swap = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0
            val frame =
                if (ms in 250..12000)
                    runCatching {
                            r.getScaledFrameAtTime(
                                ms * 500L,
                                MediaMetadataRetriever.OPTION_CLOSEST,
                                160,
                                160,
                            )
                        }
                        .getOrNull()
                else null
            val hash = frame?.let { hashFrame(it) }
            frame?.recycle()
            val tail =
                if (ms in 250..12000 && e.bytes > 262144)
                    runCatching {
                            (tmp?.inputStream() ?: src.open(e)).use {
                                it.advance(e.bytes - 262144)
                                it.head(262144).toString(Charsets.ISO_8859_1)
                            }
                        }
                        .getOrDefault("")
                else ""
            val metadata = head + tail
            val creation =
                Regex(
                        """creationdate.{0,200}?(\d{4}-\d\d-\d\dT[\d:.+-]+Z?)""",
                        RegexOption.DOT_MATCHES_ALL,
                    )
                    .find(metadata)
                    ?.groupValues
                    ?.get(1)
            val model =
                Regex(
                        """quicktime\.model.{0,200}?(iPhone [a-zA-Z0-9 ]+)""",
                        RegexOption.DOT_MATCHES_ALL,
                    )
                    .find(metadata)
                    ?.groupValues
                    ?.get(1)
                    .orEmpty()
            e.copy(
                original =
                    parseVideoTime(creation)
                        ?: parseVideoTime(
                            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                        ),
                duration = ms.toLong(),
                width = if (swap) h else w,
                height = if (swap) w else h,
                hash = hash,
                model = model,
                link = identifier(metadata),
            )
        }
    } finally {
        tmp?.delete()
    }
}
