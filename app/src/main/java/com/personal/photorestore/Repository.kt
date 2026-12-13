package com.personal.photorestore

import android.content.*
import android.graphics.*
import android.os.*
import androidx.room.withTransaction
import java.io.*
import kotlinx.coroutines.*

val mediaKinds = listOf("P", "V")
val allKinds = mediaKinds + listOf("J", "X")

suspend fun Catalog.each(kinds: List<String>, block: suspend (List<Entry>) -> Unit) {
    var start = 0L
    while (true) {
        val batch = page(kinds, start)
        if (batch.isEmpty()) break
        block(batch)
        start = batch.last().id
    }
}

class Hold(val why: String) : Exception(why)

class Repository(val c: Context, val room: DB) {
    val db = room.catalog()
    @Volatile var command = ""
    private lateinit var job: Job
    private lateinit var o: Options
    private var start = 0L
    private var prior = 0L
    private var last = 0L
    private lateinit var notify: (Job) -> Unit
    private lateinit var src: Sources
    private lateinit var output: Output
    private val work
        get() = File(c.cacheDir, "process")

    private val power
        get() = c.getSystemService(PowerManager::class.java)

    private suspend fun tick(force: Boolean = false) {
        currentCoroutineContext().ensureActive()
        if (command.isNotBlank()) throw Hold(command)
        val now = SystemClock.elapsedRealtime()
        if (!force && now - last < 600) return
        val battery = c.getSystemService(BatteryManager::class.java)
        if (!battery.isCharging) {
            if (o.flag("charge")) throw Hold("等待充电")
            if (battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) in 1..9)
                throw Hold("电量不足")
        }
        if (power.currentThermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL) throw Hold("设备过热")
        last = now
        job = job.copy(elapsed = prior + now - start)
        db.save(job)
        notify(job)
    }

    suspend fun run(type: String, target: Long, options: Options, callback: (Job) -> Unit) {
        val previous = db.last()
        val resume = type == "继续" && previous != null
        job =
            if (resume) previous.copy(status = "运行中")
            else Job(type = type, status = "运行中", options = options.json, target = target)
        start = SystemClock.elapsedRealtime()
        last = 0
        prior = job.elapsed
        notify = callback
        o = Options(job.options)
        src = Sources(c)
        output = Output(c, db, o)
        try {
            work.deleteRecursively()
            work.mkdirs()
            if (job.type == "扫描" && !resume)
                room.withTransaction {
                    db.reset()
                    db.save(job)
                }
            tick(true)
            when (job.type) {
                "扫描" -> scan()
                "拆分" -> split()
                "导出报告" -> report()
                else -> {
                    if (job.type == "重试" && !resume) db.retry()
                    repair()
                    report()
                }
            }
            job = job.copy(status = "已完成", current = if (job.type == "扫描") "索引已建立" else job.current)
        } catch (h: Hold) {
            job =
                job.copy(
                    status = if (h.why == "取消") "已取消" else "已暂停",
                    current = h.why + " · " + job.current.takeLast(90),
                )
        } catch (t: Exception) {
            job =
                job.copy(
                    status = if (t is CancellationException) "已暂停" else "已中断",
                    current = reason(t),
                )
        } finally {
            src.close()
            work.deleteRecursively()
            withContext(NonCancellable) {
                db.save(job.copy(elapsed = prior + SystemClock.elapsedRealtime() - start))
            }
        }
    }

    private suspend fun scan() {
        val entries = mutableListOf<Entry>()
        var count = 0
        job = job.copy(total = 0, done = 0, current = "正在遍历文件夹")
        src.enumerate(o) { e ->
            count++
            entries.add(e)
            if (entries.size >= 128) {
                db.insert(entries.toList())
                entries.clear()
            }
            job = job.copy(current = "发现 $count 项 · " + e.name, done = count)
            tick()
        }
        db.insert(entries)
        val sizes = if (o.flag("duplicates", true)) db.repeatedSizes().toHashSet() else emptySet()
        val total = db.count()
        val scanned = db.scanned()
        val errors = db.scanErrors()
        job =
            job.copy(
                total = total,
                done = scanned,
                ok = scanned - errors,
                errors = errors,
                current = "读取元数据",
            )
        db.each(allKinds) { batch ->
            val n =
                if (power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) 1
                else o.num("workers", 2).coerceIn(1, 3)
            val changes = mutableListOf<Entry>()
            for (chunk in batch.filterNot { it.scanned }.chunked(n)) {
                job = job.copy(current = chunk.first().name)
                tick()
                val result = coroutineScope {
                    chunk
                        .map { e ->
                            async(Dispatchers.IO) {
                                try {
                                        var row = probe(c, src, e, o)
                                        if (e.kind in mediaKinds && e.bytes in sizes)
                                            row = row.copy(sha = src.open(e).use { it.digest() })
                                        row
                                    } catch (x: Exception) {
                                        if (
                                            x is SecurityException ||
                                                x.message.orEmpty().contains("空间不足")
                                        )
                                            throw x
                                        e.copy(note = reason(x))
                                    }
                                    .copy(scanned = true)
                            }
                        }
                        .awaitAll()
                }
                changes.addAll(result)
                if (changes.size >= 24) {
                    db.update(changes.toList())
                    changes.clear()
                }
                val failures = result.count { it.note != "" }
                job =
                    job.copy(
                        done = job.done + chunk.size,
                        ok = job.ok + chunk.size - failures,
                        errors = job.errors + failures,
                    )
            }
            if (changes.isNotEmpty()) db.update(changes)
        }
        job = job.copy(current = "跨目录匹配与重复检查")
        tick(true)
        match()
    }

    private suspend fun match() {
        val json = Index(db.sides("J"))
        val xmp = Index(db.sides("X"))
        val exact = Duplicates()
        val pixels = Duplicates()
        val visual = Similarity()
        val images = mutableListOf<Signal>()
        val videos = mutableListOf<Signal>()
        val users = hashMapOf<Long, MutableList<Long>>()
        db.each(mediaKinds) { batch ->
            tick()
            val matches = batch.associateWith { json.find(it.dir, it.name) }
            val xs = batch.associateWith { xmp.find(it.dir, it.name) }
            val refs =
                db.getMany((matches.values + xs.values).mapNotNull { it.id }.distinct())
                    .associateBy { it.id }
            db.update(
                batch.map { e ->
                    val s = matches.getValue(e)
                    val j = refs[s.id]
                    val x = refs[xs[e]?.id]
                    j?.let { users.getOrPut(it.id) { mutableListOf() }.add(e.id) }
                    val dup = exact.register(e.sha, e.id)
                    val sample =
                        if (o.flag("duplicates", true)) pixels.register(e.pixels, e.id) else null
                    val near =
                        if (o.flag("duplicates", true) && e.kind == "P")
                            e.hash?.let { visual.register(e.id, it) }
                        else null
                    val sameImage =
                        if (
                            dup == null && sample != null && e.name.ext() in listOf("jpg", "jpeg")
                        ) {
                            runCatching {
                                    val first = db.get(sample)!!
                                    src.open(first).use(::jpegBody) == src.open(e).use(::jpegBody)
                                }
                                .getOrDefault(false)
                        } else false
                    val row =
                        e.copy(
                                original = e.original ?: x?.original,
                                xmp = x?.id,
                                link = e.link.ifEmpty { x?.link.orEmpty() },
                            )
                            .applyMeta(j?.takeIf { it.note == "" }, o.rules)
                            .copy(
                                duplicate = dup,
                                similar = sample ?: near,
                                variant =
                                    when {
                                        dup != null -> "完全一致"
                                        Regex("(?i)edited|已编辑").containsMatchIn(e.name) -> "编辑版"
                                        sameImage -> "JPEG 图像数据一致，元数据不同"
                                        sample != null -> "缩略像素一致"
                                        near != null -> "相似或压缩版"
                                        else -> ""
                                    },
                                ambiguous = s.review || j?.note.orEmpty() != "" || e.note != "",
                                mate = null,
                                suggest = null,
                            )
                    if (dup == null && !row.embedded && !row.ambiguous) {
                        if (row.kind == "P") images.add(row.signal())
                        else if (row.duration in 250..12000) videos.add(row.signal())
                    }
                    row
                }
            )
        }
        val shared = users.values.filter { it.size > 1 }.flatten().toSet()
        for (group in shared.chunked(100)) {
            db.update(db.getMany(group).map { it.applyMeta(null, o.rules).copy(ambiguous = true) })
        }
        job = job.copy(current = "配对短视频")
        tick(true)
        val matches =
            pairs(images.filterNot { it.id in shared }, videos.filterNot { it.id in shared })
        for (group in matches.entries.chunked(64)) {
            val rows =
                db.getMany(group.flatMap { listOf(it.key, it.value.video) }).associateBy { it.id }
            val updates = mutableListOf<Entry>()
            for ((id, p) in group) {
                val img = rows.getValue(id)
                if (p.auto) {
                    updates.add(img.copy(mate = p.video, score = p.score))
                    updates.add(rows.getValue(p.video).copy(mate = id, score = p.score))
                } else updates.add(img.copy(suggest = p.video, score = p.score))
            }
            db.update(updates)
            tick()
        }
    }

    private suspend fun repair() {
        val todo = db.remaining()
        job = job.copy(total = job.done + todo, current = "准备输出")
        tick(true)
        var after = 0L
        while (true) {
            val batch = db.pending(after)
            if (batch.isEmpty()) break
            after = batch.last().id
            for (stale in batch) {
                val e = db.get(stale.id)!!
                if (e.state != "" || (e.mate != null && e.kind == "V")) continue
                val v = e.mate?.let { db.get(it) }
                job = job.copy(current = e.name)
                tick()
                val dir = File(work, "current").apply { mkdirs() }
                val result =
                    try {
                        if (e.duplicate != null && o.flag("duplicates", true) && v == null) {
                            val original = db.get(e.duplicate)
                            if (
                                original != null &&
                                    original.state in listOf("已验证", "保留", "部分完成") &&
                                    original.output != ""
                            ) {
                                e.copy(
                                    state = "去重",
                                    note = "与 #" + original.id + " 相同",
                                    output = original.output,
                                )
                            } else single(e, dir)
                        } else if (v == null) single(e, dir) else pair(e, v, dir)
                    } catch (t: Exception) {
                        if (
                            t is SecurityException ||
                                t is CancellationException ||
                                reason(t).contains("空间不足")
                        )
                            throw t
                        e.copy(state = "失败", note = reason(t))
                    } finally {
                        dir.deleteRecursively()
                    }
                val n = if (v == null) 1 else 2
                val ok = result.state in listOf("已验证", "去重")
                job =
                    job.copy(
                        done = job.done + n,
                        ok = job.ok + if (ok) n else 0,
                        errors = job.errors + if (result.state == "失败") n else 0,
                    )
                room.withTransaction {
                    db.update(result)
                    if (v != null)
                        db.update(
                            v.copy(state = result.state, note = result.note, output = result.output)
                        )
                    db.save(job)
                }
            }
        }
        db.each(listOf("J", "X")) { batch ->
            for (s in batch.filter { it.state == "" }) {
                job = job.copy(current = "归档 · " + s.name)
                tick()
                val file = File(work, "side")
                src.copy(s, file)
                val rec =
                    output.put(
                        s,
                        file,
                        clean(s.name.stem()) + "." + s.name.ext(),
                        s.kind + "/" + s.dir.substringAfter('|'),
                        "side",
                        archive = true,
                    )
                db.update(s.copy(state = "已归档", output = rec.path))
                file.delete()
            }
        }
    }

    private suspend fun single(e: Entry, dir: File): Entry {
        val file = File(dir, "input." + e.name.ext())
        src.copy(e, file)
        var kept = false
        val message =
            try {
                Writer(e, o).write(file)
            } catch (t: Exception) {
                kept = true
                src.copy(e, file)
                reason(t)
            }
        val folder = if (kept && !e.ambiguous && e.suggest == null) "修复失败" else e.folder(o)
        val saved =
            output.put(
                e,
                file,
                e.base(o) + "." + e.name.ext(),
                folder,
                "media",
                if (kept) null else e.ms,
            )
        return e.copy(
            state =
                when {
                    kept || e.ms == null -> "保留"
                    message.startsWith("部分") -> "部分完成"
                    else -> "已验证"
                },
            note = listOf(message, saved.warning).filter { it != "" }.joinToString(" · "),
            output = saved.path,
        )
    }

    private suspend fun pair(p: Entry, v: Entry, dir: File): Entry {
        require(p.kind == "P" && v.kind == "V" && v.mate == p.id)
        val still = File(dir, "source." + p.name.ext())
        val clip = File(dir, "video." + v.name.ext())
        src.copy(p, still)
        src.copy(v, clip)
        val base = p.base(o)
        val folder = p.folder(o)
        val why =
            when (o.num("mode")) {
                1 ->
                    if (p.link != "" && p.link == v.link) "标识一致 · Apple 定时轨未验证，保留原配对"
                    else "无法可靠重建 Apple 定时轨 · 保留配对"
                2 -> "仅配对归档"
                else ->
                    try {
                        require(!p.embedded && !p.ambiguous && !v.ambiguous)
                        val iso = p.name.ext() in listOf("heic", "heif", "avif")
                        require(iso || p.name.ext() in listOf("jpg", "jpeg")) { "静态格式需要转换，未进行有损转换" }
                        val info = Writer(p, o).write(still)
                        var converted = false
                        val mp4 =
                            try {
                                compatibleVideo(clip)
                                if (v.name.ext() == "mp4") clip
                                else File(dir, "track.mp4").also { remux(clip, it) }
                            } catch (err: Exception) {
                                if (!o.flag("convert") || err is CancellationException) throw err
                                require(v.duration in 250..12000) { "仅允许短视频转码" }
                                converted = true
                                File(dir, "convert.mp4").also { transcode(c, clip, it) }
                            }
                        val ext = if (iso) p.name.ext() else "jpg"
                        val result = File(dir, "motion." + ext)
                        if (iso)
                            IsoItems.motion(
                                still,
                                mp4,
                                result,
                                if (ext == "avif") "image/avif" else "image/heic",
                            )
                        else Motion.join(still, mp4, result)
                        videoFrame(result, Motion.offset(result))
                        (small { result.inputStream() } ?: error("合成图解码失败")).recycle()
                        val saved =
                            output.put(
                                p,
                                result,
                                base.removeSuffix("MP") + "MP." + ext,
                                folder,
                                "motion",
                                p.ms,
                            )
                        return p.copy(
                            state = "已验证",
                            motionUri = saved.uri,
                            note =
                                (if (converted) "已转码 H.264 · 源配对保留 · " else "动态合成 · ") +
                                    info +
                                    " " +
                                    saved.warning,
                            output = saved.path,
                        )
                    } catch (t: Exception) {
                        if (t is SecurityException || t is CancellationException) throw t
                        src.copy(p, still)
                        src.copy(v, clip)
                        "未合成 · " + reason(t)
                    }
            }
        val a = output.put(p, still, base + "." + p.name.ext(), folder, "pair")
        val b = output.put(v, clip, base + "." + v.name.ext(), folder, "pair")
        return p.copy(state = "保留", note = why, output = a.path + " | " + b.path)
    }

    private suspend fun split() {
        val p = db.get(job.target)!!
        val input = File(work, "motion")
        val still = File(work, "photo.jpg")
        val clip = File(work, "video.mp4")
        src.copy(src.motionSource(p), input)
        val iso = p.name.ext() in listOf("heic", "heif", "avif")
        if (iso) IsoItems.split(input, still, clip) else Motion.split(input, still, clip)
        videoFrame(clip)
        (small { still.inputStream() } ?: error("静态图解码失败")).recycle()
        val a =
            output.put(
                p,
                still,
                p.base(o) + "." + (if (iso) p.name.ext() else "jpg"),
                "拆分",
                "still",
            )
        val b = output.put(p, clip, p.base(o) + ".mp4", "拆分", "video")
        job = job.copy(total = 2, done = 2, ok = 2, current = a.path + " · " + b.path)
    }

    private suspend fun report() {
        val file = File(work, "report.csv")
        file.bufferedWriter().use { w ->
            w.write("\uFEFF编号,来源,原目录,文件名,大小,原始时间,目标时间,来源规则,精度,可信度,JSON编号,收藏,配对,评分,重复,相似,状态,说明,输出\n")
            db.each(allKinds) { batch ->
                tick()
                for (e in batch) {
                    w.write(
                        listOf(
                                e.id,
                                e.uri,
                                e.dir.substringAfter('|'),
                                e.name,
                                e.bytes,
                                e.original.display(o.zone),
                                e.ms.display(o.zone),
                                e.source,
                                e.precision,
                                Stamp(e.ms, e.source, e.precision).trust,
                                e.side,
                                e.favorite,
                                e.mate,
                                e.score,
                                e.duplicate,
                                e.similar,
                                e.state,
                                e.note,
                                e.output,
                            )
                            .joinToString(",") {
                                val s = it?.toString().orEmpty().replace("\"", "\"\"")
                                "\"" +
                                    (if (s.trimStart().firstOrNull() in listOf('=', '+', '-', '@'))
                                        "'"
                                    else "") +
                                    s +
                                    "\""
                            } + "\n"
                    )
                }
            }
        }
        val name = "拾光-" + job.id + ".csv"
        val rec =
            output.put(
                Entry(key = name, uri = "", name = name),
                file,
                name,
                "报告",
                "report",
                archive = true,
            )
        job = job.copy(current = rec.path)
    }
}

fun reason(t: Throwable) =
    if (t is SecurityException) "读取或写入授权失效，请重新选择位置"
    else (t.message ?: t.javaClass.simpleName).take(240)
