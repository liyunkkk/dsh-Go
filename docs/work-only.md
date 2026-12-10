# DSH Go 工作版 / Work-only edition

从 fork 的 1.8.1 基线 `fa5942e61` 单独维护 Android 工作版。这里没有可重新打开伙伴小屋、门廊、酒馆或 3D 鲸屿的设置开关。它们的 Flutter 实现与素材、专属原生服务、独立酒馆包和本机引擎桥路由不参加工作版。普通对话、模型、工具审批、手机操控、语音、工作区、终端、插件、远程主机，以及 fork 的 Root chroot 仍是工作版功能。网页与原生是同一 Agent 的两种界面。

这不是清理手机数据的操作。覆盖升级不靠重置引擎；旧卡片、记忆、用户目录和远端主机均不因裁剪源码而清空。App 停止下发原有的 `companion-adapt` 模型适配技能；已存在于个人技能目录的旧副本或自行安装的远端插件仍由所有者管理，工作版不扫描或删除这些文件。上游仓库、旧 APK、历史更新日志以及服务端为老客户保留的协议字段，不是工作版内可启动的娱乐模块。

## 打包和验收

1. 在干净的云端构建机从此分支重建内置引擎，再构建 Android Release；不要拿完整版或 #22 的 rootfs/APK 改名。工作版运行时 manifest 标注 `runtimeFlavor=work-only`，配方变化会改变实际 runtimeVersion。
2. 保留完整测试树跑 CI。不要把缺少测试文件的快照跑出的结果当作整套测试通过。使用项目 Flutter 版本生成本地化、分析 Dart、运行普通聊天/手机操控/远程/插件/语音测试和 Android JVM 单测。
3. `python3 tooling/check_work_only_apk.py --aapt2 "$AAPT2" "$APK"` 检查真正出包的 Flutter 资产、合并后的 Android Manifest、内置引擎标记和 rootfs 内容。普通插件卡片所用的 `assets/islands/` 与 3D 鲸屿无关，应保留。
4. 真机验收测两次：全新安装，以及同签名从完整版覆盖升级（旧启动模式设成伙伴或酒馆）。两种情况下都应进入普通工作界面；旧链接不再打开角色页面。实测对话、审批、语音朗读与通话、终端、工作区、远程连接和 chroot 冷启动，再对比同架构同配置的包体。源码检查不代表真机验收。

## English

This fork targets the Android Agent, not a full build with hidden menus. The removed features have no launch path or runtime registration in the work-only app. Existing data is not a cleanup target. Rebuild the embedded runtime and the APK from this branch, run the release checks on the resulting artifact, and test both a clean installation and an in-place upgrade. The earlier #22 APK is not a work-only artifact.
