# 无缝连播滚动窗口断链回归清单
- 适用版本/分支：develope（修复预取追加撞上 trim 时序静默失败 + STATE_ENDED 看门狗）
- 前置条件：电视 OBE_C5Ultra 安装含本改动的 APK，自动连播开启，网络非计费

| # | 操作路径 | 预期结果 | 结果 | 日期 | 截图/备注 |
|---|---------|---------|------|------|----------|
| 1 | 连续播放同一季 5 集以上，观察第 28 集等长剧集跨段 | 每集播完自动进入下一集，不出现停在片尾超过 1 秒 | ☐PASS ☐FAIL | | |
| 2 | 跨段后 3 秒内发生 `Timeline window trimmed`，预取恰好完成 | logcat 出现 `Next episode appended to timeline size=2`；若首次因 `updating`/`state`/`mediaId` 被拒，出现 `Next episode append skipped reason=...` 后 1 秒内补追加成功，同一原因不刷屏 | ☐PASS ☐FAIL | | |
| 3 | 播放器到达片尾 STATE_ENDED | 只出现一次 `Episode ended autoNext` 与一次 `playEpisode start`，不重复触发两次连播 | ☐PASS ☐FAIL | | |
| 4 | 自动连播开启时播完一季最后一集 | 按「自动播放下一季」开关决定查找下一季或停在「本集已结束」 | ☐PASS ☐FAIL | | |
