# 点读助手（Android）

Kotlin / AndroidX 应用，最低支持 Android 7.0（API 24）。先使用无障碍节点读取文字；只有节点文字为空时才获取屏幕帧并执行本机离线 OCR。

## 功能与系统版本

- API 24+：无障碍点击事件、节点文字遍历、系统中文 TTS，以及本地 Tesseract `chi_sim` OCR 引擎。
- API 24–29（Android 7–10）：节点无文字时通过 MediaProjection 获取单帧截图。用户需要在系统对话框中明确允许屏幕捕获；OCR 关闭后会释放会话。
- API 30+（Android 11 及以上）：使用 `AccessibilityService.takeScreenshot()` 获取单帧图像，不请求 MediaProjection，也不会出现“录制或投射内容”授权对话框。
- API 33+（Android 13 及以上）：OCR 开启时通过触摸交互控制器读取点击坐标，并将原手势委托给前台应用；用于微信节点边界为空时定位 ROI。关闭 OCR 会撤销此坐标监听并恢复普通触控。
- API 30–32：没有该触点坐标 API，仍依赖节点或父节点边界；如果这些边界全为空，则无法精准定位目标消息。
- 两条截图路径共用 Tesseract 离线 OCR。OCR 只在无障碍节点没有有效文字时触发，并只处理点击视图附近的 ROI；1.5 秒超时后丢弃结果。
- 当 ROI 内出现多行候选时，使用 Tesseract 的行框坐标选取靠近原始触点的文本行，并合并同一段落的换行，减少误读相邻气泡。
- 图片只在内存中处理，不写文件、不上传网络。OCR 完成后回收 ROI bitmap；连续点击按 300 ms 冷却处理。

## 安装和使用

1. 使用 Android Studio 和 JDK 17 打开项目，连接 Android API 24+ 真机并构建 debug variant。
2. 打开应用，进入系统无障碍设置，手动启用“点读助手”。
3. 开启无障碍服务后返回应用。Android 7–10 会自动显示系统屏幕捕获授权；若拒绝，可通过“OCR 文字识别兜底”开关重新申请。Android 11+ 不需要该授权。
4. 返回目标应用，点击想朗读的内容。节点有文字时直接播报；节点文字为空且有有效边界时才截图、裁剪并离线识别。

命令行构建：`gradlew.bat assembleDebug`（Windows）或 `./gradlew assembleDebug`。

## 隐私和限制

- 本应用没有 Internet 权限。API 24–29 的 MediaProjection 授权由 Android 系统管理，只用于单帧 OCR；API 30+ 的截图由无障碍服务按需触发。应用不保存或上传聊天图像。
- 新版微信可能同时隐藏消息文字和节点边界。没有可靠 ROI 锚点时，应用不会改为读取整屏；这类消息可能无法朗读。
- API 33+ 的坐标读取需要启用触摸探索并委托原始手势。个别厂商系统可能无法正常转交触控；遇到触控异常时关闭 OCR 或关闭无障碍服务可恢复普通触控。
- 若目标应用不发点击事件，或 API 30–32 上目标及父节点边界都为空，就无法自动定位点击处。
- 微信布局、字号和版本变化可能影响 ROI 与 OCR 结果；头像、时间戳、特殊字体、图片文字、手写文字和表情也可能造成漏识别。
- 系统 TTS 是否有中文语音取决于设备已安装的语音引擎和语音包。

## 源码模块

- `accessibility/`：点击事件、无障碍节点遍历和节点 ROI 锚点选择。
- `capture/AccessibilityScreenshotCapturer.kt`：Android 11+ 无障碍单帧截图、ROI 裁剪和 buffer 生命周期。
- `capture/ScreenCaptureService.kt`：Android 7–10 MediaProjection 授权会话、单帧裁剪和前台服务生命周期。
- `ocr/`：离线 Tesseract 与结果清洗。
- `tts/`：系统中文 TTS 播报和完成回调。
- `MainActivity.kt`：无障碍设置引导和 OCR 开关。
