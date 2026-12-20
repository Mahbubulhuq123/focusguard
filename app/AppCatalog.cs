using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Xml;
using Microsoft.Win32;

namespace FocusGuardApp
{
    public sealed class InstalledSoftware
    {
        public string Name;
        public string ExeName;
        public string ExePath;

        public InstalledSoftware(string name, string exeName, string exePath)
        {
            Name = name ?? "";
            ExeName = (exeName ?? "").ToLowerInvariant();
            ExePath = exePath ?? "";
        }

        public string DisplayLabel
        {
            get
            {
                if (string.IsNullOrEmpty(Name) || string.Equals(Name, ExeName, StringComparison.OrdinalIgnoreCase))
                {
                    return ExeName;
                }
                return Name + "  (" + ExeName + ")";
            }
        }

        public override string ToString()
        {
            return DisplayLabel;
        }
    }

    public static class AppCatalog
    {
        [DllImport("shlwapi.dll", CharSet = CharSet.Unicode)]
        private static extern int SHLoadIndirectString(string pszSource, StringBuilder pszOutBuf, int cchOutBuf, IntPtr ppvReserved);

        private delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);

        [DllImport("user32.dll")]
        private static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);

        [DllImport("user32.dll")]
        private static extern bool IsWindowVisible(IntPtr hWnd);

        [DllImport("user32.dll")]
        private static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint lpdwProcessId);

        private static readonly Regex ExeNameRegex = new Regex("^[a-z0-9][a-z0-9._ ()+-]{0,115}\\.exe$", RegexOptions.IgnoreCase | RegexOptions.Compiled);
        private static readonly Regex ProcessStartRegex = new Regex("--processStart(?:=|\\s+)(?:\"([^\"]+)\"|(\\S+))", RegexOptions.IgnoreCase | RegexOptions.Compiled);

        // Mirrors daemon/config.js PROTECTED_SYSTEM_EXES so critical OS/shell/admin and FocusGuard processes can never be blocked.
        private static readonly HashSet<string> ProtectedSystemExes = new HashSet<string>(StringComparer.OrdinalIgnoreCase)
        {
            "focusguardapp.exe",
            "focusguardservice.exe",
            "node.exe",
            "system",
            "system.exe",
            "idle.exe",
            "registry.exe",
            "smss.exe",
            "csrss.exe",
            "wininit.exe",
            "services.exe",
            "lsass.exe",
            "lsm.exe",
            "svchost.exe",
            "fontdrvhost.exe",
            "dwm.exe",
            "winlogon.exe",
            "logonui.exe",
            "userinit.exe",
            "explorer.exe",
            "sihost.exe",
            "taskhostw.exe",
            "taskhost.exe",
            "ctfmon.exe",
            "conhost.exe",
            "dllhost.exe",
            "rundll32.exe",
            "regsvr32.exe",
            "msiexec.exe",
            "spoolsv.exe",
            "audiodg.exe",
            "wmiprvse.exe",
            "searchindexer.exe",
            "searchhost.exe",
            "searchapp.exe",
            "startmenuexperiencehost.exe",
            "shellexperiencehost.exe",
            "textinputhost.exe",
            "runtimebroker.exe",
            "applicationframehost.exe",
            "systemsettings.exe",
            "securityhealthservice.exe",
            "securityhealthsystray.exe",
            "msmpeng.exe",
            "nissrv.exe",
            "smartscreen.exe",
            "taskmgr.exe",
            "cmd.exe",
            "powershell.exe",
            "pwsh.exe",
            "windowsterminal.exe",
            "openconsole.exe",
            "sc.exe",
            "schtasks.exe",
            "icacls.exe",
            "reg.exe",
            "attrib.exe",
            "ipconfig.exe",
            "robocopy.exe",
            "takeown.exe",
            "tasklist.exe",
            "taskkill.exe",
            "net.exe",
            "netsh.exe",
            "wuauclt.exe",
            "trustedinstaller.exe",
            "tiworker.exe",
            "werfault.exe",
            "consent.exe",
            "wscript.exe",
            "cscript.exe",
            "mmc.exe",
            "control.exe",
            "msconfig.exe",
            "regedit.exe",
            "perfmon.exe",
            "resmon.exe"
        };

        private static readonly string[] IgnoredUtilityTokens = new string[]
        {
            "unins",
            "uninstall",
            "uninst",
            "setup",
            "installer",
            "updater",
            "crashhandler",
            "crashpad",
            "crashreport",
            "redist",
            "vcredist",
            "helper",
            "elevat",
            "maintenanceservice",
            "update.exe"
        };

        private static readonly object CacheLock = new object();
        private static List<InstalledSoftware> _cache = new List<InstalledSoftware>();
        private static bool _cacheLoaded;
        private static bool _refreshRunning;

        public static bool IsProtectedSystemExe(string exeName)
        {
            string norm = NormalizeExeNameOnly(exeName);
            return string.IsNullOrEmpty(norm) || ProtectedSystemExes.Contains(norm);
        }

        public static string NormalizeBlockableExe(string raw)
        {
            string norm = NormalizeExeNameOnly(raw);
            if (string.IsNullOrEmpty(norm)) return "";
            if (ProtectedSystemExes.Contains(norm)) return "";
            return norm;
        }

        private static string NormalizeExeNameOnly(string raw)
        {
            if (string.IsNullOrWhiteSpace(raw)) return "";
            string s = raw.Trim().Trim('"', '\'');
            int slash = Math.Max(s.LastIndexOf('\\'), s.LastIndexOf('/'));
            if (slash >= 0) s = s.Substring(slash + 1);
            s = s.Trim().ToLowerInvariant();
            if (string.IsNullOrEmpty(s)) return "";
            if (!s.EndsWith(".exe", StringComparison.OrdinalIgnoreCase))
            {
                if (s.IndexOf('.') >= 0) return "";
                s = s + ".exe";
            }
            if (!ExeNameRegex.IsMatch(s)) return "";
            return s;
        }

        public static List<InstalledSoftware> GetCached()
        {
            lock (CacheLock)
            {
                return new List<InstalledSoftware>(_cache);
            }
        }

        public static List<InstalledSoftware> GetCachedOrLoad()
        {
            lock (CacheLock)
            {
                if (_cacheLoaded && _cache.Count > 0)
                {
                    return new List<InstalledSoftware>(_cache);
                }
            }
            List<InstalledSoftware> loaded = LoadInstalledSoftware();
            lock (CacheLock)
            {
                _cache = loaded;
                _cacheLoaded = true;
                return new List<InstalledSoftware>(_cache);
            }
        }

        public static void RefreshAsync(Action<List<InstalledSoftware>> onDone)
        {
            lock (CacheLock)
            {
                if (_refreshRunning)
                {
                    if (onDone != null && _cacheLoaded)
                    {
                        onDone(new List<InstalledSoftware>(_cache));
                    }
                    return;
                }
                _refreshRunning = true;
            }

            var thread = new Thread(delegate()
            {
                List<InstalledSoftware> loaded = null;
                try
                {
                    loaded = LoadInstalledSoftware();
                    lock (CacheLock)
                    {
                        _cache = loaded;
                        _cacheLoaded = true;
                    }
                }
                catch
                {
                    lock (CacheLock)
                    {
                        loaded = new List<InstalledSoftware>(_cache);
                    }
                }
                finally
                {
                    lock (CacheLock)
                    {
                        _refreshRunning = false;
                    }
                }
                if (onDone != null)
                {
                    try { onDone(new List<InstalledSoftware>(loaded)); } catch { }
                }
            });
            thread.IsBackground = true;
            thread.SetApartmentState(ApartmentState.STA);
            thread.Start();
        }

        public static string ResolveDisplayName(string exe, Dictionary<string, string> serverLabels)
        {
            string key = NormalizeExeNameOnly(exe);
            if (string.IsNullOrEmpty(key)) return exe ?? "";

            string label;
            if (serverLabels != null && serverLabels.TryGetValue(key, out label) && !string.IsNullOrWhiteSpace(label))
            {
                return label.Trim();
            }

            lock (CacheLock)
            {
                for (int i = 0; i < _cache.Count; i++)
                {
                    if (string.Equals(_cache[i].ExeName, key, StringComparison.OrdinalIgnoreCase))
                    {
                        return _cache[i].Name;
                    }
                }
            }

            return PrettyExeStem(key);
        }

        public static string PrettyExeStem(string exe)
        {
            string stem = Path.GetFileNameWithoutExtension(exe ?? "");
            if (string.IsNullOrEmpty(stem)) return exe ?? "";
            if (stem.Length == 1) return stem.ToUpperInvariant();
            return char.ToUpperInvariant(stem[0]) + stem.Substring(1);
        }

        public static List<InstalledSoftware> LoadInstalledSoftware()
        {
            var byExe = new Dictionary<string, InstalledSoftware>(StringComparer.OrdinalIgnoreCase);

            // 1. Start Menu & Desktop shortcuts (.lnk) — best human-friendly names & supports non-C: drives & Squirrel/Electron Update.exe.
            ScanShortcuts(byExe);

            // 2. Windows Registry Uninstall keys (64-bit HKLM, 32-bit HKLM, HKCU).
            ScanRegistryUninstall(byExe);

            // 3. Microsoft Store / UWP packages (AppxManifest.xml + SHLoadIndirectString).
            ScanStorePackages(byExe);

            // 4. Currently running windowed apps (catches portable software never installed via MSI/Start Menu).
            ScanRunningWindowedApps(byExe);

            var list = new List<InstalledSoftware>(byExe.Values);
            list.Sort(delegate(InstalledSoftware a, InstalledSoftware b)
            {
                int cmp = string.Compare(a.Name, b.Name, StringComparison.OrdinalIgnoreCase);
                if (cmp != 0) return cmp;
                return string.Compare(a.ExeName, b.ExeName, StringComparison.OrdinalIgnoreCase);
            });
            return list;
        }

        private static void AddCandidate(Dictionary<string, InstalledSoftware> map, string rawName, string exePathOrName, bool preferExistingName)
        {
            string exeName = NormalizeBlockableExe(exePathOrName);
            if (string.IsNullOrEmpty(exeName)) return;
            if (IsUtilityExe(exeName, rawName)) return;
            if (IsWindowsSystemPath(exePathOrName)) return;

            string cleanName = CleanDisplayName(rawName, exeName);
            if (string.IsNullOrEmpty(cleanName)) cleanName = PrettyExeStem(exeName);

            InstalledSoftware existing;
            if (map.TryGetValue(exeName, out existing))
            {
                if (!preferExistingName && IsBetterName(cleanName, existing.Name, exeName))
                {
                    existing.Name = cleanName;
                }
                if (string.IsNullOrEmpty(existing.ExePath) && !string.IsNullOrEmpty(exePathOrName) && exePathOrName.IndexOf('\\') >= 0)
                {
                    existing.ExePath = exePathOrName;
                }
                return;
            }

            string pathVal = (!string.IsNullOrEmpty(exePathOrName) && exePathOrName.IndexOf('\\') >= 0) ? exePathOrName : "";
            map[exeName] = new InstalledSoftware(cleanName, exeName, pathVal);
        }

        private static bool IsBetterName(string candidate, string existing, string exeName)
        {
            if (string.IsNullOrWhiteSpace(candidate)) return false;
            if (string.IsNullOrWhiteSpace(existing)) return true;
            string stem = Path.GetFileNameWithoutExtension(exeName);
            bool existIsStem = string.Equals(existing, stem, StringComparison.OrdinalIgnoreCase) || string.Equals(existing, exeName, StringComparison.OrdinalIgnoreCase);
            bool candIsStem = string.Equals(candidate, stem, StringComparison.OrdinalIgnoreCase) || string.Equals(candidate, exeName, StringComparison.OrdinalIgnoreCase);
            if (existIsStem && !candIsStem) return true;
            if (!existIsStem && candIsStem) return false;
            // Prefer concise readable names over overly long versioned strings.
            if (existing.Length > 36 && candidate.Length < existing.Length) return true;
            return false;
        }

        private static string CleanDisplayName(string rawName, string exeName)
        {
            if (string.IsNullOrWhiteSpace(rawName)) return PrettyExeStem(exeName);
            string s = rawName.Trim();
            if (s.StartsWith("@{", StringComparison.Ordinal) || s.StartsWith("ms-resource:", StringComparison.OrdinalIgnoreCase))
            {
                return PrettyExeStem(exeName);
            }
            if (s.EndsWith(".lnk", StringComparison.OrdinalIgnoreCase)) s = s.Substring(0, s.Length - 4).Trim();
            if (s.EndsWith(".exe", StringComparison.OrdinalIgnoreCase)) s = s.Substring(0, s.Length - 4).Trim();
            if (s.Length > 80) s = s.Substring(0, 80).Trim();
            return s;
        }

        private static bool IsUtilityExe(string exeName, string displayName)
        {
            string lowerExe = (exeName ?? "").ToLowerInvariant();
            string lowerName = (displayName ?? "").ToLowerInvariant();
            if (lowerName.IndexOf("uninstall", StringComparison.Ordinal) >= 0) return true;
            if (lowerName.IndexOf("documentation", StringComparison.Ordinal) >= 0) return true;
            if (lowerName.IndexOf("readme", StringComparison.Ordinal) >= 0) return true;
            for (int i = 0; i < IgnoredUtilityTokens.Length; i++)
            {
                string tok = IgnoredUtilityTokens[i];
                if (lowerExe.IndexOf(tok, StringComparison.Ordinal) >= 0)
                {
                    return true;
                }
            }
            return false;
        }

        private static bool IsWindowsSystemPath(string pathStr)
        {
            if (string.IsNullOrWhiteSpace(pathStr)) return false;
            string p = pathStr.Trim().Trim('"');
            string winDir = Environment.GetFolderPath(Environment.SpecialFolder.Windows);
            if (!string.IsNullOrEmpty(winDir))
            {
                if (p.StartsWith(winDir + "\\System32\\", StringComparison.OrdinalIgnoreCase) ||
                    p.StartsWith(winDir + "\\SysWOW64\\", StringComparison.OrdinalIgnoreCase) ||
                    p.StartsWith(winDir + "\\WinSxS\\", StringComparison.OrdinalIgnoreCase))
                {
                    return true;
                }
            }
            return false;
        }

        private static void ScanShortcuts(Dictionary<string, InstalledSoftware> map)
        {
            var roots = new List<string>();
            TryAddDir(roots, Environment.GetFolderPath(Environment.SpecialFolder.CommonStartMenu));
            TryAddDir(roots, Environment.GetFolderPath(Environment.SpecialFolder.StartMenu));
            TryAddDir(roots, Environment.GetFolderPath(Environment.SpecialFolder.CommonDesktopDirectory));
            TryAddDir(roots, Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory));

            Type shellType = Type.GetTypeFromProgID("WScript.Shell");
            if (shellType == null) return;

            object shellObj = null;
            try
            {
                shellObj = Activator.CreateInstance(shellType);
                for (int r = 0; r < roots.Count; r++)
                {
                    var files = new List<string>();
                    CollectLnkFiles(roots[r], files, 0);
                    for (int i = 0; i < files.Count; i++)
                    {
                        object sc = null;
                        try
                        {
                            sc = shellType.InvokeMember("CreateShortcut", BindingFlags.InvokeMethod, null, shellObj, new object[] { files[i] });
                            if (sc == null) continue;
                            Type scType = sc.GetType();
                            string target = Convert.ToString(scType.InvokeMember("TargetPath", BindingFlags.GetProperty, null, sc, null)) ?? "";
                            string args = Convert.ToString(scType.InvokeMember("Arguments", BindingFlags.GetProperty, null, sc, null)) ?? "";
                            if (string.IsNullOrWhiteSpace(target)) continue;

                            string resolvedTarget = ResolveSquirrelTarget(target, args);
                            if (string.IsNullOrWhiteSpace(resolvedTarget)) continue;
                            if (!resolvedTarget.EndsWith(".exe", StringComparison.OrdinalIgnoreCase)) continue;

                            string shortcutName = Path.GetFileNameWithoutExtension(files[i]);
                            AddCandidate(map, shortcutName, resolvedTarget, false);
                        }
                        catch { }
                        finally
                        {
                            if (sc != null)
                            {
                                try { Marshal.ReleaseComObject(sc); } catch { }
                            }
                        }
                    }
                }
            }
            catch { }
            finally
            {
                if (shellObj != null)
                {
                    try { Marshal.ReleaseComObject(shellObj); } catch { }
                }
            }
        }

        private static string ResolveSquirrelTarget(string targetPath, string arguments)
        {
            string trimmed = (targetPath ?? "").Trim().Trim('"');
            string file = Path.GetFileName(trimmed);
            if (string.Equals(file, "Update.exe", StringComparison.OrdinalIgnoreCase) && !string.IsNullOrWhiteSpace(arguments))
            {
                Match m = ProcessStartRegex.Match(arguments);
                if (m.Success)
                {
                    string proc = !string.IsNullOrEmpty(m.Groups[1].Value) ? m.Groups[1].Value : m.Groups[2].Value;
                    if (!string.IsNullOrWhiteSpace(proc))
                    {
                        return proc.Trim().Trim('"');
                    }
                }
            }
            return trimmed;
        }

        private static void TryAddDir(List<string> dirs, string pathStr)
        {
            if (string.IsNullOrWhiteSpace(pathStr)) return;
            try
            {
                if (Directory.Exists(pathStr)) dirs.Add(pathStr);
            }
            catch { }
        }

        private static void CollectLnkFiles(string dir, List<string> acc, int depth)
        {
            if (depth > 5 || acc.Count > 1200) return;
            try
            {
                string[] files = Directory.GetFiles(dir, "*.lnk");
                for (int i = 0; i < files.Length; i++) acc.Add(files[i]);
                string[] subdirs = Directory.GetDirectories(dir);
                for (int i = 0; i < subdirs.Length; i++)
                {
                    CollectLnkFiles(subdirs[i], acc, depth + 1);
                }
            }
            catch { }
        }

        private static void ScanRegistryUninstall(Dictionary<string, InstalledSoftware> map)
        {
            const string uninstallPath = @"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall";
            ScanRegistryView(map, RegistryHive.LocalMachine, RegistryView.Registry64, uninstallPath);
            ScanRegistryView(map, RegistryHive.LocalMachine, RegistryView.Registry32, uninstallPath);
            ScanRegistryView(map, RegistryHive.CurrentUser, RegistryView.Default, uninstallPath);
        }

        private static void ScanRegistryView(Dictionary<string, InstalledSoftware> map, RegistryHive hive, RegistryView view, string subPath)
        {
            try
            {
                using (RegistryKey baseKey = RegistryKey.OpenBaseKey(hive, view))
                using (RegistryKey root = baseKey.OpenSubKey(subPath))
                {
                    if (root == null) return;
                    string[] names = root.GetSubKeyNames();
                    for (int i = 0; i < names.Length; i++)
                    {
                        try
                        {
                            using (RegistryKey sub = root.OpenSubKey(names[i]))
                            {
                                if (sub == null) continue;
                                object sysComp = sub.GetValue("SystemComponent");
                                if (sysComp != null && Convert.ToInt32(sysComp) == 1) continue;

                                string displayName = Convert.ToString(sub.GetValue("DisplayName")) ?? "";
                                if (string.IsNullOrWhiteSpace(displayName)) continue;

                                string exe = ExtractExePath(Convert.ToString(sub.GetValue("DisplayIcon")));
                                if (string.IsNullOrEmpty(exe))
                                {
                                    string installLoc = Convert.ToString(sub.GetValue("InstallLocation")) ?? "";
                                    exe = FindMainExeInDir(installLoc, displayName);
                                }
                                if (string.IsNullOrEmpty(exe)) continue;

                                AddCandidate(map, displayName, exe, true);
                            }
                        }
                        catch { }
                    }
                }
            }
            catch { }
        }

        private static string ExtractExePath(string raw)
        {
            if (string.IsNullOrWhiteSpace(raw)) return "";
            string s = raw.Trim();
            if (s.StartsWith("\"", StringComparison.Ordinal))
            {
                int close = s.IndexOf('"', 1);
                if (close > 1) s = s.Substring(1, close - 1);
            }
            else
            {
                int comma = s.IndexOf(',');
                if (comma > 0) s = s.Substring(0, comma);
            }
            s = s.Trim().Trim('"');
            int exeIdx = s.IndexOf(".exe", StringComparison.OrdinalIgnoreCase);
            if (exeIdx < 0) return "";
            return s.Substring(0, exeIdx + 4);
        }

        private static string FindMainExeInDir(string dir, string displayName)
        {
            if (string.IsNullOrWhiteSpace(dir)) return "";
            string cleanDir = dir.Trim().Trim('"');
            try
            {
                if (!Directory.Exists(cleanDir)) return "";
                string[] exes = Directory.GetFiles(cleanDir, "*.exe", SearchOption.TopDirectoryOnly);
                if (exes.Length == 0)
                {
                    string binDir = Path.Combine(cleanDir, "bin");
                    if (Directory.Exists(binDir))
                    {
                        exes = Directory.GetFiles(binDir, "*.exe", SearchOption.TopDirectoryOnly);
                    }
                }
                string compactName = CompactAlnum(displayName);
                string fallback = "";
                for (int i = 0; i < exes.Length; i++)
                {
                    string file = Path.GetFileName(exes[i]);
                    if (string.IsNullOrEmpty(NormalizeBlockableExe(file))) continue;
                    if (IsUtilityExe(file, "")) continue;
                    string stem = CompactAlnum(Path.GetFileNameWithoutExtension(file));
                    if (!string.IsNullOrEmpty(compactName) && !string.IsNullOrEmpty(stem) &&
                        (compactName.IndexOf(stem, StringComparison.Ordinal) >= 0 || stem.IndexOf(compactName, StringComparison.Ordinal) >= 0))
                    {
                        return exes[i];
                    }
                    if (string.IsNullOrEmpty(fallback)) fallback = exes[i];
                }
                return fallback;
            }
            catch
            {
                return "";
            }
        }

        private static void ScanStorePackages(Dictionary<string, InstalledSoftware> map)
        {
            const string pkgRoot = @"Software\Classes\Local Settings\Software\Microsoft\Windows\CurrentVersion\AppModel\Repository\Packages";
            try
            {
                using (RegistryKey root = Registry.CurrentUser.OpenSubKey(pkgRoot))
                {
                    if (root == null) return;
                    string[] pkgNames = root.GetSubKeyNames();
                    for (int i = 0; i < pkgNames.Length; i++)
                    {
                        string pkgName = pkgNames[i];
                        if (pkgName.IndexOf("VCLibs", StringComparison.OrdinalIgnoreCase) >= 0 ||
                            pkgName.IndexOf("UI.Xaml", StringComparison.OrdinalIgnoreCase) >= 0 ||
                            pkgName.IndexOf("WindowsAppRuntime", StringComparison.OrdinalIgnoreCase) >= 0 ||
                            pkgName.IndexOf(".NET.Native", StringComparison.OrdinalIgnoreCase) >= 0 ||
                            pkgName.IndexOf("LanguageExperiencePack", StringComparison.OrdinalIgnoreCase) >= 0)
                        {
                            continue;
                        }
                        try
                        {
                            using (RegistryKey pkg = root.OpenSubKey(pkgName))
                            {
                                if (pkg == null) continue;
                                string folder = Convert.ToString(pkg.GetValue("PackageRootFolder")) ?? "";
                                if (string.IsNullOrWhiteSpace(folder)) continue;
                                string manifestPath = Path.Combine(folder, "AppxManifest.xml");
                                if (!File.Exists(manifestPath)) continue;

                                string rawXml = File.ReadAllText(manifestPath, Encoding.UTF8);
                                if (rawXml.IndexOf("Executable=", StringComparison.OrdinalIgnoreCase) < 0) continue;

                                var doc = new XmlDocument();
                                doc.XmlResolver = null;
                                doc.LoadXml(rawXml);

                                string rawDisplay = Convert.ToString(pkg.GetValue("DisplayName")) ?? "";
                                string displayName = null;

                                XmlNodeList appNodes = doc.GetElementsByTagName("Application");
                                for (int a = 0; a < appNodes.Count; a++)
                                {
                                    XmlAttribute exeAttr = appNodes[a].Attributes != null ? appNodes[a].Attributes["Executable"] : null;
                                    if (exeAttr == null || string.IsNullOrWhiteSpace(exeAttr.Value)) continue;
                                    string relExe = exeAttr.Value.Trim();
                                    if (!relExe.EndsWith(".exe", StringComparison.OrdinalIgnoreCase)) continue;
                                    string fullExe = Path.Combine(folder, relExe);
                                    string normExe = NormalizeBlockableExe(fullExe);
                                    if (string.IsNullOrEmpty(normExe) || IsUtilityExe(normExe, "") || IsWindowsSystemPath(fullExe)) continue;
                                    if (map.ContainsKey(normExe)) continue;

                                    if (displayName == null)
                                    {
                                        displayName = ResolveIndirectString(rawDisplay);
                                    }
                                    string appDisplay = displayName;
                                    if (string.IsNullOrWhiteSpace(appDisplay))
                                    {
                                        XmlNodeList veNodes = ((XmlElement)appNodes[a]).GetElementsByTagName("uap:VisualElements");
                                        if (veNodes.Count == 0) veNodes = ((XmlElement)appNodes[a]).GetElementsByTagName("VisualElements");
                                        if (veNodes.Count > 0 && veNodes[0].Attributes != null && veNodes[0].Attributes["DisplayName"] != null)
                                        {
                                            appDisplay = ResolveIndirectString(veNodes[0].Attributes["DisplayName"].Value);
                                        }
                                    }

                                    AddCandidate(map, appDisplay, fullExe, true);
                                }
                            }
                        }
                        catch { }
                    }
                }
            }
            catch { }
        }

        private static string ResolveIndirectString(string value)
        {
            if (string.IsNullOrWhiteSpace(value)) return "";
            string s = value.Trim();
            if (!s.StartsWith("@{", StringComparison.Ordinal)) return s;
            try
            {
                var sb = new StringBuilder(256);
                int hr = SHLoadIndirectString(s, sb, sb.Capacity, IntPtr.Zero);
                if (hr == 0)
                {
                    string resolved = sb.ToString().Trim();
                    if (!string.IsNullOrEmpty(resolved)) return resolved;
                }
            }
            catch { }
            return "";
        }

        private static void ScanRunningWindowedApps(Dictionary<string, InstalledSoftware> map)
        {
            var pids = new HashSet<int>();
            try
            {
                EnumWindows(delegate(IntPtr hWnd, IntPtr lParam)
                {
                    if (!IsWindowVisible(hWnd)) return true;
                    uint pid = 0;
                    GetWindowThreadProcessId(hWnd, out pid);
                    if (pid > 4) pids.Add((int)pid);
                    return true;
                }, IntPtr.Zero);
            }
            catch
            {
                return;
            }

            foreach (int pid in pids)
            {
                Process p = null;
                try
                {
                    p = Process.GetProcessById(pid);
                    string exeName = NormalizeBlockableExe(p.ProcessName + ".exe");
                    if (string.IsNullOrEmpty(exeName) || map.ContainsKey(exeName)) continue;

                    string fullPath = "";
                    string desc = "";
                    try
                    {
                        if (p.MainModule != null)
                        {
                            fullPath = p.MainModule.FileName ?? "";
                            if (p.MainModule.FileVersionInfo != null)
                            {
                                desc = p.MainModule.FileVersionInfo.FileDescription ?? "";
                                if (string.IsNullOrWhiteSpace(desc))
                                {
                                    desc = p.MainModule.FileVersionInfo.ProductName ?? "";
                                }
                            }
                        }
                    }
                    catch { }

                    if (string.IsNullOrWhiteSpace(desc))
                    {
                        desc = PrettyExeStem(exeName);
                    }
                    AddCandidate(map, desc, string.IsNullOrEmpty(fullPath) ? exeName : fullPath, true);
                }
                catch { }
                finally
                {
                    if (p != null)
                    {
                        try { p.Dispose(); } catch { }
                    }
                }
            }
        }

        // --- Live Partial-Name & Fuzzy Search ---

        public static List<InstalledSoftware> FilterSuggestions(IList<InstalledSoftware> apps, string query, ICollection<string> excludedExes, int limit)
        {
            var results = new List<InstalledSoftware>();
            if (apps == null || apps.Count == 0) return results;

            var excluded = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            if (excludedExes != null)
            {
                foreach (string ex in excludedExes)
                {
                    string n = NormalizeExeNameOnly(ex);
                    if (!string.IsNullOrEmpty(n)) excluded.Add(n);
                }
            }

            string q = (query ?? "").Trim();
            if (string.IsNullOrEmpty(q))
            {
                for (int i = 0; i < apps.Count; i++)
                {
                    if (excluded.Contains(apps[i].ExeName)) continue;
                    results.Add(apps[i]);
                    if (limit > 0 && results.Count >= limit) break;
                }
                return results;
            }

            string qLower = q.ToLowerInvariant();
            string qCompact = CompactAlnum(qLower);

            var scored = new List<ScoredMatch>();
            for (int i = 0; i < apps.Count; i++)
            {
                InstalledSoftware app = apps[i];
                if (excluded.Contains(app.ExeName)) continue;
                int score = ScoreMatch(app, qLower, qCompact);
                if (score < int.MaxValue)
                {
                    scored.Add(new ScoredMatch(app, score));
                }
            }

            scored.Sort(delegate(ScoredMatch a, ScoredMatch b)
            {
                if (a.Score != b.Score) return a.Score.CompareTo(b.Score);
                return string.Compare(a.App.Name, b.App.Name, StringComparison.OrdinalIgnoreCase);
            });

            int maxOut = limit > 0 ? Math.Min(limit, scored.Count) : scored.Count;
            for (int i = 0; i < maxOut; i++)
            {
                results.Add(scored[i].App);
            }
            return results;
        }

        public static InstalledSoftware ResolveInput(string input, IList<InstalledSoftware> apps, ICollection<string> excludedExes)
        {
            string raw = (input ?? "").Trim();
            if (string.IsNullOrEmpty(raw)) return null;

            // Exact exe match in catalog first.
            string directExe = NormalizeBlockableExe(raw);
            if (!string.IsNullOrEmpty(directExe) && apps != null)
            {
                for (int i = 0; i < apps.Count; i++)
                {
                    if (string.Equals(apps[i].ExeName, directExe, StringComparison.OrdinalIgnoreCase))
                    {
                        return apps[i];
                    }
                }
            }

            // Ranked partial/fuzzy suggestion match.
            List<InstalledSoftware> matches = FilterSuggestions(apps, raw, excludedExes, 1);
            if (matches.Count > 0) return matches[0];

            // Fallback: explicit .exe typed manually (e.g. portable app not currently running).
            if (raw.EndsWith(".exe", StringComparison.OrdinalIgnoreCase) && !string.IsNullOrEmpty(directExe))
            {
                return new InstalledSoftware(PrettyExeStem(directExe), directExe, "");
            }
            return null;
        }

        private sealed class ScoredMatch
        {
            public readonly InstalledSoftware App;
            public readonly int Score;
            public ScoredMatch(InstalledSoftware app, int score)
            {
                App = app;
                Score = score;
            }
        }

        private static int ScoreMatch(InstalledSoftware app, string qLower, string qCompact)
        {
            string nameLower = (app.Name ?? "").ToLowerInvariant();
            string exeLower = (app.ExeName ?? "").ToLowerInvariant();
            string exeStem = Path.GetFileNameWithoutExtension(exeLower);

            // 0: Name starts with query
            if (nameLower.StartsWith(qLower, StringComparison.Ordinal)) return 0;

            // 1: Any word in Name starts with query
            string[] words = SplitWords(nameLower);
            for (int i = 0; i < words.Length; i++)
            {
                if (words[i].StartsWith(qLower, StringComparison.Ordinal)) return 1;
            }

            // 2: Name contains query OR compact alphanumeric match
            if (nameLower.IndexOf(qLower, StringComparison.Ordinal) >= 0) return 2;
            string nameCompact = CompactAlnum(nameLower);
            if (!string.IsNullOrEmpty(qCompact) && nameCompact.IndexOf(qCompact, StringComparison.Ordinal) >= 0) return 2;

            // 3: Exe name or stem matches
            if (exeLower.StartsWith(qLower, StringComparison.Ordinal) || exeStem.StartsWith(qLower, StringComparison.Ordinal)) return 3;
            if (exeLower.IndexOf(qLower, StringComparison.Ordinal) >= 0) return 3;

            // 4: Acronym / initials match (e.g. "vsc" -> "Visual Studio Code", "as" -> "Android Studio")
            if (words.Length >= 2 && qCompact.Length >= 2)
            {
                var acro = new StringBuilder();
                for (int i = 0; i < words.Length; i++)
                {
                    if (words[i].Length > 0) acro.Append(words[i][0]);
                }
                if (acro.ToString().StartsWith(qCompact, StringComparison.Ordinal)) return 4;
            }

            // 5: 1-edit Levenshtein typo tolerance on words or exe stem (length >= 4)
            if (qCompact.Length >= 4)
            {
                if (IsWithinOneEdit(qCompact, CompactAlnum(exeStem))) return 5;
                for (int i = 0; i < words.Length; i++)
                {
                    string w = CompactAlnum(words[i]);
                    if (w.Length >= 4 && IsWithinOneEdit(qCompact, w)) return 5;
                    if (w.Length > qCompact.Length && IsWithinOneEdit(qCompact, w.Substring(0, qCompact.Length))) return 5;
                }
            }

            return int.MaxValue;
        }

        private static string[] SplitWords(string text)
        {
            return (text ?? "").Split(new char[] { ' ', '-', '_', '.', '(', ')', '/', '\\' }, StringSplitOptions.RemoveEmptyEntries);
        }

        private static string CompactAlnum(string text)
        {
            if (string.IsNullOrEmpty(text)) return "";
            var sb = new StringBuilder(text.Length);
            for (int i = 0; i < text.Length; i++)
            {
                char c = text[i];
                if (char.IsLetterOrDigit(c)) sb.Append(char.ToLowerInvariant(c));
            }
            return sb.ToString();
        }

        private static bool IsWithinOneEdit(string a, string b)
        {
            int la = a.Length;
            int lb = b.Length;
            if (Math.Abs(la - lb) > 1) return false;
            int i = 0;
            int j = 0;
            int edits = 0;
            while (i < la && j < lb)
            {
                if (a[i] == b[j])
                {
                    i++;
                    j++;
                }
                else
                {
                    edits++;
                    if (edits > 1) return false;
                    if (la > lb) i++;
                    else if (lb > la) j++;
                    else
                    {
                        i++;
                        j++;
                    }
                }
            }
            if (i < la || j < lb) edits++;
            return edits <= 1;
        }
    }

    public sealed class AppBlockerGuard
    {
        private int _busy;
        private readonly Dictionary<string, DateTime> _lastNotifiedUtc = new Dictionary<string, DateTime>(StringComparer.OrdinalIgnoreCase);

        public void TickAsync(
            bool active,
            string[] effectiveBlockedApps,
            Dictionary<string, string> appLabels,
            string scheduleLabel,
            string endsAtLabel,
            Action<string, string> onBlocked)
        {
            if (!active || effectiveBlockedApps == null || effectiveBlockedApps.Length == 0) return;
            if (Interlocked.CompareExchange(ref _busy, 1, 0) != 0) return;

            var appsCopy = new string[effectiveBlockedApps.Length];
            Array.Copy(effectiveBlockedApps, appsCopy, effectiveBlockedApps.Length);
            var labelsCopy = appLabels != null
                ? new Dictionary<string, string>(appLabels, StringComparer.OrdinalIgnoreCase)
                : new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);

            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    EnforceOnce(appsCopy, labelsCopy, scheduleLabel, endsAtLabel, onBlocked);
                }
                catch { }
                finally
                {
                    Interlocked.Exchange(ref _busy, 0);
                }
            });
        }

        private void EnforceOnce(
            string[] blockedApps,
            Dictionary<string, string> appLabels,
            string scheduleLabel,
            string endsAtLabel,
            Action<string, string> onBlocked)
        {
            DateTime nowUtc = DateTime.UtcNow;
            for (int i = 0; i < blockedApps.Length; i++)
            {
                string exe = AppCatalog.NormalizeBlockableExe(blockedApps[i]);
                if (string.IsNullOrEmpty(exe)) continue;
                string stem = Path.GetFileNameWithoutExtension(exe);
                if (string.IsNullOrEmpty(stem)) continue;

                Process[] procs = null;
                bool killedAny = false;
                try
                {
                    procs = Process.GetProcessesByName(stem);
                    for (int p = 0; p < procs.Length; p++)
                    {
                        try
                        {
                            if (!procs[p].HasExited)
                            {
                                procs[p].Kill();
                                killedAny = true;
                            }
                        }
                        catch { }
                        finally
                        {
                            try { procs[p].Dispose(); } catch { }
                        }
                    }
                }
                catch { }

                if (killedAny && onBlocked != null)
                {
                    DateTime lastUtc;
                    if (!_lastNotifiedUtc.TryGetValue(exe, out lastUtc) || (nowUtc - lastUtc).TotalSeconds >= 4.0)
                    {
                        _lastNotifiedUtc[exe] = nowUtc;
                        string displayName = AppCatalog.ResolveDisplayName(exe, appLabels);
                        string why = string.IsNullOrEmpty(scheduleLabel) ? "Focus Active" : scheduleLabel;
                        string untilPart = string.IsNullOrEmpty(endsAtLabel) ? "" : (" (until " + endsAtLabel + ")");
                        onBlocked(
                            "Blocked Software: " + displayName,
                            displayName + " (" + exe + ") is blocked during " + why + untilPart + "."
                        );
                    }
                }
            }
        }
    }
}
