# M2 contract (Gemini Helium: app/, runtime/diag/; Claude: runtime/gfx/, CI)

## Gates
| Gate | Passes when |
|---|---|
| M2a | 300+ frames presented on screen through the directly dlopen'ed ICD |
| M2b | DXVK 2.6.2 D3D9 device; DXT1 and DXT5 quads sample correct colours |
| M2c | 10 min, >=30 FPS at 854x480, 5 Home/Resume cycles, no device loss or reboot |

M2a failure stops the line until we choose between a PanVK WSI patch and the
loader/adrenotools route. `deferSurfaceCreation` stays false (test toggle, M2b on).

## JNI (`libdmc3_gfx.so`, `com.dmc3recomp.gfx.NativeGfx`, `:gfx` only)
Signatures and exports as in Gemini's locked version. Behaviour:

- `nativeStart` returns true once the render thread has started, not once
  rendering works. Poll `nativeStatus`. False: null argument or already started.
- `nativeSetSurface` is synchronous both ways. A non-null surface always rebuilds
  the swapchain, so call it only on a real `surfaceChanged`.
- `nativeSetSurface` and `nativeStop` can block if the driver hangs. The host
  watchdog must run on a thread that never calls into this library except
  `nativeStatus`, and should also guard the main thread's call.
- After `nativeStop`, kill the `:gfx` process. Device and instance are not destroyed.
- Host calls `holder.setFixedSize(854, 480)`. The swapchain takes the surface's size;
  `width`/`height` are only a fallback.

## Status
`stage`: idle, load, instance, surface, device, swapchain, running, paused, error.
`frames`: successful presents, cumulative across surfaces.
`fpsAvg`: over active time only. `frameMsP99`: last 1024 frames.
`surfaceGen`: increments for each surface attached.
`lastError`: "<stage>: <reason>" or null. Errors are final until the process restarts.
`<workDir>/stage.txt` holds the latest stage for crash reports.

## Watchdog and PixelCopy
- Heartbeat: `frames` must advance within 30 s while stage is `running`. Do not
  count `paused`. A stage stuck in load..swapchain for 30 s is also a hang.
- PixelCopy: background is never black and a white vertical bar moves. Take two
  copies about 500 ms apart: both non-black and different from each other.
- `m2a` runs until `nativeStop`; the host decides pass at `frames >= 300` plus PixelCopy.

## CI
`runtime/gfx/CMakeLists.txt` copies `libdmc3_gfx.so` into `app/src/main/jniLibs`.
The existing workflow, release step and 16 KB check need no change.
