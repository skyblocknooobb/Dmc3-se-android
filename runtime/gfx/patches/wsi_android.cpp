#if defined(DXVK_WSI_ANDROID)

#include "../wsi_platform.h"
#include "../wsi_monitor.h"
#include "../wsi_window.h"
#include "../../util/log/log.h"

#include <android/native_window.h>
#include <cstdlib>
#include <cstring>
#include <vector>

namespace dxvk::wsi {

  class AndroidWsiDriver : public WsiDriver {
  public:
    AndroidWsiDriver() = default;
    ~AndroidWsiDriver() override = default;

    std::vector<const char*> getInstanceExtensions() override {
      return {
        VK_KHR_SURFACE_EXTENSION_NAME,
        VK_KHR_ANDROID_SURFACE_EXTENSION_NAME,
      };
    }

    HMONITOR getDefaultMonitor() override {
      return reinterpret_cast<HMONITOR>(uintptr_t(1));
    }

    HMONITOR enumMonitors(uint32_t index) override {
      return index == 0 ? getDefaultMonitor() : nullptr;
    }

    HMONITOR enumMonitors(const LUID* adapterLUID[], uint32_t numLUIDs, uint32_t index) override {
      return index == 0 ? getDefaultMonitor() : nullptr;
    }

    bool getDisplayName(HMONITOR hMonitor, WCHAR (&Name)[32]) override {
      if (hMonitor != getDefaultMonitor())
        return false;
      const char* label = "Android Display";
      size_t i = 0;
      for (; label[i] && i < 31; ++i)
        Name[i] = static_cast<WCHAR>(label[i]);
      Name[i] = 0;
      return true;
    }

    bool getDesktopCoordinates(HMONITOR hMonitor, RECT* pRect) override {
      if (hMonitor != getDefaultMonitor() || !pRect)
        return false;
      pRect->left   = 0;
      pRect->top    = 0;
      pRect->right  = static_cast<LONG>(m_lastWidth);
      pRect->bottom = static_cast<LONG>(m_lastHeight);
      return true;
    }

    bool getDisplayMode(HMONITOR hMonitor, uint32_t modeNumber, WsiMode* pMode) override {
      if (hMonitor != getDefaultMonitor() || modeNumber > 0 || !pMode)
        return false;
      return fillMode(pMode);
    }

    bool getCurrentDisplayMode(HMONITOR hMonitor, WsiMode* pMode) override {
      if (hMonitor != getDefaultMonitor() || !pMode)
        return false;
      return fillMode(pMode);
    }

    bool getDesktopDisplayMode(HMONITOR hMonitor, WsiMode* pMode) override {
      if (hMonitor != getDefaultMonitor() || !pMode)
        return false;
      return fillMode(pMode);
    }

    WsiEdidData getMonitorEdid(HMONITOR hMonitor) override {
      return {};
    }

    void getWindowSize(HWND hWindow, uint32_t* pWidth, uint32_t* pHeight) override {
      uint32_t w = m_lastWidth;
      uint32_t h = m_lastHeight;
      if (hWindow) {
        auto* win = reinterpret_cast<ANativeWindow*>(hWindow);
        int32_t nw = ANativeWindow_getWidth(win);
        int32_t nh = ANativeWindow_getHeight(win);
        if (nw > 0 && nh > 0) {
          w = static_cast<uint32_t>(nw);
          h = static_cast<uint32_t>(nh);
          m_lastWidth  = w;
          m_lastHeight = h;
        }
      }
      if (pWidth)  *pWidth  = w;
      if (pHeight) *pHeight = h;
    }

    void resizeWindow(HWND hWindow, DxvkWindowState* pState, uint32_t width, uint32_t height) override {
      if (width > 0 && height > 0) {
        m_lastWidth  = width;
        m_lastHeight = height;
      }
    }

    bool setWindowMode(HMONITOR hMonitor, HWND hWindow, DxvkWindowState* pState, const WsiMode& mode) override {
      return true;
    }

    bool enterFullscreenMode(HMONITOR hMonitor, HWND hWindow, DxvkWindowState* pState, bool modeSwitch) override {
      return true;
    }

    bool leaveFullscreenMode(HWND hWindow, DxvkWindowState* pState, bool restoreCoordinates) override {
      return true;
    }

    bool restoreDisplayMode() override {
      return true;
    }

    HMONITOR getWindowMonitor(HWND hWindow) override {
      return getDefaultMonitor();
    }

    bool isWindow(HWND hWindow) override {
      return hWindow != nullptr;
    }

    bool isMinimized(HWND hWindow) override {
      return false;
    }

    bool isOccluded(HWND hWindow) override {
      return false;
    }

    void updateFullscreenWindow(HMONITOR hMonitor, HWND hWindow, bool forceTopmost) override {
    }

    VkResult createSurface(
            HWND                      hWindow,
            PFN_vkGetInstanceProcAddr pfnVkGetInstanceProcAddr,
            VkInstance                instance,
            VkSurfaceKHR*             pSurface) override {
      if (!hWindow || !pfnVkGetInstanceProcAddr || !pSurface)
        return VK_ERROR_INITIALIZATION_FAILED;

      auto fn = reinterpret_cast<PFN_vkCreateAndroidSurfaceKHR>(
        pfnVkGetInstanceProcAddr(instance, "vkCreateAndroidSurfaceKHR"));
      if (!fn) {
        Logger::err("Android WSI: vkCreateAndroidSurfaceKHR not found");
        return VK_ERROR_EXTENSION_NOT_PRESENT;
      }

      VkAndroidSurfaceCreateInfoKHR info = {};
      info.sType  = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR;
      info.window = reinterpret_cast<ANativeWindow*>(hWindow);
      return fn(instance, &info, nullptr, pSurface);
    }

  private:
    uint32_t m_lastWidth  = 854;
    uint32_t m_lastHeight = 480;

    bool fillMode(WsiMode* pMode) const {
      pMode->width       = m_lastWidth;
      pMode->height      = m_lastHeight;
      pMode->refreshRate = { 90, 1 };
      pMode->bitsPerPixel = 32;
      pMode->interlaced  = false;
      return true;
    }
  };

  static bool createAndroidWsiDriver(WsiDriver** driver) {
    *driver = new AndroidWsiDriver();
    return true;
  }

  WsiBootstrap AndroidWSI = { "Android", createAndroidWsiDriver };

}

#endif
