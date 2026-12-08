#!/usr/bin/env bash
set -euo pipefail
preview=false
if [[ ${1:-} == --preview ]]; then preview=true; shift; fi
[[ $# -eq 0 ]] || { echo "用法：bash debug-phone.sh [--preview]"; exit 2; }

project=$(cd "$(dirname "$0")" && pwd)
out="$project/app/build/phone-debug/$(date +%Y%m%d-%H%M%S)"
mkdir -p "$out"
exec > >(tee "$out/session.log") 2>&1
echo "本次记录保存在 $out"
apk="$project/app/build/outputs/apk/debug/LibreTV-debug.apk"
if [[ ! -f "$apk" ]]; then
    apk="$project/app/build/outputs/apk/debug/app-debug.apk"
fi
[[ -f "$apk" ]] || { echo "找不到调试 APK，请先构建 assembleDebug。"; exit 1; }
adb_bin=${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb
if [[ ! -x "$adb_bin" ]]; then
    adb_bin="$HOME/Android/Sdk/platform-tools/adb"
fi
if [[ ! -x "$adb_bin" ]]; then
    adb_bin=$(command -v adb) || { echo "找不到 Android SDK 的 adb。"; exit 1; }
fi

pkg=org.libretv.mobile
echo "请解锁手机，打开 USB 调试，并允许这台电脑调试。"
if ! timeout 90 "$adb_bin" -d wait-for-device; then
    "$adb_bin" devices -l
    echo "未连接到唯一一部已授权的 USB 手机。请检查 USB 调试开关和手机授权弹窗。"
    exit 1
fi

# -d selects a USB transport and refuses ambiguous selections.
phone=("$adb_bin" -d)
model=$("${phone[@]}" shell getprop ro.product.model | tr -d '\r')
release=$("${phone[@]}" shell getprop ro.build.version.release | tr -d '\r')
echo "设备型号 $model，Android $release"
echo "安装调试包。如手机显示系统安装确认，请点允许。"
"${phone[@]}" install -r "$apk"
uid=$("${phone[@]}" shell pm list packages -U "$pkg" | tr -d '\r' |
    awk -v pkg="package:$pkg" '$1 == pkg && $2 ~ /^uid:[0-9]+$/ {print substr($2,5); exit}')
[[ -n "$uid" ]] || { echo "安装后未找到 LibreTV 的应用 UID。"; exit 1; }
since=$("${phone[@]}" shell "date '+%m-%d %H:%M:%S.000'" | tr -d '\r')
collect_logs() {
    "${phone[@]}" logcat -d -b main -b system -b crash --uid="$uid" -T "$since" -v threadtime \
        AndroidRuntime:E ActivityThread:W MediaPlayer:W MediaPlayerNative:W VideoView:W '*:S' > "$out/app.log"
}
trap collect_logs EXIT
start=$("${phone[@]}" shell am start -W -n "$pkg/.MainActivity")
printf '%s\n' "$start"
if ! grep -Eq '^Status: ok[[:space:]]*$' <<< "$start"; then
    echo "Android 没有确认启动成功。"
    exit 1
fi
if $preview; then
    echo "正在核对腾讯推荐页；显示影片后会在本机保存一张预览。"
    layout="/data/local/tmp/libretv-layout-$$.xml"
    for attempt in {1..12}; do
        if timeout 8 "${phone[@]}" shell uiautomator dump --compressed "$layout" >/dev/null 2>&1 &&
           "${phone[@]}" exec-out cat "$layout" | python3 -c '
import sys, xml.etree.ElementTree as ET
nodes = list(ET.parse(sys.stdin).iter("node"))
app = [n for n in nodes if n.get("package") == "org.libretv.mobile"]
return_home = any(n.get("content-desc") == "搜索片名" for n in app)
posters = sum(n.get("content-desc", "").startswith("搜索《") for n in app)
if return_home and posters: print("推荐页已显示，可点击海报数", posters)
sys.exit(0 if return_home and posters else 1)'; then
            # Only capture while the verified app is still the foreground activity.
            foreground=$("${phone[@]}" shell dumpsys activity activities | awk '/topResumedActivity|mResumedActivity/ && !seen++ {print}')
            if [[ $foreground == *"$pkg/.MainActivity"* ]]; then
                "${phone[@]}" exec-out screencap -p > "$out/home.png"
                echo "首页预览 $out/home.png"
            fi
            break
        fi
        sleep 1
    done
    "${phone[@]}" shell rm -f "$layout"
    if [[ ! -s "$out/home.png" ]]; then echo "本次未取得推荐页预览。"; fi
fi
if [[ -t 0 ]]; then
    echo "请在手机上登录、搜索并播放一集。完成或遇到问题后，在这里按回车保存日志。"
    read -r || true
else
    sleep 4
fi
pid=$("${phone[@]}" shell pidof "$pkg" | tr -d '\r' || true)
if [[ -z "$pid" ]]; then
    echo "采集时应用进程已退出，请检查 app.log。"
    exit 1
fi
echo "采集时 LibreTV 正在运行（PID $pid）。"
