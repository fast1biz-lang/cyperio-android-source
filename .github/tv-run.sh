#!/bin/bash
# Runs inside the Android TV emulator job (tv-check.yml).
set -euxo pipefail
apk=$(ls V2rayNG/app/build/outputs/apk/gplay/debug/*.apk | grep -i 'x86' | grep -v x86_64 | head -1)
adb install -r "$apk"
adb shell pm list features | grep -i leanback
mkdir -p tv-screenshots
adb shell monkey -p com.cyperio.app -c android.intent.category.LEANBACK_LAUNCHER 1
sleep 15
shot() { adb emu screenrecord screenshot "$PWD/tv-screenshots/$1.png" || adb exec-out screencap -p > "tv-screenshots/$1.png"; }
shot 1-setup

adb shell uiautomator dump /sdcard/ui.xml
adb shell cat /sdcard/ui.xml > /tmp/ui.xml
code=$(grep -o 'text="[0-9]\{3\} [0-9]\{3\}"' /tmp/ui.xml | head -1 | grep -o '[0-9 ]*' | tr -d ' ' || true)
if [ -n "$code" ]; then
  # paired through the server (tv_pair.py): the code must be waiting there
  echo "TV shows pairing code: $code"
  page=$(curl -s -o /dev/null -w '%{http_code}' "https://op1.cciacc.com/tv/$code")
  echo "phone page for the code -> $page"
  [ "$page" = 200 ]
  grep -o 'op1.cciacc.com/tv' /tmp/ui.xml | head -1
  echo "server pairing OK"
else
  # fallback: the page on the local network
  address=$(grep -o 'http://[0-9.]*:[0-9]*/[a-z0-9]*' /tmp/ui.xml | head -1)
  echo "TV shows (local network): $address"
  [ -n "$address" ]
  port=$(echo "$address" | sed -E 's#http://[0-9.]+:([0-9]+)/.*#\1#')
  path=$(echo "$address" | sed -E 's#http://[0-9.]+:[0-9]+##')
  adb forward tcp:18686 tcp:"$port"
  base=http://127.0.0.1:18686
  [ "$(curl -s -o /dev/null -w '%{http_code}' $base/wrong)" = 404 ]
  curl -sf "$base$path" | grep -q 'Cyperio TV'
  curl -sf --data-urlencode 'link=hello' "$base$path" | grep -q 'not a subscription link'
  echo "link page OK"
fi

# remote control: move the focus, screenshot the outline
adb shell input keyevent KEYCODE_DPAD_UP
sleep 2
shot 2-setup-focus-input
ls -la tv-screenshots
