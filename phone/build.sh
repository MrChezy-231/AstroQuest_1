#!/usr/bin/env bash
# Packs the phone APK on Linux. Needs ANDROID_HOME, ANDROID_NDK_HOME, the built emulator core
# in $1 and the Bachata S4 APK in $2.
set -euo pipefail
core=$(realpath "$1")
bachata=$(realpath "$2")
root=$(cd "$(dirname "$0")/.." && pwd)
out="$root/build/phone"
llvm="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
tools=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
jar=$(ls "$ANDROID_HOME"/platforms/*/android.jar | sort -V | tail -1)
rm -rf "$out"
mkdir -p "$out"/{lib/arm64-v8a,assets,classes,dex,runtime/host,runtime/drivers/turnip,bachata}

driver=turnip-vauzi-7xx-EMULATOR.zip
unzip -q "$bachata" assets/runtime/runtime.zip "assets/drivers/$driver" \
  lib/arm64-v8a/libbachata_host_loader.so -d "$out/bachata"
unzip -q -o "$out/bachata/assets/runtime/runtime.zip" 'host/*' -d "$out/runtime"
rm -rf "$out"/runtime/host/{shadps4-arm64-fex,fexcore-guest-harness,fexcore-smoke,lib,vulkan}
unzip -q -o "$out/bachata/assets/drivers/$driver" -d "$out/runtime/drivers/turnip"
cp "$out/bachata/lib/arm64-v8a/libbachata_host_loader.so" "$out/lib/arm64-v8a/libastro_ld.so"
"$llvm/llvm-strip" -o "$out/runtime/host/shadps4-arm64-fex" "$core"
aarch64-linux-gnu-gcc -O2 -fPIC -shared "$root/quest-host/runtime/kgsl_compat.c" -lpthread \
  -o "$out/runtime/host/libkgsl_compat.so"
(cd "$out/runtime" && zip -q -r ../assets/runtime.zip .)
sha256sum "$out/assets/runtime.zip" | cut -d' ' -f1 > "$out/assets/runtime.stamp"
cp "$root"/phone/assets/*.png "$out/assets/"

host="$root/quest-host/cpp"
"$llvm/aarch64-linux-android32-clang++" -std=c++20 -O2 -fPIC -shared -static-libstdc++ \
  -I "$host" -I "$root/shadps4-arm64-main/src/core/vr" -I "$root/shadps4-arm64-main/src/input" \
  "$root/phone/cpp/phone_host.cpp" "$host/core_process.cpp" "$host/gl_frames.cpp" "$host/log.cpp" \
  -Wl,--no-undefined -lEGL -lGLESv3 -landroid -lnativewindow -laaudio -llog -lz \
  -o "$out/lib/arm64-v8a/libastrophone.so"

javac -source 11 -target 11 -classpath "$jar" -d "$out/classes" \
  "$root/phone/java/PhoneActivity.java" \
  "$root/phone/java/PortMenu.java" \
  "$root/phone/java/Mods.java" \
  "$root/quest-host/java/com/astrobotquest/vrhost/RuntimeInstaller.java"
"$tools/d8" --lib "$jar" --min-api 32 --output "$out/dex" $(find "$out/classes" -name '*.class')
"$tools/aapt2" link -o "$out/base.apk" -I "$jar" --manifest "$root/phone/AndroidManifest.xml" \
  -A "$out/assets"
cp "$out/dex/classes.dex" "$out/classes.dex"
(cd "$out" && zip -q -r base.apk classes.dex lib)
"$tools/zipalign" -p -f 4 "$out/base.apk" "$out/aligned.apk"
key="$root/phone-key.jks"
[[ -f "$key" ]] || keytool -genkeypair -keystore "$key" -storepass android -keypass android \
  -alias k -keyalg RSA -validity 10000 -dname CN=astrophone
"$tools/apksigner" sign --ks "$key" --ks-pass pass:android --out "$out/astro-phone.apk" "$out/aligned.apk"
ls -la "$out/astro-phone.apk"
