package com.personal.photorestore

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.*
import androidx.room.Index as IndexRoom
import java.time.ZoneId
import kotlinx.coroutines.flow.*
import org.json.*

@Entity(
    indices =
        [
            IndexRoom(value = ["key"], unique = true),
            IndexRoom(value = ["kind"]),
            IndexRoom(value = ["state"]),
        ]
)
data class Entry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val key: String,
    val uri: String,
    val zip: String = "",
    val dir: String = "",
    val name: String,
    val bytes: Long = 0,
    val kind: String = kind(name),
    val title: String = "",
    val taken: Long? = null,
    val created: Long? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val alt: Double? = null,
    val description: String = "",
    val favorite: Boolean = false,
    val original: Long? = null,
    val zone: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val duration: Long = 0,
    val link: String = "",
    val model: String = "",
    val embedded: Boolean = false,
    val hash: Long? = null,
    val pixels: String = "",
    val sha: String = "",
    val side: Long? = null,
    val xmp: Long? = null,
    val ms: Long? = null,
    val source: String = UNKNOWN,
    val precision: String = "未知",
    val ambiguous: Boolean = false,
    val mate: Long? = null,
    val suggest: Long? = null,
    val score: Int = 0,
    val duplicate: Long? = null,
    val similar: Long? = null,
    val variant: String = "",
    val scanned: Boolean = false,
    val state: String = "",
    val note: String = "",
    val output: String = "",
    val motionUri: String = "",
) {
    fun signal() =
        Signal(
            id,
            name,
            ms.takeIf { source == ORIGINAL || source == GOOGLE || source == MANUAL },
            duration,
            link,
            model,
            width.compareTo(height),
            hash,
        )

    fun applyMeta(j: Entry?, rules: Rules, manual: Long? = null): Entry {
        val t =
            if (manual != null) Stamp(manual, MANUAL, "秒")
            else rules.decide(j?.taken, original, name, dir.substringAfter('|'))
        return copy(
            side = j?.id,
            ms = t.ms,
            source = t.from,
            precision = t.precision,
            ambiguous = false,
            title = j?.title.orEmpty(),
            taken = j?.taken,
            created = j?.created,
            lat = j?.lat,
            lon = j?.lon,
            alt = j?.alt,
            description = j?.description.orEmpty(),
            favorite = j?.favorite == true,
        )
    }
}

@Entity
data class Job(
    @PrimaryKey val id: Long = System.currentTimeMillis(),
    val type: String = "扫描",
    val status: String = "准备",
    val total: Int = 0,
    val done: Int = 0,
    val ok: Int = 0,
    val errors: Int = 0,
    val current: String = "",
    val elapsed: Long = 0,
    val options: String = "",
    val target: Long = 0,
)

@Entity
data class Save(
    @PrimaryKey val token: String,
    val uri: String,
    val path: String,
    val hash: String,
    val complete: Boolean = false,
    val warning: String = "",
)

data class Counts(
    val photos: Int,
    val videos: Int,
    val json: Int,
    val matched: Int,
    val changes: Int,
    val motion: Int,
    val duplicates: Int,
    val review: Int,
    val size: Long,
    val failed: Int,
    val copied: Int,
)

@Dao
interface Catalog {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(items: List<Entry>)

    @Update suspend fun update(items: List<Entry>)

    @Update suspend fun update(item: Entry)

    @Query("SELECT count(*) FROM Entry") suspend fun count(): Int

    @Query("SELECT count(*) FROM Entry WHERE scanned") suspend fun scanned(): Int

    @Query("SELECT count(*) FROM Entry WHERE scanned AND note!=''") suspend fun scanErrors(): Int

    @Query("DELETE FROM Entry") suspend fun reset()

    @Query("SELECT * FROM Entry WHERE id=:id") suspend fun get(id: Long): Entry?

    @Query("SELECT * FROM Entry WHERE kind='P' AND (id=:other OR mate=:other OR suggest=:other)")
    suspend fun related(other: Long): List<Entry>

    @Query("SELECT * FROM Entry WHERE kind IN (:kinds) AND id>:after ORDER BY id LIMIT 128")
    suspend fun page(kinds: List<String>, after: Long): List<Entry>

    @Query(
        "SELECT * FROM Entry WHERE kind IN ('P','V') AND state='' AND id>:after ORDER BY id LIMIT 32"
    )
    suspend fun pending(after: Long): List<Entry>

    @Query("SELECT id,dir,name,title FROM Entry WHERE kind=:type")
    suspend fun sides(type: String): List<Side>

    @Query(
        "SELECT * FROM Entry WHERE kind=:type AND name LIKE '%'||:query||'%' ORDER BY name LIMIT 80"
    )
    suspend fun search(type: String, query: String): List<Entry>

    @Query("SELECT * FROM Entry WHERE id IN (:ids)")
    suspend fun getMany(ids: List<Long>): List<Entry>

    @Query("SELECT * FROM Entry WHERE id=:id") fun observe(id: Long): Flow<Entry?>

    @Query(
        """SELECT id FROM Entry WHERE kind IN ('P','V') AND
       (:f=0 OR (:f=1 AND kind='P') OR (:f=2 AND kind='V') OR
        (:f=3 AND (embedded OR mate IS NOT NULL)) OR (:f=4 AND (duplicate IS NOT NULL OR similar IS NOT NULL OR id IN (SELECT duplicate FROM Entry UNION SELECT similar FROM Entry))) OR
        (:f=5 AND ms IS NULL) OR (:f=6 AND (ambiguous OR suggest IS NOT NULL)) OR (:f=7 AND state='失败'))
        ORDER BY ms DESC,id"""
    )
    fun library(f: Int): Flow<List<Long>>

    @Query(
        """SELECT count(CASE WHEN kind='P' THEN 1 END) photos,count(CASE WHEN kind='V' THEN 1 END) videos,
        count(CASE WHEN kind='J' THEN 1 END) json,count(side) matched,
        count(CASE WHEN ms IS NOT NULL AND (original IS NULL OR ms!=original) THEN 1 END) changes,
        count(CASE WHEN embedded OR (mate IS NOT NULL AND kind='P') THEN 1 END) motion,count(duplicate) duplicates,
        count(CASE WHEN ambiguous OR suggest IS NOT NULL THEN 1 END) review,
        coalesce(sum(CASE WHEN duplicate IS NULL THEN bytes ELSE 0 END),0) size,
        count(CASE WHEN state='失败' THEN 1 END) failed,count(CASE WHEN state='保留' THEN 1 END) copied FROM Entry"""
    )
    fun stats(): Flow<Counts>

    @Query("SELECT count(*) FROM Entry WHERE kind IN ('P','V') AND state=''")
    suspend fun remaining(): Int

    @Query("UPDATE Entry SET state='' WHERE state='失败'") suspend fun retry()

    @Query(
        "SELECT bytes FROM Entry WHERE kind IN ('P','V') AND bytes>0 GROUP BY bytes HAVING count(*)>1"
    )
    suspend fun repeatedSizes(): List<Long>

    @Upsert suspend fun save(job: Job)

    @Query("SELECT * FROM Job ORDER BY id DESC LIMIT 50") fun jobs(): Flow<List<Job>>

    @Query("SELECT * FROM Job ORDER BY id DESC LIMIT 1") suspend fun last(): Job?

    @Upsert suspend fun record(item: Save)

    @Query("SELECT * FROM Save WHERE token=:token") suspend fun recordFor(token: String): Save?
}

@Database(entities = [Entry::class, Job::class, Save::class], version = 1, exportSchema = true)
abstract class DB : RoomDatabase() {
    abstract fun catalog(): Catalog
}

data class Options(val json: String = "{}") {
    private val o = JSONObject(json)

    fun str(k: String, d: String = "") = o.optString(k, d)

    fun flag(k: String, d: Boolean = false) = o.optBoolean(k, d)

    fun num(k: String, d: Int = 0) = o.optInt(k, d)

    fun change(k: String, v: Any) = Options(JSONObject(json).put(k, v).toString())

    val sources
        get() =
            o.optJSONArray("sources")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()

    val zone
        get() = ZoneId.of(str("zone", "Asia/Shanghai"))

    val rules
        get() = Rules(zone, num("hour", 12), num("day", 1), num("month", 1))

    val output
        get() = str("output")
}

val Context.config by preferencesDataStore("restore")
val settingsKey = stringPreferencesKey("settings")
val Context.options
    get() = config.data.map { Options(it[settingsKey] ?: "{}") }

suspend fun Context.configure(k: String, v: Any) {
    config.edit { it[settingsKey] = Options(it[settingsKey] ?: "{}").change(k, v).json }
}

class RestoreApp : Application() {
    val db by lazy { Room.databaseBuilder(this, DB::class.java, "library.db").build() }
    val repository by lazy { Repository(this, db) }
}
