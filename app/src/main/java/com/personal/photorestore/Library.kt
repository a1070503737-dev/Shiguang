package com.personal.photorestore

import android.net.Uri
import android.widget.VideoView
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.decode.VideoFrameDecoder
import coil.request.ImageRequest
import java.io.File
import java.time.*
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private val decodeGate = Semaphore(2)

@Composable
fun Preview(m: RestoreModel, e: Entry, large: Boolean = false) {
    val c = LocalContext.current
    val model by
        produceState<Any?>(null, e.key, large) {
            value =
                if (e.zip == "") Uri.parse(e.uri)
                else
                    withContext(Dispatchers.IO) {
                        decodeGate.withPermit {
                            runCatching {
                                    Sources(c).use { src ->
                                        if (e.kind == "P") small { src.open(e) }
                                        else {
                                            val tmp =
                                                File.createTempFile("thumb", ".video", c.cacheDir)
                                            try {
                                                src.copy(e, tmp)
                                                retriever { r ->
                                                    r.setDataSource(tmp.path)
                                                    r.getScaledFrameAtTime(
                                                        0,
                                                        android.media.MediaMetadataRetriever
                                                            .OPTION_CLOSEST_SYNC,
                                                        256,
                                                        256,
                                                    )
                                                }
                                            } finally {
                                                tmp.delete()
                                            }
                                        }
                                    }
                                }
                                .getOrNull()
                        }
                    }
        }
    val request =
        remember(model) {
            ImageRequest.Builder(c)
                .data(model)
                .apply {
                    if (e.kind == "V" && model is Uri) decoderFactory(VideoFrameDecoder.Factory())
                }
                .size(if (large) 1440 else 320)
                .build()
        }
    Box(
        Modifier.fillMaxSize().background(colors.surfaceContainer),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (e.kind == "V") Icons.Outlined.Videocam else Icons.Outlined.Photo,
            null,
            tint = colors.outline,
        )
        AsyncImage(
            request,
            e.name,
            Modifier.fillMaxSize(),
            contentScale = if (large) ContentScale.Fit else ContentScale.Crop,
        )
        if (e.embedded || e.mate != null || e.kind == "V")
            Icon(
                if (e.embedded || e.mate != null) Icons.Outlined.MotionPhotosOn
                else Icons.Outlined.PlayArrow,
                "动态",
                Modifier.align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(28.dp)
                    .background(Color.Black.copy(.48f), CircleShape)
                    .padding(4.dp),
                tint = Color.White,
            )
        if (e.ambiguous || e.suggest != null || e.state == "失败")
            Text(
                "!",
                Modifier.align(Alignment.BottomStart)
                    .padding(6.dp)
                    .background(colors.error, CircleShape)
                    .padding(horizontal = 8.dp),
                color = colors.onError,
            )
    }
}

@Composable
fun Library(m: RestoreModel) {
    var filter by rememberSaveable { mutableIntStateOf(0) }
    val ids by remember(filter) { m.db.library(filter) }.collectAsStateWithLifecycle(emptyList())
    Column(Modifier.padding(horizontal = 12.dp)) {
        Title("媒体库", ids.size.toString() + " 项")
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(listOf("全部", "照片", "视频", "实况照片", "重复文件", "时间未知", "待确认", "失败")) { i, t ->
                FilterChip(filter == i, { filter = i }, { Text(t) })
            }
        }
        if (ids.isEmpty())
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("这里还没有媒体", color = colors.outline)
            }
        LazyVerticalGrid(
            GridCells.Adaptive(100.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(ids.size, key = { ids[it] }) { i ->
                val id = ids[i]
                val e by produceState<Entry?>(null, id, ids) { value = m.db.get(id) }
                Box(
                    Modifier.aspectRatio(1f).clip(RoundedCornerShape(12.dp)).clickable {
                        m.selected = id
                    }
                ) {
                    e?.let { Preview(m, it) }
                }
            }
        }
    }
}

@Composable
fun Detail(m: RestoreModel, o: Options, id: Long, running: Boolean) {
    val item by remember(id) { m.db.observe(id) }.collectAsStateWithLifecycle(null)
    val e = item ?: return
    val other by
        produceState<Entry?>(null, e) { value = (e.mate ?: e.suggest)?.let { m.db.get(it) } }
    val side by produceState<Entry?>(null, e) { value = e.side?.let { m.db.get(it) } }
    var dialog by remember(id) { mutableStateOf("") }
    val playable = e.kind == "V" || e.embedded || e.mate != null || e.motionUri != ""
    if (dialog != "") EditDialog(m, o, e, dialog) { dialog = "" }
    Screen {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton({ m.selected = 0 }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回") }
                Text(
                    e.name,
                    style = type.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        item {
            var play by remember { mutableStateOf(false) }
            Box(
                Modifier.fillMaxWidth().height(330.dp).clip(Round).pointerInput(e, playable) {
                    if (playable)
                        detectTapGestures(
                            onLongPress = { play = true },
                            onPress = {
                                try {
                                    tryAwaitRelease()
                                } finally {
                                    play = false
                                }
                            },
                        )
                }
            ) {
                Preview(m, e, true)
                if (play) Playback(m, e, other)
            }
            if (playable)
                Text("长按播放，松开返回照片", style = type.labelMedium, modifier = Modifier.padding(8.dp))
        }
        item {
            Panel {
                Text(e.ms.display(o.zone), style = type.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    e.source +
                        " · " +
                        e.precision +
                        " · 可信度" +
                        Stamp(e.ms, e.source, e.precision).trust +
                        " · " +
                        o.zone.id,
                    color = colors.primary,
                )
                Text("原始时间  " + e.original.display(o.zone))
                Text(
                    "位置  " +
                        if (e.lat != null) "${e.lat}, ${e.lon}  海拔 " + (e.alt ?: "未知")
                        else "无 JSON 坐标"
                )
                Text("JSON  " + (side?.name ?: if (e.ambiguous) "需要确认" else "未匹配"))
                e.created?.let { Text("创建时间（参考）  " + it.display(o.zone)) }
                if (e.description != "") Text(e.description)
                if (e.favorite) Text("★  Google 相册收藏")
                Text(sizeText(e.bytes) + "   ·   " + e.width + " × " + e.height + "   " + e.variant)
                Text(e.dir.substringAfter('|'), style = type.bodySmall)
                Text(
                    "动态照片  " +
                        when {
                            e.embedded -> "已内嵌"
                            e.mate != null -> "已关联 "
                            e.suggest != null -> "候选 "
                            else -> "未关联"
                        } +
                        (other?.name.orEmpty()) +
                        (if (e.score > 0) " · 评分 " + e.score else "")
                )
                if (e.state != "" || e.note != "")
                    Text(e.state + "  " + e.note + "\n" + e.output, color = colors.primary)
                (e.duplicate ?: e.similar)?.let { ref ->
                    TextButton({ m.selected = ref }) { Text("查看对比文件 #" + ref) }
                }
            }
        }
        if (!running)
            item {
                Panel {
                    Action(Icons.Outlined.EditCalendar, "修改拍摄时间") { dialog = "时间" }
                    Action(Icons.Outlined.Description, "重新选择 JSON") { dialog = "J" }
                    if (e.kind == "P" && !e.embedded) {
                        if (e.suggest != null) Button({ m.pair(e, e.suggest) }) { Text("确认候选配对") }
                        Action(Icons.Outlined.VideoLibrary, "手动配对视频") { dialog = "V" }
                        if (e.mate != null || e.suggest != null)
                            TextButton({ m.pair(e, null) }) { Text("解除配对 / 忽略候选") }
                    }
                    if (e.kind == "V" && e.mate != null)
                        TextButton({ m.selected = e.mate }) { Text("查看配对照片") }
                    if (e.embedded || e.motionUri != "")
                        Action(Icons.Outlined.VideoLibrary, "拆分到新副本") { m.start("拆分", e.id) }
                }
            }
    }
}

@Composable
private fun EditDialog(m: RestoreModel, o: Options, e: Entry, which: String, close: () -> Unit) {
    val time = which == "时间"
    var text by remember {
        mutableStateOf(
            if (time && e.ms != null) e.ms.display(o.zone)
            else if (!time) e.name.stem().take(14) else ""
        )
    }
    val list by
        produceState(emptyList<Entry>(), text) {
            if (!time) {
                delay(160)
                value = m.db.search(which, text)
            }
        }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (time) "修改拍摄时间" else if (which == "J") "选择 JSON" else "选择视频") },
        text = {
            Column {
                OutlinedTextField(
                    text,
                    { text = it },
                    label = { Text(if (time) "yyyy-MM-dd HH:mm:ss" else "搜索文件名") },
                )
                if (!time)
                    LazyColumn(Modifier.heightIn(max = 340.dp)) {
                        items(list, key = { it.id }) { x ->
                            Column(
                                Modifier.fillMaxWidth()
                                    .clickable {
                                        if (which == "J") {
                                            if (x.note != "") {
                                                m.toast(x.note)
                                                return@clickable
                                            }
                                            m.update(e.applyMeta(x, o.rules))
                                        } else m.pair(e, x.id)
                                        close()
                                    }
                                    .padding(vertical = 10.dp)
                            ) {
                                Text(x.name, fontWeight = FontWeight.Bold)
                                Text(
                                    x.dir.substringAfter('|') +
                                        " · " +
                                        (x.taken ?: x.ms).display(o.zone),
                                    style = type.bodySmall,
                                )
                            }
                        }
                    }
            }
        },
        confirmButton = {
            if (time)
                TextButton({
                    runCatching {
                            val dt =
                                LocalDateTime.parse(
                                    text,
                                    DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
                                        .withResolverStyle(java.time.format.ResolverStyle.STRICT),
                                )
                            val stamp =
                                ZonedDateTime.ofStrict(
                                        dt,
                                        o.zone.rules.getValidOffsets(dt).first(),
                                        o.zone,
                                    )
                                    .toInstant()
                                    .toEpochMilli()
                            m.update(
                                e.copy(
                                    ms = stamp,
                                    source = MANUAL,
                                    precision = "秒",
                                    ambiguous = false,
                                )
                            )
                            close()
                        }
                        .onFailure { m.toast("请输入有效日期与时间") }
                }) {
                    Text("保存")
                }
            if (which == "J")
                TextButton({
                    m.update(e.applyMeta(null, o.rules))
                    close()
                }) {
                    Text("不使用 JSON")
                }
        },
        dismissButton = { TextButton(close) { Text("取消") } },
    )
}

fun Sources.motionSource(e: Entry) =
    if (e.motionUri != "") e.copy(uri = e.motionUri, zip = "", bytes = 0) else e

@Composable
private fun Playback(m: RestoreModel, e: Entry, other: Entry?) {
    val c = LocalContext.current
    var file by remember { mutableStateOf<File?>(null) }
    var error by remember { mutableStateOf("") }
    val path = remember { File(c.cacheDir, "preview/" + java.util.UUID.randomUUID()) }
    LaunchedEffect(e, other) {
        runCatching {
                withContext(Dispatchers.IO) {
                    path.mkdirs()
                    Sources(c).use { src ->
                        val out = File(path, "clip.mp4")
                        when {
                            e.embedded || e.motionUri != "" -> {
                                val input = File(path, "input")
                                src.copy(src.motionSource(e), input)
                                Motion.extract(input, out)
                            }
                            e.kind == "V" -> src.copy(e, out)
                            other != null -> src.copy(other, out)
                            else -> error("正在查找视频")
                        }
                        out
                    }
                }
            }
            .onSuccess { file = it }
            .onFailure { error = reason(it) }
    }
    DisposableEffect(path) { onDispose { path.deleteRecursively() } }
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        val f = file
        if (error != "") Text(error, color = Color.White)
        else if (f == null) CircularProgressIndicator()
        else
            AndroidView(
                factory = { context ->
                    VideoView(context).apply {
                        setOnErrorListener { _, _, _ ->
                            error = "无法播放此视频"
                            true
                        }
                        setOnPreparedListener {
                            it.isLooping = true
                            start()
                        }
                        setVideoPath(f.path)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
    }
}
