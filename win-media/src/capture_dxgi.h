#pragma once
#include <cstdint>
#include <string>
#include <vector>

#include <d3d11.h>
#include <d3d11_1.h>
#include <dxgi1_6.h>
#include <wrl/client.h>

#include "capture_wgc.h"

namespace xb {

class CaptureDxgi {
public:
    CaptureDxgi() = default;
    ~CaptureDxgi();

    CaptureDxgi(const CaptureDxgi&) = delete;
    CaptureDxgi& operator=(const CaptureDxgi&) = delete;

    bool Init(std::string& err);
    bool ReinitDuplication(std::string& err);
    void Shutdown();

    uint32_t OutputCount() const;
    uint32_t CurrentOutputIndex() const { return output_idx_; }
    RECT CurrentOutputRect() const { return output_rect_; }
    const std::wstring& CurrentOutputDeviceName() const { return output_device_name_; }
    bool SetOutputIndex(uint32_t idx, std::string& err);
    int FindOutputIndexByDeviceName(const std::wstring& dev_name) const;
    bool ConsumeAdapterChanged();

    uint32_t DesktopWidth() const { return desktop_w_; }
    uint32_t DesktopHeight() const { return desktop_h_; }
    const std::string& AdapterName() const { return adapter_name_; }
    LUID AdapterLuid() const { return device_luid_; }
    const char* CaptureBackendName() const { return use_wgc_ ? "WGC" : "DXGI"; }

    ID3D11Device* Device() const { return device_.Get(); }
    ID3D11DeviceContext* Context() const { return context_.Get(); }

    // Returns: 1 = new frame, 0 = timeout (cached frame valid if HasFrame()), -1 = error/access_lost
    int AcquireFrame(int timeout_ms, ID3D11Texture2D** out_bgra_tex, bool& out_access_lost);
    bool HasFrame() const { return use_wgc_ ? wgc_.HasFrame() : has_frame_; }
    ID3D11Texture2D* LastBgraTexture() const { return use_wgc_ ? wgc_.LastBgraTexture() : cached_bgra_.Get(); }
    void SetHostCursorBurnIn(bool enabled);
    ID3D11Texture2D* CompositeCursorGpu(ID3D11Texture2D* src_bgra);
    bool ExtractCursorBgra64(HCURSOR hcur, std::vector<uint8_t>& out_bgra, int& out_hot_x, int& out_hot_y);

    // GPU BGRA -> NV12 conversion/scaling
    bool ConvertBgraToNv12(ID3D11Texture2D* src_bgra, uint32_t dst_w, uint32_t dst_h, ID3D11Texture2D** out_nv12_tex);

    // CPU fallback: read NV12 texture into contiguous NV12 buffer (dst_w * dst_h * 3 / 2)
    bool CopyNv12ToCpu(ID3D11Texture2D* nv12_tex, uint32_t w, uint32_t h, std::vector<uint8_t>& out_buf);

private:
    struct OutputEntry {
        uint32_t adapter_idx = 0;
        uint32_t output_idx = 0;
        LUID adapter_luid{};
        HMONITOR hmonitor = nullptr;
        std::wstring device_name;
        RECT rect{0, 0, 1920, 1080};
        std::string adapter_name;
    };

    std::vector<OutputEntry> enumerate_outputs() const;
    bool create_high_perf_device(std::string& err, const LUID* preferred_luid = nullptr);
    bool ensure_video_processor(uint32_t src_w, uint32_t src_h, uint32_t dst_w, uint32_t dst_h);
    bool ensure_scale_pipeline();
    ID3D11Texture2D* scale_bgra_sharp(ID3D11Texture2D* src_bgra, uint32_t src_w, uint32_t src_h,
                                      uint32_t dst_w, uint32_t dst_h, const RECT& dest_rect);
    bool ensure_cursor_pipeline();
    bool update_cursor_texture(HCURSOR hcur);

    LUID device_luid_{};
    bool adapter_changed_ = false;
    bool use_wgc_ = false;
    bool burn_in_cursor_ = true;
    CaptureWgc wgc_;

    Microsoft::WRL::ComPtr<ID3D11Device> device_;
    Microsoft::WRL::ComPtr<ID3D11DeviceContext> context_;
    Microsoft::WRL::ComPtr<IDXGIOutputDuplication> dupl_;
    Microsoft::WRL::ComPtr<ID3D11Texture2D> cached_bgra_;
    Microsoft::WRL::ComPtr<ID3D11Texture2D> composited_bgra_;
    Microsoft::WRL::ComPtr<ID3D11RenderTargetView> composited_rtv_;
    ID3D11Texture2D* vp_in_tex_ = nullptr;
    Microsoft::WRL::ComPtr<ID3D11Texture2D> cursor_tex_;
    Microsoft::WRL::ComPtr<ID3D11ShaderResourceView> cursor_srv_;
    Microsoft::WRL::ComPtr<ID3D11VertexShader> cursor_vs_;
    Microsoft::WRL::ComPtr<ID3D11PixelShader> cursor_ps_;
    Microsoft::WRL::ComPtr<ID3D11SamplerState> cursor_sampler_;
    Microsoft::WRL::ComPtr<ID3D11BlendState> cursor_blend_;
    Microsoft::WRL::ComPtr<ID3D11RasterizerState> cursor_rast_;
    HCURSOR cached_hcursor_ = nullptr;
    int cursor_hot_x_ = 0;
    int cursor_hot_y_ = 0;
    bool cursor_tex_valid_ = false;

    // GPU Anti-ringing Lanczos-2 downscaler
    Microsoft::WRL::ComPtr<ID3D11VertexShader> scale_vs_;
    Microsoft::WRL::ComPtr<ID3D11PixelShader> scale_ps_;
    Microsoft::WRL::ComPtr<ID3D11Buffer> scale_cb_;
    Microsoft::WRL::ComPtr<ID3D11RasterizerState> scale_rast_;
    Microsoft::WRL::ComPtr<ID3D11Texture2D> scaled_bgra_;
    Microsoft::WRL::ComPtr<ID3D11RenderTargetView> scaled_rtv_;
    ID3D11Texture2D* scale_src_tex_ = nullptr;
    Microsoft::WRL::ComPtr<ID3D11ShaderResourceView> scale_src_srv_;
    uint32_t scaled_w_ = 0, scaled_h_ = 0;

    // Video processor for GPU BGRA -> NV12 + scaling
    Microsoft::WRL::ComPtr<ID3D11VideoDevice> video_dev_;
    Microsoft::WRL::ComPtr<ID3D11VideoContext> video_ctx_;
    Microsoft::WRL::ComPtr<ID3D11VideoProcessorEnumerator> vp_enum_;
    Microsoft::WRL::ComPtr<ID3D11VideoProcessor> vp_;
    Microsoft::WRL::ComPtr<ID3D11Texture2D> nv12_tex_;
    Microsoft::WRL::ComPtr<ID3D11VideoProcessorInputView> vp_in_view_;
    Microsoft::WRL::ComPtr<ID3D11VideoProcessorOutputView> vp_out_view_;
    Microsoft::WRL::ComPtr<ID3D11Texture2D> staging_nv12_;

    uint32_t vp_src_w_ = 0, vp_src_h_ = 0;
    uint32_t vp_dst_w_ = 0, vp_dst_h_ = 0;

    uint32_t output_idx_ = 0;
    RECT output_rect_{0, 0, 1920, 1080};
    std::wstring output_device_name_;
    uint32_t desktop_w_ = 0;
    uint32_t desktop_h_ = 0;
    bool has_frame_ = false;
    std::string adapter_name_;
};

} // namespace xb
