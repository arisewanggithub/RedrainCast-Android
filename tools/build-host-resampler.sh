#!/usr/bin/env bash
set -euo pipefail

[[ "$(uname -s)" == Linux ]] || { echo "Host resampler tests require Linux" >&2; exit 1; }
: "${JAVA_HOME:?JAVA_HOME must identify the test JDK}"
[[ -f "$JAVA_HOME/include/jni.h" && -f "$JAVA_HOME/include/linux/jni_md.h" ]] ||
    { echo "Linux JNI headers are missing from the test JDK" >&2; exit 1; }
for tool in cc c++ make tar xz sha256sum tr; do
    command -v "$tool" >/dev/null || { echo "Missing host build prerequisite: $tool" >&2; exit 1; }
done

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
archive="$root/third_party/ffmpeg-7.1.3.tar.xz"
expected=$(tr -d '[:space:]' < "$root/third_party/ffmpeg-7.1.3.sha256")
[[ "$expected" =~ ^[0-9a-f]{64}$ ]] &&
    printf '%s  %s\n' "$expected" "$archive" | sha256sum --check --status ||
    { echo "Pinned FFmpeg host source checksum mismatch" >&2; exit 1; }

build="$root/build/host-resampler"
mkdir -p "$build/source" "$build/ffmpeg"
tar -xJf "$archive" -C "$build/source"
cd "$build/ffmpeg"
env -i PATH="$PATH" HOME="$build" LC_ALL=C \
    bash "$build/source/ffmpeg-7.1.3/configure" \
    --cc=cc --cxx=c++ --host-cc=cc \
    --disable-everything --disable-autodetect --disable-iconv \
    --disable-programs --disable-doc --disable-network \
    --disable-avcodec --disable-avformat --disable-avdevice \
    --disable-avfilter --disable-swscale --disable-postproc \
    --enable-swresample --enable-avutil \
    --disable-gpl --disable-nonfree --disable-version3 \
    --disable-shared --enable-static --enable-pic \
    --disable-asm --disable-debug \
    --extra-cflags="-O2 -fPIC -ffunction-sections -fdata-sections"
env -i PATH="$PATH" HOME="$build" LC_ALL=C \
    make -j2 libswresample/libswresample.a libavutil/libavutil.a
c++ -std=c++17 -O2 -fPIC -shared -Wall -Wextra -Werror \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    -I"$build/source/ffmpeg-7.1.3" -I"$build/ffmpeg" \
    "$root/app/src/main/cpp/resampler_jni.cpp" \
    libswresample/libswresample.a libavutil/libavutil.a \
    -Wl,--no-undefined -Wl,--exclude-libs,ALL -pthread -lm -ldl \
    -o "$build/libscreencopy_resampler.so"
