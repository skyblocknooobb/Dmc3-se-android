// M2a: raw Vulkan present on a directly dlopen'ed ICD (no Android loader).
// One render thread owns every Vulkan object and the ANativeWindow reference.
#define VK_NO_PROTOTYPES
#define VK_USE_PLATFORM_ANDROID_KHR
#include <vulkan/vulkan.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <jni.h>
#include <unistd.h>
#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "DMC3D3D9", __VA_ARGS__)
using Clock = std::chrono::steady_clock;

namespace {

struct Config { std::string gate, driver, workDir; int width = 854, height = 480, fps = 30; };

// Flat JSON only. Android's JSONObject writes "/" as "\/", so unescape.
std::string jsonStr(const std::string& j, const char* key, const char* def) {
  size_t p = j.find("\"" + std::string(key) + "\"");
  if (p == std::string::npos) return def;
  p = j.find(':', p);
  if (p == std::string::npos) return def;
  p = j.find_first_not_of(" \t\r\n", p + 1);
  if (p == std::string::npos || j[p] != '"') return def;
  std::string out;
  for (++p; p < j.size() && j[p] != '"'; ++p) {
    if (j[p] == '\\' && p + 1 < j.size()) ++p;
    out += j[p];
  }
  return out;
}
int jsonInt(const std::string& j, const char* key, int def) {
  size_t p = j.find("\"" + std::string(key) + "\"");
  if (p == std::string::npos) return def;
  p = j.find(':', p);
  return p == std::string::npos ? def : atoi(j.c_str() + p + 1);
}

std::mutex apiLock;                    // serialises the JNI entry points
std::mutex lock;                       // guards everything down to the thread
std::condition_variable wake, acked;
ANativeWindow* pending = nullptr;      // new window waiting for the render thread
bool surfaceRequest = false, quit = false, running = false;
uint64_t requestSeq = 0, ackSeq = 0;
std::string stageName = "idle", lastError;
uint64_t frames = 0;
int surfaceGen = 0;
double activeMs = 0;
float frameMs[1024];
size_t frameCount = 0;
std::thread worker;

void setStage(const Config& c, const char* s) {  // breadcrumb survives a native crash
  { std::lock_guard<std::mutex> g(lock); stageName = s; }
  LOG("stage %s", s);
  if (FILE* f = fopen((c.workDir + "/stage.txt").c_str(), "w")) {
    fputs(s, f); fflush(f); fsync(fileno(f)); fclose(f);
  }
}

#define CHECK(x) do { VkResult r_ = (x); if (r_ != VK_SUCCESS) \
  throw std::runtime_error(std::string(#x " = ") + std::to_string(r_)); } while (0)
#define IFN(n) auto n = reinterpret_cast<PFN_##n>(gipa(inst, #n)); \
  if (!n) throw std::runtime_error("missing " #n)

struct Renderer {
  const Config& cfg;
  PFN_vkGetInstanceProcAddr gipa = nullptr;
  VkInstance inst = VK_NULL_HANDLE;
  VkPhysicalDevice pd = VK_NULL_HANDLE;
  VkDevice dev = VK_NULL_HANDLE;
  VkQueue queue = VK_NULL_HANDLE;
  uint32_t family = 0;
  VkSurfaceKHR surface = VK_NULL_HANDLE;
  VkSwapchainKHR chain = VK_NULL_HANDLE;
  VkRenderPass pass = VK_NULL_HANDLE;
  VkExtent2D extent{};
  std::vector<VkImageView> views;
  std::vector<VkFramebuffer> fbs;
  std::vector<VkSemaphore> done;       // one per swapchain image
  VkSemaphore acquired = VK_NULL_HANDLE;
  VkFence fence = VK_NULL_HANDLE;
  VkCommandPool pool = VK_NULL_HANDLE;
  VkCommandBuffer cmd = VK_NULL_HANDLE;
  ANativeWindow* window = nullptr;
  uint64_t tick = 0;

  explicit Renderer(const Config& c) : cfg(c) {}

  void init() {
    setStage(cfg, "load");
    void* lib = dlopen(cfg.driver.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!lib) { const char* e = dlerror(); throw std::runtime_error(e ? e : "dlopen failed"); }
    auto negotiate = reinterpret_cast<VkResult (*)(uint32_t*)>(dlsym(lib, "vk_icdNegotiateLoaderICDInterfaceVersion"));
    uint32_t version = 5;
    if (negotiate) negotiate(&version);
    gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(lib, "vk_icdGetInstanceProcAddr"));
    if (!gipa) throw std::runtime_error("no vk_icdGetInstanceProcAddr");

    setStage(cfg, "instance");
    IFN(vkEnumerateInstanceExtensionProperties);
    uint32_t n = 0;
    CHECK(vkEnumerateInstanceExtensionProperties(nullptr, &n, nullptr));
    std::vector<VkExtensionProperties> ext(n);
    CHECK(vkEnumerateInstanceExtensionProperties(nullptr, &n, ext.data()));
    for (auto& e : ext) LOG("instance ext %s", e.extensionName);
    const char* want[] = {VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_ANDROID_SURFACE_EXTENSION_NAME};
    for (const char* w : want)
      if (std::none_of(ext.begin(), ext.end(), [&](const VkExtensionProperties& e) { return !strcmp(e.extensionName, w); }))
        throw std::runtime_error(std::string("ICD lacks ") + w);
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.apiVersion = VK_API_VERSION_1_3;
    VkInstanceCreateInfo ici{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ici.pApplicationInfo = &app;
    ici.enabledExtensionCount = 2;
    ici.ppEnabledExtensionNames = want;
    IFN(vkCreateInstance);
    CHECK(vkCreateInstance(&ici, nullptr, &inst));
  }

  void createDevice() {
    setStage(cfg, "device");
    IFN(vkEnumeratePhysicalDevices); IFN(vkGetPhysicalDeviceQueueFamilyProperties);
    IFN(vkGetPhysicalDeviceSurfaceSupportKHR); IFN(vkCreateDevice); IFN(vkGetDeviceQueue);
    IFN(vkCreateCommandPool); IFN(vkAllocateCommandBuffers); IFN(vkCreateSemaphore); IFN(vkCreateFence);
    uint32_t n = 1;
    VkResult r = vkEnumeratePhysicalDevices(inst, &n, &pd);
    if ((r != VK_SUCCESS && r != VK_INCOMPLETE) || !n) throw std::runtime_error("no physical device");
    vkGetPhysicalDeviceQueueFamilyProperties(pd, &n, nullptr);
    std::vector<VkQueueFamilyProperties> q(n);
    vkGetPhysicalDeviceQueueFamilyProperties(pd, &n, q.data());
    for (family = 0; family < n; family++) {
      VkBool32 ok = VK_FALSE;
      CHECK(vkGetPhysicalDeviceSurfaceSupportKHR(pd, family, surface, &ok));
      if (ok && (q[family].queueFlags & VK_QUEUE_GRAPHICS_BIT)) break;
    }
    if (family == n) throw std::runtime_error("no graphics+present queue");
    float priority = 1;
    VkDeviceQueueCreateInfo qci{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    qci.queueFamilyIndex = family; qci.queueCount = 1; qci.pQueuePriorities = &priority;
    const char* swapchainExt = VK_KHR_SWAPCHAIN_EXTENSION_NAME;
    VkDeviceCreateInfo dci{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    dci.queueCreateInfoCount = 1; dci.pQueueCreateInfos = &qci;
    dci.enabledExtensionCount = 1; dci.ppEnabledExtensionNames = &swapchainExt;
    CHECK(vkCreateDevice(pd, &dci, nullptr, &dev));
    vkGetDeviceQueue(dev, family, 0, &queue);
    VkCommandPoolCreateInfo pci{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT; pci.queueFamilyIndex = family;
    CHECK(vkCreateCommandPool(dev, &pci, nullptr, &pool));
    VkCommandBufferAllocateInfo cai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    cai.commandPool = pool; cai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY; cai.commandBufferCount = 1;
    CHECK(vkAllocateCommandBuffers(dev, &cai, &cmd));
    VkFenceCreateInfo fci{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    fci.flags = VK_FENCE_CREATE_SIGNALED_BIT;
    CHECK(vkCreateFence(dev, &fci, nullptr, &fence));
  }

  void destroyChain() {
    if (!dev) return;
    IFN(vkDeviceWaitIdle); IFN(vkDestroyFramebuffer); IFN(vkDestroyImageView); IFN(vkDestroySemaphore);
    IFN(vkDestroyRenderPass); IFN(vkDestroySwapchainKHR);
    vkDeviceWaitIdle(dev);
    for (auto f : fbs) vkDestroyFramebuffer(dev, f, nullptr);
    for (auto v : views) vkDestroyImageView(dev, v, nullptr);
    for (auto s : done) vkDestroySemaphore(dev, s, nullptr);
    fbs.clear(); views.clear(); done.clear();
    if (acquired) vkDestroySemaphore(dev, acquired, nullptr);
    if (pass) vkDestroyRenderPass(dev, pass, nullptr);
    if (chain) vkDestroySwapchainKHR(dev, chain, nullptr);
    acquired = VK_NULL_HANDLE; pass = VK_NULL_HANDLE; chain = VK_NULL_HANDLE;
  }

  void detach() {
    destroyChain();
    if (surface) { IFN(vkDestroySurfaceKHR); vkDestroySurfaceKHR(inst, surface, nullptr); surface = VK_NULL_HANDLE; }
    if (window) { ANativeWindow_release(window); window = nullptr; }
  }

  void attach(ANativeWindow* w) {      // takes ownership of the reference
    window = w;
    setStage(cfg, "surface");
    IFN(vkCreateAndroidSurfaceKHR);
    VkAndroidSurfaceCreateInfoKHR sci{VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR};
    sci.window = window;
    CHECK(vkCreateAndroidSurfaceKHR(inst, &sci, nullptr, &surface));
    if (!dev) createDevice();
    else {
      IFN(vkGetPhysicalDeviceSurfaceSupportKHR);
      VkBool32 ok = VK_FALSE;
      CHECK(vkGetPhysicalDeviceSurfaceSupportKHR(pd, family, surface, &ok));
      if (!ok) throw std::runtime_error("queue cannot present to new surface");
    }
    createChain();
    { std::lock_guard<std::mutex> g(lock); surfaceGen++; }
  }

  void createChain() {
    setStage(cfg, "swapchain");
    IFN(vkGetPhysicalDeviceSurfaceCapabilitiesKHR); IFN(vkGetPhysicalDeviceSurfaceFormatsKHR);
    IFN(vkCreateSwapchainKHR); IFN(vkGetSwapchainImagesKHR); IFN(vkCreateImageView);
    IFN(vkCreateRenderPass); IFN(vkCreateFramebuffer); IFN(vkCreateSemaphore);
    VkSurfaceCapabilitiesKHR caps;
    CHECK(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(pd, surface, &caps));
    uint32_t n = 0;
    CHECK(vkGetPhysicalDeviceSurfaceFormatsKHR(pd, surface, &n, nullptr));
    std::vector<VkSurfaceFormatKHR> formats(n);
    CHECK(vkGetPhysicalDeviceSurfaceFormatsKHR(pd, surface, &n, formats.data()));
    if (formats.empty()) throw std::runtime_error("no surface formats");
    VkSurfaceFormatKHR format = formats[0];
    for (auto& f : formats) if (f.format == VK_FORMAT_R8G8B8A8_UNORM) { format = f; break; }
    extent = caps.currentExtent;
    if (extent.width == UINT32_MAX) extent = {uint32_t(cfg.width), uint32_t(cfg.height)};
    if (!extent.width || !extent.height) throw std::runtime_error("zero surface extent");

    VkSwapchainCreateInfoKHR ci{VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
    ci.surface = surface;
    ci.minImageCount = caps.minImageCount + 1;
    if (caps.maxImageCount) ci.minImageCount = std::min(ci.minImageCount, caps.maxImageCount);
    ci.imageFormat = format.format; ci.imageColorSpace = format.colorSpace;
    ci.imageExtent = extent; ci.imageArrayLayers = 1;
    ci.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    // Identity avoids having to pre-rotate; Android may then report SUBOPTIMAL, which is fine.
    ci.preTransform = (caps.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR)
        ? VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR : caps.currentTransform;
    // Android often offers only INHERIT.
    ci.compositeAlpha = (caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
        ? VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR : VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
    ci.presentMode = VK_PRESENT_MODE_FIFO_KHR;
    ci.clipped = VK_TRUE;
    CHECK(vkCreateSwapchainKHR(dev, &ci, nullptr, &chain));
    CHECK(vkGetSwapchainImagesKHR(dev, chain, &n, nullptr));
    std::vector<VkImage> images(n);
    CHECK(vkGetSwapchainImagesKHR(dev, chain, &n, images.data()));
    LOG("swapchain %ux%u images=%u format=%d transform=%d", extent.width, extent.height, n, format.format, caps.currentTransform);

    VkAttachmentDescription at{};
    at.format = format.format; at.samples = VK_SAMPLE_COUNT_1_BIT;
    at.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR; at.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
    at.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE; at.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    at.finalLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
    VkAttachmentReference ref{0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
    VkSubpassDescription sub{};
    sub.colorAttachmentCount = 1; sub.pColorAttachments = &ref;
    VkSubpassDependency dep{VK_SUBPASS_EXTERNAL, 0, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
        VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, 0, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, 0};
    VkRenderPassCreateInfo rci{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
    rci.attachmentCount = 1; rci.pAttachments = &at; rci.subpassCount = 1; rci.pSubpasses = &sub;
    rci.dependencyCount = 1; rci.pDependencies = &dep;
    CHECK(vkCreateRenderPass(dev, &rci, nullptr, &pass));

    VkSemaphoreCreateInfo smi{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    CHECK(vkCreateSemaphore(dev, &smi, nullptr, &acquired));
    for (VkImage image : images) {
      VkImageViewCreateInfo vci{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
      vci.image = image; vci.viewType = VK_IMAGE_VIEW_TYPE_2D; vci.format = format.format;
      vci.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
      VkImageView view;
      CHECK(vkCreateImageView(dev, &vci, nullptr, &view));
      views.push_back(view);
      VkFramebufferCreateInfo fci{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
      fci.renderPass = pass; fci.attachmentCount = 1; fci.pAttachments = &view;
      fci.width = extent.width; fci.height = extent.height; fci.layers = 1;
      VkFramebuffer fb;
      CHECK(vkCreateFramebuffer(dev, &fci, nullptr, &fb));
      fbs.push_back(fb);
      VkSemaphore s;
      CHECK(vkCreateSemaphore(dev, &smi, nullptr, &s));
      done.push_back(s);
    }
  }

  // A surface on its way out can refuse a new swapchain. That is not fatal:
  // idle with no chain until the host sends the next surface.
  void recreateChain() {
    destroyChain();
    try {
      createChain();
      setStage(cfg, "running");
    } catch (const std::exception& e) {
      LOG("recreate failed, waiting for a new surface: %s", e.what());
      destroyChain();
      setStage(cfg, "paused");
    }
  }

  // True only when a frame was accepted by vkQueuePresentKHR.
  bool draw() {
    IFN(vkWaitForFences); IFN(vkResetFences); IFN(vkAcquireNextImageKHR); IFN(vkBeginCommandBuffer);
    IFN(vkCmdBeginRenderPass); IFN(vkCmdClearAttachments); IFN(vkCmdEndRenderPass);
    IFN(vkEndCommandBuffer); IFN(vkQueueSubmit); IFN(vkQueuePresentKHR);
    const uint64_t second = 1000000000ull;  // finite, so detach cannot hang here
    CHECK(vkWaitForFences(dev, 1, &fence, VK_TRUE, second));
    uint32_t i = 0;
    VkResult r = vkAcquireNextImageKHR(dev, chain, second, acquired, VK_NULL_HANDLE, &i);
    if (r == VK_ERROR_OUT_OF_DATE_KHR || r == VK_ERROR_SURFACE_LOST_KHR) { recreateChain(); return false; }
    if (r != VK_SUCCESS && r != VK_SUBOPTIMAL_KHR) throw std::runtime_error("acquire = " + std::to_string(r));

    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    CHECK(vkBeginCommandBuffer(cmd, &bi));
    float phase = (tick % 120) / 120.0f;
    VkClearValue background{};
    background.color = {{0.2f + 0.6f * phase, 0.25f, 0.8f - 0.6f * phase, 1.0f}};  // never black
    VkRenderPassBeginInfo rbi{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
    rbi.renderPass = pass; rbi.framebuffer = fbs[i]; rbi.renderArea = {{0, 0}, extent};
    rbi.clearValueCount = 1; rbi.pClearValues = &background;
    vkCmdBeginRenderPass(cmd, &rbi, VK_SUBPASS_CONTENTS_INLINE);
    uint32_t barWidth = std::max(1u, extent.width / 10);
    VkClearAttachment white{};
    white.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    white.clearValue.color = {{1, 1, 1, 1}};
    VkClearRect bar{};
    bar.rect = {{int32_t((tick * 4) % (extent.width - barWidth + 1)), 0}, {barWidth, extent.height}};
    bar.layerCount = 1;
    vkCmdClearAttachments(cmd, 1, &white, 1, &bar);
    vkCmdEndRenderPass(cmd);
    CHECK(vkEndCommandBuffer(cmd));

    VkPipelineStageFlags wait = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.waitSemaphoreCount = 1; si.pWaitSemaphores = &acquired; si.pWaitDstStageMask = &wait;
    si.commandBufferCount = 1; si.pCommandBuffers = &cmd;
    si.signalSemaphoreCount = 1; si.pSignalSemaphores = &done[i];
    CHECK(vkResetFences(dev, 1, &fence));
    CHECK(vkQueueSubmit(queue, 1, &si, fence));
    VkPresentInfoKHR pi{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
    pi.waitSemaphoreCount = 1; pi.pWaitSemaphores = &done[i];
    pi.swapchainCount = 1; pi.pSwapchains = &chain; pi.pImageIndices = &i;
    r = vkQueuePresentKHR(queue, &pi);
    if (r == VK_ERROR_OUT_OF_DATE_KHR || r == VK_ERROR_SURFACE_LOST_KHR) { recreateChain(); return false; }
    if (r != VK_SUCCESS && r != VK_SUBOPTIMAL_KHR) throw std::runtime_error("present = " + std::to_string(r));
    tick++;
    return true;
  }
};

void fail(const Config& c, const char* what) {
  std::string at;
  { std::lock_guard<std::mutex> g(lock); at = stageName; lastError = at + ": " + what; }
  LOG("error at %s: %s", at.c_str(), what);
  setStage(c, "error");
}

void renderLoop(Config cfg) {
  // Never torn down beyond the surface: the host kills :gfx after nativeStop().
  Renderer r(cfg);
  bool failed = false;
  try {
    if (cfg.gate != "m2a") throw std::runtime_error("gate not implemented: " + cfg.gate);
    r.init();
  } catch (const std::exception& e) { failed = true; fail(cfg, e.what()); }

  const bool uncapped = (cfg.fps <= 0);
  const auto period = std::chrono::microseconds(uncapped ? 0 : (1000000 / cfg.fps));
  Clock::time_point last{}, next{};
  for (;;) {
    ANativeWindow* incoming = nullptr;
    bool change = false;
    uint64_t seq = 0;
    {
      std::unique_lock<std::mutex> g(lock);
      wake.wait(g, [&] { return quit || surfaceRequest || (r.chain && !failed); });
      if (quit) break;
      if (surfaceRequest) {
        change = true; incoming = pending; pending = nullptr; surfaceRequest = false; seq = requestSeq;
      }
    }
    try {
      if (change) {
        r.detach();
        if (incoming && !failed) { r.attach(incoming); setStage(cfg, "running"); }
        else {
          if (incoming) ANativeWindow_release(incoming);
          if (!failed) setStage(cfg, "paused");
        }
        { std::lock_guard<std::mutex> g(lock); ackSeq = seq; }
        acked.notify_all();
        last = {}; next = Clock::now();  // paused time never counts
        continue;
      }
      if (!uncapped) { std::this_thread::sleep_until(next); next = std::max(next + period, Clock::now()); }
      if (!r.draw()) continue;
      auto now = Clock::now();
      std::lock_guard<std::mutex> g(lock);
      if (last != Clock::time_point{}) {
        float ms = std::chrono::duration<float, std::milli>(now - last).count();
        frameMs[frameCount++ % 1024] = ms;
        activeMs += ms;
      }
      last = now;
      frames++;
    } catch (const std::exception& e) {
      failed = true;
      fail(cfg, e.what());
      // After a device error, destroying objects may itself hang or crash, so only
      // tear down when the host is waiting for the window to be released.
      if (change) { { std::lock_guard<std::mutex> g(lock); ackSeq = seq; } acked.notify_all(); }
    }
  }
  r.detach();
}

// Caller holds apiLock. Blocks until the render thread has applied the change.
void requestSurface(ANativeWindow* w) {
  std::unique_lock<std::mutex> g(lock);
  if (!running) { if (w) ANativeWindow_release(w); return; }
  pending = w;
  surfaceRequest = true;
  uint64_t seq = ++requestSeq;
  wake.notify_all();
  acked.wait(g, [&] { return ackSeq >= seq; });
}

std::string escape(const std::string& s) {
  std::string o;
  for (char c : s) {
    if (c == '"' || c == '\\') o += '\\';
    o += static_cast<unsigned char>(c) < 32 ? ' ' : c;
  }
  return o;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL Java_com_dmc3recomp_gfx_NativeGfx_nativeStart(
    JNIEnv* env, jclass, jobject surface, jstring configJson) {
  std::lock_guard<std::mutex> api(apiLock);
  if (!surface || !configJson || worker.joinable()) return JNI_FALSE;
  const char* chars = env->GetStringUTFChars(configJson, nullptr);
  if (!chars) return JNI_FALSE;
  std::string json = chars;
  env->ReleaseStringUTFChars(configJson, chars);
  Config cfg;
  cfg.gate = jsonStr(json, "gate", "m2a");
  cfg.driver = jsonStr(json, "driverPath", "libvulkan_panfrost.so");
  cfg.workDir = jsonStr(json, "workDir", "");
  cfg.width = jsonInt(json, "width", 854);
  cfg.height = jsonInt(json, "height", 480);
  cfg.fps = jsonInt(json, "targetFps", 30);
  ANativeWindow* w = ANativeWindow_fromSurface(env, surface);
  if (!w) return JNI_FALSE;
  {
    std::lock_guard<std::mutex> g(lock);
    quit = false; running = true; lastError.clear();
    frames = 0; surfaceGen = 0; activeMs = 0; frameCount = 0;
    pending = w; surfaceRequest = true; ++requestSeq;
  }
  worker = std::thread(renderLoop, cfg);
  return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL Java_com_dmc3recomp_gfx_NativeGfx_nativeSetSurface(
    JNIEnv* env, jclass, jobject surface) {
  std::lock_guard<std::mutex> api(apiLock);
  requestSurface(surface ? ANativeWindow_fromSurface(env, surface) : nullptr);
}

extern "C" JNIEXPORT void JNICALL Java_com_dmc3recomp_gfx_NativeGfx_nativeStop(JNIEnv*, jclass) {
  std::lock_guard<std::mutex> api(apiLock);
  if (!worker.joinable()) return;
  { std::lock_guard<std::mutex> g(lock); quit = true; }
  wake.notify_all();
  worker.join();
  std::lock_guard<std::mutex> g(lock);
  if (pending) { ANativeWindow_release(pending); pending = nullptr; }
  surfaceRequest = false; running = false; stageName = "idle";
}

extern "C" JNIEXPORT jstring JNICALL Java_com_dmc3recomp_gfx_NativeGfx_nativeStatus(JNIEnv* env, jclass) {
  std::string out;
  {
    std::lock_guard<std::mutex> g(lock);
    size_t n = std::min<size_t>(frameCount, 1024);
    std::vector<float> t(frameMs, frameMs + n);
    std::sort(t.begin(), t.end());
    double p99 = n ? t[(n - 1) * 99 / 100] : 0;
    double avg = activeMs > 0 ? 1000.0 * frameCount / activeMs : 0;
    char num[160];
    snprintf(num, sizeof num, "\",\"frames\":%llu,\"fpsAvg\":%.2f,\"frameMsP99\":%.2f,\"surfaceGen\":%d,\"lastError\":",
             static_cast<unsigned long long>(frames), avg, p99, surfaceGen);
    out = "{\"stage\":\"" + stageName + num + (lastError.empty() ? "null" : "\"" + escape(lastError) + "\"") + "}";
  }
  return env->NewStringUTF(out.c_str());
}
