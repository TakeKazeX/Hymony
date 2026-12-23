<div align="center">
  <img src=".github/hymony.svg" width="88" height="88" alt="">
  <h1>Hymony</h1>
  <p><strong>让 Android 手机用上鸿蒙分享</strong></p>
  <p>在 Android 14 及以上设备安装 Hymony，华为设备用系统自带的鸿蒙分享即可。</p>
  <p>
    <a href="GUIDE.md">常见问题</a> ·
    <a href="GUIDE.md#构建">从源码构建</a> ·
    <a href="https://github.com/TakeKazeX/Hymony/issues">反馈问题</a>
  </p>
</div>

## 可以传什么？

- **照片和视频**　支持整本相册互传，也能在 Android 动态照片与鸿蒙实况照片之间转换。
- **文件和文件夹**　可保留目录结构，选中多台设备时依次发送。
- **文字和链接**　从系统分享菜单选择 Hymony。收到文字可直接复制，收到链接可轻点打开。

## 第一次互传

1. **准备**　两台设备都打开蓝牙和 WLAN，保持亮屏。首次打开 Hymony 时按提示授权。
2. **接收方**　华为设备开启鸿蒙分享。用 Hymony 接收时，轻点首页顶部的本机卡片，选择「所有人（10 分钟）」。
3. **发送方**　选好内容，轻点对方的设备名称。接收方核对后确认即可。

Hymony 收到的照片和视频保存在 `DCIM/Hymony`，其他文件保存在 `Download/Hymony`。

> [!TIP]
> Android 16 及以上还可通过 [AppFunctions](GUIDE.md#appfunctions) 让已授权的助手查询传输进度、查找附近设备或准备分享。

---

Hymony 是独立的第三方客户端，与华为及其关联公司无隶属关系。感谢 [HWShare](https://gitcode.com/lqsxy/HWShare) 的协议研究。

[GPL-3.0-only](LICENSE) · [第三方声明](THIRD_PARTY_NOTICES.md)
