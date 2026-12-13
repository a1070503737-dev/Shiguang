package com.personal.photorestore

import java.text.Normalizer
import org.json.JSONObject

val photos = "jpg jpeg png heic heif webp avif gif dng tiff tif".split(" ")
val videos = "mp4 mov m4v avi mkv 3gp webm".split(" ")

fun String.ext() = substringAfterLast('.', "").lowercase()

fun String.stem() = substringBeforeLast('.')

fun String.key() = Normalizer.normalize(trim(), Normalizer.Form.NFC).lowercase()

fun kind(name: String) =
    when (name.ext()) {
        in photos -> "P"
        in videos -> "V"
        "json" -> "J"
        "xmp" -> "X"
        else -> ""
    }

data class Meta(
    val title: String = "",
    val taken: Long? = null,
    val created: Long? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val alt: Double? = null,
    val description: String = "",
    val favorite: Boolean = false,
    val error: String = "",
) {
    companion object {
        fun read(raw: String): Meta =
            try {
                val o = JSONObject(raw)
                fun stamp(k: String) = o.optJSONObject(k)?.optString("timestamp")?.let(::unix)
                val geo =
                    listOf("geoData", "geoDataExif")
                        .mapNotNull { o.optJSONObject(it) }
                        .firstOrNull {
                            val a = it.optDouble("latitude")
                            val b = it.optDouble("longitude")
                            a in -90.0..90.0 && b in -180.0..180.0 && (a != 0.0 || b != 0.0)
                        }
                Meta(
                    o.optString("title"),
                    stamp("photoTakenTime"),
                    stamp("creationTime"),
                    geo?.optDouble("latitude"),
                    geo?.optDouble("longitude"),
                    geo?.optDouble("altitude")?.takeIf {
                        it.isFinite() && kotlin.math.abs(it) < 100000
                    },
                    o.optString("description"),
                    o.optBoolean("favorited"),
                )
            } catch (e: Exception) {
                Meta(error = "JSON 损坏")
            }
    }
}

data class Side(val id: Long, val dir: String, val name: String, val title: String = "")

data class Selection(val id: Long? = null, val review: Boolean = false)

private val suffix = Regex("""\.supplemental(?:-metadata)?$""")
private val number = Regex("""^(.*)(\.[a-z0-9]{2,5})(\(\d+\))$""")
private val edit = Regex("""(?:[-_ ](?:edited|edit|修改|已编辑|修饰))$""")

private fun String.canonical() = number.replace(stem().key().replace(suffix, ""), "$1$3$2")

class Index(sides: List<Side>) {
    private val exact = sides.groupBy { it.name.stem().key() }
    private val special = sides.groupBy { it.name.canonical() }
    private val title = sides.filter { it.title.isNotBlank() }.groupBy { it.title.key() }
    private val prefix = sides.groupBy { it.name.canonical().take(18) }

    fun find(dir: String, name: String): Selection {
        val n = name.key()
        val base = n.stem()
        val sets = listOf(exact[n], special[n], special[base], title[n])
        fun choose(items: List<Side>): Selection {
            val unique = items.singleOrNull() ?: items.filter { it.title.key() == n }.singleOrNull()
            return Selection(unique?.id, unique == null)
        }
        for (local in listOf(true, false)) for (set in sets) {
            val hits = set?.filter { !local || it.dir == dir } ?: continue
            if (hits.isNotEmpty()) return choose(hits)
        }
        val clean = base.replace(edit, "")
        val edited =
            clean != base &&
                (!special[clean + "." + name.ext()].isNullOrEmpty() ||
                    !special[clean].isNullOrEmpty())
        val truncated =
            prefix[n.take(18)].orEmpty().any {
                val key = it.name.canonical().substringBefore(".supp")
                key.length >= 18 && (n.startsWith(key) || key.startsWith(n))
            }
        return Selection(review = edited || truncated)
    }
}

data class Signal(
    val id: Long,
    val name: String,
    val date: Long?,
    val duration: Long = 0,
    val link: String = "",
    val model: String = "",
    val aspect: Int = 0,
    val hash: Long? = null,
)

fun distance(a: Long, b: Long) = java.lang.Long.bitCount(a xor b)

fun pairScore(p: Signal, v: Signal): Int {
    val link = p.link.isNotBlank() && v.link.isNotBlank()
    if (link && p.link != v.link) return 0
    if (v.duration !in 250..12000) return 0
    if (link) return 120
    val dt =
        if (p.date != null && v.date != null) kotlin.math.abs(p.date - v.date) else Long.MAX_VALUE
    val diff = if (p.hash != null && v.hash != null) distance(p.hash, v.hash) else 64
    return (if (p.name.stem().key() == v.name.stem().key()) 32 else 0) +
        (if (dt <= 3000) 22 else if (dt <= 7000) 9 else 0) +
        (if (v.duration in 800..4500) 12 else 3) +
        (if (p.model.isNotBlank() && p.model == v.model) 10 else 0) +
        (if (p.aspect != 0 && p.aspect == v.aspect) 6 else 0) +
        (if (diff <= 8) 34 else if (diff <= 15) 20 else 0)
}

data class PairChoice(val video: Long, val score: Int, val auto: Boolean)

fun pairs(images: List<Signal>, clips: List<Signal>): Map<Long, PairChoice> {
    val byName = clips.groupBy { it.name.stem().key() }
    val byId = clips.filter { it.link != "" }.groupBy { it.link }
    val byDate = clips.filter { it.date != null }.groupBy { it.date!! / 3000 }
    val choices =
        images
            .mapNotNull { p ->
                val candidates =
                    (byName[p.name.stem().key()].orEmpty() +
                            byId[p.link].orEmpty() +
                            (p.date?.let {
                                (-1..1).flatMap { i -> byDate[it / 3000 + i].orEmpty() }
                            } ?: emptyList()))
                        .distinctBy { it.id }
                val scores =
                    candidates
                        .map { it.id to pairScore(p, it) }
                        .filter { it.second >= 44 }
                        .sortedByDescending { it.second }
                val top = scores.firstOrNull() ?: return@mapNotNull null
                p.id to
                    PairChoice(
                        top.first,
                        top.second,
                        top.second >= 88 && top.second - (scores.getOrNull(1)?.second ?: 0) >= 12,
                    )
            }
            .toMap()
    val demand = choices.values.groupingBy { it.video }.eachCount()
    return choices.mapValues { (_, c) -> c.copy(auto = c.auto && demand[c.video] == 1) }
}
