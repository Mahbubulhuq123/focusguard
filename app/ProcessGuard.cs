using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

namespace FocusGuardApp
{
    /// <summary>
    /// Uninstall Protection process hardening (active ONLY while uninstallProtectionEnabled == true):
    /// 1. Denies PROCESS_TERMINATE in our process DACL so standard Task Manager "End task" gets Access Denied
    ///    (while Task Manager stays normal for every other app).
    /// 2. Runs a hidden companion watchdog (FocusGuardApp.exe --watchdog) that relaunches FocusGuardApp
    ///    within ~1s if forcibly terminated (e.g. via elevated Admin Task Manager / taskkill).
    /// 3. Releases the deny DACL and stops the watchdog cleanly on in-app/CLI updates, verified uninstalls,
    ///    Windows shutdown, or when Uninstall Protection is turned OFF.
    /// shortcut: an elevated Admin killing both processes in the same millisecond (SeDebugPrivilege) can still stop both;
    /// upgrade to a kernel-signed PPL service only if EV driver signing is ever added.
    /// </summary>
    internal static class ProcessGuard
    {
        private const uint DACL_SECURITY_INFORMATION = 0x4u;
        private const int PROCESS_TERMINATE = 0x0001;
        public const string MainMutexName = "Local\\FocusGuardDesktopAppMutex";
        public const string WatchdogMutexName = "Local\\FocusGuardDesktopWatchdogMutex";
        public const string WatchdogStopEventName = "Local\\FocusGuardWatchdogStopEvent";

        private static readonly object _lock = new object();
        private static byte[] _originalDacl;
        private static bool _denyApplied;

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern bool GetKernelObjectSecurity(IntPtr h, uint info, byte[] sd, uint len, out uint needed);

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern bool SetKernelObjectSecurity(IntPtr h, uint info, byte[] sd);

        public static string GetDataDir()
        {
            string env = Environment.GetEnvironmentVariable("FOCUSGUARD_DATA_DIR");
            if (!string.IsNullOrEmpty(env)) return env.Trim();
            return @"C:\ProgramData\FocusGuard";
        }

        public static bool HasExternalExitSignal()
        {
            return HasExternalExitSignal(GetDataDir());
        }

        public static bool HasExternalExitSignal(string dataDir)
        {
            try
            {
                if (string.IsNullOrEmpty(dataDir)) return false;
                if (File.Exists(Path.Combine(dataDir, "updating.lock"))) return true;
                if (File.Exists(Path.Combine(dataDir, "graceful-exit.flag"))) return true;
            }
            catch { }
            return false;
        }

        public static bool ReadProtectionEnabledFromDisk()
        {
            return ReadProtectionEnabledFromDisk(GetDataDir());
        }

        public static bool ReadProtectionEnabledFromDisk(string dataDir)
        {
            try
            {
                string cfgPath = Path.Combine(dataDir, "config.json");
                if (!File.Exists(cfgPath)) return false;
                string raw = File.ReadAllText(cfgPath, Encoding.UTF8);
                var ser = new JavaScriptSerializer();
                var dict = ser.Deserialize<Dictionary<string, object>>(raw);
                if (dict == null) return false;
                object val;
                if (dict.TryGetValue("uninstallProtectionEnabled", out val) && val != null)
                {
                    if (val is bool) return (bool)val;
                    bool parsed;
                    if (bool.TryParse(val.ToString(), out parsed)) return parsed;
                }
            }
            catch { }
            return false;
        }

        /// <summary>Pure helper (unit-tested): prepends a WorldSid AccessDenied ACE for PROCESS_TERMINATE.</summary>
        public static byte[] BuildTerminateDenyDacl(byte[] originalDacl)
        {
            var sd = new RawSecurityDescriptor(originalDacl, 0);
            if (sd.DiscretionaryAcl == null)
            {
                sd.DiscretionaryAcl = new RawAcl(2, 1);
            }
            sd.DiscretionaryAcl.InsertAce(0, new CommonAce(
                AceFlags.None,
                AceQualifier.AccessDenied,
                PROCESS_TERMINATE,
                new SecurityIdentifier(WellKnownSidType.WorldSid, null),
                false,
                null));
            byte[] target = new byte[sd.BinaryLength];
            sd.GetBinaryForm(target, 0);
            return target;
        }

        public static void SetTerminateDeny(bool deny)
        {
            lock (_lock)
            {
                if (deny == _denyApplied) return;
                try
                {
                    using (Process cur = Process.GetCurrentProcess())
                    {
                        IntPtr h = cur.Handle;
                        if (_originalDacl == null)
                        {
                            uint need;
                            GetKernelObjectSecurity(h, DACL_SECURITY_INFORMATION, null, 0, out need);
                            if (need == 0) return;
                            byte[] buf = new byte[need];
                            uint readLen;
                            if (!GetKernelObjectSecurity(h, DACL_SECURITY_INFORMATION, buf, need, out readLen)) return;
                            _originalDacl = buf;
                        }

                        byte[] target = deny ? BuildTerminateDenyDacl(_originalDacl) : _originalDacl;
                        if (SetKernelObjectSecurity(h, DACL_SECURITY_INFORMATION, target))
                        {
                            _denyApplied = deny;
                        }
                    }
                }
                catch { }
            }
        }

        public static void SignalStopEvent()
        {
            try
            {
                using (var ev = new EventWaitHandle(false, EventResetMode.ManualReset, WatchdogStopEventName))
                {
                    ev.Set();
                }
            }
            catch { }
        }

        public static void ResetStopEvent()
        {
            try
            {
                using (var ev = new EventWaitHandle(false, EventResetMode.ManualReset, WatchdogStopEventName))
                {
                    ev.Reset();
                }
            }
            catch { }
        }

        public static void PrepareForGracefulExit()
        {
            SignalStopEvent();
            SetTerminateDeny(false);
        }

        /// <summary>Idempotent: keeps process DACL and companion watchdog synced with Uninstall Protection state.</summary>
        public static void Apply(bool protectionEnabled)
        {
            if (protectionEnabled)
            {
                if (HasExternalExitSignal()) return;
                ResetStopEvent();
                SetTerminateDeny(true);
                EnsureWatchdogRunning();
            }
            else
            {
                SetTerminateDeny(false);
                SignalStopEvent();
            }
        }

        private static string GetCurrentExePath()
        {
            try
            {
                using (Process cur = Process.GetCurrentProcess())
                {
                    if (cur.MainModule != null && !string.IsNullOrEmpty(cur.MainModule.FileName))
                    {
                        return cur.MainModule.FileName;
                    }
                }
            }
            catch { }
            return Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "FocusGuardApp.exe");
        }

        private static void EnsureWatchdogRunning()
        {
            try
            {
                if (HasExternalExitSignal()) return;
                Mutex existing;
                if (Mutex.TryOpenExisting(WatchdogMutexName, out existing))
                {
                    existing.Dispose();
                    return;
                }
                string exePath = GetCurrentExePath();
                if (!File.Exists(exePath)) return;
                var psi = new ProcessStartInfo();
                psi.FileName = exePath;
                psi.Arguments = "--watchdog";
                psi.UseShellExecute = false;
                psi.CreateNoWindow = true;
                psi.WorkingDirectory = Path.GetDirectoryName(exePath) ?? AppDomain.CurrentDomain.BaseDirectory;
                Process.Start(psi);
            }
            catch { }
        }

        public static bool ShouldExitWatchdog(string dataDir, bool protectionEnabled, EventWaitHandle stopEvent)
        {
            if (!protectionEnabled) return true;
            if (HasExternalExitSignal(dataDir)) return true;
            try
            {
                if (stopEvent != null && stopEvent.WaitOne(0)) return true;
            }
            catch { }
            return false;
        }

        private static bool SleepCheckCancel(int totalMs, string dataDir, bool protectionEnabled, EventWaitHandle stopEvent)
        {
            for (int elapsed = 0; elapsed < totalMs; elapsed += 200)
            {
                if (ShouldExitWatchdog(dataDir, protectionEnabled, stopEvent)) return false;
                Thread.Sleep(Math.Min(200, totalMs - elapsed));
            }
            return !ShouldExitWatchdog(dataDir, protectionEnabled, stopEvent);
        }

        public static int RunWatchdog()
        {
            bool created;
            using (var watchdogMutex = new Mutex(true, WatchdogMutexName, out created))
            {
                if (!created) return 0;

                EventWaitHandle stopEvent = null;
                try
                {
                    stopEvent = new EventWaitHandle(false, EventResetMode.ManualReset, WatchdogStopEventName);
                    string dataDir = GetDataDir();
                    string cfgPath = Path.Combine(dataDir, "config.json");
                    DateTime lastCfgWrite = File.Exists(cfgPath) ? File.GetLastWriteTimeUtc(cfgPath) : DateTime.MinValue;
                    bool protectionEnabled = ReadProtectionEnabledFromDisk(dataDir);

                    if (ShouldExitWatchdog(dataDir, protectionEnabled, stopEvent)) return 0;

                    SetTerminateDeny(true);

                    while (true)
                    {
                        if (!SleepCheckCancel(600, dataDir, protectionEnabled, stopEvent)) break;

                        try
                        {
                            DateTime mtime = File.Exists(cfgPath) ? File.GetLastWriteTimeUtc(cfgPath) : DateTime.MinValue;
                            if (mtime != lastCfgWrite)
                            {
                                lastCfgWrite = mtime;
                                protectionEnabled = ReadProtectionEnabledFromDisk(dataDir);
                            }
                        }
                        catch { }

                        if (ShouldExitWatchdog(dataDir, protectionEnabled, stopEvent)) break;

                        Mutex mainAlive;
                        if (Mutex.TryOpenExisting(MainMutexName, out mainAlive))
                        {
                            mainAlive.Dispose();
                            continue;
                        }

                        // Double-check after 400ms to avoid racing a graceful shutdown, update, or uninstall.
                        if (!SleepCheckCancel(400, dataDir, protectionEnabled, stopEvent)) break;

                        Mutex again;
                        if (Mutex.TryOpenExisting(MainMutexName, out again))
                        {
                            again.Dispose();
                            continue;
                        }

                        try
                        {
                            string exePath = GetCurrentExePath();
                            if (File.Exists(exePath))
                            {
                                var psi = new ProcessStartInfo();
                                psi.FileName = exePath;
                                psi.Arguments = "--tray --tamper-restarted";
                                psi.UseShellExecute = false;
                                psi.WorkingDirectory = Path.GetDirectoryName(exePath) ?? AppDomain.CurrentDomain.BaseDirectory;
                                Process.Start(psi);
                            }
                        }
                        catch { }

                        if (!SleepCheckCancel(3000, dataDir, protectionEnabled, stopEvent)) break;
                    }
                    return 0;
                }
                finally
                {
                    SetTerminateDeny(false);
                    if (stopEvent != null)
                    {
                        try { stopEvent.Dispose(); } catch { }
                    }
                }
            }
        }
    }
}
