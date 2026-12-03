#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <wtsapi32.h>
#include <cstdio>
#include <string>
#include <vector>

static const wchar_t* kUnlockTmpPath = L"C:\\ProgramData\\XiaobaoDesk\\unlock.tmp";
static const wchar_t* kUnlockLogPath = L"C:\\ProgramData\\XiaobaoDesk\\unlock.log";

static void append_unlock_log(const char* msg) {
    HANDLE hLog = CreateFileW(
        kUnlockLogPath,
        FILE_APPEND_DATA,
        FILE_SHARE_READ,
        nullptr,
        OPEN_ALWAYS,
        FILE_ATTRIBUTE_NORMAL,
        nullptr
    );
    if (hLog != INVALID_HANDLE_VALUE) {
        SYSTEMTIME st{};
        GetLocalTime(&st);
        char line[384];
        int n = snprintf(
            line, sizeof(line),
            "[%04d-%02d-%02d %02d:%02d:%02d] %s\r\n",
            st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond, msg
        );
        if (n > 0) {
            DWORD written = 0;
            WriteFile(hLog, line, static_cast<DWORD>(n), &written, nullptr);
        }
        CloseHandle(hLog);
    }
}

static UINT send_key_vk(WORD vk, bool down) {
    INPUT in{};
    in.type = INPUT_KEYBOARD;
    in.ki.wVk = vk;
    in.ki.wScan = static_cast<WORD>(MapVirtualKeyW(vk, MAPVK_VK_TO_VSC));
    in.ki.dwFlags = down ? 0 : KEYEVENTF_KEYUP;
    return SendInput(1, &in, sizeof(INPUT));
}

static UINT tap_vk(WORD vk) {
    UINT c1 = send_key_vk(vk, true);
    Sleep(25);
    UINT c2 = send_key_vk(vk, false);
    return c1 + c2;
}

static void send_unicode_char(wchar_t ch) {
    INPUT ins[2]{};
    ins[0].type = INPUT_KEYBOARD;
    ins[0].ki.wVk = 0;
    ins[0].ki.wScan = ch;
    ins[0].ki.dwFlags = KEYEVENTF_UNICODE;

    ins[1].type = INPUT_KEYBOARD;
    ins[1].ki.wVk = 0;
    ins[1].ki.wScan = ch;
    ins[1].ki.dwFlags = KEYEVENTF_UNICODE | KEYEVENTF_KEYUP;

    SendInput(2, ins, sizeof(INPUT));
}

static void send_char_logon(wchar_t ch) {
    SHORT vks = VkKeyScanW(ch);
    if (vks != -1) {
        BYTE vk = LOBYTE(vks);
        bool needShift = (vks & 0x0100) != 0;
        if (needShift) {
            send_key_vk(VK_SHIFT, true);
            Sleep(10);
        }
        tap_vk(vk);
        if (needShift) {
            Sleep(10);
            send_key_vk(VK_SHIFT, false);
        }
    } else {
        send_unicode_char(ch);
    }
}

static std::string get_input_desktop_name() {
    HDESK hIn = OpenInputDesktop(0, FALSE, DESKTOP_READOBJECTS);
    if (!hIn) return "unknown";
    wchar_t wname[64]{};
    DWORD needed = 0;
    std::string res = "unknown";
    if (GetUserObjectInformationW(hIn, UOI_NAME, wname, sizeof(wname), &needed)) {
        char buf[128]{};
        int len = WideCharToMultiByte(CP_UTF8, 0, wname, -1, buf, sizeof(buf), nullptr, nullptr);
        if (len > 1) res.assign(buf, static_cast<size_t>(len - 1));
    }
    CloseDesktop(hIn);
    return res;
}

static void attach_current_input_desktop() {
    HDESK hIn = OpenInputDesktop(0, FALSE, MAXIMUM_ALLOWED);
    if (hIn) {
        SetThreadDesktop(hIn);
        CloseDesktop(hIn);
    }
}

static std::string read_and_wipe_unlock_file(bool& file_existed) {
    file_existed = false;
    HANDLE hFile = CreateFileW(
        kUnlockTmpPath,
        GENERIC_READ | GENERIC_WRITE,
        0,
        nullptr,
        OPEN_EXISTING,
        FILE_ATTRIBUTE_NORMAL,
        nullptr
    );
    if (hFile == INVALID_HANDLE_VALUE) {
        return "";
    }
    file_existed = true;

    LARGE_INTEGER fsize{};
    std::string out;
    if (GetFileSizeEx(hFile, &fsize) && fsize.QuadPart > 0 && fsize.QuadPart <= 256) {
        out.resize(static_cast<size_t>(fsize.QuadPart));
        DWORD readBytes = 0;
        if (!ReadFile(hFile, &out[0], static_cast<DWORD>(out.size()), &readBytes, nullptr)) {
            out.clear();
        } else {
            out.resize(readBytes);
        }
        LARGE_INTEGER zeroPos{};
        SetFilePointerEx(hFile, zeroPos, nullptr, FILE_BEGIN);
        std::vector<char> zeros(static_cast<size_t>(fsize.QuadPart), 0);
        DWORD written = 0;
        WriteFile(hFile, zeros.data(), static_cast<DWORD>(zeros.size()), &written, nullptr);
        FlushFileBuffers(hFile);
    }
    CloseHandle(hFile);
    DeleteFileW(kUnlockTmpPath);
    return out;
}

static int run_broker() {
    DWORD sessionId = WTSGetActiveConsoleSessionId();
    if (sessionId == 0xFFFFFFFF) {
        append_unlock_log("broker: no active console session");
        return 1;
    }

    HANDLE hToken = nullptr;
    if (!OpenProcessToken(
            GetCurrentProcess(),
            TOKEN_DUPLICATE | TOKEN_ASSIGN_PRIMARY | TOKEN_QUERY | TOKEN_ADJUST_DEFAULT | TOKEN_ADJUST_SESSIONID,
            &hToken)) {
        append_unlock_log("broker: OpenProcessToken failed");
        return 2;
    }

    HANDLE hDup = nullptr;
    BOOL dupOk = DuplicateTokenEx(
        hToken,
        MAXIMUM_ALLOWED,
        nullptr,
        SecurityImpersonation,
        TokenPrimary,
        &hDup
    );
    CloseHandle(hToken);
    if (!dupOk || !hDup) {
        append_unlock_log("broker: DuplicateTokenEx failed");
        return 3;
    }

    if (!SetTokenInformation(hDup, TokenSessionId, &sessionId, sizeof(sessionId))) {
        CloseHandle(hDup);
        append_unlock_log("broker: SetTokenInformation failed");
        return 4;
    }

    wchar_t selfPath[MAX_PATH]{};
    DWORD len = GetModuleFileNameW(nullptr, selfPath, MAX_PATH);
    if (len == 0 || len >= MAX_PATH) {
        CloseHandle(hDup);
        return 5;
    }

    std::wstring cmdLine = L"\"";
    cmdLine += selfPath;
    cmdLine += L"\" --winlogon";
    std::vector<wchar_t> cmdBuf(cmdLine.begin(), cmdLine.end());
    cmdBuf.push_back(L'\0');

    STARTUPINFOW si{};
    si.cb = sizeof(si);
    si.lpDesktop = const_cast<LPWSTR>(L"winsta0\\Default");
    PROCESS_INFORMATION pi{};

    BOOL ok = CreateProcessAsUserW(
        hDup,
        nullptr,
        cmdBuf.data(),
        nullptr,
        nullptr,
        FALSE,
        CREATE_NO_WINDOW,
        nullptr,
        nullptr,
        &si,
        &pi
    );
    CloseHandle(hDup);
    if (!ok) {
        char msg[128];
        snprintf(msg, sizeof(msg), "broker: CreateProcessAsUserW failed err=%lu", GetLastError());
        append_unlock_log(msg);
        return 6;
    }

    WaitForSingleObject(pi.hProcess, 8000);
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return 0;
}

static int run_winlogon() {
    bool fileExisted = false;
    std::string utf8 = read_and_wipe_unlock_file(fileExisted);
    if (!fileExisted) {
        append_unlock_log("winlogon: unlock.tmp missing");
        return 0;
    }

    std::wstring wide;
    if (!utf8.empty()) {
        int wlen = MultiByteToWideChar(CP_UTF8, 0, utf8.data(), static_cast<int>(utf8.size()), nullptr, 0);
        if (wlen > 0) {
            wide.resize(static_cast<size_t>(wlen));
            MultiByteToWideChar(CP_UTF8, 0, utf8.data(), static_cast<int>(utf8.size()), &wide[0], wlen);
        }
        SecureZeroMemory(&utf8[0], utf8.size());
    }

    attach_current_input_desktop();
    std::string desk1 = get_input_desktop_name();

    // Wake monitor & dismiss Win11 LockApp curtain (runs on Default desktop)
    SendMessageTimeoutW(HWND_BROADCAST, WM_SYSCOMMAND, SC_MONITORPOWER, -1, SMTO_ABORTIFHUNG, 200, nullptr);
    INPUT mv{};
    mv.type = INPUT_MOUSE;
    mv.mi.dx = 1;
    mv.mi.dy = 0;
    mv.mi.dwFlags = MOUSEEVENTF_MOVE;
    UINT mvSent = SendInput(1, &mv, sizeof(INPUT));
    Sleep(150);

    UINT spSent = tap_vk(VK_SPACE);
    Sleep(950);

    // Re-attach to whatever desktop is now active (Winlogon after curtain dismissal)
    attach_current_input_desktop();
    std::string desk2 = get_input_desktop_name();
    if (desk2 == "Default") {
        tap_vk(VK_RETURN);
        Sleep(500);
        attach_current_input_desktop();
        desk2 = get_input_desktop_name();
    }

    UINT typedSent = 0;
    if (wide.empty()) {
        typedSent += tap_vk(VK_RETURN);
        Sleep(500);
        if (get_input_desktop_name() == "Winlogon") {
            tap_vk(VK_SPACE);
            Sleep(300);
            tap_vk(VK_RETURN);
            Sleep(300);
        }
    } else {
        if ((GetKeyState(VK_CAPITAL) & 1) != 0) {
            tap_vk(VK_CAPITAL);
            Sleep(30);
        }
        send_key_vk(VK_CONTROL, true);
        Sleep(15);
        tap_vk('A');
        Sleep(15);
        send_key_vk(VK_CONTROL, false);
        Sleep(40);
        tap_vk(VK_BACK);
        Sleep(100);

        for (wchar_t ch : wide) {
            send_char_logon(ch);
            typedSent += 2;
            Sleep(35);
        }
        Sleep(120);
        typedSent += tap_vk(VK_RETURN);
        Sleep(350);
        SecureZeroMemory(&wide[0], wide.size() * sizeof(wchar_t));
    }

    std::string deskAfter = get_input_desktop_name();
    char logMsg[256];
    snprintf(
        logMsg, sizeof(logMsg),
        "winlogon: pw_empty=%s mv=%u sp=%u typed=%u desk=%s->%s->%s",
        wide.empty() ? "true" : "false", mvSent, spSent, typedSent,
        desk1.c_str(), desk2.c_str(), deskAfter.c_str()
    );
    append_unlock_log(logMsg);
    return 0;
}

int wmain(int argc, wchar_t* argv[]) {
    if (argc >= 2) {
        std::wstring arg = argv[1];
        if (arg == L"--broker") {
            return run_broker();
        }
        if (arg == L"--winlogon") {
            return run_winlogon();
        }
    }
    return 0;
}
