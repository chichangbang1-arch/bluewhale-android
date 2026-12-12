# 蓝鲸视频下载器 · 安卓版（测试版）

把刷到的视频存进手机。粘贴链接，或在其他 App 里点「分享」→ 选「蓝鲸」，视频会保存到手机的 **下载/BlueWhale** 文件夹。

- 官网：<https://brucetools.com/bluewhale/>
- 电脑版（Windows / Mac）：同一个官网下载
- 系统要求：Android 10 及以上
- 免费、开源（GPL-3.0）

## 下载

到本仓库的 [Releases](../../releases) 页面下载 APK：

| 文件 | 适合 |
|---|---|
| `…-arm64-v8a.apk` | 绝大多数近几年的手机（推荐） |
| `…-armeabi-v7a.apk` | 较老的 32 位手机 |
| `…-universal.apk` | 不确定选哪个时用这个（体积最大） |

安装时手机可能提示「未知来源」，在设置里允许本次安装即可。请只从官网或本页下载，并核对发布说明里的 SHA-256。

## 目前能下载

直接视频链接、TikTok、YouTube、B站、抖音等（取决于平台当时的限制）。这是测试版，遇到下载不了的链接，欢迎在 Issues 里反馈。

## App 内更新（0.1.2 起）

打开 App 时每天检查一次 `https://brucetools.com/bluewhale/latest-android.json`（失败时用 GitHub Release 里的同名文件），有新版就提示；点「更新」在 App 内下载对应 CPU 的安装包，核对大小和 SHA-256 后打开系统安装界面。安卓规定这一步要你自己点「安装」，第一次还要允许蓝鲸「安装未知应用」。新版必须和旧版签名相同才能装上。「更多」→「检查 App 更新」可以手动检查。代码见 `Updater.kt`。

## 压缩 / 转换（0.1.3 起）

下载完成的任务点「压缩/转换」，或在「更多」里选「压缩/转换手机里的视频」挑任意视频：

- 压缩：发微信（25 MB 以内，自动算码率）/ 清晰优先（最高 1080p）/ 最小体积（720p）
- 转 MP4（H.264 + AAC；本来就是这种编码的只换封装）
- 提取音频：MP3 或 M4A
- 裁剪片段：填开始、结束时间；尽量不重新编码，切点不准时自动精确裁剪

用的是下载内核自带的 ffmpeg（libx264 / libmp3lame / aac），手机上是软件编码，压缩会比电脑慢。结果存到“下载/BlueWhale”，原文件不动；取消或失败不会留下半成品；压缩后没变小就不保存。

## 匿名使用统计

为了知道有多少人在用，App 每天最多发一次匿名统计到 `https://feedback.brucetools.com/v1/ping`，内容只有：首次运行时随机生成的编号、软件名、版本号、安卓大版本（如 Android 13）。不发任何下载记录、链接、文件名或账号信息，服务器不存 IP。右上角「更多」→「匿名使用统计」可以关闭。代码见 `Stats.kt`。

## 技术说明

- Kotlin + Jetpack Compose
- 下载引擎：[youtubedl-android](https://github.com/yausername/youtubedl-android)（yt-dlp + ffmpeg，GPL-3.0）
- B站：后台用不显示的 WebView 打开一次视频页，过完网站校验拿到 Cookie 再交给 yt-dlp（见 `Bili.kt`）
- 保存位置用系统媒体库（MediaStore），不需要存储权限
- 下载在前台服务里进行，切到后台也不会中断

## 自己编译

```bash
gradle assembleRelease
```

需要 JDK 17、Android SDK 35。没有配置正式签名密钥时，会用仓库里的测试密钥 `keystore/ci-debug.keystore` 签名（仅供测试，官方发布的 APK 使用另外的正式密钥）。

## 许可证

GPL-3.0，见 [LICENSE](LICENSE)。
