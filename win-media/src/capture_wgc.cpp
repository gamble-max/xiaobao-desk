#include "capture_wgc.h"

#include <unknwn.h>
#include <roapi.h>
#include <dxgi.h>
#include <wrl/client.h>

#include <winrt/base.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Graphics.h>
#include <winrt/Windows.Graphics.Capture.h>
#include <winrt/Windows.Graphics.DirectX.h>
#include <winrt/Windows.Graphics.DirectX.Direct3D11.h>

#include <windows.graphics.capture.interop.h>
#include <windows.graphics.directx.direct3d11.interop.h>

#include <algorithm>
#include <cstdio>

namespace wgc = winrt::Windows::Graphics::Capture;
namespace wgdx = winrt::Windows::Graphics::DirectX;
namespace wgd3d = winrt::Windows::Graphics::DirectX::Direct3D11;

namespace xb {

struct CaptureWgc::Impl {
    Microsoft::WRL::ComPtr<ID3D11Device> d3d_dev;
    Microsoft::WRL::ComPtr<ID3D11DeviceContext> d3d_ctx;
    Microsoft::WRL::ComPtr<ID3D11Texture2D> cached_bgra;

    wgd3d::IDirect3DDevice winrt_dev{nullptr};
    wgc::GraphicsCaptureItem item{nullptr};
    wgc::Direct3D11CaptureFramePool frame_pool{nullptr};
    wgc::GraphicsCaptureSession session{nullptr};
    winrt::event_token frame_arrived_token{};
    bool has_token = false;

    HANDLE frame_event = nullptr;
    uint32_t width = 0;
    uint32_t height = 0;
    bool has_frame = false;
    bool cursor_capture_enabled = true;

    bool create_cached_texture(uint32_t w, uint32_t h, std::string& err) {
        if (!d3d_dev || w == 0 || h == 0) {
            err = "Invalid dimensions or device for WGC cached texture";
            return false;
        }
        cached_bgra.Reset();
        D3D11_TEXTURE2D_DESC td{};
        td.Width = w;
        td.Height = h;
        td.MipLevels = 1;
        td.ArraySize = 1;
        td.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        td.SampleDesc.Count = 1;
        td.Usage = D3D11_USAGE_DEFAULT;
        td.BindFlags = D3D11_BIND_SHADER_RESOURCE | D3D11_BIND_RENDER_TARGET;

        HRESULT hr = d3d_dev->CreateTexture2D(&td, nullptr, &cached_bgra);
        if (FAILED(hr) || !cached_bgra) {
            char buf[128];
            snprintf(buf, sizeof(buf), "CreateTexture2D WGC cached_bgra failed: 0x%08X", static_cast<unsigned>(hr));
            err = buf;
            return false;
        }
        return true;
    }

    void cleanup() {
        if (frame_pool && has_token) {
            try {
                frame_pool.FrameArrived(frame_arrived_token);
            } catch (...) {}
            has_token = false;
        }
        if (session) {
            try {
                session.Close();
            } catch (...) {}
            session = nullptr;
        }
        if (frame_pool) {
            try {
                frame_pool.Close();
            } catch (...) {}
            frame_pool = nullptr;
        }
        item = nullptr;
        winrt_dev = nullptr;

        if (frame_event) {
            CloseHandle(frame_event);
            frame_event = nullptr;
        }
        cached_bgra.Reset();
        d3d_ctx.Reset();
        d3d_dev.Reset();
        width = 0;
        height = 0;
        has_frame = false;
    }
};

CaptureWgc::CaptureWgc() : impl_(std::make_unique<Impl>()) {}

CaptureWgc::~CaptureWgc() {
    Shutdown();
}

void CaptureWgc::Shutdown() {
    if (impl_) {
        impl_->cleanup();
    }
}

void CaptureWgc::SetCursorCaptureEnabled(bool enabled) {
    if (!impl_) return;
    impl_->cursor_capture_enabled = enabled;
    if (impl_->session) {
        try {
            impl_->session.IsCursorCaptureEnabled(enabled);
        } catch (...) {}
    }
}

bool CaptureWgc::Init(ID3D11Device* d3d_dev, HMONITOR hmon, uint32_t width, uint32_t height, std::string& err) {
    Shutdown();
    if (!d3d_dev || !hmon) {
        err = "CaptureWgc::Init invalid d3d_dev or hmon";
        return false;
    }

    HRESULT ro_hr = RoInitialize(RO_INIT_MULTITHREADED);
    if (FAILED(ro_hr) && ro_hr != RPC_E_CHANGED_MODE && ro_hr != S_FALSE) {
        char buf[128];
        snprintf(buf, sizeof(buf), "RoInitialize failed: 0x%08X", static_cast<unsigned>(ro_hr));
        err = buf;
        return false;
    }

    impl_->d3d_dev = d3d_dev;
    d3d_dev->GetImmediateContext(&impl_->d3d_ctx);
    if (!impl_->d3d_ctx) {
        err = "CaptureWgc::Init GetImmediateContext failed";
        Shutdown();
        return false;
    }

    impl_->frame_event = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    if (!impl_->frame_event) {
        err = "CreateEventW failed for WGC";
        Shutdown();
        return false;
    }

    try {
        if (!wgc::GraphicsCaptureSession::IsSupported()) {
            err = "Windows.Graphics.Capture is not supported on this OS";
            Shutdown();
            return false;
        }

        auto interop = winrt::get_activation_factory<wgc::GraphicsCaptureItem, IGraphicsCaptureItemInterop>();
        wgc::GraphicsCaptureItem item{nullptr};
        HRESULT hr = interop->CreateForMonitor(
            hmon,
            winrt::guid_of<wgc::GraphicsCaptureItem>(),
            winrt::put_abi(item));
        if (FAILED(hr) || !item) {
            char buf[128];
            snprintf(buf, sizeof(buf), "CreateForMonitor failed: 0x%08X", static_cast<unsigned>(hr));
            err = buf;
            Shutdown();
            return false;
        }
        impl_->item = item;

        Microsoft::WRL::ComPtr<IDXGIDevice> dxgi_dev;
        hr = d3d_dev->QueryInterface(IID_PPV_ARGS(&dxgi_dev));
        if (FAILED(hr) || !dxgi_dev) {
            err = "QueryInterface(IDXGIDevice) failed in WGC";
            Shutdown();
            return false;
        }

        winrt::com_ptr<::IInspectable> inspectable;
        hr = CreateDirect3D11DeviceFromDXGIDevice(dxgi_dev.Get(), inspectable.put());
        if (FAILED(hr) || !inspectable) {
            char buf[128];
            snprintf(buf, sizeof(buf), "CreateDirect3D11DeviceFromDXGIDevice failed: 0x%08X", static_cast<unsigned>(hr));
            err = buf;
            Shutdown();
            return false;
        }
        impl_->winrt_dev = inspectable.as<wgd3d::IDirect3DDevice>();

        auto item_sz = item.Size();
        uint32_t init_w = (item_sz.Width > 0) ? static_cast<uint32_t>(item_sz.Width) : width;
        uint32_t init_h = (item_sz.Height > 0) ? static_cast<uint32_t>(item_sz.Height) : height;
        if (init_w == 0 || init_h == 0) {
            err = "WGC item size is zero";
            Shutdown();
            return false;
        }

        if (!impl_->create_cached_texture(init_w, init_h, err)) {
            Shutdown();
            return false;
        }
        impl_->width = init_w;
        impl_->height = init_h;

        winrt::Windows::Graphics::SizeInt32 pool_sz{
            static_cast<int32_t>(init_w),
            static_cast<int32_t>(init_h)
        };
        impl_->frame_pool = wgc::Direct3D11CaptureFramePool::CreateFreeThreaded(
            impl_->winrt_dev,
            wgdx::DirectXPixelFormat::B8G8R8A8UIntNormalized,
            2,
            pool_sz);

        HANDLE ev = impl_->frame_event;
        impl_->frame_arrived_token = impl_->frame_pool.FrameArrived(
            [ev](wgc::Direct3D11CaptureFramePool const&, winrt::Windows::Foundation::IInspectable const&) {
                if (ev) {
                    SetEvent(ev);
                }
            });
        impl_->has_token = true;

        impl_->session = impl_->frame_pool.CreateCaptureSession(impl_->item);
        try {
            impl_->session.IsCursorCaptureEnabled(impl_->cursor_capture_enabled);
        } catch (...) {}
        try {
            impl_->session.IsBorderRequired(false);
        } catch (...) {}

        impl_->session.StartCapture();
        return true;
    } catch (winrt::hresult_error const& ex) {
        char buf[256];
        snprintf(buf, sizeof(buf), "WGC WinRT exception: 0x%08X", static_cast<unsigned>(ex.code().value));
        err = buf;
        Shutdown();
        return false;
    } catch (...) {
        err = "WGC initialization threw unknown exception";
        Shutdown();
        return false;
    }
}

int CaptureWgc::AcquireFrame(uint32_t timeout_ms,
                             ID3D11Texture2D** out_bgra,
                             uint32_t& io_w,
                             uint32_t& io_h,
                             bool& out_recreate) {
    out_recreate = false;
    if (out_bgra) *out_bgra = nullptr;
    if (!impl_ || !impl_->frame_pool || !impl_->d3d_ctx) {
        return -1;
    }

    try {
        wgc::Direct3D11CaptureFrame latest{nullptr};
        auto drain = [&]() {
            while (true) {
                auto f = impl_->frame_pool.TryGetNextFrame();
                if (!f) break;
                if (latest) {
                    latest.Close();
                }
                latest = f;
            }
        };

        drain();
        if (!latest && timeout_ms > 0 && impl_->frame_event) {
            WaitForSingleObject(impl_->frame_event, timeout_ms);
            drain();
        }

        if (!latest) {
            io_w = impl_->width;
            io_h = impl_->height;
            return 0;
        }

        auto sz = latest.ContentSize();
        if (sz.Width > 0 && sz.Height > 0 &&
            (static_cast<uint32_t>(sz.Width) != impl_->width ||
             static_cast<uint32_t>(sz.Height) != impl_->height)) {
            uint32_t nw = static_cast<uint32_t>(sz.Width);
            uint32_t nh = static_cast<uint32_t>(sz.Height);
            impl_->frame_pool.Recreate(
                impl_->winrt_dev,
                wgdx::DirectXPixelFormat::B8G8R8A8UIntNormalized,
                2,
                sz);
            std::string terr;
            if (impl_->create_cached_texture(nw, nh, terr)) {
                impl_->width = nw;
                impl_->height = nh;
                out_recreate = true;
            }
        }

        auto surface = latest.Surface();
        auto access = surface.as<::Windows::Graphics::DirectX::Direct3D11::IDirect3DDxgiInterfaceAccess>();
        Microsoft::WRL::ComPtr<ID3D11Texture2D> src_tex;
        HRESULT hr = access->GetInterface(IID_PPV_ARGS(&src_tex));
        if (SUCCEEDED(hr) && src_tex && impl_->cached_bgra) {
            D3D11_TEXTURE2D_DESC sdesc{};
            src_tex->GetDesc(&sdesc);
            D3D11_TEXTURE2D_DESC ddesc{};
            impl_->cached_bgra->GetDesc(&ddesc);
            if (sdesc.Width == ddesc.Width && sdesc.Height == ddesc.Height) {
                impl_->d3d_ctx->CopyResource(impl_->cached_bgra.Get(), src_tex.Get());
            } else {
                D3D11_BOX box{0, 0, 0,
                              (std::min)(sdesc.Width, ddesc.Width),
                              (std::min)(sdesc.Height, ddesc.Height),
                              1};
                impl_->d3d_ctx->CopySubresourceRegion(impl_->cached_bgra.Get(), 0, 0, 0, 0, src_tex.Get(), 0, &box);
            }
            impl_->has_frame = true;
        }
        latest.Close();

        io_w = impl_->width;
        io_h = impl_->height;
        if (impl_->has_frame && out_bgra) {
            *out_bgra = impl_->cached_bgra.Get();
        }
        return impl_->has_frame ? 1 : 0;
    } catch (...) {
        return -1;
    }
}

bool CaptureWgc::HasFrame() const {
    return impl_ && impl_->has_frame;
}

ID3D11Texture2D* CaptureWgc::LastBgraTexture() const {
    return impl_ ? impl_->cached_bgra.Get() : nullptr;
}

uint32_t CaptureWgc::Width() const {
    return impl_ ? impl_->width : 0;
}

uint32_t CaptureWgc::Height() const {
    return impl_ ? impl_->height : 0;
}

} // namespace xb
