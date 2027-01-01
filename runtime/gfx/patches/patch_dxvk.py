import os
import shutil
import sys

dxvk_dir = sys.argv[1]
patch_dir = os.path.dirname(os.path.abspath(__file__))

# 1. Patch src/vulkan/vulkan_loader.cpp for DXVK_VULKAN_LIB + vk_icdGetInstanceProcAddr
vl_path = os.path.join(dxvk_dir, "src/vulkan/vulkan_loader.cpp")
vl = open(vl_path, "r").read()
if "DXVK_VULKAN_LIB" not in vl:
    anchor = "  static std::pair<HMODULE, PFN_vkGetInstanceProcAddr> loadVulkanLibrary() {"
    assert anchor in vl, "loadVulkanLibrary anchor not found"
    env_block = anchor + """
    if (const char* envLib = std::getenv("DXVK_VULKAN_LIB"); envLib && envLib[0]) {
      HMODULE library = LoadLibraryA(envLib);
      if (library) {
        auto proc = GetProcAddress(library, "vkGetInstanceProcAddr");
        if (!proc)
          proc = GetProcAddress(library, "vk_icdGetInstanceProcAddr");
        if (proc) {
          Logger::info(str::format("Vulkan: Found proc in DXVK_VULKAN_LIB=", envLib, " @ 0x", std::hex, reinterpret_cast<uintptr_t>(proc)));
          return std::make_pair(library, reinterpret_cast<PFN_vkGetInstanceProcAddr>(proc));
        }
        FreeLibrary(library);
      }
      Logger::warn(str::format("Vulkan: Failed to load DXVK_VULKAN_LIB=", envLib));
    }"""
    vl = "#include <cstdlib>\n" + vl.replace(anchor, env_block, 1)
    open(vl_path, "w").write(vl)
    print("patched vulkan_loader.cpp")

# 2. Copy wsi_android.cpp
dst_dir = os.path.join(dxvk_dir, "src/wsi/android")
os.makedirs(dst_dir, exist_ok=True)
shutil.copy2(os.path.join(patch_dir, "wsi_android.cpp"), os.path.join(dst_dir, "wsi_android.cpp"))
print("copied wsi_android.cpp")

# 3. Patch src/wsi/wsi_platform.h
wh_path = os.path.join(dxvk_dir, "src/wsi/wsi_platform.h")
wh = open(wh_path, "r").read()
if "DXVK_WSI_ANDROID" not in wh:
    wh = "#if defined(__ANDROID__) && !defined(DXVK_WSI_ANDROID)\n#define DXVK_WSI_ANDROID 1\n#endif\n" + wh
    target = "#if defined(DXVK_WSI_WIN32)\n  extern WsiBootstrap Win32WSI;\n#endif"
    assert target in wh, "Win32WSI decl not found"
    wh = wh.replace(target, target + "\n#if defined(DXVK_WSI_ANDROID)\n  extern WsiBootstrap AndroidWSI;\n#endif", 1)
    open(wh_path, "w").write(wh)
    print("patched wsi_platform.h")

# 4. Patch src/wsi/wsi_platform.cpp
wc_path = os.path.join(dxvk_dir, "src/wsi/wsi_platform.cpp")
wc = open(wc_path, "r").read()
if "AndroidWSI" not in wc:
    target1 = "#if defined(DXVK_WSI_WIN32)\n    &Win32WSI,\n#endif"
    assert target1 in wc, "Win32WSI array entry not found"
    wc = wc.replace(target1, target1 + "\n#if defined(DXVK_WSI_ANDROID)\n    &AndroidWSI,\n#endif", 1)
    target2 = '#if defined(DXVK_WSI_WIN32)\n        hint = "Win32";\n#else'
    assert target2 in wc, "hint fallback not found"
    wc = wc.replace(target2, '#if defined(DXVK_WSI_WIN32)\n        hint = "Win32";\n#elif defined(DXVK_WSI_ANDROID)\n        hint = "Android";\n#else', 1)
    open(wc_path, "w").write(wc)
    print("patched wsi_platform.cpp")

# 5. Patch src/wsi/meson.build
wm_path = os.path.join(dxvk_dir, "src/wsi/meson.build")
wm = open(wm_path, "r").read()
if "android/wsi_android.cpp" not in wm:
    target_src = "  'wsi_platform.cpp',"
    assert target_src in wm, "wsi_platform.cpp not found in meson.build"
    wm = wm.replace(target_src, target_src + "\n  'android/wsi_android.cpp',", 1)
    target_dep = "  wsi_deps += [\n    lib_sdl3.partial_dependency"
    assert target_dep in wm, "wsi_deps sdl3 not found in meson.build"
    wm = wm.replace(target_dep, "  lib_android = cpp.find_library('android')\n  wsi_deps += [ lib_android ]\n" + target_dep, 1)
    open(wm_path, "w").write(wm)
    print("patched src/wsi/meson.build")

# 6. Android: present only to RGBA8. PanVK's Android path shows BGRA with red and blue swapped.
pr_path = os.path.join(dxvk_dir, "src/dxvk/dxvk_presenter.cpp")
pr = open(pr_path, "r").read()
if "RGBA8 only" not in pr:
    anchor = '      Logger::err(str::format("Presenter: Failed to query surface formats: ", status));\n\n    return status;'
    assert pr.count(anchor) == 1, "surface format anchor not found"
    block = """      Logger::err(str::format("Presenter: Failed to query surface formats: ", status));

#ifdef __ANDROID__
    // RGBA8 only; DXVK converts the game's BGRA back buffer when it blits
    std::vector<VkSurfaceFormatKHR> rgba;
    for (const auto& f : formats) {
      if (f.format == VK_FORMAT_R8G8B8A8_UNORM || f.format == VK_FORMAT_R8G8B8A8_SRGB)
        rgba.push_back(f);
    }
    if (!rgba.empty())
      formats = rgba;
#endif

    return status;"""
    open(pr_path, "w").write(pr.replace(anchor, block, 1))
    print("patched dxvk_presenter.cpp")
