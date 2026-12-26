#!/bin/bash
# Puts every native-player emulator (libretro Android arm64 cores) into
# android/app/src/main/jniLibs/arm64-v8a so the release APK has them built in.
# Run before `flutter build apk --release`. Cores are GPL/various open licences
# (see https://docs.libretro.com/); the app stays free.
set -euo pipefail
J="$(cd "$(dirname "$0")/.." && pwd)/android/app/src/main/jniLibs/arm64-v8a"
CORES="mupen64plus_next_gles3 fceumm snes9x gambatte mgba melonds genesis_plus_gx smsplus picodrive mednafen_pce mednafen_pcfx stella2014 a5200 prosystem handy virtualjaguar mednafen_wswan mednafen_ngp mednafen_vb gearcoleco vice_x64sc vice_xvic vice_xplus4 pcsx_rearmed ppsspp opera puae dosbox_pure fbneo mame2003_plus mame2003 fbalpha2012_cps1 fbalpha2012_cps2 fuse cap32 atari800 hatari bluemsx px68k freeintv o2em vecx freechaf potator sameduck pokemini tic80 theodore b2 applewin amiarcadia neocd eka2l1"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
mkdir -p "$J"
for c in $CORES; do
  [ -s "$J/lib${c}_libretro_android.so" ] && [ "${FORCE:-0}" != 1 ] && continue
  curl -sfL -o "$T/$c.zip" "https://buildbot.libretro.com/nightly/android/latest/arm64-v8a/${c}_libretro_android.so.zip"
  unzip -qo "$T/$c.zip" -d "$T/$c"
  cp "$T/$c/${c}_libretro_android.so" "$J/lib${c}_libretro_android.so"
  echo "core $c"
done
# PSP support files (fonts, flash0); unpacked into the cores' system folder on first PSP game.
A="$(dirname "$J")/../assets/native"; mkdir -p "$A"
[ -s "$A/PPSSPP.zip" ] || curl -sfL -o "$A/PPSSPP.zip" https://buildbot.libretro.com/assets/system/PPSSPP.zip
