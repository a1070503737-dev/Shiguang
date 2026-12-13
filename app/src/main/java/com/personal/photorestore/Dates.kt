package com.personal.photorestore

import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

const val UNKNOWN = "时间未知"
const val ORIGINAL = "原始元数据"
const val GOOGLE = "Google JSON"
const val MANUAL = "用户手动设置"
const val FILE = "文件名推算"
const val FOLDER = "文件夹推算"

data class Stamp(val ms: Long? = null, val from: String = UNKNOWN, val precision: String = "未知") {
    val trust
        get() =
            when (from) {
                GOOGLE,
                ORIGINAL,
                MANUAL -> "高"
                FILE -> if (precision == "日") "低" else "中"
                FOLDER -> "低"
                else -> "未知"
            }
}

data class Rules(
    val zone: ZoneId = ZoneId.of("Asia/Shanghai"),
    val hour: Int = 12,
    val day: Int = 1,
    val month: Int = 1,
) {
    private fun date(
        y: Int,
        m: Int = month,
        d: Int = day,
        h: Int = hour,
        i: Int = 0,
        s: Int = 0,
        f: Int = 0,
    ): Long? =
        runCatching {
                require(y in 1800..LocalDate.now(zone).year + 1)
                val l = LocalDateTime.of(y, m, d, h, i, s, f * 1000000)
                ZonedDateTime.ofStrict(l, zone.rules.getValidOffsets(l).first(), zone)
                    .toInstant()
                    .toEpochMilli()
            }
            .getOrNull()

    fun filename(name: String): Stamp? {
        val n = name.substringBeforeLast('.')
        fun MatchResult.int(i: Int) = groupValues[i].toIntOrNull()
        for (x in full.findAll(n)) {
            val t =
                date(
                    x.int(1)!!,
                    x.int(2)!!,
                    x.int(3)!!,
                    x.int(4)!!,
                    x.int(5)!!,
                    x.int(6)!!,
                    x.int(7) ?: 0,
                )
            if (t != null) return Stamp(t, FILE, if (x.int(7) == null) "秒" else "毫秒")
        }
        for (x in epoch.findAll(n)) {
            val v = x.groupValues[1]
            val t = unix(v) ?: continue
            if (t >= 946684800000L && t <= System.currentTimeMillis() + 86400000L)
                return Stamp(t, FILE, if (v.length == 13) "毫秒" else "秒")
        }
        for (x in simple.findAll(n)) {
            if (
                Regex("^[ _T.-]?\\d{2}[:.-]?\\d{2}[:.-]?\\d{2}")
                    .containsMatchIn(n.drop(x.range.last + 1))
            )
                continue
            date(x.int(1)!!, x.int(2)!!, x.int(3)!!)?.let {
                return Stamp(it, FILE, "日")
            }
        }
        return null
    }

    fun folder(path: String): Stamp? {
        val parts =
            path.split('/').filter { it.isNotBlank() }.map { it.filterNot(Char::isWhitespace) }
        for (j in parts.indices.reversed()) {
            val x = ymd.matchEntire(parts[j]) ?: continue
            val y = x.groupValues[1].toInt()
            var m = x.groupValues[2].toIntOrNull()
            var d = x.groupValues[3].toIntOrNull()
            var k = j + 1
            if (m == null)
                m =
                    parts
                        .getOrNull(k++)
                        ?.removeSuffix("月")
                        ?.takeIf { it.length <= 2 }
                        ?.toIntOrNull()
            if (d == null && m != null)
                d = parts.getOrNull(k)?.removeSuffix("日")?.takeIf { it.length <= 2 }?.toIntOrNull()
            return date(y, m ?: month, d ?: day)?.let {
                Stamp(it, FOLDER, if (d != null) "日" else if (m != null) "月" else "年")
            }
        }
        return null
    }

    fun decide(json: Long?, original: Long?, name: String, path: String): Stamp =
        when {
            json != null -> Stamp(json, GOOGLE, if (json % 1000 == 0L) "秒" else "毫秒")
            original != null -> Stamp(original, ORIGINAL, if (original % 1000 == 0L) "秒" else "毫秒")
            else -> filename(name) ?: folder(path) ?: Stamp()
        }

    companion object {
        private const val YMD = """(?<!\d)((?:18|19|20)\d{2})[-.年_]?(\d{2})[-.月_]?(\d{2})日?"""
        private val full =
            Regex(
                YMD + """[ T_.-]?(\d{2})[:时._-]?(\d{2})[:分._-]?(\d{2})秒?(?:[._-]?(\d{3}))?(?!\d)"""
            )
        private val simple = Regex(YMD + """(?!\d)""")
        private val epoch = Regex("""(?<!\d)(1\d{9}(?:\d{3})?)(?!\d)""")
        private val ymd =
            Regex(
                """(?:Photosfrom)?((?:18|19|20)\d{2})(?:[-.年]?(\d{1,2})(?:[-.月]?(\d{1,2})日?|月)?)?(?:年(?:的照片)?)?""",
                RegexOption.IGNORE_CASE,
            )
    }
}

fun unix(v: String): Long? {
    val t = v.trim().toLongOrNull() ?: return null
    val m =
        when (t) {
            in -5364662400L..4102444799L -> t * 1000
            in 100000000000L..4102444799999L -> t
            else -> return null
        }
    return m.takeIf { it != 0L && it < System.currentTimeMillis() + 366L * 86400000 }
}

val EXIF_FMT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.US)
        .withResolverStyle(ResolverStyle.STRICT)

fun Long?.display(zone: ZoneId, pattern: String = "uuuu-MM-dd HH:mm:ss") =
    this?.let {
        Instant.ofEpochMilli(it)
            .atZone(zone)
            .format(DateTimeFormatter.ofPattern(pattern, Locale.US))
    } ?: UNKNOWN

fun exifDate(value: String?, offset: String?, sub: String?, zone: ZoneId): Long? =
    runCatching {
            val local = LocalDateTime.parse(value?.trim(), EXIF_FMT)
            val z = offset?.let { runCatching { ZoneOffset.of(it.trim()) }.getOrNull() } ?: zone
            local.atZone(z).toInstant().toEpochMilli() +
                (sub.orEmpty().take(3).padEnd(3, '0').toIntOrNull() ?: 0)
        }
        .getOrNull()
