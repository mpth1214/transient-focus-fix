# 【Android】打开短视频后音乐暂停，退出短视频后不自动恢复播放（永久焦点 AUDIOFOCUS_LOSS 场景）

## 基本信息

- 平台：Android
- 设备型号：OnePlus 13T（PKX110）
- 系统版本：ColorOS 17 / Android 17（PKX110_17.0.1.201 CN01）
- 软件版本：12.9.0（2026121004 Official）
- 音频输出模式：AudioTrack（默认）
- 相关设置：
  - 不与其他应用一起播放（音频焦点）：开
  - 短暂失去音频焦点：暂停后自动恢复

## 描述问题

在椒盐音乐播放音乐时打开短视频 App（抖音 `com.ss.android.ugc.aweme`、B 站第三方客户端 `com.example.piliplus`），音乐会立即暂停；关闭/退出短视频后，音乐不会自动恢复播放，必须手动点一次播放。

## 复现步骤

1. 椒盐音乐开启「不与其他应用一起播放（音频焦点）」，「短暂失去音频焦点」设为「暂停后自动恢复」，开始播放音乐。
2. 打开抖音（刚进入 SplashActivity 即触发）或 B 站第三方客户端并开始播放视频。
3. 椒盐音乐暂停。
4. 退出短视频回到桌面，椒盐音乐保持暂停，不会自动恢复。

预期：打开短视频时音乐暂停；短视频关闭、焦点释放后音乐自动恢复播放。
实际：音乐暂停后不再恢复，需手动继续。

## 关键日志（`dumpsys audio` → `MediaFocusControl`）

```
00:39:12.667 requestAudioFocus() from uid/pid 10324/24305 ... callingPack=com.salt.music req=1 flags=0x3 sdk=37
00:39:16.817 requestAudioFocus() from uid/pid 10335/28934 ... callingPack=com.ss.android.ugc.aweme req=1 flags=0x0 sdk=34
00:39:16.818 focus owner: ... com.salt.music event: handleLoss
00:39:16.821 abandonAudioFocus() from uid/pid 10324/24305 ... callingPack=com.salt.music
00:39:20   用户退出抖音，抖音未发出 abandonAudioFocus
（之后焦点栈为空，SaltPlayer MediaSession 状态保持 PAUSED(2)，position=6985）
```

B 站第三方客户端同样可复现：

```
00:40:32.891 requestAudioFocus() ... callingPack=com.example.piliplus req=1 flags=0x0 sdk=37
00:40:32.892 focus owner: ... com.salt.music event: handleLoss
00:40:32.893 abandonAudioFocus() ... callingPack=com.salt.music
00:47:09.394 abandonAudioFocus() ... callingPack=com.example.piliplus
```

系统焦点相关状态：

```
Multi Audio Focus enabled :false
AudioFocus isolation - <Flag disabled>
Multi Sounds Play: Property enabled: true, Focus loss switch: false
multi_sounds_play=0
```

## 原因分析

抖音等短视频 App 申请的是 `AUDIOFOCUS_GAIN`（`req=1`，永久焦点），而不是 `AUDIOFOCUS_GAIN_TRANSIENT`。因此系统向椒盐音乐分发的是 `AUDIOFOCUS_LOSS`（`event: handleLoss`，永久失焦），而非 `AUDIOFOCUS_LOSS_TRANSIENT`。

椒盐音乐按 Android 规范在永久失焦时暂停播放并调用 `abandonAudioFocus()` 释放焦点，这带来两个后果：

1. 「短暂失去音频焦点：暂停后自动恢复」策略只覆盖 `LOSS_TRANSIENT`，在此场景不触发；
2. 一旦 `abandonAudioFocus()`，系统不再向椒盐发送焦点归还的 `AUDIOFOCUS_GAIN` 回调，因此短视频退出后没有机会自动恢复播放。

ColorOS 17 上 `Multi Audio Focus enabled: false`、`Focus loss switch: false`，系统不会把短视频的永久焦点降级为临时焦点，所以该问题稳定复现。

## 建议

在「短暂失去音频焦点」或音频焦点策略中增加对 `AUDIOFOCUS_LOSS`（永久失焦）的兼容处理，例如：

- 收到 `AUDIOFOCUS_LOSS` 时暂停播放，但保留一个轻量的焦点/前台状态监听（或延迟 abandon），在检测到抢占方释放焦点、焦点栈清空或前抢占应用退出时，重新申请焦点并自动恢复播放；
- 或提供「短视频兼容：退出后自动续播」开关，由用户自行选择。

相关历史 issue：#7（音频焦点在视频软件退出的异常）、#2037（已添加短暂丢失音频焦点策略）、#792（AAudio 通知临时抢占恢复）。

如需完整诊断日志可补充提供。
