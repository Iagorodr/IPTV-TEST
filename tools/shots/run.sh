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
shot() { adb exec-out screencap -p > "shots/$1.png"; }
# carregamento (logo e dicas): várias capturas seguidas, porque a lista de demonstração abre rápido
for i in 1 2 3 4 5 6 7 8; do sleep 1.5; shot "00_carga_$i"; done
sleep 28
key() { adb shell input keyevent "$1"; sleep "${2:-2}"; }
top() { for i in 1 2 3 4 5 6; do key 19 0.7; done; }
if [ -z "$SO_AJUSTES" ]; then
# fecha o aviso de "nova versão" (o build de teste tem número baixo): Direita = "Depois", Enter
key 22 1; key 23 3
shot 01_inicio
# sobe até o menu do topo e percorre as abas (Direita + Enter)
top
for t in 2 3 4 5 6; do
  key 22 1; key 23 6
  shot "0${t}_aba"
  if [ $t = 5 ]; then key 20 1; key 20 1; shot 05_canais_foco; fi
  if [ $t = 3 ]; then key 20 1; key 20 1; key 20 2; shot 03_filmes_foco; key 23 6; shot 03_ficha; key 4 3; fi
  top
done
fi
# Ajustes: duas listas guardadas, e cada opção testada com o controle
adb shell am force-stop app.iptvtest
adb push seed/duas_listas.xml /data/local/tmp/d.xml
adb shell "run-as app.iptvtest sh -c 'cp /data/local/tmp/d.xml shared_prefs/iptv_account.xml'"
adb shell monkey -p app.iptvtest -c android.intent.category.LEANBACK_LAUNCHER 1
sleep 35; key 22 1; key 23 3
timeout 1500 python3 tools/shots/ajustes.py
[ -n "$SO_AJUSTES" ] && exit 0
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

# primeira abertura (boas-vindas) e tela de entrada, sem conta nenhuma
adb shell pm clear app.iptvtest
adb shell monkey -p app.iptvtest -c android.intent.category.LEANBACK_LAUNCHER 1; sleep 9; shot 13_boas_vindas
adb push seed/iptv_control.xml /data/local/tmp/c.xml; adb push seed/iptv_user.xml /data/local/tmp/u.xml
adb shell am force-stop app.iptvtest
adb shell "run-as app.iptvtest sh -c 'mkdir -p shared_prefs && cp /data/local/tmp/c.xml shared_prefs/iptv_control.xml && cp /data/local/tmp/u.xml shared_prefs/iptv_user.xml'"
adb shell monkey -p app.iptvtest -c android.intent.category.LEANBACK_LAUNCHER 1; sleep 9; shot 14_entrada

exit 0
