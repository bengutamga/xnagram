#!/bin/bash
mkdir -p emu_logs
APK=$(ls TMessagesProj/build/outputs/apk/release/*x86_64*.apk | head -1)
echo "APK: $APK"
adb install -r "$APK" 2>&1 | tee emu_logs/install.txt
PKG=com.avsessisozx.xnagram
adb logcat -c
adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 2>&1 | tee emu_logs/launch.txt
sleep 25
echo "=== pid ===" ; adb shell pidof $PKG | tee emu_logs/pid.txt
adb logcat -d > emu_logs/full.txt
echo "=== CRASH BUFFER ===" ; adb logcat -d -b crash | tee emu_logs/crash.txt | head -80
echo "=== FATAL / signal ===" ; grep -nE "FATAL EXCEPTION|AndroidRuntime|Fatal signal|SIGSEGV|SIGABRT|UnsatisfiedLink|ClassNotFound|NoSuchMethod|NoClassDefFound|Process .* has died" emu_logs/full.txt | head -40
echo "=== focused window ===" ; adb shell dumpsys window | grep -E "mCurrentFocus" | head -2
adb exec-out screencap -p > emu_logs/screen.png
PID=$(adb shell pidof $PKG | tr -d '\r')
echo "=== APP PID LOG ($PID) ==="; adb logcat -d --pid=$PID | cut -c1-300 | grep -vE " (D|V) " | head -120
echo "=== TOP ACTIVITY ==="; adb shell dumpsys activity activities | grep -E "topResumedActivity|ResumedActivity" | head -3
echo "=== UI TEXT ==="; adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb shell cat /sdcard/ui.xml | grep -oE 'text="[^"]+"' | head -20
echo "=== AUTOMATIC CHECKS ==="
FAIL=0
if [ -z "$(cat emu_logs/pid.txt | tr -d '\r\n ')" ]; then echo "CHECK FAIL: uygulama calismiyor (pid yok)"; FAIL=1; else echo "CHECK OK: uygulama calisiyor"; fi
if grep -A4 "FATAL EXCEPTION" emu_logs/full.txt | grep -q "Process: $PKG"; then echo "CHECK FAIL: uygulama cokmesi (FATAL EXCEPTION)"; FAIL=1; else echo "CHECK OK: cokme yok"; fi
adb shell uiautomator dump /sdcard/ui_check.xml >/dev/null 2>&1
adb shell cat /sdcard/ui_check.xml > emu_logs/ui_check.xml 2>/dev/null
if grep -q "LOC_ERR" emu_logs/ui_check.xml emu_logs/full.txt; then echo "CHECK FAIL: LOC_ERR bulundu"; grep -o "LOC_ERR[^\"]*" emu_logs/ui_check.xml emu_logs/full.txt | sort | uniq -c | head -20; FAIL=1; else echo "CHECK OK: LOC_ERR yok"; fi
echo "=== UPDATE DIALOG CHECK ==="
# tg://update?always=true opens the in-app update dialog even when no newer release exists.
adb logcat -c
adb shell am start -a android.intent.action.VIEW -d "'tg://update?always=true'" -p $PKG >/dev/null 2>&1
sleep 15
adb logcat -d > emu_logs/update.txt
adb shell uiautomator dump /sdcard/ui_update.xml >/dev/null 2>&1
adb shell cat /sdcard/ui_update.xml > emu_logs/ui_update.xml 2>/dev/null
adb exec-out screencap -p > emu_logs/update.png
if grep -A4 "FATAL EXCEPTION" emu_logs/update.txt | grep -q "Process: $PKG"; then echo "CHECK FAIL: guncelleme penceresinde cokme"; grep -A8 "FATAL EXCEPTION" emu_logs/update.txt | head -12; FAIL=1
elif ! grep -qE 'text="(Download|Indir|İndir)"' emu_logs/ui_update.xml; then echo "CHECK FAIL: guncelleme penceresi gorunmedi"; grep -oE 'text="[^"]+"' emu_logs/ui_update.xml | head -10; FAIL=1
else echo "CHECK OK: guncelleme penceresi acildi"; fi
adb shell input keyevent 4
echo "=== NAGRAM SETTINGS SEARCH CHECK ==="
# Opens N-Settings (tg://neko), taps the search icon, types "deepl", taps the "DeepL API Key"
# result (Translator page must open), goes back; does it twice so the second open of the same
# page is also checked (a reused, already-closed page instance used to break the back button).
ui_dump() { adb shell uiautomator dump /sdcard/ui_s.xml >/dev/null 2>&1; adb shell cat /sdcard/ui_s.xml > "emu_logs/$1.xml" 2>/dev/null; }
tap_node() { # $1 = xml file, $2 = attribute regex like text="X" or content-desc="X"
  local b; b=$(grep -oE "<node [^>]*$2[^>]*>" "$1" | head -1 | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | grep -oE '[0-9]+' | tr '\n' ' ')
  [ -z "$b" ] && return 1
  set -- $b; adb shell input tap $(( ($1 + $3) / 2 )) $(( ($2 + $4) / 2 )); return 0
}
SFAIL=0
sleep 2
adb logcat -c
adb shell am start -a android.intent.action.VIEW -d "'tg://neko'" -p $PKG >/dev/null 2>&1
sleep 8
ui_dump search_0
if ! grep -q 'text="N-Settings"' emu_logs/search_0.xml; then echo "CHECK FAIL: N-Settings sayfasi acilmadi"; grep -oE 'text="[^"]+"' emu_logs/search_0.xml | head -10; SFAIL=1; fi
for round in 1 2; do
  [ $SFAIL = 1 ] && break
  ui_dump search_${round}a
  if ! tap_node emu_logs/search_${round}a.xml 'content-desc="Search"'; then echo "CHECK FAIL: arama simgesi bulunamadi (tur $round)"; SFAIL=1; break; fi
  sleep 3
  adb exec-out screencap -p > emu_logs/search_${round}a2.png
  adb shell input text deepl
  sleep 3
  ui_dump search_${round}b
  adb exec-out screencap -p > emu_logs/search_${round}b.png
  if ! tap_node emu_logs/search_${round}b.xml 'text="DeepL API Key"'; then echo "CHECK FAIL: 'deepl' aramasinda 'DeepL API Key' sonucu yok (tur $round)"; grep -oE 'text="[^"]+"' emu_logs/search_${round}b.xml | head -15; SFAIL=1; break; fi
  sleep 4
  ui_dump search_${round}c
  adb exec-out screencap -p > emu_logs/search_${round}c.png
  if ! grep -q 'text="Translator"' emu_logs/search_${round}c.xml || ! grep -q 'text="DeepL API Key"' emu_logs/search_${round}c.xml; then echo "CHECK FAIL: sonuca dokununca Ceviri sayfasi/satiri acilmadi (tur $round)"; grep -oE 'text="[^"]+"' emu_logs/search_${round}c.xml | head -15; SFAIL=1; break; fi
  adb shell input keyevent 4
  sleep 3
  ui_dump search_${round}d
  if ! grep -q 'text="N-Settings"' emu_logs/search_${round}d.xml || grep -q 'text="DeepL API Key"' emu_logs/search_${round}d.xml; then echo "CHECK FAIL: geri tusu N-Settings sayfasina donmedi (tur $round)"; grep -oE 'text="[^"]+"' emu_logs/search_${round}d.xml | head -15; SFAIL=1; break; fi
done
adb logcat -d > emu_logs/search.txt
echo "--- NaSettingsSearch log ---"; grep -E "NaSettingsSearch" emu_logs/search.txt | cut -c1-250 | head -20
if grep -A4 "FATAL EXCEPTION" emu_logs/search.txt | grep -q "Process: $PKG"; then echo "CHECK FAIL: ayar aramasinda cokme"; grep -A8 "FATAL EXCEPTION" emu_logs/search.txt | head -12; SFAIL=1; fi
if [ $SFAIL = 0 ]; then echo "CHECK OK: N-Settings aramasi calisiyor (2 tur: ara, ac, geri)"; else FAIL=1; fi
adb shell input keyevent 4
echo "=== libs in apk ==="; unzip -l "$APK" | grep -E "\.so$" | awk '{print $4}' | head -30
echo "=== EMOJI PACK STORAGE ==="; unzip -v "$APK" | grep -E "emoji.pack"
echo "=== CRASH REPORTER TEST ==="
adb shell am crash $PKG
sleep 3
adb logcat -c >/dev/null 2>&1
adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
sleep 20
echo "pid: $(adb shell pidof $PKG)"
adb shell ls -la /sdcard/Download/ | head
adb shell cat /sdcard/Download/XNagram-hata-raporu.txt | head -40 | cut -c1-200
adb logcat -d | grep -i "CrashReporter" | head
exit $FAIL

