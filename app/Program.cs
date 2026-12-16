using System;
using System.Collections.Generic;
using System.IO;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Threading;
using System.Windows.Automation;
using System.Windows.Forms;

namespace FocusGuardApp
{
    internal static class Program
    {
        [DllImport("user32.dll")]
        private static extern bool SetProcessDPIAware();

        private const string ShowEventName = "Local\\FocusGuardDesktopShowEvent";

        [STAThread]
        private static int Main(string[] args)
        {
            for (int i = 0; i < args.Length; i++)
            {
                if (string.Equals(args[i], "--self-test", StringComparison.OrdinalIgnoreCase))
                {
                    return RunSelfTests();
                }
                if (string.Equals(args[i], "--watchdog", StringComparison.OrdinalIgnoreCase))
                {
                    return ProcessGuard.RunWatchdog();
                }
            }

            bool createdNew;
            using (var mutex = new Mutex(true, ProcessGuard.MainMutexName, out createdNew))
            {
                EventWaitHandle showEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ShowEventName);
                if (!createdNew)
                {
                    // Signal existing tray instance to bring its window to the front.
                    showEvent.Set();
                    showEvent.Dispose();
                    return 0;
                }

                if (!ProcessGuard.HasExternalExitSignal())
                {
                    ProcessGuard.ResetStopEvent();
                }

                try { SetProcessDPIAware(); } catch { }
                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);

                bool startInTray = false;
                bool tamperRestarted = false;
                for (int i = 0; i < args.Length; i++)
                {
                    if (string.Equals(args[i], "--tray", StringComparison.OrdinalIgnoreCase))
                    {
                        startInTray = true;
                    }
                    else if (string.Equals(args[i], "--tamper-restarted", StringComparison.OrdinalIgnoreCase))
                    {
                        tamperRestarted = true;
                    }
                }

                using (var form = new MainForm(startInTray, tamperRestarted, showEvent))
                {
                    Application.Run(form);
                }
                showEvent.Dispose();
                return 0;
            }
        }

        private static int RunSelfTests()
        {
            try
            {
                // 1. ProcessGuard DACL builder prepends WorldSid AccessDenied ACE for PROCESS_TERMINATE (0x0001).
                var baseSd = new RawSecurityDescriptor("D:(A;;GA;;;BA)");
                byte[] orig = new byte[baseSd.BinaryLength];
                baseSd.GetBinaryForm(orig, 0);
                byte[] hardened = ProcessGuard.BuildTerminateDenyDacl(orig);
                var updatedSd = new RawSecurityDescriptor(hardened, 0);
                if (updatedSd.DiscretionaryAcl == null || updatedSd.DiscretionaryAcl.Count < 2)
                {
                    throw new Exception("Hardened DACL missing expected ACEs");
                }
                var firstAce = updatedSd.DiscretionaryAcl[0] as CommonAce;
                if (firstAce == null ||
                    firstAce.AceQualifier != AceQualifier.AccessDenied ||
                    firstAce.AccessMask != 0x0001 ||
                    !firstAce.SecurityIdentifier.Equals(new SecurityIdentifier(WellKnownSidType.WorldSid, null)))
                {
                    throw new Exception("First ACE is not WorldSid PROCESS_TERMINATE AccessDenied");
                }

                // 2. Watchdog exit checks respect protection OFF and updating.lock / graceful-exit.flag.
                string tmpDir = Path.Combine(Path.GetTempPath(), "fg_pg_test_" + Guid.NewGuid().ToString("N"));
                Directory.CreateDirectory(tmpDir);
                try
                {
                    if (!ProcessGuard.ShouldExitWatchdog(tmpDir, false, null))
                    {
                        throw new Exception("Watchdog must exit when protection is OFF");
                    }
                    if (ProcessGuard.ShouldExitWatchdog(tmpDir, true, null))
                    {
                        throw new Exception("Watchdog must stay alive when protection is ON and no exit flags exist");
                    }
                    File.WriteAllText(Path.Combine(tmpDir, "updating.lock"), "1");
                    if (!ProcessGuard.ShouldExitWatchdog(tmpDir, true, null))
                    {
                        throw new Exception("Watchdog must exit when updating.lock exists");
                    }
                    File.Delete(Path.Combine(tmpDir, "updating.lock"));
                    File.WriteAllText(Path.Combine(tmpDir, "graceful-exit.flag"), "1");
                    if (!ProcessGuard.ShouldExitWatchdog(tmpDir, true, null))
                    {
                        throw new Exception("Watchdog must exit when graceful-exit.flag exists");
                    }
                }
                finally
                {
                    try { Directory.Delete(tmpDir, true); } catch { }
                }

                // 3. ExtensionGuard scopes strictly to FocusGuard extension only (general //extensions & other extensions allowed).
                var fgIds = new List<string>();
                fgIds.Add("abcdefghijklmnopabcdefghijklmnop");

                if (!ExtensionGuard.IsFocusGuardExtensionPage("brave", "Extensions - Brave", "brave://extensions/?id=abcdefghijklmnopabcdefghijklmnop", fgIds))
                {
                    throw new Exception("Must block FocusGuard extension details URL in Brave");
                }
                if (!ExtensionGuard.IsFocusGuardExtensionPage("msedge", "Extensions - FocusGuard - Microsoft Edge", "edge://extensions/", fgIds))
                {
                    throw new Exception("Must block FocusGuard extension details title in Edge");
                }
                if (ExtensionGuard.IsFocusGuardExtensionPage("brave", "Extensions - Brave", "brave://extensions/", fgIds))
                {
                    throw new Exception("Must NEVER block general brave://extensions page");
                }
                if (ExtensionGuard.IsFocusGuardExtensionPage("chrome", "Extensions - Google Chrome", "chrome://extensions/?id=cjpalhdlnbpafiamejdnhcphjbkeiagm", fgIds))
                {
                    throw new Exception("Must NEVER block other extensions' details pages");
                }
                if (ExtensionGuard.IsFocusGuardExtensionPage("notepad", "Extensions - FocusGuard", "brave://extensions/?id=abcdefghijklmnopabcdefghijklmnop", fgIds))
                {
                    throw new Exception("Must ignore non-browser processes");
                }

                // 4. Remove confirmation dialog matcher.
                if (!ExtensionGuard.IsFocusGuardRemoveDialogName("Remove \"FocusGuard\"?") ||
                    !ExtensionGuard.IsFocusGuardRemoveDialogName("Remove 'FocusGuard'?") ||
                    !ExtensionGuard.IsFocusGuardRemoveDialogName("Remove FocusGuard from Microsoft Edge?"))
                {
                    throw new Exception("Must match FocusGuard Remove dialogs");
                }
                if (ExtensionGuard.IsFocusGuardRemoveDialogName("Remove \"uBlock Origin\"?") ||
                    ExtensionGuard.IsFocusGuardRemoveDialogName("FocusGuard — Study & Work Shield"))
                {
                    throw new Exception("Must NOT match unrelated dialogs or FocusGuard main window");
                }

                // 5. Confirm WPF UIAutomation assembly loads cleanly at runtime.
                if (ControlType.Edit == null)
                {
                    throw new Exception("UIAutomation ControlType.Edit unavailable");
                }

                Console.WriteLine("OK");
                return 0;
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine("SELF-TEST FAILED: " + ex.Message);
                return 1;
            }
        }
    }
}
