#!/usr/bin/env bash
# Installs the built telly on every TV that has it (or the rooms named) and pushes
# settings.conf, so the TVs match without the remote. telly restarts where it was on screen.
#   ./install.sh                 every TV with telly
#   ./install.sh main master     those rooms (installing where it's missing)
#   ./install.sh --settings ...  the settings alone
set -euo pipefail
cd "$(dirname "$0")"
ADB=~/opt/android-sdk/platform-tools/adb
APK=telly/build.nosync/outputs/apk/release/telly-release.apk
PKG=house.homehub.tv.telly
ACT=$PKG/house.homehub.telly.PlayerActivity
only_settings=0
[[ ${1:-} == --settings ]] && { only_settings=1; shift; }
named=("$@")

extras=()
while IFS='=' read -r key value; do
    [[ -z $key || $key == \#* ]] && continue
    extras+=(--es "$key" "'$value'")
done < settings.conf

telly rooms | while read -r room ip _; do
    if ((${#named[@]})) && [[ ! " ${named[*]} " == *" $room "* ]]; then continue; fi
    d=(-s "$ip:5555")
    if ! timeout 20 "$ADB" connect "$ip:5555" | grep -q connected; then echo "$room: not reachable"; continue; fi
    has=$("$ADB" "${d[@]}" shell pm path "$PKG" </dev/null || true)
    if [[ -z $has && ${#named[@]} -eq 0 ]]; then continue; fi
    awake=$("$ADB" "${d[@]}" shell dumpsys power </dev/null | grep -c 'mWakefulness=Awake' || true)
    front=$("$ADB" "${d[@]}" shell dumpsys activity activities </dev/null | grep -m1 mResumedActivity | grep -c "$PKG" || true)
    note=""
    if ((only_settings == 0)); then
        ok=0
        for _ in 1 2; do
            if timeout 300 "$ADB" "${d[@]}" install -r "$APK" </dev/null | tail -1 | grep -q Success; then ok=1; break; fi
        done
        ((ok)) || { echo "$room: install failed"; continue; }
        note="installed, "
    fi
    sleep 3 # telly comes back by itself after an update; the settings land after it
    "$ADB" "${d[@]}" shell am broadcast -n "$PKG/house.homehub.telly.SettingsFromAdb" "${extras[@]}" </dev/null >/dev/null
    note+="settings pushed"
    if ((awake && front)); then
        "$ADB" "${d[@]}" shell am force-stop "$PKG" </dev/null
        "$ADB" "${d[@]}" shell am start -n "$ACT" </dev/null >/dev/null
        note+=", restarted"
    fi
    echo "$room: $note ($("$ADB" "${d[@]}" shell dumpsys package "$PKG" </dev/null | grep -m1 -o 'versionName=.*'))"
done
