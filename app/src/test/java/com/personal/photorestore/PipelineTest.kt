package com.personal.photorestore

import android.content.*
import android.database.*
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import androidx.room.Room
import java.io.*
import java.util.zip.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowContentResolver

/** A file-backed test provider. Android's own MediaStore scanner remains a device check. */
class TestFiles(val dir: File) : ContentProvider() {
    val files = mutableMapOf<Uri, Pair<File, ContentValues>>()

    override fun onCreate() = true

    override fun getType(uri: Uri) = "application/octet-stream"

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        val created = Uri.withAppendedPath(uri, (files.size + 1).toString())
        files[created] = File(dir, files.size.toString()) to ContentValues(values)
        return created
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = files[uri]!!.first
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun query(
        uri: Uri,
        p: Array<out String>?,
        s: String?,
        a: Array<out String>?,
        sort: String?,
    ): Cursor {
        val projection = p ?: arrayOf("_id")
        val cursor = MatrixCursor(projection)
        files[uri]?.let { item -> cursor.addRow(projection.map { item.second.get(it) }) }
        return cursor
    }

    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int {
        files.getValue(uri).second.putAll(values)
        return 1
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = RestoreApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PipelineTest {
    @Test
    fun zipToVerifiedOutput() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val dir = File(app.cacheDir, "fixtures").apply { mkdirs() }
        val provider = TestFiles(dir)
        provider.attachInfo(
            app,
            android.content.pm.ProviderInfo().apply {
                authority = "fixture;media"
                exported = true
                applicationInfo = app.applicationInfo
            },
        )
        ShadowContentResolver.registerProviderInternal("media", provider)
        ShadowContentResolver.registerProviderInternal("fixture", provider)
        val sources = JSONArray()
        val hashes = mutableMapOf<File, String>()
        fun add(path: String, bytes: ByteArray) {
            val uri = provider.insert(Uri.parse("content://fixture/takeout"), ContentValues())
            val file = provider.files.getValue(uri).first
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
            hashes[file] = file.sha()
            app.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
            sources.put(uri.toString())
        }
        add("Takeout/冬天/photo.jpg", File("src/test/resources/sample.jpg").readBytes())
        add(
            "Takeout/冬天/photo.jpg.supplemental-metadata.json",
            """{"photoTakenTime":{"timestamp":"1703500225"},"title":"photo.jpg"}""".toByteArray(),
        )
        val room = Room.inMemoryDatabaseBuilder(app, DB::class.java).build()
        try {
            val repo = Repository(app, room)
            val options = Options().change("sources", sources).change("workers", 1)
            suspend fun task(type: String) {
                withContext(Dispatchers.IO) { repo.run(type, 0, options) {} }
                val job = repo.db.last()!!
                assertEquals(job.current, "已完成", job.status)
            }
            task("扫描")
            val row = repo.db.page(listOf("P"), 0).single()
            assertEquals(row.note, GOOGLE, row.source)
            assertEquals(1703500225000L, row.ms)
            task("修复")
            val saved = repo.db.get(row.id)!!
            assertEquals(saved.note, "已验证", saved.state)
            val photo =
                provider.files.values.single { it.second.getAsString("mime_type") == "image/jpeg" }
            assertEquals(1703500225000L, ExifInterface(photo.first).time(options.zone))
            assertEquals(0, photo.second.getAsInteger("is_pending"))
            assertEquals("Pictures/拾光/2023/12/", photo.second.getAsString("relative_path"))
            assertTrue(
                provider.files.values.any {
                    it.second.getAsString("mime_type") == "application/json"
                }
            )
            assertTrue(
                provider.files.values.any { it.second.getAsString("mime_type") == "text/csv" }
            )
            hashes.forEach { (file, hash) -> assertEquals(hash, file.sha()) }
        } finally {
            room.close()
        }
    }
}
