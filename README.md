# 拾光 · PhotoRestore

原生 Android 10+ 本地相册恢复工具，包名 `com.personal.photorestore`，版本 1.0.0。当前为测试版，三星相册、Google Photos 和外接存储兼容性待真机验证。

- [手机使用说明](GUIDE.md)
- [测试报告](TESTING.md)
- [支持范围和已知问题](COMPATIBILITY.md)

## 运行与隐私

手机端只需安装 Debug APK。无需登录、电脑、服务器或网络。应用不声明 INTERNET、MANAGE_EXTERNAL_STORAGE 或整个媒体库读取权限。通过系统文件选择器持久化用户选择的授权。源媒体只读，修复写到工作副本。系统相册、第三方文档提供方和云同步软件的行为由手机设置决定。请使用本机或直连存储，按需关闭系统相册的自动备份。

## 构建

使用支持 AGP 9.2.1 的 Android Studio，打开含 settings.gradle 的项目根目录。已验证的命令行环境使用 JDK 21、Gradle 9.4.1、Android SDK 37.0 和 Build Tools 36.0.0。Java 字节码目标 17。初次同步需下载 SDK 和依赖，手机运行不需要开发工具。

```sh
./gradlew testDebugUnitTest
./gradlew assembleDebug assembleRelease
```

测试版位于 `app/build/outputs/apk/debug/app-debug.apk`。Release 默认生成 `app/build/outputs/apk/release/app-release-unsigned.apk`。只有以下四个环境变量全部可用时才应用正式签名。

| 环境变量 | 用途 |
| --- | --- |
| RESTORE_STORE | 外部密钥库绝对路径 |
| RESTORE_STORE_PASSWORD | 密钥库口令 |
| RESTORE_ALIAS | 发布密钥别名 |
| RESTORE_KEY_PASSWORD | 发布密钥口令 |

不要将密钥库、口令或本地 SDK 路径提交到仓库。GitHub Actions 在推送、拉取请求和手动触发时编译、测试并归档产物，不自动发布。未配置发布密钥时请勿分发未签名包给普通用户。已装调试版升级时需要同一证书，改签名可能需要卸载，卸载会清除应用索引、设置和授权。

## 代码导航

| 目录或文件 | 职责 |
| --- | --- |
| app/src/main/java/com/personal/photorestore | Kotlin 主代码 |
| MainActivity、Library、Controls | Compose 界面、ViewModel、详情和任务控制 |
| Store、Repository、BatchService | Room、DataStore、Flow、扫描批次、前台执行与恢复 |
| Sources、Output | SAF、按条目读取 ZIP、MediaStore、回读与持久保存记录 |
| Dates、Match、Probe、Duplicates | 时间优先级、全局匹配、元数据、配对与重复分析 |
| Writer、Containers、Heif、IsoItems、QuickTime、Conversion | EXIF、JPEG XMP、ISO BMFF、视频时间与轨道处理 |
| app/src/test | JUnit、Robolectric 和合成测试素材 |
| app/schemas | Room 导出的初始数据库结构 |

## 技术说明

Android Gradle Plugin 内置 Kotlin，使用 Compose Material 3、Room + KSP、Coroutines、DataStore、Coil、AndroidX ExifInterface、系统 MediaExtractor / MediaMuxer / MediaMetadataRetriever、Media3 Transformer 和 Apache Commons Compress。动态照片按 [Android Motion Photo 规范](https://developer.android.com/media/platform/motion-photo-format)构建。缩略图长按后通过系统 VideoView 播放提取的视频。

图标资源中的启动图标与单色版为本项目绘制。源码目录 androidx/compose/material/icons/outlined 下为从 AndroidX Material Icons Extended 1.7.8 选取的 22 个界面图标，保留原版权声明，见 LICENSE-ANDROIDX.txt。测试素材为本地合成的彩色测试图与视频，无个人照片。

## 复核媒体样本

执行单元测试后，验证样本生成在 app/build/verification。可选的开发者脚本 `tools/verify-fixtures.sh` 使用 ffmpeg、ffprobe 和 cmp 独立检查解码、中文视频备注、位置、时间戳及往返字节一致性。此脚本只在开发环境使用。
