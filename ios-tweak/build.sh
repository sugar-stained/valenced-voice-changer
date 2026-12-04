#!/bin/bash
# Builds VoiceChanger.dylib (with the shared voice engine) and a rootless .deb. Runs on macOS with Xcode (GitHub Actions macos runner).
set -euo pipefail
cd "$(dirname "$0")"
rm -rf build && mkdir -p build
[ -d fishhook ] || git clone --depth 1 https://github.com/facebook/fishhook.git fishhook
SDK=$(xcrun --sdk iphoneos --show-sdk-path)
xcrun --sdk iphoneos clang -arch arm64 -isysroot "$SDK" -miphoneos-version-min=14.0 \
  -dynamiclib -fobjc-arc -O2 -Wall -Wno-unused-function -Ifishhook -I../plugins/voice-changer/native \
  -framework Foundation -framework AudioToolbox -framework AVFAudio \
  -install_name @rpath/VoiceChanger.dylib \
  -o build/VoiceChanger.dylib Tweak.m fishhook/fishhook.c
codesign -f -s - build/VoiceChanger.dylib

# Rootless .deb layout (/var/jb/...), as used by cyan and other injectors.
PKG=build/deb
mkdir -p "$PKG/DEBIAN" "$PKG/var/jb/Library/MobileSubstrate/DynamicLibraries"
cp control "$PKG/DEBIAN/control"
cp build/VoiceChanger.dylib VoiceChanger.plist "$PKG/var/jb/Library/MobileSubstrate/DynamicLibraries/"
VERSION=$(grep '^Version:' control | cut -d' ' -f2)
dpkg-deb -Zgzip -b "$PKG" "build/com.jaxman.voicechanger_${VERSION}_iphoneos-arm64.deb"
ls -la build
