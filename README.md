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

## 技术说明

- Kotlin + Jetpack Compose
- 下载引擎：[youtubedl-android](https://github.com/yausername/youtubedl-android)（yt-dlp + ffmpeg，GPL-3.0）
- 保存位置用系统媒体库（MediaStore），不需要存储权限
- 下载在前台服务里进行，切到后台也不会中断

## 自己编译

```bash
gradle assembleRelease
```

需要 JDK 17、Android SDK 35。没有配置正式签名密钥时，会用仓库里的测试密钥 `keystore/ci-debug.keystore` 签名（仅供测试，官方发布的 APK 使用另外的正式密钥）。

## 许可证

GPL-3.0，见 [LICENSE](LICENSE)。
