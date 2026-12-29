#!/usr/bin/env bash
# Reproducible LGPL-only libmpv + FFmpeg native build recipe for Dialbird Desktop (Linux x86_64).
# Matches the pinned component versions and flags in linux/LINUX-NATIVE-INVENTORY.pin.json:
#   - dav1d 1.5.1 (BSD-2-Clause)
#   - mbedtls 3.6.2 (Apache-2.0)
#   - fribidi 1.0.16 (LGPL-2.1-or-later)
#   - harfbuzz 10.1.0 (MIT)
#   - libass 0.17.3 (ISC)
#   - libplacebo 7.349.0 (LGPL-2.1-or-later)
#   - ffmpeg 7.1.1 / n7.1.1 (LGPL-3.0-or-later; --enable-version3, ZERO --enable-gpl / --enable-nonfree)
#   - mpv 0.41.0 / commit 41f6a645068483470267271e1d09966ca3b9f413 (LGPL-2.1-or-later; -Dgpl=false -Dlibmpv=true -Dcplayer=false)
#
# Usage:
#   ./linux/scripts/build_linux_lgpl_mpv.sh [--work-dir DIR] [--out-dir DIR] [--source-zip FILE] [--app-version X.Y.Z]
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LINUX_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
REPO_ROOT="$(cd "${LINUX_DIR}/.." && pwd)"

WORK_DIR="${DIALBIRD_LINUX_MPV_WORK:-${LINUX_DIR}/build/mpv-lgpl-work}"
OUT_DIR="${DIALBIRD_LINUX_MPV_OUT:-${LINUX_DIR}/.tools/mpv-lgpl}"
SOURCE_ZIP=""
APP_VERSION=""
JOBS="$(nproc 2>/dev/null || echo 4)"

while [[ $# -gt 0 ]]; do
    case "$1" in
        --work-dir) WORK_DIR="$2"; shift 2 ;;
        --out-dir) OUT_DIR="$2"; shift 2 ;;
        --source-zip) SOURCE_ZIP="$2"; shift 2 ;;
        --app-version) APP_VERSION="$2"; shift 2 ;;
        --jobs) JOBS="$2"; shift 2 ;;
        *) echo "Unknown option: $1" >&2; exit 2 ;;
    esac
done

if [[ -z "${APP_VERSION}" && -f "${REPO_ROOT}/android/gradle.properties" ]]; then
    APP_VERSION="$(grep -E '^\s*dialbirdVersionName\s*=' "${REPO_ROOT}/android/gradle.properties" | head -n1 | cut -d= -f2 | tr -d '[:space:]')"
fi
APP_VERSION="${APP_VERSION:-3.9.1}"

ARCHIVES_DIR="${WORK_DIR}/archives"
SRC_DIR="${WORK_DIR}/src"
PREFIX="${WORK_DIR}/prefix"
mkdir -p "${ARCHIVES_DIR}" "${SRC_DIR}" "${PREFIX}" "${OUT_DIR}"

export PKG_CONFIG_PATH="${PREFIX}/lib/pkgconfig:${PREFIX}/lib64/pkgconfig:${PREFIX}/lib/x86_64-linux-gnu/pkgconfig:${PKG_CONFIG_PATH:-}"
export LD_LIBRARY_PATH="${PREFIX}/lib:${PREFIX}/lib64:${LD_LIBRARY_PATH:-}"
export PATH="${PREFIX}/bin:${PATH}"

DAV1D_VER="1.5.1"
DAV1D_SHA256="fa635e2bdb25147b1384007c83e15de44c589582bb3b9a53fc1579cb9d74b695"
MBEDTLS_VER="3.6.2"
MBEDTLS_SHA256="8b54fb9bcf4d5a7078028e0520acddefb7900b3e66fec7f7175bb5b7d85ccdca"
FRIBIDI_VER="1.0.16"
FRIBIDI_SHA256="1b1cde5b235d40479e91be2f0e88a309e3214c8ab470ec8a2744d82a5a9ea05c"
HARFBUZZ_VER="10.1.0"
HARFBUZZ_SHA256="6ce3520f2d089a33cef0fc48321334b8e0b72141f6a763719aaaecd2779ecb82"
LIBASS_VER="0.17.3"
LIBASS_SHA256="eae425da50f0015c21f7b3a9c7262a910f0218af469e22e2931462fed3c50959"
LIBPLACEBO_TAG="v7.349.0"
LIBPLACEBO_COMMIT="9c4b6bbd7a1e223ffdd61affc4e5d463d42d4345"
FFMPEG_TAG="n7.1.1"
FFMPEG_SHA256="f117507dc501f2a6c11f9241d8d0c3213846cfad91764361af37befd6b6c523d"
MPV_VER="0.41.0"
MPV_COMMIT="41f6a645068483470267271e1d09966ca3b9f413"
MPV_SHORT="41f6a6450684"
MPV_SHA256="ecc4ab14c4cac50fd5bd01c6451fdd40841804a55f8e2a445738c41f06b85698"

verify_sha256() {
    local file="$1"
    local expected="$2"
    local actual=""
    if command -v sha256sum >/dev/null 2>&1; then
        actual="$(sha256sum "${file}" | awk '{print tolower($1)}')"
    else
        actual="$(shasum -a 256 "${file}" | awk '{print tolower($1)}')"
    fi
    if [[ "${actual}" != "${expected}" ]]; then
        echo "ERROR: SHA-256 mismatch for ${file}: expected ${expected}, got ${actual}" >&2
        return 1
    fi
}

fetch_archive() {
    local url="$1"
    local dest="$2"
    local expected_sha256="$3"
    if [[ ! -f "${dest}" ]]; then
        echo "Downloading ${url} -> ${dest}"
        curl --proto '=https' --proto-redir '=https' -fsSL --retry 3 --retry-delay 5 -o "${dest}.tmp" "${url}"
        verify_sha256 "${dest}.tmp" "${expected_sha256}" || { rm -f "${dest}.tmp"; exit 1; }
        mv -f "${dest}.tmp" "${dest}"
    else
        verify_sha256 "${dest}" "${expected_sha256}"
    fi
}

echo "=== 1/9 Fetching and verifying pinned upstream source archives ==="
fetch_archive "https://code.videolan.org/videolan/dav1d/-/archive/${DAV1D_VER}/dav1d-${DAV1D_VER}.tar.gz" \
    "${ARCHIVES_DIR}/dav1d-${DAV1D_VER}.tar.gz" "${DAV1D_SHA256}"
fetch_archive "https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-${MBEDTLS_VER}/mbedtls-${MBEDTLS_VER}.tar.bz2" \
    "${ARCHIVES_DIR}/mbedtls-${MBEDTLS_VER}.tar.bz2" "${MBEDTLS_SHA256}"
fetch_archive "https://github.com/fribidi/fribidi/releases/download/v${FRIBIDI_VER}/fribidi-${FRIBIDI_VER}.tar.xz" \
    "${ARCHIVES_DIR}/fribidi-${FRIBIDI_VER}.tar.xz" "${FRIBIDI_SHA256}"
fetch_archive "https://github.com/harfbuzz/harfbuzz/releases/download/${HARFBUZZ_VER}/harfbuzz-${HARFBUZZ_VER}.tar.xz" \
    "${ARCHIVES_DIR}/harfbuzz-${HARFBUZZ_VER}.tar.xz" "${HARFBUZZ_SHA256}"
fetch_archive "https://github.com/libass/libass/releases/download/${LIBASS_VER}/libass-${LIBASS_VER}.tar.xz" \
    "${ARCHIVES_DIR}/libass-${LIBASS_VER}.tar.xz" "${LIBASS_SHA256}"
fetch_archive "https://github.com/FFmpeg/FFmpeg/archive/refs/tags/${FFMPEG_TAG}.tar.gz" \
    "${ARCHIVES_DIR}/ffmpeg-${FFMPEG_TAG}.tar.gz" "${FFMPEG_SHA256}"
fetch_archive "https://github.com/mpv-player/mpv/archive/${MPV_COMMIT}.tar.gz" \
    "${ARCHIVES_DIR}/mpv-${MPV_VER}-${MPV_SHORT}.tar.gz" "${MPV_SHA256}"

LIBPLACEBO_TAR="${ARCHIVES_DIR}/libplacebo-${LIBPLACEBO_TAG}-with-submodules.tar.gz"
if [[ ! -f "${LIBPLACEBO_TAR}" ]]; then
    echo "Fetching libplacebo ${LIBPLACEBO_TAG} at pinned commit ${LIBPLACEBO_COMMIT} with submodules..."
    rm -rf "${SRC_DIR}/libplacebo-clone"
    git init -q "${SRC_DIR}/libplacebo-clone"
    git -C "${SRC_DIR}/libplacebo-clone" fetch --no-tags --depth 1 \
        https://code.videolan.org/videolan/libplacebo.git "${LIBPLACEBO_COMMIT}"
    ACTUAL_PLACEBO_COMMIT="$(git -C "${SRC_DIR}/libplacebo-clone" rev-parse 'FETCH_HEAD^{commit}')"
    if [[ "${ACTUAL_PLACEBO_COMMIT}" != "${LIBPLACEBO_COMMIT}" ]]; then
        echo "ERROR: libplacebo commit mismatch: expected ${LIBPLACEBO_COMMIT}, got ${ACTUAL_PLACEBO_COMMIT}" >&2
        exit 1
    fi
    git -C "${SRC_DIR}/libplacebo-clone" -c advice.detachedHead=false checkout -q --detach "${LIBPLACEBO_COMMIT}"
    git -C "${SRC_DIR}/libplacebo-clone" submodule update --init --recursive --depth 1
    if git -C "${SRC_DIR}/libplacebo-clone" submodule status --recursive | grep -Eq '^[+U-]'; then
        echo "ERROR: libplacebo submodule checkout is uninitialized or mismatched" >&2
        exit 1
    fi
    tar --exclude-vcs -czf "${LIBPLACEBO_TAR}.tmp" -C "${SRC_DIR}" libplacebo-clone
    mv -f "${LIBPLACEBO_TAR}.tmp" "${LIBPLACEBO_TAR}"
fi

echo "=== 2/9 Building dav1d ${DAV1D_VER} (static) ==="
rm -rf "${SRC_DIR}/dav1d" && mkdir -p "${SRC_DIR}/dav1d"
tar -xf "${ARCHIVES_DIR}/dav1d-${DAV1D_VER}.tar.gz" --strip-components=1 -C "${SRC_DIR}/dav1d"
meson setup "${SRC_DIR}/dav1d/build" "${SRC_DIR}/dav1d" \
    --prefix="${PREFIX}" --libdir=lib --buildtype=release \
    --default-library=static -Denable_tools=false -Denable_tests=false -Denable_examples=false
ninja -C "${SRC_DIR}/dav1d/build" -j"${JOBS}" install

echo "=== 3/9 Building mbedtls ${MBEDTLS_VER} (static) ==="
rm -rf "${SRC_DIR}/mbedtls" && mkdir -p "${SRC_DIR}/mbedtls"
tar -xf "${ARCHIVES_DIR}/mbedtls-${MBEDTLS_VER}.tar.bz2" --strip-components=1 -C "${SRC_DIR}/mbedtls"
cmake -S "${SRC_DIR}/mbedtls" -B "${SRC_DIR}/mbedtls/build" -G Ninja \
    -DCMAKE_INSTALL_PREFIX="${PREFIX}" -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DENABLE_TESTING=OFF -DENABLE_PROGRAMS=OFF \
    -DUSE_STATIC_MBEDTLS_LIBRARY=ON -DUSE_SHARED_MBEDTLS_LIBRARY=OFF
ninja -C "${SRC_DIR}/mbedtls/build" -j"${JOBS}" install

echo "=== 4/9 Building fribidi ${FRIBIDI_VER} (shared LGPL-2.1+) ==="
rm -rf "${SRC_DIR}/fribidi" && mkdir -p "${SRC_DIR}/fribidi"
tar -xf "${ARCHIVES_DIR}/fribidi-${FRIBIDI_VER}.tar.xz" --strip-components=1 -C "${SRC_DIR}/fribidi"
meson setup "${SRC_DIR}/fribidi/build" "${SRC_DIR}/fribidi" \
    --prefix="${PREFIX}" --libdir=lib --buildtype=release \
    --default-library=shared -Ddocs=false -Dtests=false -Dbin=false
ninja -C "${SRC_DIR}/fribidi/build" -j"${JOBS}" install

echo "=== 5/9 Building harfbuzz ${HARFBUZZ_VER} (static) ==="
rm -rf "${SRC_DIR}/harfbuzz" && mkdir -p "${SRC_DIR}/harfbuzz"
tar -xf "${ARCHIVES_DIR}/harfbuzz-${HARFBUZZ_VER}.tar.xz" --strip-components=1 -C "${SRC_DIR}/harfbuzz"
meson setup "${SRC_DIR}/harfbuzz/build" "${SRC_DIR}/harfbuzz" \
    --prefix="${PREFIX}" --libdir=lib --buildtype=release \
    --default-library=static -Dtests=disabled -Ddocs=disabled -Dutilities=disabled \
    -Dglib=disabled -Dgobject=disabled -Dcairo=disabled -Dicu=disabled -Dfreetype=enabled
ninja -C "${SRC_DIR}/harfbuzz/build" -j"${JOBS}" install

echo "=== 6/9 Building libass ${LIBASS_VER} (shared ISC) ==="
rm -rf "${SRC_DIR}/libass" && mkdir -p "${SRC_DIR}/libass"
tar -xf "${ARCHIVES_DIR}/libass-${LIBASS_VER}.tar.xz" --strip-components=1 -C "${SRC_DIR}/libass"
(
    cd "${SRC_DIR}/libass"
    ./configure --prefix="${PREFIX}" --libdir="${PREFIX}/lib" \
        --enable-shared --disable-static --disable-libunibreak \
        LDFLAGS="-Wl,-rpath,\$ORIGIN"
    make -j"${JOBS}" install
)

echo "=== 7/9 Building libplacebo ${LIBPLACEBO_TAG} (shared LGPL-2.1+) ==="
rm -rf "${SRC_DIR}/libplacebo" && mkdir -p "${SRC_DIR}/libplacebo"
tar -xf "${LIBPLACEBO_TAR}" --strip-components=1 -C "${SRC_DIR}/libplacebo"
meson setup "${SRC_DIR}/libplacebo/build" "${SRC_DIR}/libplacebo" \
    --prefix="${PREFIX}" --libdir=lib --buildtype=release \
    --default-library=shared -Ddemos=false -Dtests=false \
    -Dvulkan=enabled -Dopengl=enabled -Dshaderc=disabled -Dglslang=disabled -Dlcms=disabled \
    -Dc_link_args="-Wl,-rpath,\$ORIGIN" -Dcpp_link_args="-Wl,-rpath,\$ORIGIN"
ninja -C "${SRC_DIR}/libplacebo/build" -j"${JOBS}" install

echo "=== 8/9 Building FFmpeg ${FFMPEG_TAG} (LGPL-3.0-or-later; NO GPL, NO nonfree) ==="
rm -rf "${SRC_DIR}/ffmpeg" && mkdir -p "${SRC_DIR}/ffmpeg"
tar -xf "${ARCHIVES_DIR}/ffmpeg-${FFMPEG_TAG}.tar.gz" --strip-components=1 -C "${SRC_DIR}/ffmpeg"
(
    cd "${SRC_DIR}/ffmpeg"
    ./configure \
        --prefix="${PREFIX}" \
        --libdir="${PREFIX}/lib" \
        --enable-shared \
        --disable-static \
        --enable-version3 \
        --disable-gpl \
        --disable-nonfree \
        --disable-programs \
        --disable-doc \
        --enable-libdav1d \
        --enable-mbedtls \
        --enable-vaapi \
        --enable-vdpau \
        --extra-cflags="-I${PREFIX}/include -fPIC" \
        --extra-ldflags="-L${PREFIX}/lib -Wl,-rpath,\$ORIGIN"
    make -j"${JOBS}" install
)

echo "=== 9/9 Building mpv ${MPV_VER} (${MPV_SHORT}, LGPL-2.1+; -Dgpl=false -Dlibmpv=true -Dcplayer=false) ==="
rm -rf "${SRC_DIR}/mpv" && mkdir -p "${SRC_DIR}/mpv"
tar -xf "${ARCHIVES_DIR}/mpv-${MPV_VER}-${MPV_SHORT}.tar.gz" --strip-components=1 -C "${SRC_DIR}/mpv"
meson setup "${SRC_DIR}/mpv/build" "${SRC_DIR}/mpv" \
    --prefix="${PREFIX}" --libdir=lib --buildtype=release \
    --default-library=shared \
    -Dgpl=false \
    -Dlibmpv=true \
    -Dcplayer=false \
    -Dtests=false \
    -Dmanpage-build=disabled \
    -Dhtml-build=disabled \
    -Dpdf-build=disabled \
    -Drubberband=disabled \
    -Ddvdnav=disabled \
    -Dlcms2=disabled \
    -Dlua=disabled \
    -Djavascript=disabled \
    -Degl=enabled \
    -Dgl=enabled \
    -Dvulkan=enabled \
    -Dvaapi=enabled \
    -Dalsa=enabled \
    -Dpulse=enabled \
    -Dpipewire=enabled \
    -Dc_link_args="-Wl,-rpath,\$ORIGIN"
ninja -C "${SRC_DIR}/mpv/build" -j"${JOBS}" install

echo "=== Staging SONAME-normalized shared libraries with \$ORIGIN RUNPATH ==="
rm -f "${OUT_DIR}"/*.so*
BUNDLED_SONAMES=(
    "libass.so.9"
    "libavcodec.so.61"
    "libavdevice.so.61"
    "libavfilter.so.10"
    "libavformat.so.61"
    "libavutil.so.59"
    "libfribidi.so.0"
    "libmpv.so.2"
    "libplacebo.so.349"
    "libswresample.so.5"
    "libswscale.so.8"
)
for soname in "${BUNDLED_SONAMES[@]}"; do
    src_lib="$(readlink -f "${PREFIX}/lib/${soname}")"
    if [[ ! -f "${src_lib}" ]]; then
        echo "Missing expected built library: ${PREFIX}/lib/${soname}" >&2
        exit 1
    fi
    cp -f "${src_lib}" "${OUT_DIR}/${soname}"
    chmod 0644 "${OUT_DIR}/${soname}"
    if command -v patchelf >/dev/null 2>&1; then
        patchelf --set-rpath '$ORIGIN' "${OUT_DIR}/${soname}"
    fi
done

echo "=== Verifying zero GPL/nonfree markers & positive -Dgpl=false ==="
python3 -B - "${OUT_DIR}" "${REPO_ROOT}/android/scripts/gpl-prohibited-markers.json" <<'PY'
import json, pathlib, re, sys

out_dir = pathlib.Path(sys.argv[1])
cfg = json.loads(pathlib.Path(sys.argv[2]).read_text(encoding="utf-8"))
forbidden = [m.encode("ascii") for m in cfg["forbidden_gpl_markers"]]
feat_re = re.compile(rb"List of enabled features:\s*([^\x00\r\n]+)")
cfg_re = re.compile(rb"Configuration:\s*([^\x00\r\n]+)")

for lib in sorted(out_dir.glob("*.so*")):
    data = lib.read_bytes()
    lower = data.lower()
    for m in forbidden:
        if m.lower() in lower:
            raise SystemExit(f"FORBIDDEN GPL marker {m.decode()} found in {lib}")
    if lib.name.startswith("libmpv"):
        for fm in feat_re.finditer(data):
            if "gpl" in fm.group(1).decode("latin1", "ignore").split():
                raise SystemExit(f"FORBIDDEN mpv 'gpl' feature token in {lib}")
        if not any(b"-Dgpl=false" in cm.group(1) for cm in cfg_re.finditer(data)):
            raise SystemExit(f"Missing positive -Dgpl=false in {lib}")
print(f"Verified LGPL-only build across {len(list(out_dir.glob('*.so*')))} Linux shared libraries.")
PY

if [[ -n "${SOURCE_ZIP}" ]]; then
    echo "=== Packaging companion LGPL source archive -> ${SOURCE_ZIP} ==="
    python3 -B - "${SOURCE_ZIP}" "${APP_VERSION}" "${BASH_SOURCE[0]}" "${ARCHIVES_DIR}" "${PREFIX}/lib" "${OUT_DIR}" <<'PY'
import hashlib, json, os, pathlib, sys, zipfile

dst_zip = pathlib.Path(sys.argv[1])
app_version = sys.argv[2]
recipe_path = pathlib.Path(sys.argv[3])
archives_dir = pathlib.Path(sys.argv[4])
prefix_lib = pathlib.Path(sys.argv[5])
out_dir = pathlib.Path(sys.argv[6])

def sha256_file(p: pathlib.Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

source_archives = []
for arc in sorted(archives_dir.iterdir()):
    if arc.is_file():
        source_archives.append({
            "filename": f"archives/{arc.name}",
            "size_bytes": arc.stat().st_size,
            "sha256": sha256_file(arc),
        })

bundled_libs = []
for so in sorted(out_dir.glob("*.so*")):
    real = (prefix_lib / so.name).resolve()
    bundled_libs.append({
        "filename": real.name if real.is_file() else so.name,
        "size_bytes": so.stat().st_size,
        "sha256": sha256_file(so),
    })

manifest = {
    "app_version": app_version,
    "platform": "linux-x86_64",
    "build_recipe": "build_linux_lgpl_mpv.sh",
    "lgpl_configuration": {
        "mpv": {"version": "0.41.0", "commit": "41f6a645068483470267271e1d09966ca3b9f413", "license": "LGPL-2.1-or-later", "flags": "-Dgpl=false -Dlibmpv=true -Dcplayer=false"},
        "ffmpeg": {"version": "7.1.1", "tag": "n7.1.1", "license": "LGPL-3.0-or-later", "flags": "--enable-version3 (zero --enable-gpl / --enable-nonfree)"},
        "libplacebo": {"version": "7.349.0", "tag": "v7.349.0", "license": "LGPL-2.1-or-later"},
        "fribidi": {"version": "1.0.16", "tag": "v1.0.16", "license": "LGPL-2.1-or-later"},
        "libass": {"version": "0.17.3", "tag": "0.17.3", "license": "ISC"},
        "harfbuzz": {"version": "10.1.0", "tag": "10.1.0", "license": "MIT"},
        "dav1d": {"version": "1.5.1", "tag": "1.5.1", "license": "BSD-2-Clause"},
        "mbedtls": {"version": "3.6.2", "tag": "mbedtls-3.6.2", "license": "Apache-2.0"},
    },
    "source_archives": source_archives,
    "bundled_shared_libraries": bundled_libs,
}

dst_zip.parent.mkdir(parents=True, exist_ok=True)
with zipfile.ZipFile(dst_zip, "w", compression=zipfile.ZIP_DEFLATED) as zf:
    zf.writestr("MANIFEST.json", json.dumps(manifest, indent=2) + "\n")
    zf.write(recipe_path, "build_linux_lgpl_mpv.sh")
    for arc in sorted(archives_dir.iterdir()):
        if arc.is_file():
            zf.write(arc, f"archives/{arc.name}")
print(f"Wrote companion Linux LGPL source archive: {dst_zip}")
PY
fi

echo "Done. Staged Linux LGPL libmpv closure in ${OUT_DIR}"
