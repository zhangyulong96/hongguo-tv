# 无缝连播滚动窗口模块（ExoPlayer / Media3）

从 hongguotv 电视端实测跑通的代码中抽出的可复用模块，用于「剧集/短剧自动连播」。
只依赖 `androidx.media3:media3-exoplayer` + `media3-ui` 与 JDK；复用到其他视频播放软件时，
把本目录拷进目标 app 模块、改 `package` 即可，不需要 hongguotv 的任何业务类。

## 文件分工

| 文件 | 职责 |
| --- | --- |
| `SeamlessWindowPolicy.kt` | 纯 Kotlin 判据（追加/裁剪/停滞/预取门控）与实测参数，无 Android 依赖，可 JVM 单测 |
| `SeamlessTimelineController.kt` | ExoPlayer `ConcatenatingMediaSource` 适配层：滚动窗口增删、跨段 mediaId 读取、停滞计数 |
| `ReusablePlayerSurface.kt` | 可复用的 `PlayerView`（SurfaceView + `setKeepContentOnPlayerReset(true)`） |

## 为什么需要这个模块（三个真实根因）

1. **只追加不清理**：`ConcatenatingMediaSource` 累积到 size=3 后追加条件拒绝，播完停住。
   → 滚动窗口恒为「当前集 + 下一集」两段，自动跨段后裁剪前段。
2. **在 `onPositionDiscontinuity` 回调栈里立即 `remove(0)`**：与 MediaPeriod 切换时序冲突，
   电视固件（OBE_C5Ultra / Android 9）卡在 `STATE_READY` 或 `STATE_BUFFERING` 且 `buffered=0`，
   不触发 `onPlayerError`。→ 延后到跨段后稳定播放 3 秒再裁剪（`canTrim`）。
3. **跨段同步依赖 `reason == AUTO_TRANSITION`**：某些跨段 reason 不同导致业务集数滞后，
   追加时 `currentMediaItem.mediaId == expectedMediaId` 校验失败、后续集断链。
   → 以当前 `player.currentMediaItem.mediaId` 反查业务集数，并在 tick 与 discontinuity 都同步
   （`SeamlessTimelineController.currentMediaId`）。

另有历史教训：1.0.94 的「预置 timeline + 重建时 `seekToNext()` 无缝切换」在电视实测连播两集后
第三集停住，已于 1.0.95 回退；1.1.7 定版为下面的滚动窗口方案，实测 173–178 集连续播放正常。
动态改 timeline 后偶发 MediaPeriod loading 停滞无报错 → tick 连续 3 次停滞信号就重建播放器。

## 实测参数（[SeamlessWindowPolicy.Limits](SeamlessWindowPolicy.kt)）

| 参数 | 值 | 作用 |
| --- | --- | --- |
| `MAX_WINDOW_SIZE` | 2 | 窗口恒为当前集 + 下一集 |
| `TRIM_DELAY_MS` | 3000 | 跨段后稳定播放多久才 `remove(0)` |
| `READY_GRACE_MS` | 1500 | 首帧 READY 后多久才启动预取 |
| `MIN_AHEAD_BUFFER_MS` | 5000 | 前台缓冲低于 5 秒才预取下一集 |
| `FROZEN_TOLERANCE_MS` | 5 | READY 下位移 ≤5ms 视为冻结 |
| `BUFFER_STALL_TOLERANCE_MS` | 1000 | BUFFERING 下 `bufferedPosition <= position + 1000` 视为无缓冲推进 |
| `STALL_TICKS_TO_REBUILD` | 3 | 连续 3 个 tick 停滞则重建播放器 |
| `MAX_PREFETCH_ATTEMPTS` / `PREFETCH_RETRY_INTERVAL_MS` | 3 / 15000 | 后台预取预算，避免消耗前台取流配额 |

## 集成步骤

1. 创建并复用 ExoPlayer + SurfaceView，`PlayerView` 用 `createReusablePlayerView(...)`；
   切集**不要** `stop/clearMediaItems` 重建视图，靠 `setKeepContentOnPlayerReset(true)` 保留上一帧。
2. 切集/重建时：`val concat = timeline.reset()`，用当前集构造 `ProgressiveMediaSource`
   加入后 `player.setMediaSource(concat); player.prepare()`。
3. 后台预取到下一集后：`timeline.tryAppend(player, key, expectedMediaId, mediaId) { sourceFactory() }`；
   `expectedMediaId` 必须是当前业务集 ID，校验失败时不会消费预取资源。
4. `onPositionDiscontinuity` 与 tick 都调 `timeline.currentMediaId(player)` 同步业务集数、
   标题、进度、弹幕、MediaSession，并重置预取状态。
5. tick 中调 `timeline.trimIfStable(player, playbackReady, playError) { maybePrefetch() }` 与
   `timeline.recordStall(player, playbackReady, playError)`；后者为 true 时重建播放器。
6. 若播放源 URL 有有效期（如签名链接约 60 秒过期），`DataSource` 需支持读失败时刷新 URL 重试，
   否则长连播会在第 2 集后因 URL 过期断流。

## 测试

判据与控制器单测（13 项，JVM 可跑，无需真机）：
`app/src/test/java/com/hongguotv/nativeapp/playback/SeamlessWindowPolicyTest.kt` 与
`SeamlessTimelineControllerTest.kt`（`:app:testDebugUnitTest --tests com.hongguotv.nativeapp.playback.*`）。
行为回归需在真实电视上连续跨 ≥3 集观察：标题集数同步、不卡 `STATE_READY/BUFFERING`、
无黑屏、弹幕跟随新集。
