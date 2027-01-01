// M1 probe. One driver per process; the process is killed afterwards, so no teardown.
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>
#include <jni.h>
#include <dlfcn.h>
#include <unistd.h>
#include <android/log.h>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

static std::string work;
static void stage(const char* s) {  // breadcrumb survives a native crash
  __android_log_print(ANDROID_LOG_INFO, "DMC3RuntimeProbe", "stage %s", s);
  if (FILE* f = fopen((work + "/stage.txt").c_str(), "w")) { fputs(s, f); fflush(f); fsync(fileno(f)); fclose(f); }
}
#define VK(n) auto n = (PFN_##n)gipa(inst, #n); if (!n) throw "missing " #n
#define OK(x) if ((x) != VK_SUCCESS) throw "failed: " #x
static const char* B(bool b) { return b ? "true" : "false"; }

static void probe(const char* path, std::string& j) {
  stage("load");
  void* lib = dlopen(path ? path : "libvulkan.so", RTLD_NOW | RTLD_LOCAL);
  if (!lib) throw dlerror();
  PFN_vkGetInstanceProcAddr gipa;
  if (path) {  // direct ICD: no Android loader in between
    auto neg = (VkResult (*)(uint32_t*))dlsym(lib, "vk_icdNegotiateLoaderICDInterfaceVersion");
    uint32_t v = 5; if (neg) neg(&v);
    gipa = (PFN_vkGetInstanceProcAddr)dlsym(lib, "vk_icdGetInstanceProcAddr");
  } else gipa = (PFN_vkGetInstanceProcAddr)dlsym(lib, "vkGetInstanceProcAddr");
  if (!gipa) throw "no entry point";

  stage("instance");
  VkInstance inst = VK_NULL_HANDLE;
  { VK(vkCreateInstance);
    VkApplicationInfo a{VK_STRUCTURE_TYPE_APPLICATION_INFO}; a.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo ci{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO}; ci.pApplicationInfo = &a;
    OK(vkCreateInstance(&ci, nullptr, &inst)); }
  VK(vkEnumeratePhysicalDevices); VK(vkGetPhysicalDeviceProperties); VK(vkGetPhysicalDeviceFeatures2);
  VK(vkEnumerateDeviceExtensionProperties); VK(vkGetPhysicalDeviceMemoryProperties);
  VK(vkGetPhysicalDeviceFormatProperties); VK(vkCreateDevice);
  uint32_t n = 1; VkPhysicalDevice pd = VK_NULL_HANDLE;
  vkEnumeratePhysicalDevices(inst, &n, &pd); if (!pd) throw "no device";
  VkPhysicalDeviceProperties p; vkGetPhysicalDeviceProperties(pd, &p);
  vkEnumerateDeviceExtensionProperties(pd, nullptr, &n, nullptr);
  std::vector<VkExtensionProperties> ex(n); vkEnumerateDeviceExtensionProperties(pd, nullptr, &n, ex.data());
  auto has = [&](const char* e) { for (auto& x : ex) if (!strcmp(x.extensionName, e)) return true; return false; };
  VkPhysicalDeviceRobustness2FeaturesEXT r2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT};
  VkPhysicalDeviceFeatures2 f{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
  if (has("VK_EXT_robustness2")) f.pNext = &r2;
  vkGetPhysicalDeviceFeatures2(pd, &f);

  std::string miss;  // PARTIAL list of DXVK 2.6.2 requirements
  auto need = [&](bool ok, const char* s) { if (!ok) miss += std::string(miss.empty() ? "\"" : ",\"") + s + "\""; };
  need(p.apiVersion >= VK_API_VERSION_1_3, "vulkan1.3");
  need(f.features.textureCompressionBC, "textureCompressionBC");
  need(f.features.depthClamp, "depthClamp");
  need(r2.nullDescriptor, "nullDescriptor");
  need(has("VK_EXT_depth_clip_enable"), "VK_EXT_depth_clip_enable");
  need(has("VK_KHR_swapchain"), "VK_KHR_swapchain");
  auto fmt = [&](VkFormat x, VkFormatFeatureFlags w) { VkFormatProperties q; vkGetPhysicalDeviceFormatProperties(pd, x, &q); return (q.optimalTilingFeatures & w) == w; };
  const auto DS = VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT, S = VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;
  bool bc1 = fmt(VK_FORMAT_BC1_RGBA_UNORM_BLOCK, S | VK_FORMAT_FEATURE_BLIT_SRC_BIT);
  char h[768];
  snprintf(h, sizeof h, ",\"name\":\"%s\",\"vendorId\":\"0x%04X\",\"deviceId\":\"0x%04X\",\"apiVersion\":\"%u.%u.%u\",\"driverVersion\":\"%u\","
    "\"formats\":{\"d24s8\":%s,\"d32s8\":%s,\"d16\":%s,\"bc1\":%s,\"bc2\":%s,\"bc3\":%s,\"a8\":%s}",
    p.deviceName, p.vendorID, p.deviceID, VK_VERSION_MAJOR(p.apiVersion), VK_VERSION_MINOR(p.apiVersion), VK_VERSION_PATCH(p.apiVersion), p.driverVersion,
    B(fmt(VK_FORMAT_D24_UNORM_S8_UINT, DS)), B(fmt(VK_FORMAT_D32_SFLOAT_S8_UINT, DS)), B(fmt(VK_FORMAT_D16_UNORM, DS)), B(bc1),
    B(fmt(VK_FORMAT_BC2_UNORM_BLOCK, S)), B(fmt(VK_FORMAT_BC3_UNORM_BLOCK, S)), B(fmt((VkFormat)1000470001 /* A8_UNORM */, S)));
  j += h; j += ",\"missingDxvk262\":[" + miss + "]";

  stage("device");
  float prio = 1; VkDeviceQueueCreateInfo qc{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
  qc.queueCount = 1; qc.pQueuePriorities = &prio;  // Mali: family 0 is graphics
  VkPhysicalDeviceFeatures en{}; en.textureCompressionBC = f.features.textureCompressionBC;
  VkDeviceCreateInfo dc{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
  dc.queueCreateInfoCount = 1; dc.pQueueCreateInfos = &qc; dc.pEnabledFeatures = &en;
  VkDevice d; OK(vkCreateDevice(pd, &dc, nullptr, &d));
  VK(vkGetDeviceQueue); VK(vkCreateImage); VK(vkGetImageMemoryRequirements); VK(vkAllocateMemory); VK(vkBindImageMemory);
  VK(vkCreateImageView); VK(vkCreateBuffer); VK(vkGetBufferMemoryRequirements); VK(vkBindBufferMemory); VK(vkMapMemory);
  VK(vkCreateRenderPass); VK(vkCreateFramebuffer); VK(vkCreateShaderModule); VK(vkCreatePipelineLayout); VK(vkCreateGraphicsPipelines);
  VK(vkCreateCommandPool); VK(vkAllocateCommandBuffers); VK(vkBeginCommandBuffer); VK(vkCmdBeginRenderPass); VK(vkCmdBindPipeline);
  VK(vkCmdDraw); VK(vkCmdEndRenderPass); VK(vkCmdCopyImageToBuffer); VK(vkCmdCopyBufferToImage); VK(vkCmdBlitImage);
  VK(vkCmdPipelineBarrier); VK(vkEndCommandBuffer); VK(vkQueueSubmit); VK(vkQueueWaitIdle);
  VkPhysicalDeviceMemoryProperties mp; vkGetPhysicalDeviceMemoryProperties(pd, &mp);
  auto alloc = [&](VkMemoryRequirements r, VkMemoryPropertyFlags w) {
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++)
      if ((r.memoryTypeBits >> i & 1) && (mp.memoryTypes[i].propertyFlags & w) == w) {
        VkMemoryAllocateInfo a{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, nullptr, r.size, i};
        VkDeviceMemory m; OK(vkAllocateMemory(d, &a, nullptr, &m)); return m; }
    throw "no memory type";
  };
  auto image = [&](VkFormat x, uint32_t s, VkImageUsageFlags u) {
    VkImageCreateInfo c{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    c.imageType = VK_IMAGE_TYPE_2D; c.format = x; c.extent = {s, s, 1}; c.mipLevels = c.arrayLayers = 1;
    c.samples = VK_SAMPLE_COUNT_1_BIT; c.usage = u;
    VkImage i; OK(vkCreateImage(d, &c, nullptr, &i));
    VkMemoryRequirements r; vkGetImageMemoryRequirements(d, i, &r); OK(vkBindImageMemory(d, i, alloc(r, 0), 0));
    return i;
  };
  auto view = [&](VkImage i, VkFormat x, VkImageAspectFlags a) {
    VkImageViewCreateInfo c{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    c.image = i; c.viewType = VK_IMAGE_VIEW_TYPE_2D; c.format = x; c.subresourceRange = {a, 0, 1, 0, 1};
    VkImageView v; OK(vkCreateImageView(d, &c, nullptr, &v)); return v;
  };
  const auto RGBA = VK_FORMAT_R8G8B8A8_UNORM; const auto SRC = VK_IMAGE_USAGE_TRANSFER_SRC_BIT, DST = VK_IMAGE_USAGE_TRANSFER_DST_BIT;
  VkImage color = image(RGBA, 64, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | SRC);
  VkImage depth = image(VK_FORMAT_D16_UNORM, 64, VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT);
  VkBufferCreateInfo bc{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
  bc.size = 16464; bc.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
  VkBuffer buf; OK(vkCreateBuffer(d, &bc, nullptr, &buf));
  VkMemoryRequirements br; vkGetBufferMemoryRequirements(d, buf, &br);
  VkDeviceMemory bm = alloc(br, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
  OK(vkBindBufferMemory(d, buf, bm, 0));
  uint8_t* px; OK(vkMapMemory(d, bm, 0, VK_WHOLE_SIZE, 0, (void**)&px));
  const uint8_t red[8] = {0, 0xF8, 0, 0, 0, 0, 0, 0}; memcpy(px + 16384, red, 8);

  stage("pipeline");
  VkAttachmentDescription at[2]{};
  for (int i = 0; i < 2; i++) { at[i].format = i ? VK_FORMAT_D16_UNORM : RGBA; at[i].samples = VK_SAMPLE_COUNT_1_BIT;
    at[i].loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR; at[i].storeOp = i ? VK_ATTACHMENT_STORE_OP_DONT_CARE : VK_ATTACHMENT_STORE_OP_STORE;
    at[i].stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE; at[i].stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    at[i].finalLayout = i ? VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL : VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL; }
  VkAttachmentReference cr{0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL}, dr{1, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL};
  VkSubpassDescription sp{}; sp.colorAttachmentCount = 1; sp.pColorAttachments = &cr; sp.pDepthStencilAttachment = &dr;
  VkSubpassDependency dep{0, VK_SUBPASS_EXTERNAL, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
    VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT, 0};
  VkRenderPassCreateInfo rc{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO, nullptr, 0, 2, at, 1, &sp, 1, &dep};
  VkRenderPass rp; OK(vkCreateRenderPass(d, &rc, nullptr, &rp));
  VkImageView views[2] = {view(color, RGBA, VK_IMAGE_ASPECT_COLOR_BIT), view(depth, VK_FORMAT_D16_UNORM, VK_IMAGE_ASPECT_DEPTH_BIT)};
  VkFramebufferCreateInfo fc{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, nullptr, 0, rp, 2, views, 64, 64, 1};
  VkFramebuffer fb; OK(vkCreateFramebuffer(d, &fc, nullptr, &fb));
  static const uint32_t vs[] = {
#include "vert.inc"
  };
  static const uint32_t fs[] = {
#include "frag.inc"
  };
  VkPipelineShaderStageCreateInfo st[2]{};
  for (int i = 0; i < 2; i++) { VkShaderModuleCreateInfo m{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, nullptr, 0, i ? sizeof fs : sizeof vs, i ? fs : vs};
    st[i].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO; st[i].pName = "main";
    st[i].stage = i ? VK_SHADER_STAGE_FRAGMENT_BIT : VK_SHADER_STAGE_VERTEX_BIT; OK(vkCreateShaderModule(d, &m, nullptr, &st[i].module)); }
  VkPipelineVertexInputStateCreateInfo vi{VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
  VkPipelineInputAssemblyStateCreateInfo ia{VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO}; ia.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
  VkViewport vp{0, 0, 64, 64, 0, 1}; VkRect2D sc{{0, 0}, {64, 64}};
  VkPipelineViewportStateCreateInfo vps{VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO, nullptr, 0, 1, &vp, 1, &sc};
  VkPipelineRasterizationStateCreateInfo rs{VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO}; rs.lineWidth = 1;
  VkPipelineMultisampleStateCreateInfo ms{VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO}; ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
  VkPipelineDepthStencilStateCreateInfo dz{VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO};
  dz.depthTestEnable = dz.depthWriteEnable = VK_TRUE; dz.depthCompareOp = VK_COMPARE_OP_LESS;
  VkPipelineColorBlendAttachmentState ba{}; ba.colorWriteMask = 0xF;
  VkPipelineColorBlendStateCreateInfo cb{VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO}; cb.attachmentCount = 1; cb.pAttachments = &ba;
  VkPipelineLayoutCreateInfo lc{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
  VkPipelineLayout pl; OK(vkCreatePipelineLayout(d, &lc, nullptr, &pl));
  VkGraphicsPipelineCreateInfo gp{VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
  gp.stageCount = 2; gp.pStages = st; gp.pVertexInputState = &vi; gp.pInputAssemblyState = &ia; gp.pViewportState = &vps;
  gp.pRasterizationState = &rs; gp.pMultisampleState = &ms; gp.pDepthStencilState = &dz; gp.pColorBlendState = &cb; gp.layout = pl; gp.renderPass = rp;
  VkPipeline pipe; OK(vkCreateGraphicsPipelines(d, VK_NULL_HANDLE, 1, &gp, nullptr, &pipe));

  stage("record");
  VkCommandPoolCreateInfo pc{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
  VkCommandPool pool; OK(vkCreateCommandPool(d, &pc, nullptr, &pool));
  VkCommandBufferAllocateInfo ca{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, nullptr, pool, VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1};
  VkCommandBuffer c; OK(vkAllocateCommandBuffers(d, &ca, &c));
  VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO}; OK(vkBeginCommandBuffer(c, &bi));
  VkClearValue cv[2]{}; cv[0].color.float32[3] = 1; cv[1].depthStencil.depth = 1;
  VkRenderPassBeginInfo rb{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, nullptr, rp, fb, sc, 2, cv};
  vkCmdBeginRenderPass(c, &rb, VK_SUBPASS_CONTENTS_INLINE);
  vkCmdBindPipeline(c, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe); vkCmdDraw(c, 3, 2, 0, 0); vkCmdEndRenderPass(c);
  VkBufferImageCopy cp{}; cp.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1}; cp.imageExtent = {64, 64, 1};
  vkCmdCopyImageToBuffer(c, color, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buf, 1, &cp);
  if (bc1) {  // tests BC decode through a blit, not a shader sample
    VkImage in = image(VK_FORMAT_BC1_RGBA_UNORM_BLOCK, 4, SRC | DST), out = image(RGBA, 4, SRC | DST);
    auto bar = [&](VkImage i, VkImageLayout a, VkImageLayout b) {
      VkImageMemoryBarrier m{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, nullptr, VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
        a, b, VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, i, {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
      vkCmdPipelineBarrier(c, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, nullptr, 0, nullptr, 1, &m); };
    const auto TD = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, TS = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    bar(in, VK_IMAGE_LAYOUT_UNDEFINED, TD); bar(out, VK_IMAGE_LAYOUT_UNDEFINED, TD);
    cp.bufferOffset = 16384; cp.imageExtent = {4, 4, 1}; vkCmdCopyBufferToImage(c, buf, in, TD, 1, &cp);
    bar(in, TD, TS);
    VkImageBlit bl{}; bl.srcSubresource = bl.dstSubresource = cp.imageSubresource; bl.srcOffsets[1] = bl.dstOffsets[1] = {4, 4, 1};
    vkCmdBlitImage(c, in, TS, out, TD, 1, &bl, VK_FILTER_NEAREST);
    bar(out, TD, TS); cp.bufferOffset = 16400; vkCmdCopyImageToBuffer(c, out, TS, buf, 1, &cp);
  }
  VkMemoryBarrier hb{VK_STRUCTURE_TYPE_MEMORY_BARRIER, nullptr, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT};
  vkCmdPipelineBarrier(c, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, 1, &hb, 0, nullptr, 0, nullptr);
  OK(vkEndCommandBuffer(c));

  stage("submit");
  VkQueue q; vkGetDeviceQueue(d, 0, 0, &q);
  VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO}; si.commandBufferCount = 1; si.pCommandBuffers = &c;
  OK(vkQueueSubmit(q, 1, &si, VK_NULL_HANDLE)); OK(vkQueueWaitIdle(q));
  int lit = 0; for (int i = 0; i < 4096; i++) lit += px[i * 4] || px[i * 4 + 1] || px[i * 4 + 2];
  const uint8_t* mid = px + (32 * 64 + 32) * 4;
  snprintf(h, sizeof h, ",\"tests\":{\"triangle\":%s,\"bcQuad\":%s,\"depth\":%s,\"readback\":true},\"nonBlackRatio\":%.3f",
    B(lit > 0), B(bc1 && px[16400] > 240 && px[16401] < 15), B(mid[1] > 240 && mid[0] < 15), lit / 4096.0);
  j += h; stage("done");
}

static std::string str(JNIEnv* e, jstring s) {
  if (!s) return "";
  const char* c = e->GetStringUTFChars(s, nullptr); std::string r = c; e->ReleaseStringUTFChars(s, c); return r;
}
extern "C" JNIEXPORT jstring JNICALL Java_com_dmc3recomp_probe_NativeProbe_runProbe(
    JNIEnv* env, jclass, jstring id, jstring path, jobject, jstring dir) {
  work = str(env, dir); std::string p = str(env, path), j = "{\"id\":\"" + str(env, id) + "\"", err; bool loaded = true;
  auto t = std::chrono::steady_clock::now();
  try { probe(path ? p.c_str() : nullptr, j); }
  catch (const char* e) { err = e; loaded = j.find("\"name\"") != std::string::npos; }
  for (char& c : err) if (c == '"' || c == '\\' || c < 32) c = '\'';
  long ms = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t).count();
  j += ",\"loaded\":" + std::string(B(loaded)) + ",\"error\":" + (err.empty() ? "null" : "\"" + err + "\"") + ",\"durationMs\":" + std::to_string(ms) + "}";
  __android_log_print(ANDROID_LOG_INFO, "DMC3RuntimeProbe", "%s", j.c_str());
  return env->NewStringUTF(j.c_str());
}
extern "C" JNIEXPORT jlong JNICALL Java_com_dmc3recomp_probe_NativeProbe_getRuntimePageSize(JNIEnv*, jclass) {
  return sysconf(_SC_PAGESIZE);
}
