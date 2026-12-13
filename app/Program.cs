using System;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;

namespace FocusGuardApp
{
    internal static class Program
    {
        [DllImport("user32.dll")]
        private static extern bool SetProcessDPIAware();

        private const string MutexName = "Local\\FocusGuardDesktopAppMutex";
        private const string ShowEventName = "Local\\FocusGuardDesktopShowEvent";

        [STAThread]
        private static void Main(string[] args)
        {
            bool createdNew;
            using (var mutex = new Mutex(true, MutexName, out createdNew))
            {
                EventWaitHandle showEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ShowEventName);
                if (!createdNew)
                {
                    // Signal existing tray instance to bring its window to the front.
                    showEvent.Set();
                    showEvent.Dispose();
                    return;
                }

                try { SetProcessDPIAware(); } catch { }
                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);

                bool startInTray = false;
                for (int i = 0; i < args.Length; i++)
                {
                    if (string.Equals(args[i], "--tray", StringComparison.OrdinalIgnoreCase))
                    {
                        startInTray = true;
                    }
                }

                using (var form = new MainForm(startInTray, showEvent))
                {
                    Application.Run(form);
                }
                showEvent.Dispose();
            }
        }
    }
}
