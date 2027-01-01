#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <pthread.h>
#include <signal.h>
#include <unistd.h>
#include <fcntl.h>
#include <atomic>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <string>
#include <sstream>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "DMC3M4", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "DMC3M4", __VA_ARGS__)

static const char* LOG_PATH = "/sdcard/Download/m4_log.txt";
static void flog(const char* fmt, ...) {
  FILE* f = fopen(LOG_PATH, "a");
  if (!f) return;
  va_list ap;
  va_start(ap, fmt);
  vfprintf(f, fmt, ap);
  va_end(ap);
  fputc('\n', f);
  fflush(f);
  fclose(f);
}

using PFN_dmc3_run = int (*)(const char*, void*, int, int, const char*);
using PFN_dmc3_stop = void (*)();
using PFN_dmc3_frames = uint32_t (*)();
using PFN_dmc3_stage = const char* (*)();
using PFN_dmc3_set_input = void (*)(uint32_t, int16_t, int16_t, int16_t, int16_t);

static std::atomic<bool> g_running{false};
static std::string g_err;
static void* g_so = nullptr;
static PFN_dmc3_stop g_stop = nullptr;
static PFN_dmc3_frames g_frames = nullptr;
static PFN_dmc3_stage g_stage = nullptr;
static PFN_dmc3_set_input g_set_input = nullptr;
static ANativeWindow* g_win = nullptr;
static void (*g_report)(int, void*, void*) = nullptr;

static void on_sig(int sig, siginfo_t* si, void* context) {
  int fd = open(LOG_PATH, O_WRONLY | O_CREAT | O_APPEND, 0644);
  if (fd >= 0) {
    char buf[256];
    const char* st = g_stage ? g_stage() : "none";
    uint32_t fr = g_frames ? g_frames() : 0;
    int n = snprintf(buf, sizeof(buf),
      "CRASH sig=%d si_code=%d addr=%p stage=%s frames=%u\n",
      sig, si ? si->si_code : -1, si ? si->si_addr : nullptr, st, fr);
    if (n > 0) write(fd, buf, n);
    if (g_report) g_report(fd, si ? si->si_addr : nullptr, context);
    close(fd);
  }
  _exit(128 + sig);
}

struct RunArgs {
  PFN_dmc3_run runFn;
  std::string exePath;
  std::string workDir;
  int w, h;
};

static void* run_thread(void* p) {
  RunArgs* a = static_cast<RunArgs*>(p);
  static char alt[65536];   // lets the handler run even after a stack overflow
  stack_t ss{}; ss.ss_sp = alt; ss.ss_size = sizeof alt;
  sigaltstack(&ss, nullptr);
  flog("thread: entering dmc3_run(%s, %dx%d, work=%s)",
       a->exePath.c_str(), a->w, a->h, a->workDir.c_str());
  int rc = a->runFn(a->exePath.c_str(), g_win, a->w, a->h, a->workDir.c_str());
  flog("thread: dmc3_run returned rc=%d", rc);
  if (rc != 0) g_err = "dmc3_run returned " + std::to_string(rc);
  g_running = false;
  delete a;
  return nullptr;
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_dmc3recomp_gfx_NativeM4_nativeStart(
    JNIEnv* env, jclass, jobject surface, jstring jSoPath, jstring jExePath,
    jstring jWorkDir, jint width, jint height) {
  if (g_running.exchange(true)) return JNI_FALSE;
  g_err.clear();

  struct sigaction sa{};
  sa.sa_sigaction = on_sig;
  sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
  sigaction(SIGSEGV, &sa, nullptr);
  sigaction(SIGABRT, &sa, nullptr);
  sigaction(SIGBUS,  &sa, nullptr);
  sigaction(SIGILL,  &sa, nullptr);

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
    flog("ERROR: %s", g_err.c_str());
    g_running = false;
    return JNI_FALSE;
  }

  g_so = dlopen(soPath.c_str(), RTLD_NOW | RTLD_GLOBAL);
  if (!g_so) {
    g_err = std::string("dlopen libdmc3game.so failed: ") + dlerror();
    flog("ERROR: %s", g_err.c_str());
    g_running = false;
    return JNI_FALSE;
  }

  auto runFn = reinterpret_cast<PFN_dmc3_run>(dlsym(g_so, "dmc3_run"));
  g_stop = reinterpret_cast<PFN_dmc3_stop>(dlsym(g_so, "dmc3_request_stop"));
  g_frames = reinterpret_cast<PFN_dmc3_frames>(dlsym(g_so, "dmc3_get_frames"));
  g_stage = reinterpret_cast<PFN_dmc3_stage>(dlsym(g_so, "dmc3_get_stage"));
  g_set_input = reinterpret_cast<PFN_dmc3_set_input>(dlsym(g_so, "dmc3_set_input"));
  g_report = reinterpret_cast<void (*)(int, void*, void*)>(dlsym(g_so, "dmc3_crash_report"));
  flog("dlsym ok: run=%p set_input=%p", runFn, g_set_input);

  if (!runFn) {
    g_err = "dlsym dmc3_run missing";
    flog("ERROR: %s", g_err.c_str());
    g_running = false;
    return JNI_FALSE;
  }

  auto* args = new RunArgs{runFn, exePath, workDir, width > 0 ? width : 854, height > 0 ? height : 480};
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setstacksize(&attr, 16 * 1024 * 1024);
  pthread_t tid;
  int pr = pthread_create(&tid, &attr, run_thread, args);
  pthread_attr_destroy(&attr);
  if (pr != 0) {
    g_err = "pthread_create failed: " + std::to_string(pr);
    delete args;
    g_running = false;
    return JNI_FALSE;
  }
  pthread_detach(tid);
  return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_dmc3recomp_gfx_NativeM4_nativeStop(JNIEnv*, jclass) {
  if (g_stop) g_stop();
  g_running = false;
}

JNIEXPORT void JNICALL
Java_com_dmc3recomp_gfx_NativeM4_nativeSetInput(JNIEnv*, jclass, jint buttons, jint lx, jint ly, jint rx, jint ry) {
  if (g_set_input) g_set_input((uint32_t)buttons, (int16_t)lx, (int16_t)ly, (int16_t)rx, (int16_t)ry);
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
