#include "capture_dxgi.h"
#include <d3dcompiler.h>
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>

using Microsoft::WRL::ComPtr;

namespace xb {

static std::string wide_to_utf8(const wchar_t* ws) {
    if (!ws) return "";
    int len = WideCharToMultiByte(CP_UTF8, 0, ws, -1, nullptr, 0, nullptr, nullptr);
    if (len <= 1) return "";
    std::string s(len - 1, '\0');
    WideCharToMultiByte(CP_UTF8, 0, ws, -1, &s[0], len, nullptr, nullptr);
    return s;
}

static bool luid_equal(const LUID& a, const LUID& b) {
    return a.LowPart == b.LowPart && a.HighPart == b.HighPart;
}

CaptureDxgi::~CaptureDxgi() {
    Shutdown();
}

void CaptureDxgi::Shutdown() {
    wgc_.Shutdown();
    vp_in_view_.Reset();
    vp_out_view_.Reset();
    vp_.Reset();
    vp_enum_.Reset();
    nv12_tex_.Reset();
    staging_nv12_.Reset();
    video_ctx_.Reset();
    video_dev_.Reset();
    scale_src_srv_.Reset();
    scale_src_tex_ = nullptr;
    scaled_rtv_.Reset();
    scaled_bgra_.Reset();
    scale_rast_.Reset();
    scale_cb_.Reset();
    scale_ps_.Reset();
    scale_vs_.Reset();
    scaled_w_ = scaled_h_ = 0;
    cursor_rast_.Reset();
    cursor_blend_.Reset();
    cursor_sampler_.Reset();
    cursor_ps_.Reset();
    cursor_vs_.Reset();
    cursor_srv_.Reset();
    cursor_tex_.Reset();
    composited_rtv_.Reset();
    composited_bgra_.Reset();
    cached_hcursor_ = nullptr;
    cursor_tex_valid_ = false;
    vp_in_tex_ = nullptr;
    cached_bgra_.Reset();
    dupl_.Reset();
    context_.Reset();
    device_.Reset();
    has_frame_ = false;
    use_wgc_ = false;
    desktop_w_ = 0;
    desktop_h_ = 0;
    vp_src_w_ = vp_src_h_ = vp_dst_w_ = vp_dst_h_ = 0;
    device_luid_ = LUID{};
    adapter_changed_ = false;
}

std::vector<CaptureDxgi::OutputEntry> CaptureDxgi::enumerate_outputs() const {
    std::vector<OutputEntry> list;
    ComPtr<IDXGIFactory1> factory;
    if (FAILED(CreateDXGIFactory1(IID_PPV_ARGS(&factory))) || !factory) {
        return list;
    }
    ComPtr<IDXGIAdapter1> adapter;
    for (UINT a = 0; factory->EnumAdapters1(a, &adapter) != DXGI_ERROR_NOT_FOUND; ++a) {
        DXGI_ADAPTER_DESC1 adesc{};
        if (FAILED(adapter->GetDesc1(&adesc))) {
            adapter.Reset();
            continue;
        }
        std::string aname = wide_to_utf8(adesc.Description);
        ComPtr<IDXGIOutput> out;
        for (UINT o = 0; adapter->EnumOutputs(o, &out) != DXGI_ERROR_NOT_FOUND; ++o) {
            DXGI_OUTPUT_DESC odesc{};
            if (SUCCEEDED(out->GetDesc(&odesc)) && odesc.AttachedToDesktop) {
                OutputEntry e;
                e.adapter_idx = a;
                e.output_idx = o;
                e.adapter_luid = adesc.AdapterLuid;
                e.hmonitor = odesc.Monitor;
                e.device_name = odesc.DeviceName;
                e.rect = odesc.DesktopCoordinates;
                e.adapter_name = aname;
                list.push_back(std::move(e));
            }
            out.Reset();
        }
        adapter.Reset();
    }
    return list;
}

bool CaptureDxgi::create_high_perf_device(std::string& err, const LUID* preferred_luid) {
    ComPtr<IDXGIFactory1> factory;
    HRESULT hr = CreateDXGIFactory1(IID_PPV_ARGS(&factory));
    if (FAILED(hr) || !factory) {
        err = "CreateDXGIFactory1 failed";
        return false;
    }

    ComPtr<IDXGIAdapter1> chosen_adapter;
    if (preferred_luid && (preferred_luid->LowPart != 0 || preferred_luid->HighPart != 0)) {
        ComPtr<IDXGIAdapter1> probe;
        for (UINT a = 0; factory->EnumAdapters1(a, &probe) != DXGI_ERROR_NOT_FOUND; ++a) {
            DXGI_ADAPTER_DESC1 pdesc{};
            if (SUCCEEDED(probe->GetDesc1(&pdesc)) &&
                !(pdesc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) &&
                luid_equal(pdesc.AdapterLuid, *preferred_luid)) {
                chosen_adapter = probe;
                break;
            }
            probe.Reset();
        }
    }

    ComPtr<IDXGIAdapter1> discrete_adapter;
    uint64_t best_score = 0;
    constexpr SIZE_T kMinDiscreteVram = 512ULL * 1024ULL * 1024ULL;

    if (!chosen_adapter) {
        // 1. Scan all physical adapters via IDXGIFactory1::EnumAdapters1
        ComPtr<IDXGIAdapter1> adapter;
        for (UINT a = 0; factory->EnumAdapters1(a, &adapter) != DXGI_ERROR_NOT_FOUND; ++a) {
            DXGI_ADAPTER_DESC1 adesc{};
            if (SUCCEEDED(adapter->GetDesc1(&adesc)) && !(adesc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE)) {
                if (adesc.DedicatedVideoMemory >= kMinDiscreteVram) {
                    uint64_t vendor_bonus = (adesc.VendorId == 0x10DE || adesc.VendorId == 0x1002)
                        ? (1ULL << 60) : 0ULL;
                    uint64_t score = vendor_bonus + static_cast<uint64_t>(adesc.DedicatedVideoMemory);
                    if (score > best_score) {
                        best_score = score;
                        discrete_adapter = adapter;
                    }
                }
            }
            adapter.Reset();
        }
    }

    if (chosen_adapter) {
        // Already matched preferred output adapter LUID for zero-copy Desktop Duplication
    } else if (discrete_adapter) {
        chosen_adapter = discrete_adapter;
    } else {
        // 2. Try IDXGIFactory6::EnumAdapterByGpuPreference(HIGH_PERFORMANCE)
        ComPtr<IDXGIFactory6> factory6;
        if (SUCCEEDED(factory.As(&factory6)) && factory6) {
            ComPtr<IDXGIAdapter1> hp;
            if (SUCCEEDED(factory6->EnumAdapterByGpuPreference(
                    0, DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE, IID_PPV_ARGS(&hp))) && hp) {
                DXGI_ADAPTER_DESC1 hdesc{};
                if (SUCCEEDED(hp->GetDesc1(&hdesc)) && !(hdesc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE)) {
                    chosen_adapter = hp;
                }
            }
        }
        // 3. Fallback to physical adapter 0
        if (!chosen_adapter) {
            ComPtr<IDXGIAdapter1> a0;
            for (UINT a = 0; factory->EnumAdapters1(a, &a0) != DXGI_ERROR_NOT_FOUND; ++a) {
                DXGI_ADAPTER_DESC1 d0{};
                if (SUCCEEDED(a0->GetDesc1(&d0)) && !(d0.Flags & DXGI_ADAPTER_FLAG_SOFTWARE)) {
                    chosen_adapter = a0;
                    break;
                }
                a0.Reset();
            }
        }
    }

    wgc_.Shutdown();
    vp_in_view_.Reset();
    vp_out_view_.Reset();
    vp_.Reset();
    vp_enum_.Reset();
    nv12_tex_.Reset();
    staging_nv12_.Reset();
    video_ctx_.Reset();
    video_dev_.Reset();
    scale_src_srv_.Reset();
    scale_src_tex_ = nullptr;
    scaled_rtv_.Reset();
    scaled_bgra_.Reset();
    scale_rast_.Reset();
    scale_cb_.Reset();
    scale_ps_.Reset();
    scale_vs_.Reset();
    scaled_w_ = scaled_h_ = 0;
    cursor_rast_.Reset();
    cursor_blend_.Reset();
    cursor_sampler_.Reset();
    cursor_ps_.Reset();
    cursor_vs_.Reset();
    cursor_srv_.Reset();
    cursor_tex_.Reset();
    composited_rtv_.Reset();
    composited_bgra_.Reset();
    cached_hcursor_ = nullptr;
    cursor_tex_valid_ = false;
    vp_in_tex_ = nullptr;
    cached_bgra_.Reset();
    dupl_.Reset();
    context_.Reset();
    device_.Reset();
    vp_src_w_ = vp_src_h_ = vp_dst_w_ = vp_dst_h_ = 0;

    UINT flags = D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT;
    D3D_FEATURE_LEVEL levels[] = {
        D3D_FEATURE_LEVEL_11_1,
        D3D_FEATURE_LEVEL_11_0,
        D3D_FEATURE_LEVEL_10_1
    };
    D3D_FEATURE_LEVEL chosen = D3D_FEATURE_LEVEL_11_0;

    hr = D3D11CreateDevice(
        chosen_adapter.Get(),
        chosen_adapter ? D3D_DRIVER_TYPE_UNKNOWN : D3D_DRIVER_TYPE_HARDWARE,
        nullptr,
        flags,
        levels,
        ARRAYSIZE(levels),
        D3D11_SDK_VERSION,
        &device_,
        &chosen,
        &context_
    );
    if (FAILED(hr)) {
        // Retry without VIDEO_SUPPORT if driver rejects it
        hr = D3D11CreateDevice(
            chosen_adapter.Get(),
            chosen_adapter ? D3D_DRIVER_TYPE_UNKNOWN : D3D_DRIVER_TYPE_HARDWARE,
            nullptr,
            D3D11_CREATE_DEVICE_BGRA_SUPPORT,
            levels,
            ARRAYSIZE(levels),
            D3D11_SDK_VERSION,
            &device_,
            &chosen,
            &context_
        );
    }
    if (FAILED(hr)) {
        char buf[128];
        snprintf(buf, sizeof(buf), "D3D11CreateDevice failed: 0x%08X", static_cast<unsigned>(hr));
        err = buf;
        return false;
    }

    ComPtr<ID3D10Multithread> mt;
    if (SUCCEEDED(device_.As(&mt)) && mt) {
        mt->SetMultithreadProtected(TRUE);
    }

    ComPtr<IDXGIDevice> dxgi_dev;
    ComPtr<IDXGIAdapter> dev_adapter;
    if (SUCCEEDED(device_.As(&dxgi_dev)) && SUCCEEDED(dxgi_dev->GetAdapter(&dev_adapter))) {
        DXGI_ADAPTER_DESC desc{};
        if (SUCCEEDED(dev_adapter->GetDesc(&desc))) {
            adapter_name_ = wide_to_utf8(desc.Description);
            device_luid_ = desc.AdapterLuid;
        }
    }

    device_.As(&video_dev_);
    context_.As(&video_ctx_);
    adapter_changed_ = true;
    return true;
}

bool CaptureDxgi::Init(std::string& err) {
    Shutdown();
    wgc_.SetCursorCaptureEnabled(burn_in_cursor_);
    auto list = enumerate_outputs();
    const LUID* pref = (!list.empty()) ? &list[0].adapter_luid : nullptr;
    if (!create_high_perf_device(err, pref)) {
        return false;
    }
    adapter_changed_ = false;
    return ReinitDuplication(err);
}

bool CaptureDxgi::ConsumeAdapterChanged() {
    bool v = adapter_changed_;
    adapter_changed_ = false;
    return v;
}

bool CaptureDxgi::ReinitDuplication(std::string& err) {
    wgc_.Shutdown();
    dupl_.Reset();
    scale_src_srv_.Reset();
    scale_src_tex_ = nullptr;
    cursor_rast_.Reset();
    cursor_blend_.Reset();
    cursor_sampler_.Reset();
    cursor_ps_.Reset();
    cursor_vs_.Reset();
    cursor_srv_.Reset();
    cursor_tex_.Reset();
    composited_rtv_.Reset();
    composited_bgra_.Reset();
    cached_hcursor_ = nullptr;
    cursor_tex_valid_ = false;
    vp_in_tex_ = nullptr;
    cached_bgra_.Reset();
    vp_in_view_.Reset();
    has_frame_ = false;
    use_wgc_ = false;

    auto list = enumerate_outputs();
    if (list.empty()) {
        err = "No attached DXGI display outputs found";
        return false;
    }
    if (output_idx_ >= list.size()) {
        output_idx_ = 0;
    }
    const OutputEntry& target = list[output_idx_];
    output_rect_ = target.rect;
    output_device_name_ = target.device_name;
    uint32_t target_w = (target.rect.right > target.rect.left)
        ? static_cast<uint32_t>(target.rect.right - target.rect.left) : 1920;
    uint32_t target_h = (target.rect.bottom > target.rect.top)
        ? static_cast<uint32_t>(target.rect.bottom - target.rect.top) : 1080;

    if (!device_ || !luid_equal(target.adapter_luid, device_luid_)) {
        const LUID* pref = (target.adapter_luid.LowPart != 0 || target.adapter_luid.HighPart != 0)
            ? &target.adapter_luid : nullptr;
        if (!create_high_perf_device(err, pref)) {
            return false;
        }
    }

    char force_wgc_buf[4]{};
    bool force_wgc = (GetEnvironmentVariableA("XB_FORCE_WGC", force_wgc_buf, sizeof(force_wgc_buf)) > 0 && force_wgc_buf[0] == '1');
    bool same_adapter = luid_equal(target.adapter_luid, device_luid_);
    bool dupl_ok = false;
    HRESULT dupl_hr = S_OK;

    if (same_adapter && !force_wgc) {
        ComPtr<IDXGIDevice> dxgi_dev;
        ComPtr<IDXGIAdapter> adapter;
        ComPtr<IDXGIOutput> output;
        HRESULT hr = device_.As(&dxgi_dev);
        if (SUCCEEDED(hr) && SUCCEEDED(dxgi_dev->GetAdapter(&adapter))) {
            hr = adapter->EnumOutputs(target.output_idx, &output);
            if (FAILED(hr)) {
                // Stale DXGI factory cached on existing D3D11 device before display topology changed
                if (create_high_perf_device(err) &&
                    SUCCEEDED(device_.As(&dxgi_dev)) &&
                    SUCCEEDED(dxgi_dev->GetAdapter(&adapter))) {
                    hr = adapter->EnumOutputs(target.output_idx, &output);
                }
            }
            if (SUCCEEDED(hr) && output) {
                DXGI_OUTPUT_DESC out_desc{};
                if (SUCCEEDED(output->GetDesc(&out_desc))) {
                    output_rect_ = out_desc.DesktopCoordinates;
                    output_device_name_ = out_desc.DeviceName;
                }
                ComPtr<IDXGIOutput1> output1;
                if (SUCCEEDED(output.As(&output1)) && output1) {
                    dupl_hr = output1->DuplicateOutput(device_.Get(), &dupl_);
                    if (dupl_hr == E_ACCESSDENIED) {
                        HDESK hdesk = OpenInputDesktop(0, FALSE, GENERIC_ALL);
                        if (hdesk) {
                            SetThreadDesktop(hdesk);
                            CloseDesktop(hdesk);
                            dupl_hr = output1->DuplicateOutput(device_.Get(), &dupl_);
                        }
                    }
                    if (SUCCEEDED(dupl_hr) && dupl_) {
                        dupl_ok = true;
                    }
                }
            }
        }
    }

    if (dupl_ok) {
        DXGI_OUTDUPL_DESC dupl_desc{};
        dupl_->GetDesc(&dupl_desc);
        desktop_w_ = dupl_desc.ModeDesc.Width;
        desktop_h_ = dupl_desc.ModeDesc.Height;
        if (output_rect_.right <= output_rect_.left || output_rect_.bottom <= output_rect_.top) {
            output_rect_ = RECT{0, 0, static_cast<LONG>(desktop_w_), static_cast<LONG>(desktop_h_)};
        }

        D3D11_TEXTURE2D_DESC td{};
        td.Width = desktop_w_;
        td.Height = desktop_h_;
        td.MipLevels = 1;
        td.ArraySize = 1;
        td.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        td.SampleDesc.Count = 1;
        td.Usage = D3D11_USAGE_DEFAULT;
        td.BindFlags = D3D11_BIND_SHADER_RESOURCE | D3D11_BIND_RENDER_TARGET;

        HRESULT hr = device_->CreateTexture2D(&td, nullptr, &cached_bgra_);
        if (FAILED(hr)) {
            err = "CreateTexture2D cached_bgra failed";
            return false;
        }
        (void)device_->CreateTexture2D(&td, nullptr, &composited_bgra_);
        if (composited_bgra_) {
            (void)device_->CreateRenderTargetView(composited_bgra_.Get(), nullptr, &composited_rtv_);
        }

        ID3D11Texture2D* init_tex = nullptr;
        bool init_lost = false;
        AcquireFrame(50, &init_tex, init_lost);
        if (!has_frame_ && !init_lost && desktop_w_ > 0 && desktop_h_ > 0) {
            HDC hdcScreen = GetDC(nullptr);
            if (hdcScreen) {
                HDC hdcMem = CreateCompatibleDC(hdcScreen);
                if (hdcMem) {
                    BITMAPINFO bmi{};
                    bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
                    bmi.bmiHeader.biWidth = static_cast<LONG>(desktop_w_);
                    bmi.bmiHeader.biHeight = -static_cast<LONG>(desktop_h_);
                    bmi.bmiHeader.biPlanes = 1;
                    bmi.bmiHeader.biBitCount = 32;
                    bmi.bmiHeader.biCompression = BI_RGB;
                    void* dib_bits = nullptr;
                    HBITMAP hBmp = CreateDIBSection(hdcMem, &bmi, DIB_RGB_COLORS, &dib_bits, nullptr, 0);
                    if (hBmp && dib_bits) {
                        HGDIOBJ old = SelectObject(hdcMem, hBmp);
                        if (BitBlt(hdcMem, 0, 0, static_cast<int>(desktop_w_), static_cast<int>(desktop_h_),
                                   hdcScreen, output_rect_.left, output_rect_.top, SRCCOPY)) {
                            context_->UpdateSubresource(cached_bgra_.Get(), 0, nullptr, dib_bits, desktop_w_ * 4, 0);
                            has_frame_ = true;
                        }
                        SelectObject(hdcMem, old);
                    }
                    if (hBmp) DeleteObject(hBmp);
                    DeleteDC(hdcMem);
                }
                ReleaseDC(nullptr, hdcScreen);
            }
        }
        use_wgc_ = false;
        return true;
    }

    if (!dupl_ok && dupl_hr == E_ACCESSDENIED) {
        err = "DXGI DuplicateOutput E_ACCESSDENIED (protected desktop)";
        return false;
    }

    // Hybrid Optimus or DuplicateOutput unsupported/failed -> fallback to Windows.Graphics.Capture on d3d_dev_
    dupl_.Reset();
    wgc_.SetCursorCaptureEnabled(burn_in_cursor_);
    if (!wgc_.Init(device_.Get(), target.hmonitor, target_w, target_h, err)) {
        return false;
    }
    wgc_.SetCursorCaptureEnabled(burn_in_cursor_);
    use_wgc_ = true;
    desktop_w_ = wgc_.Width();
    desktop_h_ = wgc_.Height();
    return true;
}

uint32_t CaptureDxgi::OutputCount() const {
    return static_cast<uint32_t>(enumerate_outputs().size());
}

bool CaptureDxgi::SetOutputIndex(uint32_t idx, std::string& err) {
    output_idx_ = idx;
    wgc_.SetCursorCaptureEnabled(burn_in_cursor_);
    return ReinitDuplication(err);
}

int CaptureDxgi::FindOutputIndexByDeviceName(const std::wstring& dev_name) const {
    if (dev_name.empty()) return -1;
    auto list = enumerate_outputs();
    for (size_t i = 0; i < list.size(); ++i) {
        if (list[i].device_name == dev_name) {
            return static_cast<int>(i);
        }
    }
    return -1;
}

int CaptureDxgi::AcquireFrame(int timeout_ms, ID3D11Texture2D** out_bgra_tex, bool& out_access_lost) {
    out_access_lost = false;
    if (out_bgra_tex) *out_bgra_tex = nullptr;

    if (use_wgc_) {
        uint32_t w = desktop_w_;
        uint32_t h = desktop_h_;
        bool recreated = false;
        int rc = wgc_.AcquireFrame(timeout_ms > 0 ? static_cast<uint32_t>(timeout_ms) : 0,
                                   out_bgra_tex, w, h, recreated);
        if (recreated) {
            desktop_w_ = w;
            desktop_h_ = h;
            vp_in_view_.Reset();
            vp_in_tex_ = nullptr;
            scale_src_srv_.Reset();
            scale_src_tex_ = nullptr;
        }
        if (rc < 0) {
            out_access_lost = true;
        }
        return rc;
    }

    if (!dupl_) {
        out_access_lost = true;
        return -1;
    }

    DXGI_OUTDUPL_FRAME_INFO info{};
    ComPtr<IDXGIResource> res;
    HRESULT hr = dupl_->AcquireNextFrame(static_cast<UINT>(timeout_ms), &info, &res);

    if (hr == DXGI_ERROR_WAIT_TIMEOUT) {
        return 0;
    }
    if (hr == DXGI_ERROR_ACCESS_LOST || hr == DXGI_ERROR_INVALID_CALL) {
        out_access_lost = true;
        return -1;
    }
    if (FAILED(hr)) {
        return -1;
    }

    const bool has_desktop_present = (info.LastPresentTime.QuadPart != 0);
    const bool has_mouse_update = (info.LastMouseUpdateTime.QuadPart != 0);
    if (has_desktop_present || !has_frame_) {
        ComPtr<ID3D11Texture2D> frame_tex;
        hr = res.As(&frame_tex);
        if (SUCCEEDED(hr) && frame_tex) {
            context_->CopyResource(cached_bgra_.Get(), frame_tex.Get());
            has_frame_ = true;
        }
    }
    dupl_->ReleaseFrame();

    if (!has_desktop_present && !has_mouse_update && has_frame_) {
        return 0;
    }
    if (has_frame_ && out_bgra_tex) {
        *out_bgra_tex = cached_bgra_.Get();
    }
    return has_frame_ ? 1 : 0;
}

bool CaptureDxgi::ensure_cursor_pipeline() {
    if (cursor_vs_ && cursor_ps_ && cursor_sampler_ && cursor_blend_ && cursor_rast_) {
        return true;
    }
    if (!device_) return false;

    static const char* kVsSrc =
        "struct VSOut { float4 pos : SV_Position; float2 uv : TEXCOORD0; };"
        "VSOut main(uint id : SV_VertexID) {"
        "  VSOut o;"
        "  float2 uv = float2((id & 1) ? 1.0 : 0.0, (id & 2) ? 1.0 : 0.0);"
        "  o.pos = float4(uv.x * 2.0 - 1.0, 1.0 - uv.y * 2.0, 0.0, 1.0);"
        "  o.uv = uv;"
        "  return o;"
        "}";
    static const char* kPsSrc =
        "Texture2D tex0 : register(t0);"
        "SamplerState samp0 : register(s0);"
        "float4 main(float4 pos : SV_Position, float2 uv : TEXCOORD0) : SV_Target {"
        "  return tex0.Sample(samp0, uv);"
        "}";

    ComPtr<ID3DBlob> vsBlob, psBlob;
    if (FAILED(D3DCompile(kVsSrc, strlen(kVsSrc), nullptr, nullptr, nullptr, "main", "vs_4_0", 0, 0, &vsBlob, nullptr))) {
        return false;
    }
    if (FAILED(D3DCompile(kPsSrc, strlen(kPsSrc), nullptr, nullptr, nullptr, "main", "ps_4_0", 0, 0, &psBlob, nullptr))) {
        return false;
    }
    if (FAILED(device_->CreateVertexShader(vsBlob->GetBufferPointer(), vsBlob->GetBufferSize(), nullptr, &cursor_vs_))) {
        return false;
    }
    if (FAILED(device_->CreatePixelShader(psBlob->GetBufferPointer(), psBlob->GetBufferSize(), nullptr, &cursor_ps_))) {
        return false;
    }

    D3D11_SAMPLER_DESC sd{};
    sd.Filter = D3D11_FILTER_MIN_MAG_MIP_POINT;
    sd.AddressU = D3D11_TEXTURE_ADDRESS_CLAMP;
    sd.AddressV = D3D11_TEXTURE_ADDRESS_CLAMP;
    sd.AddressW = D3D11_TEXTURE_ADDRESS_CLAMP;
    sd.MaxLOD = D3D11_FLOAT32_MAX;
    if (FAILED(device_->CreateSamplerState(&sd, &cursor_sampler_))) return false;

    D3D11_BLEND_DESC bd{};
    bd.RenderTarget[0].BlendEnable = TRUE;
    bd.RenderTarget[0].SrcBlend = D3D11_BLEND_SRC_ALPHA;
    bd.RenderTarget[0].DestBlend = D3D11_BLEND_INV_SRC_ALPHA;
    bd.RenderTarget[0].BlendOp = D3D11_BLEND_OP_ADD;
    bd.RenderTarget[0].SrcBlendAlpha = D3D11_BLEND_ONE;
    bd.RenderTarget[0].DestBlendAlpha = D3D11_BLEND_INV_SRC_ALPHA;
    bd.RenderTarget[0].BlendOpAlpha = D3D11_BLEND_OP_ADD;
    bd.RenderTarget[0].RenderTargetWriteMask = D3D11_COLOR_WRITE_ENABLE_ALL;
    if (FAILED(device_->CreateBlendState(&bd, &cursor_blend_))) return false;

    D3D11_RASTERIZER_DESC rd{};
    rd.FillMode = D3D11_FILL_SOLID;
    rd.CullMode = D3D11_CULL_NONE;
    rd.DepthClipEnable = TRUE;
    if (FAILED(device_->CreateRasterizerState(&rd, &cursor_rast_))) return false;

    return true;
}

bool CaptureDxgi::ExtractCursorBgra64(HCURSOR hcur, std::vector<uint8_t>& out_bgra, int& out_hot_x, int& out_hot_y) {
    if (!hcur) return false;

    int hotX = 0;
    int hotY = 0;
    ICONINFO ii{};
    if (GetIconInfo(hcur, &ii)) {
        hotX = static_cast<int>(ii.xHotspot);
        hotY = static_cast<int>(ii.yHotspot);
        if (ii.hbmMask) DeleteObject(ii.hbmMask);
        if (ii.hbmColor) DeleteObject(ii.hbmColor);
    }

    constexpr int kCurSize = 64;
    BITMAPINFO bmi{};
    bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    bmi.bmiHeader.biWidth = kCurSize;
    bmi.bmiHeader.biHeight = -kCurSize;
    bmi.bmiHeader.biPlanes = 1;
    bmi.bmiHeader.biBitCount = 32;
    bmi.bmiHeader.biCompression = BI_RGB;

    HDC hdcScreen = GetDC(nullptr);
    HDC hdcBlack = hdcScreen ? CreateCompatibleDC(hdcScreen) : nullptr;
    HDC hdcWhite = hdcScreen ? CreateCompatibleDC(hdcScreen) : nullptr;
    void* bitsBlack = nullptr;
    void* bitsWhite = nullptr;
    HBITMAP hbmBlack = hdcBlack ? CreateDIBSection(hdcBlack, &bmi, DIB_RGB_COLORS, &bitsBlack, nullptr, 0) : nullptr;
    HBITMAP hbmWhite = hdcWhite ? CreateDIBSection(hdcWhite, &bmi, DIB_RGB_COLORS, &bitsWhite, nullptr, 0) : nullptr;

    bool ok = false;
    if (hdcBlack && hdcWhite && hbmBlack && hbmWhite && bitsBlack && bitsWhite) {
        HGDIOBJ oldB = SelectObject(hdcBlack, hbmBlack);
        HGDIOBJ oldW = SelectObject(hdcWhite, hbmWhite);
        memset(bitsBlack, 0x00, kCurSize * kCurSize * 4);
        memset(bitsWhite, 0xFF, kCurSize * kCurSize * 4);
        DrawIconEx(hdcBlack, 0, 0, hcur, 0, 0, 0, nullptr, DI_NORMAL);
        DrawIconEx(hdcWhite, 0, 0, hcur, 0, 0, 0, nullptr, DI_NORMAL);
        SelectObject(hdcBlack, oldB);
        SelectObject(hdcWhite, oldW);

        const uint8_t* pb = static_cast<const uint8_t*>(bitsBlack);
        const uint8_t* pw = static_cast<const uint8_t*>(bitsWhite);
        out_bgra.assign(kCurSize * kCurSize * 4, 0);

        int visible_alpha_cnt = 0;
        for (int i = 0; i < kCurSize * kCurSize; ++i) {
            if (pb[i * 4 + 3] >= 16) {
                ++visible_alpha_cnt;
                if (visible_alpha_cnt >= 4) break;
            }
        }
        bool has_alpha = (visible_alpha_cnt >= 4);

        if (has_alpha) {
            memcpy(out_bgra.data(), pb, out_bgra.size());
        } else {
            for (int i = 0; i < kCurSize * kCurSize; ++i) {
                int idx = i * 4;
                uint8_t b0 = pb[idx + 0], g0 = pb[idx + 1], r0 = pb[idx + 2];
                uint8_t b1 = pw[idx + 0], g1 = pw[idx + 1], r1 = pw[idx + 2];
                if (b0 == 0 && g0 == 0 && r0 == 0 && b1 == 255 && g1 == 255 && r1 == 255) {
                    // Transparent background
                    out_bgra[idx + 0] = 0;
                    out_bgra[idx + 1] = 0;
                    out_bgra[idx + 2] = 0;
                    out_bgra[idx + 3] = 0;
                } else if (b0 == 255 && g0 == 255 && r0 == 255 && b1 == 0 && g1 == 0 && r1 == 0) {
                    // Inverted XOR pixel (e.g. I-beam): render visible dark-gray/black with white outline feel
                    out_bgra[idx + 0] = 32;
                    out_bgra[idx + 1] = 32;
                    out_bgra[idx + 2] = 32;
                    out_bgra[idx + 3] = 255;
                } else {
                    out_bgra[idx + 0] = b0;
                    out_bgra[idx + 1] = g0;
                    out_bgra[idx + 2] = r0;
                    out_bgra[idx + 3] = 255;
                }
            }
        }
        int out_visible_cnt = 0;
        for (int i = 0; i < kCurSize * kCurSize; ++i) {
            if (out_bgra[i * 4 + 3] >= 16) {
                ++out_visible_cnt;
                if (out_visible_cnt >= 4) break;
            }
        }
        if (out_visible_cnt >= 4) {
            out_hot_x = hotX;
            out_hot_y = hotY;
            ok = true;
        }
    }

    if (hbmBlack) DeleteObject(hbmBlack);
    if (hbmWhite) DeleteObject(hbmWhite);
    if (hdcBlack) DeleteDC(hdcBlack);
    if (hdcWhite) DeleteDC(hdcWhite);
    if (hdcScreen) ReleaseDC(nullptr, hdcScreen);
    return ok;
}

bool CaptureDxgi::update_cursor_texture(HCURSOR hcur) {
    if (!hcur || !device_ || !context_) return false;
    if (hcur == cached_hcursor_ && cursor_tex_valid_ && cursor_srv_) {
        return true;
    }

    std::vector<uint8_t> out;
    int hotX = 0;
    int hotY = 0;
    if (!ExtractCursorBgra64(hcur, out, hotX, hotY)) {
        return false;
    }

    constexpr int kCurSize = 64;
    if (!cursor_tex_) {
        D3D11_TEXTURE2D_DESC ctd{};
        ctd.Width = kCurSize;
        ctd.Height = kCurSize;
        ctd.MipLevels = 1;
        ctd.ArraySize = 1;
        ctd.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        ctd.SampleDesc.Count = 1;
        ctd.Usage = D3D11_USAGE_DEFAULT;
        ctd.BindFlags = D3D11_BIND_SHADER_RESOURCE;
        (void)device_->CreateTexture2D(&ctd, nullptr, &cursor_tex_);
    }
    if (cursor_tex_) {
        context_->UpdateSubresource(cursor_tex_.Get(), 0, nullptr, out.data(), kCurSize * 4, 0);
        if (!cursor_srv_) {
            (void)device_->CreateShaderResourceView(cursor_tex_.Get(), nullptr, &cursor_srv_);
        }
        if (cursor_srv_) {
            cached_hcursor_ = hcur;
            cursor_hot_x_ = hotX;
            cursor_hot_y_ = hotY;
            cursor_tex_valid_ = true;
            return true;
        }
    }
    return false;
}

void CaptureDxgi::SetHostCursorBurnIn(bool enabled) {
    burn_in_cursor_ = enabled;
    wgc_.SetCursorCaptureEnabled(enabled);
}

ID3D11Texture2D* CaptureDxgi::CompositeCursorGpu(ID3D11Texture2D* src_bgra) {
    if (!burn_in_cursor_ || use_wgc_ || !src_bgra || !composited_bgra_ || !composited_rtv_ || !ensure_cursor_pipeline()) {
        return src_bgra;
    }
    CURSORINFO ci{};
    ci.cbSize = sizeof(ci);
    if (!GetCursorInfo(&ci) || !(ci.flags & CURSOR_SHOWING) || !ci.hCursor || !update_cursor_texture(ci.hCursor)) {
        return src_bgra;
    }

    float fx = static_cast<float>(ci.ptScreenPos.x - output_rect_.left - cursor_hot_x_);
    float fy = static_cast<float>(ci.ptScreenPos.y - output_rect_.top - cursor_hot_y_);
    if (fx <= -64.0f || fy <= -64.0f || fx >= static_cast<float>(desktop_w_) || fy >= static_cast<float>(desktop_h_)) {
        return src_bgra;
    }

    context_->CopyResource(composited_bgra_.Get(), src_bgra);

    ID3D11RenderTargetView* rtv = composited_rtv_.Get();
    context_->OMSetRenderTargets(1, &rtv, nullptr);
    D3D11_VIEWPORT vp{ fx, fy, 64.0f, 64.0f, 0.0f, 1.0f };
    context_->RSSetViewports(1, &vp);
    context_->RSSetState(cursor_rast_.Get());
    context_->IASetInputLayout(nullptr);
    context_->IASetPrimitiveTopology(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP);
    context_->VSSetShader(cursor_vs_.Get(), nullptr, 0);
    context_->PSSetShader(cursor_ps_.Get(), nullptr, 0);
    ID3D11ShaderResourceView* srv = cursor_srv_.Get();
    context_->PSSetShaderResources(0, 1, &srv);
    ID3D11SamplerState* samp = cursor_sampler_.Get();
    context_->PSSetSamplers(0, 1, &samp);
    const float blendFactor[4] = { 0, 0, 0, 0 };
    context_->OMSetBlendState(cursor_blend_.Get(), blendFactor, 0xFFFFFFFF);
    context_->Draw(4, 0);

    ID3D11ShaderResourceView* nullSrv = nullptr;
    context_->PSSetShaderResources(0, 1, &nullSrv);
    context_->OMSetRenderTargets(0, nullptr, nullptr);
    context_->OMSetBlendState(nullptr, blendFactor, 0xFFFFFFFF);
    return composited_bgra_.Get();
}

bool CaptureDxgi::ensure_scale_pipeline() {
    if (scale_vs_ && scale_ps_ && scale_cb_ && scale_rast_) {
        return true;
    }
    if (!device_) return false;

    static const char* kScaleVsSrc =
        "struct VSOut { float4 pos : SV_Position; float2 uv : TEXCOORD0; };"
        "VSOut main(uint id : SV_VertexID) {"
        "  VSOut o;"
        "  float2 uv = float2((id & 1) ? 1.0 : 0.0, (id & 2) ? 1.0 : 0.0);"
        "  o.pos = float4(uv.x * 2.0 - 1.0, 1.0 - uv.y * 2.0, 0.0, 1.0);"
        "  o.uv = uv;"
        "  return o;"
        "}";

    static const char* kScalePsSrc =
        "cbuffer ScaleParams : register(b0) { float2 srcSize; float2 dstSize; };"
        "Texture2D tex0 : register(t0);"
        "float lanczos2(float x) {"
        "  float ax = abs(x);"
        "  if (ax < 1e-5) return 1.0;"
        "  if (ax >= 2.0) return 0.0;"
        "  float px = 3.14159265 * ax;"
        "  return (sin(px) / px) * (sin(px * 0.5) / (px * 0.5));"
        "}"
        "float4 main(float4 pos : SV_Position, float2 uv : TEXCOORD0) : SV_Target {"
        "  float2 srcPos = uv * srcSize - 0.5;"
        "  int2 base = int2(floor(srcPos));"
        "  float2 fracPos = srcPos - float2(base);"
        "  float2 effScale = clamp(srcSize / max(dstSize, float2(1.0, 1.0)), 1.0, 2.0);"
        "  float2 invScale = 1.0 / effScale;"
        "  int2 maxCoord = int2(srcSize) - int2(1, 1);"
        "  float wx[8];"
        "  float wy[8];"
        "  float sumWx = 0.0;"
        "  float sumWy = 0.0;"
        "  [unroll] for (int i = 0; i < 8; ++i) {"
        "    int o = i - 3;"
        "    float rx = (float(o) - fracPos.x) * invScale.x;"
        "    float ry = (float(o) - fracPos.y) * invScale.y;"
        "    wx[i] = lanczos2(rx);"
        "    wy[i] = lanczos2(ry);"
        "    sumWx += wx[i];"
        "    sumWy += wy[i];"
        "  }"
        "  float invSumX = (abs(sumWx) > 1e-5) ? (1.0 / sumWx) : 1.0;"
        "  float invSumY = (abs(sumWy) > 1e-5) ? (1.0 / sumWy) : 1.0;"
        "  float3 accum = float3(0.0, 0.0, 0.0);"
        "  [unroll] for (int iy = 0; iy < 8; ++iy) {"
        "    int sy = clamp(base.y + (iy - 3), 0, maxCoord.y);"
        "    float ky = wy[iy] * invSumY;"
        "    float3 rowAccum = float3(0.0, 0.0, 0.0);"
        "    [unroll] for (int ix = 0; ix < 8; ++ix) {"
        "      int sx = clamp(base.x + (ix - 3), 0, maxCoord.x);"
        "      float3 c = tex0.Load(int3(sx, sy, 0)).rgb;"
        "      rowAccum += c * (wx[ix] * invSumX);"
        "    }"
        "    accum += rowAccum * ky;"
        "  }"
        "  int2 p0 = clamp(base, int2(0, 0), maxCoord);"
        "  int2 p1 = clamp(base + int2(1, 1), int2(0, 0), maxCoord);"
        "  float3 c00 = tex0.Load(int3(p0.x, p0.y, 0)).rgb;"
        "  float3 c10 = tex0.Load(int3(p1.x, p0.y, 0)).rgb;"
        "  float3 c01 = tex0.Load(int3(p0.x, p1.y, 0)).rgb;"
        "  float3 c11 = tex0.Load(int3(p1.x, p1.y, 0)).rgb;"
        "  float3 minC = min(min(c00, c10), min(c01, c11));"
        "  float3 maxC = max(max(c00, c10), max(c01, c11));"
        "  float3 clamped = clamp(accum, minC - 0.08, maxC + 0.08);"
        "  return float4(saturate(clamped), 1.0);"
        "}";

    ComPtr<ID3DBlob> vsBlob, psBlob;
    if (FAILED(D3DCompile(kScaleVsSrc, strlen(kScaleVsSrc), nullptr, nullptr, nullptr, "main", "vs_4_0", 0, 0, &vsBlob, nullptr))) {
        return false;
    }
    if (FAILED(D3DCompile(kScalePsSrc, strlen(kScalePsSrc), nullptr, nullptr, nullptr, "main", "ps_4_0", 0, 0, &psBlob, nullptr))) {
        return false;
    }
    if (FAILED(device_->CreateVertexShader(vsBlob->GetBufferPointer(), vsBlob->GetBufferSize(), nullptr, &scale_vs_))) {
        return false;
    }
    if (FAILED(device_->CreatePixelShader(psBlob->GetBufferPointer(), psBlob->GetBufferSize(), nullptr, &scale_ps_))) {
        return false;
    }

    D3D11_BUFFER_DESC cbd{};
    cbd.ByteWidth = 16;
    cbd.Usage = D3D11_USAGE_DYNAMIC;
    cbd.BindFlags = D3D11_BIND_CONSTANT_BUFFER;
    cbd.CPUAccessFlags = D3D11_CPU_ACCESS_WRITE;
    if (FAILED(device_->CreateBuffer(&cbd, nullptr, &scale_cb_))) {
        return false;
    }

    D3D11_RASTERIZER_DESC rd{};
    rd.FillMode = D3D11_FILL_SOLID;
    rd.CullMode = D3D11_CULL_NONE;
    rd.DepthClipEnable = TRUE;
    if (FAILED(device_->CreateRasterizerState(&rd, &scale_rast_))) {
        return false;
    }
    return true;
}

ID3D11Texture2D* CaptureDxgi::scale_bgra_sharp(ID3D11Texture2D* src_bgra,
                                               uint32_t src_w,
                                               uint32_t src_h,
                                               uint32_t dst_w,
                                               uint32_t dst_h,
                                               const RECT& dest_rect) {
    if (!src_bgra || !device_ || !context_ || !ensure_scale_pipeline()) {
        return nullptr;
    }

    if (!scaled_bgra_ || !scaled_rtv_ || scaled_w_ != dst_w || scaled_h_ != dst_h) {
        scaled_rtv_.Reset();
        scaled_bgra_.Reset();
        D3D11_TEXTURE2D_DESC td{};
        td.Width = dst_w;
        td.Height = dst_h;
        td.MipLevels = 1;
        td.ArraySize = 1;
        td.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        td.SampleDesc.Count = 1;
        td.Usage = D3D11_USAGE_DEFAULT;
        td.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
        if (FAILED(device_->CreateTexture2D(&td, nullptr, &scaled_bgra_)) || !scaled_bgra_) {
            return nullptr;
        }
        if (FAILED(device_->CreateRenderTargetView(scaled_bgra_.Get(), nullptr, &scaled_rtv_)) || !scaled_rtv_) {
            scaled_bgra_.Reset();
            return nullptr;
        }
        scaled_w_ = dst_w;
        scaled_h_ = dst_h;
    }

    if (src_bgra != scale_src_tex_ || !scale_src_srv_) {
        scale_src_srv_.Reset();
        scale_src_tex_ = nullptr;
        if (FAILED(device_->CreateShaderResourceView(src_bgra, nullptr, &scale_src_srv_)) || !scale_src_srv_) {
            return nullptr;
        }
        scale_src_tex_ = src_bgra;
    }

    const float fit_w = static_cast<float>(std::max<LONG>(1L, dest_rect.right - dest_rect.left));
    const float fit_h = static_cast<float>(std::max<LONG>(1L, dest_rect.bottom - dest_rect.top));

    D3D11_MAPPED_SUBRESOURCE mapped{};
    if (FAILED(context_->Map(scale_cb_.Get(), 0, D3D11_MAP_WRITE_DISCARD, 0, &mapped))) {
        return nullptr;
    }
    float* cb = static_cast<float*>(mapped.pData);
    cb[0] = static_cast<float>(src_w);
    cb[1] = static_cast<float>(src_h);
    cb[2] = fit_w;
    cb[3] = fit_h;
    context_->Unmap(scale_cb_.Get(), 0);

    ID3D11RenderTargetView* rtv = scaled_rtv_.Get();
    context_->OMSetRenderTargets(1, &rtv, nullptr);
    if (dest_rect.left > 0 || dest_rect.top > 0 ||
        dest_rect.right < static_cast<LONG>(dst_w) || dest_rect.bottom < static_cast<LONG>(dst_h)) {
        const float black[4] = { 0.0f, 0.0f, 0.0f, 1.0f };
        context_->ClearRenderTargetView(rtv, black);
    }

    D3D11_VIEWPORT vp{
        static_cast<float>(dest_rect.left),
        static_cast<float>(dest_rect.top),
        fit_w,
        fit_h,
        0.0f,
        1.0f
    };
    context_->RSSetViewports(1, &vp);
    context_->RSSetState(scale_rast_.Get());
    context_->IASetInputLayout(nullptr);
    context_->IASetPrimitiveTopology(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP);
    context_->VSSetShader(scale_vs_.Get(), nullptr, 0);
    context_->PSSetShader(scale_ps_.Get(), nullptr, 0);
    ID3D11Buffer* cbs = scale_cb_.Get();
    context_->PSSetConstantBuffers(0, 1, &cbs);
    ID3D11ShaderResourceView* srv = scale_src_srv_.Get();
    context_->PSSetShaderResources(0, 1, &srv);
    const float blendFactor[4] = { 0, 0, 0, 0 };
    context_->OMSetBlendState(nullptr, blendFactor, 0xFFFFFFFF);
    context_->Draw(4, 0);

    ID3D11ShaderResourceView* nullSrv = nullptr;
    context_->PSSetShaderResources(0, 1, &nullSrv);
    context_->OMSetRenderTargets(0, nullptr, nullptr);
    return scaled_bgra_.Get();
}

bool CaptureDxgi::ensure_video_processor(uint32_t src_w, uint32_t src_h, uint32_t dst_w, uint32_t dst_h) {
    if (!video_dev_ || !video_ctx_) return false;
    if (vp_ && vp_src_w_ == src_w && vp_src_h_ == src_h && vp_dst_w_ == dst_w && vp_dst_h_ == dst_h) {
        return true;
    }

    vp_in_view_.Reset();
    vp_out_view_.Reset();
    vp_.Reset();
    vp_enum_.Reset();
    nv12_tex_.Reset();
    staging_nv12_.Reset();

    D3D11_VIDEO_PROCESSOR_CONTENT_DESC cdesc{};
    cdesc.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
    cdesc.InputWidth = src_w;
    cdesc.InputHeight = src_h;
    cdesc.OutputWidth = dst_w;
    cdesc.OutputHeight = dst_h;
    cdesc.Usage = D3D11_VIDEO_USAGE_OPTIMAL_QUALITY;

    HRESULT hr = video_dev_->CreateVideoProcessorEnumerator(&cdesc, &vp_enum_);
    if (FAILED(hr)) {
        cdesc.Usage = D3D11_VIDEO_USAGE_PLAYBACK_NORMAL;
        hr = video_dev_->CreateVideoProcessorEnumerator(&cdesc, &vp_enum_);
        if (FAILED(hr)) return false;
    }

    hr = video_dev_->CreateVideoProcessor(vp_enum_.Get(), 0, &vp_);
    if (FAILED(hr)) return false;

    D3D11_TEXTURE2D_DESC td{};
    td.Width = dst_w;
    td.Height = dst_h;
    td.MipLevels = 1;
    td.ArraySize = 1;
    td.Format = DXGI_FORMAT_NV12;
    td.SampleDesc.Count = 1;
    td.Usage = D3D11_USAGE_DEFAULT;
    td.BindFlags = D3D11_BIND_RENDER_TARGET;

    hr = device_->CreateTexture2D(&td, nullptr, &nv12_tex_);
    if (FAILED(hr)) return false;

    D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC ovd{};
    ovd.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
    ovd.Texture2D.MipSlice = 0;
    hr = video_dev_->CreateVideoProcessorOutputView(nv12_tex_.Get(), vp_enum_.Get(), &ovd, &vp_out_view_);
    if (FAILED(hr)) return false;

    ComPtr<ID3D11VideoContext1> vctx1;
    if (SUCCEEDED(video_ctx_.As(&vctx1)) && vctx1) {
        vctx1->VideoProcessorSetStreamColorSpace1(vp_.Get(), 0, DXGI_COLOR_SPACE_RGB_FULL_G22_NONE_P709);
        vctx1->VideoProcessorSetOutputColorSpace1(vp_.Get(), DXGI_COLOR_SPACE_YCBCR_STUDIO_G22_LEFT_P709);
    } else {
        D3D11_VIDEO_PROCESSOR_COLOR_SPACE in_cs{};
        in_cs.Usage = 0;
        in_cs.RGB_Range = 0;
        in_cs.YCbCr_Matrix = 1; // BT.709
        in_cs.YCbCr_xvYCC = 0;
        in_cs.Nominal_Range = 2; // 0-255
        video_ctx_->VideoProcessorSetStreamColorSpace(vp_.Get(), 0, &in_cs);

        D3D11_VIDEO_PROCESSOR_COLOR_SPACE out_cs{};
        out_cs.Usage = 0;
        out_cs.RGB_Range = 0;
        out_cs.YCbCr_Matrix = 1; // BT.709
        out_cs.YCbCr_xvYCC = 0;
        out_cs.Nominal_Range = 1; // 16-235 studio range
        video_ctx_->VideoProcessorSetOutputColorSpace(vp_.Get(), &out_cs);
    }

    vp_src_w_ = src_w;
    vp_src_h_ = src_h;
    vp_dst_w_ = dst_w;
    vp_dst_h_ = dst_h;
    return true;
}

bool CaptureDxgi::ConvertBgraToNv12(ID3D11Texture2D* src_bgra, uint32_t dst_w, uint32_t dst_h, ID3D11Texture2D** out_nv12_tex) {
    if (!src_bgra || !out_nv12_tex) return false;
    *out_nv12_tex = nullptr;

    D3D11_TEXTURE2D_DESC sdesc{};
    src_bgra->GetDesc(&sdesc);

    RECT target_rect{ 0, 0, static_cast<LONG>(dst_w), static_cast<LONG>(dst_h) };

    // Preserve source aspect ratio (letterbox/pillarbox) so output is never stretched
    RECT dest_rect = target_rect;
    if (sdesc.Width > 0 && sdesc.Height > 0 && dst_w > 0 && dst_h > 0) {
        double src_ar = static_cast<double>(sdesc.Width) / static_cast<double>(sdesc.Height);
        double dst_ar = static_cast<double>(dst_w) / static_cast<double>(dst_h);
        if (std::abs(src_ar - dst_ar) > 0.005) {
            if (dst_ar > src_ar) {
                LONG fit_w = static_cast<LONG>(std::lround(static_cast<double>(dst_h) * src_ar)) & ~1L;
                LONG pad_x = (static_cast<LONG>(dst_w) - fit_w) / 2;
                dest_rect = RECT{ pad_x, 0, pad_x + fit_w, static_cast<LONG>(dst_h) };
            } else {
                LONG fit_h = static_cast<LONG>(std::lround(static_cast<double>(dst_w) / src_ar)) & ~1L;
                LONG pad_y = (static_cast<LONG>(dst_h) - fit_h) / 2;
                dest_rect = RECT{ 0, pad_y, static_cast<LONG>(dst_w), pad_y + fit_h };
            }
        }
    }

    if (sdesc.Width != dst_w || sdesc.Height != dst_h) {
        if (ID3D11Texture2D* sharp_tex = scale_bgra_sharp(src_bgra, sdesc.Width, sdesc.Height, dst_w, dst_h, dest_rect)) {
            src_bgra = sharp_tex;
            sdesc.Width = dst_w;
            sdesc.Height = dst_h;
            dest_rect = target_rect;
        }
    }

    if (!ensure_video_processor(sdesc.Width, sdesc.Height, dst_w, dst_h)) {
        return false;
    }

    if (src_bgra == vp_in_tex_) {
        if (!vp_in_view_) {
            D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC ivd{};
            ivd.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
            ivd.Texture2D.MipSlice = 0;
            HRESULT hr = video_dev_->CreateVideoProcessorInputView(src_bgra, vp_enum_.Get(), &ivd, &vp_in_view_);
            if (FAILED(hr)) return false;
        }
    } else {
        vp_in_view_.Reset();
        vp_in_tex_ = nullptr;
        D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC ivd{};
        ivd.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
        ivd.Texture2D.MipSlice = 0;
        HRESULT hr = video_dev_->CreateVideoProcessorInputView(src_bgra, vp_enum_.Get(), &ivd, &vp_in_view_);
        if (FAILED(hr)) return false;
        vp_in_tex_ = src_bgra;
    }

    RECT src_rect{ 0, 0, static_cast<LONG>(sdesc.Width), static_cast<LONG>(sdesc.Height) };

    D3D11_VIDEO_COLOR bg_color{};
    bg_color.YCbCr = { 0.0625f, 0.5f, 0.5f, 1.0f };
    video_ctx_->VideoProcessorSetOutputBackgroundColor(vp_.Get(), TRUE, &bg_color);
    video_ctx_->VideoProcessorSetStreamSourceRect(vp_.Get(), 0, TRUE, &src_rect);
    video_ctx_->VideoProcessorSetStreamDestRect(vp_.Get(), 0, TRUE, &dest_rect);
    video_ctx_->VideoProcessorSetOutputTargetRect(vp_.Get(), TRUE, &target_rect);

    D3D11_VIDEO_PROCESSOR_STREAM stream{};
    stream.Enable = TRUE;
    stream.pInputSurface = vp_in_view_.Get();

    HRESULT hr = video_ctx_->VideoProcessorBlt(vp_.Get(), vp_out_view_.Get(), 0, 1, &stream);
    if (FAILED(hr)) return false;

    *out_nv12_tex = nv12_tex_.Get();
    return true;
}

bool CaptureDxgi::CopyNv12ToCpu(ID3D11Texture2D* nv12_tex, uint32_t w, uint32_t h, std::vector<uint8_t>& out_buf) {
    if (!nv12_tex) return false;
    if (!staging_nv12_ || vp_dst_w_ != w || vp_dst_h_ != h) {
        staging_nv12_.Reset();
        D3D11_TEXTURE2D_DESC td{};
        td.Width = w;
        td.Height = h;
        td.MipLevels = 1;
        td.ArraySize = 1;
        td.Format = DXGI_FORMAT_NV12;
        td.SampleDesc.Count = 1;
        td.Usage = D3D11_USAGE_STAGING;
        td.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
        if (FAILED(device_->CreateTexture2D(&td, nullptr, &staging_nv12_))) {
            return false;
        }
    }

    context_->CopyResource(staging_nv12_.Get(), nv12_tex);

    D3D11_MAPPED_SUBRESOURCE mapped{};
    if (FAILED(context_->Map(staging_nv12_.Get(), 0, D3D11_MAP_READ, 0, &mapped))) {
        return false;
    }

    size_t y_size = static_cast<size_t>(w) * h;
    size_t uv_size = static_cast<size_t>(w) * (h / 2);
    out_buf.resize(y_size + uv_size);

    const uint8_t* src = static_cast<const uint8_t*>(mapped.pData);
    // Copy Y plane
    for (uint32_t row = 0; row < h; ++row) {
        memcpy(out_buf.data() + row * w, src + row * mapped.RowPitch, w);
    }
    // Copy UV plane
    const uint8_t* src_uv = src + h * mapped.RowPitch;
    uint8_t* dst_uv = out_buf.data() + y_size;
    for (uint32_t row = 0; row < h / 2; ++row) {
        memcpy(dst_uv + row * w, src_uv + row * mapped.RowPitch, w);
    }

    context_->Unmap(staging_nv12_.Get(), 0);
    return true;
}

} // namespace xb
