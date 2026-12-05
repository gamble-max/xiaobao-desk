#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <objbase.h>
#include <timeapi.h>

#include "audio_wasapi.h"
#include "capture_dxgi.h"
#include "display_ctrl.h"
#include "encoder_mf.h"
#include "input_ctrl.h"
#include "ipc_transport.h"
#include "json_mini.h"
#include "privacy_screen.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace {

std::atomic<bool> g_quit{false};

BOOL WINAPI console_ctrl_handler(DWORD) {
    g_quit.store(true);
    return TRUE;
}

LONG WINAPI unhandled_exception_filter(EXCEPTION_POINTERS*) {
    return EXCEPTION_EXECUTE_HANDLER;
}

void write_be64(uint8_t* dst, uint64_t v) {
    for (int i = 0; i < 8; ++i) {
        dst[i] = static_cast<uint8_t>((v >> ((7 - i) * 8)) & 0xFF);
    }
}

void write_be16(uint8_t* dst, uint16_t v) {
    dst[0] = static_cast<uint8_t>((v >> 8) & 0xFF);
    dst[1] = static_cast<uint8_t>(v & 0xFF);
}

std::wstring utf8_to_wide(const std::string& s) {
    if (s.empty()) return L"";
    int len = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, nullptr, 0);
    if (len <= 1) return L"";
    std::wstring w(len - 1, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, &w[0], len);
    return w;
}

bool read_clipboard_utf8(std::string& out) {
    out.clear();
    if (!IsClipboardFormatAvailable(CF_UNICODETEXT) || !OpenClipboard(nullptr)) {
        return false;
    }
    HANDLE hdata = GetClipboardData(CF_UNICODETEXT);
    if (hdata) {
        const wchar_t* ws = static_cast<const wchar_t*>(GlobalLock(hdata));
        if (ws) {
            int len = WideCharToMultiByte(CP_UTF8, 0, ws, -1, nullptr, 0, nullptr, nullptr);
            if (len > 1) {
                out.resize(static_cast<size_t>(len - 1));
                WideCharToMultiByte(CP_UTF8, 0, ws, -1, &out[0], len, nullptr, nullptr);
            }
            GlobalUnlock(hdata);
        }
    }
    CloseClipboard();
    return !out.empty();
}

bool write_clipboard_utf8(const std::string& utf8) {
    if (utf8.empty()) return false;
    int wlen = MultiByteToWideChar(CP_UTF8, 0, utf8.c_str(), -1, nullptr, 0);
    if (wlen <= 0) return false;
    HGLOBAL hmem = GlobalAlloc(GMEM_MOVEABLE, static_cast<size_t>(wlen) * sizeof(wchar_t));
    if (!hmem) return false;
    wchar_t* dst = static_cast<wchar_t*>(GlobalLock(hmem));
    if (!dst) {
        GlobalFree(hmem);
        return false;
    }
    MultiByteToWideChar(CP_UTF8, 0, utf8.c_str(), -1, dst, wlen);
    GlobalUnlock(hmem);

    if (!OpenClipboard(nullptr)) {
        GlobalFree(hmem);
        return false;
    }
    EmptyClipboard();
    if (!SetClipboardData(CF_UNICODETEXT, hmem)) {
        CloseClipboard();
        GlobalFree(hmem);
        return false;
    }
    CloseClipboard();
    return true;
}

bool is_workstation_locked() {
    HDESK hDesk = OpenInputDesktop(0, FALSE, DESKTOP_READOBJECTS);
    if (!hDesk) {
        return true;
    }
    wchar_t deskName[128] = {};
    DWORD needed = 0;
    bool isDefault = GetUserObjectInformationW(hDesk, UOI_NAME, deskName, sizeof(deskName), &needed) &&
                     (_wcsicmp(deskName, L"Default") == 0);
    CloseDesktop(hDesk);
    if (!isDefault) {
        return true;
    }
    HWND fg = GetForegroundWindow();
    if (fg) {
        DWORD pid = 0;
        GetWindowThreadProcessId(fg, &pid);
        if (pid != 0) {
            HANDLE hProc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
            if (hProc) {
                wchar_t path[MAX_PATH] = {};
                DWORD pathLen = MAX_PATH;
                bool lockUi = false;
                if (QueryFullProcessImageNameW(hProc, 0, path, &pathLen)) {
                    const wchar_t* slash = wcsrchr(path, L'\\');
                    const wchar_t* exe = slash ? (slash + 1) : path;
                    if (_wcsicmp(exe, L"LockApp.exe") == 0 || _wcsicmp(exe, L"LogonUI.exe") == 0) {
                        lockUi = true;
                    }
                }
                CloseHandle(hProc);
                if (lockUi) return true;
            }
        }
    }
    return false;
}

struct EncoderConfig {
    uint32_t width = 0;      // 0 = native desktop width
    uint32_t height = 0;     // 0 = native desktop height
    uint32_t req_width = 0;  // requested fit box width (0 = auto)
    uint32_t req_height = 0; // requested fit box height (0 = auto)
    uint32_t fps = 60;
    uint32_t bitrate_kbps = 6000;
    xb::VideoCodec codec = xb::VideoCodec::H264;
};

std::string base64_encode(const uint8_t* data, size_t len) {
    static constexpr char kTbl[] =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    out.reserve(((len + 2) / 3) * 4);
    for (size_t i = 0; i < len; i += 3) {
        uint32_t b0 = data[i];
        uint32_t b1 = (i + 1 < len) ? data[i + 1] : 0;
        uint32_t b2 = (i + 2 < len) ? data[i + 2] : 0;
        uint32_t v = (b0 << 16) | (b1 << 8) | b2;
        out.push_back(kTbl[(v >> 18) & 0x3F]);
        out.push_back(kTbl[(v >> 12) & 0x3F]);
        out.push_back((i + 1 < len) ? kTbl[(v >> 6) & 0x3F] : '=');
        out.push_back((i + 2 < len) ? kTbl[v & 0x3F] : '=');
    }
    return out;
}

void cap_encode_dimensions(uint32_t src_w, uint32_t src_h, uint32_t& dst_w, uint32_t& dst_h) {
    constexpr uint32_t kMaxW = 2560;
    constexpr uint32_t kMaxH = 1600;
    uint32_t w = (src_w > 0) ? (src_w & ~1u) : 1920;
    uint32_t h = (src_h > 0) ? (src_h & ~1u) : 1080;
    if (w > kMaxW || h > kMaxH) {
        double scale_w = static_cast<double>(kMaxW) / static_cast<double>(w);
        double scale_h = static_cast<double>(kMaxH) / static_cast<double>(h);
        double scale = (scale_w < scale_h) ? scale_w : scale_h;
        w = static_cast<uint32_t>(w * scale + 0.5) & ~1u;
        h = static_cast<uint32_t>(h * scale + 0.5) & ~1u;
    }
    if (w < 480) w = 480;
    if (h < 272) h = 272;
    dst_w = w & ~1u;
    dst_h = h & ~1u;
}

void fit_encode_dimensions(uint32_t src_w, uint32_t src_h, uint32_t req_w, uint32_t req_h,
                           uint32_t& out_w, uint32_t& out_h) {
    uint32_t sw = (src_w > 0) ? src_w : 1920;
    uint32_t sh = (src_h > 0) ? src_h : 1080;
    uint32_t w = sw;
    uint32_t h = sh;
    if (req_w > 0 && req_h > 0) {
        double scale_w = static_cast<double>(req_w) / static_cast<double>(sw);
        double scale_h = static_cast<double>(req_h) / static_cast<double>(sh);
        double scale = (scale_w < scale_h) ? scale_w : scale_h;
        if (scale > 1.0) scale = 1.0;
        w = static_cast<uint32_t>(sw * scale + 0.5);
        h = static_cast<uint32_t>(sh * scale + 0.5);
    }
    w &= ~1u;
    h &= ~1u;
    if (w < 480) w = 480;
    if (w > 2560) w = 2560;
    if (h < 272) h = 272;
    if (h > 1600) h = 1600;
    out_w = w & ~1u;
    out_h = h & ~1u;
}

int run_selftest() {
    printf("=== XiaobaoDesk xb-media-core --selftest ===\n");
    bool all_ok = true;

    // 1. DXGI Desktop Duplication
    xb::CaptureDxgi cap;
    std::string err;
    bool dupl_ok = cap.Init(err);
    if (!dupl_ok) {
        printf("[FAIL] Capture Init: %s\n", err.c_str());
        all_ok = false;
    } else {
        printf("[PASS] Capture (%s): %ux%u on High-Perf GPU \"%s\"\n",
               cap.CaptureBackendName(), cap.DesktopWidth(), cap.DesktopHeight(), cap.AdapterName().c_str());
    }

    // Acquire at least 1 frame (or wait up to 500ms, allowing >= 300ms for first WGC frame)
    ID3D11Texture2D* bgra = nullptr;
    bool access_lost = false;
    if (dupl_ok) {
        int got = 0;
        for (int i = 0; i < 10 && got <= 0; ++i) {
            got = cap.AcquireFrame(50, &bgra, access_lost);
        }
        if (!bgra) {
            printf("[WARN] %s AcquireFrame timed out (desktop completely static), continuing with synthetic/cached test\n",
                   cap.CaptureBackendName());
        } else {
            printf("[PASS] %s AcquireFrame: captured %ux%u BGRA frame\n",
                   cap.CaptureBackendName(), cap.DesktopWidth(), cap.DesktopHeight());
        }
    }

    uint32_t test_w = 1920, test_h = 1080;
    cap_encode_dimensions(cap.DesktopWidth(), cap.DesktopHeight(), test_w, test_h);

    ID3D11Texture2D* nv12 = nullptr;
    if (bgra) {
        bgra = cap.CompositeCursorGpu(bgra);
    }
    if (bgra && cap.ConvertBgraToNv12(bgra, test_w, test_h, &nv12) && nv12) {
        printf("[PASS] D3D11 VideoProcessor: BGRA -> NV12 (%ux%u) succeeded\n", test_w, test_h);
    } else if (bgra) {
        printf("[FAIL] D3D11 VideoProcessor BGRA -> NV12 failed\n");
        all_ok = false;
    }

    // 2. Test Media Foundation H.264 & HEVC Encoders
    auto test_codec = [&](xb::VideoCodec codec, const char* label) {
        xb::EncoderMf enc;
        std::string eerr;
        if (!enc.Init(cap.Device(), codec, test_w, test_h, 60, 8000, eerr)) {
            printf("[FAIL] MF %s Encoder Init: %s\n", label, eerr.c_str());
            all_ok = false;
            return;
        }
        printf("[PASS] MF %s Encoder Init: \"%s\" (hw=%s, d3d11=%s)\n",
               label, enc.EncoderName().c_str(),
               enc.IsHardware() ? "true" : "false",
               enc.UsesD3D11Input() ? "true" : "false");
        if (!enc.IsHardware() && !enc.LastHwError().empty()) {
            printf("       [INFO] HW MFT note: %s\n", enc.LastHwError().c_str());
        }

        std::vector<xb::EncodedFrame> frames;
        bool enc_ok = false;
        if (nv12 && enc.UsesD3D11Input()) {
            enc_ok = enc.EncodeTexture(nv12, 0, true, frames);
        } else {
            std::vector<uint8_t> cpu_nv12(static_cast<size_t>(test_w) * test_h * 3 / 2, 128);
            if (nv12) {
                cap.CopyNv12ToCpu(nv12, test_w, test_h, cpu_nv12);
            }
            enc_ok = enc.EncodeCpuNv12(cpu_nv12.data(), cpu_nv12.size(), 0, true, frames);
        }
        if (enc_ok && !frames.empty()) {
            printf("[PASS] MF %s Encode: produced %zu frame(s), first=%zu bytes, flags=0x%02X\n",
                   label, frames.size(), frames[0].annexb.size(), frames[0].flags);
            if (!enc.UpdateBitrate(6000)) {
                printf("[FAIL] MF %s UpdateBitrate failed\n", label);
                all_ok = false;
            } else {
                printf("[PASS] MF %s UpdateBitrate(6000) succeeded in-place\n", label);
            }
        } else if (enc_ok) {
            printf("[PASS] MF %s Encode: submitted frame (buffered)\n", label);
        } else {
            printf("[FAIL] MF %s Encode: failed to encode frame\n", label);
            all_ok = false;
        }
    };

    test_codec(xb::VideoCodec::H264, "H.264");
    test_codec(xb::VideoCodec::HEVC, "HEVC");

    // 3. Test WASAPI Loopback + IAudioEndpointVolume
    xb::AudioWasapi aud;
    std::string aerr;
    if (!aud.Init(aerr)) {
        printf("[FAIL] WASAPI Audio Init: %s\n", aerr.c_str());
        all_ok = false;
    } else {
        printf("[PASS] WASAPI Loopback Init: \"%s\" (%u Hz, %u ch)\n",
               aud.EndpointName().c_str(), aud.NativeSampleRate(), aud.NativeChannels());
    }

    printf("=== Selftest %s ===\n", all_ok ? "PASSED" : "FAILED");
    return all_ok ? 0 : 1;
}

void print_usage() {
    printf("Usage: xb-media-core.exe [options]\n"
           "  --pipe <name>        Connect to Named Pipe (e.g. \\\\.\\pipe\\xiaobaodesk-media)\n"
           "  --tcp <host:port>    Connect to local TCP IPC (e.g. 127.0.0.1:19000)\n"
           "  --token <hex>        Auth token sent in media_ready CTRL message\n"
           "  --fps <30|60|120|144> Initial target FPS (default 60)\n"
           "  --codec <h264|hevc>  Initial codec (default h264)\n"
           "  --bitrate <kbps>     Initial bitrate in kbps (default 8000)\n"
           "  --selftest           Run hardware/capture/audio selftest and exit\n");
}

} // namespace

int main(int argc, char** argv) {
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    SetConsoleCtrlHandler(console_ctrl_handler, TRUE);
    SetUnhandledExceptionFilter(unhandled_exception_filter);

    bool selftest = false;
    std::string pipe_name;
    std::string tcp_addr;
    std::string token;
    if (const char* env_tok = std::getenv("XB_IPC_TOKEN")) {
        token = env_tok;
    }
    EncoderConfig init_cfg;

    for (int i = 1; i < argc; ++i) {
        std::string arg = argv[i];
        if (arg == "--selftest") {
            selftest = true;
        } else if (arg == "--pipe" && i + 1 < argc) {
            pipe_name = argv[++i];
        } else if (arg == "--tcp" && i + 1 < argc) {
            tcp_addr = argv[++i];
        } else if (arg == "--token" && i + 1 < argc) {
            if (token.empty()) {
                token = argv[++i];
            } else {
                ++i;
            }
        } else if (arg == "--fps" && i + 1 < argc) {
            init_cfg.fps = static_cast<uint32_t>(std::atoi(argv[++i]));
            if (init_cfg.fps < 1 || init_cfg.fps > 240) init_cfg.fps = 60;
        } else if (arg == "--codec" && i + 1 < argc) {
            std::string c = argv[++i];
            init_cfg.codec = (c == "hevc" || c == "h265") ? xb::VideoCodec::HEVC : xb::VideoCodec::H264;
        } else if (arg == "--bitrate" && i + 1 < argc) {
            init_cfg.bitrate_kbps = static_cast<uint32_t>(std::atoi(argv[++i]));
            if (init_cfg.bitrate_kbps < 200) init_cfg.bitrate_kbps = 200;
        } else if (arg == "--help" || arg == "-h") {
            print_usage();
            CoUninitialize();
            return 0;
        }
    }

    if (selftest) {
        int rc = run_selftest();
        CoUninitialize();
        return rc;
    }

    if (pipe_name.empty() && tcp_addr.empty()) {
        print_usage();
        CoUninitialize();
        return 1;
    }

    xb::IpcTransport ipc;
    if (!pipe_name.empty()) {
        if (!ipc.ConnectPipe(utf8_to_wide(pipe_name), 10000)) {
            fprintf(stderr, "Failed to connect to pipe: %s\n", pipe_name.c_str());
            CoUninitialize();
            return 1;
        }
    } else {
        auto colon = tcp_addr.rfind(':');
        if (colon == std::string::npos) {
            fprintf(stderr, "Invalid --tcp address: %s\n", tcp_addr.c_str());
            CoUninitialize();
            return 1;
        }
        std::string host = tcp_addr.substr(0, colon);
        uint16_t port = static_cast<uint16_t>(std::atoi(tcp_addr.substr(colon + 1).c_str()));
        if (!ipc.ConnectTcp(host, port)) {
            fprintf(stderr, "Failed to connect to TCP %s:%u\n", host.c_str(), port);
            CoUninitialize();
            return 1;
        }
    }

    ipc.SendCtrlJson("{\"type\":\"auth\",\"token\":\"" + xb::json_escape(token) + "\"}");

    xb::CaptureDxgi capture;
    std::string err;
    if (!capture.Init(err)) {
        ipc.SendCtrlJson("{\"type\":\"error\",\"message\":\"" + xb::json_escape(err) + "\"}");
        CoUninitialize();
        return 1;
    }

    uint32_t enc_w = init_cfg.width & ~1u;
    uint32_t enc_h = init_cfg.height & ~1u;
    if (enc_w == 0 || enc_h == 0) {
        cap_encode_dimensions(capture.DesktopWidth(), capture.DesktopHeight(), enc_w, enc_h);
    }

    xb::EncoderMf encoder;
    if (!encoder.Init(capture.Device(), init_cfg.codec, enc_w, enc_h, init_cfg.fps, init_cfg.bitrate_kbps, err)) {
        ipc.SendCtrlJson("{\"type\":\"error\",\"message\":\"" + xb::json_escape(err) + "\"}");
        CoUninitialize();
        return 1;
    }

    xb::AudioWasapi audio;
    std::atomic<uint64_t> audio_frames_sent{0};
    bool audio_ok = audio.Init(err);
    if (!audio_ok) {
        ipc.SendCtrlJson("{\"type\":\"error\",\"message\":\"WASAPI init warning: " + xb::json_escape(err) + "\"}");
    }

    // Send media_ready
    {
        char buf[512];
        snprintf(buf, sizeof(buf),
                 "{\"type\":\"media_ready\",\"token\":\"%s\",\"width\":%u,\"height\":%u,\"fps\":%u,"
                 "\"codec\":\"%s\",\"encoder\":\"%s\",\"hw_encoder\":%s,\"audio_rate\":48000,\"audio_channels\":2}",
                 xb::json_escape(token).c_str(),
                 enc_w, enc_h, init_cfg.fps,
                 (init_cfg.codec == xb::VideoCodec::HEVC ? "hevc" : "h264"),
                 xb::json_escape(encoder.EncoderName()).c_str(),
                 encoder.IsHardware() ? "true" : "false");
        ipc.SendCtrlJson(buf);
    }

    std::atomic<bool> stream_enabled{true};
    std::mutex clip_mu;
    std::string last_clipboard_utf8;
    DWORD last_clip_seq = GetClipboardSequenceNumber();

    if (audio_ok) {
        std::string aerr;
        audio.StartCapture([&](uint64_t pts_us, const uint8_t* pcm, size_t bytes) {
            if (!stream_enabled.load(std::memory_order_relaxed)) return;
            std::vector<uint8_t> pkt(11 + bytes);
            write_be64(pkt.data(), pts_us);
            write_be16(pkt.data() + 8, 480); // 48000 / 100
            pkt[10] = 2;
            memcpy(pkt.data() + 11, pcm, bytes);
            if (ipc.SendFrame(xb::ChannelId::AUDIO, pkt.data(), static_cast<uint32_t>(pkt.size()))) {
                audio_frames_sent.fetch_add(1, std::memory_order_relaxed);
            }
        }, aerr);
    }

    xb::InputCtrl input_ctrl;
    input_ctrl.SetTargetRect(capture.CurrentOutputRect());
    std::mutex cfg_mu;
    EncoderConfig pending_cfg = init_cfg;
    pending_cfg.width = enc_w;
    pending_cfg.height = enc_h;
    std::atomic<bool> reconfig_encoder{false};
    std::atomic<bool> reinit_capture{false};
    std::atomic<int> requested_output_idx{-1};
    std::atomic<bool> force_idr{true};
    std::atomic<bool> client_cursor_mode{false};
    std::atomic<bool> force_cursor_shape{false};
    std::atomic<bool> force_cursor_pos{false};
    std::atomic<int64_t> last_abs_mouse_ms{0};
    HANDLE input_wake_ev = CreateEventW(nullptr, FALSE, FALSE, nullptr);

    auto send_video_config = [&](uint32_t w, uint32_t h, uint32_t fps, xb::VideoCodec codec) {
        char vbuf[256];
        snprintf(vbuf, sizeof(vbuf),
                 "{\"type\":\"video_config\",\"width\":%u,\"height\":%u,\"fps\":%u,\"codec\":\"%s\"}",
                 w, h, fps, (codec == xb::VideoCodec::HEVC ? "hevc" : "h264"));
        ipc.SendCtrlJson(vbuf);
    };
    send_video_config(enc_w, enc_h, init_cfg.fps, init_cfg.codec);

    auto now_ms_fn = []() -> int64_t {
        return std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count();
    };
    std::atomic<int64_t> last_rx_ms{now_ms_fn()};
    std::atomic<bool> host_locked_notified{false};
    xb::PrivacyScreen privacy;
    xb::DisplayCtrl display_ctrl;

    // Dedicated IPC reader thread
    std::thread reader([&]() {
        CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        input_ctrl.AttachInputDesktop();
        xb::ChannelId ch;
        std::vector<uint8_t> payload;
        while (!g_quit.load() && ipc.RecvFrame(ch, payload)) {
            if (ch == xb::ChannelId::CTRL || ch == xb::ChannelId::INPUT) {
                last_rx_ms.store(now_ms_fn(), std::memory_order_relaxed);
            }
            if (ch == xb::ChannelId::INPUT) {
                if (input_wake_ev) SetEvent(input_wake_ev);
                std::string s(payload.begin(), payload.end());
                xb::JsonValue jv;
                if (xb::JsonParser::parse(s, jv)) {
                    std::string itype = jv.get_string("type");
                    if (itype == "mouse_move" || itype == "mouse_rel" || itype == "mouse_click" ||
                        (itype == "mouse_btn" && jv.get("x") != nullptr)) {
                        last_abs_mouse_ms.store(now_ms_fn(), std::memory_order_relaxed);
                    }
                    input_ctrl.HandleInputJson(jv);
                }
            } else if (ch == xb::ChannelId::CTRL) {
                std::string s(payload.begin(), payload.end());
                xb::JsonValue jv;
                if (!xb::JsonParser::parse(s, jv)) continue;
                std::string type = jv.get_string("type");

                if (type == "set_encoder") {
                    std::lock_guard<std::mutex> lk(cfg_mu);
                    int64_t w = jv.get_int("width", pending_cfg.width);
                    int64_t h = jv.get_int("height", pending_cfg.height);
                    int64_t fps = jv.get_int("fps", pending_cfg.fps);
                    int64_t br = jv.get_int("bitrate_kbps", pending_cfg.bitrate_kbps);
                    std::string codec = jv.get_string("codec", "");

                    if (w > 0 && h > 0) {
                        pending_cfg.req_width = static_cast<uint32_t>(w);
                        pending_cfg.req_height = static_cast<uint32_t>(h);
                        fit_encode_dimensions(capture.DesktopWidth(), capture.DesktopHeight(),
                                              pending_cfg.req_width, pending_cfg.req_height,
                                              pending_cfg.width, pending_cfg.height);
                    } else if (w == 0 || h == 0) {
                        pending_cfg.req_width = 0;
                        pending_cfg.req_height = 0;
                        cap_encode_dimensions(capture.DesktopWidth(), capture.DesktopHeight(), pending_cfg.width, pending_cfg.height);
                    }
                    if (fps >= 1 && fps <= 240) pending_cfg.fps = static_cast<uint32_t>(fps);
                    if (br >= 200) pending_cfg.bitrate_kbps = static_cast<uint32_t>(br);
                    if (!codec.empty()) {
                        pending_cfg.codec = (codec == "hevc" || codec == "h265")
                            ? xb::VideoCodec::HEVC : xb::VideoCodec::H264;
                    }
                    reconfig_encoder.store(true);
                } else if (type == "stream_enable") {
                    bool en = jv.get_bool("enable", true);
                    stream_enabled.store(en);
                    if (en) {
                        force_idr.store(true);
                        ipc.SendCtrlJson(display_ctrl.QueryStateJson());
                        bool locked = is_workstation_locked();
                        host_locked_notified.store(locked);
                        ipc.SendCtrlJson(locked ? "{\"type\":\"lock_state\",\"locked\":true}"
                                                : "{\"type\":\"lock_state\",\"locked\":false}");
                    } else {
                        privacy.SetEnabled(false);
                        if (display_ctrl.Restore()) {
                            reinit_capture.store(true);
                            reconfig_encoder.store(true);
                        }
                    }
                } else if (type == "display_config") {
                    std::string action = jv.get_string("action", "query");
                    if (action == "restore") {
                        if (display_ctrl.Restore()) {
                            reinit_capture.store(true);
                            reconfig_encoder.store(true);
                            force_idr.store(true);
                        }
                        ipc.SendCtrlJson(display_ctrl.QueryStateJson());
                    } else if (action == "set_ratio_clarity") {
                        double aspect = jv.get_double("aspect", 0.0);
                        int target_h = static_cast<int>(jv.get_int("target_height", 0));
                        bool restore_orig_ratio = jv.get_bool("restore_orig_ratio", false);
                        int64_t fps = jv.get_int("fps", -1);
                        int64_t br = jv.get_int("bitrate_kbps", -1);
                        std::string codec = jv.get_string("codec", "");
                        uint32_t sw = capture.DesktopWidth();
                        uint32_t sh = capture.DesktopHeight();
                        std::string derr;
                        if (display_ctrl.ApplyRatioClarity(aspect, target_h, restore_orig_ratio, sw, sh, derr)) {
                            std::lock_guard<std::mutex> lk(cfg_mu);
                            if (fps >= 1 && fps <= 240) pending_cfg.fps = static_cast<uint32_t>(fps);
                            if (br >= 200) pending_cfg.bitrate_kbps = static_cast<uint32_t>(br);
                            if (!codec.empty()) {
                                pending_cfg.codec = (codec == "hevc" || codec == "h265")
                                    ? xb::VideoCodec::HEVC : xb::VideoCodec::H264;
                            }
                            if (target_h <= 0 || std::abs(static_cast<int>(sh) - target_h) <= 120) {
                                pending_cfg.req_width = 0;
                                pending_cfg.req_height = 0;
                            } else {
                                uint32_t th = static_cast<uint32_t>(std::clamp(target_h, 272, 1600)) & ~1u;
                                uint32_t tw = static_cast<uint32_t>(std::lround(static_cast<double>(th) * sw / std::max(1u, sh))) & ~1u;
                                if (tw > 2560) {
                                    th = static_cast<uint32_t>(std::lround(2560.0 * sh / std::max(1u, sw))) & ~1u;
                                    tw = 2560;
                                }
                                pending_cfg.req_width = tw & ~1u;
                                pending_cfg.req_height = th & ~1u;
                            }
                            reinit_capture.store(true);
                            reconfig_encoder.store(true);
                            force_idr.store(true);
                        } else if (!derr.empty()) {
                            ipc.SendCtrlJson("{\"type\":\"error\",\"message\":\"" + xb::json_escape(derr) + "\"}");
                        }
                        ipc.SendCtrlJson(display_ctrl.QueryStateJson());
                    } else if (action == "set") {
                        int rw = static_cast<int>(jv.get_int("width", 0));
                        int rh = static_cast<int>(jv.get_int("height", 0));
                        int rscale = static_cast<int>(jv.get_int("scale", 0));
                        bool match_aspect = jv.get_bool("match_aspect", false);
                        double aspect = jv.get_double("aspect", 0.0);
                        std::string derr;
                        if (display_ctrl.Apply(rw, rh, rscale, match_aspect, aspect, derr)) {
                            reinit_capture.store(true);
                            reconfig_encoder.store(true);
                            force_idr.store(true);
                        } else if (!derr.empty()) {
                            ipc.SendCtrlJson("{\"type\":\"error\",\"message\":\"" + xb::json_escape(derr) + "\"}");
                        }
                        ipc.SendCtrlJson(display_ctrl.QueryStateJson());
                    } else {
                        ipc.SendCtrlJson(display_ctrl.QueryStateJson());
                    }
                } else if (type == "privacy_screen") {
                    privacy.SetEnabled(jv.get_bool("enable", false));
                } else if (type == "unlock_host") {
                    std::string pw = jv.get_string("password");
                    if (pw.size() <= 256) {
                        CreateDirectoryW(L"C:\\ProgramData\\XiaobaoDesk", nullptr);
                        HANDLE hTmp = CreateFileW(
                            L"C:\\ProgramData\\XiaobaoDesk\\unlock.tmp",
                            GENERIC_WRITE,
                            0,
                            nullptr,
                            CREATE_ALWAYS,
                            FILE_ATTRIBUTE_NORMAL,
                            nullptr
                        );
                        if (hTmp != INVALID_HANDLE_VALUE) {
                            DWORD written = 0;
                            if (!pw.empty()) {
                                WriteFile(hTmp, pw.data(), static_cast<DWORD>(pw.size()), &written, nullptr);
                            }
                            FlushFileBuffers(hTmp);
                            CloseHandle(hTmp);
                        }
                        if (!pw.empty()) {
                            SecureZeroMemory(&pw[0], pw.size());
                        }

                        wchar_t cmd[] = L"schtasks.exe /Run /TN \"XiaobaoDesk-Unlock\"";
                        STARTUPINFOW si{};
                        si.cb = sizeof(si);
                        PROCESS_INFORMATION pi{};
                        if (CreateProcessW(nullptr, cmd, nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi)) {
                            CloseHandle(pi.hThread);
                            CloseHandle(pi.hProcess);
                        }
                    }
                } else if (type == "clipboard") {
                    std::string txt = jv.get_string("text");
                    if (!txt.empty() && txt.size() <= 65536) {
                        std::lock_guard<std::mutex> lk(clip_mu);
                        if (txt != last_clipboard_utf8 && write_clipboard_utf8(txt)) {
                            last_clipboard_utf8 = txt;
                            last_clip_seq = GetClipboardSequenceNumber();
                        }
                    }
                } else if (type == "mute_host") {
                    bool enable = jv.get_bool("enable", true);
                    if (enable) audio.SetHostMute(true);
                    else audio.RestoreHostMute();
                } else if (type == "view_only") {
                    input_ctrl.SetViewOnly(jv.get_bool("enable", false));
                } else if (type == "preserve_cursor") {
                    input_ctrl.SetPreserveCursor(jv.get_bool("enable", false));
                } else if (type == "client_cursor") {
                    bool en = jv.get_bool("enable", false);
                    client_cursor_mode.store(en);
                    capture.SetHostCursorBurnIn(!en);
                    if (en) {
                        force_cursor_shape.store(true);
                        force_cursor_pos.store(true);
                    }
                } else if (type == "desktop_action") {
                    std::string cmd = jv.get_string("cmd");
                    if (cmd == "unlock") {
                        std::string pw = jv.get_string("password");
                        if (pw.size() <= 256) {
                            CreateDirectoryW(L"C:\\ProgramData\\XiaobaoDesk", nullptr);
                            HANDLE hTmp = CreateFileW(
                                L"C:\\ProgramData\\XiaobaoDesk\\unlock.tmp",
                                GENERIC_WRITE,
                                0,
                                nullptr,
                                CREATE_ALWAYS,
                                FILE_ATTRIBUTE_NORMAL,
                                nullptr
                            );
                            if (hTmp != INVALID_HANDLE_VALUE) {
                                DWORD written = 0;
                                if (!pw.empty()) {
                                    WriteFile(hTmp, pw.data(), static_cast<DWORD>(pw.size()), &written, nullptr);
                                }
                                FlushFileBuffers(hTmp);
                                CloseHandle(hTmp);
                            }
                            if (!pw.empty()) {
                                SecureZeroMemory(&pw[0], pw.size());
                            }

                            wchar_t unlock_cmd[] = L"schtasks.exe /Run /TN \"XiaobaoDesk-Unlock\"";
                            STARTUPINFOW si{};
                            si.cb = sizeof(si);
                            PROCESS_INFORMATION pi{};
                            if (CreateProcessW(nullptr, unlock_cmd, nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi)) {
                                CloseHandle(pi.hThread);
                                CloseHandle(pi.hProcess);
                            }
                        }
                    } else if (cmd == "switch_monitor") {
                        uint32_t cnt = capture.OutputCount();
                        if (cnt > 1) {
                            uint32_t next_idx = (capture.CurrentOutputIndex() + 1) % cnt;
                            requested_output_idx.store(static_cast<int>(next_idx));
                            reinit_capture.store(true);
                            {
                                std::lock_guard<std::mutex> lk(cfg_mu);
                                pending_cfg.width = 0;
                                pending_cfg.height = 0;
                                reconfig_encoder.store(true);
                            }
                        } else {
                            ipc.SendCtrlJson("{\"type\":\"error\",\"message\":\"Only one active display output found\"}");
                        }
                    } else {
                        std::string derr;
                        if (!input_ctrl.HandleDesktopAction(cmd, derr)) {
                            ipc.SendCtrlJson("{\"type\":\"error\",\"message\":\"" + xb::json_escape(derr) + "\"}");
                        } else if (cmd == "lock") {
                            ipc.SendCtrlJson("{\"type\":\"lock_state\",\"locked\":true}");
                        }
                    }
                } else if (type == "request_keyframe" || type == "idr") {
                    force_idr.store(true);
                } else if (type == "ping") {
                    ipc.SendCtrlJson("{\"type\":\"pong\"}");
                } else if (type == "shutdown") {
                    g_quit.store(true);
                }
            }
        }
        g_quit.store(true);
        CoUninitialize();
    });

    timeBeginPeriod(1);

    auto start_tp = std::chrono::steady_clock::now();
    auto last_stats_tp = start_tp;
    auto last_clip_tp = start_tp;
    auto last_video_tp = start_tp - std::chrono::seconds(5);
    int last_cur_x = -99999;
    int last_cur_y = -99999;
    bool last_cur_vis = false;
    HCURSOR last_hcursor = nullptr;
    bool last_shape_vis = false;
    HCURSOR last_shape_hcursor = nullptr;
    int64_t last_cursor_pos_send_ms = 0;
    bool cursor_pos_dirty = false;
    uint64_t video_frames_sent = 0;
    uint64_t interval_frames = 0;
    EncoderConfig active_cfg = pending_cfg;
    bool awaiting_output = true;
    std::vector<uint8_t> cpu_nv12;
    std::vector<xb::EncodedFrame> encoded_frames;

    while (!g_quit.load() && ipc.IsConnected()) {
        auto loop_now = std::chrono::steady_clock::now();
        if (std::chrono::duration_cast<std::chrono::milliseconds>(loop_now - last_clip_tp).count() >= 600) {
            last_clip_tp = loop_now;
            bool cur_locked = is_workstation_locked();
            if (cur_locked != host_locked_notified.load()) {
                host_locked_notified.store(cur_locked);
                ipc.SendCtrlJson(cur_locked ? "{\"type\":\"lock_state\",\"locked\":true}"
                                            : "{\"type\":\"lock_state\",\"locked\":false}");
            }
            DWORD seq = GetClipboardSequenceNumber();
            std::lock_guard<std::mutex> lk(clip_mu);
            if (seq != last_clip_seq) {
                last_clip_seq = seq;
                std::string clip_txt;
                if (read_clipboard_utf8(clip_txt) && clip_txt.size() <= 65536 && clip_txt != last_clipboard_utf8) {
                    last_clipboard_utf8 = clip_txt;
                    ipc.SendCtrlJson("{\"type\":\"clipboard\",\"text\":\"" + xb::json_escape(clip_txt) + "\"}");
                }
            }
        }

        if (input_ctrl.ConsumeRecentLeftClick()) {
            CURSORINFO ci{};
            ci.cbSize = sizeof(ci);
            GUITHREADINFO gti{};
            gti.cbSize = sizeof(gti);
            bool ibeam = (GetCursorInfo(&ci) && ci.hCursor == LoadCursorW(nullptr, IDC_IBEAM));
            bool has_caret = (GetGUIThreadInfo(0, &gti) && gti.hwndCaret != nullptr);
            if (ibeam || has_caret) {
                ipc.SendCtrlJson("{\"type\":\"ime_hint\",\"editing\":true}");
            }
        }

        if (!stream_enabled.load(std::memory_order_relaxed)) {
            Sleep(50);
            continue;
        }

        if (reinit_capture.exchange(false)) {
            std::string rerr;
            int req_idx = requested_output_idx.exchange(-1);
            if (req_idx >= 0) {
                if (capture.SetOutputIndex(static_cast<uint32_t>(req_idx), rerr)) {
                    ipc.SendCtrlJson(display_ctrl.QueryStateJson());
                }
            } else {
                capture.ReinitDuplication(rerr);
            }
            force_cursor_pos.store(true);
            RECT cur_rect = capture.CurrentOutputRect();
            input_ctrl.SetTargetRect(cur_rect);
            if (capture.ConsumeAdapterChanged() ||
                (capture.DesktopWidth() > 0 && (capture.DesktopWidth() & ~1u) != active_cfg.width) ||
                (capture.DesktopHeight() > 0 && (capture.DesktopHeight() & ~1u) != active_cfg.height)) {
                reconfig_encoder.store(true);
            }
            force_idr.store(true);
            awaiting_output = true;
        }

        if (reconfig_encoder.exchange(false)) {
            EncoderConfig next_cfg;
            {
                std::lock_guard<std::mutex> lk(cfg_mu);
                next_cfg = pending_cfg;
            }
            if (next_cfg.req_width > 0 && next_cfg.req_height > 0) {
                fit_encode_dimensions(capture.DesktopWidth(), capture.DesktopHeight(),
                                      next_cfg.req_width, next_cfg.req_height,
                                      next_cfg.width, next_cfg.height);
            } else {
                cap_encode_dimensions(capture.DesktopWidth(), capture.DesktopHeight(), next_cfg.width, next_cfg.height);
            }
            if (next_cfg.codec == active_cfg.codec &&
                next_cfg.width == active_cfg.width &&
                next_cfg.height == active_cfg.height &&
                next_cfg.fps == active_cfg.fps) {
                if (next_cfg.bitrate_kbps != active_cfg.bitrate_kbps &&
                    encoder.UpdateBitrate(next_cfg.bitrate_kbps)) {
                    active_cfg.bitrate_kbps = next_cfg.bitrate_kbps;
                } else {
                    force_idr.store(true);
                    awaiting_output = true;
                }
            } else {
                std::string eerr;
                if (encoder.Init(capture.Device(), next_cfg.codec, next_cfg.width, next_cfg.height,
                                 next_cfg.fps, next_cfg.bitrate_kbps, eerr)) {
                    active_cfg = next_cfg;
                    send_video_config(active_cfg.width, active_cfg.height, active_cfg.fps, active_cfg.codec);
                    force_idr.store(true);
                    awaiting_output = true;
                } else {
                    ipc.SendCtrlJson("{\"type\":\"error\",\"message\":\"" + xb::json_escape(eerr) + "\"}");
                }
            }
        }

        if (force_idr.load()) {
            awaiting_output = true;
        }

        auto frame_start = std::chrono::steady_clock::now();
        uint64_t frame_interval_us = 1000000ULL / (active_cfg.fps > 0 ? active_cfg.fps : 60);

        ID3D11Texture2D* bgra_tex = nullptr;
        bool access_lost = false;
        int wait_ms = std::min<int>(static_cast<int>(frame_interval_us / 1000), 5);
        if (wait_ms < 2) wait_ms = 2;

        (void)capture.AcquireFrame(wait_ms, &bgra_tex, access_lost);
        if (access_lost) {
            std::string rerr;
            Sleep(50);
            if (!capture.ReinitDuplication(rerr)) {
                if (rerr.find("E_ACCESSDENIED") != std::string::npos && !host_locked_notified.exchange(true)) {
                    ipc.SendCtrlJson("{\"type\":\"lock_state\",\"locked\":true}");
                }
                Sleep(200);
                continue;
            }
            if (!is_workstation_locked() && host_locked_notified.exchange(false)) {
                ipc.SendCtrlJson("{\"type\":\"lock_state\",\"locked\":false}");
            }
            RECT cur_rect = capture.CurrentOutputRect();
            input_ctrl.SetTargetRect(cur_rect);
            reconfig_encoder.store(true);
            force_idr.store(true);
            awaiting_output = true;
            continue;
        }

        bool cursor_changed = false;
        bool use_client_cursor = client_cursor_mode.load();
        {
            CURSORINFO ci{};
            ci.cbSize = sizeof(ci);
            if (GetCursorInfo(&ci)) {
                bool vis = (ci.flags & CURSOR_SHOWING) != 0;
                if (use_client_cursor) {
                    bool forced = force_cursor_shape.exchange(false);
                    if (forced || vis != last_shape_vis || (vis && ci.hCursor != last_shape_hcursor)) {
                        if (!vis) {
                            ipc.SendCtrlJson("{\"type\":\"cursor_shape\",\"visible\":false}");
                            last_shape_vis = false;
                        } else if (ci.hCursor != last_shape_hcursor || forced) {
                            std::vector<uint8_t> bgra;
                            int hx = 0, hy = 0;
                            if (ci.hCursor && capture.ExtractCursorBgra64(ci.hCursor, bgra, hx, hy) && bgra.size() == 16384) {
                                std::string b64 = base64_encode(bgra.data(), bgra.size());
                                char hdr[160];
                                snprintf(hdr, sizeof(hdr),
                                         "{\"type\":\"cursor_shape\",\"visible\":true,\"w\":64,\"h\":64,\"hotX\":%d,\"hotY\":%d,\"bgra\":\"",
                                         hx, hy);
                                ipc.SendCtrlJson(std::string(hdr) + b64 + "\"}");
                                last_shape_hcursor = ci.hCursor;
                                last_shape_vis = true;
                            }
                        } else {
                            ipc.SendCtrlJson("{\"type\":\"cursor_shape\",\"visible\":true}");
                            last_shape_vis = true;
                        }
                    }
                    if (force_cursor_pos.exchange(false) || vis != last_cur_vis ||
                        ci.ptScreenPos.x != last_cur_x || ci.ptScreenPos.y != last_cur_y) {
                        cursor_pos_dirty = true;
                    }
                    if (cursor_pos_dirty) {
                        int64_t now_cur_ms = now_ms_fn();
                        if ((now_cur_ms - last_abs_mouse_ms.load(std::memory_order_relaxed) >= 55 || !vis) &&
                            (now_cur_ms - last_cursor_pos_send_ms >= 16 || !vis)) {
                            last_cur_vis = vis;
                            last_cur_x = ci.ptScreenPos.x;
                            last_cur_y = ci.ptScreenPos.y;
                            last_cursor_pos_send_ms = now_cur_ms;
                            cursor_pos_dirty = false;
                            RECT out_rect = capture.CurrentOutputRect();
                            double nx = std::clamp((ci.ptScreenPos.x - out_rect.left) /
                                                   double((std::max<LONG>)(1, out_rect.right - out_rect.left - 1)),
                                                   0.0, 1.0);
                            double ny = std::clamp((ci.ptScreenPos.y - out_rect.top) /
                                                   double((std::max<LONG>)(1, out_rect.bottom - out_rect.top - 1)),
                                                   0.0, 1.0);
                            char cbuf[128];
                            snprintf(cbuf, sizeof(cbuf),
                                     "{\"type\":\"cursor\",\"x\":%.5f,\"y\":%.5f,\"v\":%s}",
                                     nx, ny, vis ? "true" : "false");
                            ipc.SendCtrlJson(cbuf);
                        }
                    }
                } else {
                    if (vis != last_cur_vis || (vis && (ci.ptScreenPos.x != last_cur_x || ci.ptScreenPos.y != last_cur_y || ci.hCursor != last_hcursor))) {
                        last_cur_vis = vis;
                        last_cur_x = ci.ptScreenPos.x;
                        last_cur_y = ci.ptScreenPos.y;
                        last_hcursor = ci.hCursor;
                        cursor_changed = true;
                    }
                }
            }
        }

        if (!bgra_tex && capture.HasFrame()) {
            auto since_video_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                frame_start - last_video_tp
            ).count();
            if (cursor_changed || force_idr.load() || awaiting_output || since_video_ms >= 250) {
                bgra_tex = capture.LastBgraTexture();
            }
        }

        bool frame_encoded_this_iter = false;
        if (bgra_tex) {
            if (!use_client_cursor) {
                bgra_tex = capture.CompositeCursorGpu(bgra_tex);
            }
            ID3D11Texture2D* nv12_tex = nullptr;
            if (capture.ConvertBgraToNv12(bgra_tex, active_cfg.width, active_cfg.height, &nv12_tex) && nv12_tex) {
                uint64_t pts_us = static_cast<uint64_t>(
                    std::chrono::duration_cast<std::chrono::microseconds>(frame_start - start_tp).count()
                );
                bool idr = force_idr.exchange(false);
                bool ok = false;
                if (encoder.UsesD3D11Input()) {
                    ok = encoder.EncodeTexture(nv12_tex, pts_us, idr, encoded_frames);
                } else {
                    if (capture.CopyNv12ToCpu(nv12_tex, active_cfg.width, active_cfg.height, cpu_nv12)) {
                        ok = encoder.EncodeCpuNv12(cpu_nv12.data(), cpu_nv12.size(), pts_us, idr, encoded_frames);
                    }
                }
                if (ok) {
                    if (!encoded_frames.empty()) {
                        awaiting_output = false;
                        frame_encoded_this_iter = true;
                    }
                    for (const auto& ef : encoded_frames) {
                        std::vector<uint8_t> pkt(9 + ef.annexb.size());
                        write_be64(pkt.data(), ef.pts_us);
                        pkt[8] = ef.flags;
                        memcpy(pkt.data() + 9, ef.annexb.data(), ef.annexb.size());
                        if (!ipc.SendFrame(xb::ChannelId::VIDEO, pkt.data(), static_cast<uint32_t>(pkt.size()))) {
                            g_quit.store(true);
                            break;
                        }
                        ++video_frames_sent;
                        ++interval_frames;
                        last_video_tp = std::chrono::steady_clock::now();
                    }
                }
            }
        }

        auto now = std::chrono::steady_clock::now();
        auto stats_ms = std::chrono::duration_cast<std::chrono::milliseconds>(now - last_stats_tp).count();
        if (stats_ms >= 2000) {
            double actual_fps = (interval_frames * 1000.0) / static_cast<double>(stats_ms);
            char sbuf[320];
            snprintf(sbuf, sizeof(sbuf),
                     "{\"type\":\"stats\",\"fps\":%.1f,\"video_frames\":%llu,\"audio_frames\":%llu,"
                     "\"bitrate_kbps\":%u,\"hw_encoder\":%s}",
                     actual_fps,
                     static_cast<unsigned long long>(video_frames_sent),
                     static_cast<unsigned long long>(audio_frames_sent.load(std::memory_order_relaxed)),
                     active_cfg.bitrate_kbps,
                     encoder.IsHardware() ? "true" : "false");
            ipc.SendCtrlJson(sbuf);
            last_stats_tp = now;
            interval_frames = 0;
        }

        // Frame pacing
        auto elapsed_us = static_cast<uint64_t>(
            std::chrono::duration_cast<std::chrono::microseconds>(now - frame_start).count()
        );
        if (elapsed_us + 1000 < frame_interval_us) {
            DWORD sleep_ms = static_cast<DWORD>((frame_interval_us - elapsed_us) / 1000);
            if (sleep_ms > 0) {
                if (!frame_encoded_this_iter && input_wake_ev) {
                    WaitForSingleObject(input_wake_ev, sleep_ms);
                } else {
                    Sleep(sleep_ms);
                }
            }
        }
    }

    timeEndPeriod(1);

    privacy.SetEnabled(false);
    display_ctrl.Restore();
    audio.StopCapture();
    audio.RestoreHostMute();
    ipc.Close();
    if (reader.joinable()) reader.join();
    if (input_wake_ev) CloseHandle(input_wake_ev);
    encoder.Shutdown();
    capture.Shutdown();
    CoUninitialize();
    return 0;
}
