#!/usr/bin/env bash
# Emotn UI 桌面会在红果TV 覆盖安装后把图标从「常用应用」移除。
# 本脚本在 adb 安装后把红果TV 自动加回常用应用（1920x1080 布局）。
# 用法：bash tools/tv-restore-desktop-icon.sh [TV_ADB]，默认 192.168.18.63:5555
set -euo pipefail
TV="${1:-${TV_ADB:-192.168.18.63:5555}}"
ADB="${ADB:-adb}"
"$ADB" connect "$TV" >/dev/null
if ! "$ADB" -s "$TV" shell getprop sys.boot_completed | grep -q '^1'; then
  echo "电视未就绪：$TV" >&2; exit 1
fi
"$ADB" -s "$TV" shell am start -n com.oversea.aslauncher/.ui.main.MainActivity >/dev/null
sleep 1
# 常用应用栏最右侧「+」按钮
"$ADB" -s "$TV" shell input tap 1680 880
sleep 0.8
# 全部应用列表第一项「红果TV」
"$ADB" -s "$TV" shell input tap 420 235
sleep 0.8
echo "已将红果TV加回 Emotn UI 常用应用（$TV）"
