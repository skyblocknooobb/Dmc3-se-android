#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include <d3d9.h>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "DMC3M2B", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "DMC3M2B", __VA_ARGS__)

using PFN_Direct3DCreate9 = IDirect3D9* (*)(UINT);

namespace {

struct Vertex {
  float x, y, z, rhw;
  float u, v;
};

constexpr DWORD kFVF = D3DFVF_XYZRHW | D3DFVF_TEX1;

static std::string jsonEscape(const std::string& s) {
  std::string out;
  out.reserve(s.size() + 8);
  for (char c : s) {
    if (c == '\\') out += "\\\\";
    else if (c == '"') out += "\\\"";
    else if (c == '\n') out += "\\n";
    else if (c == '\r') out += "\\r";
    else out += c;
  }
  return out;
}

static uint16_t pack565(uint8_t r, uint8_t g, uint8_t b) {
  return static_cast<uint16_t>(((r >> 3) << 11) | ((g >> 2) << 5) | (b >> 3));
}

// 128x128 DXT1 (BC1) opaque checkerboard (red / yellow)
static std::vector<uint8_t> makeDxt1Checker(uint32_t w, uint32_t h) {
  const uint32_t bw = w / 4, bh = h / 4;
  std::vector<uint8_t> data(bw * bh * 8);
  for (uint32_t by = 0; by < bh; ++by) {
    for (uint32_t bx = 0; bx < bw; ++bx) {
      uint8_t* p = &data[(by * bw + bx) * 8];
      bool flip = ((bx / 4) + (by / 4)) & 1;
      uint16_t c0 = flip ? pack565(255, 220, 40) : pack565(220, 40, 40);
      uint16_t c1 = flip ? pack565(220, 40, 40)  : pack565(255, 220, 40);
      std::memcpy(p + 0, &c0, 2);
      std::memcpy(p + 2, &c1, 2);
      // 2x2 sub-block pattern using c0 and c1
      p[4] = 0x50;
      p[5] = 0x50;
      p[6] = 0x05;
      p[7] = 0x05;
    }
  }
  return data;
}

// 128x128 DXT5 (BC3) cyan/magenta blocks with smooth horizontal alpha ramp
static std::vector<uint8_t> makeDxt5AlphaGrad(uint32_t w, uint32_t h) {
  const uint32_t bw = w / 4, bh = h / 4;
  std::vector<uint8_t> data(bw * bh * 16);
  for (uint32_t by = 0; by < bh; ++by) {
    for (uint32_t bx = 0; bx < bw; ++bx) {
      uint8_t* p = &data[(by * bw + bx) * 16];
      uint8_t a0 = static_cast<uint8_t>((bx * 255) / (bw - 1));
      uint8_t a1 = static_cast<uint8_t>(std::max<int>(0, int(a0) - 32));
      p[0] = a0;
      p[1] = a1;
      std::memset(p + 2, 0x00, 6); // index 0 = a0 across all 16 pixels
      bool flip = ((bx / 4) + (by / 4)) & 1;
      uint16_t c0 = flip ? pack565(40, 230, 255) : pack565(255, 60, 220);
      uint16_t c1 = flip ? pack565(20, 80, 140)  : pack565(120, 20, 140);
      std::memcpy(p + 8, &c0, 2);
      std::memcpy(p + 10, &c1, 2);
      p[12] = 0x00; p[13] = 0xAA; p[14] = 0xAA; p[15] = 0x00;
    }
  }
  return data;
}

struct M2bState {
  std::mutex mtx;
  std::thread thread;
  std::atomic<bool> stopRequested{false};
  std::atomic<bool> running{false};
  std::atomic<bool> surfaceDirty{false};
  std::atomic<uint64_t> frames{0};
  std::atomic<uint32_t> surfaceGen{0};
  std::atomic<double> fpsAvg{0.0};
  std::atomic<double> frameMsP99{0.0};
  std::string stage = "idle";
  std::string lastError;
  std::string workDir;
  int targetFps = 0;

  ANativeWindow* pendingWindow = nullptr;
  ANativeWindow* activeWindow  = nullptr;

  void setStage(const std::string& s) {
    {
      std::lock_guard<std::mutex> lk(mtx);
      stage = s;
    }
    LOGI("stage %s", s.c_str());
    if (!workDir.empty()) {
      FILE* f = std::fopen((workDir + "/stage.txt").c_str(), "w");
      if (f) {
        std::fputs(s.c_str(), f);
        std::fclose(f);
      }
    }
  }

  void setError(const std::string& e) {
    {
      std::lock_guard<std::mutex> lk(mtx);
      lastError = e;
    }
    LOGE("error: %s", e.c_str());
  }
};

static M2bState g;

static bool createCompressedTex(
    IDirect3DDevice9* dev,
    uint32_t w, uint32_t h,
    D3DFORMAT fmt,
    const std::vector<uint8_t>& src,
    IDirect3DTexture9** outTex) {
  IDirect3DTexture9* tex = nullptr;
  HRESULT hr = dev->CreateTexture(w, h, 1, 0, fmt, D3DPOOL_MANAGED, &tex, nullptr);
  if (FAILED(hr) || !tex) {
    g.setError("CreateTexture failed fmt=" + std::to_string(static_cast<uint32_t>(fmt)) +
               " hr=" + std::to_string(static_cast<long>(hr)));
    return false;
  }
  D3DLOCKED_RECT lr{};
  hr = tex->LockRect(0, &lr, nullptr, 0);
  if (FAILED(hr) || !lr.pBits) {
    tex->Release();
    g.setError("LockRect failed hr=" + std::to_string(static_cast<long>(hr)));
    return false;
  }
  const uint32_t bh = h / 4;
  const uint32_t rowBytes = (w / 4) * ((fmt == D3DFMT_DXT1) ? 8 : 16);
  for (uint32_t r = 0; r < bh; ++r) {
    std::memcpy(static_cast<uint8_t*>(lr.pBits) + r * lr.Pitch,
                src.data() + r * rowBytes, rowBytes);
  }
  tex->UnlockRect(0);
  *outTex = tex;
  return true;
}

static void fillPresentParams(D3DPRESENT_PARAMETERS& pp, ANativeWindow* win, int targetFps) {
  std::memset(&pp, 0, sizeof(pp));
  pp.BackBufferWidth        = 854;
  pp.BackBufferHeight       = 480;
  pp.BackBufferFormat       = D3DFMT_A8R8G8B8;
  pp.BackBufferCount        = 3;
  pp.MultiSampleType        = D3DMULTISAMPLE_NONE;
  pp.SwapEffect             = D3DSWAPEFFECT_DISCARD;
  pp.hDeviceWindow          = reinterpret_cast<HWND>(win);
  pp.Windowed               = TRUE;
  pp.EnableAutoDepthStencil = FALSE;
  pp.PresentationInterval   = (targetFps <= 0)
      ? D3DPRESENT_INTERVAL_IMMEDIATE
      : D3DPRESENT_INTERVAL_ONE;
}

static void renderLoop() {
  g.running = true;
  g.setStage("env");

  setenv("DXVK_VULKAN_LIB", "libvulkan_panfrost.so", 1);
  setenv("DXVK_WSI_DRIVER", "Android", 1);
  setenv("DXVK_LOG_LEVEL", "debug", 1);
  if (!g.workDir.empty()) {
    setenv("DXVK_LOG_PATH", g.workDir.c_str(), 1);
  }

  g.setStage("dlopen_dxvk");
  void* lib = dlopen("libdxvk_d3d9.so", RTLD_NOW | RTLD_LOCAL);
  if (!lib) {
    const char* err = dlerror();
    g.setError(std::string("dlopen libdxvk_d3d9.so failed: ") + (err ? err : "unknown"));
    g.running = false;
    return;
  }

  auto createD3D9 = reinterpret_cast<PFN_Direct3DCreate9>(dlsym(lib, "Direct3DCreate9"));
  if (!createD3D9) {
    g.setError("dlsym Direct3DCreate9 failed");
    g.running = false;
    return;
  }

  g.setStage("d3d9_create");
  IDirect3D9* d3d = createD3D9(D3D_SDK_VERSION);
  if (!d3d) {
    g.setError("Direct3DCreate9 returned null");
    g.running = false;
    return;
  }

  ANativeWindow* win = nullptr;
  {
    std::lock_guard<std::mutex> lk(g.mtx);
    win = g.pendingWindow;
    g.pendingWindow = nullptr;
    g.surfaceDirty = false;
  }
  if (!win) {
    g.setError("No ANativeWindow at start");
    d3d->Release();
    g.running = false;
    return;
  }
  g.activeWindow = win;
  g.surfaceGen = 1;

  g.setStage("device_create");
  D3DPRESENT_PARAMETERS pp{};
  fillPresentParams(pp, win, g.targetFps);
  IDirect3DDevice9* dev = nullptr;
  HRESULT hr = d3d->CreateDevice(
      D3DADAPTER_DEFAULT,
      D3DDEVTYPE_HAL,
      reinterpret_cast<HWND>(win),
      D3DCREATE_HARDWARE_VERTEXPROCESSING | D3DCREATE_FPU_PRESERVE,
      &pp,
      &dev);
  if (FAILED(hr) || !dev) {
    g.setError("CreateDevice failed hr=" + std::to_string(static_cast<long>(hr)));
    d3d->Release();
    g.running = false;
    return;
  }

  g.setStage("textures");
  IDirect3DTexture9* texDxt1 = nullptr;
  IDirect3DTexture9* texDxt5 = nullptr;
  auto dxt1Data = makeDxt1Checker(128, 128);
  auto dxt5Data = makeDxt5AlphaGrad(128, 128);
  if (!createCompressedTex(dev, 128, 128, D3DFMT_DXT1, dxt1Data, &texDxt1) ||
      !createCompressedTex(dev, 128, 128, D3DFMT_DXT5, dxt5Data, &texDxt5)) {
    if (texDxt1) texDxt1->Release();
    if (texDxt5) texDxt5->Release();
    dev->Release();
    d3d->Release();
    g.running = false;
    return;
  }

  const Vertex quadLeft[4] = {
    {  60.f,  60.f, 0.5f, 1.0f, 0.f, 0.f },
    { 390.f,  60.f, 0.5f, 1.0f, 1.f, 0.f },
    {  60.f, 390.f, 0.5f, 1.0f, 0.f, 1.f },
    { 390.f, 390.f, 0.5f, 1.0f, 1.f, 1.f },
  };
  const Vertex quadRight[4] = {
    { 464.f,  60.f, 0.5f, 1.0f, 0.f, 0.f },
    { 794.f,  60.f, 0.5f, 1.0f, 1.f, 0.f },
    { 464.f, 390.f, 0.5f, 1.0f, 0.f, 1.f },
    { 794.f, 390.f, 0.5f, 1.0f, 1.f, 1.f },
  };

  g.setStage("running");
  auto tStart = std::chrono::steady_clock::now();
  std::vector<double> frameMs;
  frameMs.reserve(256);

  while (!g.stopRequested.load()) {
    if (g.surfaceDirty.load()) {
      ANativeWindow* nextWin = nullptr;
      {
        std::lock_guard<std::mutex> lk(g.mtx);
        nextWin = g.pendingWindow;
        g.pendingWindow = nullptr;
        g.surfaceDirty = false;
      }
      if (g.activeWindow && g.activeWindow != nextWin) {
        ANativeWindow_release(g.activeWindow);
      }
      g.activeWindow = nextWin;
      if (nextWin) {
        fillPresentParams(pp, nextWin, g.targetFps);
        hr = dev->Reset(&pp);
        if (FAILED(hr)) {
          g.setError("Reset failed hr=" + std::to_string(static_cast<long>(hr)));
          break;
        }
        g.surfaceGen++;
      }
    }

    if (!g.activeWindow) {
      std::this_thread::sleep_for(std::chrono::milliseconds(16));
      continue;
    }

    auto t0 = std::chrono::steady_clock::now();
    uint64_t f = g.frames.load();

    dev->Clear(0, nullptr, D3DCLEAR_TARGET, D3DCOLOR_ARGB(255, 20, 26, 46), 1.0f, 0);

    // Animated white bar across the bottom for PixelCopy diff verification
    LONG barX = static_cast<LONG>((f * 10) % 774);
    D3DRECT barRect{ barX, 420, barX + 80, 456 };
    dev->Clear(1, &barRect, D3DCLEAR_TARGET, D3DCOLOR_ARGB(255, 255, 255, 255), 1.0f, 0);

    if (SUCCEEDED(dev->BeginScene())) {
      dev->SetVertexShader(nullptr);
      dev->SetPixelShader(nullptr);
      dev->SetFVF(kFVF);
      dev->SetRenderState(D3DRS_LIGHTING, FALSE);
      dev->SetRenderState(D3DRS_ZENABLE, FALSE);
      dev->SetRenderState(D3DRS_CULLMODE, D3DCULL_NONE);

      // Left quad: DXT1 (BC1) opaque
      dev->SetRenderState(D3DRS_ALPHABLENDENABLE, FALSE);
      dev->SetTexture(0, texDxt1);
      dev->DrawPrimitiveUP(D3DPT_TRIANGLESTRIP, 2, quadLeft, sizeof(Vertex));

      // Right quad: DXT5 (BC3) alpha-blended
      dev->SetRenderState(D3DRS_ALPHABLENDENABLE, TRUE);
      dev->SetRenderState(D3DRS_SRCBLEND, D3DBLEND_SRCALPHA);
      dev->SetRenderState(D3DRS_DESTBLEND, D3DBLEND_INVSRCALPHA);
      dev->SetTexture(0, texDxt5);
      dev->DrawPrimitiveUP(D3DPT_TRIANGLESTRIP, 2, quadRight, sizeof(Vertex));

      dev->EndScene();
    }

    hr = dev->Present(nullptr, nullptr, nullptr, nullptr);
    if (FAILED(hr) && hr != D3DERR_DEVICELOST) {
      g.setError("Present failed hr=" + std::to_string(static_cast<long>(hr)));
      break;
    }

    uint64_t done = ++g.frames;
    auto t1 = std::chrono::steady_clock::now();
    double ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
    frameMs.push_back(ms);
    if (frameMs.size() >= 120) {
      std::sort(frameMs.begin(), frameMs.end());
      g.frameMsP99 = frameMs[static_cast<size_t>(frameMs.size() * 0.99)];
      frameMs.clear();
    }
    double elapsed = std::chrono::duration<double>(t1 - tStart).count();
    if (elapsed > 0.1) {
      g.fpsAvg = static_cast<double>(done) / elapsed;
    }
    if (g.targetFps > 0) {
      double targetMs = 1000.0 / g.targetFps;
      if (ms < targetMs) {
        std::this_thread::sleep_for(std::chrono::duration<double, std::milli>(targetMs - ms));
      }
    }
  }

  g.setStage("stopped");
  texDxt1->Release();
  texDxt5->Release();
  dev->Release();
  d3d->Release();
  if (g.activeWindow) {
    ANativeWindow_release(g.activeWindow);
    g.activeWindow = nullptr;
  }
  g.running = false;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_dmc3recomp_gfx_NativeM2b_nativeStart(
    JNIEnv* env, jclass, jobject surface, jstring workDirJ, jint targetFps) {
  if (g.running.load() || !surface) return JNI_FALSE;
  const char* wd = env->GetStringUTFChars(workDirJ, nullptr);
  {
    std::lock_guard<std::mutex> lk(g.mtx);
    g.workDir = wd ? wd : "";
    g.lastError.clear();
    g.stage = "init";
    g.pendingWindow = ANativeWindow_fromSurface(env, surface);
    g.targetFps = targetFps;
  }
  if (wd) env->ReleaseStringUTFChars(workDirJ, wd);
  g.stopRequested = false;
  g.frames = 0;
  g.fpsAvg = 0.0;
  g.frameMsP99 = 0.0;
  g.thread = std::thread(renderLoop);
  return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_dmc3recomp_gfx_NativeM2b_nativeSetSurface(JNIEnv* env, jclass, jobject surface) {
  std::lock_guard<std::mutex> lk(g.mtx);
  if (g.pendingWindow) {
    ANativeWindow_release(g.pendingWindow);
    g.pendingWindow = nullptr;
  }
  if (surface) {
    g.pendingWindow = ANativeWindow_fromSurface(env, surface);
  }
  g.surfaceDirty = true;
}

extern "C" JNIEXPORT void JNICALL
Java_com_dmc3recomp_gfx_NativeM2b_nativeStop(JNIEnv*, jclass) {
  g.stopRequested = true;
  if (g.thread.joinable()) g.thread.join();
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_dmc3recomp_gfx_NativeM2b_nativeStatus(JNIEnv* env, jclass) {
  std::string stage, err;
  {
    std::lock_guard<std::mutex> lk(g.mtx);
    stage = g.stage;
    err = g.lastError;
  }
  std::ostringstream os;
  os << "{"
     << "\"stage\":\"" << jsonEscape(stage) << "\","
     << "\"frames\":" << g.frames.load() << ","
     << "\"fpsAvg\":" << g.fpsAvg.load() << ","
     << "\"frameMsP99\":" << g.frameMsP99.load() << ","
     << "\"surfaceGen\":" << g.surfaceGen.load() << ","
     << "\"lastError\":" << (err.empty() ? "null" : ("\"" + jsonEscape(err) + "\""))
     << "}";
  return env->NewStringUTF(os.str().c_str());
}
