# LibretroDroid 0.14.0 + RetroVerse audio tap (GPL-3)

The app replaces LibretroDroid's `liblibretrodroid.so` (jniLibs/<abi>/) with a build of
LibretroDroid 0.14.0 (github.com/Swordfish90/LibretroDroid, tag 0.14.0, submodules
oboe b15f5e39, libretro-common b0c348ea) plus `rvtap.cpp` and one line in
`audio.cpp` `Audio::onAudioReady`, right after `resampler.resample(...)`:

    rvtap::push(outputArray, numFrames, oboeStream->getSampleRate());

(declared at the top: `namespace rvtap { void push(const int16_t*, int32_t, int32_t); }`),
and `rvtap.cpp` added to `add_library(libretrodroid SHARED ...)` in CMakeLists.txt.
Built with NDK 28.2, CMake 3.22.1, `-DANDROID_STL=c++_static -DANDROID_PLATFORM=android-21`,
`-DCMAKE_CXX_FLAGS="-include functional"`, then `llvm-strip --strip-unneeded`.

## Patch 2: single-sample audio (app 1.8.1)
`libretrodroid.cpp`: `callback_audio_sample` (a no-op that logged an error per sample) now fills a
static buffer (`rvSingleBuf`, 8192 stereo frames) flushed through `handleAudioCallback` after each
`core->retro_run()`. FreeIntv, O2EM, VecX and FreeChaF use that callback; without it they were silent
and flooded logcat.

## Patch 3: frame time callback (app 1.8.2)
`environment.cpp`: `RETRO_ENVIRONMENT_SET_FRAME_TIME_CALLBACK` is accepted and stored in a global
`rvFrameTime`; `libretrodroid.cpp` `step()` calls it with the core's own reference frame time before
each `retro_run()`, and `destroy()` clears it. The buildbot TIC-80 core refused to load any cart
("Cannot load game") without it.

## Patch 4 — RetroAchievements (RV-44, app 1.8.5)

`rvcheevos.cpp` (copy it next to `rvtap.cpp`) wires rcheevos' `rc_client`
into LibretroDroid:

- `environment.cpp` keeps a copy of `RETRO_ENVIRONMENT_SET_MEMORY_MAPS`.
- `step()` calls `rvCheevosFrame()` after every `retro_run()`. `destroy()`
  calls `rvCheevosCoreGone()` before unloading the core.
- Web requests go up to Kotlin (`Cheevos.http`) and come back through
  `Cheevos.nHttpDone`. Unlocks reach Kotlin through `Cheevos.onEvent`.
- Softcore only, so quick resume, rewind and cheats keep working.

rcheevos itself (MIT) is not in this repo. Download v12.5.0 from
https://github.com/RetroAchievements/rcheevos/releases/tag/v12.5.0 and copy
its `include/`, `src/` and `LICENSE` into `libretrodroid/src/main/cpp/rcheevos/`.
`CMakeLists.txt` globs those sources (it leaves out raintegration) and defines
`RC_CLIENT_SUPPORTS_HASH`.

## Patch 5 — reset GL state before the blit (RV-47, app 1.8.6)

`Video::renderFrame` (`video.cpp`) resets the GL state the frontend's own blit
relies on (vertex array, buffers, program, sampler, scissor, stencil, blend,
cull, colour/depth masks, unpack alignment) before drawing, for hardware cores
only (`hwCore`, set from `RenderingOptions.hardwareAccelerated`). EKA2L1
(N-Gage) leaves its own state bound after `retro_run`: its framebuffer held the
picture but the screen stayed black. RetroArch does the same reset. Checked
afterwards: N64 (mupen64plus), PSP (PPSSPP), DS, N-Gage, Neo Geo CD all draw.
