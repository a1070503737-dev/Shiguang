package com.personal.photorestore

import android.content.Intent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.time.*
import java.util.Locale
import kotlinx.coroutines.*

@Composable
fun Jobs(m: RestoreModel, jobs: List<Job>, running: Boolean) {
    val stats by m.stats.collectAsStateWithLifecycle()
    val c = LocalContext.current
    Screen {
        item { Title("任务", "处理中断后，可从上次保存的位置继续") }
        if (jobs.isEmpty()) item { Panel { Text("还没有任务。先在首页添加导出文件并扫描。") } }
        itemsIndexed(jobs, key = { _, j -> j.id }) { i, j ->
            val live = running && i == 0
            val paused = i == 0 && !running && j.status in listOf("已中断", "已暂停", "运行中")
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        j.type,
                        Modifier.weight(1f),
                        style = type.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        if (paused && j.status == "运行中") "等待恢复" else j.status,
                        color = colors.primary,
                    )
                }
                Text(
                    j.id.display(ZoneId.systemDefault()) + "  ·  " + j.current,
                    style = type.bodySmall,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
                if (j.total > 0)
                    LinearProgressIndicator(
                        { (j.done.toFloat() / j.total).coerceIn(0f, 1f) },
                        Modifier.fillMaxWidth(),
                    )
                else if (live) LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(
                    "已处理 " +
                        j.done +
                        " / " +
                        (j.total.takeIf { it > 0 } ?: "…") +
                        "   成功 " +
                        j.ok +
                        "   失败 " +
                        j.errors
                )
                if (j.type in listOf("修复", "重试"))
                    Text(
                        "保留或部分完成 " + (j.done - j.errors - j.ok).coerceAtLeast(0),
                        style = type.bodySmall,
                    )
                if (j.elapsed > 0 && j.done > 0) {
                    val speed = j.done * 1000.0 / j.elapsed
                    Text(
                        String.format(
                            Locale.CHINA,
                            "%.1f 项/秒  ·  用时 %d 秒",
                            speed,
                            j.elapsed / 1000,
                        ) +
                            if (live && j.total > j.done)
                                "  ·  约剩 " + ((j.total - j.done) / speed).toLong() + " 秒"
                            else "",
                        style = type.labelMedium,
                    )
                }
                if (live)
                    Row(horizontalArrangement = Spacing) {
                        FilledTonalButton({ m.repo.command = "用户暂停" }) { Text("暂停") }
                        OutlinedButton({ m.repo.command = "取消" }) { Text("取消") }
                    }
                if (paused) Button({ m.start("继续") }) { Text("继续") }
                if (i == 0 && !running && (stats?.failed ?: 0) > 0)
                    OutlinedButton({ m.start("重试") }) { Text("重试失败项") }
                if (i == 0 && !running && j.status == "已完成") {
                    Action(Icons.Outlined.Collections, "打开系统相册", "自选目录可能需等待扫描") {
                        runCatching {
                                c.startActivity(
                                    Intent(Intent.ACTION_MAIN)
                                        .addCategory(Intent.CATEGORY_APP_GALLERY)
                                )
                            }
                            .recoverCatching {
                                c.startActivity(
                                    Intent(
                                        Intent.ACTION_VIEW,
                                        android.provider.MediaStore.Images.Media
                                            .EXTERNAL_CONTENT_URI,
                                    )
                                )
                            }
                            .onFailure { m.toast("未找到可打开的相册") }
                    }
                }
            }
        }
    }
}

@Composable
fun Select(
    m: RestoreModel,
    o: Options,
    key: String,
    title: String,
    choices: List<String>,
    default: Int = 0,
    enabled: Boolean = true,
) {
    var open by remember { mutableStateOf(false) }
    val current = o.num(key, default)
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = enabled) { open = true }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f))
        Text(choices[current], color = colors.primary)
        Icon(Icons.Outlined.ExpandMore, null)
    }
    if (open)
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            confirmButton = {},
            text = {
                LazyColumn {
                    items(choices.size) { i ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                m.set(key, i)
                                open = false
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                i == current,
                                {
                                    m.set(key, i)
                                    open = false
                                },
                            )
                            Text(choices[i])
                        }
                    }
                }
            },
        )
}

@Composable
fun Toggle(
    m: RestoreModel,
    o: Options,
    key: String,
    title: String,
    default: Boolean = false,
    enabled: Boolean = true,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Switch(o.flag(key, default), { m.set(key, it) }, enabled = enabled)
    }
}

@Composable
fun Settings(m: RestoreModel, o: Options, running: Boolean, choose: () -> Unit) {
    var zone by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    if (zone) {
        var text by remember { mutableStateOf(o.zone.id) }
        AlertDialog(
            onDismissRequest = { zone = false },
            title = { Text("默认时区") },
            text = {
                Column {
                    OutlinedTextField(text, { text = it }, label = { Text("地区 ID 或 UTC 偏移") })
                    TextButton({ text = ZoneId.systemDefault().id }) { Text("设备时区") }
                    TextButton({ text = "Asia/Shanghai" }) { Text("上海 · UTC+8") }
                }
            },
            confirmButton = {
                TextButton({
                    runCatching { ZoneId.of(text.trim()) }
                        .onSuccess {
                            m.set("zone", it.id)
                            zone = false
                        }
                        .onFailure { m.toast("时区无效") }
                }) {
                    Text("保存")
                }
            },
        )
    }
    Screen {
        item { Title("设置", "时间规则和识别选项更改后，需重新扫描") }
        item {
            Panel {
                Action(Icons.Outlined.Folder, "输出位置", label(o.output), !running, choose)
                if (o.output != "")
                    TextButton({ m.set("output", "") }, enabled = !running) { Text("恢复系统相册目录") }
                Select(
                    m,
                    o,
                    "group",
                    "相册整理",
                    listOf("年月", "原始目录", "年份", "年月日", "同一相册"),
                    enabled = !running,
                )
                Select(
                    m,
                    o,
                    "rename",
                    "命名规则",
                    listOf("原始文件名", "20231225_183025", "2023-12-25_18-30-25", "时间加原名"),
                    enabled = !running,
                )
                Toggle(m, o, "duplicates", "识别重复与相似照片", true, !running)
            }
        }
        item {
            Panel {
                Text("拍摄时间", style = type.titleLarge)
                Text(
                    "Google JSON → 原始元数据 → 文件名 → 文件夹 → 未知",
                    style = type.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
                Action(Icons.Outlined.Schedule, "默认时区", o.zone.id, !running) { zone = true }
                Select(m, o, "hour", "补全时刻", (0..23).map { "$it 时" }, 12, !running)
                Select(
                    m,
                    o,
                    "month",
                    "缺失月份",
                    (0..12).map { if (it == 0) "不推算" else "$it 月" },
                    1,
                    !running,
                )
                Select(
                    m,
                    o,
                    "day",
                    "缺失日期",
                    (0..28).map { if (it == 0) "不推算" else "$it 日" },
                    1,
                    !running,
                )
                Toggle(m, o, "gps", "恢复 GPS", true, !running)
                Toggle(m, o, "desc", "恢复照片描述", true, !running)
            }
        }
        item {
            Panel {
                Text("动态照片", style = type.titleLarge)
                Select(
                    m,
                    o,
                    "mode",
                    "输出格式",
                    listOf("Android 动态照片", "Apple 原配对保留", "仅配对归档"),
                    enabled = !running,
                )
                Toggle(m, o, "convert", "允许短视频有损转码至 H.264 / AAC", false, !running)
                Text(
                    "默认关闭。开启后仅对无法直接封装的短视频尝试转码，保留源文件。三星 SEF 写入未启用，One UI 与 Google Photos 识别待真机验证。",
                    style = type.bodySmall,
                )
            }
        }
        item {
            Panel {
                Select(m, o, "theme", "主题", listOf("跟随系统", "浅色", "深色"))
                Toggle(m, o, "dynamic", "系统动态取色（Android 12+）")
                Select(m, o, "workers", "扫描并发", listOf("省电 · 单线程", "1", "2", "3"), 2, !running)
                Toggle(m, o, "charge", "仅充电时处理", false, !running)
                Action(Icons.Outlined.CleaningServices, "清理临时缓存", "保留索引与历史记录", !running) {
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            listOf("process", "preview", "image_cache").forEach {
                                File(m.app.cacheDir, it).deleteRecursively()
                            }
                        }
                        m.toast("已清理临时文件")
                    }
                }
                Action(Icons.Outlined.FileDownload, "导出处理报告", "Download / 拾光归档 / 报告", !running) {
                    m.start("导出报告")
                }
            }
        }
        item {
            Panel {
                Text("拾光  ·  PhotoRestore  1.0.0", fontWeight = FontWeight.Bold)
                Text("本地测试版。无联网权限，源文件只读。报告和边车文件含个人信息，请妥善保管。", style = type.bodySmall)
            }
        }
    }
}
