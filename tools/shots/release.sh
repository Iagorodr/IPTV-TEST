#!/usr/bin/env bash
# Segundo emulador (imagem que aceita root): confere o APK de verdade, já com R8, tocando um canal de demonstração.
set -x
mkdir -p shots seed
python3 tools/shots/seed.py seed
# canal de mentira que só mostra uma tela parada ("indisponível"): o app tem que perceber e avisar
sudo apt-get install -y -qq ffmpeg >/dev/null 2>&1 || true
mkdir -p testlists/parado
ffmpeg -v error -y -f lavfi -i "smptebars=s=1280x720:r=25" -f lavfi -i anullsrc=r=48000:cl=stereo -t 180 -c:v libx264 -preset veryfast -pix_fmt yuv420p -g 50 -c:a aac -hls_time 4 -hls_list_size 0 testlists/parado/a.m3u8
python3 - <<'P'
p = "testlists/test-multipais-grande.m3u"
s = open(p, encoding="utf-8").read()
import re
s, n = re.subn(r"(,Ananluma Dior[^\n]*\n)[^\n]+", r"\1http://10.0.2.2:8099/parado/a.m3u8", s)
print("canal parado em", n)
open(p, "w", encoding="utf-8").write(s)
P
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
sleep 40; key 4 3; shot 21_release_lista
top; key 22 1; key 22 1; key 22 1; key 22 1; key 23 6; key 20 1; key 20 1; key 20 1; key 20 1; shot 21b_foco; key 23 14; shot 22_release_mexendo
key 19 1; key 23 12; shot 23_release_parado
sleep 28; shot 23b_release_parado_depois
key 20 1; shot 23c_lista
# canal que toca de verdade, em tela cheia: não pode ser confundido com parado
key 23 10; key 23 12; shot 24_release_player
sleep 45; shot 25_release_player_depois
key 82 3; shot 26_fontes
key 4 2; shot 26b_voltar1; key 4 4; shot 26c_voltar2; top; key 21 1; key 21 1; key 21 1; key 23 12; shot 27_jogos; key 20 1; for i in 1 2 3; do key 22 1; done; key 23 3; shot 28_jogos_dia
adb logcat -d *:E > shots/logcat_release.txt || true
adb shell pidof app.iptvtest > shots/release_vivo.txt || echo CAIU > shots/release_vivo.txt
exit 0
