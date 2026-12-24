#!/usr/bin/env bash
# Segundo emulador (imagem que aceita root): confere o APK de verdade, já com R8, tocando um canal de demonstração.
set -x
mkdir -p shots seed
python3 tools/shots/seed.py seed
(python3 -m http.server 8099 --directory testlists >/dev/null 2>&1 &)
shot() { adb exec-out screencap -p > "shots/$1.png"; }
key() { adb shell input keyevent "$1"; sleep "${2:-2}"; }
top() { for i in 1 2 3 4 5 6; do key 19 0.7; done; }
# o APK de verdade (com R8) também precisa abrir: instala, abre e confere se não caiu
adb install -r app/build/outputs/apk/release/app-release.apk
adb logcat -c
adb shell monkey -p app.iptvtest -c android.intent.category.LEANBACK_LAUNCHER 1
sleep 20; shot 20_release
adb shell dumpsys package app.iptvtest | grep -m2 version
adb root; sleep 4; adb wait-for-device
adb shell am force-stop app.iptvtest
U=$(adb shell stat -c %u /data/data/app.iptvtest | tr -d '\r')
adb shell mkdir -p /data/data/app.iptvtest/shared_prefs
for f in iptv_account iptv_user iptv_control; do adb push seed/$f.xml /data/data/app.iptvtest/shared_prefs/$f.xml; done
adb shell "chown -R $U:$U /data/data/app.iptvtest/shared_prefs; chmod 771 /data/data/app.iptvtest/shared_prefs; chmod 660 /data/data/app.iptvtest/shared_prefs/*; restorecon -R /data/data/app.iptvtest"
adb shell monkey -p app.iptvtest -c android.intent.category.LEANBACK_LAUNCHER 1
sleep 40; key 22 1; key 23 3; shot 21_release_lista
top; key 22 1; key 22 1; key 22 1; key 22 1; key 23 6; key 20 1; key 20 1; key 23 12; shot 22_release_canal
key 23 12; shot 23_release_player
adb logcat -d *:E > shots/logcat_release.txt || true
adb shell pidof app.iptvtest > shots/release_vivo.txt || echo CAIU > shots/release_vivo.txt
exit 0
