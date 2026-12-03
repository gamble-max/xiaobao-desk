# XiaobaoDesk v2.0.0

> 💡 **开箱即用提示：普通用户无需下载或编译仓库源码！**  
> 请直接前往 [Releases](https://github.com/gamble-max/xiaobao-desk/releases/latest) 下载封装好的 **`XiaobaoDesk-Setup.exe`** 与 **`XiaobaoDesk.apk`**，双击即可弹窗授权安装使用。

低延迟 Windows 远程桌面与触控投屏工具（最高 200 FPS / 2K 硬件编码、GPU 原生渲染真 Windows 光标、加密 UDP 亚像素低延迟鼠标、三模触控、电脑分辨率与系统缩放安全切换、一键锁屏解锁、防窥黑屏、内置终端与文件传输）。

**默认全程使用裸 IP + TLS 1.3 证书指纹校验，支持 IPv6 / IPv4 直连打洞与 UPnP，不依赖中继流量即可高帧率低延迟畅连。**

---

## 核心特性与 v2.0.0 重大升级

### 1. v2.0.0 零延迟体验与高帧率串流
- **最高 200 FPS / 2K 硬件编码 + 侧边栏实时限流防抖**：支持 H.264（Level 5.2）/ HEVC 硬件编码，侧边栏与设置页同步切换 `480p`/`720p`/`1080p`/`2K` 清晰度及 `30`–`200` FPS 上限；内置 EWMA 平滑延迟与连续迟滞防抖，偶然波动不降档，超限选项自动置灰保护。
- **GPU 原生渲染真 Windows 光标 + UDP 亚像素直通**：通过 D3D11 着色器直接在视频帧内实时合成系统真 `HCURSOR`（~0.02 ms 零卡顿、无双光标重影），外接鼠标与虚拟触控板经 AES-256-GCM 加密 UDP `:21118` 通道发送亚像素相对位移，支持 `0.5x–3.0x` 实时灵敏度倍率调节。
- **三模触控一键切换**：支持 **触屏鼠控**（单指点击、拖拽框选、双指点击/滚动、长按右键）、**原生触屏** 与 **虚拟触控板**（双指滚动、双击拖拽）快速切换。
- **安全切换电脑原生分辨率与 Windows 系统 DPI 缩放**：侧边栏支持一键 **匹配平板比例**、切换主屏原生分辨率与系统缩放百分比（`CDS_TEST` 预校验且不写入永久注册表，退出串流或断线自动还原），绝不改变多屏拓扑。
- **一键锁屏解锁与隐私黑屏**：提供独立系统桌面解锁辅助 `xb-unlock.exe`（支持锁屏态底部半透明「一键解锁」悬浮按钮与可选退出自动锁屏），隐私黑屏基于 `WDA_EXCLUDEFROMCAPTURE` + 穿透遮罩实现零卡顿且支持 `Ctrl+Alt+Shift+P` 紧急退出。
- **全栈直连打洞 & TUN 零规则绕过**：支持 IPv6 同步 TCP 打洞、IPv4 STUN/Hub 端口反射与 UPnP IGD 自动端口映射，并自动绕过 Clash/Mihomo/Sing-box 虚拟网卡，兼顾 Wi-Fi/蜂窝网络切换自愈。

### 2. 零幽灵副屏 Fail-Safe 设计（Zero-Phantom-Display）
- **默认零虚拟显示器**：`vdd_settings.xml` 默认配置为 `<count>0</count>`，安装/修复驱动后不会常驻幽灵副屏。
- **启动与退出自动清理**：控制台启动时与「彻底退出」时自动执行 `ForceSinglePrimaryScreenIfVirtual()`，通过零尺寸 `ChangeDisplaySettingsExW` + `SetDisplayConfig(SDC_TOPOLOGY_INTERNAL | SDC_APPLY)` 解除残留 `Virtual Display Driver` / `MttVDD` 虚拟屏，并将任何滞留屏外的窗口拉回主屏。
- **一键物理兜底**：控制台界面提供醒目的 **「一键恢复单主屏（解除虚拟副屏）」** 按钮，系统托盘菜单提供 **「恢复单主屏」** 快捷项，随时一秒恢复单主屏。

### 3. 全栈纵深安全防护
- **TLS 1.3 强加密与证书指纹锁定（Cert Pinning）**：全链路强制 TLS 1.3，客户端通过 ECDSA P-256 证书 SHA-256 指纹严格校验服务端与被控端身份，拒绝中间人劫持。
- **HMAC-SHA256 挑战-响应防重放与防爆破**：每次连接下发随机 32 字节 Nonce，采用恒定时间（constant-time）比对校验签名；`xb-hub` 强制 **10 秒握手读写超时**、单 IP **5 次鉴权失败封禁 5 分钟**，并严格限制控制帧（`<= 64 KB`）与中继帧（`<= 8 MB`）大小上限。
- **本地 IPC 令牌鉴权**：`xb-host` 与 `xb-media-core` 之间采用独立 IPC 鉴权令牌隔离。
- **文件传输目录沙盒（Directory Root Jail）**：文件服务严格限制在授权根目录内访问，拦截路径穿越。
- **远程终端默认关闭（Terminal Opt-In）**：ConPTY 远程终端需显式启用，默认不暴露本地 Shell。
- **本地配置与服务端系统加固**：Windows 端自动锁定 `~/.xiaobao-desk` 目录 ACL（禁用继承，仅当前用户与 `SYSTEM` 拥有完全控制权）；Linux `install-hub.sh` 自动配置 `chmod 600` 密钥权限与 `systemd` 沙盒（`NoNewPrivileges=true`、`PrivateTmp=true`、`ProtectSystem=strict`）。

---

## 一、安装包下载

前往 [GitHub Releases 最新版本](https://github.com/gamble-max/xiaobao-desk/releases/latest) 直接下载安装，无需自行编译：

| 端侧 | 下载文件 / 命令 | 说明 |
| :--- | :--- | :--- |
| **Windows 电脑端** | `XiaobaoDesk-Setup.exe` | 双击自动弹窗授权安装，内置「被控端 + 内置服务端 + 无线副屏驱动 + 图形控制台」 |
| **Android 手机端** | `XiaobaoDesk.apk` | 安装到手机，无论无服务器还是独立服务器模式，手机端操作完全一致 |
| **Linux 独立服务端（可选）** | 一键 bash 命令（见下文） | 仅当你选择「独立服务器模式」时在云服务器上执行 |

---

## 二、部署方式选择（按需二选一）

### 方式 A：无服务器模式（默认，电脑同时装被控端 + 内置服务端）

适合不买云服务器的用户：电脑端自身同时运行 **被控端 + 内置服务端**，手机直连电脑的裸 IP（端口 `21116` / `21118`）。

1. 在电脑上双击运行 **`XiaobaoDesk-Setup.exe`**，弹出 Windows 管理员授权确认后点击「是」，一键完成安装与驱动配置并打开控制台。
2. 控制台默认处于 **「无服务器模式」**，会自动列出你电脑可用的裸 IP：
   - **公网 IPv6**（如 `[240e:...]:21116`）：只要电脑和手机都有运营商 IPv6（家用宽带 + 手机 4G/5G 通常默认具备），**无需局域网即可外网直接流量连接**（需光猫/路由器未拦截入站 `21116/21118`）。
   - **公网 IPv4 / 虚拟组网 IP / 局域网 IPv4**（如 `192.168.x.x:21116`）：支持端口映射公网 IP、Tailscale/ZeroTier 组网 IP 或同 Wi-Fi 连接。
3. 点击控制台底部的 **「复制手机一键配对码」** 发给手机即可。

> **为什么无服务器模式能跨网连？** 因为电脑端内置了完整的 `xb-hub` 服务端，不再依赖外部中转；只要手机能访问到你电脑的一个可达裸 IP，就能直接建立加密连接。

---

### 方式 B：独立服务器模式（适合两边都在复杂内网 / 无公网 IPv6 时）

如果你家里宽带既没有公网 IPv6 也没有公网 IPv4 端口映射，只需在任意一台有裸公网 IP 的 Linux 服务器（Ubuntu / Debian / CentOS）上运行一行命令安装服务端：

```bash
curl -fsSL https://raw.githubusercontent.com/gamble-max/xiaobao-desk/main/install-hub.sh | sudo bash
```

1. 脚本会自动下载对应架构（`x86_64` / `arm64`）的 `xb-hub`、放行端口 `21116`、启动 `systemd` 服务，并在最后输出一行 **`xbhub://...`** 接入串。
2. 复制这行 `xbhub://...` 接入串，打开电脑上的 **XiaobaoDesk 控制台**，切换到 **「独立服务器模式」** 并点击 **「粘贴 xbhub:// 接入串」** 即可自动完成切换（自动停掉电脑本地服务端，连向你的云服务器）。
3. 点击控制台的 **「复制手机一键配对码」** 发给手机。

> 如需卸载 Linux 服务端：
> ```bash
> curl -fsSL https://raw.githubusercontent.com/gamble-max/xiaobao-desk/main/uninstall-hub.sh | sudo bash
> ```

---

## 三、手机端连接（两种部署方式操作完全一致）

1. 手机安装 **`XiaobaoDesk.apk`**。
2. 复制电脑控制台生成的 **`xiaobaodesk://import?data=...` 配对码**，打开手机 App 点击右上角 **「粘贴配对码」**（也可点击「+ 新增设备」手动填写 `裸IP:21116`、证书指纹与密码）。
3. 选择 **「镜像模式」** 或 **「无线副屏」**，点击 **「连接并进入桌面」** 即可。

---

## 四、进阶可选：如果你有域名，可以怎么方便操作？

XiaobaoDesk 默认完全基于 **裸 IP + 证书指纹锁定**，不依赖域名。但如果你手头正好有域名，可以带来以下便利：

1. **无服务器模式配合 DDNS**：家用宽带的公网 IPv6 / IPv4 在重启光猫后可能变化。在电脑上用 `ddns-go` 等工具把域名（如 `pc.example.com`）动态解析到家里电脑 IP 后，电脑控制台的「对外连接地址」下拉框直接手动改填 `pc.example.com:21116`，手机端无需每次重新改 IP。
2. **独立服务器模式换机器免重配**：若将来更换云服务器，只需在安装新服务端前指定域名环境变量（或解析新 IP 到同一域名），客户端沿用原域名即可。

---

<details>
<summary>开发者附录：源码目录结构与自行构建说明（普通用户无需操作）</summary>

```text
xiaobao-desk/
├── android/          # Android 客户端源码 (Kotlin, MediaCodec 低延迟硬解)
├── win-host/         # Windows 被控端守护进程 (Go: TLS 1.3 P2P, ConPTY, 文件服务)
├── win-media/        # Windows 媒体核心 (C++: DXGI 采集, MF 硬件编码, MttVDD 副屏, 原生触控)
├── win-installer/    # Windows 图形控制台 (XiaobaoDesk.exe) 与 UAC 一键安装包 (XiaobaoDesk-Setup.exe)
├── hub/              # 信令与 TLS 1.3 中继服务端 (Go 单二进制，同时用于内置模式与 Linux 独立部署)
├── drivers/vdd/      # MttVDD 虚拟显示器驱动包与触控分辨率配置
├── protocol/         # 多路复用二进制帧协议规范 (PROTOCOL.md)
├── scripts/          # 一键封装构建脚本 (build-release.ps1)
└── e2e/              # 端到端集成测试
```

如需本地自行编译封装全套产物，在安装有 Go、VS2022 Build Tools、JDK 17 与 Android SDK 的 Windows 环境下运行：
```powershell
.\scripts\build-release.ps1
```
产物将输出至 `dist/`（`XiaobaoDesk-Setup.exe`、`XiaobaoDesk.apk`、`xb-hub-linux-amd64`、`xb-hub-linux-arm64`）。

</details>
