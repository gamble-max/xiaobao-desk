#pragma once
#include <cstdint>
#include <memory>
#include <string>

#include <d3d11.h>
#include <windows.h>

namespace xb {

class CaptureWgc {
public:
    CaptureWgc();
    ~CaptureWgc();

    CaptureWgc(const CaptureWgc&) = delete;
    CaptureWgc& operator=(const CaptureWgc&) = delete;

    bool Init(ID3D11Device* d3d_dev, HMONITOR hmon, uint32_t width, uint32_t height, std::string& err);
    void Shutdown();
    void SetCursorCaptureEnabled(bool enabled);

    // Returns: 1 = new frame, 0 = timeout (cached frame valid if HasFrame()), -1 = error
    int AcquireFrame(uint32_t timeout_ms,
                     ID3D11Texture2D** out_bgra,
                     uint32_t& io_w,
                     uint32_t& io_h,
                     bool& out_recreate);

    bool HasFrame() const;
    ID3D11Texture2D* LastBgraTexture() const;
    uint32_t Width() const;
    uint32_t Height() const;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

} // namespace xb
