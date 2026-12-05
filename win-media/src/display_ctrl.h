#pragma once

#include <windows.h>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace xb {

struct DisplayModeInfo {
    uint32_t w = 0;
    uint32_t h = 0;
    uint32_t hz = 0;
};

class DisplayCtrl {
public:
    DisplayCtrl() = default;
    ~DisplayCtrl();

    DisplayCtrl(const DisplayCtrl&) = delete;
    DisplayCtrl& operator=(const DisplayCtrl&) = delete;

    std::string QueryStateJson();
    bool Apply(int req_w, int req_h, int req_scale, bool match_aspect, double aspect, std::string& err);
    bool ApplyRatioClarity(double target_aspect, int target_height, bool restore_orig_ratio,
                           uint32_t& out_w, uint32_t& out_h, std::string& err);
    bool Restore();

private:
    bool queryPrimaryInfoUnlocked(std::wstring& outDevName,
                                  DEVMODEW& outCurDm,
                                  int& outCurScale,
                                  std::vector<DisplayModeInfo>& outModes,
                                  std::vector<int>& outScales);
    bool findPrimaryPathSource(const std::wstring& devName, LUID& outAdapterId, uint32_t& outSourceId);
    bool getDpiScaleRel(const std::wstring& devName, int& minRel, int& curRel, int& maxRel);
    bool setDpiScaleRel(const std::wstring& devName, int scaleRel);

    std::mutex mu_;
    bool modified_ = false;
    bool res_modified_ = false;
    bool dpi_modified_ = false;
    std::wstring orig_dev_;
    DEVMODEW orig_dm_{};
    int orig_scale_ = 0;
};

} // namespace xb
