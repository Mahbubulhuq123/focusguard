using System;
using System.Diagnostics;
using System.IO;
using System.ServiceProcess;
using System.Threading;

namespace FocusGuard
{
    public sealed class FocusGuardService : ServiceBase
    {
        private volatile bool _stopping;
        private Thread _supervisorThread;
        private Process _child;
        private readonly object _procLock = new object();
        private readonly string _dataDir;
        private readonly string _logPath;

        public FocusGuardService()
        {
            ServiceName = "FocusGuardService";
            CanStop = true;
            CanShutdown = true;
            AutoLog = false;

            string baseDir = AppDomain.CurrentDomain.BaseDirectory.TrimEnd(Path.DirectorySeparatorChar);
            DirectoryInfo parent = Directory.GetParent(baseDir);
            _dataDir = parent != null ? parent.FullName : @"C:\ProgramData\FocusGuard";
            _logPath = Path.Combine(_dataDir, "service.log");
        }

        protected override void OnStart(string[] args)
        {
            _stopping = false;
            Log("Service starting (dataDir=" + _dataDir + ")");
            _supervisorThread = new Thread(SuperviseLoop) { IsBackground = true };
            _supervisorThread.Start();
        }

        protected override void OnStop()
        {
            _stopping = true;
            Log("Service stopping");
            KillChild();
        }

        protected override void OnShutdown()
        {
            OnStop();
        }

        private string ResolveNodeExe()
        {
            string pathHint = Path.Combine(_dataDir, "service", "node-path.txt");
            try
            {
                if (File.Exists(pathHint))
                {
                    string candidate = File.ReadAllText(pathHint).Trim();
                    if (!string.IsNullOrEmpty(candidate) && File.Exists(candidate)) return candidate;
                }
            }
            catch { }
            return @"C:\Program Files\nodejs\node.exe";
        }

        private void SuperviseLoop()
        {
            string scriptPath = Path.Combine(_dataDir, "daemon", "server.js");

            while (!_stopping)
            {
                try
                {
                    string nodeExe = ResolveNodeExe();
                    if (!File.Exists(nodeExe) || !File.Exists(scriptPath))
                    {
                        Log("Missing node.exe (" + nodeExe + ") or daemon/server.js; retrying in 5s");
                        Thread.Sleep(5000);
                        continue;
                    }

                    var psi = new ProcessStartInfo
                    {
                        FileName = nodeExe,
                        Arguments = "\"" + scriptPath + "\"",
                        WorkingDirectory = _dataDir,
                        UseShellExecute = false,
                        CreateNoWindow = true,
                        RedirectStandardError = true,
                        RedirectStandardOutput = false
                    };
                    psi.EnvironmentVariables["FOCUSGUARD_DATA_DIR"] = _dataDir;

                    Process proc = Process.Start(psi);
                    lock (_procLock) { _child = proc; }
                    Log("Started daemon PID=" + proc.Id);

                    string errOut = proc.StandardError.ReadToEnd();
                    proc.WaitForExit();

                    lock (_procLock) { _child = null; }
                    if (!_stopping)
                    {
                        if (!string.IsNullOrWhiteSpace(errOut))
                        {
                            string snippet = errOut.Length > 300 ? errOut.Substring(0, 300) : errOut;
                            Log("Daemon exited (" + proc.ExitCode + "): " + snippet.Replace("\r", " ").Replace("\n", " "));
                        }
                        else
                        {
                            Log("Daemon exited unexpectedly (" + proc.ExitCode + "); restarting in 800ms");
                        }
                        Thread.Sleep(800);
                    }
                }
                catch (Exception ex)
                {
                    Log("Supervisor error: " + ex.Message);
                    Thread.Sleep(3000);
                }
            }
        }

        private void KillChild()
        {
            lock (_procLock)
            {
                try
                {
                    if (_child != null && !_child.HasExited)
                    {
                        _child.Kill();
                        _child.WaitForExit(3000);
                    }
                }
                catch { }
                finally { _child = null; }
            }
        }

        private void Log(string msg)
        {
            try
            {
                if (File.Exists(_logPath) && new FileInfo(_logPath).Length > 512 * 1024)
                {
                    File.Copy(_logPath, _logPath + ".old", true);
                    File.Delete(_logPath);
                }
                File.AppendAllText(_logPath, DateTime.UtcNow.ToString("o") + " " + msg + Environment.NewLine);
            }
            catch { }
        }

        public static void Main()
        {
            Run(new FocusGuardService());
        }
    }
}
