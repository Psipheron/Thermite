# bgfx debug build (for diagnosing thermite)

Debug build of bgfx pinned to the commit whose `PlatformData` layout
(`ndt` / `nwh`) matches the offsets hard-coded in `BgfxNative`. Built with
`BX_CONFIG_DEBUG` so failures are named `BX_ASSERT`s instead of silent
SIGSEGVs.

The build trees themselves live outside the repo, at
`/Users/henry/Developer/thermite-deps/` (~470 MB, mostly `.build` output).
That directory holds `bgfxpin/`, `bx/`, `bimg/`, a `libbgfx-shipped.dylib`
backup, and `PINS.txt`.

## Pins

```
bgfx  ad4a0173d6c2137927427e7e6ec9f02c69be8e8e  2026-09-04
bx    98ad3bec2a7ee1a5cbabdcabc25252572dcb1d88  2026-09-04
bimg  ddbeeae05779f84f97694553eb41605a60f86f0a  2026-09-05
```

Recreate with:

```sh
mkdir -p ~/Developer/thermite-deps && cd ~/Developer/thermite-deps
git clone https://github.com/bkaradzic/bgfx.git bgfxpin
git clone https://github.com/bkaradzic/bx.git bx
git clone https://github.com/bkaradzic/bimg.git bimg
(cd bgfxpin && git checkout ad4a0173d6c2137927427e7e6ec9f02c69be8e8e)
(cd bx      && git checkout 98ad3bec2a7ee1a5cbabdcabc25252572dcb1d88)
(cd bimg    && git checkout ddbeeae05779f84f97694553eb41605a60f86f0a)
```

## Why these pins

`ad4a0173` (2026-09-04) is the last bgfx commit with the old
`PlatformData { void* ndt; void* nwh; ... }` layout. Later commits
(`01dbbbc0`, "Added swap-chain") removed `ndt`/`nwh`, and `2ba9a3ca`
changed `Init`. `BgfxNative`'s offsets assume the old layout, so building
newer bgfx would require rewriting those pins.

`bx` must be era-matched too: newer bx dropped `include/tinystl`, which
`bgfx_p.h` includes unconditionally (the build fails with
`fatal error: 'tinystl/string.h' file not found`).

## Rebuild

The makefile expects bx at `../bx` relative to the bgfx tree, so keep
`bgfxpin` and `bx` as siblings.

```sh
cd ~/Developer/thermite-deps/bgfxpin
./../bx/tools/bin/darwin/genie --with-shared-lib --gcc=osx-arm64 gmake
make -C .build/projects/gmake-osx-arm64 config=debug bgfx-shared-lib -j8
```

Output: `bgfxpin/.build/osx-arm64/bin/libbgfx-shared-libDebug.dylib`

## Install into the mod

```sh
cd /Users/henry/Developer/thermite
cp src/client/resources/native/macos/arm64/libbgfx.dylib \
   ~/Developer/thermite-deps/libbgfx-release-backup.dylib
cp ~/Developer/thermite-deps/bgfxpin/.build/osx-arm64/bin/libbgfx-shared-libDebug.dylib \
   src/client/resources/native/macos/arm64/libbgfx.dylib
install_name_tool -id "@rpath/libbgfx.dylib" \
   src/client/resources/native/macos/arm64/libbgfx.dylib
```

`install_name_tool` is required: the build's install name is a relative
build path (`../../osx-arm64/bin/...`), so without rewriting it the
loader looks next to the build tree rather than next to the mod.

## ABI check

`BgfxNative`'s struct offsets were verified against this exact header by
compiling an `offsetof` probe with `-std=c++20 -I include -I ../bx/include`:

```
Init.size=152   type=0 debug=16 profile=17 platformData=24 resolution=80 limits=104
Resolution.size=24   width=8 height=12 reset=16 numBackBuffers=20
PlatformData.size=56 ndt=0 nwh=8 context=16 queue=24 backBuffer=32 backBufferDS=40
Caps.size=592   rendererType=0 limits=40
Stats.size=232  numDraw=72  numPrims=152 (5 entries)
```

`Caps.size` is 592, not the 584 declared in `BgfxNative`. That is
harmless: only `rendererType` (offset 0) and `limits.maxTextureSize`
(offset 48) are read, and the segment is reinterpreted larger than the
struct rather than past its end.

## Exports

The debug dylib exports 218 `bgfx_*` symbols; the shipped release dylib
exported 208. The extras are only the later blit/buffer-region family
(`bgfx_blit_buffer`, `bgfx_texture_region_init`, `bgfx_read_buffer`, ...),
none of which the mod calls.

## What the debug build buys you

The release dylib has `BX_TRACE` compiled out, so a bad call aborts inside
`Context::renderThread` with no message and no Java stack. The debug
build turns those into named assertions with a C++ backtrace, e.g.:

```
bgfx_p.h(3843): ASSERT m_uniformSet.end() == m_uniformSet.find(_handle.idx)
  -> Uniform 6 (Sprite) was already set for this draw call.
```

That single assertion is what identified the `bgfx_submit(flags=0)` bug:
the release build presented it as a SIGSEGV at `libbgfx+0x933c`.
