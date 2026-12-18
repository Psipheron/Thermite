#!/bin/sh
# Rebuilds the C layout probe against the installed SDL3 headers and
# cross-checks it against the offsets SdlNative.java declares.
#
# Run from the repo root:
#     tools/check-ffi.sh
#
# Requires the SDL3 headers (Homebrew: /opt/homebrew/include) and a C
# compiler. Exits non-zero if any struct size is too small or any field
# offset disagrees with the Java write site.
set -eu

REPO_ROOT=$(cd "$(dirname "$0")/.." && pwd)
SDL_INCLUDE=${SDL_INCLUDE:-/opt/homebrew/include}
SHADERCROSS_INCLUDE=${SHADERCROSS_INCLUDE:-$REPO_ROOT/vendor/sdl_shadercross/prefix/include}
OUT=${TMPDIR:-/tmp}/sdl_probe_out.txt

if [ ! -f "$SDL_INCLUDE/SDL3/SDL_gpu.h" ]; then
    echo "ERROR: SDL3 headers not found under $SDL_INCLUDE/SDL3" >&2
    echo "Set SDL_INCLUDE to the prefix containing SDL3/SDL_gpu.h" >&2
    exit 2
fi

# SDL_shadercross is optional: without it the probe reports NOHDR and the
# shadercross structs are skipped rather than failed.
INCLUDES="-I$SDL_INCLUDE"
if [ -f "$SHADERCROSS_INCLUDE/SDL3_shadercross/SDL_shadercross.h" ]; then
    INCLUDES="$INCLUDES -I$SHADERCROSS_INCLUDE"
else
    echo "note: SDL_shadercross headers not found under $SHADERCROSS_INCLUDE;" \
         "its structs will be skipped (run tools/build-shadercross.sh)" >&2
fi

# shellcheck disable=SC2086
cc $INCLUDES -o "${TMPDIR:-/tmp}/sdl_probe" "$REPO_ROOT/tools/probe.c"
"${TMPDIR:-/tmp}/sdl_probe" > "$OUT"

python3 "$REPO_ROOT/tools/ffiprobe.py" \
    "$OUT" \
    "$REPO_ROOT/src/main/java/dev/thermite/sdl/SdlNative.java" \
    "$REPO_ROOT/src/main/java/dev/thermite/sdl/SdlShaderCross.java"
