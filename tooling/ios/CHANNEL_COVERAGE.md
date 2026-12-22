# iOS 原生通道核对

Flutter 编译时不会检查 iOS 是否注册了同名 `MethodChannel`。语音通话和普通消息朗读共用 `dsh/speech`，系统朗读和临时音频播放走 `dsh/speech_output`。`test-channel-contract.py` 核对语音通道与 iOS 分发器，并要求其他共享通道有 iOS 注册或在下表明确归类。

下表按源码调用路径记录没有同名 iOS 通道的情况：

| 通道 | 当前 iOS 路径 | 后续工作 |
| --- | --- | --- |
| `dsh/attachment-files` | OHOS 专用附件接口 | 无需移植；iOS 走自己的文件入口 |
| `dsh/authorized-workspaces` | OHOS 手机文件夹授权（系统目录选择与持久授权）；Dart 侧尚未接入界面 | 无需移植；iOS 的工作目录授权走自己的路径 |
| `dsh/dynamic_color` | 缺失时退回预设配色 | 壁纸取色未实现 |
| `dsh/media_video` | 缺原生解码/纹理；页面明确说明不可在 App 内播放，并保留相册保存与外部打开 | **仍需实现 iOS 视频预览** |
| `dsh/paste` | 仅 OHOS（`PasteReader.ohos`）：系统粘贴按钮；其他平台用 Flutter 剪贴板 | 无需移植 |
| `dsh/phone/preview` | Android 后台预览流 | iOS 后台预览能力未对齐 |
| `dsh/phone/trace` | 手机操控按步计时的导出，只在 Android 开发者选项里 | iOS 没有同一套原生手机操控，暂不移植 |
| `dsh/phone/operator` | 手机快档仅接 Android；`app.dart` 只在 `Platform.isAndroid` 时挂载桥，iOS 目录不发布 `task` | 本轮不移植，无需注册占位通道 |
| `dsh/phone/settings_observing` | Android 手机设置页状态轮询租约（`operatingSystemProvider == 'android'` 门控）；离开设置页时暂停 2s 轮询 | iOS 没有同一套原生手机操控，无需移植 |
| `dsh/picture_shortcut` | 缺失时返回“不支持” | iOS 快捷方式用另一入口 |
| `dsh/root` | 仅 Android：插件门控 Root（门控状态、审批策略、UID 0 PTY）；`localRootSyncProvider` 只在 `Platform.isAndroid` 时挂载，其余入口均判 `operatingSystemProvider == 'android'` | iOS 无 Root 模型，不移植 |
| `dsh/root/events` | 仅 Android：`dsh/root` 的门控快照与 PTY 输出事件；iOS 从不订阅 | 同上，不移植 |
| `dsh/secrets` | iOS 使用 Keychain 的 FlutterSecureStorage | 无需移植 OHOS 密钥接口 |
| `dsh/streaming_asr` | 仅 OHOS（`operatingSystemProvider == 'ohos'`）：系统流式识别做实时字幕；iOS 走 `dsh/voice` 与模型 | 无需移植 |
| `dsh/update` | Android 应用内安装器 | iOS 更新入口需单独设计，不能复用 APK 安装 |
| `dsh/web-files` | 仅 Android WebView 显式连接此选择器 | 核对 iOS WebKit 文件上传实际行为 |
| `dsh/windows` | 仅 Windows 桌面端（系统托盘、窗口控制与防火墙提权）；`Platform.isWindows` 门控 | 无需移植 |

同名通道的**方法**也需核对：`dsh/media` 的 `saveVideoFile` 已补成 iOS 相册写入（编译和静态契约已验证，实际相册写入尚未做）；`dsh/voice` 的 `streamingPcm` 仍缺少 iOS 原生实时 PCM 帧（调用方捕获失败后回退到原来的识别方式）。`dsh/pet_overlay` 的 `reloadPack` 在 iOS 宠物画中画中尚无对应处理。`dsh/notify/actions` 在 iOS 注册为空事件流，不属于缺失通道。

这个清单只证明通道注册与静态调用关系，不证明真实设备上的麦克风、播放、后台或 WebKit 行为。新增共享 UI 功能若调用原生通道，应核对 iOS 注册、每个方法的返回类型和真机路径。
