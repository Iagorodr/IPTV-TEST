#!/usr/bin/env bash
# Roda dentro do emulador de TV: instala o APK de teste, abre o app com uma lista de demonstração e tira as capturas.
set -x
mkdir -p shots seed
python3 tools/shots/seed.py seed
(python3 -m http.server 8099 --directory testlists >/dev/null 2>&1 &)
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am force-stop app.iptvtest
for f in iptv_account iptv_user iptv_control; do
  adb push seed/$f.xml /data/local/tmp/$f.xml
  adb shell "run-as app.iptvtest sh -c 'mkdir -p shared_prefs && cp /data/local/tmp/$f.xml shared_prefs/$f.xml'"
done
adb shell pm grant app.iptvtest android.permission.POST_NOTIFICATIONS 2>/dev/null
adb shell monkey -p app.iptvtest -c android.intent.category.LEANBACK_LAUNCHER 1 || adb shell monkey -p app.iptvtest 1
sleep 40
shot() { adb exec-out screencap -p > "shots/$1.png"; }
key() { adb shell input keyevent "$1"; sleep "${2:-2}"; }
top() { for i in 1 2 3 4 5 6; do key 19 0.7; done; }
# fecha o aviso de "nova versão" (o build de teste tem número baixo): Direita = "Depois", Enter
key 22 1; key 23 3
shot 01_inicio
# sobe até o menu do topo e percorre as abas (Direita + Enter)
top
for t in 2 3 4 5 6 7; do
  key 22 1; key 23 6
  shot "0${t}_aba"
  if [ $t = 5 ]; then key 20 1; key 20 1; shot 05_canais_foco; fi
  if [ $t = 3 ]; then key 20 1; key 20 1; key 20 2; shot 03_filmes_foco; key 23 6; shot 03_ficha; key 4 3; fi
  top
done
# ajustes (engrenagem)
key 22 1; key 22 1; key 23 5; shot 08_ajustes
adb logcat -d -t 400 *:E > shots/logcat_erros.txt || true

# modo infantil: mesma lista, com a chave ligada
adb shell am force-stop app.iptvtest
sed 's#</map>#  <boolean name="kids" value="true" />\n</map>#' seed/iptv_user.xml > seed/kids.xml
adb push seed/kids.xml /data/local/tmp/kids.xml
adb shell "run-as app.iptvtest sh -c 'cp /data/local/tmp/kids.xml shared_prefs/iptv_user.xml'"
adb shell monkey -p app.iptvtest -c android.intent.category.LEANBACK_LAUNCHER 1
sleep 25; key 22 1; key 23 3
shot 10_kids_inicio
key 20 1; key 20 1; key 20 2; shot 11_kids_foco
top; key 22 1; key 23 6; shot 12_kids_filmes

# o APK de verdade (com R8) também precisa abrir: instala, abre e confere se não caiu
adb uninstall app.iptvtest
adb install -r app/build/outputs/apk/release/app-release.apk
adb logcat -c
adb shell monkey -p app.iptvtest -c android.intent.category.LEANBACK_LAUNCHER 1
sleep 20; shot 20_release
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
