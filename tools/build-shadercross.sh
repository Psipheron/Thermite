#!/bin/sh
# Builds SDL_shadercross into vendor/sdl_shadercross/prefix.
#
# SDL_shadercross is the shader half of the pipeline (SPIR-V -> MSL/HLSL +
# reflection -> SDL_GPUShader). It is not in Homebrew and has no release
# binaries, so it is built from source here. The source tree is gitignored;
# only this script is tracked, so the build is reproducible.
#
#     tools/build-shadercross.sh
#
# Requires: cmake, ninja, a C/C++ toolchain, Homebrew's sdl3 (for SDL3's CMake
# package and headers) and git. SPIRV-Cross, SPIRV-Headers and SPIRV-Tools come
# from the repository's submodules and are the long part of the build (~3 min
# on an M-series Mac).
#
# Why the placeholder CMakeLists: with SDLSHADERCROSS_VENDORED=ON the configure
# step insists that every vendored subfolder exists, including
# DirectXShaderCompiler, even with DXC disabled. DXC is a full LLVM fork and is
# only needed for HLSL -> DXIL on Windows, so an empty CMakeLists is enough to
# satisfy the check and nothing is added from it.
set -eu

REPO_ROOT=$(cd "$(dirname "$0")/.." && pwd)
VENDOR="$REPO_ROOT/vendor/sdl_shadercross"
PREFIX="$VENDOR/prefix"
SDL3_PREFIX=${SDL3_PREFIX:-/opt/homebrew}

if [ ! -d "$VENDOR/.git" ]; then
    echo "==> cloning SDL_shadercross"
    mkdir -p "$REPO_ROOT/vendor"
    git clone --depth 1 https://github.com/libsdl-org/SDL_shadercross.git "$VENDOR"
fi

echo "==> fetching submodules"
git -C "$VENDOR" submodule update --init --depth 1 \
    external/SPIRV-Cross external/SPIRV-Headers external/SPIRV-Tools

mkdir -p "$VENDOR/external/DirectXShaderCompiler"
if [ ! -f "$VENDOR/external/DirectXShaderCompiler/CMakeLists.txt" ]; then
    printf '%s\n' \
        "# Placeholder: see tools/build-shadercross.sh. With -DSDLSHADERCROSS_DXC=OFF" \
        "# nothing is added from this directory." \
        > "$VENDOR/external/DirectXShaderCompiler/CMakeLists.txt"
fi

echo "==> configuring"
cmake -S "$VENDOR" -B "$VENDOR/build" -G Ninja \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_PREFIX_PATH="$SDL3_PREFIX" \
    -DCMAKE_INSTALL_PREFIX="$PREFIX" \
    -DSDLSHADERCROSS_VENDORED=ON \
    -DSDLSHADERCROSS_DXC=OFF \
    -DSDLSHADERCROSS_CLI=OFF \
    -DSDLSHADERCROSS_SHARED=ON \
    -DSDLSHADERCROSS_STATIC=OFF \
    -DSDLSHADERCROSS_TESTS=OFF \
    -DSDLSHADERCROSS_INSTALL=ON

echo "==> building"
cmake --build "$VENDOR/build" --parallel

echo "==> installing to $PREFIX"
cmake --install "$VENDOR/build"

# The installed dylib depends on @rpath/libspirv-cross-c-shared.0.dylib, which
# lives beside it, but CMake does not give the library an LC_RPATH. Without
# this, dlopen() fails with "Library not loaded: @rpath/libspirv-cross-c-shared".
# @loader_path makes the pair relocatable together.
REAL=$(readlink "$PREFIX/lib/libSDL3_shadercross.dylib" 2>/dev/null || true)
if [ -n "$REAL" ]; then
    BINARY="$PREFIX/lib/$REAL"
else
    BINARY="$PREFIX/lib/libSDL3_shadercross.dylib"
fi
if ! otool -l "$BINARY" | grep -q "@loader_path"; then
    echo "==> adding @loader_path rpath to $(basename "$BINARY")"
    install_name_tool -add_rpath @loader_path "$BINARY"
fi

echo "==> done: $PREFIX/lib/libSDL3_shadercross.dylib"
echo "    ./gradlew runGlslPipeline   # exercise the pipeline"
