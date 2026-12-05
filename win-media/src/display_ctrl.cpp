#include "display_ctrl.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <map>
#include <utility>

namespace xb {

namespace {

constexpr int kDpiValues[] = {100, 125, 150, 175, 200, 225, 250, 300, 350, 400, 450, 500};
constexpr int kNumDpiValues = static_cast<int>(sizeof(kDpiValues) / sizeof(kDpiValues[0]));
constexpr int kDpiInfoGet = -3;
constexpr int kDpiInfoSet = -4;

struct XbDpiScaleGetPacket {
    DISPLAYCONFIG_DEVICE_INFO_HEADER header;
    int32_t minScaleRel;
    int32_t curScaleRel;
    int32_t maxScaleRel;
};

struct XbDpiScaleSetPacket {
    DISPLAYCONFIG_DEVICE_INFO_HEADER header;
    int32_t scaleRel;
};

std::vector<DEVMODEW> enumerateRawModes(const std::wstring& devName) {
    std::vector<DEVMODEW> raw;
    for (DWORD i = 0;; ++i) {
        DEVMODEW dm{};
        dm.dmSize = sizeof(dm);
        if (!EnumDisplaySettingsExW(devName.c_str(), i, &dm, 0)) {
            break;
        }
        if (dm.dmBitsPerPel == 32 && dm.dmPelsWidth >= 640 && dm.dmPelsHeight >= 480) {
            raw.push_back(dm);
        }
    }
    return raw;
}

bool pickBestNativeDevMode(const std::wstring& devName, uint32_t targetW, uint32_t targetH,
                           uint32_t preferredHz, DEVMODEW& outDm) {
    auto raw = enumerateRawModes(devName);
    bool found = false;
    int bestScore = -1;
    for (const auto& dm : raw) {
        if (dm.dmPelsWidth != targetW || dm.dmPelsHeight != targetH) continue;
        int score = 0;
        if (preferredHz > 0 && dm.dmDisplayFrequency == preferredHz) {
            score = 100000;
        } else if (dm.dmDisplayFrequency <= 180) {
            score = 50000 + static_cast<int>(dm.dmDisplayFrequency);
        } else {
            score = static_cast<int>(dm.dmDisplayFrequency);
        }
        if (!found || score > bestScore) {
            outDm = dm;
            bestScore = score;
            found = true;
        }
    }
    return found;
}

} // namespace

DisplayCtrl::~DisplayCtrl() {
    Restore();
}

bool DisplayCtrl::findPrimaryPathSource(const std::wstring& devName, LUID& outAdapterId, uint32_t& outSourceId) {
    UINT32 numPaths = 0;
    UINT32 numModes = 0;
    if (GetDisplayConfigBufferSizes(QDC_ONLY_ACTIVE_PATHS, &numPaths, &numModes) != ERROR_SUCCESS || numPaths == 0) {
        return false;
    }
    std::vector<DISPLAYCONFIG_PATH_INFO> paths(numPaths);
    std::vector<DISPLAYCONFIG_MODE_INFO> modes(numModes);
    if (QueryDisplayConfig(QDC_ONLY_ACTIVE_PATHS, &numPaths, paths.data(), &numModes, modes.data(), nullptr) != ERROR_SUCCESS) {
        return false;
    }
    for (UINT32 i = 0; i < numPaths; ++i) {
        DISPLAYCONFIG_SOURCE_DEVICE_NAME srcName{};
        srcName.header.type = DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME;
        srcName.header.size = sizeof(srcName);
        srcName.header.adapterId = paths[i].sourceInfo.adapterId;
        srcName.header.id = paths[i].sourceInfo.id;
        if (DisplayConfigGetDeviceInfo(&srcName.header) == ERROR_SUCCESS) {
            if (_wcsicmp(srcName.viewGdiDeviceName, devName.c_str()) == 0) {
                outAdapterId = paths[i].sourceInfo.adapterId;
                outSourceId = paths[i].sourceInfo.id;
                return true;
            }
        }
    }
    if (numPaths > 0) {
        outAdapterId = paths[0].sourceInfo.adapterId;
        outSourceId = paths[0].sourceInfo.id;
        return true;
    }
    return false;
}

bool DisplayCtrl::getDpiScaleRel(const std::wstring& devName, int& minRel, int& curRel, int& maxRel) {
    LUID adapterId{};
    uint32_t sourceId = 0;
    if (!findPrimaryPathSource(devName, adapterId, sourceId)) {
        return false;
    }
    XbDpiScaleGetPacket pkt{};
    pkt.header.type = static_cast<DISPLAYCONFIG_DEVICE_INFO_TYPE>(kDpiInfoGet);
    pkt.header.size = sizeof(pkt);
    pkt.header.adapterId = adapterId;
    pkt.header.id = sourceId;
    if (DisplayConfigGetDeviceInfo(&pkt.header) != ERROR_SUCCESS) {
        return false;
    }
    minRel = pkt.minScaleRel;
    curRel = pkt.curScaleRel;
    maxRel = pkt.maxScaleRel;
    return true;
}

bool DisplayCtrl::setDpiScaleRel(const std::wstring& devName, int scaleRel) {
    LUID adapterId{};
    uint32_t sourceId = 0;
    if (!findPrimaryPathSource(devName, adapterId, sourceId)) {
        return false;
    }
    XbDpiScaleSetPacket pkt{};
    pkt.header.type = static_cast<DISPLAYCONFIG_DEVICE_INFO_TYPE>(kDpiInfoSet);
    pkt.header.size = sizeof(pkt);
    pkt.header.adapterId = adapterId;
    pkt.header.id = sourceId;
    pkt.scaleRel = scaleRel;
    return DisplayConfigSetDeviceInfo(&pkt.header) == ERROR_SUCCESS;
}

bool DisplayCtrl::queryPrimaryInfoUnlocked(std::wstring& outDevName,
                                           DEVMODEW& outCurDm,
                                           int& outCurScale,
                                           std::vector<DisplayModeInfo>& outModes,
                                           std::vector<int>& outScales) {
    outDevName.clear();
    outModes.clear();
    outScales.clear();
    outCurScale = 100;

    for (DWORD i = 0;; ++i) {
        DISPLAY_DEVICEW dd{};
        dd.cb = sizeof(dd);
        if (!EnumDisplayDevicesW(nullptr, i, &dd, 0)) {
            break;
        }
        if ((dd.StateFlags & DISPLAY_DEVICE_ATTACHED_TO_DESKTOP) &&
            (dd.StateFlags & DISPLAY_DEVICE_PRIMARY_DEVICE)) {
            outDevName = dd.DeviceName;
            break;
        }
    }
    if (outDevName.empty()) {
        return false;
    }

    ZeroMemory(&outCurDm, sizeof(outCurDm));
    outCurDm.dmSize = sizeof(outCurDm);
    if (!EnumDisplaySettingsExW(outDevName.c_str(), ENUM_CURRENT_SETTINGS, &outCurDm, 0)) {
        return false;
    }

    auto raw = enumerateRawModes(outDevName);
    std::map<std::pair<uint32_t, uint32_t>, uint32_t> bestHz;
    for (const auto& dm : raw) {
        auto key = std::make_pair(dm.dmPelsWidth, dm.dmPelsHeight);
        auto it = bestHz.find(key);
        if (it == bestHz.end()) {
            bestHz[key] = dm.dmDisplayFrequency;
        } else {
            if (dm.dmDisplayFrequency == outCurDm.dmDisplayFrequency) {
                it->second = dm.dmDisplayFrequency;
            } else if (it->second != outCurDm.dmDisplayFrequency &&
                       dm.dmDisplayFrequency <= 180 &&
                       (it->second > 180 || dm.dmDisplayFrequency > it->second)) {
                it->second = dm.dmDisplayFrequency;
            }
        }
    }
    for (const auto& kv : bestHz) {
        outModes.push_back(DisplayModeInfo{kv.first.first, kv.first.second, kv.second});
    }
    std::sort(outModes.begin(), outModes.end(), [](const DisplayModeInfo& a, const DisplayModeInfo& b) {
        uint64_t areaA = static_cast<uint64_t>(a.w) * a.h;
        uint64_t areaB = static_cast<uint64_t>(b.w) * b.h;
        if (areaA != areaB) return areaA > areaB;
        return a.w > b.w;
    });

    int minRel = 0, curRel = 0, maxRel = 0;
    if (getDpiScaleRel(outDevName, minRel, curRel, maxRel)) {
        int recIdx = std::clamp(-minRel, 0, kNumDpiValues - 1);
        int curIdx = std::clamp(recIdx + curRel, 0, kNumDpiValues - 1);
        int maxIdx = std::clamp(recIdx + maxRel, 0, kNumDpiValues - 1);
        if (maxIdx < curIdx) maxIdx = curIdx;
        outCurScale = kDpiValues[curIdx];
        for (int idx = 0; idx <= maxIdx; ++idx) {
            outScales.push_back(kDpiValues[idx]);
        }
    } else {
        outScales = {100, 125, 150, 175};
    }
    return true;
}

std::string DisplayCtrl::QueryStateJson() {
    std::lock_guard<std::mutex> lk(mu_);
    std::wstring devName;
    DEVMODEW curDm{};
    int curScale = 100;
    std::vector<DisplayModeInfo> modes;
    std::vector<int> scales;
    if (!queryPrimaryInfoUnlocked(devName, curDm, curScale, modes, scales)) {
        return "{\"type\":\"display_state\",\"width\":0,\"height\":0,\"hz\":0,\"scale\":100,"
               "\"modified\":false,\"orig_width\":0,\"orig_height\":0,\"orig_scale\":100,"
               "\"modes\":[],\"scales\":[]}";
    }

    uint32_t origW = modified_ ? orig_dm_.dmPelsWidth : curDm.dmPelsWidth;
    uint32_t origH = modified_ ? orig_dm_.dmPelsHeight : curDm.dmPelsHeight;
    int origScale = modified_ && orig_scale_ > 0 ? orig_scale_ : curScale;

    std::string out = "{";
    char head[320];
    snprintf(head, sizeof(head),
             "\"type\":\"display_state\",\"width\":%u,\"height\":%u,\"hz\":%u,\"scale\":%d,"
             "\"modified\":%s,\"orig_width\":%u,\"orig_height\":%u,\"orig_scale\":%d,\"modes\":[",
             curDm.dmPelsWidth, curDm.dmPelsHeight, curDm.dmDisplayFrequency, curScale,
             modified_ ? "true" : "false", origW, origH, origScale);
    out += head;
    for (size_t i = 0; i < modes.size(); ++i) {
        if (i > 0) out.push_back(',');
        char mbuf[64];
        snprintf(mbuf, sizeof(mbuf), "{\"w\":%u,\"h\":%u,\"hz\":%u}", modes[i].w, modes[i].h, modes[i].hz);
        out += mbuf;
    }
    out += "],\"scales\":[";
    for (size_t i = 0; i < scales.size(); ++i) {
        if (i > 0) out.push_back(',');
        char sbuf[16];
        snprintf(sbuf, sizeof(sbuf), "%d", scales[i]);
        out += sbuf;
    }
    out += "]}";
    return out;
}

bool DisplayCtrl::Apply(int req_w, int req_h, int req_scale, bool match_aspect, double aspect, std::string& err) {
    std::lock_guard<std::mutex> lk(mu_);
    std::wstring devName;
    DEVMODEW curDm{};
    int curScale = 100;
    std::vector<DisplayModeInfo> modes;
    std::vector<int> scales;
    if (!queryPrimaryInfoUnlocked(devName, curDm, curScale, modes, scales)) {
        err = "Primary display not found";
        return false;
    }

    if (!modified_) {
        orig_dev_ = devName;
        orig_dm_ = curDm;
        orig_scale_ = curScale;
    }

    if (match_aspect && aspect > 0.5 && !modes.empty()) {
        const DisplayModeInfo* best = nullptr;
        double bestDiff = 1e9;
        uint64_t bestArea = 0;
        for (const auto& m : modes) {
            if (m.h == 0) continue;
            double mAspect = static_cast<double>(m.w) / static_cast<double>(m.h);
            double diff = std::fabs(mAspect - aspect);
            uint64_t area = static_cast<uint64_t>(m.w) * m.h;
            if (!best || diff + 0.015 < bestDiff || (std::fabs(diff - bestDiff) <= 0.015 && area > bestArea)) {
                best = &m;
                bestDiff = diff;
                bestArea = area;
            }
        }
        if (best) {
            req_w = static_cast<int>(best->w);
            req_h = static_cast<int>(best->h);
        }
    }

    if (req_w > 0 && req_h > 0 &&
        (req_w != static_cast<int>(curDm.dmPelsWidth) || req_h != static_cast<int>(curDm.dmPelsHeight))) {
        DEVMODEW targetDm{};
        if (!pickBestNativeDevMode(devName, static_cast<uint32_t>(req_w), static_cast<uint32_t>(req_h),
                                   curDm.dmDisplayFrequency, targetDm)) {
            err = "Unsupported resolution on primary display";
            return false;
        }
        targetDm.dmFields = DM_PELSWIDTH | DM_PELSHEIGHT | DM_BITSPERPEL | DM_DISPLAYFREQUENCY;
        LONG testRc = ChangeDisplaySettingsExW(devName.c_str(), &targetDm, nullptr, CDS_TEST, nullptr);
        if (testRc != DISP_CHANGE_SUCCESSFUL) {
            err = "Display mode test rejected by driver";
            return false;
        }
        LONG applyRc = ChangeDisplaySettingsExW(devName.c_str(), &targetDm, nullptr, 0, nullptr);
        if (applyRc != DISP_CHANGE_SUCCESSFUL) {
            err = "Failed to switch display resolution";
            return false;
        }
        modified_ = true;
        res_modified_ = true;
        Sleep(120);
    }

    if (req_scale > 0 && req_scale != curScale) {
        int minRel = 0, curRel = 0, maxRel = 0;
        if (!getDpiScaleRel(devName, minRel, curRel, maxRel)) {
            err = "Display DPI scale API unavailable";
            return false;
        }
        int recIdx = std::clamp(-minRel, 0, kNumDpiValues - 1);
        int maxIdx = std::clamp(recIdx + maxRel, 0, kNumDpiValues - 1);
        int targetIdx = recIdx;
        int bestDist = 100000;
        for (int idx = 0; idx <= maxIdx; ++idx) {
            int dist = std::abs(kDpiValues[idx] - req_scale);
            if (dist < bestDist) {
                bestDist = dist;
                targetIdx = idx;
            }
        }
        int targetRel = targetIdx - recIdx;
        if (!setDpiScaleRel(devName, targetRel)) {
            err = "Failed to update Windows DPI scaling";
            return false;
        }
        modified_ = true;
        dpi_modified_ = true;
    }

    return true;
}

bool DisplayCtrl::ApplyRatioClarity(double target_aspect, int target_height, bool restore_orig_ratio,
                                     uint32_t& out_w, uint32_t& out_h, std::string& err) {
    std::lock_guard<std::mutex> lk(mu_);
    std::wstring devName;
    DEVMODEW curDm{};
    int curScale = 100;
    std::vector<DisplayModeInfo> modes;
    std::vector<int> scales;
    if (!queryPrimaryInfoUnlocked(devName, curDm, curScale, modes, scales)) {
        err = "Primary display not found";
        return false;
    }

    if (!modified_) {
        orig_dev_ = devName;
        orig_dm_ = curDm;
        orig_scale_ = curScale;
    }

    out_w = curDm.dmPelsWidth;
    out_h = curDm.dmPelsHeight;
    if (modes.empty()) {
        return true;
    }

    double effAspect = target_aspect;
    if (restore_orig_ratio && orig_dm_.dmPelsHeight > 0) {
        effAspect = static_cast<double>(orig_dm_.dmPelsWidth) / static_cast<double>(orig_dm_.dmPelsHeight);
    } else if (effAspect <= 0.5 && curDm.dmPelsHeight > 0) {
        effAspect = static_cast<double>(curDm.dmPelsWidth) / static_cast<double>(curDm.dmPelsHeight);
    }

    double minDiff = 1e9;
    for (const auto& m : modes) {
        if (m.h == 0) continue;
        double ma = static_cast<double>(m.w) / static_cast<double>(m.h);
        double d = std::fabs(ma - effAspect);
        if (d < minDiff) {
            minDiff = d;
        }
    }

    std::vector<DisplayModeInfo> candidates;
    for (const auto& m : modes) {
        if (m.h == 0) continue;
        double ma = static_cast<double>(m.w) / static_cast<double>(m.h);
        if (std::fabs(ma - effAspect) <= minDiff + 0.035) {
            candidates.push_back(m);
        }
    }
    if (candidates.empty()) {
        candidates = modes;
    }

    const DisplayModeInfo* best = nullptr;
    if (target_height <= 0) {
        if (restore_orig_ratio) {
            for (const auto& m : candidates) {
                if (m.w == orig_dm_.dmPelsWidth && m.h == orig_dm_.dmPelsHeight) {
                    best = &m;
                    break;
                }
            }
        }
        if (!best) {
            uint64_t bestFitArea = 0;
            for (const auto& m : candidates) {
                if (m.w <= 2560 && m.h <= 1600) {
                    uint64_t area = static_cast<uint64_t>(m.w) * m.h;
                    if (!best || area > bestFitArea || (area == bestFitArea && m.hz > best->hz)) {
                        best = &m;
                        bestFitArea = area;
                    }
                }
            }
        }
        if (!best) {
            uint64_t minArea = UINT64_MAX;
            for (const auto& m : candidates) {
                uint64_t area = static_cast<uint64_t>(m.w) * m.h;
                if (!best || area < minArea || (area == minArea && m.hz > best->hz)) {
                    best = &m;
                    minArea = area;
                }
            }
        }
    } else {
        int bestDist = 1000000;
        for (const auto& m : candidates) {
            int mh = static_cast<int>(m.h);
            int dist = std::abs(mh - target_height);
            bool better = false;
            if (!best || dist < bestDist) {
                better = true;
            } else if (dist == bestDist) {
                bool curGe = (mh >= target_height);
                bool bestGe = (static_cast<int>(best->h) >= target_height);
                if (curGe != bestGe) {
                    better = curGe;
                } else if (m.hz != best->hz) {
                    better = (m.hz > best->hz);
                }
            }
            if (better) {
                best = &m;
                bestDist = dist;
            }
        }
    }

    if (!best) {
        return true;
    }

    if (best->w != curDm.dmPelsWidth || best->h != curDm.dmPelsHeight) {
        DEVMODEW targetDm{};
        if (!pickBestNativeDevMode(devName, best->w, best->h, curDm.dmDisplayFrequency, targetDm)) {
            err = "Unsupported resolution on primary display";
            return false;
        }
        targetDm.dmFields = DM_PELSWIDTH | DM_PELSHEIGHT | DM_BITSPERPEL | DM_DISPLAYFREQUENCY;
        LONG testRc = ChangeDisplaySettingsExW(devName.c_str(), &targetDm, nullptr, CDS_TEST, nullptr);
        if (testRc != DISP_CHANGE_SUCCESSFUL) {
            err = "Display mode test rejected by driver";
            return false;
        }
        LONG applyRc = ChangeDisplaySettingsExW(devName.c_str(), &targetDm, nullptr, 0, nullptr);
        if (applyRc != DISP_CHANGE_SUCCESSFUL) {
            err = "Failed to switch display resolution";
            return false;
        }
        if (best->w == orig_dm_.dmPelsWidth && best->h == orig_dm_.dmPelsHeight) {
            res_modified_ = false;
            modified_ = dpi_modified_;
        } else {
            modified_ = true;
            res_modified_ = true;
        }
        Sleep(120);
    }

    out_w = best->w;
    out_h = best->h;
    return true;
}

bool DisplayCtrl::Restore() {
    std::lock_guard<std::mutex> lk(mu_);
    if (!modified_) {
        return false;
    }
    bool changed = false;
    if (res_modified_ && !orig_dev_.empty()) {
        orig_dm_.dmFields = DM_PELSWIDTH | DM_PELSHEIGHT | DM_BITSPERPEL | DM_DISPLAYFREQUENCY;
        if (ChangeDisplaySettingsExW(orig_dev_.c_str(), &orig_dm_, nullptr, 0, nullptr) == DISP_CHANGE_SUCCESSFUL) {
            changed = true;
        }
        Sleep(120);
    }
    if (dpi_modified_ && orig_scale_ > 0 && !orig_dev_.empty()) {
        int minRel = 0, curRel = 0, maxRel = 0;
        if (getDpiScaleRel(orig_dev_, minRel, curRel, maxRel)) {
            int recIdx = std::clamp(-minRel, 0, kNumDpiValues - 1);
            int maxIdx = std::clamp(recIdx + maxRel, 0, kNumDpiValues - 1);
            int targetIdx = recIdx;
            int bestDist = 100000;
            for (int idx = 0; idx <= maxIdx; ++idx) {
                int dist = std::abs(kDpiValues[idx] - orig_scale_);
                if (dist < bestDist) {
                    bestDist = dist;
                    targetIdx = idx;
                }
            }
            if (setDpiScaleRel(orig_dev_, targetIdx - recIdx)) {
                changed = true;
            }
        }
    }
    modified_ = false;
    res_modified_ = false;
    dpi_modified_ = false;
    return changed;
}

} // namespace xb
