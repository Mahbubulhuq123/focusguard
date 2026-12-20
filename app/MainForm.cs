using System;
using System.Collections;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Globalization;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

namespace FocusGuardApp
{
    // Renders readable muted colors when disabled instead of WinForms' low-contrast dark-on-dark system gray.
    internal sealed class DarkButton : Button
    {
        protected override void OnPaint(PaintEventArgs pevent)
        {
            if (Enabled)
            {
                base.OnPaint(pevent);
                return;
            }
            var g = pevent.Graphics;
            var rect = new Rectangle(0, 0, Width - 1, Height - 1);
            using (var bg = new SolidBrush(Color.FromArgb(24, 34, 52)))
            using (var border = new Pen(Color.FromArgb(51, 65, 85)))
            {
                g.FillRectangle(bg, ClientRectangle);
                g.DrawRectangle(border, rect);
            }
            TextRenderer.DrawText(
                g,
                Text,
                Font,
                ClientRectangle,
                Color.FromArgb(148, 163, 184),
                TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.NoPrefix
            );
        }
    }

    public sealed class MainForm : Form
    {
        [DllImport("dwmapi.dll")]
        private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int attrValue, int attrSize);

        // UI/UX Pro Max Flat Design palette (Dark Slate + Focus Teal + Action Orange + Destructive Red)
        private static readonly Color BgDark = Color.FromArgb(11, 17, 32);
        private static readonly Color CardBg = Color.FromArgb(17, 24, 39);
        private static readonly Color SubBg = Color.FromArgb(15, 23, 42);
        private static readonly Color BorderColor = Color.FromArgb(30, 41, 59);
        private static readonly Color TextPrimary = Color.FromArgb(241, 245, 249);
        private static readonly Color TextMuted = Color.FromArgb(148, 163, 184);
        private static readonly Color Teal = Color.FromArgb(13, 148, 136);
        private static readonly Color TealBright = Color.FromArgb(20, 184, 166);
        private static readonly Color Orange = Color.FromArgb(234, 88, 12);
        private static readonly Color Red = Color.FromArgb(220, 38, 38);

        private static readonly string[] DayNames = { "Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat" };

        private readonly ApiClient _api = new ApiClient("http://127.0.0.1:48291");
        private readonly EventWaitHandle _showEvent;
        private readonly bool _startInTray;
        private readonly bool _tamperRestarted;
        private volatile bool _exiting;
        private bool _syncingUi;
        private Dictionary<string, object> _status;

        private NotifyIcon _trayIcon;
        private System.Windows.Forms.Timer _pollTimer;
        private System.Windows.Forms.Timer _guardTimer;
        private readonly ExtensionGuard _extensionGuard = new ExtensionGuard();
        private readonly AppBlockerGuard _appBlockerGuard = new AppBlockerGuard();
        private int _guardTickCounter;
        private bool _focusActive;
        private string[] _effectiveBlockedApps = new string[0];
        private Dictionary<string, string> _serverAppLabels = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        private string _activeScheduleLabel = "";
        private string _activeEndsAtLabel = "";
        private List<InstalledSoftware> _installedApps = new List<InstalledSoftware>();
        private List<InstalledSoftware> _visibleAppMatches = new List<InstalledSoftware>();
        private string[] _knownExtensionIds = new string[0];
        private Thread _showListenerThread;

        private sealed class TargetSelection
        {
            public bool CustomTargets;
            public List<string> Domains = new List<string>();
            public List<string> Apps = new List<string>();
            public Dictionary<string, string> AppLabels = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);

            public TargetSelection Clone()
            {
                var copy = new TargetSelection();
                copy.CustomTargets = CustomTargets;
                copy.Domains = new List<string>(Domains);
                copy.Apps = new List<string>(Apps);
                copy.AppLabels = new Dictionary<string, string>(AppLabels, StringComparer.OrdinalIgnoreCase);
                return copy;
            }
        }

        // Top bar & navigation
        private Label _lblVersion;
        private Label _lblLockBadge;
        private Button _btnUnlock;
        private Button _btnLock;
        private Label _lblBanner;
        private readonly Dictionary<string, Button> _navButtons = new Dictionary<string, Button>();
        private readonly Dictionary<string, Panel> _views = new Dictionary<string, Panel>();

        // Overview controls
        private Label _lblFocusState;
        private Label _lblFocusSub;
        private Button _btnStopQuick;
        private Label _lblHbBrave;
        private Label _lblHbEdge;
        private Label _lblHbChrome;
        private Label _lblHbNote;
        private Label _lblTamperState;
        private Label _lblTamperSub;
        private Button _btnClearClock;
        private Panel _firstRunCard;
        private Panel _setupHintCard;

        // Lockouts controls (Regular Lockout + Usage-Based Lockouts)
        private Panel _cardReg;
        private RadioButton _radRegNow;
        private RadioButton _radRegSched;
        private Panel _pnlRegNow;
        private Panel _pnlRegSched;
        private Label _lblLockoutNow;
        private NumericUpDown _numRegHours;
        private NumericUpDown _numRegMins;
        private DateTimePicker _dtpRegUntilDate;
        private DateTimePicker _dtpRegUntil;
        private Button _btnStopLockoutTab;
        private TextBox _txtRegSchedName;
        private DateTimePicker _dtpRegSchedStart;
        private DateTimePicker _dtpRegSchedEnd;
        private RadioButton _radRegWeekly;
        private RadioButton _radRegDates;
        private Panel _pnlRegDays;
        private Panel _pnlRegDates;
        private readonly CheckBox[] _chkRegDays = new CheckBox[7];
        private DateTimePicker _dtpRegFromDate;
        private DateTimePicker _dtpRegToDate;
        private CheckBox _chkRegRepeatMonthly;
        private Panel _cardUsage;
        private Label _lblTodayUsage;
        private ListBox _lstUsageRules;
        private Button _btnToggleUsage;
        private Button _btnRemoveUsage;
        private TextBox _txtUsageName;
        private ComboBox _cboUsageScope;
        private NumericUpDown _numUsageLimit;
        private ComboBox _cboUsageWindow;
        private NumericUpDown _numUsageLockMin;
        private RadioButton _radUsageAlways;
        private RadioButton _radUsageWeekly;
        private RadioButton _radUsageDates;
        private Panel _pnlUsageDays;
        private Panel _pnlUsageDates;
        private readonly CheckBox[] _chkUsageDays = new CheckBox[7];
        private DateTimePicker _dtpUsageFromDate;
        private DateTimePicker _dtpUsageToDate;
        private CheckBox _chkUsageRepeatMonthly;
        private Button _btnAddUsage;
        private TargetSelection _regNowTargets = new TargetSelection();
        private Label _lblRegNowSites;
        private TargetSelection _regSchedTargets = new TargetSelection();
        private Label _lblRegSchedSites;
        private TargetSelection _usageTargets = new TargetSelection();
        private Label _lblUsageSites;
        private Button _btnUsageSites;

        // Schedules controls
        private ListBox _lstSchedules;
        private Button _btnToggleSched;
        private Button _btnRemoveSched;
        private TextBox _txtSchedName;
        private RadioButton _radSchedWeekly;
        private RadioButton _radSchedDates;
        private DateTimePicker _dtpSchedStart;
        private DateTimePicker _dtpSchedEnd;
        private Panel _pnlSchedDays;
        private Panel _pnlSchedDates;
        private DateTimePicker _dtpSchedFromDate;
        private DateTimePicker _dtpSchedToDate;
        private CheckBox _chkSchedRepeatMonthly;
        private readonly CheckBox[] _chkDays = new CheckBox[7];
        private TargetSelection _schedTargets = new TargetSelection();
        private Label _lblSchedSites;
        private Button _btnAddSched;
        private Panel _pnlAddSched;

        // Blocked Sites controls
        private ListBox _lstDomains;
        private TextBox _txtDomain;
        private Button _btnAddDomain;
        private Button _btnRemoveDomain;

        // Blocked Software / Apps controls
        private TextBox _txtAppSearch;
        private Button _btnAddApp;
        private Button _btnRefreshApps;
        private Label _lblAppSearchHint;
        private ListBox _lstAppMatches;
        private ListBox _lstBlockedApps;
        private Button _btnRemoveApp;

        // YouTube controls
        private CheckBox _chkYtEdu;
        private CheckBox _chkYtSearch;
        private CheckBox _chkYtHideNonWhite;
        private CheckBox _chkYtComments;
        private TextBox _txtYtFilter;
        private TextBox _txtYtInput;
        private Button _btnYtAddWhite;
        private Button _btnYtAddBlock;
        private Button _btnYtImportScan;
        private Label _lblYtWhiteTitle;
        private ListBox _lstYtWhite;
        private Button _btnYtRemoveWhite;
        private ListBox _lstYtBlock;
        private Button _btnYtRemoveBlock;
        private List<Dictionary<string, object>> _visibleWhiteChannels = new List<Dictionary<string, object>>();
        private List<Dictionary<string, object>> _visibleBlockChannels = new List<Dictionary<string, object>>();

        // Shield & System controls
        private Label _lblUpdateInfo;
        private Button _btnSelfUpdate;
        private Button _btnCheckUpdate;
        private string _latestUpdateUrl = "";
        private string _shownUpdateError = "";
        private Label _lblShieldInfo;
        private Button _btnShieldLock;
        private Panel _cardPartner;
        private Label _lblPartnerState;
        private Label _lblPartnerSub;
        private Button _btnEnableProtection;
        private Button _btnCancelEnableFlow;
        private Button _btnDisableProtection;
        private Panel _pnlModeTabs;
        private Button _btnModePassword;
        private Button _btnModeTelegram;
        private Button _btnModeEmail;
        private Panel _pnlModePassword;
        private Label _lblEnableMasterPass;
        private TextBox _txtEnableMasterPass;
        private Button _btnActivateMasterPass;
        private Button _btnSwitchToPassword;
        private bool _protectionEnabled;
        private bool _enablingProtectionFlow;
        private Panel _pnlPartnerSetup;
        private Panel _pnlTgManaged;
        private Panel _pnlTgCustom;
        private CheckBox _chkTgCustom;
        private Label _lblTgRelayNote;
        private TextBox _txtTgInviteLink;
        private Button _btnTgGenLink;
        private Button _btnTgCopyLink;
        private Button _btnTgCheckPair;
        private string _pendingTgPairCode = "";
        private TextBox _txtBotToken;
        private TextBox _txtPartnerName;
        private TextBox _txtChatId;
        private Button _btnDetectChat;
        private Button _btnPartnerEnable;
        private Panel _pnlEmailSetup;
        private Panel _pnlEmailManaged;
        private Panel _pnlEmailCustom;
        private CheckBox _chkEmailCustom;
        private Label _lblEmailRelayNote;
        private TextBox _txtManagedEmail;
        private TextBox _txtManagedEmailName;
        private Button _btnManagedEmailEnable;
        private ComboBox _cboEmailService;
        private Label _lblEmailGuide;
        private Label _lblEmailSecret;
        private Label _lblEmailSender;
        private TextBox _txtPartnerEmail;
        private TextBox _txtEmailPartnerName;
        private TextBox _txtEmailAppPass;
        private TextBox _txtSenderEmail;
        private Button _btnEmailEnable;
        private bool _relayModeInitialized;
        private Panel _pnlPartnerActive;
        private CheckBox _chkPartnerAlerts;
        private Button _btnEmergencyStart;
        private Button _btnEmergencyCancel;
        private Button _btnPartnerDisable;
        private string _selectedPartnerTab = "password";
        private bool _partnerTabInitialized;
        private Button _btnExportBackup;
        private Button _btnImportBackup;
        private TextBox _txtCurPass;
        private TextBox _txtNewPass;
        private Button _btnChangePass;
        private Panel _pnlChangePass;
        private Label _lblUninstDesc;

        public MainForm(bool startInTray, bool tamperRestarted, EventWaitHandle showEvent)
        {
            _startInTray = startInTray;
            _tamperRestarted = tamperRestarted;
            _showEvent = showEvent;

            // Sync ProcessGuard immediately from disk so there is zero gap before the first HTTP poll.
            _protectionEnabled = ProcessGuard.ReadProtectionEnabledFromDisk();
            ProcessGuard.Apply(_protectionEnabled);

            Text = "FocusGuard — Study & Work Shield";
            Size = new Size(1060, 730);
            MinimumSize = new Size(880, 620);
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = BgDark;
            ForeColor = TextPrimary;
            Font = new Font("Segoe UI", 9.5f);

            try
            {
                Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            }
            catch { }

            BuildLayout();
            BuildTrayIcon();
            SelectView("overview");
            UpdateAuthControls();
            RefreshInstalledSoftwareCatalog();

            SystemEvents.SessionEnding += OnSessionEnding;

            if (_tamperRestarted && _protectionEnabled && _trayIcon != null)
            {
                try
                {
                    _trayIcon.ShowBalloonTip(4000, "FocusGuard Uninstall Protection Active",
                        "FocusGuard was forcibly ended and automatically restored.", ToolTipIcon.Warning);
                }
                catch { }
            }

            _pollTimer = new System.Windows.Forms.Timer();
            _pollTimer.Interval = 5000;
            _pollTimer.Tick += delegate { RefreshStatusAsync(); };
            _pollTimer.Start();

            _guardTimer = new System.Windows.Forms.Timer();
            _guardTimer.Interval = 350;
            _guardTimer.Tick += OnGuardTick;
            _guardTimer.Start();

            _showListenerThread = new Thread(ListenForShowSignal);
            _showListenerThread.IsBackground = true;
            _showListenerThread.Start();

            RefreshStatusAsync();
        }

        private void OnSessionEnding(object sender, SessionEndingEventArgs e)
        {
            ProcessGuard.PrepareForGracefulExit();
            _exiting = true;
        }

        private void OnGuardTick(object sender, EventArgs e)
        {
            if (_exiting) return;
            if (ProcessGuard.HasExternalExitSignal())
            {
                ProcessGuard.PrepareForGracefulExit();
                _exiting = true;
                Close();
                return;
            }
            bool extGuardActive = _protectionEnabled && !_api.IsUnlocked;
            _extensionGuard.TickAsync(extGuardActive, _knownExtensionIds, OnExtensionTamperBlocked);
            _guardTickCounter++;
            if ((_guardTickCounter % 2) == 0 && _focusActive && _effectiveBlockedApps.Length > 0)
            {
                _appBlockerGuard.TickAsync(
                    _focusActive,
                    _effectiveBlockedApps,
                    _serverAppLabels,
                    _activeScheduleLabel,
                    _activeEndsAtLabel,
                    OnBlockedAppClosed
                );
            }
        }

        private void OnBlockedAppClosed(string title, string message)
        {
            SafeUi(delegate
            {
                try
                {
                    if (_trayIcon != null)
                    {
                        _trayIcon.ShowBalloonTip(3500, title, message, ToolTipIcon.Warning);
                    }
                }
                catch { }
                ShowBanner(message, true);
            });
        }

        private void OnExtensionTamperBlocked(string title, string message)
        {
            SafeUi(delegate
            {
                try
                {
                    if (_trayIcon != null)
                    {
                        _trayIcon.ShowBalloonTip(3500, title, message, ToolTipIcon.Warning);
                    }
                }
                catch { }
            });
        }

        protected override void OnHandleCreated(EventArgs e)
        {
            base.OnHandleCreated(e);
            try
            {
                int useDark = 1;
                DwmSetWindowAttribute(Handle, 20, ref useDark, sizeof(int));
            }
            catch { }
        }

        protected override void SetVisibleCore(bool value)
        {
            if (_startInTray && !IsHandleCreated)
            {
                CreateHandle();
                base.SetVisibleCore(false);
                return;
            }
            base.SetVisibleCore(value);
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            if (!_exiting && e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                Hide();
                return;
            }
            _exiting = true;
            try { SystemEvents.SessionEnding -= OnSessionEnding; } catch { }
            if (_pollTimer != null) _pollTimer.Stop();
            if (_guardTimer != null) _guardTimer.Stop();
            ProcessGuard.PrepareForGracefulExit();
            if (_trayIcon != null)
            {
                _trayIcon.Visible = false;
                _trayIcon.Dispose();
            }
            try { _showEvent.Set(); } catch { }
            base.OnFormClosing(e);
        }

        private void ListenForShowSignal()
        {
            while (!_exiting)
            {
                try
                {
                    _showEvent.WaitOne();
                    if (_exiting) break;
                    if (IsHandleCreated)
                    {
                        BeginInvoke((MethodInvoker)ShowAndActivate);
                    }
                }
                catch { break; }
            }
        }

        private void ShowAndActivate()
        {
            Show();
            if (WindowState == FormWindowState.Minimized)
            {
                WindowState = FormWindowState.Normal;
            }
            Activate();
            BringToFront();
            RefreshStatusAsync();
        }

        private void BuildTrayIcon()
        {
            var menu = new ContextMenuStrip();
            menu.Items.Add("Open FocusGuard", null, delegate { ShowAndActivate(); });
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("Quick Focus (25 min)", null, delegate { StartQuickFocus(25); });
            menu.Items.Add("Quick Focus (50 min)", null, delegate { StartQuickFocus(50); });
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("Update FocusGuard Now", null, delegate { DoSelfUpdate(); });
            menu.Items.Add("Hide Tray Icon (Service Keeps Running)", null, delegate
            {
                if (_protectionEnabled && !_api.IsUnlocked)
                {
                    try
                    {
                        if (_trayIcon != null)
                        {
                            _trayIcon.ShowBalloonTip(3500, "FocusGuard Uninstall Protection Active",
                                "Unlock FocusGuard or turn OFF Uninstall Protection first to exit.", ToolTipIcon.Warning);
                        }
                    }
                    catch { }
                    ShowAndActivate();
                    ShowBanner("Uninstall Protection is ON — unlock FocusGuard or turn OFF Uninstall Protection first to exit.", true);
                    return;
                }
                ProcessGuard.PrepareForGracefulExit();
                _exiting = true;
                Close();
            });

            _trayIcon = new NotifyIcon();
            _trayIcon.Icon = Icon ?? SystemIcons.Shield;
            _trayIcon.Text = "FocusGuard — Study & Work Shield";
            _trayIcon.ContextMenuStrip = menu;
            _trayIcon.Visible = true;
            _trayIcon.DoubleClick += delegate { ShowAndActivate(); };
        }

        private void BuildLayout()
        {
            // Top bar
            var topBar = new Panel { Dock = DockStyle.Top, Height = 64, BackColor = CardBg, Padding = new Padding(18, 12, 18, 12) };
            topBar.Paint += DrawBottomBorder;

            var lblTitle = new Label
            {
                Text = "FocusGuard",
                Font = new Font("Segoe UI", 14f, FontStyle.Bold),
                ForeColor = TealBright,
                AutoSize = true,
                UseMnemonic = false,
                Location = new Point(18, 10)
            };
            _lblVersion = new Label
            {
                Text = "Local Offline Study & Work Shield",
                Font = new Font("Segoe UI", 8.5f),
                ForeColor = TextMuted,
                AutoSize = true,
                UseMnemonic = false,
                Location = new Point(19, 36)
            };

            var rightFlow = new FlowLayoutPanel
            {
                Dock = DockStyle.Right,
                AutoSize = true,
                FlowDirection = FlowDirection.LeftToRight,
                WrapContents = false,
                Padding = new Padding(0, 4, 0, 0)
            };

            _lblLockBadge = new Label
            {
                Text = "Settings Locked",
                AutoSize = true,
                UseMnemonic = false,
                ForeColor = TextMuted,
                Font = new Font("Segoe UI", 9f, FontStyle.Bold),
                Padding = new Padding(10, 7, 10, 0)
            };
            _btnUnlock = MakeButton("Unlock Settings", Teal, TextPrimary, 136, 34);
            _btnUnlock.Click += delegate { PromptUnlock(); };

            _btnLock = MakeButton("Lock Settings", SubBg, TextPrimary, 118, 34);
            _btnLock.Visible = false;
            _btnLock.Click += delegate { DoLogout(); };

            rightFlow.Controls.Add(_lblLockBadge);
            rightFlow.Controls.Add(_btnUnlock);
            rightFlow.Controls.Add(_btnLock);
            topBar.Controls.Add(lblTitle);
            topBar.Controls.Add(_lblVersion);
            topBar.Controls.Add(rightFlow);

            // Global status/error banner
            _lblBanner = new Label
            {
                Dock = DockStyle.Top,
                Height = 34,
                BackColor = Color.FromArgb(19, 78, 74),
                ForeColor = TextPrimary,
                Font = new Font("Segoe UI", 9f, FontStyle.Bold),
                TextAlign = ContentAlignment.MiddleLeft,
                UseMnemonic = false,
                Padding = new Padding(18, 0, 18, 0),
                Visible = false
            };

            // Left navigation rail
            var navRail = new Panel { Dock = DockStyle.Left, Width = 200, BackColor = CardBg, Padding = new Padding(12, 16, 12, 16) };
            navRail.Paint += DrawRightBorder;

            var navFlow = new FlowLayoutPanel
            {
                Dock = DockStyle.Fill,
                FlowDirection = FlowDirection.TopDown,
                WrapContents = false
            };
            AddNavButton(navFlow, "overview", "Overview");
            AddNavButton(navFlow, "lockouts", "Lockouts");
            AddNavButton(navFlow, "schedules", "Schedules");
            AddNavButton(navFlow, "websites", "Blocked Sites");
            AddNavButton(navFlow, "apps", "Blocked Software");
            AddNavButton(navFlow, "youtube", "YouTube Study");
            AddNavButton(navFlow, "shield", "Shield & System");
            navRail.Controls.Add(navFlow);

            // Content host
            var contentHost = new Panel { Dock = DockStyle.Fill, BackColor = BgDark, Padding = new Padding(22) };
            _views["overview"] = BuildOverviewView();
            _views["lockouts"] = BuildLockoutsView();
            _views["schedules"] = BuildSchedulesView();
            _views["websites"] = BuildWebsitesView();
            _views["apps"] = BuildAppsView();
            _views["youtube"] = BuildYoutubeView();
            _views["shield"] = BuildShieldView();

            foreach (var p in _views.Values)
            {
                p.Dock = DockStyle.Fill;
                p.Visible = false;
                contentHost.Controls.Add(p);
            }

            Controls.Add(contentHost);
            Controls.Add(navRail);
            Controls.Add(_lblBanner);
            Controls.Add(topBar);
        }

        private void AddNavButton(FlowLayoutPanel host, string key, string label)
        {
            var btn = new DarkButton
            {
                Text = "  " + label,
                Width = 172,
                Height = 40,
                FlatStyle = FlatStyle.Flat,
                TextAlign = ContentAlignment.MiddleLeft,
                Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
                BackColor = CardBg,
                ForeColor = TextMuted,
                UseMnemonic = false,
                Cursor = Cursors.Hand,
                Margin = new Padding(0, 0, 0, 6)
            };
            btn.FlatAppearance.BorderSize = 0;
            btn.Click += delegate { SelectView(key); };
            _navButtons[key] = btn;
            host.Controls.Add(btn);
        }

        private void SelectView(string key)
        {
            foreach (var kv in _views) kv.Value.Visible = (kv.Key == key);
            foreach (var kv in _navButtons)
            {
                bool active = kv.Key == key;
                kv.Value.BackColor = active ? Teal : CardBg;
                kv.Value.ForeColor = active ? Color.White : TextMuted;
            }
        }

        private static void BindStackCardWidths(Panel host, FlowLayoutPanel stack)
        {
            EventHandler resize = delegate
            {
                int w = Math.Max(560, host.ClientSize.Width - SystemInformation.VerticalScrollBarWidth - 8);
                stack.SuspendLayout();
                foreach (Control c in stack.Controls)
                {
                    if (c is Panel)
                    {
                        c.Width = w;
                        c.Invalidate();
                    }
                }
                stack.ResumeLayout(true);
            };
            host.SizeChanged += resize;
            host.VisibleChanged += resize;
        }

        private Panel BuildOverviewView()
        {
            var panel = new Panel { AutoScroll = true };
            var stack = new FlowLayoutPanel
            {
                Dock = DockStyle.Top,
                AutoSize = true,
                FlowDirection = FlowDirection.TopDown,
                WrapContents = false
            };

            // First-run Uninstall Protection setup prompt (hidden once user picks Master Password / Telegram / Email)
            _firstRunCard = MakeCard(760, 110);
            _firstRunCard.Visible = false;
            _firstRunCard.Controls.Add(MakeHeading("Choose Your Uninstall Protection Mode", 16, 12));
            var lFirst = MakeMuted("Pick Master Password, Telegram Partner, or Email Partner for first-time setup. Changing protection later requires unlocking with your active mode.", 16, 40, 470);
            lFirst.Height = 44;
            lFirst.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            var bPickMode = MakeButton("Set Up Protection", Teal, Color.White, 140, 34);
            bPickMode.Location = new Point(500, 36);
            bPickMode.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            bPickMode.Click += delegate { SelectView("shield"); };
            var bKeepPw = MakeButton("Keep Password", SubBg, TextPrimary, 112, 34);
            bKeepPw.Location = new Point(646, 36);
            bKeepPw.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            bKeepPw.Click += delegate
            {
                if (!_api.IsUnlocked) { PromptUnlock(); return; }
                RunApiAction("Saving protection choice...", delegate { return _api.CompleteInitialSetup(); }, "Master Password protection confirmed.");
            };
            _firstRunCard.Controls.AddRange(new Control[] { lFirst, bPickMode, bKeepPw });
            stack.Controls.Add(_firstRunCard);

            // Setup hint card (hidden once shieldLocked == true)
            _setupHintCard = MakeCard(760, 108);
            _setupHintCard.Visible = false;
            var hSetup = MakeHeading("Complete Shield Setup", 16, 12);
            var lSetup = MakeMuted("Load unpacked extension from C:\\ProgramData\\FocusGuard\\extension in Brave/Edge/Chrome, then click Activate Shield Lock.", 16, 40, 540);
            lSetup.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            lSetup.Height = 42;
            var bSetup = MakeButton("Activate Shield Lock", Orange, Color.White, 164, 36);
            bSetup.Location = new Point(578, 34);
            bSetup.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            bSetup.Click += delegate { DoLockShield(); };
            _setupHintCard.Controls.AddRange(new Control[] { hSetup, lSetup, bSetup });
            stack.Controls.Add(_setupHintCard);

            // Focus State Card
            var cardFocus = MakeCard(760, 152);
            cardFocus.Controls.Add(MakeSectionTag("FOCUS STATE", 18, 14));
            _lblFocusState = new Label
            {
                Text = "Connecting...",
                Font = new Font("Segoe UI", 18f, FontStyle.Bold),
                ForeColor = TextPrimary,
                AutoSize = true,
                UseMnemonic = false,
                Location = new Point(18, 36)
            };
            _lblFocusSub = MakeMuted("Checking local FocusGuardService", 18, 74, 720);
            _lblFocusSub.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            var b25 = MakeButton("Focus 25m", Teal, Color.White, 110, 34);
            b25.Location = new Point(18, 106);
            b25.Click += delegate { StartQuickFocus(25); };
            var b50 = MakeButton("Focus 50m", Teal, Color.White, 110, 34);
            b50.Location = new Point(136, 106);
            b50.Click += delegate { StartQuickFocus(50); };
            var b90 = MakeButton("Focus 90m", SubBg, TextPrimary, 110, 34);
            b90.Location = new Point(254, 106);
            b90.Click += delegate { StartQuickFocus(90); };
            _btnStopQuick = MakeButton("Stop Quick Focus", Red, Color.White, 145, 34);
            _btnStopQuick.Location = new Point(374, 106);
            _btnStopQuick.Visible = false;
            _btnStopQuick.Click += delegate
            {
                if (!ShowAreYouSureDialog("Stop Active Focus Early?",
                    "You are about to end your active Focus / Regular Lockout early.\r\nTake 10 seconds to make sure you really want to stop.", Orange)) return;
                RunApiAction("Stopping Quick Focus...", delegate { return _api.StopFocus(); }, "Quick Focus stopped.");
            };
            cardFocus.Controls.AddRange(new Control[] { _lblFocusState, _lblFocusSub, b25, b50, b90, _btnStopQuick });
            stack.Controls.Add(cardFocus);

            // Browser Heartbeats Card
            var cardHb = MakeCard(760, 126);
            cardHb.Controls.Add(MakeSectionTag("BROWSER HEARTBEATS (FAIL-CLOSED YOUTUBE GUARD)", 18, 14));
            _lblHbBrave = MakePill("Brave: --", 18, 42);
            _lblHbEdge = MakePill("Edge: --", 210, 42);
            _lblHbChrome = MakePill("Chrome: --", 402, 42);
            _lblHbNote = MakeMuted("Active browsers verify extension health every 15-30s.", 18, 84, 720);
            _lblHbNote.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            cardHb.Controls.AddRange(new Control[] { _lblHbBrave, _lblHbEdge, _lblHbChrome, _lblHbNote });
            stack.Controls.Add(cardHb);

            // Anti-Tamper Card
            var cardTamper = MakeCard(760, 118);
            cardTamper.Controls.Add(MakeSectionTag("ANTI-TAMPER & INTEGRITY", 18, 14));
            _lblTamperState = new Label
            {
                Text = "Checking...",
                Font = new Font("Segoe UI", 14f, FontStyle.Bold),
                ForeColor = TealBright,
                AutoSize = true,
                UseMnemonic = false,
                Location = new Point(18, 38)
            };
            _lblTamperSub = MakeMuted("Clock guard & config HMAC", 18, 72, 540);
            _lblTamperSub.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            _btnClearClock = MakeButton("Clear Clock Alert", Orange, Color.White, 150, 34);
            _btnClearClock.Location = new Point(590, 56);
            _btnClearClock.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _btnClearClock.Visible = false;
            _btnClearClock.Click += delegate { RunApiAction("Clearing clock alert...", delegate { return _api.ClearClockTamper(); }, "Clock tamper lock cleared."); };
            cardTamper.Controls.AddRange(new Control[] { _lblTamperState, _lblTamperSub, _btnClearClock });
            stack.Controls.Add(cardTamper);

            panel.Controls.Add(stack);
            BindStackCardWidths(panel, stack);
            return panel;
        }

        private Panel BuildLockoutsView()
        {
            var panel = new Panel { AutoScroll = true };
            var stack = new FlowLayoutPanel
            {
                Dock = DockStyle.Top,
                AutoSize = true,
                FlowDirection = FlowDirection.TopDown,
                WrapContents = false
            };

            // Card 1: Regular Lockout (Lock Now / Until Date & 12h Time OR Schedule on Weekdays / Monthday Range)
            _cardReg = MakeCard(760, 244);
            _cardReg.Controls.Add(MakeHeading("Regular Lockout", 16, 12));

            _radRegNow = new RadioButton
            {
                Text = "Lock Now / Until Date",
                Checked = true,
                AutoSize = true,
                UseMnemonic = false,
                ForeColor = TextPrimary,
                Location = new Point(190, 15)
            };
            _radRegSched = new RadioButton
            {
                Text = "Schedule (Weekdays / Monthday Range)",
                Checked = false,
                AutoSize = true,
                UseMnemonic = false,
                ForeColor = TextPrimary,
                Location = new Point(365, 15)
            };
            _radRegNow.CheckedChanged += delegate { UpdateLockoutCardsLayout(); };
            _radRegSched.CheckedChanged += delegate { UpdateLockoutCardsLayout(); };
            _cardReg.Controls.Add(_radRegNow);
            _cardReg.Controls.Add(_radRegSched);

            _lblLockoutNow = MakeMuted("Lock right now for a duration / until a date & 12-hour time, or schedule recurring Weekdays / Monthday ranges.", 16, 42, 720);
            _lblLockoutNow.Height = 24;
            _lblLockoutNow.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            _cardReg.Controls.Add(_lblLockoutNow);

            // Sub-panel A: Lock Now / Until Date
            _pnlRegNow = new Panel
            {
                Location = new Point(16, 72),
                Size = new Size(728, 198),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
            };
            var b25 = MakeButton("25m", SubBg, TextPrimary, 66, 30);
            b25.Location = new Point(0, 2);
            b25.Click += delegate { StartQuickFocusWithTargets(25, _regNowTargets); };
            var b50 = MakeButton("50m", SubBg, TextPrimary, 66, 30);
            b50.Location = new Point(72, 2);
            b50.Click += delegate { StartQuickFocusWithTargets(50, _regNowTargets); };
            var b2h = MakeButton("2h", SubBg, TextPrimary, 66, 30);
            b2h.Location = new Point(144, 2);
            b2h.Click += delegate { StartQuickFocusWithTargets(120, _regNowTargets); };
            var b4h = MakeButton("4h", SubBg, TextPrimary, 66, 30);
            b4h.Location = new Point(216, 2);
            b4h.Click += delegate { StartQuickFocusWithTargets(240, _regNowTargets); };

            _btnStopLockoutTab = MakeButton("Stop Active Lockout Early", Red, Color.White, 194, 30);
            _btnStopLockoutTab.Location = new Point(532, 2);
            _btnStopLockoutTab.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _btnStopLockoutTab.Visible = false;
            _btnStopLockoutTab.Click += delegate
            {
                if (!ShowAreYouSureDialog("Stop Active Lockout Early?",
                    "You are about to cancel your active lockout before its scheduled end time.\r\nTake 10 seconds to reconsider.", Orange)) return;
                RunApiAction("Stopping active lockout...", delegate { return _api.StopFocus(); }, "Active lockout stopped.");
            };

            _pnlRegNow.Controls.Add(MakeFieldLabel("Hours:", 0, 50));
            _numRegHours = MakeNumeric(52, 46, 62, 0, 72, 1);
            _pnlRegNow.Controls.Add(MakeFieldLabel("Mins:", 126, 50));
            _numRegMins = MakeNumeric(168, 46, 62, 0, 59, 0);
            var btnStartDur = MakeButton("Start Regular Lockout", Teal, Color.White, 180, 32);
            btnStartDur.Location = new Point(242, 43);
            btnStartDur.Click += delegate { StartCustomRegularLockout(); };

            _pnlRegNow.Controls.Add(MakeFieldLabel("Lock Until Date & 12h Time:", 0, 96));
            _dtpRegUntilDate = new DateTimePicker
            {
                Location = new Point(0, 118),
                Width = 148,
                Format = DateTimePickerFormat.Custom,
                CustomFormat = "MMM dd, yyyy",
                Value = DateTime.Today
            };
            _dtpRegUntil = MakeTimePicker12h(158, 118, 118, DateTime.Now.AddHours(1));
            var btnStartUntil = MakeButton("Lock Until Date & Time", Orange, Color.White, 184, 32);
            btnStartUntil.Location = new Point(288, 115);
            btnStartUntil.Click += delegate { StartUntilTimeLockout(); };

            var btnPickRegNowSites = MakeButton("Select Sites & Software...", SubBg, TealBright, 182, 30);
            btnPickRegNowSites.Location = new Point(0, 158);
            btnPickRegNowSites.Click += delegate
            {
                var picked = ShowTargetPickerDialog("Regular Lockout — Target Websites & Software", _regNowTargets);
                if (picked != null)
                {
                    _regNowTargets = picked;
                    _lblRegNowSites.Text = FormatTargetSummary(_regNowTargets);
                }
            };
            _lblRegNowSites = MakeMuted(FormatTargetSummary(_regNowTargets), 192, 164, 526);
            _lblRegNowSites.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            _pnlRegNow.Controls.AddRange(new Control[] {
                b25, b50, b2h, b4h, _btnStopLockoutTab,
                _numRegHours, _numRegMins, btnStartDur, _dtpRegUntilDate, _dtpRegUntil, btnStartUntil,
                btnPickRegNowSites, _lblRegNowSites
            });

            // Sub-panel B: Scheduled Regular Lockout (Weekdays / Monthday Range)
            _pnlRegSched = new Panel
            {
                Location = new Point(16, 72),
                Size = new Size(728, 258),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
                Visible = false
            };
            _pnlRegSched.Controls.Add(MakeFieldLabel("Lockout Name", 0, 0));
            _txtRegSchedName = MakeTextBox(0, 22, 340, "");
            _txtRegSchedName.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            var lblRegS = MakeFieldLabel("Start (12h)", 356, 0);
            lblRegS.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _dtpRegSchedStart = MakeTimePicker12h(356, 20, 122, DateTime.Today.AddHours(10));
            _dtpRegSchedStart.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            var lblRegE = MakeFieldLabel("End (12h)", 492, 0);
            lblRegE.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _dtpRegSchedEnd = MakeTimePicker12h(492, 20, 122, DateTime.Today.AddHours(13));
            _dtpRegSchedEnd.Anchor = AnchorStyles.Top | AnchorStyles.Right;

            _radRegWeekly = new RadioButton
            {
                Text = "Weekly Days",
                Checked = true,
                AutoSize = true,
                UseMnemonic = false,
                ForeColor = TextPrimary,
                Location = new Point(0, 58)
            };
            _radRegDates = new RadioButton
            {
                Text = "Monthday / Date Range",
                Checked = false,
                AutoSize = true,
                UseMnemonic = false,
                ForeColor = TextPrimary,
                Location = new Point(128, 58)
            };
            _radRegWeekly.CheckedChanged += delegate { ToggleRegSchedMode(); };
            _radRegDates.CheckedChanged += delegate { ToggleRegSchedMode(); };

            _pnlRegDays = new Panel
            {
                Location = new Point(0, 86),
                Size = new Size(720, 56),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
            };
            _pnlRegDays.Controls.Add(MakeFieldLabel("Weekdays", 0, 0));
            for (int i = 0; i < 7; i++)
            {
                _chkRegDays[i] = new CheckBox
                {
                    Text = DayNames[i],
                    Checked = true,
                    AutoSize = true,
                    UseMnemonic = false,
                    ForeColor = TextPrimary,
                    Location = new Point(i * 78, 24)
                };
                _pnlRegDays.Controls.Add(_chkRegDays[i]);
            }

            _pnlRegDates = new Panel
            {
                Location = new Point(0, 86),
                Size = new Size(720, 74),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
                Visible = false
            };
            _pnlRegDates.Controls.Add(MakeFieldLabel("From Date", 0, 0));
            _dtpRegFromDate = new DateTimePicker
            {
                Location = new Point(0, 22),
                Width = 152,
                Format = DateTimePickerFormat.Custom,
                CustomFormat = "MMM dd, yyyy",
                Value = DateTime.Today
            };
            _pnlRegDates.Controls.Add(MakeFieldLabel("To Date (same = single day)", 168, 0));
            _dtpRegToDate = new DateTimePicker
            {
                Location = new Point(168, 22),
                Width = 152,
                Format = DateTimePickerFormat.Custom,
                CustomFormat = "MMM dd, yyyy",
                Value = DateTime.Today
            };
            _chkRegRepeatMonthly = MakeCheck("Repeat every month (monthday / range)", 338, 24);
            _dtpRegFromDate.ValueChanged += delegate
            {
                if (!_chkRegRepeatMonthly.Checked && _dtpRegToDate.Value.Date < _dtpRegFromDate.Value.Date)
                {
                    _dtpRegToDate.Value = _dtpRegFromDate.Value.Date;
                }
            };
            _pnlRegDates.Controls.AddRange(new Control[] { _dtpRegFromDate, _dtpRegToDate, _chkRegRepeatMonthly });

            var btnPickRegSchedSites = MakeButton("Select Sites & Software...", SubBg, TealBright, 182, 30);
            btnPickRegSchedSites.Location = new Point(0, 166);
            btnPickRegSchedSites.Click += delegate
            {
                var picked = ShowTargetPickerDialog("Scheduled Lockout — Target Websites & Software", _regSchedTargets);
                if (picked != null)
                {
                    _regSchedTargets = picked;
                    _lblRegSchedSites.Text = FormatTargetSummary(_regSchedTargets);
                }
            };
            _lblRegSchedSites = MakeMuted(FormatTargetSummary(_regSchedTargets), 192, 172, 526);
            _lblRegSchedSites.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            var btnSaveRegSched = MakeButton("Add Regular Lockout Schedule", Teal, Color.White, 232, 34);
            btnSaveRegSched.Location = new Point(0, 208);
            btnSaveRegSched.Click += delegate { AddRegularLockoutSchedule(); };

            _pnlRegSched.Controls.AddRange(new Control[] {
                _txtRegSchedName, lblRegS, _dtpRegSchedStart, lblRegE, _dtpRegSchedEnd,
                _radRegWeekly, _radRegDates, _pnlRegDays, _pnlRegDates,
                btnPickRegSchedSites, _lblRegSchedSites, btnSaveRegSched
            });

            _cardReg.Controls.Add(_pnlRegNow);
            _cardReg.Controls.Add(_pnlRegSched);
            stack.Controls.Add(_cardReg);

            // Card 2: Usage-Based Lockouts (Screen-Time Auto Lockout with Weekdays / Monthday Range)
            _cardUsage = MakeCard(760, 468);
            _cardUsage.Controls.Add(MakeHeading("Usage-Based Lockouts (Screen-Time Auto Lock)", 16, 12));
            var lblUsageSub = MakeMuted("Automatically lock out when Distracting Sites & Software or All Browsers exceed your limit on Every Day, Weekdays, or Monthday / Date Range.", 16, 40, 720);
            lblUsageSub.Height = 32;
            lblUsageSub.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            _lblTodayUsage = new Label
            {
                Text = "Today's Usage  —  Distracting Sites & Software: 0m   |   All Browsers: 0m",
                Font = new Font("Segoe UI", 9f, FontStyle.Bold),
                ForeColor = TealBright,
                BackColor = SubBg,
                UseMnemonic = false,
                TextAlign = ContentAlignment.MiddleLeft,
                Padding = new Padding(10, 0, 10, 0),
                Location = new Point(16, 76),
                Size = new Size(728, 30),
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
            };

            _lstUsageRules = MakeListBox(16, 114, 728, 124);
            _lstUsageRules.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            _btnToggleUsage = MakeButton("Enable / Pause Selected", SubBg, TextPrimary, 180, 30);
            _btnToggleUsage.Location = new Point(16, 246);
            _btnToggleUsage.Click += delegate { ToggleSelectedUsageRule(); };

            _btnRemoveUsage = MakeButton("Remove Selected", Red, Color.White, 145, 30);
            _btnRemoveUsage.Location = new Point(206, 246);
            _btnRemoveUsage.Click += delegate { RemoveSelectedUsageRule(); };

            _cardUsage.Controls.Add(MakeFieldLabel("Add Usage-Based Lockout", 16, 286));

            _cardUsage.Controls.Add(MakeFieldLabel("Rule Name", 16, 312));
            _txtUsageName = MakeTextBox(16, 334, 158, "");

            _cardUsage.Controls.Add(MakeFieldLabel("Track", 184, 312));
            _cboUsageScope = new ComboBox
            {
                Location = new Point(184, 334),
                Width = 192,
                DropDownStyle = ComboBoxStyle.DropDownList,
                FlatStyle = FlatStyle.Flat,
                BackColor = SubBg,
                ForeColor = TextPrimary
            };
            _cboUsageScope.Items.AddRange(new object[] { "Distracting Sites & Software", "All Browsers" });
            _cboUsageScope.SelectedIndex = 0;

            _cardUsage.Controls.Add(MakeFieldLabel("Limit (min)", 386, 312));
            _numUsageLimit = MakeNumeric(386, 334, 66, 1, 1440, 30);

            _cardUsage.Controls.Add(MakeFieldLabel("Within Window", 462, 312));
            _cboUsageWindow = new ComboBox
            {
                Location = new Point(462, 334),
                Width = 136,
                DropDownStyle = ComboBoxStyle.DropDownList,
                FlatStyle = FlatStyle.Flat,
                BackColor = SubBg,
                ForeColor = TextPrimary
            };
            _cboUsageWindow.Items.AddRange(new object[] {
                "1 hour (60m)",
                "2 hours (120m)",
                "6 hours (360m)",
                "24 hours (1440m)"
            });
            _cboUsageWindow.SelectedIndex = 3;

            _cardUsage.Controls.Add(MakeFieldLabel("Lock For (min)", 608, 312));
            _numUsageLockMin = MakeNumeric(608, 334, 76, 1, 1440, 60);

            _cardUsage.Controls.Add(MakeFieldLabel("Active On:", 16, 372));
            _radUsageAlways = new RadioButton
            {
                Text = "Every Day",
                Checked = true,
                AutoSize = true,
                UseMnemonic = false,
                ForeColor = TextPrimary,
                Location = new Point(94, 370)
            };
            _radUsageWeekly = new RadioButton
            {
                Text = "Weekly Days",
                Checked = false,
                AutoSize = true,
                UseMnemonic = false,
                ForeColor = TextPrimary,
                Location = new Point(196, 370)
            };
            _radUsageDates = new RadioButton
            {
                Text = "Monthday / Date Range",
                Checked = false,
                AutoSize = true,
                UseMnemonic = false,
                ForeColor = TextPrimary,
                Location = new Point(316, 370)
            };
            _radUsageAlways.CheckedChanged += delegate { UpdateLockoutCardsLayout(); };
            _radUsageWeekly.CheckedChanged += delegate { UpdateLockoutCardsLayout(); };
            _radUsageDates.CheckedChanged += delegate { UpdateLockoutCardsLayout(); };

            _pnlUsageDays = new Panel
            {
                Location = new Point(16, 398),
                Size = new Size(720, 36),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
                Visible = false
            };
            for (int i = 0; i < 7; i++)
            {
                _chkUsageDays[i] = new CheckBox
                {
                    Text = DayNames[i],
                    Checked = true,
                    AutoSize = true,
                    UseMnemonic = false,
                    ForeColor = TextPrimary,
                    Location = new Point(i * 78, 6)
                };
                _pnlUsageDays.Controls.Add(_chkUsageDays[i]);
            }

            _pnlUsageDates = new Panel
            {
                Location = new Point(16, 398),
                Size = new Size(720, 56),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
                Visible = false
            };
            _pnlUsageDates.Controls.Add(MakeFieldLabel("From Date", 0, 0));
            _dtpUsageFromDate = new DateTimePicker
            {
                Location = new Point(0, 22),
                Width = 152,
                Format = DateTimePickerFormat.Custom,
                CustomFormat = "MMM dd, yyyy",
                Value = DateTime.Today
            };
            _pnlUsageDates.Controls.Add(MakeFieldLabel("To Date (same = single day)", 168, 0));
            _dtpUsageToDate = new DateTimePicker
            {
                Location = new Point(168, 22),
                Width = 152,
                Format = DateTimePickerFormat.Custom,
                CustomFormat = "MMM dd, yyyy",
                Value = DateTime.Today
            };
            _chkUsageRepeatMonthly = MakeCheck("Repeat every month (monthday / range)", 338, 24);
            _dtpUsageFromDate.ValueChanged += delegate
            {
                if (!_chkUsageRepeatMonthly.Checked && _dtpUsageToDate.Value.Date < _dtpUsageFromDate.Value.Date)
                {
                    _dtpUsageToDate.Value = _dtpUsageFromDate.Value.Date;
                }
            };
            _pnlUsageDates.Controls.AddRange(new Control[] { _dtpUsageFromDate, _dtpUsageToDate, _chkUsageRepeatMonthly });

            _btnUsageSites = MakeButton("Select Sites & Software...", SubBg, TealBright, 182, 30);
            _btnUsageSites.Location = new Point(16, 404);
            _btnUsageSites.Click += delegate
            {
                var picked = ShowTargetPickerDialog("Usage-Based Lockout — Target Websites & Software", _usageTargets);
                if (picked != null)
                {
                    _usageTargets = picked;
                    _lblUsageSites.Text = FormatTargetSummary(_usageTargets);
                }
            };
            _lblUsageSites = MakeMuted(FormatTargetSummary(_usageTargets), 208, 410, 526);
            _lblUsageSites.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            _btnAddUsage = MakeButton("Add Usage Lockout", Teal, Color.White, 174, 32);
            _btnAddUsage.Location = new Point(16, 444);
            _btnAddUsage.Click += delegate { AddUsageRule(); };

            _cardUsage.Controls.AddRange(new Control[] {
                lblUsageSub, _lblTodayUsage, _lstUsageRules, _btnToggleUsage, _btnRemoveUsage,
                _txtUsageName, _cboUsageScope, _numUsageLimit, _cboUsageWindow, _numUsageLockMin,
                _radUsageAlways, _radUsageWeekly, _radUsageDates, _pnlUsageDays, _pnlUsageDates,
                _btnUsageSites, _lblUsageSites, _btnAddUsage
            });
            stack.Controls.Add(_cardUsage);

            panel.Controls.Add(stack);
            BindStackCardWidths(panel, stack);
            UpdateLockoutCardsLayout();
            return panel;
        }

        private void ToggleRegSchedMode()
        {
            bool isDate = _radRegDates != null && _radRegDates.Checked;
            if (_pnlRegDays != null) _pnlRegDays.Visible = !isDate;
            if (_pnlRegDates != null) _pnlRegDates.Visible = isDate;
        }

        private void UpdateLockoutCardsLayout()
        {
            if (_cardReg != null && _pnlRegNow != null && _pnlRegSched != null)
            {
                bool schedMode = _radRegSched != null && _radRegSched.Checked;
                _pnlRegNow.Visible = !schedMode;
                _pnlRegSched.Visible = schedMode;
                int regH = schedMode ? 340 : 280;
                if (_cardReg.Height != regH)
                {
                    _cardReg.Height = regH;
                    _cardReg.Invalidate();
                }
            }
            if (_cardUsage != null && _pnlUsageDays != null && _pnlUsageDates != null && _btnAddUsage != null)
            {
                bool uWeekly = _radUsageWeekly != null && _radUsageWeekly.Checked;
                bool uDates = _radUsageDates != null && _radUsageDates.Checked;
                _pnlUsageDays.Visible = uWeekly;
                _pnlUsageDates.Visible = uDates;

                int sitesY = 404;
                if (uWeekly) sitesY = _pnlUsageDays.Bottom + 8;
                else if (uDates) sitesY = _pnlUsageDates.Bottom + 10;

                if (_btnUsageSites != null) _btnUsageSites.Location = new Point(16, sitesY);
                if (_lblUsageSites != null) _lblUsageSites.Location = new Point(208, sitesY + 6);

                _btnAddUsage.Location = new Point(16, sitesY + 40);
                int usageH = _btnAddUsage.Bottom + 16;
                if (_cardUsage.Height != usageH)
                {
                    _cardUsage.Height = usageH;
                    _cardUsage.Invalidate();
                }
            }
        }

        private Panel BuildSchedulesView()
        {
            var panel = new Panel { Size = new Size(780, 600) };
            panel.Controls.Add(MakeHeading("Study & Work Schedules (12-Hour Time)", 0, 0));
            var sub = MakeMuted("Supports weekly schedules, specific dates / date ranges (e.g. Dec 13 - Dec 19, 10:00 AM - 1:00 PM), and overnight windows.", 0, 28, 780);
            sub.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            panel.Controls.Add(sub);

            _lstSchedules = MakeListBox(0, 56, 780, 188);
            _lstSchedules.Anchor = AnchorStyles.Top | AnchorStyles.Bottom | AnchorStyles.Left | AnchorStyles.Right;
            panel.Controls.Add(_lstSchedules);

            _btnToggleSched = MakeButton("Enable / Pause Selected", SubBg, TextPrimary, 180, 32);
            _btnToggleSched.Location = new Point(0, 252);
            _btnToggleSched.Anchor = AnchorStyles.Bottom | AnchorStyles.Left;
            _btnToggleSched.Click += delegate { ToggleSelectedSchedule(); };

            _btnRemoveSched = MakeButton("Remove Selected", Red, Color.White, 145, 32);
            _btnRemoveSched.Location = new Point(190, 252);
            _btnRemoveSched.Anchor = AnchorStyles.Bottom | AnchorStyles.Left;
            _btnRemoveSched.Click += delegate { RemoveSelectedSchedule(); };

            panel.Controls.Add(_btnToggleSched);
            panel.Controls.Add(_btnRemoveSched);

            _pnlAddSched = MakeCard(780, 296);
            _pnlAddSched.Location = new Point(0, 294);
            _pnlAddSched.Anchor = AnchorStyles.Bottom | AnchorStyles.Left | AnchorStyles.Right;
            _pnlAddSched.Controls.Add(MakeHeading("Add New Schedule", 16, 12));

            _radSchedWeekly = new RadioButton
            {
                Text = "Weekly Days",
                Checked = true,
                AutoSize = true,
                UseMnemonic = false,
                ForeColor = TextPrimary,
                Location = new Point(200, 15)
            };
            _radSchedDates = new RadioButton
            {
                Text = "Specific Date / Date Range",
                Checked = false,
                AutoSize = true,
                UseMnemonic = false,
                ForeColor = TextPrimary,
                Location = new Point(320, 15)
            };
            _radSchedWeekly.CheckedChanged += delegate { ToggleScheduleTypeInputs(); };
            _radSchedDates.CheckedChanged += delegate { ToggleScheduleTypeInputs(); };
            _pnlAddSched.Controls.Add(_radSchedWeekly);
            _pnlAddSched.Controls.Add(_radSchedDates);

            _pnlAddSched.Controls.Add(MakeFieldLabel("Schedule Name", 16, 48));
            _txtSchedName = MakeTextBox(16, 70, 360, "");
            _txtSchedName.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            var lblStart = MakeFieldLabel("Start Time (12h)", 392, 48);
            lblStart.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _dtpSchedStart = MakeTimePicker12h(392, 68, 122, DateTime.Today.AddHours(10));
            _dtpSchedStart.Anchor = AnchorStyles.Top | AnchorStyles.Right;

            var lblEnd = MakeFieldLabel("End Time (12h)", 530, 48);
            lblEnd.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _dtpSchedEnd = MakeTimePicker12h(530, 68, 122, DateTime.Today.AddHours(13));
            _dtpSchedEnd.Anchor = AnchorStyles.Top | AnchorStyles.Right;

            _pnlAddSched.Controls.Add(lblStart);
            _pnlAddSched.Controls.Add(lblEnd);

            // Weekly days sub-panel
            _pnlSchedDays = new Panel
            {
                Location = new Point(16, 108),
                Size = new Size(740, 56),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
            };
            _pnlSchedDays.Controls.Add(MakeFieldLabel("Days of Week", 0, 0));
            for (int i = 0; i < 7; i++)
            {
                _chkDays[i] = new CheckBox
                {
                    Text = DayNames[i],
                    Checked = true,
                    AutoSize = true,
                    UseMnemonic = false,
                    ForeColor = TextPrimary,
                    Location = new Point(i * 78, 24)
                };
                _pnlSchedDays.Controls.Add(_chkDays[i]);
            }

            // Specific Date / Date Range sub-panel
            _pnlSchedDates = new Panel
            {
                Location = new Point(16, 108),
                Size = new Size(740, 64),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
                Visible = false
            };
            _pnlSchedDates.Controls.Add(MakeFieldLabel("From Date", 0, 0));
            _dtpSchedFromDate = new DateTimePicker
            {
                Location = new Point(0, 22),
                Width = 156,
                Format = DateTimePickerFormat.Custom,
                CustomFormat = "MMM dd, yyyy",
                Value = DateTime.Today
            };
            _pnlSchedDates.Controls.Add(MakeFieldLabel("To Date (same = single day)", 176, 0));
            _dtpSchedToDate = new DateTimePicker
            {
                Location = new Point(176, 22),
                Width = 156,
                Format = DateTimePickerFormat.Custom,
                CustomFormat = "MMM dd, yyyy",
                Value = DateTime.Today
            };
            _chkSchedRepeatMonthly = MakeCheck("Repeat every month (monthday / range)", 350, 24);
            _dtpSchedFromDate.ValueChanged += delegate
            {
                if (!_chkSchedRepeatMonthly.Checked && _dtpSchedToDate.Value.Date < _dtpSchedFromDate.Value.Date)
                {
                    _dtpSchedToDate.Value = _dtpSchedFromDate.Value.Date;
                }
            };
            _pnlSchedDates.Controls.AddRange(new Control[] { _dtpSchedFromDate, _dtpSchedToDate, _chkSchedRepeatMonthly });

            var btnPickSchedSites = MakeButton("Select Sites & Software...", SubBg, TealBright, 182, 30);
            btnPickSchedSites.Location = new Point(16, 180);
            btnPickSchedSites.Click += delegate
            {
                var picked = ShowTargetPickerDialog("Schedule — Target Websites & Software", _schedTargets);
                if (picked != null)
                {
                    _schedTargets = picked;
                    _lblSchedSites.Text = FormatTargetSummary(_schedTargets);
                }
            };
            _lblSchedSites = MakeMuted(FormatTargetSummary(_schedTargets), 208, 186, 546);
            _lblSchedSites.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            _btnAddSched = MakeButton("Add Schedule", Teal, Color.White, 150, 34);
            _btnAddSched.Location = new Point(16, 224);
            _btnAddSched.Click += delegate { AddSchedule(); };

            _pnlAddSched.Controls.AddRange(new Control[] {
                _txtSchedName, _dtpSchedStart, _dtpSchedEnd, _pnlSchedDays, _pnlSchedDates,
                btnPickSchedSites, _lblSchedSites, _btnAddSched
            });
            panel.Controls.Add(_pnlAddSched);
            return panel;
        }

        private void ToggleScheduleTypeInputs()
        {
            bool isDateRange = _radSchedDates != null && _radSchedDates.Checked;
            if (_pnlSchedDays != null) _pnlSchedDays.Visible = !isDateRange;
            if (_pnlSchedDates != null) _pnlSchedDates.Visible = isDateRange;
        }

        private Panel BuildWebsitesView()
        {
            var panel = new Panel { Size = new Size(780, 590) };
            panel.Controls.Add(MakeHeading("Distracting Websites", 0, 0));
            var sub = MakeMuted("Blocked at OS level (Windows hosts IPv4/IPv6) and inside Brave, Edge, and Chrome.", 0, 28, 780);
            sub.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            panel.Controls.Add(sub);

            _txtDomain = MakeTextBox(0, 62, 480, "");
            _txtDomain.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            _btnAddDomain = MakeButton("Add Domain", Teal, Color.White, 130, 32);
            _btnAddDomain.Location = new Point(490, 60);
            _btnAddDomain.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _btnAddDomain.Click += delegate { AddDomain(); };

            _btnRemoveDomain = MakeButton("Remove Selected", Red, Color.White, 150, 32);
            _btnRemoveDomain.Location = new Point(630, 60);
            _btnRemoveDomain.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _btnRemoveDomain.Click += delegate { RemoveSelectedDomain(); };

            _lstDomains = MakeListBox(0, 106, 780, 480);
            _lstDomains.Anchor = AnchorStyles.Top | AnchorStyles.Bottom | AnchorStyles.Left | AnchorStyles.Right;
            panel.Controls.AddRange(new Control[] { _txtDomain, _btnAddDomain, _btnRemoveDomain, _lstDomains });
            return panel;
        }

        private Panel BuildAppsView()
        {
            var panel = new Panel { Size = new Size(780, 590) };
            panel.Controls.Add(MakeHeading("Blocked PC Software / Apps", 0, 0));
            var sub = MakeMuted("Type a full or partial software name (e.g. \"vlc\", \"dis\", \"studio\", \"game.exe\") to find installed Windows software and block it during Lockouts & Schedules.", 0, 28, 780);
            sub.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            panel.Controls.Add(sub);

            _txtAppSearch = MakeTextBox(0, 62, 526, "");
            _txtAppSearch.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            _txtAppSearch.TextChanged += delegate { RenderAppSearchMatches(); };
            _txtAppSearch.KeyDown += delegate(object sender, KeyEventArgs e)
            {
                if (e.KeyCode == Keys.Enter)
                {
                    e.SuppressKeyPress = true;
                    AddSelectedApp();
                }
            };

            _btnAddApp = MakeButton("+ Block Selected", Teal, Color.White, 142, 32);
            _btnAddApp.Location = new Point(536, 60);
            _btnAddApp.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _btnAddApp.Click += delegate { AddSelectedApp(); };

            _btnRefreshApps = MakeButton("Refresh", SubBg, TextPrimary, 92, 32);
            _btnRefreshApps.Location = new Point(688, 60);
            _btnRefreshApps.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _btnRefreshApps.Click += delegate { RefreshInstalledSoftwareCatalog(); };

            _lblAppSearchHint = MakeMuted("Scanning installed PC software...", 0, 98, 780);
            _lblAppSearchHint.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            _lstAppMatches = MakeListBox(0, 124, 780, 200);
            _lstAppMatches.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            _lstAppMatches.DoubleClick += delegate { AddSelectedApp(); };

            var lblBlockedHead = MakeFieldLabel("Configured Blocked Software / Apps", 0, 336);
            _btnRemoveApp = MakeButton("Remove Selected", Red, Color.White, 150, 28);
            _btnRemoveApp.Location = new Point(630, 331);
            _btnRemoveApp.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _btnRemoveApp.Click += delegate { RemoveSelectedApp(); };

            _lstBlockedApps = MakeListBox(0, 366, 780, 220);
            _lstBlockedApps.Anchor = AnchorStyles.Top | AnchorStyles.Bottom | AnchorStyles.Left | AnchorStyles.Right;

            panel.Controls.AddRange(new Control[] {
                _txtAppSearch, _btnAddApp, _btnRefreshApps, _lblAppSearchHint,
                _lstAppMatches, lblBlockedHead, _btnRemoveApp, _lstBlockedApps
            });
            return panel;
        }

        private void RefreshInstalledSoftwareCatalog()
        {
            if (_lblAppSearchHint != null) _lblAppSearchHint.Text = "Scanning installed PC software...";
            AppCatalog.RefreshAsync(delegate(List<InstalledSoftware> apps)
            {
                SafeUi(delegate
                {
                    _installedApps = apps ?? new List<InstalledSoftware>();
                    RenderAppSearchMatches();
                });
            });
        }

        private void RenderAppSearchMatches()
        {
            if (_lstAppMatches == null) return;
            var configured = _status != null ? GetStringList(_status, "blockedApps") : new List<string>();
            string q = _txtAppSearch != null ? _txtAppSearch.Text.Trim() : "";
            _visibleAppMatches = AppCatalog.FilterSuggestions(_installedApps, q, configured, 80);

            _lstAppMatches.BeginUpdate();
            _lstAppMatches.Items.Clear();
            for (int i = 0; i < _visibleAppMatches.Count; i++)
            {
                _lstAppMatches.Items.Add(_visibleAppMatches[i].DisplayLabel);
            }
            if (_lstAppMatches.Items.Count > 0) _lstAppMatches.SelectedIndex = 0;
            _lstAppMatches.EndUpdate();

            if (_lblAppSearchHint != null)
            {
                if (_installedApps.Count == 0)
                {
                    _lblAppSearchHint.Text = "Scanning installed PC software... (you can also type any .exe filename directly)";
                }
                else if (string.IsNullOrEmpty(q))
                {
                    _lblAppSearchHint.Text = string.Format("Installed PC Software ({0} found) — type any partial name to filter, or double-click to block:", _installedApps.Count);
                }
                else if (_visibleAppMatches.Count == 0)
                {
                    _lblAppSearchHint.Text = "No installed software matched \"" + q + "\" — type an exact .exe filename (e.g. mygame.exe) and click + Block Selected.";
                }
                else
                {
                    _lblAppSearchHint.Text = string.Format("Matching Software ({0} shown) — press Enter or double-click to add:", _visibleAppMatches.Count);
                }
            }
        }

        private void AddSelectedApp()
        {
            InstalledSoftware chosen = null;
            if (_lstAppMatches != null && _lstAppMatches.SelectedIndex >= 0 && _lstAppMatches.SelectedIndex < _visibleAppMatches.Count)
            {
                chosen = _visibleAppMatches[_lstAppMatches.SelectedIndex];
            }
            else if (_txtAppSearch != null && !string.IsNullOrWhiteSpace(_txtAppSearch.Text))
            {
                var configured = _status != null ? GetStringList(_status, "blockedApps") : new List<string>();
                chosen = AppCatalog.ResolveInput(_txtAppSearch.Text, _installedApps, configured);
            }
            if (chosen == null)
            {
                ShowBanner("Select a matching software from the list or type a valid .exe filename (Windows system processes cannot be blocked).", true);
                return;
            }
            if (_txtAppSearch != null) _txtAppSearch.Text = "";
            string exe = chosen.ExeName;
            string name = chosen.Name;
            RunApiAction("Adding blocked software...", delegate { return _api.AddApp(exe, name); },
                "Blocked software added: " + chosen.DisplayLabel);
        }

        private void RemoveSelectedApp()
        {
            if (_lstBlockedApps == null) return;
            int idx = _lstBlockedApps.SelectedIndex;
            var list = GetStringList(_status, "blockedApps");
            if (idx < 0 || idx >= list.Count) return;
            list.RemoveAt(idx);
            var patch = new Dictionary<string, object>();
            patch["blockedApps"] = list;
            RunApiAction("Removing blocked software...", delegate { return _api.PutConfig(patch); }, "Software removed from blocklist.");
        }

        private Panel BuildYoutubeView()
        {
            var panel = new Panel { Size = new Size(780, 590) };
            panel.Controls.Add(MakeHeading("YouTube Educational-Only Mode", 0, 0));
            var sub = MakeMuted("Home & Subscriptions show only whitelisted channels; Shorts & distracting videos stay blocked.", 0, 28, 780);
            sub.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            panel.Controls.Add(sub);

            var cardToggles = MakeCard(780, 140);
            cardToggles.Location = new Point(0, 56);
            cardToggles.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            _chkYtEdu = MakeCheck("Allow videos in YouTube \"Education\" category", 16, 14);
            _chkYtSearch = MakeCheck("Allow Filtered YouTube Search during study", 16, 42);
            _chkYtHideNonWhite = MakeCheck("Hide non-whitelisted cards in Search results", 390, 14);
            _chkYtComments = MakeCheck("Hide comments on allowed lectures", 390, 42);

            WireLockedCheck(_chkYtEdu, "allowEducationCategory");
            WireLockedCheck(_chkYtSearch, "allowSearch");
            WireLockedCheck(_chkYtHideNonWhite, "hideNonWhitelistedInSearch");
            WireLockedCheck(_chkYtComments, "hideComments");

            var lblAddHint = MakeMuted("Add YouTube channel (paste channel URL, @handle, or UC... ID):", 16, 72, 740);
            lblAddHint.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            _txtYtInput = MakeTextBox(16, 98, 550, "");
            _txtYtInput.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            _btnYtAddWhite = MakeButton("+ Whitelist", Teal, Color.White, 102, 30);
            _btnYtAddWhite.Location = new Point(576, 96);
            _btnYtAddWhite.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _btnYtAddWhite.Click += delegate { ResolveAndAddChannel("whitelistedChannels"); };

            _btnYtAddBlock = MakeButton("+ Block", Red, Color.White, 86, 30);
            _btnYtAddBlock.Location = new Point(684, 96);
            _btnYtAddBlock.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _btnYtAddBlock.Click += delegate { ResolveAndAddChannel("blockedChannels"); };

            cardToggles.Controls.AddRange(new Control[] {
                _chkYtEdu, _chkYtSearch, _chkYtHideNonWhite, _chkYtComments,
                lblAddHint, _txtYtInput, _btnYtAddWhite, _btnYtAddBlock
            });
            panel.Controls.Add(cardToggles);

            _lblYtWhiteTitle = MakeFieldLabel("Approved Educational Channels", 0, 210);

            _btnYtImportScan = MakeButton("Import YT Scan", Teal, Color.White, 132, 28);
            _btnYtImportScan.Location = new Point(296, 205);
            _btnYtImportScan.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _btnYtImportScan.Click += delegate { DoImportScannedYoutubeChannels(); };

            var lblFilter = MakeMuted("Filter:", 438, 210, 48);
            lblFilter.Anchor = AnchorStyles.Top | AnchorStyles.Right;

            _txtYtFilter = MakeTextBox(488, 206, 180, "");
            _txtYtFilter.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _txtYtFilter.TextChanged += delegate { RenderYoutubeLists(); };

            _btnYtRemoveWhite = MakeButton("Remove", Red, Color.White, 102, 28);
            _btnYtRemoveWhite.Location = new Point(678, 205);
            _btnYtRemoveWhite.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _btnYtRemoveWhite.Click += delegate { RemoveSelectedChannel("whitelistedChannels", _lstYtWhite, _visibleWhiteChannels); };

            _lstYtWhite = MakeListBox(0, 238, 780, 204);
            _lstYtWhite.Anchor = AnchorStyles.Top | AnchorStyles.Bottom | AnchorStyles.Left | AnchorStyles.Right;

            var lblBlockTitle = MakeFieldLabel("Explicitly Blocked Channels (Overrides Education Tag)", 0, 456);
            lblBlockTitle.Anchor = AnchorStyles.Bottom | AnchorStyles.Left;

            _btnYtRemoveBlock = MakeButton("Remove", SubBg, TextPrimary, 102, 28);
            _btnYtRemoveBlock.Location = new Point(678, 451);
            _btnYtRemoveBlock.Anchor = AnchorStyles.Bottom | AnchorStyles.Right;
            _btnYtRemoveBlock.Click += delegate { RemoveSelectedChannel("blockedChannels", _lstYtBlock, _visibleBlockChannels); };

            _lstYtBlock = MakeListBox(0, 484, 780, 102);
            _lstYtBlock.Anchor = AnchorStyles.Bottom | AnchorStyles.Left | AnchorStyles.Right;

            panel.Controls.AddRange(new Control[] {
                _lblYtWhiteTitle, _btnYtImportScan, lblFilter, _txtYtFilter, _btnYtRemoveWhite, _lstYtWhite,
                lblBlockTitle, _btnYtRemoveBlock, _lstYtBlock
            });
            return panel;
        }

        private void WireLockedCheck(CheckBox cb, string key)
        {
            cb.Click += delegate
            {
                if (!IsEffectivelyUnlocked())
                {
                    ShowBanner("Click \"Unlock Settings\" (top-right) to edit YouTube rules.", true);
                }
            };
            cb.CheckedChanged += delegate { SaveYoutubeFlag(key, cb.Checked); };
        }

        private Panel BuildShieldView()
        {
            var panel = new Panel { AutoScroll = true };
            var stack = new FlowLayoutPanel
            {
                Dock = DockStyle.Top,
                AutoSize = true,
                FlowDirection = FlowDirection.TopDown,
                WrapContents = false
            };

            var cardUpdate = MakeCard(760, 118);
            cardUpdate.Controls.Add(MakeHeading("Software Update (Always Available In-App — No CMD / No OTP)", 16, 12));
            _lblUpdateInfo = MakeMuted("Always available — updates silently in-app from GitHub Releases (or local folder), preserves all settings, and reopens automatically.", 16, 40, 720);
            _lblUpdateInfo.Height = 28;
            _lblUpdateInfo.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            _btnSelfUpdate = MakeButton("Update FocusGuard Now", Teal, Color.White, 210, 34);
            _btnSelfUpdate.Location = new Point(16, 72);
            _btnSelfUpdate.Click += delegate { DoSelfUpdate("auto", _latestUpdateUrl); };
            _btnCheckUpdate = MakeButton("Check GitHub Releases", SubBg, TextPrimary, 190, 34);
            _btnCheckUpdate.Location = new Point(236, 72);
            _btnCheckUpdate.Click += delegate { DoCheckUpdate(); };
            cardUpdate.Controls.AddRange(new Control[] { _lblUpdateInfo, _btnSelfUpdate, _btnCheckUpdate });
            stack.Controls.Add(cardUpdate);

            var cardShield = MakeCard(760, 122);
            cardShield.Controls.Add(MakeHeading("Browser Policy & ACL Shield", 16, 12));
            _lblShieldInfo = MakeMuted("Checking shield state...", 16, 42, 720);
            _lblShieldInfo.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            _btnShieldLock = MakeButton("Activate / Re-Apply Shield Lock", Teal, Color.White, 225, 34);
            _btnShieldLock.Location = new Point(16, 72);
            _btnShieldLock.Click += delegate { DoLockShield(); };
            cardShield.Controls.AddRange(new Control[] { _lblShieldInfo, _btnShieldLock });
            stack.Controls.Add(cardShield);

            // 3-Mode Uninstall & Settings Protection (OFF by default -> 10s Are You Sure? -> Pick Mode)
            _cardPartner = MakeCard(760, 152);
            _cardPartner.Controls.Add(MakeHeading("Uninstall & Settings Protection", 16, 12));
            _lblPartnerState = new Label
            {
                Text = "Uninstall Protection: OFF (Default)",
                Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
                ForeColor = Orange,
                AutoSize = true,
                UseMnemonic = false,
                Location = new Point(16, 40)
            };
            _lblPartnerSub = MakeMuted("Turn ON Uninstall Protection to lock deleting rules, editing settings, and uninstalling behind a Master Password, Telegram Bot, or Email OTP.", 16, 62, 720);
            _lblPartnerSub.Height = 36;
            _lblPartnerSub.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            _btnEnableProtection = MakeButton("Enable Uninstall Protection", Teal, Color.White, 236, 34);
            _btnEnableProtection.Location = new Point(16, 104);
            _btnEnableProtection.Click += delegate { DoStartEnableProtection(); };

            _pnlModeTabs = new Panel
            {
                Location = new Point(16, 100),
                Size = new Size(728, 38),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
                Visible = false
            };
            _btnModePassword = MakeButton("Master Password", Teal, Color.White, 170, 32);
            _btnModePassword.Location = new Point(0, 2);
            _btnModePassword.Click += delegate { SelectPartnerTab("password"); };

            _btnModeTelegram = MakeButton("Telegram Bot", SubBg, TextPrimary, 170, 32);
            _btnModeTelegram.Location = new Point(180, 2);
            _btnModeTelegram.Click += delegate { SelectPartnerTab("telegram"); };

            _btnModeEmail = MakeButton("Email OTP", SubBg, TextPrimary, 170, 32);
            _btnModeEmail.Location = new Point(360, 2);
            _btnModeEmail.Click += delegate { SelectPartnerTab("email"); };

            _btnCancelEnableFlow = MakeButton("Cancel", SubBg, TextPrimary, 92, 32);
            _btnCancelEnableFlow.Location = new Point(544, 2);
            _btnCancelEnableFlow.Visible = false;
            _btnCancelEnableFlow.Click += delegate
            {
                _enablingProtectionFlow = false;
                _txtEnableMasterPass.Text = "";
                RenderStatus();
            };

            _pnlModeTabs.Controls.AddRange(new Control[] { _btnModePassword, _btnModeTelegram, _btnModeEmail, _btnCancelEnableFlow });

            _pnlModePassword = new Panel
            {
                Location = new Point(16, 144),
                Size = new Size(728, 128),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
                Visible = false
            };
            var lblPwDesc = MakeMuted("Deleting schedules/sites/channels, changing settings, and uninstalling require your Master Password (adding items & updating are always open).", 0, 4, 720);
            lblPwDesc.Height = 34;
            lblPwDesc.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            _lblEnableMasterPass = MakeFieldLabel("Set Master Password (min 8 chars)", 0, 42);
            _lblEnableMasterPass.Visible = false;
            _txtEnableMasterPass = MakeTextBox(0, 64, 280, "");
            _txtEnableMasterPass.UseSystemPasswordChar = true;
            _txtEnableMasterPass.Visible = false;
            _btnActivateMasterPass = MakeButton("Activate Master Password Protection", Teal, Color.White, 270, 34);
            _btnActivateMasterPass.Location = new Point(294, 61);
            _btnActivateMasterPass.Visible = false;
            _btnActivateMasterPass.Click += delegate { DoActivateMasterPassword(); };
            _btnSwitchToPassword = MakeButton("Switch Active Protection to Master Password", Orange, Color.White, 300, 34);
            _btnSwitchToPassword.Location = new Point(0, 42);
            _btnSwitchToPassword.Visible = false;
            _btnSwitchToPassword.Click += delegate { DoDisablePartner(); };
            _pnlModePassword.Controls.AddRange(new Control[] {
                lblPwDesc, _lblEnableMasterPass, _txtEnableMasterPass, _btnActivateMasterPass, _btnSwitchToPassword
            });

            _pnlPartnerSetup = new Panel
            {
                Location = new Point(16, 144),
                Size = new Size(728, 178),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
                Visible = false
            };

            _pnlTgManaged = new Panel
            {
                Location = new Point(0, 0),
                Size = new Size(728, 144),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
            };
            _lblTgRelayNote = MakeMuted("Zero-setup Telegram: generate a 1-click invite link, send it to your partner to tap Start, then verify the 6-digit code.", 0, 0, 720);
            _lblTgRelayNote.Height = 32;
            _lblTgRelayNote.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            _btnTgGenLink = MakeButton("1. Generate Partner Invite Link", Teal, Color.White, 224, 32);
            _btnTgGenLink.Location = new Point(0, 36);
            _btnTgGenLink.Click += delegate { DoStartRelayTelegramPair(); };
            _txtTgInviteLink = MakeTextBox(234, 39, 390, "");
            _txtTgInviteLink.ReadOnly = true;
            _txtTgInviteLink.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            _btnTgCopyLink = MakeButton("Copy Link", SubBg, TextPrimary, 92, 32);
            _btnTgCopyLink.Location = new Point(632, 36);
            _btnTgCopyLink.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _btnTgCopyLink.Click += delegate
            {
                if (!string.IsNullOrEmpty(_txtTgInviteLink.Text))
                {
                    try { Clipboard.SetText(_txtTgInviteLink.Text); ShowBanner("Partner Telegram invite link copied!", false); }
                    catch { }
                }
            };
            _btnTgCheckPair = MakeButton("2. Check Connected & Send 6-Digit Code", Orange, Color.White, 290, 32);
            _btnTgCheckPair.Location = new Point(0, 80);
            _btnTgCheckPair.Click += delegate { DoCheckRelayTelegramPair(); };
            _pnlTgManaged.Controls.AddRange(new Control[] {
                _lblTgRelayNote, _btnTgGenLink, _txtTgInviteLink, _btnTgCopyLink, _btnTgCheckPair
            });

            _pnlTgCustom = new Panel
            {
                Location = new Point(0, 0),
                Size = new Size(728, 122),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
                Visible = false
            };
            _pnlTgCustom.Controls.Add(MakeFieldLabel("Telegram Bot Token (from @BotFather)", 0, 0));
            _txtBotToken = MakeTextBox(0, 22, 540, "");
            _txtBotToken.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            _btnDetectChat = MakeButton("Auto-Detect Chat ID", SubBg, TextPrimary, 174, 30);
            _btnDetectChat.Location = new Point(552, 19);
            _btnDetectChat.Anchor = AnchorStyles.Top | AnchorStyles.Right;
            _btnDetectChat.Click += delegate { DoDetectPartnerChat(); };
            _pnlTgCustom.Controls.Add(MakeFieldLabel("Partner Name", 0, 58));
            _txtPartnerName = MakeTextBox(0, 80, 210, "");
            _pnlTgCustom.Controls.Add(MakeFieldLabel("Partner Chat ID", 226, 58));
            _txtChatId = MakeTextBox(226, 80, 210, "");
            _btnPartnerEnable = MakeButton("Send Test Code & Activate Telegram", Teal, Color.White, 256, 32);
            _btnPartnerEnable.Location = new Point(452, 77);
            _btnPartnerEnable.Click += delegate { DoStartPartnerSetup("telegram"); };
            _pnlTgCustom.Controls.AddRange(new Control[] {
                _txtBotToken, _btnDetectChat, _txtPartnerName, _txtChatId, _btnPartnerEnable
            });

            _chkTgCustom = MakeCheck("Advanced: Use my own Telegram Bot Token (@BotFather)", 0, 126);
            _chkTgCustom.CheckedChanged += delegate { UpdatePartnerCardLayout(); };
            _pnlPartnerSetup.Controls.AddRange(new Control[] { _pnlTgManaged, _pnlTgCustom, _chkTgCustom });

            _pnlEmailSetup = new Panel
            {
                Location = new Point(16, 144),
                Size = new Size(728, 274),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
                Visible = false
            };

            _pnlEmailManaged = new Panel
            {
                Location = new Point(0, 0),
                Size = new Size(728, 132),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
            };
            _lblEmailRelayNote = MakeMuted("Zero-setup Email: just enter your partner's email address once — no API key, no App Password, no extra signup.", 0, 0, 720);
            _lblEmailRelayNote.Height = 32;
            _lblEmailRelayNote.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            _pnlEmailManaged.Controls.Add(MakeFieldLabel("Partner Email Address", 0, 36));
            _txtManagedEmail = MakeTextBox(0, 58, 340, "");
            _pnlEmailManaged.Controls.Add(MakeFieldLabel("Partner Name", 358, 36));
            _txtManagedEmailName = MakeTextBox(358, 58, 220, "");
            _btnManagedEmailEnable = MakeButton("Send 6-Digit Code & Activate Email", Teal, Color.White, 256, 32);
            _btnManagedEmailEnable.Location = new Point(0, 92);
            _btnManagedEmailEnable.Click += delegate { DoStartManagedEmailSetup(); };
            _pnlEmailManaged.Controls.AddRange(new Control[] {
                _lblEmailRelayNote, _txtManagedEmail, _txtManagedEmailName, _btnManagedEmailEnable
            });

            _pnlEmailCustom = new Panel
            {
                Location = new Point(0, 0),
                Size = new Size(728, 232),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
                Visible = false
            };
            _pnlEmailCustom.Controls.Add(MakeFieldLabel("Email Service", 0, 2));
            _cboEmailService = new ComboBox
            {
                Location = new Point(108, 0),
                Width = 390,
                DropDownStyle = ComboBoxStyle.DropDownList,
                FlatStyle = FlatStyle.Flat,
                BackColor = SubBg,
                ForeColor = TextPrimary
            };
            _cboEmailService.Items.AddRange(new object[] {
                "Resend API (Free, No App Password — Recommended)",
                "Brevo API (Free, No App Password)",
                "Gmail / Yahoo SMTP (App Password)"
            });
            _cboEmailService.SelectedIndex = 0;
            _cboEmailService.SelectedIndexChanged += delegate { UpdateEmailServiceHints(); };

            _lblEmailGuide = MakeMuted("", 0, 32, 720);
            _lblEmailGuide.Height = 38;
            _lblEmailGuide.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;

            _pnlEmailCustom.Controls.Add(MakeFieldLabel("Partner Email Address", 0, 74));
            _txtPartnerEmail = MakeTextBox(0, 96, 360, "");
            _pnlEmailCustom.Controls.Add(MakeFieldLabel("Partner Name", 378, 74));
            _txtEmailPartnerName = MakeTextBox(378, 96, 260, "");

            _lblEmailSecret = MakeFieldLabel("Resend API Key (re_...)", 0, 130);
            _txtEmailAppPass = MakeTextBox(0, 152, 360, "");
            _txtEmailAppPass.UseSystemPasswordChar = true;
            _lblEmailSender = MakeFieldLabel("Sender Email (optional, blank = onboarding@resend.dev)", 378, 130);
            _txtSenderEmail = MakeTextBox(378, 152, 260, "");

            _btnEmailEnable = MakeButton("Send Test Code & Activate Email", Teal, Color.White, 256, 32);
            _btnEmailEnable.Location = new Point(0, 190);
            _btnEmailEnable.Click += delegate { DoStartPartnerSetup("email"); };

            _pnlEmailCustom.Controls.AddRange(new Control[] {
                _cboEmailService, _lblEmailGuide, _txtPartnerEmail, _txtEmailPartnerName,
                _lblEmailSecret, _txtEmailAppPass, _lblEmailSender, _txtSenderEmail, _btnEmailEnable
            });
            UpdateEmailServiceHints();

            _chkEmailCustom = MakeCheck("Advanced: Use my own Email API / Gmail SMTP", 0, 138);
            _chkEmailCustom.CheckedChanged += delegate { UpdatePartnerCardLayout(); };
            _pnlEmailSetup.Controls.AddRange(new Control[] { _pnlEmailManaged, _pnlEmailCustom, _chkEmailCustom });

            _pnlPartnerActive = new Panel
            {
                Location = new Point(16, 102),
                Size = new Size(728, 82),
                BackColor = CardBg,
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
                Visible = false
            };
            _chkPartnerAlerts = MakeCheck("Send automatic tamper & uninstall alerts to partner", 0, 4);
            _chkPartnerAlerts.Click += delegate
            {
                if (!IsEffectivelyUnlocked())
                {
                    ShowBanner("Unlock Settings with Partner OTP to change alert preferences.", true);
                }
            };
            _chkPartnerAlerts.CheckedChanged += delegate { SavePartnerAlertsFlag(_chkPartnerAlerts.Checked); };

            _btnEmergencyStart = MakeButton("Start 72h Emergency Escape", Orange, Color.White, 216, 34);
            _btnEmergencyStart.Location = new Point(0, 36);
            _btnEmergencyStart.Click += delegate { DoStartEmergencyEscape(); };

            _btnEmergencyCancel = MakeButton("Cancel 72h Cooldown", SubBg, TextPrimary, 196, 34);
            _btnEmergencyCancel.Location = new Point(0, 36);
            _btnEmergencyCancel.Visible = false;
            _btnEmergencyCancel.Click += delegate { DoCancelEmergencyEscape(); };

            _btnPartnerDisable = MakeButton("Switch to Master Password", Red, Color.White, 210, 34);
            _btnPartnerDisable.Location = new Point(228, 36);
            _btnPartnerDisable.Click += delegate { DoDisablePartner(); };

            _pnlPartnerActive.Controls.AddRange(new Control[] {
                _chkPartnerAlerts, _btnEmergencyStart, _btnEmergencyCancel, _btnPartnerDisable
            });

            _btnDisableProtection = MakeButton("Turn OFF Uninstall Protection", Red, Color.White, 236, 34);
            _btnDisableProtection.Location = new Point(16, 110);
            _btnDisableProtection.Visible = false;
            _btnDisableProtection.Click += delegate { DoDisableUninstallProtection(); };

            _cardPartner.Controls.AddRange(new Control[] {
                _lblPartnerState, _lblPartnerSub, _btnEnableProtection, _pnlModeTabs,
                _pnlModePassword, _pnlPartnerSetup, _pnlEmailSetup, _pnlPartnerActive, _btnDisableProtection
            });
            stack.Controls.Add(_cardPartner);

            var cardBackup = MakeCard(760, 114);
            cardBackup.Controls.Add(MakeHeading("Backup & Restore Settings (Offline JSON)", 16, 12));
            var lBack = MakeMuted("Export schedules, blocked sites, and YouTube channels (passwords never exported), or import a JSON backup.", 16, 40, 720);
            lBack.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            cardBackup.Controls.Add(lBack);
            _btnExportBackup = MakeButton("Export Settings Backup (.json)", SubBg, TextPrimary, 225, 34);
            _btnExportBackup.Location = new Point(16, 66);
            _btnExportBackup.Click += delegate { DoExportBackup(); };
            _btnImportBackup = MakeButton("Import Backup (.json)", Teal, Color.White, 190, 34);
            _btnImportBackup.Location = new Point(252, 66);
            _btnImportBackup.Click += delegate { DoImportBackup(); };
            cardBackup.Controls.AddRange(new Control[] { _btnExportBackup, _btnImportBackup });
            stack.Controls.Add(cardBackup);

            _pnlChangePass = MakeCard(760, 136);
            _pnlChangePass.Controls.Add(MakeHeading("Change Master Password", 16, 12));
            _pnlChangePass.Controls.Add(MakeFieldLabel("Current Master Password", 16, 42));
            _txtCurPass = MakeTextBox(16, 64, 260, "");
            _txtCurPass.UseSystemPasswordChar = true;
            _pnlChangePass.Controls.Add(MakeFieldLabel("New Master Password (min 8 chars)", 294, 42));
            _txtNewPass = MakeTextBox(294, 64, 260, "");
            _txtNewPass.UseSystemPasswordChar = true;
            _btnChangePass = MakeButton("Update Password", SubBg, TextPrimary, 160, 34);
            _btnChangePass.Location = new Point(572, 61);
            _btnChangePass.Click += delegate { DoChangePassword(); };
            _pnlChangePass.Controls.AddRange(new Control[] { _txtCurPass, _txtNewPass, _btnChangePass });
            stack.Controls.Add(_pnlChangePass);

            var cardDanger = MakeCard(760, 114);
            cardDanger.BackColor = Color.FromArgb(42, 18, 21);
            cardDanger.Controls.Add(MakeHeading("Uninstall FocusGuard", 16, 12));
            _lblUninstDesc = MakeMuted("Cleanly removes FocusGuardService, Watchdog, HKLM policies, hosts entries, and shortcuts. Requires Master Password.", 16, 40, 720);
            _lblUninstDesc.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
            cardDanger.Controls.Add(_lblUninstDesc);
            var btnUninst = MakeButton("Uninstall FocusGuard", Red, Color.White, 180, 34);
            btnUninst.Location = new Point(16, 68);
            btnUninst.Click += delegate { DoUninstall(); };
            cardDanger.Controls.Add(btnUninst);
            stack.Controls.Add(cardDanger);

            panel.Controls.Add(stack);
            BindStackCardWidths(panel, stack);
            return panel;
        }

        // --- Live Daemon Sync & Actions ---

        private void RefreshStatusAsync()
        {
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    var st = _api.GetStatus();
                    SafeUi(delegate
                    {
                        _status = st;
                        RenderStatus();
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate
                    {
                        _lblFocusState.Text = "Service Offline";
                        _lblFocusSub.Text = ex.Message;
                        _trayIcon.Text = "FocusGuard: Service Offline";
                    });
                }
            });
        }

        private void RunApiAction(string busyMsg, Func<Dictionary<string, object>> action, string successMsg)
        {
            ShowBanner(busyMsg, false);
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    var st = action();
                    SafeUi(delegate
                    {
                        if (st != null && st.ContainsKey("active")) _status = st;
                        UpdateAuthControls();
                        RenderStatus();
                        ShowBanner(successMsg, false);
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate
                    {
                        UpdateAuthControls();
                        ShowBanner(ex.Message, true);
                    });
                }
            });
        }

        private void StartQuickFocus(int minutes)
        {
            StartQuickFocusWithTargets(minutes, null);
        }

        private void StartQuickFocusWithTargets(int minutes, TargetSelection targets)
        {
            bool custom = targets != null && targets.CustomTargets && (targets.Domains.Count > 0 || targets.Apps.Count > 0);
            var doms = custom ? new List<string>(targets.Domains) : null;
            var apps = custom ? new List<string>(targets.Apps) : null;
            var labels = custom ? new Dictionary<string, string>(targets.AppLabels, StringComparer.OrdinalIgnoreCase) : null;
            string scopeTxt = custom ? (" (" + FormatTargetCounts(doms.Count, apps.Count) + ")") : "";
            RunApiAction("Starting Regular Lockout...",
                delegate { return _api.StartFocus(minutes, custom, doms, apps, labels); },
                string.Format("Regular Lockout active for {0} minutes{1}.", minutes, scopeTxt));
        }

        private static string FormatTargetCounts(int domainCount, int appCount)
        {
            var parts = new List<string>();
            if (domainCount > 0) parts.Add(string.Format("{0} site{1}", domainCount, domainCount == 1 ? "" : "s"));
            if (appCount > 0) parts.Add(string.Format("{0} software", appCount));
            return string.Join(" + ", parts.ToArray());
        }

        private string FormatTargetSummary(TargetSelection sel)
        {
            if (sel == null || !sel.CustomTargets || (sel.Domains.Count == 0 && sel.Apps.Count == 0))
            {
                return "Targets: All Blocked Sites & Software";
            }
            var parts = new List<string>();
            if (sel.Apps.Count > 0)
            {
                string firstApp = AppCatalog.ResolveDisplayName(sel.Apps[0], sel.AppLabels.Count > 0 ? sel.AppLabels : _serverAppLabels);
                if (sel.Apps.Count == 1) parts.Add("Software: " + firstApp);
                else parts.Add(string.Format("Software: {0} (+{1})", firstApp, sel.Apps.Count - 1));
            }
            if (sel.Domains.Count > 0)
            {
                if (sel.Domains.Count == 1) parts.Add("Sites: " + sel.Domains[0]);
                else parts.Add(string.Format("Sites: {0} (+{1})", sel.Domains[0], sel.Domains.Count - 1));
            }
            return string.Join("  |  ", parts.ToArray());
        }

        private string FormatRuleTargetsBadge(Dictionary<string, object> rule)
        {
            var domains = GetStringList(rule, "blockedDomains");
            var apps = GetStringList(rule, "blockedApps");
            bool custom = rule.ContainsKey("customTargets")
                ? GetBool(rule, "customTargets")
                : (domains.Count > 0 || apps.Count > 0);
            if (!custom || (domains.Count == 0 && apps.Count == 0)) return "All Sites & Software";

            var parts = new List<string>();
            if (apps.Count > 0)
            {
                string firstApp = AppCatalog.ResolveDisplayName(apps[0], _serverAppLabels);
                parts.Add(apps.Count == 1 ? ("App: " + firstApp) : string.Format("Apps: {0} (+{1})", firstApp, apps.Count - 1));
            }
            if (domains.Count > 0)
            {
                if (domains.Count == 1) parts.Add(domains[0]);
                else parts.Add(string.Format("{0} (+{1})", domains[0], domains.Count - 1));
            }
            return string.Join(" + ", parts.ToArray());
        }

        private static string NormalizeDomainInput(string raw)
        {
            if (string.IsNullOrWhiteSpace(raw)) return "";
            string s = raw.Trim().ToLowerInvariant();
            if (s.StartsWith("https://")) s = s.Substring(8);
            else if (s.StartsWith("http://")) s = s.Substring(7);
            int cut = s.IndexOfAny(new char[] { '/', '?', '#', ':' });
            if (cut >= 0) s = s.Substring(0, cut);
            if (s.StartsWith("www.")) s = s.Substring(4);
            s = s.Trim('.');
            if (s.Length < 3 || s.IndexOf('.') < 1 || s.IndexOf(' ') >= 0) return "";
            return s;
        }

        private sealed class PickerAppItem
        {
            public readonly string ExeName;
            public readonly string DisplayName;
            public PickerAppItem(string exeName, string displayName)
            {
                ExeName = exeName;
                DisplayName = displayName;
            }
            public override string ToString()
            {
                if (string.IsNullOrEmpty(DisplayName) || string.Equals(DisplayName, ExeName, StringComparison.OrdinalIgnoreCase))
                {
                    return ExeName;
                }
                return DisplayName + "  (" + ExeName + ")";
            }
        }

        private TargetSelection ShowTargetPickerDialog(string title, TargetSelection currentSelection)
        {
            var preDomains = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var preApps = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var localLabels = new Dictionary<string, string>(_serverAppLabels, StringComparer.OrdinalIgnoreCase);

            if (currentSelection != null)
            {
                foreach (var kv in currentSelection.AppLabels) localLabels[kv.Key] = kv.Value;
                for (int i = 0; i < currentSelection.Domains.Count; i++)
                {
                    string d = NormalizeDomainInput(currentSelection.Domains[i]);
                    if (!string.IsNullOrEmpty(d)) preDomains.Add(d);
                }
                for (int i = 0; i < currentSelection.Apps.Count; i++)
                {
                    string a = AppCatalog.NormalizeBlockableExe(currentSelection.Apps[i]);
                    if (!string.IsNullOrEmpty(a)) preApps.Add(a);
                }
            }

            var allDomains = new List<string>();
            var seenDomains = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var globalDomains = GetStringList(_status, "blockedDomains");
            for (int i = 0; i < globalDomains.Count; i++)
            {
                if (seenDomains.Add(globalDomains[i])) allDomains.Add(globalDomains[i]);
            }
            foreach (string extra in preDomains)
            {
                if (seenDomains.Add(extra)) allDomains.Add(extra);
            }

            var allApps = new List<string>();
            var seenApps = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var globalApps = GetStringList(_status, "blockedApps");
            for (int i = 0; i < globalApps.Count; i++)
            {
                string a = AppCatalog.NormalizeBlockableExe(globalApps[i]);
                if (!string.IsNullOrEmpty(a) && seenApps.Add(a)) allApps.Add(a);
            }
            foreach (string extra in preApps)
            {
                if (seenApps.Add(extra)) allApps.Add(extra);
            }

            List<InstalledSoftware> catalog = _installedApps.Count > 0 ? new List<InstalledSoftware>(_installedApps) : AppCatalog.GetCached();
            if (catalog.Count == 0)
            {
                RefreshInstalledSoftwareCatalog();
            }
            bool initiallyCustom = currentSelection != null && currentSelection.CustomTargets && (preDomains.Count > 0 || preApps.Count > 0);

            using (var dlg = new Form())
            {
                dlg.Text = title;
                dlg.FormBorderStyle = FormBorderStyle.FixedDialog;
                dlg.StartPosition = FormStartPosition.CenterParent;
                dlg.MaximizeBox = false;
                dlg.MinimizeBox = false;
                dlg.ShowInTaskbar = false;
                dlg.ClientSize = new Size(780, 534);
                dlg.BackColor = BgDark;
                dlg.ForeColor = TextPrimary;
                dlg.Font = new Font("Segoe UI", 9.5f);
                try { int useDark = 1; DwmSetWindowAttribute(dlg.Handle, 20, ref useDark, sizeof(int)); } catch { }

                var lblHead = MakeHeading(title, 18, 12);
                var radAll = new RadioButton
                {
                    Text = "Block ALL Configured Websites & Software / Apps (Default)",
                    Checked = !initiallyCustom,
                    AutoSize = true,
                    UseMnemonic = false,
                    ForeColor = TextPrimary,
                    Location = new Point(18, 44)
                };
                var radSel = new RadioButton
                {
                    Text = "Block ONLY Selected Websites & Software / Apps below",
                    Checked = initiallyCustom,
                    AutoSize = true,
                    UseMnemonic = false,
                    ForeColor = TextPrimary,
                    Location = new Point(18, 70)
                };

                // Left column: Websites
                var lblSitesCol = MakeFieldLabel("Websites", 18, 102);
                var clbSites = new CheckedListBox
                {
                    Location = new Point(18, 126),
                    Size = new Size(340, 274),
                    BackColor = SubBg,
                    ForeColor = TextPrimary,
                    BorderStyle = BorderStyle.FixedSingle,
                    CheckOnClick = true
                };
                for (int i = 0; i < allDomains.Count; i++)
                {
                    clbSites.Items.Add(allDomains[i], preDomains.Contains(allDomains[i]));
                }
                clbSites.ItemCheck += delegate { radSel.Checked = true; };

                var btnSitesAll = MakeButton("Select All", SubBg, TextPrimary, 92, 26);
                btnSitesAll.Location = new Point(18, 406);
                btnSitesAll.Click += delegate
                {
                    radSel.Checked = true;
                    for (int i = 0; i < clbSites.Items.Count; i++) clbSites.SetItemChecked(i, true);
                };

                var btnSitesClear = MakeButton("Clear", SubBg, TextPrimary, 76, 26);
                btnSitesClear.Location = new Point(116, 406);
                btnSitesClear.Click += delegate
                {
                    for (int i = 0; i < clbSites.Items.Count; i++) clbSites.SetItemChecked(i, false);
                };

                var txtCustomSite = MakeTextBox(18, 442, 232, "");
                var btnAddSite = MakeButton("+ Add Site", Teal, Color.White, 100, 28);
                btnAddSite.Location = new Point(258, 440);
                btnAddSite.Click += delegate
                {
                    string clean = NormalizeDomainInput(txtCustomSite.Text);
                    if (string.IsNullOrEmpty(clean))
                    {
                        MessageBox.Show(dlg, "Enter a valid website domain (e.g. reddit.com).", "Invalid Website", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                        return;
                    }
                    int existingIdx = -1;
                    for (int i = 0; i < clbSites.Items.Count; i++)
                    {
                        if (string.Equals(clbSites.Items[i].ToString(), clean, StringComparison.OrdinalIgnoreCase))
                        {
                            existingIdx = i;
                            break;
                        }
                    }
                    if (existingIdx >= 0) clbSites.SetItemChecked(existingIdx, true);
                    else clbSites.Items.Add(clean, true);
                    radSel.Checked = true;
                    txtCustomSite.Text = "";
                };

                // Right column: Installed PC Software / Apps (Live partial-name search)
                var lblAppsCol = MakeFieldLabel("PC Software / Apps (Search Installed)", 378, 102);
                var txtAppQuery = MakeTextBox(378, 126, 224, "");
                var btnSelectMatch = MakeButton("+ Select", Teal, Color.White, 78, 28);
                btnSelectMatch.Location = new Point(608, 124);
                var btnRefreshCat = MakeButton("Refresh", SubBg, TextPrimary, 70, 28);
                btnRefreshCat.Location = new Point(692, 124);

                var lstMatches = MakeListBox(378, 158, 384, 128);
                var lblSelApps = MakeFieldLabel("Selected / Configured Software", 378, 294);
                var clbApps = new CheckedListBox
                {
                    Location = new Point(378, 318),
                    Size = new Size(384, 150),
                    BackColor = SubBg,
                    ForeColor = TextPrimary,
                    BorderStyle = BorderStyle.FixedSingle,
                    CheckOnClick = true
                };
                for (int i = 0; i < allApps.Count; i++)
                {
                    string exe = allApps[i];
                    string name = AppCatalog.ResolveDisplayName(exe, localLabels);
                    localLabels[exe] = name;
                    clbApps.Items.Add(new PickerAppItem(exe, name), preApps.Contains(exe));
                }
                clbApps.ItemCheck += delegate { radSel.Checked = true; };

                var currentMatches = new List<InstalledSoftware>();
                MethodInvoker populateMatches = delegate
                {
                    string q = txtAppQuery.Text.Trim();
                    currentMatches.Clear();
                    var found = AppCatalog.FilterSuggestions(catalog, q, null, 60);
                    currentMatches.AddRange(found);
                    lstMatches.BeginUpdate();
                    lstMatches.Items.Clear();
                    for (int i = 0; i < currentMatches.Count; i++)
                    {
                        lstMatches.Items.Add(currentMatches[i].DisplayLabel);
                    }
                    if (lstMatches.Items.Count > 0) lstMatches.SelectedIndex = 0;
                    lstMatches.EndUpdate();
                };

                Action<InstalledSoftware> checkOrAddApp = delegate(InstalledSoftware sw)
                {
                    if (sw == null) return;
                    localLabels[sw.ExeName] = sw.Name;
                    int foundIdx = -1;
                    for (int i = 0; i < clbApps.Items.Count; i++)
                    {
                        var pi = clbApps.Items[i] as PickerAppItem;
                        if (pi != null && string.Equals(pi.ExeName, sw.ExeName, StringComparison.OrdinalIgnoreCase))
                        {
                            foundIdx = i;
                            break;
                        }
                    }
                    if (foundIdx >= 0) clbApps.SetItemChecked(foundIdx, true);
                    else clbApps.Items.Add(new PickerAppItem(sw.ExeName, sw.Name), true);
                    radSel.Checked = true;
                };

                MethodInvoker addCurrentAppQuery = delegate
                {
                    InstalledSoftware chosen = null;
                    if (lstMatches.SelectedIndex >= 0 && lstMatches.SelectedIndex < currentMatches.Count)
                    {
                        chosen = currentMatches[lstMatches.SelectedIndex];
                    }
                    else if (!string.IsNullOrWhiteSpace(txtAppQuery.Text))
                    {
                        chosen = AppCatalog.ResolveInput(txtAppQuery.Text, catalog, null);
                    }
                    if (chosen == null)
                    {
                        MessageBox.Show(dlg, "Pick a matching installed software or type a valid .exe filename (Windows system processes cannot be blocked).", "Software Not Found", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                        return;
                    }
                    checkOrAddApp(chosen);
                    txtAppQuery.Text = "";
                };

                txtAppQuery.TextChanged += delegate
                {
                    if (!string.IsNullOrWhiteSpace(txtAppQuery.Text)) radSel.Checked = true;
                    populateMatches();
                };
                txtAppQuery.KeyDown += delegate(object sender, KeyEventArgs e)
                {
                    if (e.KeyCode == Keys.Enter)
                    {
                        e.SuppressKeyPress = true;
                        addCurrentAppQuery();
                    }
                };
                lstMatches.DoubleClick += delegate { addCurrentAppQuery(); };
                btnSelectMatch.Click += delegate { addCurrentAppQuery(); };
                btnRefreshCat.Click += delegate
                {
                    btnRefreshCat.Enabled = false;
                    AppCatalog.RefreshAsync(delegate(List<InstalledSoftware> refreshed)
                    {
                        SafeUi(delegate { _installedApps = refreshed ?? new List<InstalledSoftware>(); });
                        if (!dlg.IsDisposed && dlg.IsHandleCreated)
                        {
                            dlg.BeginInvoke((MethodInvoker)delegate
                            {
                                catalog = refreshed ?? new List<InstalledSoftware>();
                                btnRefreshCat.Enabled = true;
                                populateMatches();
                            });
                        }
                    });
                };

                populateMatches();
                if (catalog.Count == 0)
                {
                    AppCatalog.RefreshAsync(delegate(List<InstalledSoftware> refreshed)
                    {
                        SafeUi(delegate { _installedApps = refreshed ?? new List<InstalledSoftware>(); });
                        if (!dlg.IsDisposed && dlg.IsHandleCreated)
                        {
                            dlg.BeginInvoke((MethodInvoker)delegate
                            {
                                catalog = refreshed ?? new List<InstalledSoftware>();
                                populateMatches();
                            });
                        }
                    });
                }

                var btnCancel = MakeButton("Cancel", SubBg, TextPrimary, 110, 34);
                btnCancel.Location = new Point(534, 484);
                btnCancel.DialogResult = DialogResult.Cancel;

                var btnApply = MakeButton("Apply", Teal, Color.White, 110, 34);
                btnApply.Location = new Point(652, 484);
                btnApply.Click += delegate
                {
                    if (radSel.Checked && clbSites.CheckedItems.Count == 0 && clbApps.CheckedItems.Count == 0)
                    {
                        MessageBox.Show(dlg, "Check at least one website or software/app, or choose Block ALL Configured Websites & Software.", "No Targets Selected", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                        return;
                    }
                    dlg.DialogResult = DialogResult.OK;
                    dlg.Close();
                };

                dlg.Controls.AddRange(new Control[] {
                    lblHead, radAll, radSel,
                    lblSitesCol, clbSites, btnSitesAll, btnSitesClear, txtCustomSite, btnAddSite,
                    lblAppsCol, txtAppQuery, btnSelectMatch, btnRefreshCat, lstMatches, lblSelApps, clbApps,
                    btnCancel, btnApply
                });
                dlg.CancelButton = btnCancel;
                if (dlg.ShowDialog(this) != DialogResult.OK) return null;

                var result = new TargetSelection();
                result.CustomTargets = radSel.Checked;
                if (radSel.Checked)
                {
                    for (int i = 0; i < clbSites.CheckedItems.Count; i++)
                    {
                        result.Domains.Add(clbSites.CheckedItems[i].ToString());
                    }
                    for (int i = 0; i < clbApps.CheckedItems.Count; i++)
                    {
                        var pi = clbApps.CheckedItems[i] as PickerAppItem;
                        if (pi != null)
                        {
                            result.Apps.Add(pi.ExeName);
                            result.AppLabels[pi.ExeName] = pi.DisplayName;
                        }
                    }
                }
                return result;
            }
        }

        private bool IsPartnerEnabled()
        {
            return GetBool(GetDict(_status, "partner"), "enabled");
        }

        private bool ShowAreYouSureDialog(string title, string description, Color accentColor)
        {
            return ShowAreYouSureDialog(title, description, accentColor, "No");
        }

        private bool ShowAreYouSureDialog(string title, string description, Color accentColor, string cancelText)
        {
            using (var dlg = new Form())
            {
                dlg.Text = "FocusGuard — Defense Shield";
                dlg.FormBorderStyle = FormBorderStyle.FixedDialog;
                dlg.StartPosition = FormStartPosition.CenterParent;
                dlg.MaximizeBox = false;
                dlg.MinimizeBox = false;
                dlg.ShowInTaskbar = false;
                dlg.ClientSize = new Size(460, 232);
                dlg.BackColor = BgDark;
                dlg.ForeColor = TextPrimary;
                try { int useDark = 1; DwmSetWindowAttribute(dlg.Handle, 20, ref useDark, sizeof(int)); } catch { }

                var lblTag = new Label
                {
                    Text = "FOCUS DEFENSE SHIELD — ARE YOU SURE?",
                    Font = new Font("Segoe UI", 9f, FontStyle.Bold),
                    ForeColor = accentColor,
                    Location = new Point(20, 16),
                    AutoSize = true,
                    UseMnemonic = false
                };
                var lblTitle = new Label
                {
                    Text = title,
                    Font = new Font("Segoe UI", 13f, FontStyle.Bold),
                    ForeColor = TextPrimary,
                    Location = new Point(20, 40),
                    Size = new Size(420, 28),
                    UseMnemonic = false
                };
                var lblBody = new Label
                {
                    Text = description,
                    Font = new Font("Segoe UI", 9.5f),
                    ForeColor = TextMuted,
                    Location = new Point(20, 74),
                    Size = new Size(420, 62),
                    UseMnemonic = false
                };
                var lblHint = new Label
                {
                    Text = "Pause 10 seconds to confirm you genuinely need this change.",
                    Font = new Font("Segoe UI", 8.5f, FontStyle.Bold),
                    ForeColor = Orange,
                    Location = new Point(20, 144),
                    Size = new Size(420, 20),
                    UseMnemonic = false
                };

                var btnCancel = MakeButton(cancelText, SubBg, TextPrimary, 190, 36);
                btnCancel.Location = new Point(20, 178);
                btnCancel.DialogResult = DialogResult.Cancel;

                var btnProceed = MakeButton("Wait 10s...", accentColor, Color.White, 218, 36);
                btnProceed.Location = new Point(222, 178);
                btnProceed.Enabled = false;
                btnProceed.DialogResult = DialogResult.OK;

                int remaining = 10;
                var countdown = new System.Windows.Forms.Timer { Interval = 1000 };
                countdown.Tick += delegate
                {
                    remaining--;
                    if (remaining <= 0)
                    {
                        countdown.Stop();
                        btnProceed.Text = "Yes, I'm Sure — Continue";
                        btnProceed.Enabled = true;
                        lblHint.Text = "Countdown complete. Click Continue to proceed, or No to cancel.";
                        lblHint.ForeColor = TextMuted;
                    }
                    else
                    {
                        btnProceed.Text = string.Format("Wait {0}s...", remaining);
                    }
                };
                dlg.Shown += delegate { countdown.Start(); };
                dlg.FormClosed += delegate
                {
                    countdown.Stop();
                    countdown.Dispose();
                };

                dlg.Controls.AddRange(new Control[] { lblTag, lblTitle, lblBody, lblHint, btnCancel, btnProceed });
                dlg.CancelButton = btnCancel;
                return dlg.ShowDialog(this) == DialogResult.OK;
            }
        }

        private void PromptUnlock()
        {
            if (!ShowAreYouSureDialog("Unlock FocusGuard Settings?",
                "Unlocking lets you delete schedules, remove blocked websites/channels, or change protection rules.\r\nAdding new rules or updating FocusGuard never requires unlocking.", Orange))
            {
                return;
            }
            string secret = ShowApprovalDialog("Unlock FocusGuard Settings",
                "Enter your Master Password:", "Unlock", Teal, "unlock", true);
            if (string.IsNullOrEmpty(secret)) return;

            ShowBanner("Verifying credentials...", false);
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    _api.Login(secret);
                    var st = _api.GetStatus();
                    SafeUi(delegate
                    {
                        _status = st;
                        UpdateAuthControls();
                        RenderStatus();
                        ShowBanner("Settings unlocked for 10 minutes.", false);
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate { ShowBanner(ex.Message, true); });
                }
            });
        }

        private void DoLogout()
        {
            ThreadPool.QueueUserWorkItem(delegate
            {
                _api.Logout();
                SafeUi(delegate
                {
                    UpdateAuthControls();
                    RenderStatus();
                    ShowBanner("Settings locked.", false);
                });
            });
        }

        private void DoCheckUpdate()
        {
            ShowBanner("Checking GitHub Releases for updates...", false);
            if (_btnCheckUpdate != null) _btnCheckUpdate.Enabled = false;
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    var res = _api.CheckForUpdate();
                    string curVer = GetStr(res, "currentVersion", "");
                    string latestVer = GetStr(res, "latestVersion", curVer);
                    bool hasUpd = GetBool(res, "updateAvailable");
                    bool pendingAsset = GetBool(res, "pendingAsset");
                    string dlUrl = GetStr(res, "downloadUrl", "");
                    SafeUi(delegate
                    {
                        if (_btnCheckUpdate != null) _btnCheckUpdate.Enabled = true;
                        _latestUpdateUrl = hasUpd ? dlUrl : "";
                        if (hasUpd)
                        {
                            _lblUpdateInfo.Text = string.Format("New update available: {0} (current v{1}). Click \"Update FocusGuard Now\" to install in-app.", latestVer, curVer);
                            ShowBanner(string.Format("Update available: {0}! Click Update FocusGuard Now (no OTP required).", latestVer), false);
                        }
                        else if (pendingAsset)
                        {
                            ShowBanner("", false);
                            MessageBox.Show(this,
                                string.Format("FocusGuard {0} is on GitHub, but no newer Windows ZIP is ready yet (either CI is still building or {0} is an Android-only release).\n\nIf you just published a Windows update, try again in ~2 minutes.", latestVer),
                                "FocusGuard Update", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                        }
                        else
                        {
                            ShowBanner("", false);
                            MessageBox.Show(this,
                                string.Format("You are up to date!\n\nFocusGuard v{0} is already the latest version.", curVer),
                                "FocusGuard Update", MessageBoxButtons.OK, MessageBoxIcon.Information);
                        }
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate
                    {
                        if (_btnCheckUpdate != null) _btnCheckUpdate.Enabled = true;
                        ShowBanner("Update check failed: " + ex.Message, true);
                    });
                }
            });
        }

        private void DoSelfUpdate()
        {
            DoSelfUpdate("auto", _latestUpdateUrl);
        }

        private void DoSelfUpdate(string mode, string downloadUrl)
        {
            ShowBanner("Checking for FocusGuard updates...", false);
            if (_btnSelfUpdate != null) _btnSelfUpdate.Enabled = false;
            if (_btnCheckUpdate != null) _btnCheckUpdate.Enabled = false;
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    var chk = _api.CheckForUpdate();
                    bool hasUpd = GetBool(chk, "updateAvailable");
                    string curVer = GetStr(chk, "currentVersion", "");
                    string latestVer = GetStr(chk, "latestVersion", curVer);
                    string recMode = GetStr(chk, "recommendedMode", "auto");
                    string dlUrl = GetStr(chk, "downloadUrl", "");

                    if (!hasUpd)
                    {
                        bool pendingAsset = GetBool(chk, "pendingAsset");
                        SafeUi(delegate
                        {
                            if (_btnSelfUpdate != null) _btnSelfUpdate.Enabled = true;
                            if (_btnCheckUpdate != null) _btnCheckUpdate.Enabled = true;
                            _latestUpdateUrl = "";
                            ShowBanner("", false);
                            if (pendingAsset)
                            {
                                MessageBox.Show(this,
                                    string.Format("FocusGuard {0} is on GitHub, but no newer Windows ZIP is ready yet (either CI is still building or {0} is an Android-only release).\n\nIf you just published a Windows update, try again in ~2 minutes.", latestVer),
                                    "FocusGuard Update", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                            }
                            else
                            {
                                MessageBox.Show(this,
                                    string.Format("You are up to date!\n\nFocusGuard v{0} is already the latest version.", curVer),
                                    "FocusGuard Update", MessageBoxButtons.OK, MessageBoxIcon.Information);
                            }
                        });
                        return;
                    }

                    SafeUi(delegate
                    {
                        ShowBanner(string.Format("Updating FocusGuard to {0} (no CMD / no OTP)... App will reopen automatically.", latestVer), false);
                    });

                    string effectiveMode = (recMode == "github" || recMode == "local") ? recMode : mode;
                    string effectiveUrl = !string.IsNullOrEmpty(dlUrl) ? dlUrl : downloadUrl;
                    _api.TriggerSelfUpdate(effectiveMode, effectiveUrl);
                    SafeUi(delegate
                    {
                        try
                        {
                            // Launch a hidden watcher in this interactive desktop session (Session 1) to reopen FocusGuardApp.exe once SYSTEM finishes rebuilding it.
                            string psCmd =
                                "Start-Sleep -Seconds 2; " +
                                "for ($i = 0; $i -lt 300; $i++) { " +
                                "  if (-not (Test-Path 'C:\\ProgramData\\FocusGuard\\updating.lock')) { " +
                                "    try { Invoke-RestMethod 'http://127.0.0.1:48291/api/status' -TimeoutSec 2 | Out-Null; " +
                                "      if (Test-Path 'C:\\ProgramData\\FocusGuard\\app\\FocusGuardApp.exe') { " +
                                "        Start-Process 'C:\\ProgramData\\FocusGuard\\app\\FocusGuardApp.exe'; break " +
                                "      } } catch { } " +
                                "  } " +
                                "  Start-Sleep -Milliseconds 1000 " +
                                "}";
                            var psi = new ProcessStartInfo
                            {
                                FileName = "powershell.exe",
                                Arguments = "-NoProfile -WindowStyle Hidden -Command \"" + psCmd + "\"",
                                UseShellExecute = false,
                                CreateNoWindow = true,
                                WindowStyle = ProcessWindowStyle.Hidden
                            };
                            Process.Start(psi);
                        }
                        catch { }
                        ProcessGuard.PrepareForGracefulExit();
                        _exiting = true;
                        Close();
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate
                    {
                        if (_btnSelfUpdate != null) _btnSelfUpdate.Enabled = true;
                        if (_btnCheckUpdate != null) _btnCheckUpdate.Enabled = true;
                        ShowBanner(ex.Message, true);
                    });
                }
            });
        }

        private void DoLockShield()
        {
            if (!IsEffectivelyUnlocked())
            {
                PromptUnlock();
                return;
            }
            RunApiAction("Activating Shield Lock...", delegate { return _api.LockShield(); },
                "Shield Lock activated (HKLM browser policies & ACLs applied).");
        }

        private void ToggleSelectedSchedule()
        {
            int idx = _lstSchedules.SelectedIndex;
            var list = GetDictList(_status, "schedules");
            if (idx < 0 || idx >= list.Count) return;
            list[idx]["enabled"] = !GetBool(list[idx], "enabled");
            var patch = new Dictionary<string, object>();
            patch["schedules"] = list;
            RunApiAction("Saving schedule...", delegate { return _api.PutConfig(patch); }, "Schedule updated.");
        }

        private void RemoveSelectedSchedule()
        {
            int idx = _lstSchedules.SelectedIndex;
            var list = GetDictList(_status, "schedules");
            if (idx < 0 || idx >= list.Count) return;
            list.RemoveAt(idx);
            var patch = new Dictionary<string, object>();
            patch["schedules"] = list;
            RunApiAction("Removing schedule...", delegate { return _api.PutConfig(patch); }, "Schedule removed.");
        }

        private void StartCustomRegularLockout()
        {
            int mins = ((int)_numRegHours.Value * 60) + (int)_numRegMins.Value;
            if (mins < 1 || mins > 4320)
            {
                ShowBanner("Choose a Regular Lockout duration between 1 minute and 72 hours.", true);
                return;
            }
            var t = _regNowTargets.Clone();
            bool custom = t.CustomTargets && (t.Domains.Count > 0 || t.Apps.Count > 0);
            RunApiAction("Starting Regular Lockout...",
                delegate { return _api.StartFocus(mins, custom, t.Domains, t.Apps, t.AppLabels); },
                string.Format("Regular Lockout active for {0}.", FormatDurationShort(mins)));
        }

        private void StartUntilTimeLockout()
        {
            DateTime now = DateTime.Now;
            DateTime pickedDate = _dtpRegUntilDate.Value.Date;
            DateTime pickedTime = _dtpRegUntil.Value;
            DateTime target = new DateTime(pickedDate.Year, pickedDate.Month, pickedDate.Day, pickedTime.Hour, pickedTime.Minute, 0, DateTimeKind.Local);
            if (pickedDate == now.Date && target <= now.AddMinutes(1))
            {
                target = target.AddDays(1);
            }
            if (target <= now.AddMinutes(1))
            {
                ShowBanner("Pick a future date and time (up to 31 days from now).", true);
                return;
            }
            long untilMs = (long)(target.ToUniversalTime() - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalMilliseconds;
            string label = target.Date == now.Date
                ? target.ToString("h:mm tt", CultureInfo.InvariantCulture)
                : target.ToString("MMM dd, h:mm tt", CultureInfo.InvariantCulture);
            var t = _regNowTargets.Clone();
            bool custom = t.CustomTargets && (t.Domains.Count > 0 || t.Apps.Count > 0);
            RunApiAction("Starting Regular Lockout...",
                delegate { return _api.StartFocusUntil(untilMs, custom, t.Domains, t.Apps, t.AppLabels); },
                "Regular Lockout active until " + label + ".");
        }

        private void AddRegularLockoutSchedule()
        {
            string name = _txtRegSchedName.Text.Trim();
            string start = _dtpRegSchedStart.Value.ToString("HH:mm", CultureInfo.InvariantCulture);
            string end = _dtpRegSchedEnd.Value.ToString("HH:mm", CultureInfo.InvariantCulture);
            if (string.IsNullOrEmpty(name))
            {
                ShowBanner("Enter a name for the Regular Lockout schedule.", true);
                return;
            }
            if (start == end)
            {
                ShowBanner("Start time and End time cannot be identical.", true);
                return;
            }
            var t = _regSchedTargets.Clone();
            bool custom = t.CustomTargets && (t.Domains.Count > 0 || t.Apps.Count > 0);
            if (_radRegDates.Checked)
            {
                DateTime fromD = _dtpRegFromDate.Value.Date;
                DateTime toD = _dtpRegToDate.Value.Date;
                bool repMonthly = _chkRegRepeatMonthly.Checked;
                if (!repMonthly && toD < fromD)
                {
                    ShowBanner("End date cannot be earlier than Start date.", true);
                    return;
                }
                string startDate = fromD.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
                string endDate = toD.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
                _txtRegSchedName.Text = "";
                _regSchedTargets = new TargetSelection();
                _lblRegSchedSites.Text = FormatTargetSummary(_regSchedTargets);
                RunApiAction("Adding Regular Lockout schedule...",
                    delegate { return _api.AddSchedule(name, "date_range", start, end, new List<int>(), startDate, endDate, repMonthly, custom, t.Domains, t.Apps, t.AppLabels); },
                    "Regular Lockout scheduled (" + FormatDateRangeLabel(startDate, endDate, repMonthly) + ", " + FormatTime12h(start) + " - " + FormatTime12h(end) + ").");
            }
            else
            {
                var days = new List<int>();
                for (int i = 0; i < 7; i++) if (_chkRegDays[i].Checked) days.Add(i);
                if (days.Count == 0)
                {
                    ShowBanner("Select at least one weekday.", true);
                    return;
                }
                _txtRegSchedName.Text = "";
                _regSchedTargets = new TargetSelection();
                _lblRegSchedSites.Text = FormatTargetSummary(_regSchedTargets);
                RunApiAction("Adding Regular Lockout schedule...",
                    delegate { return _api.AddSchedule(name, "weekly", start, end, days, "", "", false, custom, t.Domains, t.Apps, t.AppLabels); },
                    "Regular Lockout scheduled (" + FormatTime12h(start) + " - " + FormatTime12h(end) + ").");
            }
        }

        private int GetSelectedUsageWindowMinutes()
        {
            if (_cboUsageWindow == null) return 1440;
            if (_cboUsageWindow.SelectedIndex == 0) return 60;
            if (_cboUsageWindow.SelectedIndex == 1) return 120;
            if (_cboUsageWindow.SelectedIndex == 2) return 360;
            return 1440;
        }

        private void AddUsageRule()
        {
            string name = _txtUsageName.Text.Trim();
            if (string.IsNullOrEmpty(name))
            {
                ShowBanner("Enter a name for the Usage-Based Lockout rule.", true);
                return;
            }
            string scope = _cboUsageScope.SelectedIndex == 1 ? "all_browsers" : "distracting_sites";
            int limitMin = (int)_numUsageLimit.Value;
            int winMin = GetSelectedUsageWindowMinutes();
            int lockMin = (int)_numUsageLockMin.Value;
            if (limitMin > winMin)
            {
                ShowBanner("Usage limit cannot be greater than the tracking window.", true);
                return;
            }

            string activeMode = "always";
            var days = new List<int>();
            string startDate = "";
            string endDate = "";
            bool repMonthly = false;

            if (_radUsageWeekly.Checked)
            {
                activeMode = "weekly";
                for (int i = 0; i < 7; i++) if (_chkUsageDays[i].Checked) days.Add(i);
                if (days.Count == 0)
                {
                    ShowBanner("Select at least one weekday for the Usage-Based Lockout.", true);
                    return;
                }
            }
            else if (_radUsageDates.Checked)
            {
                activeMode = "date_range";
                DateTime fromD = _dtpUsageFromDate.Value.Date;
                DateTime toD = _dtpUsageToDate.Value.Date;
                repMonthly = _chkUsageRepeatMonthly.Checked;
                if (!repMonthly && toD < fromD)
                {
                    ShowBanner("End date cannot be earlier than Start date.", true);
                    return;
                }
                startDate = fromD.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
                endDate = toD.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
            }

            var t = _usageTargets.Clone();
            bool custom = t.CustomTargets && (t.Domains.Count > 0 || t.Apps.Count > 0);
            _txtUsageName.Text = "";
            _usageTargets = new TargetSelection();
            _lblUsageSites.Text = FormatTargetSummary(_usageTargets);
            RunApiAction("Adding Usage-Based Lockout...",
                delegate { return _api.AddUsageLockout(name, scope, limitMin, winMin, lockMin, activeMode, days, startDate, endDate, repMonthly, custom, t.Domains, t.Apps, t.AppLabels); },
                "Usage-Based Lockout rule added.");
        }

        private void ToggleSelectedUsageRule()
        {
            int idx = _lstUsageRules.SelectedIndex;
            var list = GetDictList(_status, "usageLockouts");
            if (idx < 0 || idx >= list.Count) return;
            list[idx]["enabled"] = !GetBool(list[idx], "enabled");
            var patch = new Dictionary<string, object>();
            patch["usageLockouts"] = list;
            RunApiAction("Updating usage lockout...", delegate { return _api.PutConfig(patch); }, "Usage-Based Lockout updated.");
        }

        private void RemoveSelectedUsageRule()
        {
            int idx = _lstUsageRules.SelectedIndex;
            var list = GetDictList(_status, "usageLockouts");
            if (idx < 0 || idx >= list.Count) return;
            list.RemoveAt(idx);
            var patch = new Dictionary<string, object>();
            patch["usageLockouts"] = list;
            RunApiAction("Removing usage lockout...", delegate { return _api.PutConfig(patch); }, "Usage-Based Lockout removed.");
        }

        private void AddSchedule()
        {
            string name = _txtSchedName.Text.Trim();
            string start = _dtpSchedStart.Value.ToString("HH:mm", CultureInfo.InvariantCulture);
            string end = _dtpSchedEnd.Value.ToString("HH:mm", CultureInfo.InvariantCulture);
            if (string.IsNullOrEmpty(name))
            {
                ShowBanner("Enter a schedule name.", true);
                return;
            }
            if (start == end)
            {
                ShowBanner("Start time and End time cannot be identical.", true);
                return;
            }

            var t = _schedTargets.Clone();
            bool custom = t.CustomTargets && (t.Domains.Count > 0 || t.Apps.Count > 0);
            if (_radSchedDates.Checked)
            {
                DateTime fromD = _dtpSchedFromDate.Value.Date;
                DateTime toD = _dtpSchedToDate.Value.Date;
                bool repMonthly = _chkSchedRepeatMonthly.Checked;
                if (!repMonthly && toD < fromD)
                {
                    ShowBanner("End date cannot be earlier than Start date.", true);
                    return;
                }
                string startDate = fromD.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
                string endDate = toD.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
                _txtSchedName.Text = "";
                _schedTargets = new TargetSelection();
                _lblSchedSites.Text = FormatTargetSummary(_schedTargets);
                RunApiAction("Adding date-range schedule...",
                    delegate { return _api.AddSchedule(name, "date_range", start, end, new List<int>(), startDate, endDate, repMonthly, custom, t.Domains, t.Apps, t.AppLabels); },
                    "Date schedule added (" + FormatDateRangeLabel(startDate, endDate, repMonthly) + ", " + FormatTime12h(start) + " - " + FormatTime12h(end) + ").");
            }
            else
            {
                var days = new List<int>();
                for (int i = 0; i < 7; i++) if (_chkDays[i].Checked) days.Add(i);
                if (days.Count == 0)
                {
                    ShowBanner("Select at least one day of the week.", true);
                    return;
                }
                _txtSchedName.Text = "";
                _schedTargets = new TargetSelection();
                _lblSchedSites.Text = FormatTargetSummary(_schedTargets);
                RunApiAction("Adding weekly schedule...",
                    delegate { return _api.AddSchedule(name, "weekly", start, end, days, "", "", false, custom, t.Domains, t.Apps, t.AppLabels); },
                    "Weekly schedule added (" + FormatTime12h(start) + " - " + FormatTime12h(end) + ").");
            }
        }

        private void AddDomain()
        {
            string raw = _txtDomain.Text.Trim();
            if (string.IsNullOrEmpty(raw)) return;
            _txtDomain.Text = "";
            RunApiAction("Adding domain...", delegate { return _api.AddDomain(raw); }, "Blocked site added.");
        }

        private void RemoveSelectedDomain()
        {
            int idx = _lstDomains.SelectedIndex;
            var list = GetStringList(_status, "blockedDomains");
            if (idx < 0 || idx >= list.Count) return;
            list.RemoveAt(idx);
            var patch = new Dictionary<string, object>();
            patch["blockedDomains"] = list;
            RunApiAction("Removing domain...", delegate { return _api.PutConfig(patch); }, "Domain removed.");
        }

        private void SaveYoutubeFlag(string key, bool val)
        {
            if (_syncingUi || !IsEffectivelyUnlocked()) return;
            var yt = new Dictionary<string, object>();
            yt[key] = val;
            var patch = new Dictionary<string, object>();
            patch["youtube"] = yt;
            RunApiAction("Saving YouTube rule...", delegate { return _api.PutConfig(patch); }, "YouTube Study setting saved.");
        }

        private void ResolveAndAddChannel(string fieldKey)
        {
            string input = _txtYtInput.Text.Trim();
            if (string.IsNullOrEmpty(input)) return;
            _txtYtInput.Text = "";

            ShowBanner("Resolving and adding YouTube channel...", false);
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    var st = _api.AddYoutubeChannel(fieldKey, input);
                    var added = GetDict(st, "addedChannel");
                    string label = GetStr(added, "name", input);
                    SafeUi(delegate
                    {
                        _status = st;
                        RenderStatus();
                        ShowBanner("Added " + label + ".", false);
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate { ShowBanner(ex.Message, true); });
                }
            });
        }

        private void RemoveSelectedChannel(string fieldKey, ListBox box, List<Dictionary<string, object>> visible)
        {
            int idx = box.SelectedIndex;
            if (idx < 0 || idx >= visible.Count) return;
            string targetId = GetStr(visible[idx], "id", "");
            string targetHandle = GetStr(visible[idx], "handle", "");

            if (fieldKey == "whitelistedChannels")
            {
                RunApiAction(
                    "Removing whitelisted channel...",
                    delegate { return _api.RemoveWhitelistedYoutubeChannel(targetId, targetHandle); },
                    "Channel removed from whitelist.");
                return;
            }

            var ytCur = GetDict(_status, "youtube");
            var full = GetDictList(ytCur, fieldKey);
            var kept = new List<Dictionary<string, object>>();
            for (int i = 0; i < full.Count; i++)
            {
                string cid = GetStr(full[i], "id", "");
                string ch = GetStr(full[i], "handle", "");
                if (!string.IsNullOrEmpty(targetId) && cid == targetId) continue;
                if (string.IsNullOrEmpty(targetId) && ch == targetHandle) continue;
                kept.Add(full[i]);
            }

            var ytPatch = new Dictionary<string, object>();
            ytPatch[fieldKey] = kept;
            var patch = new Dictionary<string, object>();
            patch["youtube"] = ytPatch;
            RunApiAction("Updating channel list...", delegate { return _api.PutConfig(patch); }, "Channel removed.");
        }

        private void DoExportBackup()
        {
            if (_status == null) return;
            using (var dlg = new SaveFileDialog())
            {
                dlg.Filter = "JSON Backup (*.json)|*.json";
                dlg.FileName = "focusguard-backup-" + DateTime.Now.ToString("yyyy-MM-dd") + ".json";
                if (dlg.ShowDialog(this) != DialogResult.OK) return;

                var payload = new Dictionary<string, object>();
                payload["format"] = "focusguard-backup";
                payload["version"] = 1;
                payload["exportedAt"] = DateTime.UtcNow.ToString("o");
                payload["blockedDomains"] = GetStringList(_status, "blockedDomains");
                payload["blockedApps"] = GetStringList(_status, "blockedApps");
                payload["appLabels"] = GetDict(_status, "appLabels");
                payload["schedules"] = GetDictList(_status, "schedules");
                payload["usageLockouts"] = GetDictList(_status, "usageLockouts");
                payload["youtube"] = GetDict(_status, "youtube");

                File.WriteAllText(dlg.FileName, _api.SerializeJson(payload), Encoding.UTF8);
                ShowBanner("Backup exported (passwords excluded).", false);
            }
        }

        private void DoImportBackup()
        {
            if (!IsEffectivelyUnlocked())
            {
                PromptUnlock();
                return;
            }
            using (var dlg = new OpenFileDialog())
            {
                dlg.Filter = "JSON Backup (*.json)|*.json";
                if (dlg.ShowDialog(this) != DialogResult.OK) return;

                try
                {
                    var parsed = _api.DeserializeDict(File.ReadAllText(dlg.FileName, Encoding.UTF8));
                    if (parsed == null) throw new InvalidOperationException("Invalid JSON file.");
                    var patch = new Dictionary<string, object>();
                    if (parsed.ContainsKey("blockedDomains")) patch["blockedDomains"] = parsed["blockedDomains"];
                    if (parsed.ContainsKey("blockedApps")) patch["blockedApps"] = parsed["blockedApps"];
                    if (parsed.ContainsKey("appLabels")) patch["appLabels"] = parsed["appLabels"];
                    if (parsed.ContainsKey("schedules")) patch["schedules"] = parsed["schedules"];
                    if (parsed.ContainsKey("usageLockouts")) patch["usageLockouts"] = parsed["usageLockouts"];
                    if (parsed.ContainsKey("youtube")) patch["youtube"] = parsed["youtube"];
                    if (patch.Count == 0) throw new InvalidOperationException("No FocusGuard settings found in file.");

                    RunApiAction("Importing backup...", delegate { return _api.PutConfig(patch); }, "Settings backup imported and enforced.");
                }
                catch (Exception ex)
                {
                    ShowBanner(ex.Message, true);
                }
            }
        }

        private void DoChangePassword()
        {
            string cur = _txtCurPass.Text;
            string next = _txtNewPass.Text;
            if (next.Length < 8)
            {
                ShowBanner("New password must be at least 8 characters.", true);
                return;
            }
            _txtCurPass.Text = "";
            _txtNewPass.Text = "";
            RunApiAction("Updating password...", delegate { _api.ChangePassword(cur, next); return null; }, "Master Password updated.");
        }

        private void DoStartRelayTelegramPair()
        {
            ShowBanner("Creating 1-click Telegram partner invite link...", false);
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    var res = _api.StartRelayTelegramPair();
                    string code = GetStr(res, "pairCode", "");
                    string link = GetStr(res, "inviteUrl", "");
                    SafeUi(delegate
                    {
                        _pendingTgPairCode = code;
                        _txtTgInviteLink.Text = link;
                        ShowBanner("Invite link ready! Send it to your partner, ask them to tap Start, then click Step 2.", false);
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate { ShowBanner(ex.Message, true); });
                }
            });
        }

        private void DoCheckRelayTelegramPair()
        {
            if (string.IsNullOrEmpty(_pendingTgPairCode))
            {
                ShowBanner("Click Step 1 (Generate Partner Invite Link) first.", true);
                return;
            }
            string pairCode = _pendingTgPairCode;
            ShowBanner("Checking if your partner tapped Start in Telegram...", false);
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    var res = _api.CheckRelayTelegramPair(pairCode);
                    if (!GetBool(res, "paired"))
                    {
                        SafeUi(delegate { ShowBanner("Waiting for partner... Ask them to open the invite link in Telegram and tap Start.", true); });
                        return;
                    }
                    string chatId = GetStr(res, "chatId", "");
                    string pToken = GetStr(res, "partnerToken", "");
                    string pName = GetStr(res, "name", "Partner");
                    _api.StartManagedPartnerSetup("telegram", chatId, pToken, pName);
                    SafeUi(delegate
                    {
                        ShowBanner("Partner connected (" + pName + ")! 6-digit verification code sent on Telegram.", false);
                        string code = ShowApprovalDialog(
                            "Verify Telegram Partner",
                            "A 6-digit code was sent to " + pName + " on Telegram. Ask them for the code and enter it below:",
                            "Activate Telegram", Teal, null, false);
                        if (string.IsNullOrEmpty(code)) return;
                        _pendingTgPairCode = "";
                        _txtTgInviteLink.Text = "";
                        _selectedPartnerTab = "telegram";
                        _partnerTabInitialized = true;
                        DoConfirmPartnerSetup(
                            "Activating Telegram Partner Lock...",
                            code.Trim(),
                            "Telegram Accountability Partner Lock activated! Uninstall Protection is now ON."
                        );
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate { ShowBanner(ex.Message, true); });
                }
            });
        }

        private void DoStartManagedEmailSetup()
        {
            string email = _txtManagedEmail.Text.Trim();
            string name = _txtManagedEmailName.Text.Trim();
            if (string.IsNullOrEmpty(name)) name = "Partner";
            if (string.IsNullOrEmpty(email))
            {
                ShowBanner("Enter your Partner's Email Address.", true);
                return;
            }
            ShowBanner("Sending 6-digit verification code to " + email + "...", false);
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    _api.StartManagedPartnerSetup("email", email, "", name);
                    SafeUi(delegate
                    {
                        ShowBanner("6-digit verification code sent to " + name + " (" + email + ").", false);
                        string code = ShowApprovalDialog(
                            "Verify Email Partner",
                            "A 6-digit code was sent to " + email + ". Ask " + name + " for the code and enter it below:",
                            "Activate Email", Teal, null, false);
                        if (string.IsNullOrEmpty(code)) return;
                        _txtManagedEmail.Text = "";
                        _selectedPartnerTab = "email";
                        _partnerTabInitialized = true;
                        DoConfirmPartnerSetup(
                            "Activating Email Partner Lock...",
                            code.Trim(),
                            "Email Accountability Partner Lock activated! Uninstall Protection is now ON."
                        );
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate { ShowBanner(ex.Message, true); });
                }
            });
        }

        private void DoDetectPartnerChat()
        {
            string token = _txtBotToken.Text.Trim();
            if (string.IsNullOrEmpty(token))
            {
                ShowBanner("Paste your Telegram Bot Token from @BotFather first.", true);
                return;
            }
            ShowBanner("Checking Telegram bot for latest /start message...", false);
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    var res = _api.DetectPartnerChat(token);
                    string chatId = GetStr(res, "chatId", "");
                    string name = GetStr(res, "name", "Partner");
                    SafeUi(delegate
                    {
                        _txtChatId.Text = chatId;
                        if (string.IsNullOrEmpty(_txtPartnerName.Text.Trim()))
                        {
                            _txtPartnerName.Text = name;
                        }
                        ShowBanner("Detected partner chat: " + name + " (" + chatId + "). Click Send Test Code & Enable.", false);
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate { ShowBanner(ex.Message, true); });
                }
            });
        }

        private void SelectPartnerTab(string mode)
        {
            _selectedPartnerTab = mode;
            _partnerTabInitialized = true;
            UpdatePartnerCardLayout();
        }

        private string GetSelectedEmailService()
        {
            if (_cboEmailService == null) return "resend";
            if (_cboEmailService.SelectedIndex == 1) return "brevo";
            if (_cboEmailService.SelectedIndex == 2) return "smtp";
            return "resend";
        }

        private void UpdateEmailServiceHints()
        {
            string svc = GetSelectedEmailService();
            if (svc == "brevo")
            {
                _lblEmailGuide.Text = "Create a free account at brevo.com -> SMTP & API -> API Keys (xkeysib-...). Verify sender email in Brevo Senders tab (300 free emails/day).";
                _lblEmailSecret.Text = "Brevo API Key (xkeysib-...)";
                _lblEmailSender.Text = "Verified Sender Email (optional, blank = Partner)";
            }
            else if (svc == "smtp")
            {
                _lblEmailGuide.Text = "Partner creates a 16-char Gmail App Password at myaccount.google.com/apppasswords (no Sent-folder leak when partner owns Gmail).";
                _lblEmailSecret.Text = "Gmail App Password (16 chars)";
                _lblEmailSender.Text = "Sender Gmail (optional, blank = Partner Email)";
            }
            else
            {
                _lblEmailGuide.Text = "Partner signs up free at resend.com -> API Keys -> Create Key (re_...). Sends to partner's Resend email with no App Password or custom domain.";
                _lblEmailSecret.Text = "Resend API Key (re_...)";
                _lblEmailSender.Text = "Sender Email (optional, blank = onboarding@resend.dev)";
            }
        }

        private void DoStartPartnerSetup(string provider)
        {
            bool isEmail = (provider == "email");
            string emailSvc = isEmail ? GetSelectedEmailService() : "";
            string channelName = isEmail ? "Email" : "Telegram";
            string secret = isEmail ? _txtEmailAppPass.Text.Trim() : _txtBotToken.Text.Trim();
            string target = isEmail ? _txtPartnerEmail.Text.Trim() : _txtChatId.Text.Trim();
            string sender = isEmail ? _txtSenderEmail.Text.Trim() : "";
            string name = isEmail ? _txtEmailPartnerName.Text.Trim() : _txtPartnerName.Text.Trim();
            if (string.IsNullOrEmpty(name)) name = "Partner";

            if (string.IsNullOrEmpty(secret) || string.IsNullOrEmpty(target))
            {
                ShowBanner(isEmail
                    ? "Enter Partner Email Address and your " + _lblEmailSecret.Text + "."
                    : "Enter both Telegram Bot Token and Partner Chat ID (or click Auto-Detect Chat ID).", true);
                return;
            }

            ShowBanner("Sending 6-digit verification code to " + name + " via " + channelName + "...", false);
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    _api.StartPartnerSetup(provider, secret, target, name, sender, emailSvc);
                    SafeUi(delegate
                    {
                        ShowBanner("Verification code sent to " + name + " via " + channelName + ".", false);
                        string code = ShowApprovalDialog(
                            "Verify " + channelName + " Partner",
                            "A 6-digit verification code was sent to " + name + " via " + channelName + ". Ask them for the code and enter it below:",
                            "Activate " + channelName, Teal, null, false);
                        if (string.IsNullOrEmpty(code)) return;

                        if (isEmail)
                        {
                            _txtEmailAppPass.Text = "";
                            _txtPartnerEmail.Text = "";
                            _txtSenderEmail.Text = "";
                        }
                        else
                        {
                            _txtBotToken.Text = "";
                            _txtChatId.Text = "";
                        }
                        _selectedPartnerTab = provider;
                        _partnerTabInitialized = true;
                        DoConfirmPartnerSetup(
                            "Activating " + channelName + " Accountability Partner Lock...",
                            code.Trim(),
                            channelName + " Accountability Partner Lock activated! Uninstall Protection is now ON."
                        );
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate { ShowBanner(ex.Message, true); });
                }
            });
        }

        private void DoImportScannedYoutubeChannels()
        {
            ShowBanner("Importing educational channels from your last YouTube scan...", false);
            if (_btnYtImportScan != null) _btnYtImportScan.Enabled = false;
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    var st = _api.ImportScannedEducationalChannels();
                    long added = GetLong(st, "addedCount");
                    long matched = GetLong(st, "matchedEducational");
                    long scanned = GetLong(st, "totalScanned");
                    SafeUi(delegate
                    {
                        if (_btnYtImportScan != null) _btnYtImportScan.Enabled = true;
                        _status = st;
                        RenderStatus();
                        string msg = added > 0
                            ? string.Format("Added {0} educational YouTube channels ({1} educational matched from {2} scanned).", added, matched, scanned)
                            : string.Format("All {0} matched educational channels from {1} scanned subscriptions are already whitelisted.", matched, scanned);
                        ShowBanner(msg, false);
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate
                    {
                        if (_btnYtImportScan != null) _btnYtImportScan.Enabled = true;
                        ShowBanner(ex.Message, true);
                    });
                }
            });
        }

        private void DoStartEnableProtection()
        {
            if (!ShowAreYouSureDialog("Enable Uninstall Protection?",
                "Once enabled, deleting schedules/sites/channels, changing settings, and uninstalling FocusGuard will require your chosen protection method.\r\nWait 10 seconds and tap Yes to choose Master Password, Telegram, or Email.", Teal, "No"))
            {
                return;
            }
            _enablingProtectionFlow = true;
            _selectedPartnerTab = "password";
            _partnerTabInitialized = true;
            RenderStatus();
            ShowBanner("Step 2: Choose Master Password, Telegram Bot, or Email OTP below.", false);
        }

        private void DoActivateMasterPassword()
        {
            string pw = _txtEnableMasterPass.Text;
            bool hasPw = GetBool(_status, "hasMasterPassword");
            if (string.IsNullOrEmpty(pw) && !hasPw)
            {
                ShowBanner("Enter a Master Password (at least 8 characters).", true);
                return;
            }
            if (!string.IsNullOrEmpty(pw) && pw.Length < 8)
            {
                ShowBanner("Master Password must be at least 8 characters.", true);
                return;
            }
            ShowBanner("Enabling Master Password Uninstall Protection...", false);
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    var st = _api.EnablePasswordProtection(pw);
                    _api.ClearToken();
                    SafeUi(delegate
                    {
                        _txtEnableMasterPass.Text = "";
                        _enablingProtectionFlow = false;
                        _status = st;
                        RenderStatus();
                        ShowBanner("Uninstall Protection is now ON (Master Password mode).", false);
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate { ShowBanner(ex.Message, true); });
                }
            });
        }

        private void DoConfirmPartnerSetup(string busyText, string code, string okText)
        {
            bool wasOff = !_protectionEnabled;
            ShowBanner(busyText, false);
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    var st = _api.ConfirmPartnerSetup(code);
                    if (wasOff) _api.ClearToken();
                    SafeUi(delegate
                    {
                        _enablingProtectionFlow = false;
                        _status = st;
                        RenderStatus();
                        ShowBanner(okText, false);
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate { ShowBanner(ex.Message, true); });
                }
            });
        }

        private void DoDisableUninstallProtection()
        {
            if (!_api.IsUnlocked)
            {
                PromptUnlock();
                return;
            }
            if (!ShowAreYouSureDialog("Turn OFF Uninstall Protection?",
                "Disabling Uninstall Protection allows deleting rules, editing settings, and uninstalling FocusGuard without a password or Partner OTP.\r\nTake 10 seconds before turning protection OFF.", Red))
            {
                return;
            }
            ShowBanner("Turning OFF Uninstall Protection...", false);
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    var st = _api.DisableUninstallProtection();
                    _api.ClearToken();
                    SafeUi(delegate
                    {
                        _enablingProtectionFlow = false;
                        _status = st;
                        RenderStatus();
                        ShowBanner("Uninstall Protection is now OFF.", false);
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate { ShowBanner(ex.Message, true); });
                }
            });
        }

        private void SavePartnerAlertsFlag(bool enabled)
        {
            if (_syncingUi || !IsEffectivelyUnlocked()) return;
            var p = new Dictionary<string, object>();
            p["alertsEnabled"] = enabled;
            var patch = new Dictionary<string, object>();
            patch["partner"] = p;
            RunApiAction("Saving Telegram alert setting...", delegate { return _api.PutConfig(patch); }, "Telegram alert preference saved.");
        }

        private void DoStartEmergencyEscape()
        {
            if (!ShowAreYouSureDialog("Start 72-Hour Emergency Escape?",
                "FocusGuard will immediately notify your Accountability Partner.\r\nIf not cancelled, Master Password unlock will open after 72 hours.", Red))
            {
                return;
            }
            RunApiAction("Starting 72h Emergency Escape...", delegate { return _api.StartEmergencyEscape(); },
                "72-hour Emergency Escape started. Your partner has been notified.");
        }

        private void DoCancelEmergencyEscape()
        {
            RunApiAction("Cancelling 72h Emergency Escape...", delegate { return _api.CancelEmergencyEscape(); },
                "72-hour Emergency Escape cancelled.");
        }

        private void DoDisablePartner()
        {
            if (!ShowAreYouSureDialog("Switch Protection Back to Master Password?",
                "Disabling Accountability Partner protection weakens uninstall & settings security.\r\nYour partner will receive a final alert.", Red))
            {
                return;
            }
            _selectedPartnerTab = "password";
            _partnerTabInitialized = true;
            RunApiAction("Switching to Master Password mode...", delegate { return _api.DisablePartner(); },
                "Protection mode switched to Master Password.");
        }

        private void DoUninstall()
        {
            string secret = "";
            if (_protectionEnabled)
            {
                if (!ShowAreYouSureDialog("Uninstall FocusGuard?",
                    "This completely removes FocusGuardService, website blocks, YouTube study filter, and browser shield policies.\r\nTake 10 seconds to make sure you really want to uninstall.", Red))
                {
                    return;
                }
                secret = ShowApprovalDialog("Uninstall FocusGuard?",
                    "This removes FocusGuardService, policies, hosts blocks, and shortcuts. Enter your Master Password:",
                    "Confirm Uninstall", Red, "uninstall", true);
                if (string.IsNullOrEmpty(secret)) return;
            }
            else
            {
                if (MessageBox.Show(this,
                    "Uninstall FocusGuard? This cleanly removes FocusGuardService, policies, hosts blocks, and shortcuts.",
                    "Uninstall FocusGuard", MessageBoxButtons.YesNo, MessageBoxIcon.Warning) != DialogResult.Yes)
                {
                    return;
                }
            }

            ShowBanner("Starting FocusGuard uninstall...", false);
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    _api.Uninstall(secret);
                    SafeUi(delegate
                    {
                        MessageBox.Show(this,
                            "Uninstall authorized. FocusGuard will finish cleaning up in ~5 seconds.",
                            "FocusGuard Uninstall", MessageBoxButtons.OK, MessageBoxIcon.Information);
                        ProcessGuard.PrepareForGracefulExit();
                        _exiting = true;
                        Close();
                    });
                }
                catch (Exception ex)
                {
                    SafeUi(delegate { ShowBanner(ex.Message, true); });
                }
            });
        }

        // --- Rendering ---

        private void SetCheckLockedState(CheckBox cb, bool unlocked)
        {
            // Keep Enabled = true so dark-mode ForeColor stays readable; AutoCheck gates editing.
            cb.AutoCheck = unlocked;
            cb.ForeColor = unlocked ? TextPrimary : TextMuted;
            cb.Cursor = unlocked ? Cursors.Hand : Cursors.Default;
        }

        private bool IsEffectivelyUnlocked()
        {
            return !_protectionEnabled || _api.IsUnlocked;
        }

        private void UpdateAuthControls()
        {
            bool unlocked = IsEffectivelyUnlocked();
            if (!_protectionEnabled)
            {
                _lblLockBadge.Text = "Uninstall Protection: OFF";
                _lblLockBadge.ForeColor = Orange;
                _btnUnlock.Visible = false;
                _btnLock.Visible = false;
            }
            else
            {
                _lblLockBadge.Text = _api.IsUnlocked ? "Settings Unlocked" : "Settings Locked";
                _lblLockBadge.ForeColor = _api.IsUnlocked ? TealBright : TextMuted;
                _btnUnlock.Visible = !_api.IsUnlocked;
                _btnLock.Visible = _api.IsUnlocked;
            }

            _btnToggleSched.Enabled = unlocked;
            _btnRemoveSched.Enabled = unlocked;
            _btnToggleUsage.Enabled = unlocked;
            _btnRemoveUsage.Enabled = unlocked;
            // Adding schedules, blocked sites, and YouTube channels never requires unlock / Partner OTP.
            _pnlAddSched.Visible = true;
            _txtDomain.Enabled = true;
            _btnAddDomain.Enabled = true;
            _btnRemoveDomain.Enabled = unlocked;
            if (_btnRemoveApp != null) _btnRemoveApp.Enabled = unlocked;

            SetCheckLockedState(_chkYtEdu, unlocked);
            SetCheckLockedState(_chkYtSearch, unlocked);
            SetCheckLockedState(_chkYtHideNonWhite, unlocked);
            SetCheckLockedState(_chkYtComments, unlocked);

            _txtYtInput.Enabled = true;
            _btnYtAddWhite.Enabled = true;
            _btnYtAddBlock.Enabled = true;
            _btnYtRemoveWhite.Enabled = true;
            _btnYtRemoveBlock.Enabled = unlocked;
            _btnShieldLock.Enabled = unlocked;
            _btnImportBackup.Enabled = unlocked;
            bool hasMasterPass = _status != null && GetBool(_status, "hasMasterPassword");
            _pnlChangePass.Visible = _protectionEnabled && _api.IsUnlocked && hasMasterPass;

            SetCheckLockedState(_chkPartnerAlerts, unlocked);
            _btnPartnerDisable.Enabled = unlocked;
            _btnDisableProtection.Enabled = _api.IsUnlocked;
            UpdatePartnerCardLayout();
        }

        private void StyleModeButton(Button btn, bool selected)
        {
            btn.BackColor = selected ? Teal : SubBg;
            btn.ForeColor = selected ? Color.White : TextPrimary;
            btn.FlatAppearance.BorderColor = selected ? Teal : BorderColor;
        }

        private void UpdatePartnerCardLayout()
        {
            bool protOn = _protectionEnabled;
            bool showPicker = (protOn && _api.IsUnlocked) || (!protOn && _enablingProtectionFlow);
            bool partnerOn = protOn && IsPartnerEnabled();

            _btnEnableProtection.Visible = !protOn && !_enablingProtectionFlow;
            _pnlModeTabs.Visible = showPicker;
            _btnCancelEnableFlow.Visible = !protOn && _enablingProtectionFlow;
            StyleModeButton(_btnModePassword, _selectedPartnerTab == "password");
            StyleModeButton(_btnModeTelegram, _selectedPartnerTab == "telegram");
            StyleModeButton(_btnModeEmail, _selectedPartnerTab == "email");

            _pnlModePassword.Visible = showPicker && _selectedPartnerTab == "password";
            bool hasPw = _status != null && GetBool(_status, "hasMasterPassword");
            bool enablePwFlow = (!protOn && _enablingProtectionFlow) || (protOn && partnerOn && !hasPw);
            _lblEnableMasterPass.Visible = enablePwFlow;
            _txtEnableMasterPass.Visible = enablePwFlow;
            _btnActivateMasterPass.Visible = enablePwFlow;
            if (enablePwFlow)
            {
                _lblEnableMasterPass.Text = hasPw
                    ? "Master Password (min 8 chars — leave blank to keep existing)"
                    : "Set Master Password (min 8 chars)";
            }
            _btnSwitchToPassword.Visible = protOn && partnerOn && hasPw;

            _pnlPartnerSetup.Visible = showPicker && _selectedPartnerTab == "telegram";
            _pnlEmailSetup.Visible = showPicker && _selectedPartnerTab == "email";
            _pnlPartnerActive.Visible = partnerOn;
            _btnDisableProtection.Visible = protOn;

            if (_pnlPartnerSetup.Visible)
            {
                bool tgCustom = _chkTgCustom.Checked;
                _pnlTgManaged.Visible = !tgCustom;
                _pnlTgCustom.Visible = tgCustom;
                _chkTgCustom.Location = new Point(0, tgCustom ? (_pnlTgCustom.Bottom + 4) : 122);
                _pnlPartnerSetup.Height = _chkTgCustom.Bottom + 6;
            }

            if (_pnlEmailSetup.Visible)
            {
                bool emCustom = _chkEmailCustom.Checked;
                _pnlEmailManaged.Visible = !emCustom;
                _pnlEmailCustom.Visible = emCustom;
                _chkEmailCustom.Location = new Point(0, emCustom ? (_pnlEmailCustom.Bottom + 4) : 134);
                _pnlEmailSetup.Height = _chkEmailCustom.Bottom + 6;
            }

            int nextY = 104;
            if (!protOn && !_enablingProtectionFlow)
            {
                _btnEnableProtection.Location = new Point(16, 104);
                nextY = _btnEnableProtection.Bottom + 14;
            }
            else if (showPicker)
            {
                if (_pnlModePassword.Visible)
                {
                    int pwH = enablePwFlow ? 104 : (partnerOn ? 86 : 44);
                    _pnlModePassword.Height = pwH;
                    nextY = _pnlModePassword.Top + pwH + 6;
                }
                else if (_pnlPartnerSetup.Visible) nextY = _pnlPartnerSetup.Bottom + 6;
                else if (_pnlEmailSetup.Visible) nextY = _pnlEmailSetup.Bottom + 6;
                else nextY = 144;
            }

            if (partnerOn)
            {
                _pnlPartnerActive.Location = new Point(16, nextY);
                nextY = _pnlPartnerActive.Bottom + 8;
            }

            if (protOn)
            {
                _btnDisableProtection.Location = new Point(16, nextY);
                nextY = _btnDisableProtection.Bottom + 14;
            }
            else if (showPicker)
            {
                nextY += 10;
            }

            int desiredHeight = Math.Max(114, nextY);
            if (_cardPartner.Height != desiredHeight)
            {
                _cardPartner.Height = desiredHeight;
                _cardPartner.Invalidate();
            }
        }

        private void RenderStatus()
        {
            if (_status == null) return;
            _syncingUi = true;
            try
            {
                string ver = GetStr(_status, "version", "1.0.0");
                _lblVersion.Text = "v" + ver + "  —  Local Offline Study & Work Shield";

                bool active = GetBool(_status, "active");
                bool shieldLocked = GetBool(_status, "shieldLocked");
                bool protEnabled = _status.ContainsKey("uninstallProtectionEnabled") ? GetBool(_status, "uninstallProtectionEnabled") : true;
                if (_protectionEnabled != protEnabled)
                {
                    _protectionEnabled = protEnabled;
                    if (protEnabled) _enablingProtectionFlow = false;
                }
                ProcessGuard.Apply(_protectionEnabled);
                var extIdList = GetStringList(_status, "extensionIds");
                _knownExtensionIds = extIdList.ToArray();

                _focusActive = active;
                _effectiveBlockedApps = GetStringList(_status, "effectiveBlockedApps").ToArray();
                var rawAppLabels = GetDict(_status, "appLabels");
                var parsedLabels = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
                foreach (var kv in rawAppLabels)
                {
                    if (kv.Value != null && !string.IsNullOrWhiteSpace(kv.Value.ToString()))
                    {
                        parsedLabels[kv.Key] = kv.Value.ToString();
                    }
                }
                _serverAppLabels = parsedLabels;
                _activeScheduleLabel = GetStr(_status, "activeScheduleName", "");
                _activeEndsAtLabel = FormatEpochTime12h(GetLong(_status, "endsAt"));
                bool setupCompleted = !_status.ContainsKey("setupCompleted") || GetBool(_status, "setupCompleted");
                bool relayConfigured = GetBool(_status, "relayConfigured");
                bool clockTampered = GetBool(_status, "clockTampered");
                bool configTampered = GetBool(_status, "configTampered");
                long remMs = GetLong(_status, "remainingMs");
                long endsAt = GetLong(_status, "endsAt");
                long quickUntil = GetLong(_status, "quickFocusUntil");
                long usageUntil = GetLong(_status, "usageLockoutUntil");
                long serverTime = GetLong(_status, "serverTime");
                string schedName = GetStr(_status, "activeScheduleName", "");

                _firstRunCard.Visible = !setupCompleted;
                _setupHintCard.Visible = !shieldLocked;

                if (!_relayModeInitialized)
                {
                    _relayModeInitialized = true;
                    _chkTgCustom.Checked = !relayConfigured;
                    _chkEmailCustom.Checked = !relayConfigured;
                }
                _btnTgGenLink.Enabled = relayConfigured;
                _btnTgCheckPair.Enabled = relayConfigured;
                _btnManagedEmailEnable.Enabled = relayConfigured;
                _lblTgRelayNote.Text = relayConfigured
                    ? "Zero-setup Telegram: generate a 1-click invite link, send it to your partner to tap Start, then verify the 6-digit code."
                    : "Zero-setup relay URL not configured yet (deploy relay/ to Cloudflare, or use Advanced custom Bot Token below).";
                _lblEmailRelayNote.Text = relayConfigured
                    ? "Zero-setup Email: just enter your partner's email address once — no API key, no App Password, no extra signup."
                    : "Zero-setup relay URL not configured yet (deploy relay/ to Cloudflare, or use Advanced custom Email API below).";

                if (clockTampered || configTampered)
                {
                    _lblFocusState.Text = string.IsNullOrEmpty(schedName) ? "Tamper Lock Active" : schedName;
                    _lblFocusState.ForeColor = Red;
                    _lblFocusSub.Text = GetStr(_status, "clockTamperReason", "Config integrity mismatch detected.");
                }
                else if (active)
                {
                    _lblFocusState.Text = string.IsNullOrEmpty(schedName) ? "Focus Active" : schedName;
                    _lblFocusState.ForeColor = TealBright;
                    string end12 = FormatEpochTime12h(endsAt);
                    string remTxt = FormatRemaining(remMs);
                    if (!string.IsNullOrEmpty(end12) && !string.IsNullOrEmpty(remTxt))
                    {
                        _lblFocusSub.Text = "Ends at " + end12 + "  (" + remTxt + ")";
                    }
                    else
                    {
                        _lblFocusSub.Text = !string.IsNullOrEmpty(remTxt) ? remTxt : "Active focus block";
                    }
                }
                else
                {
                    _lblFocusState.Text = "Free Time";
                    _lblFocusState.ForeColor = TextPrimary;
                    _lblFocusSub.Text = "No lockout or schedule active right now.";
                }

                _trayIcon.Text = TruncateTrayText("FocusGuard: " + _lblFocusState.Text);
                bool hasManualOrUsageLock = (quickUntil > serverTime) || (usageUntil > serverTime);
                _btnStopQuick.Visible = IsEffectivelyUnlocked() && hasManualOrUsageLock;
                _btnStopLockoutTab.Visible = IsEffectivelyUnlocked() && hasManualOrUsageLock;

                // Usage-Based Lockouts & Today's Usage
                var usageObj = GetDict(_status, "usage");
                long distSec = GetLong(usageObj, "todayDistractingSec");
                long browSec = GetLong(usageObj, "todayBrowserSec");
                _lblTodayUsage.Text = string.Format(
                    "Today's Usage  —  Distracting Sites & Software: {0}   |   All Browsers: {1}",
                    FormatSecondsShort(distSec),
                    FormatSecondsShort(browSec)
                );

                var ruleProg = GetDict(usageObj, "ruleProgress");
                int selUsage = _lstUsageRules.SelectedIndex;
                _lstUsageRules.BeginUpdate();
                _lstUsageRules.Items.Clear();
                var uRules = GetDictList(_status, "usageLockouts");
                for (int i = 0; i < uRules.Count; i++)
                {
                    var r = uRules[i];
                    string rid = GetStr(r, "id", "");
                    string rState = GetBool(r, "enabled") ? "[ON]  " : "[OFF] ";
                    string scopeTxt = GetStr(r, "scope", "distracting_sites") == "all_browsers" ? "All Browsers" : "Distracting Sites & Software";
                    long limMin = GetLong(r, "limitMinutes");
                    long winMin = GetLong(r, "windowMinutes");
                    long lockMin = GetLong(r, "lockoutMinutes");
                    var prog = GetDict(ruleProg, rid);
                    long usedSec = GetLong(prog, "usedSec");
                    string activeMode = GetStr(r, "activeMode", "always");
                    string whenTxt = "Every Day";
                    if (activeMode == "weekly")
                    {
                        var ud = new List<string>();
                        object daysObj;
                        if (r.TryGetValue("days", out daysObj) && daysObj is IEnumerable)
                        {
                            foreach (object d in (IEnumerable)daysObj)
                            {
                                int di = Convert.ToInt32(d);
                                if (di >= 0 && di < 7) ud.Add(DayNames[di]);
                            }
                        }
                        whenTxt = ud.Count > 0 ? string.Join(", ", ud.ToArray()) : "Weekly";
                    }
                    else if (activeMode == "date_range")
                    {
                        whenTxt = FormatDateRangeLabel(GetStr(r, "startDate", ""), GetStr(r, "endDate", ""), GetBool(r, "repeatMonthly"));
                    }
                    _lstUsageRules.Items.Add(string.Format(
                        "{0}{1}  |  {2}  |  {3} / {4} in {5} -> Lock {6}  |  {7}  |  {8}",
                        rState,
                        GetStr(r, "name", ""),
                        scopeTxt,
                        FormatSecondsShort(usedSec),
                        FormatDurationShort((int)limMin),
                        FormatDurationShort((int)winMin),
                        FormatDurationShort((int)lockMin),
                        whenTxt,
                        FormatRuleTargetsBadge(r)
                    ));
                }
                if (selUsage >= 0 && selUsage < _lstUsageRules.Items.Count) _lstUsageRules.SelectedIndex = selUsage;
                _lstUsageRules.EndUpdate();

                var hbs = GetDict(_status, "heartbeats");
                UpdateHbPill(_lblHbBrave, "Brave", GetDict(hbs, "brave"));
                UpdateHbPill(_lblHbEdge, "Edge", GetDict(hbs, "edge"));
                UpdateHbPill(_lblHbChrome, "Chrome", GetDict(hbs, "chrome"));

                var missing = GetStringList(_status, "missingHeartbeatBrowsers");
                _lblHbNote.Text = missing.Count > 0
                    ? "YouTube fail-closed block active (missing heartbeat: " + string.Join(", ", missing.ToArray()) + ")."
                    : "All running browsers are verified or closed.";

                if (clockTampered || configTampered)
                {
                    _lblTamperState.Text = "Alert Active";
                    _lblTamperState.ForeColor = Red;
                    _lblTamperSub.Text = GetStr(_status, "clockTamperReason", "Offline config tampering detected.");
                    _btnClearClock.Visible = clockTampered && IsEffectivelyUnlocked();
                }
                else
                {
                    _lblTamperState.Text = shieldLocked ? "Shield Locked" : "Setup Pending";
                    _lblTamperState.ForeColor = shieldLocked ? TealBright : Orange;
                    _lblTamperSub.Text = shieldLocked
                        ? "HKLM browser policies, ACLs, clock guard & config HMAC verified."
                        : "Load extension in browsers, then activate Shield Lock.";
                    _btnClearClock.Visible = false;
                }

                _lblShieldInfo.Text = shieldLocked
                    ? "Shield policies & ACLs active (DoH off, Incognito off; browser //extensions stays unlocked)."
                    : "Shield Lock not activated yet (browser //extensions stays unlocked).";

                bool hasLocalSrc = GetBool(_status, "localSourceAvailable");
                bool updBusy = GetBool(_status, "updateInProgress");
                _btnSelfUpdate.Enabled = !updBusy;
                _btnSelfUpdate.Text = updBusy ? "Updating in Background..." : "Update FocusGuard Now";
                if (updBusy)
                {
                    _lblUpdateInfo.Text = "FocusGuard is updating in the background. Please wait — the app will reopen automatically.";
                }
                else if (string.IsNullOrEmpty(_latestUpdateUrl))
                {
                    _lblUpdateInfo.Text = hasLocalSrc
                        ? "Always ready — updates silently in-app from local folder or GitHub Releases (no CMD, no UAC, no OTP)."
                        : "Always ready — updates silently in-app directly from GitHub Releases (no CMD, no UAC, no OTP).";
                }
                string lastUpdErr = GetStr(_status, "lastUpdateError", "");
                if (!string.IsNullOrEmpty(lastUpdErr) && lastUpdErr != _shownUpdateError)
                {
                    _shownUpdateError = lastUpdErr;
                    ShowBanner("Last update failed: " + lastUpdErr, true);
                }

                // 3-Mode Protection state (Master Password / Telegram Bot / Email OTP)
                var partner = GetDict(_status, "partner");
                bool partnerOn = GetBool(partner, "enabled");
                string activeProvider = GetStr(partner, "provider", partnerOn ? "telegram" : "password");
                string providerLabel = GetStr(partner, "providerLabel", activeProvider == "email" ? "Email" : (partnerOn ? "Telegram" : "Master Password"));
                if (!_partnerTabInitialized)
                {
                    _selectedPartnerTab = partnerOn ? activeProvider : "password";
                    _partnerTabInitialized = true;
                }

                if (!_protectionEnabled)
                {
                    if (_enablingProtectionFlow)
                    {
                        _lblPartnerState.Text = "Step 2: Choose Uninstall Protection Type";
                        _lblPartnerState.ForeColor = TealBright;
                        _lblPartnerSub.Text = "Select Master Password, Telegram Bot, or Email OTP below and complete setup to turn Uninstall Protection ON.";
                    }
                    else
                    {
                        _lblPartnerState.Text = "Uninstall Protection: OFF (Default)";
                        _lblPartnerState.ForeColor = Orange;
                        _lblPartnerSub.Text = "Deleting rules, editing settings, and uninstalling are currently open. Click below to enable Uninstall Protection.";
                    }
                    _lblUninstDesc.Text = "Cleanly removes FocusGuardService, Watchdog, HKLM policies, hosts entries, and shortcuts. Uninstall Protection is currently OFF.";
                }
                else if (partnerOn)
                {
                    string pName = GetStr(partner, "partnerName", "Partner");
                    string pMask = GetStr(partner, "chatIdMasked", "");
                    long emAt = GetLong(partner, "emergencyUnlockAt");
                    bool emReady = GetBool(partner, "emergencyReady");
                    bool alertsOn = !partner.ContainsKey("alertsEnabled") || GetBool(partner, "alertsEnabled");

                    string emailSvc = GetStr(partner, "emailService", "smtp");
                    string emailSvcTag = emailSvc == "managed" ? "Zero-Setup" : (emailSvc == "resend" ? "Resend" : (emailSvc == "brevo" ? "Brevo" : "SMTP"));
                    string modeTitle = activeProvider == "email" ? ("Email OTP (" + emailSvcTag + ")") : (GetBool(partner, "managed") ? "Telegram (Zero-Setup)" : "Telegram Bot");
                    _lblPartnerState.Text = "Active Mode: " + modeTitle + " — Partner: " + pName + (string.IsNullOrEmpty(pMask) ? "" : (" (" + pMask + ")"));
                    _lblPartnerState.ForeColor = TealBright;
                    _chkPartnerAlerts.Checked = alertsOn;

                    if (emReady)
                    {
                        _lblPartnerSub.Text = "72-hour Emergency Escape is READY. You may now unlock using your Master Password (or cancel cooldown).";
                        _btnEmergencyStart.Visible = false;
                        _btnEmergencyCancel.Visible = true;
                    }
                    else if (emAt > serverTime)
                    {
                        _lblPartnerSub.Text = "72-hour Emergency Escape in progress (" + FormatRemaining(emAt - serverTime) + "). Your partner was alerted via " + providerLabel + ".";
                        _btnEmergencyStart.Visible = false;
                        _btnEmergencyCancel.Visible = true;
                    }
                    else
                    {
                        _lblPartnerSub.Text = "Removing schedules/sites/channels, changing settings, and uninstalling require a 6-digit " + providerLabel + " code from " + pName + " (adding items & updates are open).";
                        _btnEmergencyStart.Visible = true;
                        _btnEmergencyCancel.Visible = false;
                    }
                    _lblUninstDesc.Text = "Cleanly removes FocusGuardService, Watchdog, HKLM policies, hosts entries, and shortcuts. Requires Partner " + providerLabel + " OTP.";
                }
                else
                {
                    _lblPartnerState.Text = "Active Mode: Master Password";
                    _lblPartnerState.ForeColor = TealBright;
                    _lblPartnerSub.Text = _api.IsUnlocked
                        ? "Choose Master Password, Telegram Bot, or Email OTP to protect deleting schedules/sites/channels, editing rules, and uninstalling."
                        : "Unlock Settings to switch protection mode or turn protection OFF. Adding schedules, blocked sites, YouTube channels, and updating never require unlock.";
                    _lblUninstDesc.Text = "Cleanly removes FocusGuardService, Watchdog, HKLM policies, hosts entries, and shortcuts. Requires Master Password.";
                }
                UpdateAuthControls();

                // Schedules (12-hour display + Weekly or Date Range)
                int selSched = _lstSchedules.SelectedIndex;
                _lstSchedules.BeginUpdate();
                _lstSchedules.Items.Clear();
                var scheds = GetDictList(_status, "schedules");
                for (int i = 0; i < scheds.Count; i++)
                {
                    var s = scheds[i];
                    string state = GetBool(s, "enabled") ? "[ON]  " : "[OFF] ";
                    string timeRange = FormatTime12h(GetStr(s, "start", "")) + " - " + FormatTime12h(GetStr(s, "end", ""));
                    string schedType = GetStr(s, "type", "weekly");
                    string whenPart;
                    if (schedType == "date_range")
                    {
                        whenPart = FormatDateRangeLabel(GetStr(s, "startDate", ""), GetStr(s, "endDate", ""), GetBool(s, "repeatMonthly"));
                    }
                    else
                    {
                        var dList = new List<string>();
                        object daysObj;
                        if (s.TryGetValue("days", out daysObj) && daysObj is IEnumerable)
                        {
                            foreach (object d in (IEnumerable)daysObj)
                            {
                                int di = Convert.ToInt32(d);
                                if (di >= 0 && di < 7) dList.Add(DayNames[di]);
                            }
                        }
                        whenPart = string.Join(", ", dList.ToArray());
                    }
                    _lstSchedules.Items.Add(state + GetStr(s, "name", "") + "  (" + timeRange + ")  |  " + whenPart + "  |  " + FormatRuleTargetsBadge(s));
                }
                if (selSched >= 0 && selSched < _lstSchedules.Items.Count) _lstSchedules.SelectedIndex = selSched;
                _lstSchedules.EndUpdate();

                // Domains
                int selDom = _lstDomains.SelectedIndex;
                _lstDomains.BeginUpdate();
                _lstDomains.Items.Clear();
                foreach (string d in GetStringList(_status, "blockedDomains")) _lstDomains.Items.Add(d);
                if (selDom >= 0 && selDom < _lstDomains.Items.Count) _lstDomains.SelectedIndex = selDom;
                _lstDomains.EndUpdate();

                // Blocked Software / Apps
                if (_lstBlockedApps != null)
                {
                    int selApp = _lstBlockedApps.SelectedIndex;
                    _lstBlockedApps.BeginUpdate();
                    _lstBlockedApps.Items.Clear();
                    var bApps = GetStringList(_status, "blockedApps");
                    for (int i = 0; i < bApps.Count; i++)
                    {
                        string exe = bApps[i];
                        string disp = AppCatalog.ResolveDisplayName(exe, _serverAppLabels);
                        _lstBlockedApps.Items.Add(string.Equals(disp, exe, StringComparison.OrdinalIgnoreCase)
                            ? exe
                            : (disp + "  (" + exe + ")"));
                    }
                    if (selApp >= 0 && selApp < _lstBlockedApps.Items.Count) _lstBlockedApps.SelectedIndex = selApp;
                    _lstBlockedApps.EndUpdate();
                    RenderAppSearchMatches();
                }

                // YouTube flags & lists
                var yt = GetDict(_status, "youtube");
                _chkYtEdu.Checked = GetBool(yt, "allowEducationCategory");
                _chkYtSearch.Checked = !yt.ContainsKey("allowSearch") || GetBool(yt, "allowSearch");
                _chkYtHideNonWhite.Checked = GetBool(yt, "hideNonWhitelistedInSearch");
                _chkYtComments.Checked = GetBool(yt, "hideComments");
                RenderYoutubeLists();
            }
            finally
            {
                _syncingUi = false;
            }
        }

        private void RenderYoutubeLists()
        {
            if (_status == null) return;
            var yt = GetDict(_status, "youtube");
            string filter = _txtYtFilter.Text.Trim().ToLowerInvariant();

            var allWhite = GetDictList(yt, "whitelistedChannels");
            _lblYtWhiteTitle.Text = string.Format("Approved Educational Channels ({0})", allWhite.Count);
            _visibleWhiteChannels = new List<Dictionary<string, object>>();

            int selW = _lstYtWhite.SelectedIndex;
            _lstYtWhite.BeginUpdate();
            _lstYtWhite.Items.Clear();
            for (int i = 0; i < allWhite.Count; i++)
            {
                string name = GetStr(allWhite[i], "name", "");
                string handle = GetStr(allWhite[i], "handle", "");
                string cid = GetStr(allWhite[i], "id", "");
                string line = string.IsNullOrEmpty(handle) ? (name + "  [" + cid + "]") : (name + "  (" + handle + ")");
                if (!string.IsNullOrEmpty(filter) && line.ToLowerInvariant().IndexOf(filter) < 0) continue;
                _visibleWhiteChannels.Add(allWhite[i]);
                _lstYtWhite.Items.Add(line);
            }
            if (selW >= 0 && selW < _lstYtWhite.Items.Count) _lstYtWhite.SelectedIndex = selW;
            _lstYtWhite.EndUpdate();

            _visibleBlockChannels = GetDictList(yt, "blockedChannels");
            int selB = _lstYtBlock.SelectedIndex;
            _lstYtBlock.BeginUpdate();
            _lstYtBlock.Items.Clear();
            for (int i = 0; i < _visibleBlockChannels.Count; i++)
            {
                string name = GetStr(_visibleBlockChannels[i], "name", "");
                string handle = GetStr(_visibleBlockChannels[i], "handle", "");
                _lstYtBlock.Items.Add(string.IsNullOrEmpty(handle) ? name : (name + "  (" + handle + ")"));
            }
            if (selB >= 0 && selB < _lstYtBlock.Items.Count) _lstYtBlock.SelectedIndex = selB;
            _lstYtBlock.EndUpdate();
        }

        private void UpdateHbPill(Label lbl, string name, Dictionary<string, object> info)
        {
            bool online = GetBool(info, "online");
            bool running = GetBool(info, "running");
            if (online)
            {
                lbl.Text = name + ": Online";
                lbl.ForeColor = TealBright;
            }
            else if (running)
            {
                lbl.Text = name + ": Missing";
                lbl.ForeColor = Red;
            }
            else
            {
                lbl.Text = name + ": Closed";
                lbl.ForeColor = TextMuted;
            }
        }

        private void ShowBanner(string text, bool isError)
        {
            _lblBanner.Text = text;
            _lblBanner.BackColor = isError ? Color.FromArgb(127, 29, 29) : Color.FromArgb(17, 94, 89);
            _lblBanner.Visible = !string.IsNullOrEmpty(text);
        }

        private string ShowApprovalDialog(string title, string prompt, string okLabel, Color okColor, string otpPurpose, bool maskInput)
        {
            var partner = GetDict(_status, "partner");
            bool partnerMode = !string.IsNullOrEmpty(otpPurpose) && GetBool(partner, "enabled");
            string partnerName = GetStr(partner, "partnerName", "Partner");
            string providerLabel = GetStr(partner, "providerLabel", GetStr(partner, "provider", "telegram") == "email" ? "Email" : "Telegram");
            bool emReady = GetBool(partner, "emergencyReady");

            using (var dlg = new Form())
            {
                dlg.Text = title;
                dlg.Size = new Size(454, partnerMode ? 280 : 210);
                dlg.FormBorderStyle = FormBorderStyle.FixedDialog;
                dlg.MaximizeBox = false;
                dlg.MinimizeBox = false;
                dlg.StartPosition = FormStartPosition.CenterParent;
                dlg.BackColor = CardBg;
                dlg.ForeColor = TextPrimary;
                dlg.Font = Font;

                string effectivePrompt = prompt;
                if (partnerMode)
                {
                    effectivePrompt = emReady
                        ? ("Partner Lock active (" + partnerName + " via " + providerLabel + "), 72h Emergency Escape READY. Request a 6-digit code or enter Master Password:")
                        : ("Partner Lock active (" + partnerName + " via " + providerLabel + "). Send a 6-digit code to your partner on " + providerLabel + ", then enter it below:");
                }

                var lbl = MakeMuted(effectivePrompt, 18, 14, 404);
                lbl.Height = partnerMode ? 48 : 42;

                int inputY = partnerMode ? 136 : 66;
                var txt = MakeTextBox(18, inputY, 400, "");
                txt.UseSystemPasswordChar = partnerMode ? false : maskInput;

                if (partnerMode)
                {
                    var btnSendOtp = MakeButton("Send 6-Digit Code to " + partnerName + " (" + providerLabel + ")", Teal, Color.White, 400, 34);
                    btnSendOtp.Location = new Point(18, 68);
                    var lblOtpStatus = MakeMuted("Code expires in 5 minutes and works once.", 18, 108, 400);
                    lblOtpStatus.Height = 22;

                    btnSendOtp.Click += delegate
                    {
                        btnSendOtp.Enabled = false;
                        lblOtpStatus.ForeColor = TextMuted;
                        lblOtpStatus.Text = "Sending 6-digit code via " + providerLabel + "...";
                        ThreadPool.QueueUserWorkItem(delegate
                        {
                            try
                            {
                                var res = _api.RequestPartnerOtp(otpPurpose);
                                string to = GetStr(res, "sentTo", partnerName);
                                if (!dlg.IsDisposed && dlg.IsHandleCreated)
                                {
                                    dlg.BeginInvoke((MethodInvoker)delegate
                                    {
                                        lblOtpStatus.ForeColor = TealBright;
                                        lblOtpStatus.Text = "Code sent to " + to + "! Valid for 5 minutes.";
                                        btnSendOtp.Enabled = true;
                                        txt.Focus();
                                    });
                                }
                            }
                            catch (Exception ex)
                            {
                                if (!dlg.IsDisposed && dlg.IsHandleCreated)
                                {
                                    dlg.BeginInvoke((MethodInvoker)delegate
                                    {
                                        lblOtpStatus.ForeColor = Red;
                                        lblOtpStatus.Text = ex.Message;
                                        btnSendOtp.Enabled = true;
                                    });
                                }
                            }
                        });
                    };

                    dlg.Controls.Add(btnSendOtp);
                    dlg.Controls.Add(lblOtpStatus);
                }

                int btnY = partnerMode ? 186 : 118;
                var btnCancel = MakeButton("Cancel", SubBg, TextPrimary, 96, 34);
                btnCancel.Location = new Point(190, btnY);
                btnCancel.DialogResult = DialogResult.Cancel;

                var btnOk = MakeButton(okLabel, okColor, Color.White, 124, 34);
                btnOk.Location = new Point(294, btnY);
                btnOk.DialogResult = DialogResult.OK;

                dlg.Controls.AddRange(new Control[] { lbl, txt, btnCancel, btnOk });
                dlg.AcceptButton = btnOk;
                dlg.CancelButton = btnCancel;
                dlg.Shown += delegate { txt.Focus(); };

                return dlg.ShowDialog(this) == DialogResult.OK ? txt.Text : "";
            }
        }

        private void SafeUi(MethodInvoker action)
        {
            if (_exiting || IsDisposed || !IsHandleCreated) return;
            try { BeginInvoke(action); } catch { }
        }

        // --- UI Factory Helpers ---

        private Panel MakeCard(int width, int height)
        {
            var p = new Panel
            {
                Width = width,
                Height = height,
                BackColor = CardBg,
                Margin = new Padding(0, 0, 0, 14)
            };
            p.Paint += DrawCardBorder;
            p.Resize += delegate { p.Invalidate(); };
            return p;
        }

        private static void DrawCardBorder(object sender, PaintEventArgs e)
        {
            var c = (Control)sender;
            using (var pen = new Pen(BorderColor))
            {
                e.Graphics.DrawRectangle(pen, 0, 0, c.Width - 1, c.Height - 1);
            }
        }

        private static void DrawBottomBorder(object sender, PaintEventArgs e)
        {
            var c = (Control)sender;
            using (var pen = new Pen(BorderColor))
            {
                e.Graphics.DrawLine(pen, 0, c.Height - 1, c.Width, c.Height - 1);
            }
        }

        private static void DrawRightBorder(object sender, PaintEventArgs e)
        {
            var c = (Control)sender;
            using (var pen = new Pen(BorderColor))
            {
                e.Graphics.DrawLine(pen, c.Width - 1, 0, c.Width - 1, c.Height);
            }
        }

        private static Button MakeButton(string text, Color bg, Color fg, int w, int h)
        {
            var b = new DarkButton
            {
                Text = text,
                Width = w,
                Height = h,
                BackColor = bg,
                ForeColor = fg,
                FlatStyle = FlatStyle.Flat,
                Font = new Font("Segoe UI", 9f, FontStyle.Bold),
                UseMnemonic = false,
                Cursor = Cursors.Hand
            };
            b.FlatAppearance.BorderSize = 1;
            b.FlatAppearance.BorderColor = bg == SubBg ? BorderColor : bg;
            return b;
        }

        private static Label MakeHeading(string text, int x, int y)
        {
            return new Label
            {
                Text = text,
                Font = new Font("Segoe UI", 12f, FontStyle.Bold),
                ForeColor = TextPrimary,
                AutoSize = true,
                UseMnemonic = false,
                Location = new Point(x, y)
            };
        }

        private static Label MakeSectionTag(string text, int x, int y)
        {
            return new Label
            {
                Text = text,
                Font = new Font("Segoe UI", 8f, FontStyle.Bold),
                ForeColor = TextMuted,
                AutoSize = true,
                UseMnemonic = false,
                Location = new Point(x, y)
            };
        }

        private static Label MakeFieldLabel(string text, int x, int y)
        {
            return new Label
            {
                Text = text,
                Font = new Font("Segoe UI", 9f, FontStyle.Bold),
                ForeColor = TextPrimary,
                AutoSize = true,
                UseMnemonic = false,
                Location = new Point(x, y)
            };
        }

        private static Label MakeMuted(string text, int x, int y, int width)
        {
            return new Label
            {
                Text = text,
                Font = new Font("Segoe UI", 9f),
                ForeColor = TextMuted,
                UseMnemonic = false,
                Size = new Size(width, 24),
                Location = new Point(x, y)
            };
        }

        private static Label MakePill(string text, int x, int y)
        {
            return new Label
            {
                Text = text,
                Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
                ForeColor = TextMuted,
                BackColor = SubBg,
                UseMnemonic = false,
                TextAlign = ContentAlignment.MiddleCenter,
                Size = new Size(180, 32),
                Location = new Point(x, y)
            };
        }

        private static TextBox MakeTextBox(int x, int y, int width, string val)
        {
            return new TextBox
            {
                Location = new Point(x, y),
                Width = width,
                Text = val,
                BackColor = SubBg,
                ForeColor = TextPrimary,
                BorderStyle = BorderStyle.FixedSingle
            };
        }

        private static NumericUpDown MakeNumeric(int x, int y, int width, int minVal, int maxVal, int curVal)
        {
            return new NumericUpDown
            {
                Location = new Point(x, y),
                Width = width,
                Minimum = minVal,
                Maximum = maxVal,
                Value = curVal,
                BackColor = SubBg,
                ForeColor = TextPrimary,
                BorderStyle = BorderStyle.FixedSingle
            };
        }

        private static DateTimePicker MakeTimePicker12h(int x, int y, int width, DateTime initialVal)
        {
            return new DateTimePicker
            {
                Location = new Point(x, y),
                Width = width,
                Format = DateTimePickerFormat.Custom,
                CustomFormat = "hh:mm tt",
                ShowUpDown = true,
                Value = initialVal
            };
        }

        private static CheckBox MakeCheck(string text, int x, int y)
        {
            return new CheckBox
            {
                Text = text,
                Location = new Point(x, y),
                AutoSize = true,
                UseMnemonic = false,
                ForeColor = TextPrimary
            };
        }

        private static ListBox MakeListBox(int x, int y, int w, int h)
        {
            return new ListBox
            {
                Location = new Point(x, y),
                Size = new Size(w, h),
                BackColor = CardBg,
                ForeColor = TextPrimary,
                BorderStyle = BorderStyle.FixedSingle,
                IntegralHeight = false
            };
        }

        // --- Safe JSON Accessors ---

        private static string GetStr(Dictionary<string, object> d, string key, string fallback)
        {
            object v;
            if (d != null && d.TryGetValue(key, out v) && v != null) return v.ToString();
            return fallback;
        }

        private static bool GetBool(Dictionary<string, object> d, string key)
        {
            object v;
            if (d != null && d.TryGetValue(key, out v) && v != null)
            {
                try { return Convert.ToBoolean(v); } catch { }
            }
            return false;
        }

        private static long GetLong(Dictionary<string, object> d, string key)
        {
            object v;
            if (d != null && d.TryGetValue(key, out v) && v != null)
            {
                try { return Convert.ToInt64(v); } catch { }
            }
            return 0;
        }

        private static Dictionary<string, object> GetDict(Dictionary<string, object> d, string key)
        {
            object v;
            if (d != null && d.TryGetValue(key, out v) && v is Dictionary<string, object>)
            {
                return (Dictionary<string, object>)v;
            }
            return new Dictionary<string, object>();
        }

        private static List<string> GetStringList(Dictionary<string, object> d, string key)
        {
            var outList = new List<string>();
            object v;
            if (d != null && d.TryGetValue(key, out v) && v is IEnumerable)
            {
                foreach (object item in (IEnumerable)v)
                {
                    if (item != null) outList.Add(item.ToString());
                }
            }
            return outList;
        }

        private static List<Dictionary<string, object>> GetDictList(Dictionary<string, object> d, string key)
        {
            var outList = new List<Dictionary<string, object>>();
            object v;
            if (d != null && d.TryGetValue(key, out v) && v is IEnumerable)
            {
                foreach (object item in (IEnumerable)v)
                {
                    var dict = item as Dictionary<string, object>;
                    if (dict != null) outList.Add(dict);
                }
            }
            return outList;
        }

        private static string FormatRemaining(long ms)
        {
            if (ms <= 0) return "";
            long mins = (long)Math.Ceiling(ms / 60000.0);
            long h = mins / 60;
            long m = mins % 60;
            return h > 0 ? string.Format("{0}h {1}m remaining", h, m) : string.Format("{0}m remaining", m);
        }

        private static string FormatTime12h(string hhmm)
        {
            if (string.IsNullOrEmpty(hhmm)) return "";
            DateTime dt;
            if (DateTime.TryParseExact(hhmm.Trim(), "HH:mm", CultureInfo.InvariantCulture, DateTimeStyles.None, out dt))
            {
                return dt.ToString("h:mm tt", CultureInfo.InvariantCulture);
            }
            return hhmm;
        }

        private static string FormatEpochTime12h(long epochMs)
        {
            if (epochMs <= 0) return "";
            try
            {
                DateTime local = new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc).AddMilliseconds(epochMs).ToLocalTime();
                return local.ToString("h:mm tt", CultureInfo.InvariantCulture);
            }
            catch
            {
                return "";
            }
        }

        private static string FormatDateRangeLabel(string startDate, string endDate, bool repeatMonthly)
        {
            DateTime sDt;
            DateTime eDt;
            bool okS = DateTime.TryParseExact((startDate ?? "").Trim(), "yyyy-MM-dd", CultureInfo.InvariantCulture, DateTimeStyles.None, out sDt);
            bool okE = DateTime.TryParseExact((endDate ?? "").Trim(), "yyyy-MM-dd", CultureInfo.InvariantCulture, DateTimeStyles.None, out eDt);
            if (!okS) return startDate ?? "";
            if (repeatMonthly)
            {
                int sd = sDt.Day;
                int ed = okE ? eDt.Day : sd;
                return sd == ed
                    ? string.Format("Every month: Day {0}", sd)
                    : string.Format("Every month: Day {0} - {1}", sd, ed);
            }
            if (!okE || sDt.Date == eDt.Date) return sDt.ToString("MMM dd, yyyy", CultureInfo.InvariantCulture);
            if (sDt.Year == eDt.Year)
            {
                return sDt.ToString("MMM dd", CultureInfo.InvariantCulture) + " - " + eDt.ToString("MMM dd, yyyy", CultureInfo.InvariantCulture);
            }
            return sDt.ToString("MMM dd, yyyy", CultureInfo.InvariantCulture) + " - " + eDt.ToString("MMM dd, yyyy", CultureInfo.InvariantCulture);
        }

        private static string FormatDurationShort(int minutes)
        {
            if (minutes < 60) return minutes + "m";
            int h = minutes / 60;
            int m = minutes % 60;
            return m == 0 ? (h + "h") : string.Format("{0}h {1}m", h, m);
        }

        private static string FormatSecondsShort(long seconds)
        {
            if (seconds < 60) return seconds + "s";
            return FormatDurationShort((int)(seconds / 60));
        }

        private static string TruncateTrayText(string s)
        {
            if (string.IsNullOrEmpty(s)) return "FocusGuard";
            return s.Length > 62 ? s.Substring(0, 62) : s;
        }
    }
}
