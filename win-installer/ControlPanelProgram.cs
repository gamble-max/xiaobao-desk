using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Cryptography.X509Certificates;
using System.Security.Principal;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;
using Microsoft.Win32;

namespace XiaobaoDeskApp
{
    static class NativeMethods
    {
        public const uint DISPLAY_DEVICE_ATTACHED_TO_DESKTOP = 0x00000001;
        public const uint DISPLAY_DEVICE_PRIMARY_DEVICE = 0x00000004;
        public const uint DM_POSITION = 0x00000020;
        public const uint DM_PELSWIDTH = 0x00080000;
        public const uint DM_PELSHEIGHT = 0x00100000;
        public const uint CDS_UPDATEREGISTRY = 0x00000001;
        public const uint CDS_NORESET = 0x10000000;
        public const uint SDC_TOPOLOGY_INTERNAL = 0x00000001;
        public const uint SDC_APPLY = 0x00000080;
        public const uint SWP_NOSIZE = 0x0001;
        public const uint SWP_NOZORDER = 0x0004;
        public const uint SWP_NOACTIVATE = 0x0010;

        [StructLayout(LayoutKind.Sequential)]
        public struct RECT
        {
            public int Left;
            public int Top;
            public int Right;
            public int Bottom;
        }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        public struct DISPLAY_DEVICE
        {
            public int cb;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)]
            public string DeviceName;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)]
            public string DeviceString;
            public uint StateFlags;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)]
            public string DeviceID;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)]
            public string DeviceKey;
        }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        public struct DEVMODEW
        {
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)]
            public string dmDeviceName;
            public ushort dmSpecVersion;
            public ushort dmDriverVersion;
            public ushort dmSize;
            public ushort dmDriverExtra;
            public uint dmFields;
            public int dmPositionX;
            public int dmPositionY;
            public uint dmDisplayOrientation;
            public uint dmDisplayFixedOutput;
            public short dmColor;
            public short dmDuplex;
            public short dmYResolution;
            public short dmTTOption;
            public short dmCollate;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)]
            public string dmFormName;
            public ushort dmLogPixels;
            public uint dmBitsPerPel;
            public uint dmPelsWidth;
            public uint dmPelsHeight;
            public uint dmDisplayFlags;
            public uint dmDisplayFrequency;
            public uint dmICMMethod;
            public uint dmICMIntent;
            public uint dmMediaType;
            public uint dmDitherType;
            public uint dmReserved1;
            public uint dmReserved2;
            public uint dmPanningWidth;
            public uint dmPanningHeight;
        }

        public delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);

        [DllImport("user32.dll")]
        public static extern bool SetProcessDPIAware();

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        public static extern bool EnumDisplayDevicesW(string lpDevice, uint iDevNum, ref DISPLAY_DEVICE lpDisplayDevice, uint dwFlags);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        public static extern int ChangeDisplaySettingsExW(string lpszDeviceName, ref DEVMODEW lpDevMode, IntPtr hwnd, uint dwflags, IntPtr lParam);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        public static extern int ChangeDisplaySettingsExW(string lpszDeviceName, IntPtr lpDevMode, IntPtr hwnd, uint dwflags, IntPtr lParam);

        [DllImport("user32.dll")]
        public static extern int SetDisplayConfig(uint numPathArrayElements, IntPtr pathArray, uint numModeInfoArrayElements, IntPtr modeInfoArray, uint flags);

        [DllImport("user32.dll")]
        public static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);

        [DllImport("user32.dll")]
        public static extern bool IsWindowVisible(IntPtr hWnd);

        [DllImport("user32.dll")]
        public static extern bool IsIconic(IntPtr hWnd);

        [DllImport("user32.dll")]
        public static extern int GetWindowTextLengthW(IntPtr hWnd);

        [DllImport("user32.dll")]
        public static extern bool GetWindowRect(IntPtr hWnd, out RECT lpRect);

        [DllImport("user32.dll")]
        public static extern bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter, int X, int Y, int cx, int cy, uint uFlags);
    }

    static class DisplayHelper
    {
        public static bool IsVirtualDisplayDevice(NativeMethods.DISPLAY_DEVICE dd)
        {
            string desc = dd.DeviceString ?? "";
            string id = dd.DeviceID ?? "";
            return desc.IndexOf("Virtual Display Driver", StringComparison.OrdinalIgnoreCase) >= 0
                || desc.IndexOf("MttVDD", StringComparison.OrdinalIgnoreCase) >= 0
                || id.IndexOf("MttVDD", StringComparison.OrdinalIgnoreCase) >= 0;
        }

        public static bool DetachVirtualDisplays(bool forceInternalTopology)
        {
            return false;
        }

        public static void RescueOffScreenWindows()
        {
        }
    }

    static class Program
    {
        [STAThread]
        static int Main(string[] args)
        {
            bool repairAdmin = false;
            bool startMinimized = false;
            for (int i = 0; i < args.Length; i++)
            {
                if (args[i] == "--repair-admin") repairAdmin = true;
                if (args[i] == "--minimized") startMinimized = true;
            }

            if (repairAdmin)
            {
                return AdminRepair.Run(AppDomain.CurrentDomain.BaseDirectory);
            }

            NativeMethods.SetProcessDPIAware();
            bool createdNew;
            using (var mutex = new Mutex(true, "Local\\XiaobaoDeskControlPanelSingleton", out createdNew))
            {
                if (!createdNew)
                {
                    MessageBox.Show("XiaobaoDesk 已在系统托盘中运行，请双击右下角托盘图标打开控制台。", "XiaobaoDesk", MessageBoxButtons.OK, MessageBoxIcon.Information);
                    return 0;
                }
                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                Application.Run(new ControlPanelForm(startMinimized));
            }
            return 0;
        }
    }

    static class AdminRepair
    {
        public static int Run(string appDir)
        {
            try
            {
                string hubExe = Path.Combine(appDir, "xb-hub.exe");
                string hostExe = Path.Combine(appDir, "xb-host.exe");
                string appExe = Path.Combine(appDir, "XiaobaoDesk.exe");

                RunHidden("netsh", "advfirewall firewall delete rule name=\"XiaobaoDesk-Hub-TCP-21116\"");
                RunHidden("netsh", "advfirewall firewall delete rule name=\"XiaobaoDesk-Hub-UDP-21116\"");
                RunHidden("netsh", "advfirewall firewall delete rule name=\"XiaobaoDesk-Host-TCP-21118\"");
                RunHidden("netsh", "advfirewall firewall delete rule name=\"XiaobaoDesk-Host-UDP-21118\"");
                RunHidden("netsh", "advfirewall firewall delete rule name=\"XiaobaoDesk-Host-TCP\"");
                RunHidden("netsh", "advfirewall firewall delete rule name=\"XiaobaoDesk-Host-UDP\"");

                if (File.Exists(hubExe))
                {
                    RunHidden("netsh", string.Format("advfirewall firewall add rule name=\"XiaobaoDesk-Hub-TCP-21116\" dir=in action=allow protocol=TCP localport=21116 program=\"{0}\" profile=any", hubExe));
                    RunHidden("netsh", string.Format("advfirewall firewall add rule name=\"XiaobaoDesk-Hub-UDP-21116\" dir=in action=allow protocol=UDP localport=21116 program=\"{0}\" profile=any", hubExe));
                }
                if (File.Exists(hostExe))
                {
                    RunHidden("netsh", string.Format("advfirewall firewall add rule name=\"XiaobaoDesk-Host-TCP\" dir=in action=allow protocol=TCP program=\"{0}\" profile=any", hostExe));
                    RunHidden("netsh", string.Format("advfirewall firewall add rule name=\"XiaobaoDesk-Host-UDP\" dir=in action=allow protocol=UDP program=\"{0}\" profile=any", hostExe));
                }

                if (File.Exists(appExe))
                {
                    RunHidden("schtasks", string.Format("/Create /TN \"XiaobaoDesk-App\" /TR \"\\\"{0}\\\" --minimized\" /SC ONLOGON /RL HIGHEST /F", appExe));
                }

                RunHidden("powershell.exe", "-NoProfile -ExecutionPolicy Bypass -Command \"Get-NetAdapter | Where-Object { $_.Status -eq 'Up' -and ($_.InterfaceDescription -notmatch 'Wintun|Clash|Mihomo|Virtual|Hyper-V|VMware|Loopback|sing-box') } | Enable-NetAdapterBinding -ComponentID ms_tcpip6 -ErrorAction SilentlyContinue\"");
                return 0;
            }
            catch (Exception ex)
            {
                File.WriteAllText(Path.Combine(Path.GetTempPath(), "xiaobaodesk-repair-err.txt"), ex.ToString(), new UTF8Encoding(false));
                return 1;
            }
        }

        private static void InstallVirtualDisplayDriver(string appDir)
        {
            string vddSrc = Path.Combine(appDir, "vdd");
            if (!Directory.Exists(vddSrc)) return;

            string targetDir = @"C:\VirtualDisplayDriver";
            string stageDir = Path.Combine(targetDir, "driver");
            Directory.CreateDirectory(targetDir);
            Directory.CreateDirectory(stageDir);

            string settingsSrc = Path.Combine(vddSrc, "vdd_settings.xml");
            string settingsDst = Path.Combine(targetDir, "vdd_settings.xml");
            if (File.Exists(settingsSrc))
            {
                string xml = File.ReadAllText(settingsSrc, Encoding.UTF8);
                xml = Regex.Replace(xml, @"<count>\s*\d+\s*</count>", "<count>1</count>");
                File.WriteAllText(settingsDst, xml, new UTF8Encoding(false));
            }
            else if (File.Exists(settingsDst))
            {
                string xml = File.ReadAllText(settingsDst, Encoding.UTF8);
                xml = Regex.Replace(xml, @"<count>\s*\d+\s*</count>", "<count>1</count>");
                File.WriteAllText(settingsDst, xml, new UTF8Encoding(false));
            }

            using (var key = Registry.LocalMachine.CreateSubKey(@"SOFTWARE\MikeTheTech\VirtualDisplayDriver"))
            {
                if (key != null) key.SetValue("VDDPATH", targetDir, RegistryValueKind.String);
            }

            foreach (string f in Directory.GetFiles(vddSrc))
            {
                File.Copy(f, Path.Combine(stageDir, Path.GetFileName(f)), true);
            }

            string catFile = Path.Combine(stageDir, "mttvdd.cat");
            if (File.Exists(catFile))
            {
                try
                {
                    var cert = X509Certificate.CreateFromSignedFile(catFile);
                    var cert2 = new X509Certificate2(cert);
                    var store = new X509Store(StoreName.TrustedPublisher, StoreLocation.LocalMachine);
                    store.Open(OpenFlags.ReadWrite);
                    if (!store.Certificates.Contains(cert2))
                    {
                        store.Add(cert2);
                    }
                    store.Close();
                }
                catch { }
            }

            string infFile = Path.Combine(stageDir, "MttVDD.inf");
            string nefconc = Path.Combine(stageDir, "nefconc.exe");
            if (File.Exists(infFile) && File.Exists(nefconc))
            {
                int rc = RunHidden(nefconc, string.Format("install \"{0}\" \"Root\\MttVDD\" --no-duplicates --remove-duplicates", infFile));
                if (rc != 0 && rc != 3010)
                {
                    RunHidden("pnputil.exe", string.Format("/add-driver \"{0}\" /install", infFile));
                }
            }
            DisplayHelper.DetachVirtualDisplays(true);
        }

        private static int RunHidden(string fileName, string args)
        {
            var psi = new ProcessStartInfo
            {
                FileName = fileName,
                Arguments = args,
                UseShellExecute = false,
                CreateNoWindow = true,
                WindowStyle = ProcessWindowStyle.Hidden
            };
            using (var p = Process.Start(psi))
            {
                p.WaitForExit(30000);
                return p.ExitCode;
            }
        }
    }

    sealed class ControlPanelForm : Form
    {
        private static readonly Encoding Utf8NoBom = new UTF8Encoding(false);

        private readonly string _appDir;
        private readonly string _cfgDir;
        private readonly string _hostCfgPath;
        private readonly string _hubCfgPath;
        private readonly string _hubFpPath;
        private readonly string _hostFpPath;
        private readonly string _uiCfgPath;
        private readonly string _hostLogPath;
        private readonly string _hubLogPath;
        private readonly string _hostExe;
        private readonly string _hubExe;

        private readonly JavaScriptSerializer _json = new JavaScriptSerializer();
        private readonly object _procLock = new object();
        private Process _hubProc;
        private Process _hostProc;
        private DateTime _hubLastStartUtc = DateTime.MinValue;
        private DateTime _hostLastStartUtc = DateTime.MinValue;
        private int _hubRapidCrashCount;
        private int _hostRapidCrashCount;
        private volatile bool _exiting;
        private bool _userSelectedLocalAddr;

        private readonly NotifyIcon _trayIcon;
        private readonly System.Windows.Forms.Timer _watchdogTimer;

        private RadioButton _rbLocalHub;
        private RadioButton _rbRemoteHub;
        private ComboBox _cbLocalAddrs;
        private TextBox _tbRemoteAddr;
        private TextBox _tbRemoteFp;
        private TextBox _tbRemoteSecret;
        private Button _btnPasteHubStr;

        private PictureBox _pbQrCode;
        private Button _btnToggleAdvanced;
        private Panel _pnlAdvanced;
        private Panel _pnlBottom;
        private bool _advancedExpanded;

        private TextBox _tbMobileAddr;
        private TextBox _tbMobileFp;
        private TextBox _tbPassword;
        private Label _lblStatus;
        private Label _lblWay2Hint;
        private CheckBox _cbAllowRemote;
        private CheckBox _cbEnableTerminal;
        private ToolStripMenuItem _miTrayAllowRemote;
        private ToolStripMenuItem _miTrayTerminal;

        private string _mode = "local_hub";
        private bool _allowRemoteControl = true;
        private bool _enableTerminal = false;
        private bool _syncingUi = false;
        private string _localHubFp = "";
        private string _hostCertFp = "";
        private string _hostPassword = "";
        private string _remoteHubAddr = "";
        private string _remoteHubFp = "";
        private string _remoteHubSecret = "";
        private string _selectedLocalAddr = "";

        public ControlPanelForm(bool startMinimized)
        {
            _appDir = AppDomain.CurrentDomain.BaseDirectory;
            _hostExe = Path.Combine(_appDir, "xb-host.exe");
            _hubExe = Path.Combine(_appDir, "xb-hub.exe");

            _cfgDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".xiaobao-desk");
            Directory.CreateDirectory(_cfgDir);
            LockConfigDirectoryAcl(_cfgDir);
            _hostCfgPath = Path.Combine(_cfgDir, "host.json");
            _hubCfgPath = Path.Combine(_cfgDir, "hub.json");
            _hubFpPath = Path.Combine(_cfgDir, "hub-fingerprint.txt");
            _hostFpPath = Path.Combine(_cfgDir, "host-fingerprint.txt");
            _uiCfgPath = Path.Combine(_cfgDir, "ui-mode.json");
            _hostLogPath = Path.Combine(_cfgDir, "host.log");
            _hubLogPath = Path.Combine(_cfgDir, "hub.log");

            Text = "XiaobaoDesk 电脑端控制台 v2.0.5";
            ClientSize = new Size(700, 500);
            StartPosition = FormStartPosition.CenterScreen;
            FormBorderStyle = FormBorderStyle.FixedDialog;
            MaximizeBox = false;
            Font = new Font("Microsoft YaHei UI", 9.5f);
            BackColor = Color.FromArgb(248, 250, 252);

            ForceSinglePrimaryScreenIfVirtual();
            BuildUi();
            EnsureConfigsInitialized();
            PopulateLocalAddresses(false, true);
            SyncUiFromState();
            RestartServices();

            var menu = new ContextMenuStrip();
            menu.Items.Add("打开控制台", null, (s, e) => ShowMainWindow());
            menu.Items.Add("复制手机一键配对码", null, (s, e) => CopyMobilePairingCode());
            _miTrayAllowRemote = new ToolStripMenuItem("允许被远控") { CheckOnClick = false, Checked = _allowRemoteControl };
            _miTrayAllowRemote.Click += (s, e) =>
            {
                if (_cbAllowRemote != null) _cbAllowRemote.Checked = !_cbAllowRemote.Checked;
            };
            menu.Items.Add(_miTrayAllowRemote);
            _miTrayTerminal = new ToolStripMenuItem("允许远程终端") { CheckOnClick = false, Checked = _enableTerminal };
            _miTrayTerminal.Click += (s, e) =>
            {
                if (_cbEnableTerminal != null) _cbEnableTerminal.Checked = !_cbEnableTerminal.Checked;
            };
            menu.Items.Add(_miTrayTerminal);
            menu.Items.Add("恢复单主屏", null, (s, e) => ForceSinglePrimaryScreenIfVirtual(true));
            menu.Items.Add("导出诊断日志到桌面", null, (s, e) => ExportDiagnosticLog());
            menu.Items.Add("重启后台服务", null, (s, e) => RestartServices());
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("彻底退出 XiaobaoDesk", null, (s, e) => ExitCompletely());

            _trayIcon = new NotifyIcon
            {
                Icon = SystemIcons.Shield,
                Text = "XiaobaoDesk 运行中",
                ContextMenuStrip = menu,
                Visible = true
            };
            _trayIcon.DoubleClick += (s, e) => ShowMainWindow();

            _watchdogTimer = new System.Windows.Forms.Timer { Interval = 2500 };
            _watchdogTimer.Tick += (s, e) => EnsureServicesRunning();
            _watchdogTimer.Start();

            if (startMinimized)
            {
                WindowState = FormWindowState.Minimized;
                ShowInTaskbar = false;
            }
        }

        private void BuildUi()
        {
            var main = new Panel { Dock = DockStyle.Fill };
            Controls.Add(main);

            var lblHeader = new Label
            {
                Text = "XiaobaoDesk v2.0.5 零配置远程桌面与无线副屏控制台",
                Font = new Font("Microsoft YaHei UI", 11.5f, FontStyle.Bold),
                ForeColor = Color.FromArgb(15, 23, 42),
                Location = new Point(18, 12),
                Size = new Size(664, 26)
            };
            main.Controls.Add(lblHeader);

            // Top Card: Left QR + Right Turnkey Pairing
            var pnlCard = new Panel
            {
                Location = new Point(18, 44),
                Size = new Size(664, 276),
                BackColor = Color.White,
                BorderStyle = BorderStyle.FixedSingle
            };
            main.Controls.Add(pnlCard);

            // Left: QR Code
            _pbQrCode = new PictureBox
            {
                Location = new Point(16, 16),
                Size = new Size(210, 210),
                BackColor = Color.White,
                BorderStyle = BorderStyle.FixedSingle,
                SizeMode = PictureBoxSizeMode.CenterImage
            };
            pnlCard.Controls.Add(_pbQrCode);

            var lblQrCaption = new Label
            {
                Text = "手机相机 / App 扫码一键配对",
                Location = new Point(12, 234),
                Size = new Size(218, 24),
                TextAlign = ContentAlignment.MiddleCenter,
                ForeColor = Color.FromArgb(51, 65, 85),
                Font = new Font("Microsoft YaHei UI", 9f, FontStyle.Bold)
            };
            pnlCard.Controls.Add(lblQrCaption);

            // Right: Turnkey LAN + Password + Pairing
            int rx = 246;
            int rw = 402;

            var lblWay1 = new Label
            {
                Text = "方式一（同 Wi-Fi / 局域网）：手机打开 App 自动发现本机，输入密码即连",
                Location = new Point(rx, 16),
                Size = new Size(rw, 38),
                ForeColor = Color.FromArgb(30, 41, 59),
                Font = new Font("Microsoft YaHei UI", 9.5f, FontStyle.Bold)
            };
            pnlCard.Controls.Add(lblWay1);

            var lblPwd = new Label
            {
                Text = "连接密码：",
                Location = new Point(rx, 64),
                Size = new Size(76, 24),
                ForeColor = Color.FromArgb(71, 85, 105)
            };
            pnlCard.Controls.Add(lblPwd);

            _tbPassword = new TextBox
            {
                Location = new Point(rx + 78, 61),
                Size = new Size(146, 26),
                Font = new Font("Consolas", 10f)
            };
            _tbPassword.TextChanged += (s, e) => RefreshQrCodePreview();
            pnlCard.Controls.Add(_tbPassword);

            var btnGen8 = new Button
            {
                Text = "生成易输8位码",
                Location = new Point(rx + 230, 60),
                Size = new Size(106, 28)
            };
            btnGen8.Click += (s, e) => GenerateEasy8Code();
            pnlCard.Controls.Add(btnGen8);

            var btnSavePwd = new Button
            {
                Text = "保存",
                Location = new Point(rx + 342, 60),
                Size = new Size(60, 28)
            };
            btnSavePwd.Click += (s, e) =>
            {
                SaveAndApplyConfig();
                MessageBox.Show("配置已保存并重启生效。", "XiaobaoDesk", MessageBoxButtons.OK, MessageBoxIcon.Information);
            };
            pnlCard.Controls.Add(btnSavePwd);

            var btnCopyPair = new Button
            {
                Text = "复制手机一键配对码",
                Location = new Point(rx, 102),
                Size = new Size(rw, 44),
                BackColor = Color.FromArgb(37, 99, 235),
                ForeColor = Color.White,
                FlatStyle = FlatStyle.Flat,
                Font = new Font("Microsoft YaHei UI", 10.5f, FontStyle.Bold)
            };
            btnCopyPair.Click += (s, e) => CopyMobilePairingCode();
            pnlCard.Controls.Add(btnCopyPair);

            _lblWay2Hint = new Label
            {
                Text = "方式二（跨网 / 远程）：扫描左侧二维码，或复制配对码发到手机 App 粘贴导入。",
                Location = new Point(rx, 154),
                Size = new Size(rw, 36),
                ForeColor = Color.FromArgb(100, 116, 139),
                Font = new Font("Microsoft YaHei UI", 8.5f)
            };
            pnlCard.Controls.Add(_lblWay2Hint);

            // Status Badges
            var badgeGpu = new Label
            {
                Text = "WGC+NVENC",
                Location = new Point(rx, 194),
                Size = new Size(104, 24),
                TextAlign = ContentAlignment.MiddleCenter,
                BackColor = Color.FromArgb(220, 252, 231),
                ForeColor = Color.FromArgb(21, 128, 61),
                Font = new Font("Microsoft YaHei UI", 8.5f, FontStyle.Bold),
                BorderStyle = BorderStyle.FixedSingle
            };
            pnlCard.Controls.Add(badgeGpu);

            var badgeTun = new Label
            {
                Text = "TUN 自动绕过",
                Location = new Point(rx + 114, 194),
                Size = new Size(108, 24),
                TextAlign = ContentAlignment.MiddleCenter,
                BackColor = Color.FromArgb(219, 234, 254),
                ForeColor = Color.FromArgb(29, 78, 216),
                Font = new Font("Microsoft YaHei UI", 8.5f, FontStyle.Bold),
                BorderStyle = BorderStyle.FixedSingle
            };
            pnlCard.Controls.Add(badgeTun);

            _cbAllowRemote = new CheckBox
            {
                Text = "允许被远控",
                Location = new Point(rx, 224),
                Size = new Size(146, 24),
                Checked = true,
                ForeColor = Color.FromArgb(30, 41, 59),
                Font = new Font("Microsoft YaHei UI", 8.5f, FontStyle.Bold)
            };
            _cbAllowRemote.CheckedChanged += (s, e) =>
            {
                if (_syncingUi) return;
                _allowRemoteControl = _cbAllowRemote.Checked;
                if (_miTrayAllowRemote != null) _miTrayAllowRemote.Checked = _allowRemoteControl;
                ApplyConfigFiles();
                RestartServices();
            };
            pnlCard.Controls.Add(_cbAllowRemote);

            _cbEnableTerminal = new CheckBox
            {
                Text = "允许远程终端",
                Location = new Point(rx + 156, 224),
                Size = new Size(180, 24),
                Checked = false,
                ForeColor = Color.FromArgb(30, 41, 59),
                Font = new Font("Microsoft YaHei UI", 8.5f, FontStyle.Bold)
            };
            _cbEnableTerminal.CheckedChanged += (s, e) =>
            {
                if (_syncingUi) return;
                _enableTerminal = _cbEnableTerminal.Checked;
                if (_miTrayTerminal != null) _miTrayTerminal.Checked = _enableTerminal;
                ApplyConfigFiles();
                RestartServices();
            };
            pnlCard.Controls.Add(_cbEnableTerminal);

            var lblHostTip = new Label
            {
                Text = "Host ID: default-host  |  直连端口: 21118  |  中继端口: 21116",
                Location = new Point(rx, 252),
                Size = new Size(rw, 20),
                ForeColor = Color.FromArgb(100, 116, 139),
                Font = new Font("Microsoft YaHei UI", 8f)
            };
            pnlCard.Controls.Add(lblHostTip);

            // Collapsible Toggle Button
            _btnToggleAdvanced = new Button
            {
                Text = "⚙ 展开高级网络与中继服务器设置 ▾",
                Location = new Point(18, 328),
                Size = new Size(664, 30),
                TextAlign = ContentAlignment.MiddleLeft,
                BackColor = Color.FromArgb(241, 245, 249),
                ForeColor = Color.FromArgb(30, 41, 59),
                FlatStyle = FlatStyle.Flat
            };
            _btnToggleAdvanced.Click += (s, e) => SetAdvancedExpanded(!_advancedExpanded);
            main.Controls.Add(_btnToggleAdvanced);

            // Collapsible Advanced Panel
            _pnlAdvanced = new Panel
            {
                Location = new Point(18, 364),
                Size = new Size(664, 254),
                BackColor = Color.White,
                BorderStyle = BorderStyle.FixedSingle,
                Visible = false
            };
            main.Controls.Add(_pnlAdvanced);

            _rbLocalHub = new RadioButton
            {
                Text = "无服务器模式（默认：本机同时运行被控端 + 内置服务端）",
                Location = new Point(14, 12),
                Size = new Size(632, 22),
                Checked = true
            };
            _rbLocalHub.CheckedChanged += (s, e) => { if (_rbLocalHub.Checked) OnModeToggle(true); };
            _pnlAdvanced.Controls.Add(_rbLocalHub);

            _pnlAdvanced.Controls.Add(new Label
            {
                Text = "本机对外地址:",
                Location = new Point(34, 40),
                Size = new Size(98, 22),
                ForeColor = Color.FromArgb(71, 85, 105)
            });

            _cbLocalAddrs = new ComboBox
            {
                Location = new Point(136, 37),
                Size = new Size(418, 26),
                DropDownStyle = ComboBoxStyle.DropDown
            };
            _cbLocalAddrs.SelectionChangeCommitted += (s, e) => { _userSelectedLocalAddr = true; };
            _cbLocalAddrs.TextChanged += (s, e) => { if (_rbLocalHub != null && _rbLocalHub.Checked) UpdateMobilePreview(); };
            _pnlAdvanced.Controls.Add(_cbLocalAddrs);

            var btnRefreshAddr = new Button
            {
                Text = "刷新地址",
                Location = new Point(560, 36),
                Size = new Size(86, 28)
            };
            btnRefreshAddr.Click += (s, e) => RefreshLocalAddresses(true);
            _pnlAdvanced.Controls.Add(btnRefreshAddr);

            _rbRemoteHub = new RadioButton
            {
                Text = "独立服务器模式（接入 Linux 云服务器 xb-hub）",
                Location = new Point(14, 74),
                Size = new Size(420, 22)
            };
            _rbRemoteHub.CheckedChanged += (s, e) => { if (_rbRemoteHub.Checked) OnModeToggle(false); };
            _pnlAdvanced.Controls.Add(_rbRemoteHub);

            _btnPasteHubStr = new Button
            {
                Text = "粘贴 xbhub:// 接入串",
                Location = new Point(466, 71),
                Size = new Size(180, 26)
            };
            _btnPasteHubStr.Click += (s, e) => PasteHubConnectionString();
            _pnlAdvanced.Controls.Add(_btnPasteHubStr);

            _pnlAdvanced.Controls.Add(new Label { Text = "服务器地址", Location = new Point(34, 106), Size = new Size(98, 22) });
            _tbRemoteAddr = new TextBox { Location = new Point(136, 103), Size = new Size(220, 24) };
            _tbRemoteAddr.TextChanged += (s, e) => { if (_rbRemoteHub != null && _rbRemoteHub.Checked) UpdateMobilePreview(); };
            _pnlAdvanced.Controls.Add(_tbRemoteAddr);

            _pnlAdvanced.Controls.Add(new Label { Text = "服务器密钥", Location = new Point(368, 106), Size = new Size(80, 22) });
            _tbRemoteSecret = new TextBox { Location = new Point(452, 103), Size = new Size(194, 24), UseSystemPasswordChar = true };
            _pnlAdvanced.Controls.Add(_tbRemoteSecret);

            _pnlAdvanced.Controls.Add(new Label { Text = "服务器指纹", Location = new Point(34, 136), Size = new Size(98, 22) });
            _tbRemoteFp = new TextBox { Location = new Point(136, 133), Size = new Size(510, 24), Font = new Font("Consolas", 8.5f) };
            _tbRemoteFp.TextChanged += (s, e) => { if (_rbRemoteHub != null && _rbRemoteHub.Checked) UpdateMobilePreview(); };
            _pnlAdvanced.Controls.Add(_tbRemoteFp);

            _pnlAdvanced.Controls.Add(new Label { Text = "当前生效地址", Location = new Point(34, 174), Size = new Size(98, 22), ForeColor = Color.FromArgb(100, 116, 139) });
            _tbMobileAddr = new TextBox { Location = new Point(136, 171), Size = new Size(510, 24), ReadOnly = true, BackColor = Color.FromArgb(248, 250, 252) };
            _pnlAdvanced.Controls.Add(_tbMobileAddr);

            _pnlAdvanced.Controls.Add(new Label { Text = "当前生效指纹", Location = new Point(34, 204), Size = new Size(98, 22), ForeColor = Color.FromArgb(100, 116, 139) });
            _tbMobileFp = new TextBox { Location = new Point(136, 201), Size = new Size(510, 24), ReadOnly = true, BackColor = Color.FromArgb(248, 250, 252), Font = new Font("Consolas", 8.5f) };
            _pnlAdvanced.Controls.Add(_tbMobileFp);

            // Bottom Action Bar
            _pnlBottom = new Panel
            {
                Location = new Point(18, 366),
                Size = new Size(664, 120)
            };
            main.Controls.Add(_pnlBottom);

            _lblStatus = new Label
            {
                Text = "状态检测中...",
                Location = new Point(0, 0),
                Size = new Size(664, 24),
                ForeColor = Color.FromArgb(22, 163, 74),
                Font = new Font("Microsoft YaHei UI", 9.5f, FontStyle.Bold)
            };
            _pnlBottom.Controls.Add(_lblStatus);

            var btnRepair = new Button { Text = "弹窗授权修复防火墙与副屏驱动", Location = new Point(0, 30), Size = new Size(230, 34) };
            btnRepair.Click += (s, e) => RunAdminRepairWithUac();
            _pnlBottom.Controls.Add(btnRepair);

            var btnRestart = new Button { Text = "重启后台服务", Location = new Point(242, 30), Size = new Size(130, 34) };
            btnRestart.Click += (s, e) => RestartServices();
            _pnlBottom.Controls.Add(btnRestart);

            var btnLogs = new Button { Text = "导出诊断日志", Location = new Point(384, 30), Size = new Size(130, 34) };
            btnLogs.Click += (s, e) => ExportDiagnosticLog();
            _pnlBottom.Controls.Add(btnLogs);

            var btnExit = new Button { Text = "彻底退出", Location = new Point(534, 30), Size = new Size(130, 34) };
            btnExit.Click += (s, e) => ExitCompletely();
            _pnlBottom.Controls.Add(btnExit);

            var btnRestorePrimary = new Button
            {
                Text = "一键恢复单主屏（解除虚拟副屏）",
                Location = new Point(0, 74),
                Size = new Size(664, 36),
                BackColor = Color.FromArgb(245, 158, 11),
                ForeColor = Color.FromArgb(15, 23, 42),
                FlatStyle = FlatStyle.Flat,
                Font = new Font("Microsoft YaHei UI", 9.5f, FontStyle.Bold)
            };
            btnRestorePrimary.Click += (s, e) => ForceSinglePrimaryScreenIfVirtual(true);
            _pnlBottom.Controls.Add(btnRestorePrimary);

            SetAdvancedExpanded(false);
        }

        private void SetAdvancedExpanded(bool expanded)
        {
            _advancedExpanded = expanded;
            _pnlAdvanced.Visible = expanded;
            _btnToggleAdvanced.Text = expanded
                ? "⚙ 收起高级网络与中继服务器设置 ▴"
                : "⚙ 展开高级网络与中继服务器设置 ▾";
            int y = _btnToggleAdvanced.Bottom + 8;
            if (expanded)
            {
                _pnlAdvanced.Top = y;
                y = _pnlAdvanced.Bottom + 10;
            }
            _pnlBottom.Top = y;
            ClientSize = new Size(700, _pnlBottom.Bottom + 14);
        }

        private void GenerateEasy8Code()
        {
            const string alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
            var bytes = new byte[8];
            using (var rng = new System.Security.Cryptography.RNGCryptoServiceProvider())
            {
                rng.GetBytes(bytes);
            }
            var chars = new char[8];
            for (int i = 0; i < 8; i++)
            {
                chars[i] = alphabet[bytes[i] % alphabet.Length];
            }
            _tbPassword.Text = new string(chars);
            SaveAndApplyConfig();
        }

        private void EnsureConfigsInitialized()
        {
            if (!File.Exists(_hubCfgPath) && File.Exists(_hubExe))
            {
                RunProcessWait(_hubExe, string.Format("--init-config --config \"{0}\" --log \"{1}\"", _hubCfgPath, _hubLogPath));
            }
            if (!File.Exists(_hostCfgPath) && File.Exists(_hostExe))
            {
                RunProcessWait(_hostExe, string.Format("--init-config --config \"{0}\" --log \"{1}\"", _hostCfgPath, _hostLogPath));
            }
            if (File.Exists(_hubFpPath))
            {
                _localHubFp = File.ReadAllText(_hubFpPath, Encoding.UTF8).Trim();
            }
            if (string.IsNullOrEmpty(_localHubFp) && File.Exists(_hubExe) && File.Exists(_hubCfgPath))
            {
                _localHubFp = RunProcessCapture(_hubExe, string.Format("--config \"{0}\" --print-fingerprint --log \"{1}\"", _hubCfgPath, _hubLogPath)).Trim();
            }
            if (File.Exists(_hostExe) && File.Exists(_hostCfgPath))
            {
                _hostCertFp = RunProcessCapture(_hostExe, string.Format("--config \"{0}\" --print-fingerprint", _hostCfgPath)).Trim();
            }
            if (string.IsNullOrEmpty(_hostCertFp) && File.Exists(_hostFpPath))
            {
                _hostCertFp = File.ReadAllText(_hostFpPath, Encoding.UTF8).Trim();
            }

            if (File.Exists(_uiCfgPath))
            {
                try
                {
                    var ui = _json.Deserialize<Dictionary<string, object>>(File.ReadAllText(_uiCfgPath, Encoding.UTF8));
                    if (ui != null)
                    {
                        if (ui.ContainsKey("mode")) _mode = Convert.ToString(ui["mode"]);
                        if (ui.ContainsKey("selected_local_addr")) _selectedLocalAddr = Convert.ToString(ui["selected_local_addr"]);
                        if (ui.ContainsKey("remote_hub_addr")) _remoteHubAddr = Convert.ToString(ui["remote_hub_addr"]);
                        if (ui.ContainsKey("remote_hub_fp")) _remoteHubFp = Convert.ToString(ui["remote_hub_fp"]);
                        if (ui.ContainsKey("remote_hub_secret")) _remoteHubSecret = Convert.ToString(ui["remote_hub_secret"]);
                        if (ui.ContainsKey("allow_remote_control")) _allowRemoteControl = Convert.ToBoolean(ui["allow_remote_control"]);
                    }
                }
                catch { }
            }

            if (File.Exists(_hostCfgPath))
            {
                try
                {
                    var host = _json.Deserialize<Dictionary<string, object>>(File.ReadAllText(_hostCfgPath, Encoding.UTF8));
                    if (host != null)
                    {
                        if (host.ContainsKey("host_password"))
                        {
                            _hostPassword = Convert.ToString(host["host_password"]);
                        }
                        if (host.ContainsKey("enable_terminal"))
                        {
                            _enableTerminal = Convert.ToBoolean(host["enable_terminal"]);
                        }
                    }
                }
                catch { }
            }

            ApplyConfigFiles();

            if (string.IsNullOrEmpty(_hostCertFp) && File.Exists(_hostExe) && File.Exists(_hostCfgPath))
            {
                _hostCertFp = RunProcessCapture(_hostExe, string.Format("--config \"{0}\" --print-fingerprint", _hostCfgPath)).Trim();
            }
            if (string.IsNullOrEmpty(_hostCertFp) && File.Exists(_hostFpPath))
            {
                _hostCertFp = File.ReadAllText(_hostFpPath, Encoding.UTF8).Trim();
            }
        }

        private void ApplyConfigFiles()
        {
            if (!File.Exists(_hostCfgPath)) return;
            var host = _json.Deserialize<Dictionary<string, object>>(File.ReadAllText(_hostCfgPath, Encoding.UTF8));
            if (host == null) host = new Dictionary<string, object>();

            host["host_id"] = "default-host";
            host["require_totp"] = false;
            host["enable_terminal"] = _enableTerminal;
            host["media_core_path"] = Path.Combine(_appDir, "xb-media-core.exe");
            if (!string.IsNullOrEmpty(_hostPassword))
            {
                host["host_password"] = _hostPassword;
                host["password_salt_hex"] = "";
                host["password_pbkdf2_hex"] = "";
            }

            if (_mode == "remote_hub" && !string.IsNullOrEmpty(_remoteHubAddr))
            {
                host["hub_addr"] = _remoteHubAddr;
                host["hub_cert_sha256"] = _remoteHubFp;
                host["hub_auth_secret"] = _remoteHubSecret;
            }
            else
            {
                host["hub_addr"] = "127.0.0.1:21116";
                host["hub_cert_sha256"] = _localHubFp;
                host["hub_auth_secret"] = _hostPassword;

                if (File.Exists(_hubCfgPath))
                {
                    var hub = _json.Deserialize<Dictionary<string, object>>(File.ReadAllText(_hubCfgPath, Encoding.UTF8));
                    if (hub == null) hub = new Dictionary<string, object>();
                    hub["listen_addr"] = ":21116";
                    hub["auth_secret"] = _hostPassword;
                    File.WriteAllText(_hubCfgPath, _json.Serialize(hub), Utf8NoBom);
                }
            }

            File.WriteAllText(_hostCfgPath, _json.Serialize(host), Utf8NoBom);

            var ui = new Dictionary<string, object>();
            ui["mode"] = _mode;
            ui["selected_local_addr"] = _selectedLocalAddr;
            ui["remote_hub_addr"] = _remoteHubAddr;
            ui["remote_hub_fp"] = _remoteHubFp;
            ui["remote_hub_secret"] = _remoteHubSecret;
            ui["allow_remote_control"] = _allowRemoteControl;
            File.WriteAllText(_uiCfgPath, _json.Serialize(ui), Utf8NoBom);
            LockConfigDirectoryAcl(_cfgDir);
        }

        private static void LockConfigDirectoryAcl(string dirPath)
        {
            try
            {
                if (!Directory.Exists(dirPath)) return;
                var dirInfo = new DirectoryInfo(dirPath);
                var sec = dirInfo.GetAccessControl();
                sec.SetAccessRuleProtection(true, false);
                var existing = sec.GetAccessRules(true, true, typeof(SecurityIdentifier));
                foreach (FileSystemAccessRule rule in existing)
                {
                    sec.RemoveAccessRule(rule);
                }
                var currentUser = WindowsIdentity.GetCurrent().User;
                var systemSid = new SecurityIdentifier(WellKnownSidType.LocalSystemSid, null);
                var flags = InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit;
                if (currentUser != null)
                {
                    sec.AddAccessRule(new FileSystemAccessRule(currentUser, FileSystemRights.FullControl, flags, PropagationFlags.None, AccessControlType.Allow));
                }
                sec.AddAccessRule(new FileSystemAccessRule(systemSid, FileSystemRights.FullControl, flags, PropagationFlags.None, AccessControlType.Allow));
                dirInfo.SetAccessControl(sec);
            }
            catch { }
        }

        private void ForceSinglePrimaryScreenIfVirtual()
        {
            ForceSinglePrimaryScreenIfVirtual(false);
        }

        private void ForceSinglePrimaryScreenIfVirtual(bool showFeedback)
        {
            bool detached = DisplayHelper.DetachVirtualDisplays(showFeedback);
            DisplayHelper.RescueOffScreenWindows();
            if (Visible)
            {
                Rectangle primary = Screen.PrimaryScreen.WorkingArea;
                if (!primary.IntersectsWith(Bounds))
                {
                    Location = new Point(primary.Left + 40, primary.Top + 40);
                }
            }
            if (showFeedback)
            {
                string msg = detached
                    ? "已解除虚拟副屏并恢复单主屏显示，同时将副屏窗口拉回主屏。"
                    : "未检测到活跃的虚拟副屏，已执行单主屏拓扑确认并将屏外窗口拉回主屏。";
                MessageBox.Show(msg, "XiaobaoDesk", MessageBoxButtons.OK, MessageBoxIcon.Information);
            }
        }

        private static readonly string[] ProxyTunKeywords = new string[]
        {
            "mihomo", "clash", "meta", "sing-box", "singbox", "wintun",
            "nekoray", "nekobox", "v2ray", "xray", "hiddify", "karing",
            "flclash", "utun", "outline", "warp"
        };

        private static bool IsTunAdapter(NetworkInterface ni)
        {
            string name = ni.Name ?? "";
            string desc = ni.Description ?? "";
            string combined = name + " " + desc;
            for (int i = 0; i < ProxyTunKeywords.Length; i++)
            {
                if (combined.IndexOf(ProxyTunKeywords[i], StringComparison.OrdinalIgnoreCase) >= 0)
                {
                    return true;
                }
            }
            return false;
        }

        private void PopulateLocalAddresses()
        {
            PopulateLocalAddresses(false, false);
        }

        private void PopulateLocalAddresses(bool forcePickFresh)
        {
            PopulateLocalAddresses(forcePickFresh, false);
        }

        private void PopulateLocalAddresses(bool forcePickFresh, bool allowAutoUpgradeLan)
        {
            _cbLocalAddrs.Items.Clear();
            var ipv6Stable = new List<string>();
            var ipv6Temp = new List<string>();
            var ipv4Public = new List<string>();
            var ipv4Lan = new List<string>();

            try
            {
                foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                        continue;
                    if (IsTunAdapter(ni))
                        continue;
                    foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                    {
                        var ip = ua.Address;
                        if (IPAddress.IsLoopback(ip) || ip.IsIPv6LinkLocal || ip.IsIPv6SiteLocal) continue;
                        if (ip.AddressFamily == AddressFamily.InterNetworkV6)
                        {
                            string s = ip.ToString();
                            int pct = s.IndexOf('%');
                            if (pct > 0) s = s.Substring(0, pct);
                            if (s.StartsWith("fe80", StringComparison.OrdinalIgnoreCase)
                                || s.StartsWith("fdfe", StringComparison.OrdinalIgnoreCase)
                                || s.StartsWith("fd", StringComparison.OrdinalIgnoreCase)
                                || s.StartsWith("fc", StringComparison.OrdinalIgnoreCase)
                                || s.StartsWith("2001:0:", StringComparison.OrdinalIgnoreCase)
                                || s.StartsWith("2001:0000:", StringComparison.OrdinalIgnoreCase))
                                continue;
                            string ep6 = string.Format("[{0}]:21116", s);
                            bool isRand = false;
                            try { isRand = (ua.SuffixOrigin == SuffixOrigin.Random); } catch { }
                            if (isRand)
                            {
                                if (!ipv6Temp.Contains(ep6)) ipv6Temp.Add(ep6);
                            }
                            else
                            {
                                if (!ipv6Stable.Contains(ep6)) ipv6Stable.Add(ep6);
                            }
                        }
                        else if (ip.AddressFamily == AddressFamily.InterNetwork)
                        {
                            string s = ip.ToString();
                            if (s.StartsWith("169.254.") || s.StartsWith("198.18.") || s.StartsWith("198.19.")
                                || s == "172.18.0.1" || s == "172.19.0.1")
                                continue;
                            string ep4 = string.Format("{0}:21116", s);
                            if (IsPrivateLanIpv4String(s))
                            {
                                if (!ipv4Lan.Contains(ep4)) ipv4Lan.Add(ep4);
                            }
                            else
                            {
                                if (!ipv4Public.Contains(ep4)) ipv4Public.Add(ep4);
                            }
                        }
                    }
                }
            }
            catch { }

            foreach (var x in ipv6Stable) _cbLocalAddrs.Items.Add(x);
            foreach (var x in ipv6Temp) _cbLocalAddrs.Items.Add(x);
            foreach (var x in ipv4Public) _cbLocalAddrs.Items.Add(x);
            foreach (var x in ipv4Lan) _cbLocalAddrs.Items.Add(x);

            bool hasPublicCandidate = (ipv6Stable.Count + ipv6Temp.Count + ipv4Public.Count) > 0;
            bool shouldAutoUpgradeLan = allowAutoUpgradeLan && !_userSelectedLocalAddr &&
                hasPublicCandidate && IsPrivateLanIpv4String(ExtractHostPart(_selectedLocalAddr));

            int matchedIndex = -1;
            if (!forcePickFresh && !shouldAutoUpgradeLan && !string.IsNullOrEmpty(_selectedLocalAddr))
            {
                for (int i = 0; i < _cbLocalAddrs.Items.Count; i++)
                {
                    if (string.Equals(Convert.ToString(_cbLocalAddrs.Items[i]), _selectedLocalAddr, StringComparison.OrdinalIgnoreCase))
                    {
                        matchedIndex = i;
                        break;
                    }
                }
            }

            if (matchedIndex >= 0)
            {
                _cbLocalAddrs.SelectedIndex = matchedIndex;
            }
            else if (_cbLocalAddrs.Items.Count > 0)
            {
                _cbLocalAddrs.SelectedIndex = 0;
                _selectedLocalAddr = Convert.ToString(_cbLocalAddrs.Items[0]);
            }
            else
            {
                _selectedLocalAddr = "";
                _cbLocalAddrs.Text = "";
            }
        }

        private void RefreshLocalAddresses(bool notify)
        {
            PopulateLocalAddresses(false, !_userSelectedLocalAddr);
            UpdateMobilePreview();
            if (notify)
            {
                string cur = ExtractRawAddress(_cbLocalAddrs.Text);
                string msg = string.IsNullOrEmpty(cur)
                    ? "未检测到可用本机网卡地址，请检查 Wi-Fi / 以太网连接。"
                    : string.Format("已刷新本机地址（共 {0} 个），当前选用：\n{1}", _cbLocalAddrs.Items.Count, cur);
                MessageBox.Show(msg, "XiaobaoDesk v2.0.5", MessageBoxButtons.OK, MessageBoxIcon.Information);
            }
        }

        private void SyncUiFromState()
        {
            _syncingUi = true;
            _rbLocalHub.Checked = (_mode != "remote_hub");
            _rbRemoteHub.Checked = (_mode == "remote_hub");
            _tbRemoteAddr.Text = _remoteHubAddr;
            _tbRemoteFp.Text = _remoteHubFp;
            _tbRemoteSecret.Text = _remoteHubSecret;
            _tbPassword.Text = _hostPassword;
            if (_cbAllowRemote != null) _cbAllowRemote.Checked = _allowRemoteControl;
            if (_miTrayAllowRemote != null) _miTrayAllowRemote.Checked = _allowRemoteControl;
            if (_cbEnableTerminal != null) _cbEnableTerminal.Checked = _enableTerminal;
            if (_miTrayTerminal != null) _miTrayTerminal.Checked = _enableTerminal;
            _syncingUi = false;
            SetAdvancedExpanded(_mode == "remote_hub");
            OnModeToggle(_mode != "remote_hub");
        }

        private void OnModeToggle(bool isLocal)
        {
            _cbLocalAddrs.Enabled = isLocal;
            _tbRemoteAddr.Enabled = !isLocal;
            _tbRemoteFp.Enabled = !isLocal;
            _tbRemoteSecret.Enabled = !isLocal;
            _btnPasteHubStr.Enabled = !isLocal;
            UpdateMobilePreview();
        }

        private string ExtractRawAddress(string text)
        {
            if (text == null) return "";
            return text.Trim();
        }

        private static string ExtractHostPart(string addr)
        {
            if (string.IsNullOrWhiteSpace(addr)) return "";
            string s = addr.Trim();
            if (s.StartsWith("["))
            {
                int closeIdx = s.IndexOf(']');
                if (closeIdx > 0) return s.Substring(0, closeIdx + 1);
                return s;
            }
            int firstColon = s.IndexOf(':');
            int lastColon = s.LastIndexOf(':');
            if (firstColon > 0 && firstColon == lastColon)
            {
                return s.Substring(0, firstColon);
            }
            return s;
        }

        private static string BuildDirectAddress(string selectedAddr)
        {
            string host = ExtractHostPart(selectedAddr);
            if (string.IsNullOrEmpty(host)) return "";
            return host + ":21118";
        }

        private static bool IsPrivateLanIpv4String(string host)
        {
            if (string.IsNullOrWhiteSpace(host)) return false;
            IPAddress ip;
            if (!IPAddress.TryParse(host.Trim(), out ip) || ip.AddressFamily != AddressFamily.InterNetwork) return false;
            byte[] b = ip.GetAddressBytes();
            return b[0] == 10
                || (b[0] == 172 && b[1] >= 16 && b[1] <= 31)
                || (b[0] == 192 && b[1] == 168);
        }

        private static bool ArePhysicalNicsIpv6Disabled()
        {
            try
            {
                int physCount = 0;
                int ipv6EnabledCount = 0;
                foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != OperationalStatus.Up) continue;
                    if (ni.NetworkInterfaceType != NetworkInterfaceType.Ethernet &&
                        ni.NetworkInterfaceType != NetworkInterfaceType.Wireless80211)
                        continue;
                    if (IsTunAdapter(ni)) continue;
                    string combined = ((ni.Name ?? "") + " " + (ni.Description ?? "")).ToLowerInvariant();
                    if (combined.Contains("hyper-v") || combined.Contains("vethernet") ||
                        combined.Contains("vmware") || combined.Contains("virtualbox") ||
                        combined.Contains("radmin") || combined.Contains("loopback") ||
                        combined.Contains("virtual") || combined.Contains("bluetooth"))
                        continue;
                    physCount++;
                    if (ni.Supports(NetworkInterfaceComponent.IPv6))
                    {
                        ipv6EnabledCount++;
                    }
                }
                return physCount > 0 && ipv6EnabledCount == 0;
            }
            catch
            {
                return false;
            }
        }

        private void UpdateMobilePreview()
        {
            if (_rbLocalHub.Checked)
            {
                _tbMobileAddr.Text = ExtractRawAddress(_cbLocalAddrs.Text);
                _tbMobileFp.Text = _localHubFp;
            }
            else
            {
                _tbMobileAddr.Text = _tbRemoteAddr.Text.Trim();
                _tbMobileFp.Text = _tbRemoteFp.Text.Trim();
            }
            if (_lblWay2Hint != null)
            {
                if (_rbLocalHub.Checked && ArePhysicalNicsIpv6Disabled())
                {
                    _lblWay2Hint.Text = "检测到本机网卡 IPv6 协议已被关闭（可能被代理或系统设置禁用），可点下方「修复」恢复，或检查路由器 IPv6。";
                    _lblWay2Hint.ForeColor = Color.FromArgb(180, 83, 9);
                }
                else if (_rbLocalHub.Checked && IsPrivateLanIpv4String(ExtractHostPart(_tbMobileAddr.Text)))
                {
                    _lblWay2Hint.Text = "提示：当前为局域网内网地址，仅限同 Wi-Fi / 同热点直连；跨网直连需开启路由器公网 IPv6 或配置自建服务端。";
                    _lblWay2Hint.ForeColor = Color.FromArgb(180, 83, 9);
                }
                else
                {
                    _lblWay2Hint.Text = "方式二（跨网 / 远程）：扫描左侧二维码，或复制配对码发到手机 App 粘贴导入。";
                    _lblWay2Hint.ForeColor = Color.FromArgb(100, 116, 139);
                }
            }
            RefreshQrCodePreview();
        }

        private void PasteHubConnectionString()
        {
            string raw = "";
            try { raw = Clipboard.GetText().Trim(); } catch { }
            if (string.IsNullOrEmpty(raw))
            {
                MessageBox.Show("剪贴板为空，请先复制 Linux 服务器安装完成后输出的 xbhub://... 接入串。", "提示", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }
            try
            {
                int idx = raw.IndexOf("xbhub://", StringComparison.OrdinalIgnoreCase);
                string token = (idx >= 0) ? raw.Substring(idx + 8).Trim() : raw;
                int ws = token.IndexOfAny(new char[] { ' ', '\r', '\n', '\t' });
                if (ws > 0) token = token.Substring(0, ws);
                string b64 = token.Replace('-', '+').Replace('_', '/');
                while (b64.Length % 4 != 0) b64 += "=";
                string jsonStr = Encoding.UTF8.GetString(Convert.FromBase64String(b64));
                var obj = _json.Deserialize<Dictionary<string, object>>(jsonStr);
                _tbRemoteAddr.Text = Convert.ToString(obj["addr"]);
                _tbRemoteFp.Text = Convert.ToString(obj["fp"]);
                _tbRemoteSecret.Text = Convert.ToString(obj["secret"]);
                _rbRemoteHub.Checked = true;
                SaveAndApplyConfig();
                MessageBox.Show("已成功解析服务器接入串并切换到独立服务器模式！", "成功", MessageBoxButtons.OK, MessageBoxIcon.Information);
            }
            catch
            {
                MessageBox.Show("未能识别有效的 xbhub:// 接入串，请完整复制服务端输出的那一行。", "解析失败", MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
        }

        private void SaveAndApplyConfig()
        {
            _mode = _rbRemoteHub.Checked ? "remote_hub" : "local_hub";
            _selectedLocalAddr = ExtractRawAddress(_cbLocalAddrs.Text);
            _remoteHubAddr = _tbRemoteAddr.Text.Trim();
            _remoteHubFp = _tbRemoteFp.Text.Trim();
            _remoteHubSecret = _tbRemoteSecret.Text.Trim();
            if (_cbAllowRemote != null)
            {
                _allowRemoteControl = _cbAllowRemote.Checked;
            }
            if (_miTrayAllowRemote != null)
            {
                _miTrayAllowRemote.Checked = _allowRemoteControl;
            }
            if (_cbEnableTerminal != null)
            {
                _enableTerminal = _cbEnableTerminal.Checked;
            }
            if (_miTrayTerminal != null)
            {
                _miTrayTerminal.Checked = _enableTerminal;
            }
            if (!string.IsNullOrWhiteSpace(_tbPassword.Text))
            {
                _hostPassword = _tbPassword.Text.Trim();
            }
            ApplyConfigFiles();
            UpdateMobilePreview();
            RestartServices();
        }

        private string BuildPairingCode(out string errMsg)
        {
            errMsg = null;
            string addr = _tbMobileAddr != null ? _tbMobileAddr.Text.Trim() : "";
            string fp = _tbMobileFp != null ? _tbMobileFp.Text.Trim() : "";
            if (string.IsNullOrEmpty(addr) || string.IsNullOrEmpty(fp))
            {
                errMsg = "服务端裸 IP 或证书指纹为空，请先检查网络地址或粘贴服务器接入串。";
                return null;
            }

            string pwd = (_tbPassword != null && !string.IsNullOrWhiteSpace(_tbPassword.Text))
                ? _tbPassword.Text.Trim()
                : _hostPassword;
            string localSel = _cbLocalAddrs != null ? ExtractRawAddress(_cbLocalAddrs.Text) : _selectedLocalAddr;
            string primaryDirect = BuildDirectAddress(!string.IsNullOrEmpty(localSel) ? localSel : addr);

            var directList = new List<string>();
            if (!string.IsNullOrEmpty(primaryDirect))
            {
                directList.Add(primaryDirect);
            }
            if (_cbLocalAddrs != null)
            {
                if (string.IsNullOrEmpty(primaryDirect) || !primaryDirect.StartsWith("["))
                {
                    for (int i = 0; i < _cbLocalAddrs.Items.Count; i++)
                    {
                        string itemDirect = BuildDirectAddress(Convert.ToString(_cbLocalAddrs.Items[i]));
                        if (!string.IsNullOrEmpty(itemDirect) && itemDirect.StartsWith("[") && !directList.Contains(itemDirect))
                        {
                            directList.Add(itemDirect);
                            break;
                        }
                    }
                }
                if (string.IsNullOrEmpty(primaryDirect) || !IsPrivateLanIpv4String(ExtractHostPart(primaryDirect)))
                {
                    for (int i = 0; i < _cbLocalAddrs.Items.Count; i++)
                    {
                        string itemDirect = BuildDirectAddress(Convert.ToString(_cbLocalAddrs.Items[i]));
                        if (!string.IsNullOrEmpty(itemDirect) && IsPrivateLanIpv4String(ExtractHostPart(itemDirect)) && !directList.Contains(itemDirect))
                        {
                            directList.Add(itemDirect);
                            break;
                        }
                    }
                }
            }

            var profile = new Dictionary<string, object>();
            profile["name"] = Environment.MachineName;
            profile["hubAddress"] = addr;
            profile["hostId"] = "default-host";
            profile["certFingerprint"] = fp;
            if (directList.Count > 0)
            {
                profile["directAddress"] = string.Join(",", directList.ToArray());
            }
            if (!string.IsNullOrEmpty(_hostCertFp))
            {
                profile["hostCertFingerprint"] = _hostCertFp;
            }
            profile["password"] = pwd;
            profile["hubSecret"] = (_mode == "remote_hub") ? _remoteHubSecret : pwd;
            profile["superScreen"] = false;
            profile["resolution"] = "720p";
            profile["fps"] = 30;
            profile["codec"] = "h264";
            profile["bitrateMbps"] = 6;

            string jsonStr = _json.Serialize(profile);
            string b64 = Convert.ToBase64String(Encoding.UTF8.GetBytes(jsonStr)).Replace('+', '-').Replace('/', '_').TrimEnd('=');
            string uri = "xiaobaodesk://import?data=" + b64;
            if (uri.Length > 820 && !string.IsNullOrEmpty(primaryDirect) && directList.Count > 1)
            {
                profile["directAddress"] = primaryDirect;
                jsonStr = _json.Serialize(profile);
                b64 = Convert.ToBase64String(Encoding.UTF8.GetBytes(jsonStr)).Replace('+', '-').Replace('/', '_').TrimEnd('=');
                uri = "xiaobaodesk://import?data=" + b64;
            }
            return uri;
        }

        private void RefreshQrCodePreview()
        {
            if (_pbQrCode == null) return;
            try
            {
                string errMsg;
                string code = BuildPairingCode(out errMsg);
                if (string.IsNullOrEmpty(code))
                {
                    var old = _pbQrCode.Image;
                    _pbQrCode.Image = null;
                    if (old != null) old.Dispose();
                    return;
                }
                var bmp = QrCodeRenderer.RenderToBitmap(code, 210);
                var prev = _pbQrCode.Image;
                _pbQrCode.Image = bmp;
                if (prev != null) prev.Dispose();
            }
            catch { }
        }

        private void CopyMobilePairingCode()
        {
            PopulateLocalAddresses(false, !_userSelectedLocalAddr);
            SaveAndApplyConfig();
            string errMsg;
            string code = BuildPairingCode(out errMsg);
            if (string.IsNullOrEmpty(code))
            {
                MessageBox.Show(errMsg ?? "无法生成配对码。", "提示", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }
            Clipboard.SetText(code);
            MessageBox.Show("已复制手机端一键配对码到剪贴板！\n\n将它发送到手机，打开 XiaobaoDesk App 点击右上角「粘贴配对码」即可一键导入并连接。", "配对码已复制", MessageBoxButtons.OK, MessageBoxIcon.Information);
        }

        private void EnsureServicesRunning()
        {
            if (_exiting) return;
            lock (_procLock)
            {
                if (!_allowRemoteControl)
                {
                    StopProcess(ref _hostProc);
                    StopProcess(ref _hubProc);
                    KillMediaCoreFromAppDir();
                    _hubRapidCrashCount = 0;
                    _hostRapidCrashCount = 0;
                    _lblStatus.ForeColor = Color.FromArgb(180, 83, 9);
                    _lblStatus.Text = "运行状态：已关闭「允许被远控」（远控服务已停止）";
                    return;
                }

                DateTime now = DateTime.UtcNow;

                if (_mode != "remote_hub")
                {
                    if (_hubProc != null && _hubProc.HasExited)
                    {
                        if (_hubLastStartUtc != DateTime.MinValue && (now - _hubLastStartUtc).TotalSeconds < 5.0)
                        {
                            _hubRapidCrashCount++;
                        }
                        else
                        {
                            _hubRapidCrashCount = 0;
                        }
                    }
                    else if (_hubProc != null && _hubLastStartUtc != DateTime.MinValue && (now - _hubLastStartUtc).TotalSeconds >= 5.0)
                    {
                        _hubRapidCrashCount = 0;
                    }

                    if ((_hubProc == null || _hubProc.HasExited) && File.Exists(_hubExe))
                    {
                        _hubProc = StartHiddenProcess(_hubExe, string.Format("--config \"{0}\" --log \"{1}\"", _hubCfgPath, _hubLogPath));
                        _hubLastStartUtc = now;
                    }
                }
                else
                {
                    StopProcess(ref _hubProc);
                    _hubRapidCrashCount = 0;
                }

                if (_hostProc != null && _hostProc.HasExited)
                {
                    if (_hostLastStartUtc != DateTime.MinValue && (now - _hostLastStartUtc).TotalSeconds < 5.0)
                    {
                        _hostRapidCrashCount++;
                    }
                    else
                    {
                        _hostRapidCrashCount = 0;
                    }
                }
                else if (_hostProc != null && _hostLastStartUtc != DateTime.MinValue && (now - _hostLastStartUtc).TotalSeconds >= 5.0)
                {
                    _hostRapidCrashCount = 0;
                }

                if ((_hostProc == null || _hostProc.HasExited) && File.Exists(_hostExe))
                {
                    _hostProc = StartHiddenProcess(_hostExe, string.Format("--config \"{0}\" --log \"{1}\"", _hostCfgPath, _hostLogPath));
                    _hostLastStartUtc = now;
                }

                if (_hubRapidCrashCount >= 2 || _hostRapidCrashCount >= 2)
                {
                    _lblStatus.ForeColor = Color.FromArgb(220, 38, 38);
                    _lblStatus.Text = "运行状态：后台服务连续异常退出，请点击「导出诊断日志」查看原因";
                    return;
                }

                _lblStatus.ForeColor = Color.FromArgb(22, 163, 74);
                string hubState = (_mode == "remote_hub") ? "已切换至独立服务器" : ((_hubProc != null && !_hubProc.HasExited) ? "内置服务端: 运行中" : "内置服务端: 未运行");
                string hostState = (_hostProc != null && !_hostProc.HasExited) ? string.Format("被控端: 运行中 (PID {0})", _hostProc.Id) : "被控端: 未运行";
                _lblStatus.Text = string.Format("运行状态：{0}  |  {1}", hubState, hostState);
            }
        }

        private void RestartServices()
        {
            lock (_procLock)
            {
                StopProcess(ref _hostProc);
                StopProcess(ref _hubProc);
                KillMediaCoreFromAppDir();
            }
            EnsureServicesRunning();
        }

        private void KillMediaCoreFromAppDir()
        {
            try
            {
                foreach (var p in Process.GetProcessesByName("xb-media-core"))
                {
                    try
                    {
                        if (p.MainModule != null && p.MainModule.FileName.StartsWith(_appDir, StringComparison.OrdinalIgnoreCase))
                        {
                            p.Kill();
                        }
                    }
                    catch { }
                }
            }
            catch { }
        }

        private Process StartHiddenProcess(string exe, string args)
        {
            try
            {
                return Process.Start(new ProcessStartInfo
                {
                    FileName = exe,
                    Arguments = args,
                    WorkingDirectory = _appDir,
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    WindowStyle = ProcessWindowStyle.Hidden
                });
            }
            catch { return null; }
        }

        private void StopProcess(ref Process p)
        {
            try
            {
                if (p != null && !p.HasExited)
                {
                    p.Kill();
                    p.WaitForExit(1500);
                }
            }
            catch { }
            p = null;
        }

        private int RunProcessWait(string exe, string args)
        {
            try
            {
                using (var p = Process.Start(new ProcessStartInfo
                {
                    FileName = exe,
                    Arguments = args,
                    WorkingDirectory = _appDir,
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    WindowStyle = ProcessWindowStyle.Hidden
                }))
                {
                    p.WaitForExit(15000);
                    return p.ExitCode;
                }
            }
            catch { return -1; }
        }

        private string RunProcessCapture(string exe, string args)
        {
            try
            {
                using (var p = Process.Start(new ProcessStartInfo
                {
                    FileName = exe,
                    Arguments = args,
                    WorkingDirectory = _appDir,
                    UseShellExecute = false,
                    RedirectStandardOutput = true,
                    CreateNoWindow = true,
                    WindowStyle = ProcessWindowStyle.Hidden
                }))
                {
                    string outStr = p.StandardOutput.ReadToEnd();
                    p.WaitForExit(15000);
                    return outStr ?? "";
                }
            }
            catch { return ""; }
        }

        private void RunAdminRepairWithUac()
        {
            try
            {
                var p = Process.Start(new ProcessStartInfo
                {
                    FileName = Path.Combine(_appDir, "XiaobaoDesk.exe"),
                    Arguments = "--repair-admin",
                    Verb = "runas",
                    UseShellExecute = true
                });
                if (p != null) p.WaitForExit();
                MessageBox.Show("防火墙规则、开机自启与虚拟副屏驱动修复完成！", "完成", MessageBoxButtons.OK, MessageBoxIcon.Information);
            }
            catch (Exception ex)
            {
                MessageBox.Show("未获得管理员授权或执行失败：" + ex.Message, "提示", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
        }

        private void OpenLogs()
        {
            ExportDiagnosticLog();
        }

        private void ExportDiagnosticLog()
        {
            try
            {
                string desktop = Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory);
                string outFile = Path.Combine(desktop, string.Format("XiaobaoDesk-PC-log-{0}.txt", DateTime.Now.ToString("yyyyMMdd-HHmmss")));
                var sb = new StringBuilder();
                sb.AppendLine("===== XiaobaoDesk Windows Diagnostic Report (v2.0.5) =====");
                sb.AppendLine("GeneratedAt: " + DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss"));
                sb.AppendLine("OSVersion: " + Environment.OSVersion.VersionString);
                sb.AppendLine("AppDir: " + _appDir);
                sb.AppendLine("Mode: " + _mode + " | AllowRemote: " + _allowRemoteControl + " | AllowTerminal: " + _enableTerminal);
                sb.AppendLine();

                sb.AppendLine("--- Network Interfaces ---");
                try
                {
                    foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
                    {
                        if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                        var ips = new List<string>();
                        foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                        {
                            if (!IPAddress.IsLoopback(ua.Address) && !ua.Address.IsIPv6LinkLocal)
                            {
                                ips.Add(ua.Address.ToString());
                            }
                        }
                        sb.AppendLine(string.Format("  {0} (TUN={1}, IPv6Enabled={2}): {3}", ni.Name, IsTunAdapter(ni), ni.Supports(NetworkInterfaceComponent.IPv6), string.Join(", ", ips.ToArray())));
                    }
                }
                catch (Exception ex) { sb.AppendLine("  Error: " + ex.Message); }
                sb.AppendLine();

                sb.AppendLine("--- Redacted Host & UI Config ---");
                AppendRedactedJson(sb, _hostCfgPath, new[] { "host_password", "hub_auth_secret", "totp_secret" });
                AppendRedactedJson(sb, _uiCfgPath, new[] { "remote_hub_secret" });
                sb.AppendLine();

                sb.AppendLine("--- Listening Ports (21116 / 21118) ---");
                try
                {
                    string netstat = RunProcessCapture("cmd.exe", "/c netstat -ano | findstr /R \":21116 :21118\"");
                    sb.AppendLine(string.IsNullOrWhiteSpace(netstat) ? "  (none)" : netstat.TrimEnd());
                }
                catch { }
                sb.AppendLine();

                AppendLogTail(sb, "host.log", _hostLogPath, 400);
                AppendLogTail(sb, "hub.log", _hubLogPath, 300);

                File.WriteAllText(outFile, sb.ToString(), new UTF8Encoding(false));
                try
                {
                    Process.Start("explorer.exe", string.Format("/select,\"{0}\"", outFile));
                }
                catch { }
                MessageBox.Show("诊断日志（已自动脱敏密码与密钥）已导出到桌面：\n" + outFile, "XiaobaoDesk v2.0.5", MessageBoxButtons.OK, MessageBoxIcon.Information);
            }
            catch (Exception ex)
            {
                MessageBox.Show("导出日志失败：" + ex.Message, "XiaobaoDesk", MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
        }

        private void AppendRedactedJson(StringBuilder sb, string path, string[] secretKeys)
        {
            sb.AppendLine("[" + Path.GetFileName(path) + "]");
            if (!File.Exists(path))
            {
                sb.AppendLine("  (missing)");
                return;
            }
            try
            {
                var d = _json.Deserialize<Dictionary<string, object>>(File.ReadAllText(path, Encoding.UTF8));
                if (d != null)
                {
                    foreach (var k in secretKeys)
                    {
                        if (d.ContainsKey(k) && !string.IsNullOrEmpty(Convert.ToString(d[k])))
                        {
                            d[k] = "***REDACTED***";
                        }
                    }
                    sb.AppendLine("  " + _json.Serialize(d));
                }
            }
            catch (Exception ex) { sb.AppendLine("  (parse error: " + ex.Message + ")"); }
        }

        private static void AppendLogTail(StringBuilder sb, string label, string path, int maxLines)
        {
            sb.AppendLine("--- " + label + " (tail " + maxLines + ") ---");
            if (!File.Exists(path))
            {
                sb.AppendLine("(missing)");
                sb.AppendLine();
                return;
            }
            try
            {
                var lines = File.ReadAllLines(path, Encoding.UTF8);
                int start = Math.Max(0, lines.Length - maxLines);
                for (int i = start; i < lines.Length; i++)
                {
                    sb.AppendLine(lines[i]);
                }
            }
            catch (Exception ex) { sb.AppendLine("(read error: " + ex.Message + ")"); }
            sb.AppendLine();
        }

        private void ShowMainWindow()
        {
            ShowInTaskbar = true;
            Show();
            WindowState = FormWindowState.Normal;
            Activate();
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            if (!_exiting && e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                Hide();
                ShowInTaskbar = false;
                _trayIcon.ShowBalloonTip(2000, "XiaobaoDesk", "已最小化到右下角托盘继续运行，双击图标可重新打开。", ToolTipIcon.Info);
                return;
            }
            base.OnFormClosing(e);
        }

        private void ExitCompletely()
        {
            _exiting = true;
            _watchdogTimer.Stop();
            lock (_procLock)
            {
                StopProcess(ref _hostProc);
                StopProcess(ref _hubProc);
                KillMediaCoreFromAppDir();
            }
            ForceSinglePrimaryScreenIfVirtual();
            _trayIcon.Visible = false;
            _trayIcon.Dispose();
            Application.Exit();
        }
    }

    static class QrCodeRenderer
    {
        private static readonly int[] ExpTable = new int[512];
        private static readonly int[] LogTable = new int[256];

        // Version 1..20 EC Level L: { totalDataCodewords, g1Count, g1Data, g2Count, g2Data, ecPerBlock }
        private static readonly int[][] VersionSpecL = new int[][]
        {
            null,
            new int[] { 19,  1, 19,  0,  0,  7 },  // V1
            new int[] { 34,  1, 34,  0,  0, 10 },  // V2
            new int[] { 55,  1, 55,  0,  0, 15 },  // V3
            new int[] { 80,  1, 80,  0,  0, 20 },  // V4
            new int[] { 108, 1, 108, 0,  0, 26 },  // V5
            new int[] { 136, 2, 68,  0,  0, 18 },  // V6
            new int[] { 156, 2, 78,  0,  0, 20 },  // V7
            new int[] { 194, 2, 97,  0,  0, 24 },  // V8
            new int[] { 232, 2, 116, 0,  0, 30 },  // V9
            new int[] { 274, 2, 68,  2, 69, 18 },  // V10
            new int[] { 324, 4, 81,  0,  0, 20 },  // V11
            new int[] { 370, 2, 92,  2, 93, 24 },  // V12
            new int[] { 428, 4, 107, 0,  0, 26 },  // V13
            new int[] { 461, 3, 115, 1, 116, 30 }, // V14
            new int[] { 523, 5, 87,  1, 88, 22 },  // V15
            new int[] { 589, 5, 98,  1, 99, 24 },  // V16
            new int[] { 647, 1, 107, 5, 108, 28 }, // V17
            new int[] { 721, 5, 120, 1, 121, 30 }, // V18
            new int[] { 795, 3, 113, 4, 114, 28 }, // V19
            new int[] { 861, 3, 107, 5, 108, 28 }  // V20
        };

        private static readonly int[][] AlignCoords = new int[][]
        {
            null,
            new int[0],
            new int[] { 6, 18 },
            new int[] { 6, 22 },
            new int[] { 6, 26 },
            new int[] { 6, 30 },
            new int[] { 6, 34 },
            new int[] { 6, 22, 38 },
            new int[] { 6, 24, 42 },
            new int[] { 6, 26, 46 },
            new int[] { 6, 28, 50 },
            new int[] { 6, 30, 54 },
            new int[] { 6, 32, 58 },
            new int[] { 6, 34, 62 },
            new int[] { 6, 26, 46, 66 },
            new int[] { 6, 26, 48, 70 },
            new int[] { 6, 26, 50, 74 },
            new int[] { 6, 30, 54, 78 },
            new int[] { 6, 30, 56, 82 },
            new int[] { 6, 30, 58, 86 },
            new int[] { 6, 34, 62, 90 }
        };

        static QrCodeRenderer()
        {
            int x = 1;
            for (int i = 0; i < 255; i++)
            {
                ExpTable[i] = x;
                LogTable[x] = i;
                x <<= 1;
                if ((x & 0x100) != 0) x ^= 0x11D;
            }
            for (int i = 255; i < 512; i++)
            {
                ExpTable[i] = ExpTable[i - 255];
            }
        }

        public static Bitmap RenderToBitmap(string text, int targetSizePx)
        {
            byte[] payload = Encoding.UTF8.GetBytes(text ?? "");
            int version = SelectVersion(payload.Length);
            bool[,] modules = EncodeMatrix(payload, version);
            int n = modules.GetLength(0);
            int quiet = 4;
            int totalModules = n + quiet * 2;
            int scale = Math.Max(1, targetSizePx / totalModules);
            int drawSize = totalModules * scale;
            int offset = Math.Max(0, (targetSizePx - drawSize) / 2);

            var bmp = new Bitmap(targetSizePx, targetSizePx);
            using (var g = Graphics.FromImage(bmp))
            {
                g.Clear(Color.White);
                for (int r = 0; r < n; r++)
                {
                    for (int c = 0; c < n; c++)
                    {
                        if (modules[r, c])
                        {
                            g.FillRectangle(Brushes.Black, offset + (c + quiet) * scale, offset + (r + quiet) * scale, scale, scale);
                        }
                    }
                }
            }
            return bmp;
        }

        private static int SelectVersion(int byteLen)
        {
            for (int v = 1; v <= 20; v++)
            {
                int dataCapBits = VersionSpecL[v][0] * 8;
                int headerBits = (v <= 9) ? 12 : 20;
                if (headerBits + byteLen * 8 <= dataCapBits)
                {
                    return v;
                }
            }
            throw new ArgumentException("Payload exceeds QR Version 20 EC-L capacity.");
        }

        private static bool[,] EncodeMatrix(byte[] payload, int version)
        {
            int[] spec = VersionSpecL[version];
            int totalDataBytes = spec[0];
            var bits = new List<int>(totalDataBytes * 8);

            // Byte mode (0100)
            AppendBits(bits, 0x4, 4);
            AppendBits(bits, payload.Length, (version <= 9) ? 8 : 16);
            for (int i = 0; i < payload.Length; i++)
            {
                AppendBits(bits, payload[i], 8);
            }

            int capBits = totalDataBytes * 8;
            int termBits = Math.Min(4, capBits - bits.Count);
            AppendBits(bits, 0, termBits);
            while (bits.Count % 8 != 0) bits.Add(0);

            byte[] dataBytes = new byte[totalDataBytes];
            int idx = 0;
            for (int i = 0; i + 7 < bits.Count && idx < totalDataBytes; i += 8)
            {
                int b = 0;
                for (int j = 0; j < 8; j++) b = (b << 1) | bits[i + j];
                dataBytes[idx++] = (byte)b;
            }
            bool padToggle = true;
            while (idx < totalDataBytes)
            {
                dataBytes[idx++] = padToggle ? (byte)0xEC : (byte)0x11;
                padToggle = !padToggle;
            }

            byte[] codewords = BuildInterleavedCodewords(dataBytes, spec);

            int size = version * 4 + 17;
            var modules = new bool[size, size];
            var isFunc = new bool[size, size];

            DrawFunctionPatterns(modules, isFunc, version, size);
            PlaceDataBits(modules, isFunc, codewords, size);

            int bestMask = 0;
            int bestPenalty = int.MaxValue;
            for (int mask = 0; mask < 8; mask++)
            {
                ApplyMask(modules, isFunc, mask, size);
                WriteFormatInfo(modules, mask, size);
                int penalty = ComputePenalty(modules, size);
                if (penalty < bestPenalty)
                {
                    bestPenalty = penalty;
                    bestMask = mask;
                }
                ApplyMask(modules, isFunc, mask, size);
            }

            ApplyMask(modules, isFunc, bestMask, size);
            WriteFormatInfo(modules, bestMask, size);
            if (version >= 7)
            {
                WriteVersionInfo(modules, version, size);
            }
            return modules;
        }

        private static void AppendBits(List<int> bits, int val, int len)
        {
            for (int i = len - 1; i >= 0; i--)
            {
                bits.Add((val >> i) & 1);
            }
        }

        private static byte[] BuildInterleavedCodewords(byte[] dataBytes, int[] spec)
        {
            int g1Count = spec[1], g1Data = spec[2];
            int g2Count = spec[3], g2Data = spec[4];
            int ecLen = spec[5];
            int totalBlocks = g1Count + g2Count;

            byte[][] dataBlocks = new byte[totalBlocks][];
            byte[][] ecBlocks = new byte[totalBlocks][];
            byte[] gen = RsGeneratorPoly(ecLen);

            int offset = 0;
            int maxDataLen = 0;
            for (int b = 0; b < totalBlocks; b++)
            {
                int len = (b < g1Count) ? g1Data : g2Data;
                if (len > maxDataLen) maxDataLen = len;
                dataBlocks[b] = new byte[len];
                Array.Copy(dataBytes, offset, dataBlocks[b], 0, len);
                offset += len;
                ecBlocks[b] = RsComputeRemainder(dataBlocks[b], gen, ecLen);
            }

            var result = new List<byte>(dataBytes.Length + totalBlocks * ecLen);
            for (int i = 0; i < maxDataLen; i++)
            {
                for (int b = 0; b < totalBlocks; b++)
                {
                    if (i < dataBlocks[b].Length) result.Add(dataBlocks[b][i]);
                }
            }
            for (int i = 0; i < ecLen; i++)
            {
                for (int b = 0; b < totalBlocks; b++)
                {
                    result.Add(ecBlocks[b][i]);
                }
            }
            return result.ToArray();
        }

        private static int GfMul(int a, int b)
        {
            if (a == 0 || b == 0) return 0;
            return ExpTable[(LogTable[a] + LogTable[b]) % 255];
        }

        private static byte[] RsGeneratorPoly(int degree)
        {
            byte[] poly = new byte[degree];
            poly[degree - 1] = 1;
            int root = 1;
            for (int i = 0; i < degree; i++)
            {
                for (int j = 0; j < degree; j++)
                {
                    poly[j] = (byte)GfMul(poly[j], root);
                    if (j + 1 < degree) poly[j] ^= poly[j + 1];
                }
                root = GfMul(root, 2);
            }
            return poly;
        }

        private static byte[] RsComputeRemainder(byte[] data, byte[] gen, int ecLen)
        {
            byte[] rem = new byte[ecLen];
            for (int i = 0; i < data.Length; i++)
            {
                int factor = data[i] ^ rem[0];
                Array.Copy(rem, 1, rem, 0, ecLen - 1);
                rem[ecLen - 1] = 0;
                for (int j = 0; j < ecLen; j++)
                {
                    rem[j] ^= (byte)GfMul(gen[j], factor);
                }
            }
            return rem;
        }

        private static void DrawFunctionPatterns(bool[,] m, bool[,] f, int version, int size)
        {
            DrawFinderPattern(m, f, 0, 0, size);
            DrawFinderPattern(m, f, 0, size - 7, size);
            DrawFinderPattern(m, f, size - 7, 0, size);

            for (int i = 8; i < size - 8; i++)
            {
                bool dark = (i % 2 == 0);
                m[6, i] = dark; f[6, i] = true;
                m[i, 6] = dark; f[i, 6] = true;
            }

            m[4 * version + 9, 8] = true;
            f[4 * version + 9, 8] = true;

            int[] coords = AlignCoords[version];
            for (int i = 0; i < coords.Length; i++)
            {
                for (int j = 0; j < coords.Length; j++)
                {
                    int r = coords[i];
                    int c = coords[j];
                    if ((r <= 8 && c <= 8) || (r <= 8 && c >= size - 8) || (r >= size - 8 && c <= 8))
                        continue;
                    for (int dr = -2; dr <= 2; dr++)
                    {
                        for (int dc = -2; dc <= 2; dc++)
                        {
                            int dist = Math.Max(Math.Abs(dr), Math.Abs(dc));
                            m[r + dr, c + dc] = (dist != 1);
                            f[r + dr, c + dc] = true;
                        }
                    }
                }
            }

            // Reserve format info areas
            for (int i = 0; i <= 8; i++)
            {
                if (i != 6) { f[8, i] = true; f[i, 8] = true; }
            }
            for (int i = size - 8; i < size; i++)
            {
                f[8, i] = true;
            }
            for (int i = size - 7; i < size; i++)
            {
                f[i, 8] = true;
            }

            // Reserve version info areas
            if (version >= 7)
            {
                for (int i = 0; i < 6; i++)
                {
                    for (int j = 0; j < 3; j++)
                    {
                        f[i, size - 11 + j] = true;
                        f[size - 11 + j, i] = true;
                    }
                }
            }
        }

        private static void DrawFinderPattern(bool[,] m, bool[,] f, int row, int col, int size)
        {
            for (int dr = -1; dr <= 7; dr++)
            {
                for (int dc = -1; dc <= 7; dc++)
                {
                    int r = row + dr;
                    int c = col + dc;
                    if (r < 0 || r >= size || c < 0 || c >= size) continue;
                    int dist = Math.Max(Math.Abs(dr - 3), Math.Abs(dc - 3));
                    m[r, c] = (dist != 2 && dist != 4);
                    f[r, c] = true;
                }
            }
        }

        private static void PlaceDataBits(bool[,] m, bool[,] f, byte[] codewords, int size)
        {
            int bitIdx = 0;
            int totalBits = codewords.Length * 8;
            bool upward = true;

            for (int right = size - 1; right >= 1; right -= 2)
            {
                if (right == 6) right = 5;
                for (int i = 0; i < size; i++)
                {
                    int r = upward ? (size - 1 - i) : i;
                    for (int lr = 0; lr < 2; lr++)
                    {
                        int c = right - lr;
                        if (!f[r, c])
                        {
                            bool bit = false;
                            if (bitIdx < totalBits)
                            {
                                bit = ((codewords[bitIdx >> 3] >> (7 - (bitIdx & 7))) & 1) != 0;
                                bitIdx++;
                            }
                            m[r, c] = bit;
                        }
                    }
                }
                upward = !upward;
            }
        }

        private static void ApplyMask(bool[,] m, bool[,] f, int mask, int size)
        {
            for (int r = 0; r < size; r++)
            {
                for (int c = 0; c < size; c++)
                {
                    if (f[r, c]) continue;
                    bool inv = false;
                    switch (mask)
                    {
                        case 0: inv = ((r + c) % 2 == 0); break;
                        case 1: inv = (r % 2 == 0); break;
                        case 2: inv = (c % 3 == 0); break;
                        case 3: inv = ((r + c) % 3 == 0); break;
                        case 4: inv = (((r / 2) + (c / 3)) % 2 == 0); break;
                        case 5: inv = (((r * c) % 2) + ((r * c) % 3) == 0); break;
                        case 6: inv = ((((r * c) % 2) + ((r * c) % 3)) % 2 == 0); break;
                        case 7: inv = ((((r + c) % 2) + ((r * c) % 3)) % 2 == 0); break;
                    }
                    if (inv) m[r, c] = !m[r, c];
                }
            }
        }

        private static void WriteFormatInfo(bool[,] m, int mask, int size)
        {
            // EC Level L = 01
            int data = (1 << 3) | mask;
            int rem = data;
            for (int i = 0; i < 10; i++) rem = (rem << 1) ^ (((rem >> 9) & 1) * 0x537);
            int bits = ((data << 10) | rem) ^ 0x5412;

            for (int i = 0; i <= 5; i++) m[8, i] = ((bits >> i) & 1) != 0;
            m[8, 7] = ((bits >> 6) & 1) != 0;
            m[8, 8] = ((bits >> 7) & 1) != 0;
            m[7, 8] = ((bits >> 8) & 1) != 0;
            for (int i = 9; i < 15; i++) m[14 - i, 8] = ((bits >> i) & 1) != 0;

            for (int i = 0; i < 8; i++) m[size - 1 - i, 8] = ((bits >> i) & 1) != 0;
            for (int i = 8; i < 15; i++) m[8, size - 15 + i] = ((bits >> i) & 1) != 0;
        }

        private static void WriteVersionInfo(bool[,] m, int version, int size)
        {
            int rem = version;
            for (int i = 0; i < 12; i++) rem = (rem << 1) ^ (((rem >> 11) & 1) * 0x1F25);
            int bits = (version << 12) | rem;
            for (int i = 0; i < 18; i++)
            {
                bool bit = ((bits >> i) & 1) != 0;
                int a = size - 11 + (i % 3);
                int b = i / 3;
                m[a, b] = bit;
                m[b, a] = bit;
            }
        }

        private static int ComputePenalty(bool[,] m, int size)
        {
            int penalty = 0;
            // N1: 5+ consecutive same color in rows and cols
            for (int r = 0; r < size; r++)
            {
                int run = 1;
                for (int c = 1; c < size; c++)
                {
                    if (m[r, c] == m[r, c - 1]) run++;
                    else { if (run >= 5) penalty += 3 + (run - 5); run = 1; }
                }
                if (run >= 5) penalty += 3 + (run - 5);
            }
            for (int c = 0; c < size; c++)
            {
                int run = 1;
                for (int r = 1; r < size; r++)
                {
                    if (m[r, c] == m[r - 1, c]) run++;
                    else { if (run >= 5) penalty += 3 + (run - 5); run = 1; }
                }
                if (run >= 5) penalty += 3 + (run - 5);
            }
            // N2: 2x2 blocks
            for (int r = 0; r < size - 1; r++)
            {
                for (int c = 0; c < size - 1; c++)
                {
                    bool v = m[r, c];
                    if (m[r, c + 1] == v && m[r + 1, c] == v && m[r + 1, c + 1] == v) penalty += 3;
                }
            }
            // N3: finder-like 1:1:3:1:1 patterns
            for (int r = 0; r < size; r++)
            {
                for (int c = 0; c <= size - 11; c++)
                {
                    if (IsN3PatternRow(m, r, c)) penalty += 40;
                }
            }
            for (int c = 0; c < size; c++)
            {
                for (int r = 0; r <= size - 11; r++)
                {
                    if (IsN3PatternCol(m, r, c)) penalty += 40;
                }
            }
            // N4: dark ratio
            int dark = 0;
            for (int r = 0; r < size; r++)
                for (int c = 0; c < size; c++)
                    if (m[r, c]) dark++;
            int total = size * size;
            int k = Math.Abs(dark * 20 - total * 10) / total;
            penalty += k * 10;
            return penalty;
        }

        private static bool IsN3PatternRow(bool[,] m, int r, int c)
        {
            return (m[r, c] && !m[r, c + 1] && m[r, c + 2] && m[r, c + 3] && m[r, c + 4] && !m[r, c + 5] && m[r, c + 6] && !m[r, c + 7] && !m[r, c + 8] && !m[r, c + 9] && !m[r, c + 10])
                || (!m[r, c] && !m[r, c + 1] && !m[r, c + 2] && !m[r, c + 3] && m[r, c + 4] && !m[r, c + 5] && m[r, c + 6] && m[r, c + 7] && m[r, c + 8] && !m[r, c + 9] && m[r, c + 10]);
        }

        private static bool IsN3PatternCol(bool[,] m, int r, int c)
        {
            return (m[r, c] && !m[r + 1, c] && m[r + 2, c] && m[r + 3, c] && m[r + 4, c] && !m[r + 5, c] && m[r + 6, c] && !m[r + 7, c] && !m[r + 8, c] && !m[r + 9, c] && !m[r + 10, c])
                || (!m[r, c] && !m[r + 1, c] && !m[r + 2, c] && !m[r + 3, c] && m[r + 4, c] && !m[r + 5, c] && m[r + 6, c] && m[r + 7, c] && m[r + 8, c] && !m[r + 9, c] && m[r + 10, c]);
        }
    }
}
