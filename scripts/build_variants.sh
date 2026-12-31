#!/usr/bin/env bash
# 构建 HA Phone State 的 Phone / Pad 两个 LSPosed 变体 APK（本地 Git Bash 与 GitHub Actions Linux 通用）。
# 可用环境变量覆盖：HA_SDK / HA_BT / HA_ANDROID_JAR / KEYSTORE / KS_PASS / KEY_PASS / KS_ALIAS / OUT / VERSION
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && (pwd -W 2>/dev/null || pwd))"
SRC="$REPO/ha_phone_state"
OUT="${OUT:-$REPO/dist}"
VERSION="${VERSION:-$(tr -d ' \r\n' < "$REPO/VERSION")}"

if [ -n "${HA_SDK:-}" ]; then SDK="$HA_SDK"; else SDK="C:/Users/Administrator/WorkBuddy/2026-11-13-23-29-28/.workbuddy/tmp/android-sdk"; fi
if [ -n "${HA_BT:-}" ]; then BT="$HA_BT"; else BT="$SDK/android-14"; fi
if [ -n "${HA_ANDROID_JAR:-}" ]; then ANDROID_JAR="$HA_ANDROID_JAR"; else ANDROID_JAR="$SDK/android-13/android.jar"; fi
KEYSTORE="${KEYSTORE:-$REPO/variants.jks}"
KS_PASS="${KS_PASS:-wbhaphone}"
KEY_PASS="${KEY_PASS:-wbhaphone}"
KS_ALIAS="${KS_ALIAS:-wb}"
JAR="$SRC/lib.api-82.jar"

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) CPSEP=";"; EXE=".exe"; BAT=".bat" ;;
  *) CPSEP=":"; EXE=""; BAT="" ;;
esac
if [ -f "$BT/aapt2.exe" ]; then
  AAPT2="$BT/aapt2.exe"; ZIPALIGN="$BT/zipalign.exe"; APKSIGNER="$BT/apksigner.bat"
  if [ -f "D:/Android/Sdk/build-tools/35.0.0/d8.bat" ]; then D8="D:/Android/Sdk/build-tools/35.0.0/d8.bat"; elif [ -f "$BT/d8.bat" ]; then D8="$BT/d8.bat"; else echo "d8 not found" >&2; exit 1; fi
else
  AAPT2="$BT/aapt2"; D8="$BT/d8"; ZIPALIGN="$BT/zipalign"; APKSIGNER="$BT/apksigner"
fi

[ -f "$ANDROID_JAR" ] || { echo "android.jar not found: $ANDROID_JAR" >&2; exit 1; }
[ -f "$KEYSTORE" ] || { echo "keystore not found: $KEYSTORE" >&2; exit 1; }

VCODE="$(echo "$VERSION" | awk -F. '{printf "%d%03d", $1, $2}')"
mkdir -p "$OUT"

build_variant() {
  NAME="$1"; PKG="$2"; SCOPE="$3"; DEBUG_ENTITY="$4"; LABEL="$5"
  W="$OUT/$NAME"
  rm -rf "$W"; mkdir -p "$W/gen/$PKG" "$W/classes" "$W/dex" "$W/build" "$W/assets" "$W/res/values"
  sed "s/^package com.wb.haphonestate;/package $PKG;/; s/input_text.phone_state_debug/$DEBUG_ENTITY/g" \
    "$SRC/src/com/wb/haphonestate/HookMain.java" > "$W/gen/$PKG/HookMain.java"
  sed "s/^package com.wb.haphonestate;/package $PKG;/" \
    "$SRC/src/com/wb/haphonestate/SettingsActivity.java" > "$W/gen/$PKG/SettingsActivity.java"
  cp "$SRC/AndroidManifest.xml" "$W/AndroidManifest.xml"
  sed -i "s/package=\"com.wb.haphonestate\"/package=\"$PKG\"/; s/android:label=\"HA Phone State\"/android:label=\"$LABEL\"/; s/android:versionCode=\"[0-9]*\"/android:versionCode=\"$VCODE\"/; s/android:versionName=\"[^\"]*\"/android:versionName=\"$VERSION\"/; s/__PACKAGE__/$PKG/g" "$W/AndroidManifest.xml"
  echo "$PKG.HookMain" > "$W/assets/xposed_init"
  cat > "$W/res/values/arrays.xml" <<EOF
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string-array name="xposed_scope">
        <item>$SCOPE</item>
    </string-array>
</resources>
EOF
  if ! javac -source 8 -target 8 -nowarn -cp "$ANDROID_JAR$CPSEP$JAR" -d "$W/classes" \
    "$W/gen/$PKG/HookMain.java" "$W/gen/$PKG/SettingsActivity.java" > "$W/javac.log" 2>&1; then
    cat "$W/javac.log" >&2; exit 1
  fi
  CLASSES=(); while IFS= read -r -d '' f; do CLASSES+=("$f"); done < <(find "$W/classes" -name '*.class' -print0)
  "$D8" --min-api 30 --lib "$JAR" --output "$W/dex" "${CLASSES[@]}" 2>&1 | tail -5
  cp "$W/dex/classes.dex" "$W/"
  "$AAPT2" compile --dir "$W/res" -o "$W/res.zip" 2>&1 | tail -5
  "$AAPT2" link -o "$W/base.apk" -I "$ANDROID_JAR" --manifest "$W/AndroidManifest.xml" -A "$W/assets" --auto-add-overlay "$W/res.zip" 2>&1 | tail -5
  python -c 'import zipfile,sys; z=zipfile.ZipFile(sys.argv[1],"a"); z.write(sys.argv[2],"classes.dex"); z.close()' "$W/base.apk" "$W/classes.dex"
  "$ZIPALIGN" -f 4 "$W/base.apk" "$W/aligned.apk"
  "$APKSIGNER" sign --ks "$KEYSTORE" --ks-key-alias "$KS_ALIAS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KEY_PASS" --out "$W/signed.apk" "$W/aligned.apk"
  "$APKSIGNER" verify "$W/signed.apk"
  cp "$W/signed.apk" "$OUT/$NAME.apk"
  echo "BUILT $NAME -> $OUT/$NAME.apk"
}

build_variant "HA-Phone-State-Phone-v$VERSION" "com.wb.haphonestate" "com.android.systemui" "input_text.phone_state_debug" "HA Phone State (Phone)"
build_variant "HA-Phone-State-Pad-v$VERSION" "com.wb.haphonestate.pad" "com.android.systemui" "input_text.ping_ban_shang_bao_diao_shi" "HA Phone State (Pad)"
