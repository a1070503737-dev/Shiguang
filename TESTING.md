# 拾光 1.0.0 测试报告

执行日期为 2026-12-13 UTC。环境为 Linux x86_64、JDK 21、Gradle Wrapper 9.4.1、AGP 9.2.1、SDK 37.0、Build Tools 36.0.0。测试使用生成的媒体与 Robolectric API 35。

## 执行结果

| 项目 | 结果 |
| --- | --- |
| JUnit CoreTest | 27 项通过 |
| AndroidRuntimeTest | 3 项通过 |
| PipelineTest | 1 项通过 |
| 合计 | 31 项通过，0 失败，0 跳过 |
| Debug APK | 已编译，apksigner 验证 v2 签名，zipalign -P 16 通过 |
| Release APK | 未签名构建成功，lintVitalRelease 和 zipalign -P 16 通过。未提供正式密钥 |
| 清单 | 包名 com.personal.photorestore，版本 1.0.0，最低 API 29，目标 API 37，没有联网或全盘读取权限 |
| 独立媒体复核 | tools/verify-fixtures.sh 通过，9 个输出均可由 FFmpeg 解码 |

## 关键证据

- 样本图片实际写入 2023-12-25 18:30:25.123 和 +08:00。首次回读发现中文被序列化成问号，已改成 XML 数字字符引用，重跑后通过 XML 文本、时间、GPS、海拔和 JPEG 压缩数据校验。
- ffprobe 读取修复后的视频创建时间为 2023-12-25T10:30:25.000000Z，对应上海时间 18:30:25。位置字段为 +31.23040+121.47370+3.50/，视频备注为“公园”。
- 320 × 240 的 H.264 测试视频共 40 帧。JPEG 与 AVIF 动态照片中提取的 MP4 均逐字节等于输入，SHA-256 为 50a497a3cc8d98a71e54aa188efa60dbb627f084eb973a040b88f25f3106b5e6。拆分后 AVIF 与原始 AVIF 字节一致。
- 可复现指令为 `./gradlew testDebugUnitTest` 与 `tools/verify-fixtures.sh`。原始测试结果在 app/build/test-results/testDebugUnitTest，开发者可查看 app/build/reports/tests/testDebugUnitTest/index.html。

## 覆盖范围

| 测试层 | 覆盖场景 |
| --- | --- |
| CoreTest | 完整文件名、supplemental-metadata、编号错位、中文、标题与歧义，缺失和损坏 JSON，创建时间只供参考，文件名与多级目录时间，非法日期、EXIF 优先级、UTC 偏移 |
| CoreTest | 短片配对证据与一对一冲突，JPEG XMP 与 AVIF mpvd 合成和拆分，已嵌入媒体防二次合成、截断检测，MP4 头时间改写、位置与备注 |
| CoreTest | SHA-256 与感知哈希、空间判断、授权判断、断点记录复用、重名编号、路径清理、5 万条索引构建与跨目录查找 |
| AndroidRuntimeTest | Robolectric API 35 启动 Activity，Room 建表与写入 288 行，保存 128 条进度后继续，真实 JPEG 的 EXIF、毫秒、UTC+8、GPS、海拔、中文 XMP 回读 |
| PipelineTest | 两个真实 ZIP 分放图片和边车，通过文件支持的测试 ContentProvider 运行扫描、修复和归档，核验源 ZIP 未被修改、EXIF、目录、IS_PENDING、JSON 与 CSV |

## 方法与边界

测试图片、视频和坐标均为生成的测试数据。Robolectric 使用 Android 框架的 JVM 测试环境与原生图形模式，测试 ContentProvider 模拟存储与媒体集合。没有连接手机或运行完整 Android 系统模拟器。自动化检查授权和空间判断逻辑，未通过拔盘、填满存储、强制终止进程或持续运行数小时验证系统行为。5 万项仅为匹配索引测试，不能外推为 5 万张真实照片的处理性能。

尚未实测真实三星 SEF、Apple Live Photo 定时轨、HEIC / MOV 设备样本、Android 硬件转码、USB 硬盘、系统媒体扫描、各品牌后台限制和长按播放。三星 Galaxy S26 Ultra、One UI、Google Photos、Android 16 及之后系统、国产设备和平板均待真机验证。参见 [兼容性说明](COMPATIBILITY.md)。

## 真机复验清单

1. 用随附示例包做一次完整恢复，核对两个时间点、中文描述、经纬度和动态播放。检查系统图库的拍摄日期和长按动作。
2. 用自有 HEIC/MOV、HDR、已有动态照片、编辑版、损坏文件和分卷重名样本复查配对与回退。验证源内容 SHA-256 未变。
3. 切换到后台，测试低电量、过热、失去授权、外盘断开与恢复。重启进程后继续并核对无重复可见输出。
4. 用独立目的地分批增大数量，记录峰值内存、温度、文件吞吐、索引耗时与失败报告。
