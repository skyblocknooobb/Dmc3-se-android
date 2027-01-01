#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <atomic>
#include <string>
#include <thread>
#include <sstream>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "DMC3M4", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "DMC3M4", __VA_ARGS__)

using PFN_dmc3_run = int (*)(const char*, void*, int, int, const char*);
using PFN_dmc3_stop = void (*)();
using PFN_dmc3_frames = uint32_t (*)();
using PFN_dmc3_stage = const char* (*)();

static std::atomic<bool> g_running{false};
static std::string g_err;
static void* g_so = nullptr;
static PFN_dmc3_stop g_stop = nullptr;
static PFN_dmc3_frames g_frames = nullptr;
static PFN_dmc3_stage g_stage = nullptr;
static std::thread g_thread;
static ANativeWindow* g_win = nullptr;

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_dmc3recomp_gfx_NativeM4_nativeStart(
    JNIEnv* env, jclass, jobject surface, jstring jSoPath, jstring jExePath,
    jstring jWorkDir, jint width, jint height) {
  if (g_running.exchange(true)) return JNI_FALSE;
  g_err.clear();

  const char* cSo = env->GetStringUTFChars(jSoPath, nullptr);
  const char* cExe = env->GetStringUTFChars(jExePath, nullptr);
  const char* cWork = env->GetStringUTFChars(jWorkDir, nullptr);
  std::string soPath(cSo), exePath(cExe), workDir(cWork);
  env->ReleaseStringUTFChars(jSoPath, cSo);
  env->ReleaseStringUTFChars(jExePath, cExe);
  env->ReleaseStringUTFChars(jWorkDir, cWork);

  g_win = ANativeWindow_fromSurface(env, surface);
  if (!g_win) {
    g_err = "ANativeWindow_fromSurface failed";
    g_running = false;
    return JNI_FALSE;
  }

  g_so = dlopen(soPath.c_str(), RTLD_NOW | RTLD_GLOBAL);
  if (!g_so) {
    g_err = std::string("dlopen libdmc3game.so failed: ") + dlerror();
    LOGE("%s", g_err.c_str());
    g_running = false;
    return JNI_FALSE;
  }
  auto runFn = reinterpret_cast<PFN_dmc3_run>(dlsym(g_so, "dmc3_run"));
  g_stop = reinterpret_cast<PFN_dmc3_stop>(dlsym(g_so, "dmc3_request_stop"));
  g_frames = reinterpret_cast<PFN_dmc3_frames>(dlsym(g_so, "dmc3_get_frames"));
  g_stage = reinterpret_cast<PFN_dmc3_stage>(dlsym(g_so, "dmc3_get_stage"));
  if (!runFn) {
    g_err = "dlsym dmc3_run missing";
    g_running = false;
    return JNI_FALSE;
  }

  int w = width > 0 ? width : 854;
  int h = height > 0 ? height : 480;
  g_thread = std::thread([runFn, exePath, workDir, w, h]() {
    LOGI("Starting dmc3_run(%s, %dx%d)", exePath.c_str(), w, h);
    int rc = runFn(exePath.c_str(), g_win, w, h, workDir.c_str());
    LOGI("dmc3_run exited rc=%d", rc);
    if (rc != 0) g_err = "dmc3_run returned " + std::to_string(rc);
    g_running = false;
  });
  return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_dmc3recomp_gfx_NativeM4_nativeStop(JNIEnv*, jclass) {
  if (g_stop) g_stop();
  g_running = false;
}

JNIEXPORT jstring JNICALL
Java_com_dmc3recomp_gfx_NativeM4_nativeStatus(JNIEnv* env, jclass) {
  uint32_t f = g_frames ? g_frames() : 0;
  const char* st = g_stage ? g_stage() : "idle";
  std::ostringstream oss;
  oss << "{\"running\":" << (g_running ? "true" : "false")
      << ",\"stage\":\"" << st << "\""
      << ",\"frames\":" << f
      << ",\"lastError\":" << (g_err.empty() ? "null" : ("\"" + g_err + "\""))
      << "}";
  return env->NewStringUTF(oss.str().c_str());
}

} // extern "C"
