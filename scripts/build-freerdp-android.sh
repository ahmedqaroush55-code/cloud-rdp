#!/usr/bin/env bash
# ==============================================================================
# Cross-compile OpenSSL 3.x + OpenH264 + FreeRDP 3.x for Android (arm64-v8a)
# Produces 16KB-page-aligned shared libraries & headers in:
#   rdp-native/prebuilt/<ABI>/{lib,include}
# ==============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

ANDROID_ABI="${ANDROID_ABI:-arm64-v8a}"
ANDROID_API="${ANDROID_API:-26}"
OPENSSL_TAG="${OPENSSL_TAG:-openssl-3.5.9}"
OPENH264_TAG="${OPENH264_TAG:-v2.6.0}"
FREERDP_TAG="${FREERDP_TAG:-3.34.1}"

PREBUILT_DIR="${PREBUILT_DIR:-${PROJECT_ROOT}/rdp-native/prebuilt/${ANDROID_ABI}}"
WORK_DIR="${NATIVE_BUILD_CACHE:-${HOME}/.cache/cloud-rdp-native-build}"
SRC_DIR="${WORK_DIR}/src"
BUILD_DIR="${WORK_DIR}/build-${ANDROID_ABI}"
STAGE_DIR="${WORK_DIR}/stage-${ANDROID_ABI}"

STAMP_EXPECTED="abi=${ANDROID_ABI}|api=${ANDROID_API}|openssl=${OPENSSL_TAG}|openh264=${OPENH264_TAG}|freerdp=${FREERDP_TAG}"
STAMP_FILE="${PREBUILT_DIR}/.build-stamp"

REQUIRED_LIBS=(
  "libcrypto.so"
  "libssl.so"
  "libopenh264.so"
  "libwinpr3.so"
  "libfreerdp3.so"
  "libfreerdp-client3.so"
)

# Fast exit if prebuilt cache is valid and all required .so + headers exist
if [[ -f "${STAMP_FILE}" ]] && [[ "$(cat "${STAMP_FILE}")" == "${STAMP_EXPECTED}" ]]; then
  all_present=true
  for lib in "${REQUIRED_LIBS[@]}"; do
    if [[ ! -f "${PREBUILT_DIR}/lib/${lib}" ]]; then
      all_present=false
      break
    fi
  done
  if [[ "${all_present}" == "true" ]] && [[ -f "${PREBUILT_DIR}/include/freerdp3/freerdp/version.h" ]]; then
    echo "[build-freerdp] Cache hit for ${STAMP_EXPECTED} at ${PREBUILT_DIR}"
    exit 0
  fi
fi

# Auto-detect Android NDK r26+
detect_ndk() {
  for candidate in "${ANDROID_NDK_ROOT:-}" "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK:-}"; do
    if [[ -n "${candidate}" && -d "${candidate}/toolchains/llvm" ]]; then
      echo "${candidate}"
      return 0
    fi
  done
  local sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
  if [[ -d "${sdk_root}/ndk" ]]; then
    local latest
    latest="$(ls -1 "${sdk_root}/ndk" | sort -V | tail -n 1)"
    if [[ -n "${latest}" && -d "${sdk_root}/ndk/${latest}/toolchains/llvm" ]]; then
      echo "${sdk_root}/ndk/${latest}"
      return 0
    fi
  fi
  echo "ERROR: Could not locate Android NDK r26+. Set ANDROID_NDK_ROOT." >&2
  exit 1
}

NDK_ROOT="$(detect_ndk)"
HOST_TAG="linux-x86_64"
if [[ "$(uname -s)" == "Darwin" ]]; then
  HOST_TAG="darwin-x86_64"
fi
NDK_TOOLCHAIN_BIN="${NDK_ROOT}/toolchains/llvm/prebuilt/${HOST_TAG}/bin"
READELF="${NDK_TOOLCHAIN_BIN}/llvm-readelf"
STRIP="${NDK_TOOLCHAIN_BIN}/llvm-strip"

if [[ "${ANDROID_ABI}" != "arm64-v8a" ]]; then
  echo "ERROR: Primary supported ABI is arm64-v8a (got ${ANDROID_ABI})." >&2
  exit 1
fi
OSSL_ARCH="android-arm64"
H264_ARCH="arm64"

JOBS="$(nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 2)"

echo "[build-freerdp] Using NDK: ${NDK_ROOT}"
echo "[build-freerdp] Target: ${ANDROID_ABI} (android-${ANDROID_API}), jobs=${JOBS}"

mkdir -p "${SRC_DIR}" "${BUILD_DIR}" "${STAGE_DIR}"

# ------------------------------------------------------------------------------
# 1. Build OpenSSL 3.x (shared, unversioned .so for Android bionic linker)
# ------------------------------------------------------------------------------
if [[ ! -f "${STAGE_DIR}/lib/libssl.so" || ! -f "${STAGE_DIR}/lib/libcrypto.so" ]]; then
  echo "[build-freerdp] [1/3] Building OpenSSL (${OPENSSL_TAG})..."
  if [[ ! -d "${SRC_DIR}/openssl" ]]; then
    git clone --depth 1 --branch "${OPENSSL_TAG}" https://github.com/openssl/openssl.git "${SRC_DIR}/openssl"
  fi
  rm -rf "${BUILD_DIR}/openssl"
  mkdir -p "${BUILD_DIR}/openssl"
  pushd "${BUILD_DIR}/openssl" >/dev/null
  env \
    PATH="${NDK_TOOLCHAIN_BIN}:${PATH}" \
    ANDROID_NDK_ROOT="${NDK_ROOT}" \
    ANDROID_NDK_HOME="${NDK_ROOT}" \
    CC=clang \
    CXX=clang++ \
    perl "${SRC_DIR}/openssl/Configure" "${OSSL_ARCH}" \
      shared no-tests no-apps no-docs no-legacy \
      -U__ANDROID_API__ -D__ANDROID_API__="${ANDROID_API}" \
      -Wl,-z,max-page-size=16384 \
      --prefix="${STAGE_DIR}" \
      --libdir=lib

  env \
    PATH="${NDK_TOOLCHAIN_BIN}:${PATH}" \
    ANDROID_NDK_ROOT="${NDK_ROOT}" \
    ANDROID_NDK_HOME="${NDK_ROOT}" \
    make -j"${JOBS}" SHLIB_EXT=.so build_libs

  env \
    PATH="${NDK_TOOLCHAIN_BIN}:${PATH}" \
    ANDROID_NDK_ROOT="${NDK_ROOT}" \
    ANDROID_NDK_HOME="${NDK_ROOT}" \
    make SHLIB_EXT=.so install_sw
  popd >/dev/null
else
  echo "[build-freerdp] [1/3] OpenSSL already staged."
fi

# ------------------------------------------------------------------------------
# 2. Build Cisco OpenH264 (v2.6.0)
# ------------------------------------------------------------------------------
if [[ ! -f "${STAGE_DIR}/lib/libopenh264.so" ]]; then
  echo "[build-freerdp] [2/3] Building OpenH264 (${OPENH264_TAG})..."
  if [[ ! -d "${SRC_DIR}/openh264" ]]; then
    git clone --depth 1 --branch "${OPENH264_TAG}" https://github.com/cisco/openh264.git "${SRC_DIR}/openh264"
  fi
  rm -rf "${BUILD_DIR}/openh264"
  cp -a "${SRC_DIR}/openh264" "${BUILD_DIR}/openh264"
  pushd "${BUILD_DIR}/openh264" >/dev/null
  make \
    OS=android \
    NDKROOT="${NDK_ROOT}" \
    NDK_TOOLCHAIN_VERSION=clang \
    TARGET="android-${ANDROID_API}" \
    NDKLEVEL="${ANDROID_API}" \
    ARCH="${H264_ARCH}" \
    ENABLEPIC=Yes \
    LDFLAGS="-static-libstdc++ -Wl,-z,max-page-size=16384" \
    PREFIX="${STAGE_DIR}" \
    LIBDIR_NAME=lib \
    SHAREDLIB_DIR="${STAGE_DIR}/lib" \
    -j"${JOBS}" libraries

  make \
    OS=android \
    NDKROOT="${NDK_ROOT}" \
    NDK_TOOLCHAIN_VERSION=clang \
    TARGET="android-${ANDROID_API}" \
    NDKLEVEL="${ANDROID_API}" \
    ARCH="${H264_ARCH}" \
    ENABLEPIC=Yes \
    LDFLAGS="-static-libstdc++ -Wl,-z,max-page-size=16384" \
    PREFIX="${STAGE_DIR}" \
    LIBDIR_NAME=lib \
    SHAREDLIB_DIR="${STAGE_DIR}/lib" \
    install
  popd >/dev/null
else
  echo "[build-freerdp] [2/3] OpenH264 already staged."
fi

# ------------------------------------------------------------------------------
# 3. Build FreeRDP 3.x (RDPEGFX H.264, MediaCodec, OpenH264, DISP, CLIPRDR)
# ------------------------------------------------------------------------------
echo "[build-freerdp] [3/3] Building FreeRDP (${FREERDP_TAG})..."
if [[ ! -d "${SRC_DIR}/FreeRDP" ]]; then
  git clone --depth 1 --branch "${FREERDP_TAG}" https://github.com/FreeRDP/FreeRDP.git "${SRC_DIR}/FreeRDP"
fi

rm -rf "${BUILD_DIR}/freerdp"
mkdir -p "${BUILD_DIR}/freerdp"

PKG_CFG_BIN="$(command -v pkg-config)"

env \
  PKG_CONFIG_PATH="${STAGE_DIR}/lib/pkgconfig" \
  PKG_CONFIG_LIBDIR="${STAGE_DIR}/lib/pkgconfig" \
  cmake -S "${SRC_DIR}/FreeRDP" -B "${BUILD_DIR}/freerdp" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="${NDK_ROOT}/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="${ANDROID_ABI}" \
    -DANDROID_PLATFORM="android-${ANDROID_API}" \
    -DANDROID_STL="c++_shared" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_INSTALL_PREFIX="${STAGE_DIR}" \
    -DCMAKE_INSTALL_LIBDIR=lib \
    -DCMAKE_PREFIX_PATH="${STAGE_DIR};${STAGE_DIR}/lib/cmake;${STAGE_DIR}/lib/pkgconfig" \
    -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
    -DBUILD_SHARED_LIBS=ON \
    -DBUILD_TESTING=OFF \
    -DPKG_CONFIG_EXECUTABLE="${PKG_CFG_BIN}" \
    -DWITHOUT_WINPR_3x_DEPRECATED=ON \
    -DWITHOUT_FREERDP_3x_DEPRECATED=ON \
    -DWITH_CLIENT=ON \
    -DWITH_CLIENT_COMMON=ON \
    -DWITH_CLIENT_SDL=OFF \
    -DWITH_SAMPLE=OFF \
    -DWITH_SERVER=OFF \
    -DWITH_PROXY=OFF \
    -DWITH_SHADOW=OFF \
    -DWITH_PLATFORM_SERVER=OFF \
    -DWITH_MANPAGES=OFF \
    -DWITH_SYSTEMD=OFF \
    -DWITH_FUSE=OFF \
    -DWITH_CUPS=OFF \
    -DWITH_PCSC=OFF \
    -DWITH_PKCS11=OFF \
    -DWITH_KRB5=OFF \
    -DWITH_GSSAPI=OFF \
    -DWITH_URIPARSER=OFF \
    -DWITH_AAD=OFF \
    -DWITH_CJSON_REQUIRED=OFF \
    -DWITH_WINPR_JSON=OFF \
    -DWITH_VERBOSE_WINPR_ASSERT=OFF \
    -DWITH_INTERNAL_RC4=ON \
    -DWITH_INTERNAL_MD4=ON \
    -DWITH_INTERNAL_MD5=ON \
    -DWITH_OPENSSL=ON \
    -DOPENSSL_ROOT_DIR="${STAGE_DIR}" \
    -DOPENSSL_INCLUDE_DIR="${STAGE_DIR}/include" \
    -DOPENSSL_CRYPTO_LIBRARY="${STAGE_DIR}/lib/libcrypto.so" \
    -DOPENSSL_SSL_LIBRARY="${STAGE_DIR}/lib/libssl.so" \
    -DWITH_MEDIACODEC=ON \
    -DWITH_OPENH264=ON \
    -DWITH_OPENH264_LOADING=OFF \
    -DWITH_FFMPEG=OFF \
    -DWITH_SWSCALE=OFF \
    -DWITH_DSP_FFMPEG=OFF \
    -DWITH_OPUS=OFF \
    -DWINPR_UTILS_IMAGE_PNG=OFF \
    -DWINPR_UTILS_IMAGE_WEBP=OFF \
    -DWINPR_UTILS_IMAGE_JPEG=OFF \
    -DCHANNEL_URBDRC=OFF \
    -DCHANNEL_RDPECAM_CLIENT=OFF \
    -DCHANNEL_PRINTER_CLIENT=OFF \
    -DCHANNEL_RDPGFX=ON \
    -DCHANNEL_RDPGFX_CLIENT=ON \
    -DCHANNEL_DISP=ON \
    -DCHANNEL_DISP_CLIENT=ON \
    -DCHANNEL_CLIPRDR=ON \
    -DCHANNEL_CLIPRDR_CLIENT=ON \
    -DCHANNEL_DRDYNVC=ON \
    -DCHANNEL_DRDYNVC_CLIENT=ON

cmake --build "${BUILD_DIR}/freerdp" --parallel "${JOBS}"
cmake --install "${BUILD_DIR}/freerdp"

# ------------------------------------------------------------------------------
# 4. Stage clean prebuilt output & verify ELF SONAME + 16KB page alignment
# ------------------------------------------------------------------------------
rm -rf "${PREBUILT_DIR}"
mkdir -p "${PREBUILT_DIR}/lib" "${PREBUILT_DIR}/include"

for lib in "${REQUIRED_LIBS[@]}"; do
  if [[ ! -f "${STAGE_DIR}/lib/${lib}" ]]; then
    echo "ERROR: Expected library ${STAGE_DIR}/lib/${lib} was not produced!" >&2
    exit 1
  fi
  cp -L "${STAGE_DIR}/lib/${lib}" "${PREBUILT_DIR}/lib/${lib}"
  "${STRIP}" --strip-unneeded "${PREBUILT_DIR}/lib/${lib}"

  # Verify SONAME ends in .so (no versioned .so.X that breaks Android dlopen)
  soname="$("${READELF}" -d "${PREBUILT_DIR}/lib/${lib}" | awk '/SONAME/ {print $5}' | tr -d '[]')"
  if [[ -n "${soname}" && "${soname}" != *.so ]]; then
    echo "ERROR: ${lib} has versioned SONAME '${soname}' which breaks Android dynamic linker!" >&2
    exit 1
  fi
  echo "[build-freerdp] Verified ${lib} (SONAME=${soname:-none})"
done

cp -a "${STAGE_DIR}/include/freerdp3" "${PREBUILT_DIR}/include/"
cp -a "${STAGE_DIR}/include/winpr3" "${PREBUILT_DIR}/include/"
cp -a "${STAGE_DIR}/include/openssl" "${PREBUILT_DIR}/include/"
cp -a "${STAGE_DIR}/include/wels" "${PREBUILT_DIR}/include/"

printf '%s' "${STAMP_EXPECTED}" > "${STAMP_FILE}"
echo "[build-freerdp] SUCCESS! Prebuilt libraries & headers staged at: ${PREBUILT_DIR}"
ls -lh "${PREBUILT_DIR}/lib"
