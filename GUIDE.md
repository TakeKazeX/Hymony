# Hymony 使用与构建指南

[返回首页](README.md) · [AppFunctions](#appfunctions) · [构建](#构建)

## 常见问题

### 找不到对方？

两台设备都保持亮屏，确认蓝牙和 WLAN 已打开。把 Hymony 切回前台，检查首页有无权限提示。如果对方只响应分享过的设备，试着在 Hymony 的本机卡片里选择「所有人（10 分钟）」再搜索。

临时接收结束后，Hymony 会切回「仅分享过的设备」。没有分享记录时会关闭接收。要在后台接收，可在设置的「后台」里检查省电策略和自启动权限。

### 能和「鸿蒙星河互联」App 互传吗？

可以。两台设备连接同一 Wi-Fi，或一台连接另一台的热点。用 Hymony 接收时，把本机卡片设为「所有人（10 分钟）」，对方就会出现在列表里。

向同一网络中的 HarmonyOS 6 及以上设备发送时，30 MB 以内的内容也走局域网，更大的内容走速度更快的直连。首次通过局域网收到已信任设备的文件时会再次询问，之后可在设置里重新选择自动接收。

### 如何保留实况照片原件？

在「设置 → 收到的实况照片」里选择「不转换」或「存双份」。默认转换会把 HEIC 实况照片转成 JPEG，丢失 HDR 增益信息。发送时只处理暂存副本，原图不变。

### 为什么文件夹没有保留目录？

较旧的接收端可能只支持逐个接收文件。空文件夹不会发送，单次分享文件夹或相册最多包含 4096 个文件。发送前请为暂存副本留出足够空间。

### 如何设置自动接收？

在「设置 → 分享过的设备」里选择设备和有效期。只有设备标识和已记录的公钥都匹配时才会自动接收。公钥变化后会重新询问。

设备名称和标识可以仿冒，请核对来源。设置头像后，对方在你确认接收前就能收到头像。部分旧设备不支持文件内容的应用层加密。

### 如何更新？

在「设置 → 更新」里点「检查更新」。也可以打开「自动检查更新」，默认关闭，打开后每天最多检查一次，发现新版本时在首页提示。下载和安装都需要你确认，首次安装还要允许 Hymony 安装未知应用。

「正式版」只在版本号变化时更新，「快照版」跟随每次提交，可能不稳定。从快照版切回正式版后，会等到下一个正式版再更新。检查和下载需要能访问 GitHub。

### 提示无法获取直连地址？

通常无需 Root 或 Shizuku。先停止正在使用无线直连的投屏等功能。如果仍然提示无法获取直连地址，可在「设置 → 直连备用授权」里选择 Shizuku 或 Root。切回「不使用」后，已授予的权限需在对应管理器中撤销。

需要反馈问题时，可在「设置 → 高级 → 导出传输日志」将日志存到 `Download/Hymony`。日志包含传输时间、文件数量、大小和连接状态，公开前请先检查。

## AppFunctions

在支持 [Android AppFunctions](https://developer.android.com/ai/appfunctions) 的 Android 16 及以上设备上，获得系统授权的助手可调用以下函数。实际可用性取决于助手的接入与授权。

| 函数 | 用途 |
| --- | --- |
| `getSharingStatus` | 查询接收范围、连接问题、传输阶段、进度和排队数量。 |
| `listNearbyDevices` | 读取当前搜索结果。未搜索时，打开返回的 `openScanner` 后再查询。 |
| `prepareTextShare` | 预览要发送的文字或链接。 |
| `pickForSharing` | 选择照片和视频、相册、文件或文件夹。 |
| `requestReceiveMode` | 确认是否更改接收范围。 |

后三项返回一次性的打开操作。用户仍需在 Hymony 里选择接收设备或确认设置，助手无法代为接收文件。

<details>
<summary>用 ADB 检查注册、查询状态和打开分享预览</summary>

```sh
adb shell cmd app_function list-app-functions --package com.claudex.hymony
adb shell cmd app_function execute-app-function --package com.claudex.hymony \
  --function com.claudex.hymony.SharingFunctions#getSharingStatus --parameters '{}'
adb shell "cmd app_function execute-app-function --package com.claudex.hymony \
  --function com.claudex.hymony.SharingFunctions#prepareTextShare \
  --parameters '{\"text\":\"https://example.org\"}' --pending-intent-path property/androidAppfunctionsReturnValue"
```

</details>

## 构建

使用 JDK 21、Android SDK 37.2 和项目自带的 Gradle Wrapper，设置好 `ANDROID_HOME`。请完整克隆仓库，`versionCode` 取自 `git rev-list --count HEAD`。浅克隆先执行 `git fetch --unshallow`，源码压缩包则在 Gradle 命令后追加 `-PcommitCount=N`，将 N 替换为该版本的提交数。

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。

<details>
<summary>构建签名发布包</summary>

在本地 `local.properties` 中设置 `SIGNING_PROPERTIES`，指向仓库外的签名配置文件。配置文件需提供 `KEYSTORE_PATH`、`KEYSTORE_PASS`、`KEY_ALIAS` 和 `KEY_PASSWORD`。未配置时生成未签名包。

```sh
TZ=Asia/Singapore ./gradlew :app:assembleRelease
```

签名包位于 `app/build/outputs/apk/release/app-release.apk`。请保存对应的 `app/build/outputs/mapping/release/mapping.txt`，用于还原崩溃堆栈。

</details>

### 自动发布

推送到 `main` 后，[构建流程](.github/workflows/build.yml) 会先跑测试和 lint，再构建签名包。只改 Markdown 文档时不构建。

- **正式版**　`app/build.gradle` 里的 `versionName` 还没有对应的 `v` 标签时，自动创建标签和 Release。发新版只需改这个版本号并推送。
- **快照版**　其余提交构建为 `版本号-snapshot.提交数`，替换固定的 `snapshot` 预发布版本。发布正式版时，快照渠道也会指向同一个包。

签名信息保存在 GitHub 的 `release` 环境中，只允许 `main` 分支使用，包含 `KEYSTORE_BASE64`、`KEYSTORE_PASS`、`KEY_ALIAS` 和 `KEY_PASSWORD`。所有版本必须使用同一个签名，否则无法覆盖安装。`versionCode` 取自提交数，不要改写 `main` 的历史，否则已安装的版本可能收不到更新。
