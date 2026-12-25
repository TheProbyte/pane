#!/usr/bin/env bash
# Opens each of Pane's screens in a debug build on an emulator (a drawn photo, whatever apps it has)
# and saves a screenshot. Usage: screens.sh <debug.apk> <out dir>
set -u
A="$ANDROID_HOME/platform-tools/adb"
P=tv.latentdiffusion.launcher
APK="$1"; OUT="$2"
mkdir -p "$OUT"

# Small copies, for the shots branch (screens.yml puts them there), however far this gets.
shrink() {
  command -v convert > /dev/null || return 0
  mkdir -p "$OUT/small"
  for f in "$OUT"/*.png; do convert "$f" -resize 540x -quality 84 "$OUT/small/$(basename "$f" .png).jpg" || true; done
}
trap shrink EXIT
"$A" install -r "$APK"
"$A" shell svc power stayon true
"$A" shell settings put system screen_off_timeout 2147483647
"$A" shell settings put secure lockscreen.disabled 1 || true
"$A" shell locksettings set-disabled true || true
wake() {
  "$A" shell input keyevent KEYCODE_WAKEUP || true
  "$A" shell wm dismiss-keyguard || true
}
wake
"$A" logcat -c
"$A" logcat -v time > "$OUT/live.txt" 2>&1 &

alive() {
  if [ "$(timeout 15 "$A" get-state 2>/dev/null)" != "device" ]; then
    echo "::error::The emulator stopped answering before $1."
    pgrep -f qemu-system > /dev/null && echo "Its process is still running." || echo "Its process is gone."
    "$A" devices || true
    tail -60 "$OUT/live.txt"
    exit 1
  fi
}

snap() { timeout 30 "$A" exec-out screencap -p > "$OUT/$1.png"; echo "shot $1"; }

# Each shot starts from home: the hook closes whatever the last one left open.
shot() {
  alive "$1"
  wake
  timeout 40 "$A" shell am start -n $P/.MainActivity --es shot "$1" ${3:-} > /dev/null
  sleep "${2:-5}"
  snap "$1"
}

crashes() {
  timeout 40 "$A" logcat -d -b crash > "$OUT/crashes.txt" || true
  timeout 40 "$A" logcat -d | grep -E "AndroidRuntime|FATAL|$P" | tail -300 > "$OUT/log.txt" || true
  timeout 40 "$A" shell dumpsys gfxinfo $P > "$OUT/frames.txt" 2>/dev/null || true
  cat "$OUT/crashes.txt"
  grep -E "Total frames rendered|Janky frames|percentile" "$OUT/frames.txt" | head -8
}

# "shots: a b c" in the commit's message takes only those (quicker when only they changed).
ONLY="$(printf '%s' "${MESSAGE:-}" | grep -oE '^shots: [a-z_0-9 ]+$' | head -1 | cut -d' ' -f2- || true)"
if [ -n "$ONLY" ]; then
  echo "Only: $ONLY"
  shot welcome 10
  shot home 9
  for s in $ONLY; do shot "$s" 7; done
  crashes
  exit 0
fi

shot welcome 8
shot home 9
for s in hold hold_ring dots search search_plan search_dots settings settings_0 settings_1 settings_2 settings_3 settings_4 settings_5 settings_6 profiles \
  calendar calendar_april plan menu menu_more ask undo look place weather_card battery_card music_card glucose_card glucose_day pad pad_pen \
  tour tour_dot tour_search grain grain_dawn grain_sunset grain_night grain_hold grain_hold_ring; do
  shot "$s"
done
# With the phone's animations off (Remove animations), everything should land at once and still look right.
for k in window_animation_scale transition_animation_scale animator_duration_scale; do timeout 40 "$A" shell settings put global "$k" 0; done
for s in home settings calendar undo; do
  alive "$s"; wake
  timeout 40 "$A" shell am start -n $P/.MainActivity --es shot "$s" > /dev/null
  sleep 5
  snap "still_$s"
done
crashes
# The widget editor last, and only a warning if it doesn't make it: it's a lot for the emulator's drawn graphics.
for k in window_animation_scale transition_animation_scale animator_duration_scale; do timeout 40 "$A" shell settings put global "$k" 1; done
for s in pieces widgets grain_widgets pinned pin; do
  (shot "$s" 7) || { echo "::warning::No picture of $s."; break; }
done
exit 0
