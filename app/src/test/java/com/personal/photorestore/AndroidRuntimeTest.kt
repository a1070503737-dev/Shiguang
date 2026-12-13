package com.personal.photorestore

import android.os.Looper
import androidx.exifinterface.media.ExifInterface
import androidx.room.Room
import java.io.File
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = RestoreApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRuntimeTest {
    @Test
    fun activityLaunch() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(controller.get().window.decorView)
        controller.pause().stop().destroy()
    }

    @Test
    fun persistAndContinue() = runBlocking {
        val db =
            Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), DB::class.java)
                .build()
        try {
            val catalog = db.catalog()
            catalog.insert(List(288) { Entry(key = "src$it", uri = "uri", name = "pic$it.jpg") })
            catalog.insert(listOf(Entry(key = "src1", uri = "uri", name = "pic1.jpg")))
            assertEquals(288, catalog.remaining())
            repeat(4) {
                val rows = catalog.pending(0)
                catalog.update(rows.map { it.copy(state = "已验证") })
            }
            catalog.save(Job(33L, status = "已暂停", done = 128))
            assertEquals(128, catalog.last()!!.done)
            assertEquals(160, catalog.remaining())
            assertEquals(129L, catalog.pending(0).first().id)
        } finally {
            db.close()
        }
    }

    @Test
    fun realExif() {
        val file =
            File("src/test/resources/sample.jpg").copyTo(File("build/verification/exif.jpg"), true)
        val e =
            Entry(
                key = "one",
                uri = "",
                name = "sample.jpg",
                ms = 1703500225123,
                source = GOOGLE,
                lat = 31.2304,
                lon = 121.4737,
                alt = 3.5,
                description = "冬日散步",
            )
        Writer(e, Options()).write(file)
        val exif = ExifInterface(file)
        assertEquals("2023:12:25 18:30:25", exif.getAttribute("DateTimeOriginal"))
        assertEquals("+08:00", exif.getAttribute("OffsetTimeOriginal"))
        assertEquals(31.2304, exif.latLong!![0], 0.00001)
        assertEquals(e.ms, exif.time(Options().zone))
    }
}
