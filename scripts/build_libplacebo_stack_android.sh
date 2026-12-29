#!/usr/bin/env bash
# Builds the optional Android ARM64-v8a static Vulkan-Headers + glslang + libplacebo stack
# inside arthenica/ffmpeg-kit-next's Nix + Android NDK environment WITHOUT writing to the
# read-only /nix/store NDK sysroot.
#
# Key invariants:
#   - Baseline armv8-a + -O3 + -fPIC + -fno-semantic-interposition + -fomit-frame-pointer
#     + -ffunction-sections -fdata-sections (zero SIGILL on ARMv8.0, clean dead-code stripping)
#   - Non-LTO static archives (-Db_lto=false, no -flto) compatible with FFmpeg's -flto + -Wl,--lto-O3
#   - Matches ffmpeg-kit-next's c++_shared STL (-DANDROID_STL=c++_shared, -lc++_shared in libplacebo.pc)
#   - Uses libplacebo v7.360.1 submodules (3rdparty/Vulkan-Headers 1.4.337, fast_float, jinja,
#     markupsafe, glad) so Nix flake.nix does not need python3Packages.jinja2
#   - Patches libplacebo's src/glsl/meson.build so every cxx.find_library() searches
#     ${GLSLANG_PREFIX}/lib directly instead of symlinking into read-only $ANDROID_SYSROOT
#   - Emits deterministic vulkan.pc (>= 1.4.337) and libplacebo.pc (full static Libs: line so
#     FFmpeg's require_pkg_config succeeds even without --pkg-config-flags="--static")

set -euo pipefail

if [[ "${ARCH:-}" != "arm64-v8a" ]]; then
  echo "[libplacebo-stack] Skipping unsupported ARCH='${ARCH:-unset}' (only arm64-v8a is supported)."
  exit 0
fi

if [[ -z "${BASEDIR:-}" || -z "${ANDROID_NDK_ROOT:-}" || -z "${ANDROID_TOOLCHAIN:-}" || -z "${LIB_INSTALL_BASE:-}" ]]; then
  echo "[libplacebo-stack] ERROR: Required ffmpeg-kit-next variables (BASEDIR, ANDROID_NDK_ROOT, ANDROID_TOOLCHAIN, LIB_INSTALL_BASE) are not set." >&2
  exit 1
fi

API="${API:-24}"
if (( API < 24 )); then
  echo "[libplacebo-stack] ERROR: Vulkan/libplacebo requires Android API >= 24 (got API=${API})." >&2
  exit 1
fi

HOST="${HOST:-aarch64-linux-android}"
ANDROID_SYSROOT="${ANDROID_SYSROOT:-${ANDROID_TOOLCHAIN}/sysroot}"
INSTALL_PKG_CONFIG_DIR="${INSTALL_PKG_CONFIG_DIR:-${LIB_INSTALL_BASE}/pkgconfig}"

GLSLANG_REPO="${FFMPEGKIT_GLSLANG_REPO:-https://github.com/KhronosGroup/glslang.git}"
GLSLANG_TAG="${FFMPEGKIT_GLSLANG_TAG:-15.4.0}"
LIBPLACEBO_REPO="${FFMPEGKIT_LIBPLACEBO_REPO:-https://github.com/haasn/libplacebo.git}"
LIBPLACEBO_TAG="${FFMPEGKIT_LIBPLACEBO_TAG:-v7.360.1}"

SRC_ROOT="${BASEDIR}/src"
GLSLANG_SRC="${SRC_ROOT}/glslang"
LIBPLACEBO_SRC="${SRC_ROOT}/libplacebo"

BUILD_ROOT="${BASEDIR}/prebuilt/android-arm64-${API}/_libplacebo_build"
GLSLANG_BUILD_DIR="${BUILD_ROOT}/glslang"
LIBPLACEBO_BUILD_DIR="${BUILD_ROOT}/libplacebo"

VULKAN_HEADERS_PREFIX="${LIB_INSTALL_BASE}/vulkan-headers"
GLSLANG_PREFIX="${LIB_INSTALL_BASE}/glslang"
LIBPLACEBO_PREFIX="${LIB_INSTALL_BASE}/libplacebo"

JOBS="${BUILD_JOBS:-$(nproc 2>/dev/null || echo 4)}"
CMAKE_BIN="${CMAKE:-$(command -v cmake || true)}"
MESON_BIN="${MESON:-$(command -v meson || true)}"
NINJA_BIN="$(command -v ninja || true)"
PYTHON_BIN="$(command -v python3 || true)"
PKG_CONFIG_BIN="${HOST_PKG_CONFIG_PATH:-$(command -v pkg-config || true)}"

CC_BIN="${ANDROID_TOOLCHAIN}/bin/${HOST}${API}-clang"
CXX_BIN="${ANDROID_TOOLCHAIN}/bin/${HOST}${API}-clang++"
AR_BIN="${ANDROID_TOOLCHAIN}/bin/llvm-ar"
RANLIB_BIN="${ANDROID_TOOLCHAIN}/bin/llvm-ranlib"
STRIP_BIN="${ANDROID_TOOLCHAIN}/bin/llvm-strip"
NDK_CMAKE_TOOLCHAIN="${ANDROID_NDK_ROOT}/build/cmake/android.toolchain.cmake"

for req_bin in "${CMAKE_BIN}" "${MESON_BIN}" "${NINJA_BIN}" "${PYTHON_BIN}" "${PKG_CONFIG_BIN}" "${CC_BIN}" "${CXX_BIN}" "${AR_BIN}" "${STRIP_BIN}"; do
  if [[ -z "${req_bin}" || ! -x "${req_bin}" ]]; then
    echo "[libplacebo-stack] ERROR: Required executable missing or not executable: '${req_bin}'" >&2
    exit 1
  fi
done
if [[ ! -f "${NDK_CMAKE_TOOLCHAIN}" ]]; then
  echo "[libplacebo-stack] ERROR: Android NDK CMake toolchain not found at ${NDK_CMAKE_TOOLCHAIN}" >&2
  exit 1
fi

mkdir -p "${SRC_ROOT}" "${BUILD_ROOT}" "${INSTALL_PKG_CONFIG_DIR}" "${VULKAN_HEADERS_PREFIX}" "${GLSLANG_PREFIX}" "${LIBPLACEBO_PREFIX}"

echo "=================================================================="
echo "[libplacebo-stack] Building Vulkan-Headers + glslang (${GLSLANG_TAG}) + libplacebo (${LIBPLACEBO_TAG})"
echo "[libplacebo-stack] NDK=${ANDROID_NDK_ROOT} API=${API} JOBS=${JOBS}"
echo "[libplacebo-stack] CC=${CC_BIN}"
echo "[libplacebo-stack] CMAKE=${CMAKE_BIN} ($( "${CMAKE_BIN}" --version | head -n 1 ))"
echo "[libplacebo-stack] MESON=${MESON_BIN} ($( "${MESON_BIN}" --version ))"
echo "=================================================================="

# ------------------------------------------------------------------
# 1. Fetch glslang & libplacebo (+ required submodules)
# ------------------------------------------------------------------
if [[ ! -f "${GLSLANG_SRC}/CMakeLists.txt" ]]; then
  rm -rf "${GLSLANG_SRC}"
  echo "[libplacebo-stack] Cloning glslang ${GLSLANG_TAG}..."
  git clone --depth 1 --branch "${GLSLANG_TAG}" "${GLSLANG_REPO}" "${GLSLANG_SRC}"
fi

if [[ ! -f "${LIBPLACEBO_SRC}/meson.build" ]]; then
  rm -rf "${LIBPLACEBO_SRC}"
  echo "[libplacebo-stack] Cloning libplacebo ${LIBPLACEBO_TAG}..."
  git clone --depth 1 --branch "${LIBPLACEBO_TAG}" "${LIBPLACEBO_REPO}" "${LIBPLACEBO_SRC}"
fi

# Initialize only the build-required submodules (skip demos/3rdparty/nuklear).
# Provides pure-Python jinja2 + markupsafe, glad, fast_float, and synced Vulkan-Headers + vk.xml.
echo "[libplacebo-stack] Ensuring libplacebo 3rdparty submodules (Vulkan-Headers, fast_float, jinja, markupsafe, glad)..."
git -C "${LIBPLACEBO_SRC}" submodule update --init --depth 1 \
  3rdparty/Vulkan-Headers \
  3rdparty/fast_float \
  3rdparty/jinja \
  3rdparty/markupsafe \
  3rdparty/glad

VK_SRC_DIR="${LIBPLACEBO_SRC}/3rdparty/Vulkan-Headers"
if [[ ! -f "${VK_SRC_DIR}/include/vulkan/vulkan_core.h" || ! -f "${VK_SRC_DIR}/registry/vk.xml" ]]; then
  echo "[libplacebo-stack] ERROR: libplacebo 3rdparty/Vulkan-Headers submodule is incomplete at ${VK_SRC_DIR}" >&2
  exit 1
fi
if [[ ! -d "${LIBPLACEBO_SRC}/3rdparty/fast_float/include/fast_float" ]]; then
  echo "[libplacebo-stack] ERROR: libplacebo 3rdparty/fast_float submodule is missing!" >&2
  exit 1
fi

# Fast pre-flight verification that Nix python3 can import jinja2 + markupsafe from submodules
PYTHONPATH="${LIBPLACEBO_SRC}/3rdparty/jinja/src:${LIBPLACEBO_SRC}/3rdparty/markupsafe/src" \
  "${PYTHON_BIN}" -c "import jinja2, markupsafe; print('[libplacebo-stack] Verified bundled pure-Python jinja2 ' + jinja2.__version__)"

# ------------------------------------------------------------------
# 2. Install Vulkan-Headers and emit vulkan.pc (shadows older NDK sysroot headers)
# ------------------------------------------------------------------
rm -rf "${VULKAN_HEADERS_PREFIX}/include"
mkdir -p "${VULKAN_HEADERS_PREFIX}/include"
cp -a "${VK_SRC_DIR}/include/." "${VULKAN_HEADERS_PREFIX}/include/"

VK_HDR_PATCH="$(sed -nE 's/^#define[[:space:]]+VK_HEADER_VERSION[[:space:]]+([0-9]+).*/\1/p' "${VULKAN_HEADERS_PREFIX}/include/vulkan/vulkan_core.h" | head -n 1 || true)"
VK_HDR_PATCH="${VK_HDR_PATCH:-277}"
if grep -qE '^#define[[:space:]]+VK_VERSION_1_4[[:space:]]+1\b' "${VULKAN_HEADERS_PREFIX}/include/vulkan/vulkan_core.h"; then
  VK_PC_VER="1.4.${VK_HDR_PATCH}"
else
  VK_PC_VER="1.3.${VK_HDR_PATCH}"
fi

NDK_API_LIBDIR="${ANDROID_SYSROOT}/usr/lib/${HOST}/${API}"
if [[ ! -f "${NDK_API_LIBDIR}/libvulkan.so" ]]; then
  echo "[libplacebo-stack] ERROR: NDK libvulkan.so not found at ${NDK_API_LIBDIR}/libvulkan.so" >&2
  exit 1
fi

cat >"${INSTALL_PKG_CONFIG_DIR}/vulkan.pc" <<EOF
prefix=${VULKAN_HEADERS_PREFIX}
includedir=\${prefix}/include
libdir=${NDK_API_LIBDIR}

Name: Vulkan
Description: Vulkan loader (Android NDK API ${API}) + Vulkan-Headers
Version: ${VK_PC_VER}
Cflags: -I\${includedir}
Libs: -L\${libdir} -lvulkan
EOF

echo "[libplacebo-stack] Installed vulkan.pc (version=${VK_PC_VER}, headers=${VULKAN_HEADERS_PREFIX}/include)"

# ------------------------------------------------------------------
# 3. Build static glslang (ARM64-v8a, -O3, -fPIC, c++_shared, no LTO)
# ------------------------------------------------------------------
rm -rf "${GLSLANG_BUILD_DIR}" "${GLSLANG_PREFIX}"
mkdir -p "${GLSLANG_BUILD_DIR}" "${GLSLANG_PREFIX}"

COMMON_OPT_FLAGS="-march=armv8-a -O3 -fPIC -fno-semantic-interposition -fomit-frame-pointer -ffunction-sections -fdata-sections"
COMMON_PAGE_LDFLAGS="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"

echo "[libplacebo-stack] Configuring & building glslang ${GLSLANG_TAG} (static, c++_shared)..."
(
  unset CFLAGS CXXFLAGS CPPFLAGS LDFLAGS
  "${CMAKE_BIN}" -G Ninja \
    -S "${GLSLANG_SRC}" \
    -B "${GLSLANG_BUILD_DIR}" \
    -DCMAKE_MAKE_PROGRAM="${NINJA_BIN}" \
    -DCMAKE_TOOLCHAIN_FILE="${NDK_CMAKE_TOOLCHAIN}" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM="android-${API}" \
    -DANDROID_STL=c++_shared \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_INSTALL_PREFIX="${GLSLANG_PREFIX}" \
    -DCMAKE_INSTALL_LIBDIR=lib \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DCMAKE_C_FLAGS="${COMMON_OPT_FLAGS}" \
    -DCMAKE_CXX_FLAGS="${COMMON_OPT_FLAGS}" \
    -DCMAKE_SHARED_LINKER_FLAGS="${COMMON_PAGE_LDFLAGS}" \
    -DCMAKE_EXE_LINKER_FLAGS="${COMMON_PAGE_LDFLAGS}" \
    -DBUILD_SHARED_LIBS=OFF \
    -DGLSLANG_ENABLE_INSTALL=ON \
    -DENABLE_GLSLANG_BINARIES=OFF \
    -DGLSLANG_TESTS=OFF \
    -DENABLE_OPT=OFF \
    -DALLOW_EXTERNAL_SPIRV_TOOLS=OFF \
    -DENABLE_HLSL=OFF \
    -DENABLE_SPVREMAPPER=OFF \
    -DENABLE_PCH=OFF \
    -DENABLE_RTTI=OFF \
    -DENABLE_EXCEPTIONS=OFF
  "${CMAKE_BIN}" --build "${GLSLANG_BUILD_DIR}" --parallel "${JOBS}"
  "${CMAKE_BIN}" --install "${GLSLANG_BUILD_DIR}"
)

if [[ ! -f "${GLSLANG_PREFIX}/include/glslang/build_info.h" ]] || [[ ! -f "${GLSLANG_PREFIX}/lib/libSPIRV.a" && ! -f "${GLSLANG_PREFIX}/lib/libglslang.a" ]]; then
  echo "[libplacebo-stack] ERROR: glslang install incomplete under ${GLSLANG_PREFIX}!" >&2
  ls -la "${GLSLANG_PREFIX}/lib" 2>/dev/null || true
  exit 1
fi
echo "[libplacebo-stack] Installed glslang archives:"
ls -lh "${GLSLANG_PREFIX}/lib/"*.a

# ------------------------------------------------------------------
# 4. Patch libplacebo src/glsl/meson.build so ALL cxx.find_library() calls
#    search ${GLSLANG_PREFIX}/lib without touching read-only $ANDROID_SYSROOT
# ------------------------------------------------------------------
"${PYTHON_BIN}" - "${LIBPLACEBO_SRC}/src/glsl/meson.build" "${GLSLANG_PREFIX}/lib" <<'PYEOF'
import pathlib, re, sys

meson_path = pathlib.Path(sys.argv[1])
glslang_lib_dir = sys.argv[2]
text = meson_path.read_text(encoding="utf-8")

# Restore any previous header line from an earlier attempt (e.g. NDK fallback rebuild)
text = re.sub(r"^# EDITERYA-GLSLANG-DIRS\n[^\n]*\n", "", text, flags=re.MULTILINE)
header = f"# EDITERYA-GLSLANG-DIRS\nglslang_lib_dirs = ['{glslang_lib_dir}']\n"

def rewrite_find_library(match: re.Match[str]) -> str:
    inner = match.group(1)
    inner = re.sub(r",\s*dirs\s*:\s*[^,)]+", "", inner)
    return f"cxx.find_library({inner}, dirs: glslang_lib_dirs)"

patched = header + re.sub(r"cxx\.find_library\(([^)]+)\)", rewrite_find_library, text)
count = len(re.findall(r"cxx\.find_library\([^)]+dirs: glslang_lib_dirs\)", patched))
if count < 2:
    raise SystemExit(f"[libplacebo-stack] ERROR: Expected >= 2 patched cxx.find_library calls in {meson_path}, found {count}")
meson_path.write_text(patched, encoding="utf-8")
print(f"[libplacebo-stack] Patched {count} cxx.find_library() call(s) in {meson_path} -> dirs: ['{glslang_lib_dir}']")
PYEOF

# ------------------------------------------------------------------
# 5. Configure, build, and install static libplacebo (Vulkan + glslang)
# ------------------------------------------------------------------
rm -rf "${LIBPLACEBO_BUILD_DIR}" "${LIBPLACEBO_PREFIX}"
mkdir -p "${LIBPLACEBO_BUILD_DIR}" "${LIBPLACEBO_PREFIX}"

CROSS_FILE="${LIBPLACEBO_BUILD_DIR}/android-arm64-libplacebo.ini"
cat >"${CROSS_FILE}" <<EOF
[binaries]
c = '${CC_BIN}'
cpp = '${CXX_BIN}'
ar = '${AR_BIN}'
strip = '${STRIP_BIN}'
pkg-config = '${PKG_CONFIG_BIN}'

[properties]
needs_exe_wrapper = true
has_function_printf = true
pkg_config_libdir = '${INSTALL_PKG_CONFIG_DIR}'

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'

[built-in options]
c_args = ['-march=armv8-a', '-O3', '-fPIC', '-fno-semantic-interposition', '-fomit-frame-pointer', '-ffunction-sections', '-fdata-sections', '-I${GLSLANG_PREFIX}/include', '-I${VULKAN_HEADERS_PREFIX}/include']
cpp_args = ['-march=armv8-a', '-O3', '-fPIC', '-fno-semantic-interposition', '-fomit-frame-pointer', '-ffunction-sections', '-fdata-sections', '-I${GLSLANG_PREFIX}/include', '-I${VULKAN_HEADERS_PREFIX}/include']
c_link_args = ['-L${GLSLANG_PREFIX}/lib', '-L${NDK_API_LIBDIR}', '-Wl,-z,max-page-size=16384', '-Wl,-z,common-page-size=16384']
cpp_link_args = ['-L${GLSLANG_PREFIX}/lib', '-L${NDK_API_LIBDIR}', '-Wl,-z,max-page-size=16384', '-Wl,-z,common-page-size=16384']
EOF

echo "[libplacebo-stack] Configuring & building libplacebo ${LIBPLACEBO_TAG} (static, Vulkan + glslang)..."
(
  unset CFLAGS CXXFLAGS CPPFLAGS LDFLAGS
  export PKG_CONFIG_LIBDIR="${INSTALL_PKG_CONFIG_DIR}"
  export PKG_CONFIG_PATH="${INSTALL_PKG_CONFIG_DIR}"
  "${MESON_BIN}" setup "${LIBPLACEBO_BUILD_DIR}" "${LIBPLACEBO_SRC}" \
    --cross-file "${CROSS_FILE}" \
    --prefix "${LIBPLACEBO_PREFIX}" \
    --libdir lib \
    --default-library static \
    --buildtype release \
    -Db_lto=false \
    -Db_staticpic=true \
    -Dwerror=false \
    -Dvulkan=enabled \
    -Dvk-proc-addr=enabled \
    -Dvulkan-registry="${VK_SRC_DIR}/registry/vk.xml" \
    -Dopengl=disabled \
    -Dgl-proc-addr=disabled \
    -Dd3d11=disabled \
    -Dglslang=enabled \
    -Dshaderc=disabled \
    -Dlcms=disabled \
    -Ddovi=enabled \
    -Dlibdovi=disabled \
    -Dunwind=disabled \
    -Dxxhash=disabled \
    -Ddemos=false \
    -Dtests=false \
    -Dbench=false \
    -Dfuzz=false \
    -Dprefer_static=true

  # Verify enabled feature flags in generated config.h before compiling
  LP_CONF_H="${LIBPLACEBO_BUILD_DIR}/src/include/libplacebo/config.h"
  for req_macro in "PL_HAVE_VULKAN 1" "PL_HAVE_VK_PROC_ADDR 1" "PL_HAVE_GLSLANG 1"; do
    if ! grep -qF "#define ${req_macro}" "${LP_CONF_H}"; then
      echo "[libplacebo-stack] ERROR: Generated ${LP_CONF_H} is missing '#define ${req_macro}'!" >&2
      cat "${LP_CONF_H}" >&2 || true
      exit 1
    fi
  done

  "${NINJA_BIN}" -C "${LIBPLACEBO_BUILD_DIR}" -j "${JOBS}"
  "${NINJA_BIN}" -C "${LIBPLACEBO_BUILD_DIR}" install
)

if [[ ! -f "${LIBPLACEBO_PREFIX}/lib/libplacebo.a" ]]; then
  echo "[libplacebo-stack] ERROR: libplacebo.a was not installed to ${LIBPLACEBO_PREFIX}/lib/libplacebo.a" >&2
  exit 1
fi

# ------------------------------------------------------------------
# 6. Emit clean zimg-compatible libplacebo.pc with full static Libs: chain
#    (ffmpeg-kit-next ffmpeg.sh does NOT pass --pkg-config-flags="--static" to FFmpeg ./configure)
# ------------------------------------------------------------------
GENERATED_LP_PC="${LIBPLACEBO_PREFIX}/lib/pkgconfig/libplacebo.pc"
LP_VERSION="$(sed -nE 's/^Version:[[:space:]]*([^[:space:]]+).*/\1/p' "${GENERATED_LP_PC}" 2>/dev/null | head -n 1 || true)"
LP_VERSION="${LP_VERSION:-${LIBPLACEBO_TAG#v}}"

# Assemble exact static glslang archives present in ${GLSLANG_PREFIX}/lib in link-safe order
# (works for both glslang 15.x where code lives in libglslang.a and 14.x where archives are split).
GLSLANG_LINK_LIBS=""
for lib_base in \
  "glslang-default-resource-limits" \
  "SPIRV" \
  "glslang" \
  "MachineIndependent" \
  "OGLCompiler" \
  "OSDependent" \
  "GenericCodeGen"; do
  if [[ -f "${GLSLANG_PREFIX}/lib/lib${lib_base}.a" ]]; then
    GLSLANG_LINK_LIBS+=" -l${lib_base}"
  fi
done
# Repeat -lglslang at end to guarantee single-pass static resolution across 14.x and 15.x archive layouts
if [[ -f "${GLSLANG_PREFIX}/lib/libglslang.a" ]]; then
  GLSLANG_LINK_LIBS+=" -lglslang"
fi

LP_PC_CONTENT="$(cat <<EOF
prefix=${LIBPLACEBO_PREFIX}
exec_prefix=\${prefix}
libdir=\${prefix}/lib
includedir=\${prefix}/include
glslang_libdir=${GLSLANG_PREFIX}/lib
vulkan_includedir=${VULKAN_HEADERS_PREFIX}/include
vulkan_libdir=${NDK_API_LIBDIR}

Name: libplacebo
Description: Reusable library for GPU-accelerated video/image rendering (Vulkan + glslang static)
Version: ${LP_VERSION}
Libs: -L\${libdir} -L\${glslang_libdir} -L\${vulkan_libdir} -lplacebo${GLSLANG_LINK_LIBS} -lc++_shared -lvulkan -lm -pthread
Cflags: -I\${includedir} -I\${vulkan_includedir} -DPL_STATIC
EOF
)"

printf '%s\n' "${LP_PC_CONTENT}" > "${INSTALL_PKG_CONFIG_DIR}/libplacebo.pc"
mkdir -p "${LIBPLACEBO_PREFIX}/lib/pkgconfig"
printf '%s\n' "${LP_PC_CONTENT}" > "${LIBPLACEBO_PREFIX}/lib/pkgconfig/libplacebo.pc"

# Verify pkg-config queries satisfy FFmpeg 9.0.x configure requirements
PKG_CONFIG_LIBDIR="${INSTALL_PKG_CONFIG_DIR}" "${PKG_CONFIG_BIN}" --atleast-version=1.3.277 vulkan
PKG_CONFIG_LIBDIR="${INSTALL_PKG_CONFIG_DIR}" "${PKG_CONFIG_BIN}" --atleast-version=7.351.0 libplacebo

# Write machine-readable stack metadata for Gate 4 (.aar.info.txt)
cat >"${LIB_INSTALL_BASE}/libplacebo-stack.info" <<EOF
libplacebo_version=${LP_VERSION}
glslang_version=${GLSLANG_TAG}
vulkan_headers_version=${VK_PC_VER}
EOF

echo "[libplacebo-stack] Verified pkg-config:"
echo "  vulkan     : $(PKG_CONFIG_LIBDIR="${INSTALL_PKG_CONFIG_DIR}" "${PKG_CONFIG_BIN}" --modversion vulkan) | $(PKG_CONFIG_LIBDIR="${INSTALL_PKG_CONFIG_DIR}" "${PKG_CONFIG_BIN}" --cflags --libs vulkan)"
echo "  libplacebo : $(PKG_CONFIG_LIBDIR="${INSTALL_PKG_CONFIG_DIR}" "${PKG_CONFIG_BIN}" --modversion libplacebo) | $(PKG_CONFIG_LIBDIR="${INSTALL_PKG_CONFIG_DIR}" "${PKG_CONFIG_BIN}" --cflags --libs libplacebo)"
echo "[libplacebo-stack] SUCCESS: Built & installed libplacebo ${LP_VERSION} + glslang ${GLSLANG_TAG} + Vulkan-Headers ${VK_PC_VER}"
