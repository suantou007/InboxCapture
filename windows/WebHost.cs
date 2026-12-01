using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Reflection;
using System.Security.Cryptography;
using System.Web.Script.Serialization;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace LinganDesktop
{
    internal static class WebSdk
    {
        internal static string Extract(string home)
        {
            string dir = Path.Combine(home, "websdk", "1.0.3537.50");
            Directory.CreateDirectory(dir);
            foreach (string name in new[] { "Microsoft.Web.WebView2.Core.dll", "Microsoft.Web.WebView2.WinForms.dll", "WebView2Loader.dll", "LICENSE.txt", "NOTICE.txt" }) {
                string dest = Path.Combine(dir, name);
                using (Stream input = Assembly.GetExecutingAssembly().GetManifestResourceStream("websdk." + name)) {
                    if (File.Exists(dest)) {
                        using (var installed = File.OpenRead(dest))
                        using (var hash = SHA256.Create()) {
                            string expected = Convert.ToBase64String(hash.ComputeHash(input));
                            if (expected == Convert.ToBase64String(hash.ComputeHash(installed))) continue;
                            input.Position = 0;
                        }
                    }
                    string tmp = Path.Combine(dir, Guid.NewGuid().ToString("N") + ".tmp");
                    try {
                        using (var output = new FileStream(tmp, FileMode.CreateNew, FileAccess.Write)) input.CopyTo(output);
                        if (File.Exists(dest)) File.Replace(tmp, dest, null); else File.Move(tmp, dest);
                    } finally { if (File.Exists(tmp)) File.Delete(tmp); }
                }
            }
            var core = Assembly.LoadFrom(Path.Combine(dir, "Microsoft.Web.WebView2.Core.dll"));
            var forms = Assembly.LoadFrom(Path.Combine(dir, "Microsoft.Web.WebView2.WinForms.dll"));
            // A single-file EXE is in the CLR's default context; the extracted SDK is in the load-from context.
            AppDomain.CurrentDomain.AssemblyResolve += (sender, args) => {
                if (String.Equals(args.Name,core.FullName,StringComparison.OrdinalIgnoreCase)) return core;
                if (String.Equals(args.Name,forms.FullName,StringComparison.OrdinalIgnoreCase)) return forms;
                return null;
            };
            return dir;
        }
    }

    internal sealed class WebHost : Form
    {
        readonly WebView2 view = new WebView2();
        readonly string profile, page;
        readonly Action failed;
        readonly JavaScriptSerializer json = new JavaScriptSerializer();

        internal static void UseLoader(string folder) { CoreWebView2Environment.SetLoaderDllFolderPath(folder); }

        internal WebHost(string profile, string page, Action failed)
        {
            this.profile = profile;
            this.page = page;
            this.failed = failed;
            Text = "灵感同步";
            Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            StartPosition = FormStartPosition.CenterScreen;
            ClientSize = new Size(1050, 720);
            MinimumSize = new Size(460, 380);
            BackColor = Color.FromArgb(248,247,243);
            view.Dock = DockStyle.Fill;
            Controls.Add(view);
            Shown += Initialize;
        }

        async void Initialize(object sender, EventArgs args)
        {
            try {
                var env = await CoreWebView2Environment.CreateAsync(null, profile);
                if (IsDisposed) return;
                await view.EnsureCoreWebView2Async(env);
                if (IsDisposed) return;
                var web = view.CoreWebView2;
                web.Settings.AreDevToolsEnabled = false;
                web.Settings.AreDefaultContextMenusEnabled = false;
                web.Settings.AreHostObjectsAllowed = false;
                web.NavigationStarting += (s,e) => { if (!IsAppPage(e.Uri)) e.Cancel = true; };
                web.NewWindowRequested += (s,e) => e.Handled = true;
                web.WebMessageReceived += Receive;
                web.Navigate(page);
            } catch (Exception) {
                if (!IsDisposed) { Close(); failed(); }
            }
        }

        bool IsAppPage(string value)
        {
            Uri current;
            return Uri.TryCreate(value,UriKind.Absolute,out current) &&
                current.GetLeftPart(UriPartial.Path) == page && current.Query.Length == 0;
        }

        void Receive(object sender, CoreWebView2WebMessageReceivedEventArgs args)
        {
            // A web message must originate in our local top-level document. Only accept an
            // OS-backed drag item; an arbitrary string supplied by page script is not a path.
            if (!IsAppPage(args.Source) || !IsAppPage(view.CoreWebView2.Source)) return;
            Dictionary<string,object> data;
            try { data = json.Deserialize<Dictionary<string,object>>(args.WebMessageAsJson); }
            catch (ArgumentException) { return; }
            catch (InvalidOperationException) { return; }
            object kind, id;
            if (data == null || !data.TryGetValue("type",out kind) || !Object.Equals(kind,"lingan-directory-drop")
                || !data.TryGetValue("requestId",out id) || !(id is string) || ((string)id).Length > 128) return;
            string path = "";
            try {
                var objects = args.AdditionalObjects;
                if (objects != null && objects.Count == 1) {
                    var nativeFile = objects[0] as CoreWebView2File;
                    var fileInfo = objects[0] as FileSystemInfo;
                    string selected = nativeFile != null ? nativeFile.Path : fileInfo != null ? fileInfo.FullName : null;
                    if (!String.IsNullOrEmpty(selected) && Path.IsPathRooted(selected) && Directory.Exists(selected))
                        path = Path.GetFullPath(selected);
                }
            } catch (Exception) { /* Unsupported or disconnected runtime drag object. */ }
            view.CoreWebView2.PostWebMessageAsJson(json.Serialize(new { type="lingan-directory-drop-result",
                requestId=id, path=path, error=path.Length == 0 ? "请拖入一个本机文件夹。" : "" }));
        }
    }
}
