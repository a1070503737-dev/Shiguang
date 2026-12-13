package com.personal.photorestore

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.*
import android.widget.Toast
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.room.withTransaction
import java.time.*
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray

class RestoreModel(val app: Application) : AndroidViewModel(app) {
    val repo = (app as RestoreApp).repository
    val db = repo.db
    val prefs = app.options.stateIn(viewModelScope, SharingStarted.Eagerly, Options())
    val jobs = db.jobs().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    @OptIn(ExperimentalCoroutinesApi::class)
    val stats =
        BatchService.running
            .flatMapLatest { if (it) emptyFlow() else db.stats() }
            .conflate()
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    var tab by mutableIntStateOf(0)
    var selected by mutableLongStateOf(0)

    fun toast(s: String) = Toast.makeText(app, s, Toast.LENGTH_LONG).show()

    fun set(k: String, v: Any) {
        viewModelScope.launch { app.configure(k, v) }
    }

    fun start(type: String, id: Long = 0) {
        runCatching {
                BatchService.launch(app, type, id)
                selected = 0
                tab = 2
            }
            .onFailure { toast(reason(it)) }
    }

    fun grant(uris: List<Uri>, output: Boolean = false) {
        val sources = prefs.value.sources.toMutableSet()
        for (u in uris) runCatching {
                app.contentResolver.takePersistableUriPermission(
                    u,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        if (output) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0,
                )
                if (output) set("output", u.toString()) else sources.add(u.toString())
            }
            .onFailure { toast("无法持久授权，请选择本地目录或文件") }
        if (!output) set("sources", JSONArray(sources))
    }

    fun update(e: Entry) {
        if (BatchService.running.value) return
        viewModelScope.launch {
            repo.room.withTransaction {
                db.update(
                    e.copy(state = "", output = "", motionUri = "", note = "", duplicate = null)
                )
                e.mate
                    ?.let { db.get(it) }
                    ?.let { db.update(it.copy(state = "", output = "", note = "")) }
            }
        }
    }

    fun pair(e: Entry, id: Long?) {
        if (BatchService.running.value) return
        viewModelScope.launch {
            runCatching {
                    repo.room.withTransaction {
                        val p = db.get(e.id)!!
                        val v = id?.let { db.get(it) }
                        if (v != null)
                            require(
                                v.kind == "V" &&
                                    (v.mate == null || v.mate == p.id) &&
                                    !p.embedded &&
                                    !p.ambiguous &&
                                    !v.ambiguous
                            ) {
                                "请先解除其他配对或确认 JSON"
                            }
                        p.mate
                            ?.let { db.get(it) }
                            ?.let {
                                db.update(it.copy(mate = null, score = 0, state = "", output = ""))
                            }
                        if (v != null)
                            db.update(
                                v.copy(
                                    mate = p.id,
                                    score = pairScore(p.signal(), v.signal()),
                                    state = "",
                                    duplicate = null,
                                    output = "",
                                )
                            )
                        db.update(
                            p.copy(
                                mate = id,
                                suggest = null,
                                duplicate = null,
                                score = if (v == null) 0 else pairScore(p.signal(), v.signal()),
                                state = "",
                                output = "",
                                motionUri = "",
                                note = "",
                            )
                        )
                    }
                }
                .onFailure { toast(reason(it)) }
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { Root(this) }
    }
}

val Spacing = Arrangement.spacedBy(12.dp)
val Round = RoundedCornerShape(26.dp)
val colors
    @Composable get() = MaterialTheme.colorScheme
val type
    @Composable get() = MaterialTheme.typography

fun sizeText(bytes: Long): String {
    var d = bytes.toDouble()
    val list = listOf("B", "KB", "MB", "GB", "TB")
    var i = 0
    while (d >= 1024 && i < 4) {
        i++
        d /= 1024
    }
    return String.format(Locale.US, "%.1f %s", d, list[i])
}

@Composable
fun Root(activity: MainActivity, m: RestoreModel = viewModel()) {
    val o by m.prefs.collectAsStateWithLifecycle()
    val jobs by m.jobs.collectAsStateWithLifecycle()
    val running by BatchService.running.collectAsStateWithLifecycle()
    val dark =
        when (o.num("theme")) {
            1 -> false
            2 -> true
            else -> isSystemInDarkTheme()
        }
    val scheme =
        when {
            Build.VERSION.SDK_INT >= 31 && o.flag("dynamic") ->
                if (dark) dynamicDarkColorScheme(activity) else dynamicLightColorScheme(activity)
            dark ->
                darkColorScheme(
                    primary = Color(0xffcebaff),
                    background = Color(0xff15131a),
                    surface = Color(0xff211e29),
                    surfaceContainer = Color(0xff282430),
                    primaryContainer = Color(0xff49396b),
                )
            else ->
                lightColorScheme(
                    primary = Color(0xff67528f),
                    onPrimary = Color.White,
                    background = Color(0xfff6f4fa),
                    surface = Color.White,
                    surfaceContainer = Color(0xffefebf6),
                    primaryContainer = Color(0xffeae1fc),
                    onPrimaryContainer = Color(0xff32234a),
                )
        }
    DisposableEffect(dark) {
        val style = if (dark) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0)
        activity.enableEdgeToEdge(style, style)
        onDispose {}
    }
    val tree =
        rememberLauncherForActivityResult(OpenDocumentTree()) {
            it?.let { u -> m.grant(listOf(u)) }
        }
    val dest =
        rememberLauncherForActivityResult(OpenDocumentTree()) {
            it?.let { u -> m.grant(listOf(u), true) }
        }
    val zip = rememberLauncherForActivityResult(OpenMultipleDocuments()) { m.grant(it) }
    val permission = rememberLauncherForActivityResult(RequestPermission()) {}
    val choose = { dest.launch(null) }
    val titles = listOf("首页", "媒体库", "任务", "设置")
    val icons =
        listOf(
            Icons.Outlined.Home,
            Icons.Outlined.PhotoLibrary,
            Icons.Outlined.Checklist,
            Icons.Outlined.Settings,
        )
    BackHandler(m.selected != 0L || m.tab != 0) {
        if (m.selected != 0L) m.selected = 0 else m.tab = 0
    }
    MaterialTheme(colorScheme = scheme) {
        Scaffold(
            bottomBar = {
                if (m.selected == 0L)
                    NavigationBar(containerColor = colors.surface.copy(alpha = .95f)) {
                        titles.forEachIndexed { i, s ->
                            NavigationBarItem(
                                selected = m.tab == i,
                                onClick = { m.tab = i },
                                icon = { Icon(icons[i], s) },
                                label = { Text(s) },
                            )
                        }
                    }
            }
        ) { insets ->
            Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
                Box(Modifier.widthIn(max = 920.dp).fillMaxSize()) {
                    AnimatedContent(
                        targetState = if (m.selected != 0L) 4 else m.tab,
                        label = "切换页面",
                    ) { page ->
                        when (page) {
                            0 ->
                                Home(
                                    m,
                                    o,
                                    jobs,
                                    running,
                                    { tree.launch(null) },
                                    choose,
                                    {
                                        zip.launch(
                                            arrayOf(
                                                "application/zip",
                                                "application/x-zip-compressed",
                                            )
                                        )
                                    },
                                ) {
                                    if (Build.VERSION.SDK_INT >= 33)
                                        permission.launch(
                                            android.Manifest.permission.POST_NOTIFICATIONS
                                        )
                                    m.start("扫描")
                                }
                            1 -> Library(m)
                            2 -> Jobs(m, jobs, running)
                            3 -> Settings(m, o, running, choose)
                            4 -> if (m.selected != 0L) Detail(m, o, m.selected, running)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun Title(s: String, sub: String = "") {
    Column(Modifier.padding(start = 5.dp, top = 18.dp, bottom = 10.dp)) {
        Text(s, style = type.displaySmall, fontWeight = FontWeight.Bold)
        if (sub != "")
            Text(
                sub,
                style = type.bodyMedium,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(top = 5.dp),
            )
    }
}

@Composable
fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = Round, color = colors.surface, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(17.dp), verticalArrangement = Spacing, content = content)
    }
}

@Composable
fun Action(
    icon: ImageVector,
    title: String,
    sub: String = "",
    enabled: Boolean = true,
    click: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = click)
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Spacing,
    ) {
        Box(
            Modifier.size(44.dp).background(colors.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = colors.onPrimaryContainer)
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = type.titleMedium, fontWeight = FontWeight.SemiBold)
            if (sub != "")
                Text(
                    sub,
                    color = colors.onSurfaceVariant,
                    style = type.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
        }
        if (enabled) Icon(Icons.Outlined.ChevronRight, null, tint = colors.outline)
    }
}

@Composable
fun Screen(content: LazyListScope.() -> Unit) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(18.dp, 14.dp, 18.dp, 34.dp),
        verticalArrangement = Spacing,
        content = content,
    )
}

fun label(s: String) =
    if (s == "") "Pictures / 拾光  ·  视频存入 Movies" else Uri.decode(s.substringAfterLast('/'))

@Composable
fun Home(
    m: RestoreModel,
    o: Options,
    jobs: List<Job>,
    running: Boolean,
    tree: () -> Unit,
    choose: () -> Unit,
    zip: () -> Unit,
    scan: () -> Unit,
) {
    val s by m.stats.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf("") }
    val lastScan = jobs.firstOrNull { it.type == "扫描" }
    val prior = lastScan?.let { Options(it.options) }
    val ready =
        lastScan?.status == "已完成" &&
            prior != null &&
            prior.sources == o.sources &&
            prior.rules == o.rules &&
            prior.flag("duplicates", true) == o.flag("duplicates", true)
    if (confirm != "")
        AlertDialog(
            onDismissRequest = { confirm = "" },
            title = { Text(if (confirm == "扫描") "重新建立索引？" else "开始本地修复？") },
            text = {
                Text(
                    if (confirm == "扫描") "将替换当前索引、手动选择与未完成的处理计划。源文件和已输出的副本不受影响。"
                    else "源文件保持只读。待确认和不兼容的文件保留副本，JSON、XMP 和报告另存至下载目录。请先确认目标位置与可用空间。"
                )
            },
            confirmButton = {
                TextButton({
                    if (confirm == "扫描") scan() else m.start("修复")
                    confirm = ""
                }) {
                    Text("继续")
                }
            },
            dismissButton = { TextButton({ confirm = "" }) { Text("返回") } },
        )
    Screen {
        item { Title("拾光", "PhotoRestore   /   让照片回到拍摄的那一天") }
        item {
            Panel {
                Action(
                    Icons.Outlined.CreateNewFolder,
                    "选择源文件夹",
                    if (o.sources.isEmpty()) "可添加多个 Takeout 分卷"
                    else "已选择 " + o.sources.size + " 个来源",
                    !running,
                    tree,
                )
                o.sources.forEach { uri ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label(uri), Modifier.weight(1f), maxLines = 2, style = type.bodySmall)
                        IconButton(
                            { m.set("sources", JSONArray(o.sources - uri)) },
                            enabled = !running,
                        ) {
                            Icon(Icons.Outlined.Close, "移除来源")
                        }
                    }
                }
                OutlinedButton(zip, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.Archive, null)
                    Text("  添加 ZIP 压缩包")
                }
                HorizontalDivider(color = colors.outlineVariant)
                Action(
                    Icons.Outlined.DriveFolderUpload,
                    "选择输出文件夹",
                    label(o.output),
                    !running,
                    choose,
                )
                Button(
                    { if (lastScan != null) confirm = "扫描" else scan() },
                    Modifier.fillMaxWidth().height(54.dp),
                    enabled = o.sources.isNotEmpty() && !running,
                ) {
                    Icon(Icons.Outlined.DocumentScanner, null)
                    Text("  开始扫描")
                }
            }
        }
        if (running)
            item {
                Panel {
                    Action(
                        Icons.Outlined.PendingActions,
                        "查看进行中的任务",
                        jobs.firstOrNull()?.current.orEmpty(),
                    ) {
                        m.tab = 2
                    }
                }
            }
        if (s != null && (s!!.photos + s!!.videos + s!!.json > 0 || ready))
            item {
                val n = s!!
                Panel {
                    Text(
                        if (ready) "扫描结果" else "当前索引 · 需完成扫描",
                        style = type.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    val data =
                        listOf(
                            "照片" to n.photos,
                            "视频" to n.videos,
                            "JSON" to n.json,
                            "已匹配" to n.matched,
                            "待校时" to n.changes,
                            "实况" to n.motion,
                            "完全重复" to n.duplicates,
                            "待确认" to n.review,
                            "预计占用" to sizeText(n.size),
                        )
                    data.chunked(3).forEach { row ->
                        Row {
                            row.forEach { (k, v) ->
                                Column(Modifier.weight(1f).padding(vertical = 5.dp)) {
                                    Text(
                                        v.toString(),
                                        style = type.titleLarge,
                                        color = colors.primary,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    Text(
                                        k,
                                        style = type.labelMedium,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    if (n.copied + n.failed > 0)
                        Text("原样保留 " + n.copied + " 项  ·  失败 " + n.failed + " 项")
                    if (n.review > 0) Text("存在不确定的关联，请先到媒体库检查。", color = colors.error)
                    FilledTonalButton({ m.tab = 1 }, Modifier.fillMaxWidth()) { Text("检查媒体与匹配") }
                    Button(
                        { confirm = "修复" },
                        Modifier.fillMaxWidth().height(56.dp),
                        enabled = ready && !running && n.photos + n.videos > 0,
                    ) {
                        Icon(Icons.Outlined.AutoFixHigh, null)
                        Text("  一键修复")
                    }
                }
            }
        item {
            Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Lock, null, Modifier.size(16.dp), tint = colors.primary)
                Text("  仅在本机处理  ·  不改动源文件", style = type.bodySmall)
            }
        }
    }
}
