// The apps installed on this computer, as the Start menu's All apps lists
// them (the user asked, 2026-11-14: the Windows Home Screen to "mimic the
// start menu"). Windows' Applications folder (shell:AppsFolder) is that
// list: desktop programs and Store apps alike. Each icon is drawn once into
// a PNG in the folder Dart names; opening one is shell:AppsFolder\<id>, as
// the Start menu does.
//
// trulysuite/windows_apps
//   apps {iconDir}  -> [{label, id, icon}]   read on a thread of its own
//   launch {id}     -> bool

#include "include/truly_windows_apps/truly_windows_apps_plugin_c_api.h"

#include <windows.h>
#include <shellapi.h>
#include <shlobj.h>
#include <shobjidl.h>
#include <wincodec.h>
#include <wrl/client.h>

#include <flutter/encodable_value.h>
#include <flutter/method_channel.h>
#include <flutter/plugin_registrar_windows.h>
#include <flutter/standard_method_codec.h>

#include <cstdint>
#include <cwchar>
#include <memory>
#include <optional>
#include <string>
#include <thread>

using Microsoft::WRL::ComPtr;
using flutter::EncodableList;
using flutter::EncodableMap;
using flutter::EncodableValue;

namespace {

using Result = flutter::MethodResult<EncodableValue>;

std::string Utf8(const std::wstring& w) {
  if (w.empty()) return std::string();
  const int n = WideCharToMultiByte(CP_UTF8, 0, w.data(), (int)w.size(),
                                    nullptr, 0, nullptr, nullptr);
  std::string out(n, '\0');
  WideCharToMultiByte(CP_UTF8, 0, w.data(), (int)w.size(), out.data(), n,
                      nullptr, nullptr);
  return out;
}

std::wstring Wide(const std::string& s) {
  if (s.empty()) return std::wstring();
  const int n =
      MultiByteToWideChar(CP_UTF8, 0, s.data(), (int)s.size(), nullptr, 0);
  std::wstring out(n, L'\0');
  MultiByteToWideChar(CP_UTF8, 0, s.data(), (int)s.size(), out.data(), n);
  return out;
}

// An app's icon file name: a hash of its id, so it stays the same.
std::wstring IconName(const std::wstring& id) {
  uint64_t h = 1469598103934665603ULL;
  for (wchar_t c : id) {
    h ^= (uint64_t)c;
    h *= 1099511628211ULL;
  }
  wchar_t buf[32];
  swprintf_s(buf, L"%016llx.png", (unsigned long long)h);
  return buf;
}

// [item]'s icon at 64 px written as a PNG at [path]; false when it could
// not be drawn.
bool SaveIcon(IWICImagingFactory* wic, IShellItem* item,
              const std::wstring& path) {
  ComPtr<IShellItemImageFactory> images;
  if (FAILED(item->QueryInterface(IID_PPV_ARGS(&images)))) return false;
  HBITMAP bmp = nullptr;
  if (FAILED(images->GetImage(SIZE{64, 64},
                              SIIGBF_ICONONLY | SIIGBF_RESIZETOFIT, &bmp)) ||
      bmp == nullptr) {
    return false;
  }
  bool ok = false;
  const std::wstring part = path + L".part";
  ComPtr<IWICBitmap> bitmap;
  ComPtr<IWICStream> stream;
  ComPtr<IWICBitmapEncoder> encoder;
  ComPtr<IWICBitmapFrameEncode> frame;
  UINT w = 0, h = 0;
  WICPixelFormatGUID format = GUID_WICPixelFormat32bppBGRA;
  if (SUCCEEDED(wic->CreateBitmapFromHBITMAP(
          bmp, nullptr, WICBitmapUsePremultipliedAlpha, &bitmap)) &&
      SUCCEEDED(bitmap->GetSize(&w, &h)) &&
      SUCCEEDED(wic->CreateStream(&stream)) &&
      SUCCEEDED(stream->InitializeFromFilename(part.c_str(), GENERIC_WRITE)) &&
      SUCCEEDED(wic->CreateEncoder(GUID_ContainerFormatPng, nullptr,
                                   &encoder)) &&
      SUCCEEDED(encoder->Initialize(stream.Get(), WICBitmapEncoderNoCache)) &&
      SUCCEEDED(encoder->CreateNewFrame(&frame, nullptr)) &&
      SUCCEEDED(frame->Initialize(nullptr)) &&
      SUCCEEDED(frame->SetSize(w, h)) &&
      SUCCEEDED(frame->SetPixelFormat(&format)) &&
      SUCCEEDED(frame->WriteSource(bitmap.Get(), nullptr)) &&
      SUCCEEDED(frame->Commit()) && SUCCEEDED(encoder->Commit())) {
    ok = true;
  }
  frame.Reset();
  encoder.Reset();
  stream.Reset();
  DeleteObject(bmp);
  if (ok) {
    ok = MoveFileExW(part.c_str(), path.c_str(), MOVEFILE_REPLACE_EXISTING) !=
         FALSE;
  }
  if (!ok) DeleteFileW(part.c_str());
  return ok;
}

bool StartsWithNoCase(const std::wstring& s, const wchar_t* prefix) {
  const size_t n = wcslen(prefix);
  return s.size() >= n && _wcsnicmp(s.c_str(), prefix, n) == 0;
}

// Every app in shell:AppsFolder, run on its own thread.
EncodableValue ReadApps(const std::wstring& icon_dir) {
  EncodableList out;
  const HRESULT init = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
  {
    SHCreateDirectoryExW(nullptr, icon_dir.c_str(), nullptr);
    ComPtr<IWICImagingFactory> wic;
    CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER,
                     IID_PPV_ARGS(&wic));
    ComPtr<IShellItem> folder;
    ComPtr<IEnumShellItems> items;
    if (SUCCEEDED(SHGetKnownFolderItem(FOLDERID_AppsFolder, KF_FLAG_DEFAULT,
                                       nullptr, IID_PPV_ARGS(&folder))) &&
        SUCCEEDED(folder->BindToHandler(nullptr, BHID_EnumItems,
                                        IID_PPV_ARGS(&items)))) {
      ComPtr<IShellItem> item;
      while (items->Next(1, &item, nullptr) == S_OK) {
        PWSTR name = nullptr;
        PWSTR id = nullptr;
        if (SUCCEEDED(item->GetDisplayName(SIGDN_NORMALDISPLAY, &name)) &&
            // Its name inside the Applications folder: a Store app's
            // AppUserModelID, a desktop app's program or shortcut.
            SUCCEEDED(
                item->GetDisplayName(SIGDN_PARENTRELATIVEPARSING, &id)) &&
            name != nullptr && id != nullptr && name[0] != L'\0') {
          const std::wstring label(name);
          const std::wstring app(id);
          // All apps keeps uninstallers in folders, out of the A-Z list.
          if (!StartsWithNoCase(label, L"Uninstall")) {
            EncodableMap row{
                {EncodableValue("label"), EncodableValue(Utf8(label))},
                {EncodableValue("id"), EncodableValue(Utf8(app))},
            };
            const std::wstring path = icon_dir + L"\\" + IconName(app);
            const bool have =
                GetFileAttributesW(path.c_str()) != INVALID_FILE_ATTRIBUTES;
            if (have || (wic && SaveIcon(wic.Get(), item.Get(), path))) {
              row[EncodableValue("icon")] = EncodableValue(Utf8(path));
            }
            out.push_back(EncodableValue(row));
          }
        }
        if (name != nullptr) CoTaskMemFree(name);
        if (id != nullptr) CoTaskMemFree(id);
        item.Reset();
      }
    }
  }
  if (SUCCEEDED(init)) CoUninitialize();
  return EncodableValue(out);
}

// A list read on its thread, handed back to the window's thread.
struct Done {
  std::unique_ptr<Result> result;
  EncodableValue value;
};

class TrulyWindowsAppsPlugin : public flutter::Plugin {
 public:
  explicit TrulyWindowsAppsPlugin(flutter::PluginRegistrarWindows* registrar)
      : registrar_(registrar),
        done_message_(RegisterWindowMessageW(L"TrulyWindowsAppsDone")) {
    proc_id_ = registrar_->RegisterTopLevelWindowProcDelegate(
        [this](HWND, UINT message, WPARAM, LPARAM lparam)
            -> std::optional<LRESULT> {
          if (message != done_message_) return std::nullopt;
          std::unique_ptr<Done> done(reinterpret_cast<Done*>(lparam));
          done->result->Success(done->value);
          return 0;
        });
  }

  ~TrulyWindowsAppsPlugin() override {
    registrar_->UnregisterTopLevelWindowProcDelegate(proc_id_);
  }

  void Handle(const flutter::MethodCall<EncodableValue>& call,
              std::unique_ptr<Result> result) {
    const auto* args = std::get_if<EncodableMap>(call.arguments());
    auto text = [args](const char* key) -> std::string {
      if (args == nullptr) return std::string();
      auto it = args->find(EncodableValue(key));
      if (it == args->end()) return std::string();
      const auto* s = std::get_if<std::string>(&it->second);
      return s == nullptr ? std::string() : *s;
    };
    if (call.method_name() == "apps") {
      const std::wstring dir = Wide(text("iconDir"));
      if (dir.empty()) {
        result->Error("no_dir", "iconDir is needed");
        return;
      }
      HWND window = GetAncestor(registrar_->GetView()->GetNativeWindow(),
                                GA_ROOT);
      const UINT message = done_message_;
      auto* done = new Done{std::move(result), EncodableValue()};
      std::thread([dir, window, message, done]() {
        done->value = ReadApps(dir);
        if (!PostMessageW(window, message, 0,
                          reinterpret_cast<LPARAM>(done))) {
          // The window has gone: nobody is waiting any more.
          delete done;
        }
      }).detach();
    } else if (call.method_name() == "launch") {
      const std::wstring id = Wide(text("id"));
      if (id.empty()) {
        result->Success(EncodableValue(false));
        return;
      }
      const std::wstring target = L"shell:AppsFolder\\" + id;
      const auto r = reinterpret_cast<INT_PTR>(
          ShellExecuteW(nullptr, L"open", target.c_str(), nullptr, nullptr,
                        SW_SHOWNORMAL));
      result->Success(EncodableValue(r > 32));
    } else {
      result->NotImplemented();
    }
  }

 private:
  flutter::PluginRegistrarWindows* registrar_;
  UINT done_message_;
  int proc_id_ = 0;
};

}  // namespace

void TrulyWindowsAppsPluginCApiRegisterWithRegistrar(
    FlutterDesktopPluginRegistrarRef registrar_ref) {
  auto* registrar =
      flutter::PluginRegistrarManager::GetInstance()
          ->GetRegistrar<flutter::PluginRegistrarWindows>(registrar_ref);
  auto channel = std::make_unique<flutter::MethodChannel<EncodableValue>>(
      registrar->messenger(), "trulysuite/windows_apps",
      &flutter::StandardMethodCodec::GetInstance());
  auto plugin = std::make_unique<TrulyWindowsAppsPlugin>(registrar);
  channel->SetMethodCallHandler(
      [p = plugin.get()](const auto& call, auto result) {
        p->Handle(call, std::move(result));
      });
  // The channel lives as long as the plugin.
  static std::unique_ptr<flutter::MethodChannel<EncodableValue>> kept;
  kept = std::move(channel);
  registrar->AddPlugin(std::move(plugin));
}
