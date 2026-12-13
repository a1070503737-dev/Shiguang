package com.personal.photorestore

import java.io.*
import java.time.*
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    val rules = Rules()
    val date =
        LocalDateTime.of(2023, 12, 25, 18, 30, 25).atZone(rules.zone).toInstant().toEpochMilli()

    private fun match(name: String, side: String, title: String = "") =
        Index(listOf(Side(5, "A", side, title))).find("A", name)

    @Test
    fun exact() {
        assertEquals(5L, match("IMG_1234.jpg", "IMG_1234.jpg.json").id)
    }

    @Test
    fun supplemental() {
        assertEquals(5L, match("IMG_1234.jpg", "IMG_1234.jpg.supplemental-metadata.json").id)
    }

    @Test
    fun googleCounters() {
        listOf("IMG_1234.jpg(1).json", "IMG_1234(1).jpg.json").forEach {
            assertEquals(5L, match("IMG_1234(1).jpg", it).id)
        }
    }

    @Test
    fun unicodeAndTitle() {
        assertEquals(5L, match("周日的☀️.jpg", "周日的☀️.json").id)
        assertEquals(5L, match("中文很长的名字.jpg", "中文很.json", "中文很长的名字.jpg").id)
        assertTrue(match("img-edited.jpg", "img.jpg.json").review)
    }

    @Test
    fun crossVolume() {
        val i = Index(listOf(Side(1, "a", "n.jpg.json"), Side(2, "b", "n.jpg.json")))
        assertTrue(i.find("c", "n.jpg").review)
        assertEquals(2L, i.find("b", "n.jpg").id)
    }

    @Test
    fun missing() {
        assertNull(match("n.jpg", "m.json").id)
    }

    @Test
    fun corrupt() {
        assertTrue(Meta.read("{!").error.isNotEmpty())
    }

    @Test
    fun parseJson() {
        val m =
            Meta.read(
                """{"title":"文件.jpg","photoTakenTime":{"timestamp":"1703500225"},"geoData":{"latitude":0,"longitude":0},"geoDataExif":{"latitude":31,"longitude":121,"altitude":-2},"favorited":true,"description":"公园"}"""
            )
        assertEquals(date, m.taken)
        assertEquals(31.0, m.lat)
        assertEquals(-2.0, m.alt)
        assertTrue(m.favorite)
        assertEquals("公园", m.description)
    }

    @Test
    fun referenceOnly() {
        val m = Meta.read("""{"creationTime":{"timestamp":"1703500225"}}""")
        assertNull(rules.decide(m.taken, null, "cat.jpg", "").ms)
        assertEquals(date, m.created)
    }

    @Test
    fun filenames() {
        for (n in
            listOf(
                "IMG_20231225_183025.jpg",
                "VID_20231225_183025.mp4",
                "20231225_183025.jpg",
                "20231225183025.jpg",
                "2023-12-25 18.30.25.jpg",
                "2023-12-25_18-30-25.jpg",
                "Screenshot_20231225_183025.jpg",
                "Screenshot_2023-12-25-18-30-25.png",
                "MVIMG_20231225_183025.jpg",
                "wx_camera_1703500225000.jpg",
                "mmexport1703500225000.jpg",
                "微信图片_20231225183025.jpg",
                "2023年12月25日183025.jpg",
                "QQ_1703500225.png",
                "Screenshot_2023-12-25-18-30-25-991_com.app.png",
            )) {
            assertEquals(n, date + if ("991" in n) 991 else 0, rules.filename(n)?.ms)
        }
        assertEquals(date + 123, rules.filename("PXL_20231225_183025123.jpg")?.ms)
        assertEquals(
            "2023-12-25 12:00:00",
            rules.filename("IMG-20231225-WA0001.jpg")!!.ms.display(rules.zone),
        )
    }

    @Test
    fun folders() {
        for (path in
            listOf(
                "2023/12/",
                "2023-12/",
                "2023.12/",
                "202312/",
                "2023年12月/",
                "2023年/12月/",
            )) assertEquals(path, "2023-12-01 12:00:00", rules.folder(path)?.ms.display(rules.zone))
        listOf("Photos from 2023/", "2023 年的照片/").forEach {
            assertEquals("年", rules.folder(it)?.precision)
        }
        listOf("2023年12月25日/", "a/2023/12/25/b").forEach {
            assertEquals("日", rules.folder(it)?.precision)
        }
    }

    @Test
    fun invalidDates() {
        for (n in
            listOf(
                "20230229.jpg",
                "20231225_256122.jpg",
                "20231301.jpg",
                "20230231_120012.jpg",
                "12345678.jpg",
                "1234567890123456789.jpg",
            )) assertNull(n, rules.filename(n))
        assertNotNull(rules.filename("20240229.jpg"))
        assertNull(rules.folder("2023-13"))
        assertNull(unix("0"))
    }

    @Test
    fun priority() {
        assertEquals(1000L, rules.decide(null, 1000, "20231225.jpg", "1996").ms)
        assertEquals(date, rules.decide(date, 1000, "20231225.jpg", "1996").ms)
        assertEquals(FILE, rules.decide(null, null, "20231225.jpg", "1996").from)
    }

    @Test
    fun timezone() {
        assertEquals(date, exifDate("2023:12:25 10:30:25", "+00:00", null, rules.zone))
        assertEquals(date, exifDate("2023:12:25 18:30:25", null, null, rules.zone))
        assertEquals(date, parseVideoTime("20231225T103025.000Z"))
        assertEquals("2023-12-25 10:30:25", date.display(ZoneOffset.UTC))
    }

    private val img = Signal(1, "foo.jpg", date, hash = 12222)
    private val clip = Signal(2, "foo.mp4", date, 2100, hash = 12222)

    @Test
    fun pairEvidence() {
        assertTrue(pairs(listOf(img), listOf(clip))[1L]!!.auto)
        assertFalse(pairs(listOf(img), listOf(clip.copy(hash = null)))[1L]!!.auto)
        assertEquals(0, pairScore(img.copy(link = "a"), clip.copy(link = "b")))
        assertTrue(
            pairs(listOf(img.copy(link = "a")), listOf(clip.copy(link = "a", name = "other.mov")))[
                    1L]!!
                .auto
        )
    }

    @Test
    fun oneToOne() {
        assertTrue(pairs(listOf(img, img.copy(id = 3)), listOf(clip)).values.none { it.auto })
        assertTrue(pairs(listOf(img), listOf(clip, clip.copy(id = 4))).values.none { it.auto })
    }

    private val dir = File("build/verification").apply { mkdirs() }
    private val photo = File("src/test/resources/sample.jpg")
    private val video = File("src/test/resources/sample.mp4")

    @Test
    fun motionRoundTrip() {
        val out = File(dir, "testMP.jpg")
        Motion.join(photo, video, out, 800000)
        val x = out.readBytes().toString(Charsets.ISO_8859_1)
        val xml = x.substring(x.indexOf("<x:xmpmeta"), x.indexOf("</x:xmpmeta>") + 12)
        val doc =
            DocumentBuilderFactory.newInstance()
                .apply { isNamespaceAware = true }
                .newDocumentBuilder()
                .parse(xml.byteInputStream())
        assertEquals(
            2,
            doc.getElementsByTagNameNS("http://ns.google.com/photos/1.0/container/", "Item").length,
        )
        assertEquals(video.length(), Motion.size(x))
        val clip = File(dir, "extracted.mp4")
        val still = File(dir, "extracted.jpg")
        Motion.split(out, still, clip)
        assertEquals(video.sha(), clip.sha())
        assertEquals(photo.inputStream().use(::jpegBody), still.inputStream().use(::jpegBody))
        assertFalse(Motion.protected(still.readBytes().toString(Charsets.ISO_8859_1)))
    }

    @Test
    fun existingProtection() {
        val out = File(dir, "protected.jpg")
        Motion.join(photo, video, out)
        val hash = out.sha()
        assertTrue(runCatching { Motion.join(out, video, File(dir, "bad.jpg")) }.isFailure)
        assertEquals(hash, out.sha())
        RandomAccessFile(out, "rw").use { it.setLength(out.length() - 10) }
        assertTrue(runCatching { Motion.offset(out) }.isFailure)
    }

    @Test
    fun isoMotion() {
        val out = File(dir, "avifMP.avif")
        if (out.exists()) check(out.delete())
        IsoItems.motion(File("src/test/resources/sample.avif"), video, out, "image/avif")
        val clip = File(dir, "avif.mp4")
        val still = File(dir, "split.avif")
        IsoItems.split(out, still, clip)
        assertEquals(File("src/test/resources/sample.avif").sha(), still.sha())
        assertEquals(video.sha(), clip.sha())
        assertTrue(out.readBytes().toString(Charsets.ISO_8859_1).contains("Item:Padding=\"8\""))
    }

    @Test
    fun videoTags() {
        val out = video.copyTo(File(dir, "tags.mp4"), true)
        QuickTime.write(out, mapOf("©xyz" to "+31.23040+121.47370+3.50/", "©cmt" to "公园"))
        Movie.verify(out)
        assertEquals(Movie.date(video), Movie.date(out))
    }

    @Test
    fun moviePatch() {
        val out = video.copyTo(File(dir, "restored.mp4"), true)
        val size = out.length()
        Movie.patch(out, date)
        assertEquals(date, Movie.date(out))
        assertEquals(size, out.length())
        assertNotEquals(video.sha(), out.sha())
    }

    @Test
    fun duplicate() {
        val index = Duplicates()
        assertNull(index.register(video.sha(), 1))
        assertEquals(1L, index.register(video.sha(), 2))
        assertNull(index.register(photo.sha(), 3))
        val s = Similarity()
        assertNull(s.register(1, 23456))
        assertEquals(1L, s.register(2, 23457))
    }

    @Test
    fun storage() {
        assertThrows(IllegalStateException::class.java) { checkSpace(100, 200) }
    }

    @Test
    fun revoked() {
        assertThrows(SecurityException::class.java) { checkGrant(false) }
    }

    @Test
    fun resume() {
        val s = Save("t", "uri", "path", "a")
        assertFalse(reuse(s, "a", false))
        assertFalse(reuse(s, "b", true))
        assertTrue(reuse(s, "a", true))
    }

    @Test
    fun collision() {
        assertEquals("n (2).jpg", uniqueName("n.jpg") { it in setOf("n.jpg", "n (1).jpg") })
        assertEquals("n (1)MP.jpg", uniqueName("nMP.jpg") { it == "nMP.jpg" })
        assertFalse(safePath("../../some/../dir").contains(".."))
    }

    @Test
    fun scale() {
        val index = Index(List(50000) { Side(it.toLong(), "dir", "n$it.jpg.json") })
        repeat(50000) { assertEquals(it.toLong(), index.find("other", "n$it.jpg").id) }
    }
}
