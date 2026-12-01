using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Reflection;
using System.Runtime.CompilerServices;
using System.Security.Cryptography;
using System.Threading;
using System.Windows.Forms;

namespace LinganDesktop
{
    internal sealed class DesktopApp : ApplicationContext
    {
        private readonly Control dispatcher = new Control();
        private readonly NotifyIcon tray;
        private readonly LocalPage server;
        private readonly object engineLock = new object();
        private readonly string home;
        private SyncCore core;
        private DateTime retryAfter;
        private string lastError;
        private bool closing, enabled;
        private readonly string disabledFile;
        private Form window;
        private bool webSdkReady, browserOnly;
        private readonly RegisteredWaitHandle wake;

        [STAThread]
        private static void Main(string[] args)
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            bool owner;
            using (var show = new EventWaitHandle(false, EventResetMode.AutoReset, @"Local\LinganDesktopSync.Show.v1"))
            using (var mutex = new Mutex(true, @"Local\LinganDesktopSync.v1", out owner)) {
                if (!owner) {
                    show.Set();
                    return;
                }
                try { using (var app = new DesktopApp(Array.IndexOf(args, "--no-browser") < 0, show)) Application.Run(app); }
                catch (Exception ex) { MessageBox.Show(ex.Message, "灵感同步", MessageBoxButtons.OK, MessageBoxIcon.Warning); }
                finally { mutex.ReleaseMutex(); }
            }
        }

        private DesktopApp(bool open, WaitHandle show)
        {
            home = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "LinganDesktop");
            disabledFile = Path.Combine(home, "sync-disabled");
            enabled = !File.Exists(disabledFile);
            if (!enabled) StopEngine();
            var handle = dispatcher.Handle;
            server = new LocalPage(this,home);
            server.Start();
            var menu = new ContextMenuStrip();
            menu.Items.Add("打开灵感同步", null, (s,e) => OpenPage());
            menu.Items.Add("开源许可", null, (s,e) => ShowLicenses());
            menu.Items.Add("退出", null, (s,e) => ExitThread());
            tray = new NotifyIcon { Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath),
                Text = "灵感同步", ContextMenuStrip = menu, Visible = true };
            tray.DoubleClick += (s,e) => OpenPage();
            wake = ThreadPool.RegisterWaitForSingleObject(show, (s,t) => {
                if (!closing && !dispatcher.IsDisposed) {
                    try { dispatcher.BeginInvoke((Action)OpenPage); } catch (InvalidOperationException) { }
                }
            }, null, Timeout.Infinite, false);
            if (open) dispatcher.BeginInvoke((Action)OpenPage);
            ThreadPool.QueueUserWorkItem(delegate { try { WithCore(c => {server.Observe(c.Read()); return true;}); } catch { /* Shown in the local page. */ } });
        }

        private void OpenPage()
        {
            if (closing) return;
            if (window != null && !window.IsDisposed) {
                if (window.WindowState == FormWindowState.Minimized) window.WindowState = FormWindowState.Normal;
                window.Show(); window.Activate(); return;
            }
            if (!browserOnly) {
                try {
                    string sdk = webSdkReady ? null : WebSdk.Extract(home);
                    window = CreateWindow(sdk);
                    webSdkReady = true;
                    window.Show(); window.Activate(); return;
                } catch (Exception) { browserOnly = true; }
            }
            OpenBrowser();
        }

        // Load the embedded managed SDK before the CLR resolves any WebView2 types.
        [MethodImpl(MethodImplOptions.NoInlining)]
        private Form CreateWindow(string sdk)
        {
            if (sdk != null) WebHost.UseLoader(sdk);
            return new WebHost(Path.Combine(home, "web-profile"), server.Page, delegate {
                browserOnly = true;
                if (!closing) OpenBrowser();
            });
        }

        private void OpenBrowser() { Process.Start(new ProcessStartInfo(server.Page) { UseShellExecute = true }); }

        private void ShowLicenses()
        {
            MessageBox.Show("内置同步引擎 Syncthing v2.1.7 © The Syncthing Authors\nMozilla Public License 2.0\n\n"
                + "对应源码：https://github.com/syncthing/syncthing/tree/v2.1.7\n"
                + "许可文件：" + Path.Combine(home,"bin","2.1.7","LICENSE.txt")
                + "\n\nWebView2 SDK © Microsoft · " + Path.Combine(home,"websdk","1.0.3537.50","LICENSE.txt"),
                "开源许可", MessageBoxButtons.OK, MessageBoxIcon.Information);
        }

        internal bool Enabled { get { lock(engineLock) return enabled; } }

        internal void SetEnabled(bool value)
        {
            lock(engineLock)
            {
                if(closing) throw new InvalidOperationException("灵感同步正在退出。");
                if(!value)
                {
                    Directory.CreateDirectory(home);
                    // Write the off state before stopping, so a crash here can be reconciled at next launch.
                    using(File.Open(disabledFile,FileMode.OpenOrCreate,FileAccess.Write,FileShare.Read)) { }
                    enabled=false;
                    server.SetConnectionsEnabled(false);
                    StopEngine();
                    return;
                }
                retryAfter=DateTime.MinValue;
                EnsureEngine();
                if(!enabled)
                {
                    try { File.Delete(disabledFile); }
                    catch { StopEngine(); throw; }
                }
                enabled=true;
                server.SetConnectionsEnabled(true);
            }
        }

        void StopEngine()
        {
            if(core!=null)
            {
                core.Dispose();
                core=null;
                return;
            }
            // The previous UI can have crashed between writing "off" and stopping its engine.
            if(!File.Exists(Path.Combine(home,"engine","config.xml"))) return;
            using(var existing=new SyncCore(EngineBinary.PathFor(home),home)) existing.StopExisting();
        }

        void EnsureEngine()
        {
            if(core!=null && core.Running) return;
            if(core!=null) { core.Dispose(); core=null; }
            if(DateTime.UtcNow<retryAfter) throw new InvalidOperationException(lastError);
            SyncCore candidate=null;
            try {
                candidate=new SyncCore(EngineBinary.Ensure(home),home);
                candidate.Start();
                core=candidate;
            } catch(Exception ex) {
                if(candidate!=null) candidate.Dispose();
                lastError=ex.Message;
                retryAfter=DateTime.UtcNow.AddSeconds(4);
                throw;
            }
        }

        internal T WithCore<T>(Func<SyncCore,T> action)
        {
            lock(engineLock)
            {
                if(closing) throw new InvalidOperationException("灵感同步正在退出。");
                if(!enabled) throw new InvalidOperationException("电脑同步已关闭。");
                EnsureEngine();
                return action(core);
            }
        }

        protected override void ExitThreadCore()
        {
            server.Dispose();
            lock (engineLock) {
                closing = true;
                if (core != null) core.Dispose();
            }
            tray.Visible = false;
            tray.Dispose();
            wake.Unregister(null);
            if (window != null) window.Dispose();
            dispatcher.Dispose();
            base.ExitThreadCore();
        }
    }

    internal static class EngineBinary
    {
        private const string EngineHash = "cd9aea20afda2b9bdba5aff2e6ac964ed5c2e741ed4ceb48ad9e1be096ca7891";
        private const string Prefix = "syncthing-windows-amd64-v2.1.7/";

        private static bool Matches(string path)
        {
            if (!File.Exists(path)) return false;
            using (var file = File.OpenRead(path))
            using (var sha = SHA256.Create())
                return BitConverter.ToString(sha.ComputeHash(file)).Replace("-","").Equals(EngineHash, StringComparison.OrdinalIgnoreCase);
        }

        internal static string PathFor(string home) { return Path.Combine(home,"bin","2.1.7","syncthing.exe"); }

        internal static string Ensure(string home)
        {
            string folder = Path.Combine(home, "bin", "2.1.7");
            Directory.CreateDirectory(folder);
            string exe = PathFor(home);
            using (var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream("engine.zip"))
            using (var zip = new ZipArchive(stream, ZipArchiveMode.Read)) {
                foreach (string name in new[]{"LICENSE.txt","AUTHORS.txt","README.txt","syncthing.exe"}) {
                    string dest = Path.Combine(folder, name);
                    if (name == "syncthing.exe" ? Matches(dest) : File.Exists(dest)) continue;
                    string tmp = Path.Combine(folder, Guid.NewGuid().ToString("N")+".tmp");
                    try {
                        using (var src = zip.GetEntry(Prefix+name).Open())
                        using (var target = new FileStream(tmp, FileMode.CreateNew, FileAccess.Write)) src.CopyTo(target);
                        if (name == "syncthing.exe" && !Matches(tmp)) throw new InvalidDataException("内置同步程序未通过校验。");
                        if (File.Exists(dest)) File.Replace(tmp, dest, null); else File.Move(tmp, dest);
                    } finally { if (File.Exists(tmp)) File.Delete(tmp); }
                }
            }
            return exe;
        }
    }
}
