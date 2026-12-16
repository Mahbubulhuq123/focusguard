using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Windows.Automation;

namespace FocusGuardApp
{
    /// <summary>
    /// Scoped browser extension tamper shield (active ONLY while Uninstall Protection is ON and Settings are Locked):
    /// - Cancels browser "Remove FocusGuard?" confirmation dialogs via Escape.
    /// - Closes FocusGuard's own extension details tab (://extensions/?id=&lt;focusguardId&gt;) via Ctrl+W.
    /// - NEVER blocks general brave://extensions, chrome://extensions, edge://extensions, or any other extension.
    /// </summary>
    internal sealed class ExtensionGuard
    {
        private const uint INPUT_KEYBOARD = 1;
        private const uint KEYEVENTF_KEYUP = 0x0002;
        private const uint DESKTOP_SWITCHDESKTOP = 0x0100;
        private const ushort VK_CONTROL = 0x11;
        private const ushort VK_ESCAPE = 0x1B;
        private const ushort VK_W = 0x57;
        private const int ACTION_COOLDOWN_MS = 1200;

        private static readonly string[] BrowserNames = new string[] { "brave", "chrome", "msedge" };
        private static readonly string[] RemoveDialogNames = new string[]
        {
            "Remove \"FocusGuard\"?",
            "Remove 'FocusGuard'?",
            "Remove FocusGuard?",
            "Remove \"FocusGuard\" from Microsoft Edge?",
            "Remove FocusGuard from Microsoft Edge?",
            "Remove \"FocusGuard\" from Brave?",
            "Remove FocusGuard from Brave?",
            "Remove \"FocusGuard\" from Chrome?",
            "Remove FocusGuard from Chrome?"
        };

        private static readonly Condition RemoveDialogCondition = BuildRemoveDialogCondition();

        private int _busy;
        private long _lastActionTick;

        [StructLayout(LayoutKind.Sequential)]
        private struct INPUT
        {
            public uint Type;
            public InputUnion U;
        }

        [StructLayout(LayoutKind.Explicit)]
        private struct InputUnion
        {
            [FieldOffset(0)] public MOUSEINPUT mi;
            [FieldOffset(0)] public KEYBDINPUT ki;
            [FieldOffset(0)] public HARDWAREINPUT hi;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct MOUSEINPUT
        {
            public int dx;
            public int dy;
            public uint mouseData;
            public uint dwFlags;
            public uint time;
            public IntPtr dwExtraInfo;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct KEYBDINPUT
        {
            public ushort wVk;
            public ushort wScan;
            public uint dwFlags;
            public uint time;
            public IntPtr dwExtraInfo;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct HARDWAREINPUT
        {
            public uint uMsg;
            public ushort wParamL;
            public ushort wParamH;
        }

        [DllImport("user32.dll")]
        private static extern IntPtr GetForegroundWindow();

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        private static extern int GetWindowText(IntPtr hWnd, StringBuilder lpString, int nMaxCount);

        [DllImport("user32.dll")]
        private static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint lpdwProcessId);

        [DllImport("user32.dll")]
        private static extern bool SetForegroundWindow(IntPtr hWnd);

        [DllImport("user32.dll", SetLastError = true)]
        private static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

        [DllImport("user32.dll", SetLastError = true)]
        private static extern IntPtr OpenInputDesktop(uint dwFlags, bool fInherit, uint dwDesiredAccess);

        [DllImport("user32.dll", SetLastError = true)]
        private static extern bool CloseDesktop(IntPtr hDesktop);

        private static Condition BuildRemoveDialogCondition()
        {
            var conds = new Condition[RemoveDialogNames.Length];
            for (int i = 0; i < RemoveDialogNames.Length; i++)
            {
                conds[i] = new PropertyCondition(AutomationElement.NameProperty, RemoveDialogNames[i]);
            }
            return new OrCondition(conds);
        }

        public static bool IsSupportedBrowser(string procName)
        {
            if (string.IsNullOrEmpty(procName)) return false;
            for (int i = 0; i < BrowserNames.Length; i++)
            {
                if (string.Equals(procName, BrowserNames[i], StringComparison.OrdinalIgnoreCase))
                {
                    return true;
                }
            }
            return false;
        }

        /// <summary>
        /// Pure helper (unit-tested): matches ONLY FocusGuard's own extension details page,
        /// NEVER general brave://extensions, chrome://extensions, edge://extensions, or other extensions.
        /// </summary>
        public static bool IsFocusGuardExtensionPage(
            string procName,
            string windowTitle,
            string urlText,
            IList<string> knownExtensionIds)
        {
            if (!IsSupportedBrowser(procName)) return false;
            string title = windowTitle ?? "";
            string url = urlText ?? "";
            bool isExtContext =
                url.IndexOf("://extensions", StringComparison.OrdinalIgnoreCase) >= 0 ||
                title.IndexOf("extensions", StringComparison.OrdinalIgnoreCase) >= 0;
            if (!isExtContext) return false;

            if (knownExtensionIds != null)
            {
                for (int i = 0; i < knownExtensionIds.Count; i++)
                {
                    string id = knownExtensionIds[i];
                    if (string.IsNullOrEmpty(id)) continue;
                    string clean = id.Trim();
                    if (clean.Length == 32 &&
                        url.IndexOf("id=" + clean, StringComparison.OrdinalIgnoreCase) >= 0)
                    {
                        return true;
                    }
                }
            }

            if (title.IndexOf("extensions - focusguard", StringComparison.OrdinalIgnoreCase) >= 0 ||
                title.IndexOf("extensions \u2013 focusguard", StringComparison.OrdinalIgnoreCase) >= 0)
            {
                return true;
            }
            return false;
        }

        /// <summary>Pure helper (unit-tested): matches Chromium/Edge Remove confirmation dialogs for FocusGuard only.</summary>
        public static bool IsFocusGuardRemoveDialogName(string name)
        {
            if (string.IsNullOrEmpty(name)) return false;
            string trimmed = name.Trim();
            for (int i = 0; i < RemoveDialogNames.Length; i++)
            {
                if (string.Equals(trimmed, RemoveDialogNames[i], StringComparison.OrdinalIgnoreCase))
                {
                    return true;
                }
            }
            return trimmed.IndexOf("remove", StringComparison.OrdinalIgnoreCase) >= 0 &&
                   trimmed.IndexOf("focusguard", StringComparison.OrdinalIgnoreCase) >= 0 &&
                   trimmed.IndexOf('?') >= 0;
        }

        public void TickAsync(bool active, string[] knownExtensionIds, Action<string, string> onBlocked)
        {
            if (!active) return;
            if (Interlocked.CompareExchange(ref _busy, 1, 0) != 0) return;

            string[] idsCopy = knownExtensionIds != null ? (string[])knownExtensionIds.Clone() : new string[0];
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    RunCheck(idsCopy, onBlocked);
                }
                catch { }
                finally
                {
                    Interlocked.Exchange(ref _busy, 0);
                }
            });
        }

        private void RunCheck(string[] knownExtensionIds, Action<string, string> onBlocked)
        {
            if (IsWorkstationLocked()) return;

            IntPtr fgHwnd = GetForegroundWindow();
            if (fgHwnd == IntPtr.Zero) return;

            string fgProc = GetProcessName(fgHwnd);
            string fgTitle = GetTitle(fgHwnd);

            // 1. Top-level Remove confirmation dialog owned by a supported browser.
            if (IsSupportedBrowser(fgProc) && IsFocusGuardRemoveDialogName(fgTitle))
            {
                if (TryConsumeCooldown())
                {
                    SendKey(VK_ESCAPE);
                    Notify(onBlocked, "FocusGuard Extension Protected",
                        "Unlock FocusGuard or turn OFF Uninstall Protection first to remove the FocusGuard extension.");
                }
                return;
            }

            // 2. Child modal "Remove FocusGuard?" dialog inside any running Chromium/Edge browser window.
            if (CheckRemoveDialogsInBrowsers(fgHwnd, fgProc, onBlocked))
            {
                return;
            }

            // 3. FocusGuard-only extension details page (never touches general //extensions or other extensions).
            if (IsSupportedBrowser(fgProc) &&
                fgTitle.IndexOf("extension", StringComparison.OrdinalIgnoreCase) >= 0)
            {
                string urlText = TryReadBrowserAddressBar(fgHwnd);
                if (IsFocusGuardExtensionPage(fgProc, fgTitle, urlText, knownExtensionIds))
                {
                    if (TryConsumeCooldown())
                    {
                        try
                        {
                            SetForegroundWindow(fgHwnd);
                            SendKeyCombo(VK_CONTROL, VK_W);
                        }
                        catch { }
                        Notify(onBlocked, "FocusGuard Extension Protected",
                            "Unlock FocusGuard or turn OFF Uninstall Protection first to modify the FocusGuard extension.");
                    }
                }
            }
        }

        private bool CheckRemoveDialogsInBrowsers(IntPtr fgHwnd, string fgProc, Action<string, string> onBlocked)
        {
            // Fast path: check foreground browser first, then other visible browser windows.
            if (IsSupportedBrowser(fgProc) && HasFocusGuardRemoveDialog(fgHwnd))
            {
                if (TryConsumeCooldown())
                {
                    try { SetForegroundWindow(fgHwnd); } catch { }
                    SendKey(VK_ESCAPE);
                    Notify(onBlocked, "FocusGuard Extension Protected",
                        "Unlock FocusGuard or turn OFF Uninstall Protection first to remove the FocusGuard extension.");
                }
                return true;
            }

            for (int i = 0; i < BrowserNames.Length; i++)
            {
                Process[] procs = null;
                try { procs = Process.GetProcessesByName(BrowserNames[i]); } catch { continue; }
                for (int j = 0; j < procs.Length; j++)
                {
                    try
                    {
                        IntPtr h = procs[j].MainWindowHandle;
                        if (h == IntPtr.Zero || h == fgHwnd) continue;
                        if (HasFocusGuardRemoveDialog(h))
                        {
                            if (TryConsumeCooldown())
                            {
                                try { SetForegroundWindow(h); } catch { }
                                SendKey(VK_ESCAPE);
                                Notify(onBlocked, "FocusGuard Extension Protected",
                                    "Unlock FocusGuard or turn OFF Uninstall Protection first to remove the FocusGuard extension.");
                            }
                            return true;
                        }
                    }
                    catch { }
                    finally
                    {
                        try { procs[j].Dispose(); } catch { }
                    }
                }
            }
            return false;
        }

        private static bool HasFocusGuardRemoveDialog(IntPtr hwnd)
        {
            try
            {
                AutomationElement root = AutomationElement.FromHandle(hwnd);
                if (root == null) return false;
                AutomationElement dlg = root.FindFirst(TreeScope.Descendants, RemoveDialogCondition);
                return dlg != null;
            }
            catch
            {
                return false;
            }
        }

        private static string TryReadBrowserAddressBar(IntPtr hwnd)
        {
            try
            {
                AutomationElement root = AutomationElement.FromHandle(hwnd);
                if (root == null) return "";
                var cond = new PropertyCondition(AutomationElement.ControlTypeProperty, ControlType.Edit);
                AutomationElement edit = root.FindFirst(TreeScope.Descendants, cond);
                object patObj;
                if (edit != null && edit.TryGetCurrentPattern(ValuePattern.Pattern, out patObj))
                {
                    var valPat = patObj as ValuePattern;
                    if (valPat != null) return valPat.Current.Value ?? "";
                }
            }
            catch { }
            return "";
        }

        private bool TryConsumeCooldown()
        {
            long now = DateTime.UtcNow.Ticks / TimeSpan.TicksPerMillisecond;
            long prev = Interlocked.Read(ref _lastActionTick);
            if (now - prev < ACTION_COOLDOWN_MS) return false;
            Interlocked.Exchange(ref _lastActionTick, now);
            return true;
        }

        private static void Notify(Action<string, string> onBlocked, string title, string message)
        {
            if (onBlocked != null)
            {
                try { onBlocked(title, message); } catch { }
            }
        }

        private static bool IsWorkstationLocked()
        {
            IntPtr desk = OpenInputDesktop(0, false, DESKTOP_SWITCHDESKTOP);
            if (desk == IntPtr.Zero) return true;
            CloseDesktop(desk);
            return false;
        }

        private static string GetTitle(IntPtr hwnd)
        {
            var sb = new StringBuilder(512);
            GetWindowText(hwnd, sb, sb.Capacity);
            return sb.ToString();
        }

        private static string GetProcessName(IntPtr hwnd)
        {
            try
            {
                uint pid;
                GetWindowThreadProcessId(hwnd, out pid);
                using (Process p = Process.GetProcessById((int)pid))
                {
                    return (p.ProcessName ?? "").ToLowerInvariant();
                }
            }
            catch
            {
                return "";
            }
        }

        private static void SendKey(ushort vk)
        {
            var inputs = new INPUT[2];
            inputs[0].Type = INPUT_KEYBOARD;
            inputs[0].U.ki.wVk = vk;
            inputs[1].Type = INPUT_KEYBOARD;
            inputs[1].U.ki.wVk = vk;
            inputs[1].U.ki.dwFlags = KEYEVENTF_KEYUP;
            SendInput((uint)inputs.Length, inputs, Marshal.SizeOf(typeof(INPUT)));
        }

        private static void SendKeyCombo(ushort modifierVk, ushort keyVk)
        {
            var inputs = new INPUT[4];
            inputs[0].Type = INPUT_KEYBOARD;
            inputs[0].U.ki.wVk = modifierVk;
            inputs[1].Type = INPUT_KEYBOARD;
            inputs[1].U.ki.wVk = keyVk;
            inputs[2].Type = INPUT_KEYBOARD;
            inputs[2].U.ki.wVk = keyVk;
            inputs[2].U.ki.dwFlags = KEYEVENTF_KEYUP;
            inputs[3].Type = INPUT_KEYBOARD;
            inputs[3].U.ki.wVk = modifierVk;
            inputs[3].U.ki.dwFlags = KEYEVENTF_KEYUP;
            SendInput((uint)inputs.Length, inputs, Marshal.SizeOf(typeof(INPUT)));
        }
    }
}
