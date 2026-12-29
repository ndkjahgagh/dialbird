#!/usr/bin/env bash
# Build on Linux x86_64 with Android NDK r30, Rust 1.92.0 (armv7-linux-androideabi),
# cmake, ninja-build, gcc, g++, git, curl, unzip, pkg-config, autoconf, automake,
# autopoint, gettext, libtool-bin, gperf, ragel, meson, make and Python 3.
set -euo pipefail

android=$(cd "$(dirname "$0")/.." && pwd)
out=${1:-"$android/app/src/main/jniLibs/armeabi-v7a"}
out=$(realpath -m -- "$out")
python3 "$android/scripts/publish-armv7-generation.py" check "$out"
ndk=${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Linux NDK r30 installation}
grep -Eq '^Pkg.Revision[[:space:]]*=[[:space:]]*30\.0\.16248370[[:space:]]*$' "$ndk/source.properties"
export PATH="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
rustc +1.92.0 --version
work=$(mktemp -d)
mkdir -p "$work/result" "$work/reference" "$work/staged"
trap 'rm -rf -- "$work"' EXIT
cd "$work"

checkout() {
    local project=$1 commit=$2 dir=$3
    git init -q "$dir"
    git -C "$dir" fetch --depth 1 "https://github.com/$project.git" "$commit"
    git -C "$dir" -c advice.detachedHead=false checkout -q --detach "$commit"
}
checkout peerless2012/libass-android 504f64a325059ab5188c4c9d0eddc99c9356a23a subtitles
git -C subtitles submodule update --init --recursive --depth 1
checkout suyash192/ExoplayerHdrUtils a791274f137b301fd9c0b7eb47d4fd18dbacbe30 hdr
checkout kunai974/libmpv-android-lgpl a6bce1d7038a3f0cb58c64f784234c70a632d582 player
checkout mpv-player/mpv 41f6a645068483470267271e1d09966ca3b9f413 mpv
checkout FFmpeg/FFmpeg bf1b838f2ab88b4f8fd83443325c782ea0e0f7fa ffmpeg

read -r aar_filename aar_sha256 aar_repo aar_tag < <(
    python3 -B -c '
import json, pathlib, sys
inv = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))["aar_artifact"]
print(inv["filename"], inv["sha256"], inv["recipe_repo"], inv["recipe_tag"])
' "$android/app/src/main/assets/licenses/ANDROID-NATIVE-INVENTORY.json"
)
aar="$android/app/libs/$aar_filename"
if [[ ! -f "$aar" ]]; then
    aar="$work/libmpv.aar"
    curl --proto '=https' --proto-redir '=https' -fL --retry 3 -o "$aar" "${aar_repo}/releases/download/${aar_tag}/${aar_filename}"
fi
printf '%s  %s\n' "$aar_sha256" "$aar" | sha256sum -c -
for name in libmpv.so libavcodec.so; do
    unzip -p "$aar" "jni/armeabi-v7a/$name" > "reference/$name"
done

cc=armv7a-linux-androideabi24-clang
cxx=armv7a-linux-androideabi24-clang++
flags=(-O2 -fPIC -shared -Wl,--build-id=sha1,-z,max-page-size=16384,-z,relro,-z,now,-z,defs)
libdir="$ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/arm-linux-androideabi"
"$cxx" "${flags[@]}" -nostdlib++ -Wl,-soname,libc++_shared.so -Wl,--whole-archive \
    "$libdir/libc++_static.a" "$libdir/libc++abi.a" -Wl,--no-whole-archive \
    -lm -ldl -o result/libc++_shared.so
"$cxx" "${flags[@]}" -std=c++17 -Wl,-soname,libplayer.so -Impv/include -Iffmpeg \
    player/libmpv/src/main/cpp/*.cpp -Lreference -lmpv -lavcodec -llog -o result/libplayer.so

cp "$android/scripts/armv7-dovi.Cargo.lock" hdr/libdovi-android/Cargo.lock
(
    cd hdr/libdovi-android
    export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$cc"
    export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS='-C link-arg=-Wl,--build-id=sha1,-z,max-page-size=16384'
    export CC_armv7_linux_androideabi="$cc" AR_armv7_linux_androideabi=llvm-ar
    cargo +1.92.0 build --release --locked --target armv7-linux-androideabi
    cp target/armv7-linux-androideabi/release/libdovi_android.so "$work/result"
)

src="$work/subtitles/lib_ass/src/main/cpp"
build="$work/ass-build"
export NOCONFIGURE=1 CMAKE_BUILD_PARALLEL_LEVEL=${JOBS:-4} MAKEFLAGS="-j${JOBS:-4}"
# The pinned FriBidi release builds manpages even with --disable-docs.
sed -i '/^SUBDIRS =/s/ doc / /' "$src/libass-cmake/src/fribidi/Makefile.am"
for lib in unibreak fribidi fontconfig ass; do
    (cd "$src/libass-cmake/src/$lib" && ./autogen.sh)
done
(cd "$src/libass-cmake/src/expat/expat" && ./buildconf.sh)
mkdir -p "$build/lib/pkgconfig"
# FreeType uses the NDK zlib. Its .pc file needs this entry during cross-configuration.
cat > "$build/lib/pkgconfig/zlib.pc" <<'PC'
Name: zlib
Description: Android NDK platform zlib
Version: 1.3.2.1
Libs: -lz
PC
cmake -S "$src" -B "$build" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=armeabi-v7a -DANDROID_PLATFORM=android-24 -DANDROID_STL=c++_shared \
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_FLAGS=-O2 -DCMAKE_CXX_FLAGS=-O2 \
    '-DCMAKE_SHARED_LINKER_FLAGS=-Wl,--build-id=sha1,-z,max-page-size=16384'
cmake --build "$build" --target ass
cp "$build/libass.so" result/
"$cc" "${flags[@]}" -Wl,-soname,libasskt.so -I"$build/include" \
    subtitles/lib_ass_kt/src/main/cpp/AssKt.c -Lresult -lass -landroid -ljnigraphics -lGLESv2 -lz -llog \
    -o result/libasskt.so

expected_libs=(libass.so libasskt.so libc++_shared.so libdovi_android.so libplayer.so)
forbidden_re="$(
    python3 -B -c '
import json, pathlib, re, sys
cfg = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
markers = cfg["forbidden_gpl_markers"]
if not markers:
    raise SystemExit("Empty forbidden_gpl_markers")
print("(" + "|".join(re.escape(m) for m in markers) + ")")
' "$android/scripts/gpl-prohibited-markers.json"
)"

for name in "${expected_libs[@]}"; do
    file="result/$name"
    if [[ ! -f "$file" ]]; then
        echo "ERROR: Expected built library missing: $file" >&2
        exit 1
    fi
    # Capture llvm-strings output instead of piping into grep -q under pipefail (early grep exit sends SIGPIPE=141).
    strings_out="$work/staged/$name.strings"
    llvm-strings "$file" > "$strings_out"
    set +e
    grep -Eiq -- "$forbidden_re" "$strings_out"
    grep_rc=$?
    set -e
    if [[ "$grep_rc" -eq 0 ]]; then
        echo "ERROR: Prohibited GPL/nonfree marker found in $file:" >&2
        grep -Ein -- "$forbidden_re" "$strings_out" >&2 || true
        exit 1
    elif [[ "$grep_rc" -ne 1 ]]; then
        echo "ERROR: Marker scan failed (grep rc=$grep_rc) for $file" >&2
        exit 1
    fi
    rm -f -- "$strings_out"

    staged="$work/staged/$name"
    cp -- "$file" "$staged"
    # AGP extracts SYMBOL_TABLE metadata from .symtab before stripping the installed runtime.
    llvm-strip --strip-debug "$staged"

    notes_out=$(llvm-readelf -n "$staged")
    grep -F 'Build ID:' <<<"$notes_out"

    sections_out=$(llvm-readelf -SW "$staged")
    grep -E '\.symtab[[:space:]]+SYMTAB' <<<"$sections_out"
done

python3 "$android/scripts/publish-armv7-generation.py" publish "$work/staged" "$out" "${expected_libs[@]}"
