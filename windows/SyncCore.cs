using System;
using System.Collections;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;
using System.Xml;
using JsonObject = System.Collections.Generic.Dictionary<string, object>;

namespace LinganDesktop
{
    internal sealed class SyncPeer
    {
        public string Id { get; set; }
        public string Name { get; set; }
        public bool Connected { get; set; }
        public bool Paused { get; set; }
    }

    internal sealed class SyncFolder
    {
        public string Problem { get; set; }
        public string Id { get; set; }
        public string Label { get; set; }
        public string Path { get; set; }
        public string Mode { get; set; }
        public string State { get; set; }
        public bool Paused { get; set; }
        public List<string> DeviceIds { get; set; }
    }

    internal sealed class SyncState
    {
        public string LocalId { get; set; }
        public string FolderPath { get; set; }
        public string FolderId { get; set; }
        public string PeerId { get; set; }
        public string FolderState { get; set; }
        public string Mode { get; set; }
        public bool Connected { get; set; }
        public bool Paused { get; set; }
        public List<SyncPeer> Devices { get; set; }
        public List<SyncPeer> Pending { get; set; }
        public List<SyncFolder> Folders { get; set; }
        public List<string> PairAddresses { get; set; }
    }

    internal sealed class SyncCore : IDisposable
    {
        readonly string executable, home, engineHome;
        readonly JavaScriptSerializer json = new JavaScriptSerializer { MaxJsonLength = 8 * 1024 * 1024 };
        readonly object gate = new object();
        string apiKey, selectedFolder = "", selectedPeer = "", identity;
        Uri endpoint;
        Process child;
        FileStream lease;
        bool disposed;

        internal SyncCore(string executable, string home)
        {
            this.executable = Path.GetFullPath(executable);
            this.home = Path.GetFullPath(home);
            this.engineHome = Path.Combine(this.home, "engine");
        }

        internal bool Running { get { lock (gate) return child != null && !child.HasExited; } }

        void ClaimProfile()
        {
            if (lease!=null) return;
            Directory.CreateDirectory(home);
            CheckPrivatePath(home);
            lease=new FileStream(Path.Combine(home,"engine-owner.lock"),FileMode.OpenOrCreate,FileAccess.ReadWrite,FileShare.None);
        }

        static void CheckPrivatePath(string path)
        {
            if ((File.Exists(path)||Directory.Exists(path)) && (File.GetAttributes(path)&FileAttributes.ReparsePoint)!=0)
                throw new IOException("灵感引擎目录包含重定向，无法确认独立数据的位置。");
        }

        string OwnedConfig()
        {
            CheckPrivatePath(engineHome);
            foreach (string name in new[]{"config.xml","cert.pem","key.pem","index-v2"})
                CheckPrivatePath(Path.Combine(engineHome,name));
            return Path.Combine(engineHome,"config.xml");
        }

        internal void StopExisting()
        {
            lock (gate)
            {
                ClaimProfile();
                string file=OwnedConfig();
                if (!File.Exists(file) || !File.Exists(executable)) return;
                child=OwnedEngine.Find(executable,engineHome);
                if(child==null) return;
                try { ReadEndpoint(LoadXml(file)); }
                finally { StopOwned(); }
            }
        }

        internal void Start()
        {
            lock (gate)
            {
                if (disposed) throw new ObjectDisposedException("SyncCore");
                if (identity != null) return;
                ClaimProfile();
                string file=OwnedConfig();
                if (!File.Exists(executable)) throw new FileNotFoundException("安装包缺少内置同步引擎。");
                if (!File.Exists(file)) Generate();
                var config=LoadXml(file);
                ReadEndpoint(config);
                child=OwnedEngine.Find(executable,engineHome);
                if (child==null)
                {
                    PreparePorts(config,file);
                    child=Launch("serve","--no-browser --no-restart --no-upgrade",false);
                }
                try
                {
                    Stopwatch elapsed=Stopwatch.StartNew();
                    while(elapsed.Elapsed.TotalSeconds<20)
                    {
                        if(child.HasExited) throw new IOException("内置引擎启动失败，请检查端口和灵感目录权限。");
                        if(OwnedEngine.ListenerPid(endpoint.Port)==child.Id)
                        {
                            try
                            {
                                var paths=Get("system/paths");
                                if(!OwnedEngine.SamePath(Text(paths,"baseDir-config"),engineHome) ||
                                    !OwnedEngine.SamePath(Text(paths,"baseDir-data"),engineHome) ||
                                    !OwnedEngine.SamePath(Text(paths,"config"),file) ||
                                    !OwnedEngine.SamePath(Text(paths,"certFile"),Path.Combine(engineHome,"cert.pem")) ||
                                    !OwnedEngine.SamePath(Text(paths,"keyFile"),Path.Combine(engineHome,"key.pem")))
                                    throw new IOException("同步服务使用了其他数据目录。");
                                identity=ReadIdentity();
                                break;
                            }
                            catch(WebException) { }
                        }
                        Thread.Sleep(130);
                    }
                    if(identity==null) throw new IOException("内置同步引擎启动超时。");
                }
                catch { StopOwned(); throw; }
                RestoreSavedPhoneRoutes();
                string selection = Path.Combine(home, "selection.json");
                if (File.Exists(selection))
                {
                    var saved = json.Deserialize<JsonObject>(File.ReadAllText(selection));
                    if (Text(saved, "local") == identity)
                    {
                        selectedFolder = Text(saved, "folder");
                        selectedPeer = Text(saved, "peer");
                    }
                }
            }
        }

        string ReadIdentity()
        {
            string id = Text(Get("system/status"), "myID");
            if (!Regex.IsMatch(id, "^[A-Z2-7]{7}(-[A-Z2-7]{7}){7}$")) throw new IOException("引擎未返回有效的设备 ID。");
            return id;
        }

        static XmlDocument LoadXml(string file)
        {
            // Formatting an explicit empty XML string with indentation can turn it into a real
            // whitespace-only value in Go (notably a local member's encryptionPassword).
            var doc = new XmlDocument { XmlResolver = null, PreserveWhitespace = true };
            using (var reader = XmlReader.Create(file, new XmlReaderSettings { DtdProcessing = DtdProcessing.Prohibit, XmlResolver = null }))
                doc.Load(reader);
            return doc;
        }

        void ReadEndpoint(XmlDocument doc)
        {
            XmlElement gui = doc.SelectSingleNode("/configuration/gui") as XmlElement;
            if (gui == null || gui.GetAttribute("enabled") == "false" || gui.GetAttribute("tls") == "true")
                throw new IOException("灵感目前支持已启用的本机回环 HTTP 管理接口。");
            string address = gui["address"] == null ? "" : gui["address"].InnerText.Trim();
            Uri uri;
            if (!Uri.TryCreate("http://" + address, UriKind.Absolute, out uri) || uri.UserInfo.Length != 0
                || uri.AbsolutePath != "/" || uri.Query.Length != 0 || uri.Fragment.Length != 0 || uri.Port < 1
                || uri.Host != "127.0.0.1") throw new IOException("灵感只接受自己的 IPv4 回环 HTTP 管理地址。");
            endpoint = uri;
            apiKey = gui["apikey"] == null ? "" : gui["apikey"].InnerText.Trim();
            if (String.IsNullOrEmpty(apiKey)) throw new IOException("同步引擎缺少本地 API 密钥。");
        }

        Process Launch(string action, string flags, bool password)
        {
            var start = new ProcessStartInfo(executable, action + " --home=\"" + engineHome + "\" " + flags)
            {
                WorkingDirectory = engineHome, UseShellExecute = false,
                CreateNoWindow = true, RedirectStandardInput = password
            };
            CleanEnvironment(start);
            start.EnvironmentVariables["STNOUPGRADE"] = "1";
            start.EnvironmentVariables["STMONITORED"] = "yes";
            return Process.Start(start);
        }

        static void CleanEnvironment(ProcessStartInfo p)
        {
            foreach(string key in new[]{"STCONFDIR","STDATADIR","STHOMEDIR","STGUIADDRESS","STGUIAPIKEY"})
                p.EnvironmentVariables.Remove(key);
        }

        static bool PortFree(IPAddress host,int port)
        {
            var socket=new TcpListener(host,port);
            socket.ExclusiveAddressUse=true;
            try { socket.Start(); return true; }
            catch(SocketException) { return false; }
            finally { socket.Stop(); }
        }

        void PreparePorts(XmlDocument config,string file)
        {
            int guiPort=endpoint.Port;
            bool changed=!PortFree(IPAddress.Loopback,guiPort);
            if(changed)
            {
                guiPort=AvailablePort(IPAddress.Loopback);
                config.SelectSingleNode("/configuration/gui/address").InnerText="127.0.0.1:"+guiPort;
            }
            foreach(XmlNode node in config.SelectNodes("/configuration/options/listenAddress"))
            {
                Uri u;
                if(!Uri.TryCreate(node.InnerText,UriKind.Absolute,out u) || u.Scheme!="tcp" || u.Host!="0.0.0.0" || u.Port<1) continue;
                if(u.Port!=guiPort && PortFree(IPAddress.Any,u.Port)) continue;
                int data; do { data=AvailablePort(IPAddress.Any); } while(data==guiPort);
                node.InnerText="tcp://0.0.0.0:"+data;
                changed=true;
            }
            if(!changed) return;
            string temp=file+"."+Guid.NewGuid().ToString("N")+".tmp";
            try { config.Save(temp); File.Replace(temp,file,null); }
            finally { if(File.Exists(temp)) File.Delete(temp); }
            ReadEndpoint(config);
        }

        static int AvailablePort(IPAddress host)
        {
            var listener = new TcpListener(host, 0);
            listener.Start();
            try { return ((IPEndPoint)listener.LocalEndpoint).Port; }
            finally { listener.Stop(); }
        }

        void Generate()
        {
            // A partially initialized profile must never be served with a stock example share.
            string staging = Path.Combine(home, "setup-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(staging);
            var gen = new ProcessStartInfo(executable, "generate --home=\"" + staging + "\" --gui-user=lingan --gui-password=-")
            { UseShellExecute = false, CreateNoWindow = true, RedirectStandardInput = true };
            CleanEnvironment(gen);
            byte[] secret = new byte[32];
            using (var random = RandomNumberGenerator.Create()) random.GetBytes(secret);
            using (var p = Process.Start(gen))
            {
                p.StandardInput.WriteLine(Convert.ToBase64String(secret));
                p.StandardInput.Close();
                if (!p.WaitForExit(20000)) { p.Kill(); throw new IOException("创建设备身份超时。"); }
                if (p.ExitCode != 0) throw new IOException("无法创建灵感设备身份。");
            }
            string file = Path.Combine(staging, "config.xml");
            var doc = LoadXml(file);
            foreach (XmlNode n in doc.SelectNodes("/configuration/folder")) n.ParentNode.RemoveChild(n);
            var gui = (XmlElement)doc.SelectSingleNode("/configuration/gui");
            gui.SetAttribute("enabled", "true");
            gui.SetAttribute("tls", "false");
            int dataPort = AvailablePort(IPAddress.Any), guiPort;
            do { guiPort = AvailablePort(IPAddress.Loopback); } while (guiPort == dataPort);
            gui["address"].InnerText = "127.0.0.1:" + guiPort.ToString(CultureInfo.InvariantCulture);
            var options = (XmlElement)doc.SelectSingleNode("/configuration/options");
            foreach (XmlNode n in options.SelectNodes("listenAddress")) options.RemoveChild(n);
            options.AppendChild(doc.CreateElement("listenAddress")).InnerText = "tcp://0.0.0.0:" + dataPort;
            foreach (string option in new [] { "startBrowser", "localAnnounceEnabled", "globalAnnounceEnabled",
                "relaysEnabled", "natEnabled", "crashReportingEnabled" })
            {
                XmlNode node = options[option] ?? options.AppendChild(doc.CreateElement(option));
                node.InnerText = "false";
            }
            options["urAccepted"].InnerText = "-1";
            doc.Save(file);
            // A single rename publishes the identity and config together without replacing an older profile.
            Directory.Move(staging, engineHome);
        }

        object Request(string method, string route, object body)
        {
            if (child==null || child.HasExited || endpoint==null || OwnedEngine.ListenerPid(endpoint.Port)!=child.Id)
                throw new IOException("灵感的内置引擎当前没有在本机管理端口上运行。");
            var req = (HttpWebRequest)WebRequest.Create(new Uri(endpoint, "rest/" + route));
            req.Method = method;
            req.AllowAutoRedirect = false;
            req.Proxy = null;
            req.KeepAlive = false;
            req.Timeout = 3500;
            req.ReadWriteTimeout = 3500;
            req.Headers["X-API-Key"] = apiKey;
            if (body != null)
            {
                byte[] bytes = Encoding.UTF8.GetBytes(json.Serialize(body));
                req.ContentType = "application/json";
                req.ContentLength = bytes.Length;
                using (var stream = req.GetRequestStream()) stream.Write(bytes, 0, bytes.Length);
            }
            else if (method != "GET") req.ContentLength = 0;
            using (var resp = (HttpWebResponse)req.GetResponse())
            {
                if ((int)resp.StatusCode < 200 || (int)resp.StatusCode >= 300) throw new IOException("同步管理接口未接受操作。");
                using (var reader = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                {
                    string content = reader.ReadToEnd();
                    return String.IsNullOrWhiteSpace(content) ? null : json.DeserializeObject(content);
                }
            }
        }

        JsonObject Get(string route) { return (JsonObject)Request("GET", route, null); }
        List<JsonObject> GetList(string route) { return Objects(Request("GET", route, null)); }
        static List<JsonObject> Objects(object value)
        {
            var list = value as IList;
            return list == null ? new List<JsonObject>() : list.OfType<JsonObject>().ToList();
        }
        static object Value(JsonObject obj, string key)
        {
            object value;
            return obj != null && obj.TryGetValue(key, out value) ? value : null;
        }
        static string Text(JsonObject obj, string key) { return Convert.ToString(Value(obj, key), CultureInfo.InvariantCulture) ?? ""; }
        static bool Flag(JsonObject obj, string key) { return Object.Equals(Value(obj, key), true); }
        static string Encode(string value) { return Uri.EscapeDataString(value); }

        private static readonly object adaptersLock = new object();
        private static HashSet<Guid> hardware = new HashSet<Guid>();
        private static DateTime refreshHardware;

        // Ethernet-like VPN, hypervisor and container adapters can have private addresses too.
        // Cache only adapter identity; up status and unicast addresses are read on every refresh.
        private static HashSet<Guid> HardwareInterfaces()
        {
            lock (adaptersLock)
            {
                if (DateTime.UtcNow < refreshHardware) return hardware;
                var current = new HashSet<Guid>();
                try
                {
                    using (var query = new System.Management.ManagementObjectSearcher(
                        @"root\StandardCimv2", "SELECT InterfaceGuid FROM MSFT_NetAdapter WHERE HardwareInterface=TRUE"))
                    using (var adapters = query.Get())
                    {
                        foreach (System.Management.ManagementObject adapter in adapters)
                        {
                            Guid id;
                            if (Guid.TryParse(Convert.ToString(adapter["InterfaceGuid"]), out id)) current.Add(id);
                        }
                    }
                    hardware = current;
                    refreshHardware = DateTime.UtcNow.AddSeconds(30);
                }
                catch (System.Management.ManagementException) { refreshHardware = DateTime.UtcNow.AddSeconds(5); }
                catch (UnauthorizedAccessException) { refreshHardware = DateTime.UtcNow.AddSeconds(5); }
                catch (System.Runtime.InteropServices.COMException) { refreshHardware = DateTime.UtcNow.AddSeconds(5); }
                return hardware;
            }
        }

        static bool PrivatePairAddress(IPAddress ip)
        {
            byte[] b = ip.GetAddressBytes();
            if (ip.AddressFamily == AddressFamily.InterNetworkV6) return (b[0] & 0xfe) == 0xfc;
            return ip.AddressFamily == AddressFamily.InterNetwork && (b[0] == 10 || (b[0] == 192 && b[1] == 168)
                || (b[0] == 172 && b[1] >= 16 && b[1] <= 31) || (b[0] == 169 && b[1] == 254));
        }

        List<string> LanAddresses(JsonObject status)
        {
            var physical = HardwareInterfaces();
            var local = new HashSet<IPAddress>();
            foreach (var adapter in NetworkInterface.GetAllNetworkInterfaces())
            {
                Guid id;
                if (adapter.OperationalStatus != OperationalStatus.Up || !Guid.TryParse(adapter.Id,out id) || !physical.Contains(id)) continue;
                foreach (var iface in adapter.GetIPProperties().UnicastAddresses)
                    if (PrivatePairAddress(iface.Address)) local.Add(new IPAddress(iface.Address.GetAddressBytes()));
            }
            return MatchListeners(status, local, OwnedEngine.TcpListeners(child.Id));
        }

        static List<string> MatchListeners(JsonObject status, IEnumerable<IPAddress> local, List<IPEndPoint> sockets)
        {
            var result = new SortedSet<string>(StringComparer.Ordinal); // IPv4 text sorts before bracketed IPv6.
            var listeners = Value(status, "connectionServiceStatus") as JsonObject;
            if (listeners == null) return result.ToList();
            foreach (var item in listeners)
            {
                var entry = item.Value as JsonObject;
                Uri configured;
                IPAddress bound;
                if (entry == null || Text(entry,"error").Length != 0 ||
                    !Uri.TryCreate(item.Key,UriKind.Absolute,out configured) ||
                    (configured.Scheme != "tcp" && configured.Scheme != "tcp4" && configured.Scheme != "tcp6") ||
                    !IPAddress.TryParse(configured.Host.Trim('[',']'),out bound)) continue;
                bool any = bound.Equals(IPAddress.Any) || bound.Equals(IPAddress.IPv6Any);
                var hints = Value(entry,"lanAddresses") as IList;
                if (hints == null) continue;
                foreach (string address in hints.OfType<string>())
                {
                    Uri hint;
                    IPAddress advertised;
                    if (!Uri.TryCreate(address,UriKind.Absolute,out hint) || hint.Scheme!=configured.Scheme || hint.Port<1 ||
                        !IPAddress.TryParse(hint.Host.Trim('[',']'),out advertised)) continue;
                    bool unspecified = advertised.Equals(IPAddress.Any) || advertised.Equals(IPAddress.IPv6Any);
                    foreach (var ip in local)
                    {
                        bool v6 = ip.AddressFamily==AddressFamily.InterNetworkV6;
                        if (v6 && configured.Scheme=="tcp4" || !v6 && configured.Scheme=="tcp6") continue;
                        if (!any && !bound.Equals(ip) || !unspecified && !advertised.Equals(ip)) continue;
                        // Go's generic tcp wildcard uses a dual-stack socket when IPv4-mapped connections are supported.
                        bool listening=sockets.Any(s=>s.Port==hint.Port && (s.Address.Equals(ip) ||
                            (v6 ? s.Address.Equals(IPAddress.IPv6Any) : s.Address.Equals(IPAddress.Any)
                                || (any && configured.Scheme=="tcp" && s.Address.Equals(IPAddress.IPv6Any)
                                    && Socket.OSSupportsIPv4 && Socket.OSSupportsIPv6))));
                        if (listening) result.Add((v6 ? "["+ip+"]" : ip.ToString())+":"+hint.Port);
                    }
                }
            }
            return result.ToList();
        }

        internal SyncState Read()
        {
            lock (gate)
            {
                Ready();
                var connections = Value(Get("system/connections"), "connections") as JsonObject;
                var state = new SyncState
                {
                    LocalId = identity, FolderId = "", FolderPath = "", PeerId = "",
                    FolderState = "", Mode = "sendreceive", PairAddresses = LanAddresses(Get("system/status")),
                    Devices = new List<SyncPeer>(), Pending = new List<SyncPeer>(), Folders = new List<SyncFolder>()
                };
                foreach (var device in GetList("config/devices"))
                {
                    string id = Text(device, "deviceID");
                    if (id == identity) continue;
                    bool paused = Flag(device, "paused");
                    state.Devices.Add(new SyncPeer { Id = id, Name = Text(device, "name"), Paused = paused,
                        Connected = !paused && Flag(Value(connections, id) as JsonObject, "connected") });
                }
                foreach (var pending in Get("cluster/pending/devices"))
                    state.Pending.Add(new SyncPeer { Id = pending.Key, Name = Text(pending.Value as JsonObject, "name") });
                foreach (var f in GetList("config/folders"))
                {
                    var folder = DescribeFolder(f);
                    state.Folders.Add(folder);
                    if (folder.Id != selectedFolder) continue;
                    state.FolderId = folder.Id; state.FolderPath = folder.Path; state.FolderState = folder.State;
                    state.Mode = folder.Mode; state.Paused = folder.Paused;
                    if (folder.DeviceIds.Contains(selectedPeer)) state.PeerId = selectedPeer;
                }
                state.Connected = state.Devices.Any(d => d.Id == state.PeerId && d.Connected);
                return state;
            }
        }

        static string FullDirectory(string path)
        {
            if (path == "~") path = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
            else if (path != null && (path.StartsWith("~/") || path.StartsWith("~\\")))
                path = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), path.Substring(2));
            if (String.IsNullOrWhiteSpace(path) || !Path.IsPathRooted(path)) throw new IOException("请选择本机的完整目录。");
            return Path.GetFullPath(path).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
        }

        SyncFolder DescribeFolder(JsonObject f)
        {
            var folder = new SyncFolder
            {
                Id = Text(f, "id"), Path = Text(f, "path"), Label = Text(f, "label"), Mode = Text(f, "type"),
                Paused = Flag(f, "paused"), DeviceIds = Members(f).Select(d => Text(d, "deviceID")).ToList()
            };
            try
            {
                var db = Get("db/status?folder=" + Encode(folder.Id));
                folder.State = folder.Paused ? "paused" : Text(db, "state");
                folder.Problem = Text(db,"error");
                if (!folder.Paused && Convert.ToInt64(Value(db, "pullErrors")) > 0) folder.State = "error";
            }
            catch (WebException) { folder.State = folder.Paused ? "paused" : "unknown"; }
            return folder;
        }
        static bool Same(string a, string b) { return String.Equals(a, b, StringComparison.OrdinalIgnoreCase); }
        static bool Overlaps(string a, string b)
        {
            return Same(a, b) || a.StartsWith(b + "\\", StringComparison.OrdinalIgnoreCase) || b.StartsWith(a + "\\", StringComparison.OrdinalIgnoreCase);
        }

        internal void Configure(string path, string fullDeviceId, string mode)
        {
            SaveLink(null, null, path, fullDeviceId, mode);
        }

        string ValidateDirectory(string path)
        {
            string dir = FullDirectory(path);
            if (!Regex.IsMatch(dir, @"^[A-Za-z]:\\") || !Directory.Exists(dir))
                throw new IOException("请选择现有的本机文件夹。");
            if (Overlaps(dir, home) || Overlaps(dir, Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Syncthing"))
                || executable.StartsWith(dir + "\\", StringComparison.OrdinalIgnoreCase))
                throw new IOException("请将收纳文件夹与程序及同步配置分开。");
            for (DirectoryInfo node = new DirectoryInfo(dir); node != null; node = node.Parent)
                if ((node.Attributes & FileAttributes.ReparsePoint) != 0) throw new IOException("请选择真实目录，避免链接目录造成重复共享。");
            return dir;
        }

        string VerifiedPeer(string fullDeviceId)
        {
            string raw = (fullDeviceId ?? "").Trim();
            if (!Regex.IsMatch(raw, "^[a-zA-Z0-9-]{52,100}$")) throw new IOException("请粘贴完整的手机设备 ID。");
            string peer = Text(Get("svc/deviceid?id=" + Encode(raw)), "id");
            if (peer.Length == 0 || peer == identity) throw new IOException("请检查手机 ID，并确认与电脑 ID 不同。");
            return peer;
        }

        // Older app profiles could have a confirmed device ID but only a static LAN route.
        static bool EnablePhoneRoutes(JsonObject device)
        {
            var addresses = (Value(device,"addresses") as IList ?? new object[0]).Cast<string>().ToList();
            bool changed = false;
            if (!addresses.Contains("dynamic"))
            {
                addresses.Add("dynamic");
                device["addresses"] = addresses;
                changed = true;
            }
            var networks = Value(device,"allowedNetworks") as IList;
            if (networks != null && networks.Count > 0)
            {
                device["allowedNetworks"] = new string[0];
                changed = true;
            }
            return changed;
        }

        bool RepairLocalFolderMember(JsonObject folder)
        {
            string type = Text(folder,"type");
            if (type!="sendreceive" && type!="sendonly" && type!="receiveonly") return false;
            var self = Members(folder).FirstOrDefault(member=>Text(member,"deviceID")==identity);
            string password = Text(self,"encryptionPassword");
            if (password.Length==0 || !String.IsNullOrWhiteSpace(password)) return false;
            // Old desktop XML formatting left indentation in an otherwise empty local
            // password. Syncthing would omit this computer from the peer's cluster config.
            self["encryptionPassword"] = "";
            return true;
        }

        void RestoreSavedPhoneRoutes()
        {
            var config = Get("config");
            var phones = Objects(Value(config,"devices")).Where(d=>Text(d,"deviceID")!=identity && !Flag(d,"paused")).ToList();
            string snapshot = json.Serialize(config);
            var defaults = (JsonObject)Value(config,"defaults");
            bool changed = RepairLocalFolderMember((JsonObject)Value(defaults,"folder"));
            foreach (var folder in Objects(Value(config,"folders"))) changed |= RepairLocalFolderMember(folder);
            if (phones.Count>0) changed |= EnableRemoteOptions((JsonObject)Value(config,"options"));
            foreach (var phone in phones) changed |= EnablePhoneRoutes(phone);
            if (!changed) return;
            if (snapshot!=json.Serialize(Get("config"))) throw new IOException("同步配置刚刚发生变化，请重试。");
            Request("PUT","config",config);
        }

        // Existing device IDs are never replaced and a folder still requires its own explicit share.
        JsonObject PreparePhone(List<JsonObject> devices, string id)
        {
            var existing = devices.FirstOrDefault(d => Text(d, "deviceID") == id);
            if (existing != null)
            {
                bool changed = EnablePhoneRoutes(existing);
                if (!Flag(existing, "paused") && !changed) return null;
                existing["paused"] = false;
                return existing;
            }
            var device = Get("config/defaults/device");
            device["deviceID"] = id; device["name"] = "灵感手机"; device["addresses"] = new [] { "dynamic" };
            device["paused"] = false; device["autoAcceptFolders"] = false; device["introducer"] = false;
            devices.Add(device);
            return device;
        }

        internal string PairPhone(string fullDeviceId)
        {
            lock (gate)
            {
                Ready();
                string peer = VerifiedPeer(fullDeviceId);
                var config = Get("config");
                string snapshot = json.Serialize(config);
                var devices = Objects(Value(config, "devices"));
                bool existing = devices.Any(d => Text(d, "deviceID") == peer);
                var device = PreparePhone(devices, peer);
                bool newOptions = EnableRemoteOptions((JsonObject)Value(config, "options"));
                if (device == null && !newOptions) return peer;
                if (json.Serialize(Get("config")) != snapshot) throw new IOException("同步配置刚刚发生变化，请刷新后重试。");
                if (newOptions && device != null)
                {
                    config["devices"] = devices;
                    Request("PUT", "config", config);
                }
                else if (newOptions)
                    Request("PATCH", "config/options", RemoteOptionPatch((JsonObject)Value(config, "options")));
                else if (existing)
                    Request("PATCH", "config/devices/" + Encode(peer), new { paused=false,
                        addresses=Value(device,"addresses"), allowedNetworks=Value(device,"allowedNetworks") });
                else
                    Request("POST", "config/devices", device);
                return peer;
            }
        }

        internal SyncFolder UnsharePhone(string folderId, string fullDeviceId)
        {
            lock (gate)
            {
                Ready();
                string peer = VerifiedPeer(fullDeviceId);
                ValidateFolderId(folderId);
                string route = "config/folders/" + Encode(folderId);
                JsonObject folder;
                try { folder = Get(route); }
                catch (WebException e)
                {
                    var response = e.Response as HttpWebResponse;
                    if (response == null || response.StatusCode != HttpStatusCode.NotFound) throw;
                    response.Dispose();
                    throw new IOException("此同步目录已不存在，请刷新。");
                }
                var remaining = Members(folder);
                if (remaining.RemoveAll(d => Text(d, "deviceID") == peer) != 0)
                {
                    if (json.Serialize(Members(Get(route))) != json.Serialize(Members(folder)))
                        throw new IOException("此文件夹的关联设备发生变化，请刷新后重试。");
                    Request("PATCH", route, new { devices = remaining });
                }
                if (selectedFolder == folderId && selectedPeer == peer) Remember(folderId, "");
                var result = DescribeFolder(Get(route));
                result.DeviceIds.RemoveAll(id => id == identity);
                return result;
            }
        }

        static void ValidateFolderId(string folderId)
        {
            if (String.IsNullOrEmpty(folderId) || !Regex.IsMatch(folderId, @"\A[A-Za-z0-9_.-]+\z")
                || folderId == "." || folderId == "..") throw new IOException("同步目录 ID 无效，请刷新。");
        }

        static bool HasMarker(string path)
        {
            try { File.GetAttributes(Path.Combine(path,".stfolder")); return true; }
            catch(FileNotFoundException) {return false;}
            catch(DirectoryNotFoundException) {return false;}
        }

        internal bool RemoveLink(string folderId, string fullDeviceId)
        {
            lock (gate)
            {
                Ready();
                ValidateFolderId(folderId);
                string peer=String.IsNullOrEmpty(fullDeviceId) ? "" : VerifiedPeer(fullDeviceId);
                var folder=GetList("config/folders").FirstOrDefault(f=>Text(f,"id")==folderId);
                if(folder==null)
                {
                    if(selectedFolder==folderId) Remember("","");
                    return true;
                }
                var members=Members(folder);
                if(peer.Length==0 && members.Any(d=>Text(d,"deviceID")!=identity))
                    throw new IOException("此目录已经关联手机，请刷新后选择要移除的链接。");
                if(peer.Length>0 && members.RemoveAll(d=>Text(d,"deviceID")==peer)==0)
                {
                    if(selectedFolder==folderId && selectedPeer==peer) Remember(folderId,"");
                    return false;
                }
                string route="config/folders/"+Encode(folderId);
                if(json.Serialize(folder)!=json.Serialize(Get(route)))
                    throw new IOException("此文件夹的配置已变更，请刷新后重试。");
                if(members.Any(d=>Text(d,"deviceID")!=identity))
                {
                    Request("PATCH",route,new {devices=members});
                    if(selectedFolder==folderId && selectedPeer==peer) Remember(folderId,"");
                    return false;
                }
                string path=FullDirectory(Text(folder,"path"));
                if(Directory.Exists(path)) ValidateDirectory(path);
                if(HasMarker(path) && !LegacySelection.MarkerMatches(path,folderId))
                    throw new IOException("目录中的同步标记与当前共享不一致，请检查目录位置后重试。");
                // Write ahead of DELETE so even a lost success response can be recovered after restart.
                RemovedFolders.Remember(home,path,identity,folderId);
                Request("DELETE",route,null);
                if(selectedFolder==folderId) Remember("","");
                return true;
            }
        }

        static List<JsonObject> Members(JsonObject folder)
        {
            return Objects(Value(folder, "devices"));
        }

        static bool HasPeer(JsonObject folder, string id)
        {
            return folder != null && Members(folder).Any(d => Text(d, "deviceID") == id);
        }

        static JsonObject FolderAt(List<JsonObject> folders, string path)
        {
            JsonObject found = null;
            foreach (var f in folders)
            {
                string other = FullDirectory(Text(f, "path"));
                if (Same(path, other)) found = f;
                else if (Overlaps(path, other)) throw new IOException("此目录与已有同步目录互相包含，请选择已有目录或其他位置。");
            }
            return found;
        }

        static bool EnableRemoteOptions(JsonObject options)
        {
            var addresses = ((IList)Value(options, "listenAddresses")).Cast<string>().ToList();
            const string relay = "dynamic+https://relays.syncthing.net/endpoint";
            if (Flag(options, "globalAnnounceEnabled") && Flag(options, "relaysEnabled") && addresses.Contains(relay)) return false;
            if (!addresses.Contains(relay)) addresses.Add(relay);
            options["listenAddresses"] = addresses;
            options["globalAnnounceEnabled"] = true;
            options["relaysEnabled"] = true;
            return true;
        }

        static object RemoteOptionPatch(JsonObject options)
        {
            return new { globalAnnounceEnabled = true, relaysEnabled = true, listenAddresses = Value(options, "listenAddresses") };
        }

        void Remember(string folderId, string peer)
        {
            if (folderId == selectedFolder && peer == selectedPeer) return;
            string file = Path.Combine(home, "selection.json"), next = file + "." + Guid.NewGuid().ToString("N");
            try
            {
                File.WriteAllText(next, json.Serialize(new { local = identity, folder = folderId, peer = peer }));
                if (File.Exists(file)) File.Replace(next, file, null);
                else File.Move(next, file);
            }
            finally { if (File.Exists(next)) File.Delete(next); }
            selectedFolder = folderId;
            selectedPeer = peer;
        }

        internal string SaveLink(string originalFolderId, string originalPeerId, string path, string fullDeviceId, string mode, bool resumePrevious=false)
        {
            lock (gate)
            {
                Ready();
                if (mode != "sendreceive" && mode != "receiveonly" && mode != "sendonly") throw new IOException("同步方式无效。");
                string dir = ValidateDirectory(path);
                string peer = VerifiedPeer(fullDeviceId);
                originalFolderId = originalFolderId ?? "";
                originalPeerId = originalPeerId ?? "";
                if (originalPeerId == identity || (originalFolderId.Length == 0 && originalPeerId.Length != 0))
                    throw new IOException("原链接无效，请刷新。");

                // Syncthing's config replacement is atomic; plan the entire relation change before writing anything.
                var config = Get("config");
                string snapshot = json.Serialize(config);
                var folders = Objects(Value(config, "folders"));
                var devices = Objects(Value(config, "devices"));
                var source = folders.FirstOrDefault(f => Text(f, "id") == originalFolderId);
                var target = FolderAt(folders, dir);
                bool editing = originalFolderId.Length != 0;
                bool sourceShared = originalPeerId.Length != 0 && HasPeer(source, originalPeerId);
                bool targetShared = HasPeer(target, peer);
                bool sameLink = source == target && originalPeerId == peer && sourceShared;

                if (editing && (source == null || (originalPeerId.Length != 0 && !sourceShared)))
                {
                    // A lost success response is safe to replay when the old relation is gone and the new one exists.
                    if (targetShared && Text(target, "type") == mode)
                    {
                        string done = Text(target, "id");
                        Remember(done, peer);
                        return done;
                    }
                    throw new IOException("原链接已变更，请刷新后再编辑。");
                }
                if (editing && sourceShared && targetShared && !sameLink)
                    throw new IOException("目标文件夹已经与这部手机关联。原链接已保留。");
                if (editing && !sourceShared && originalPeerId.Length == 0
                    && Members(source).Any(d => Text(d, "deviceID") != identity)
                    && !(source == target && targetShared))
                    throw new IOException("原文件夹已有其他链接，请刷新后选择具体链接。");
                if (target != null && Text(target, "type") == "receiveencrypted")
                    throw new IOException("请选择普通收纳文件夹。");
                string previousId=null;
                if (target == null)
                {
                    bool marked=HasMarker(dir);
                    previousId=RemovedFolders.Match(home,dir,identity,marked);
                    if(previousId==null && marked)
                    {
                        previousId=LegacySelection.Match(home,dir,identity,peer);
                        if(previousId==null) throw new IOException("此目录已有其他同步配置的标记。请使用已配置的目录或另选文件夹。");
                        if(!resumePrevious) throw new LegacyShareConfirmation();
                    }
                    if(previousId!=null && folders.Any(f=>Text(f,"id")==previousId))
                        throw new IOException("原共享 ID 已被其他目录使用。");
                }

                var targetPeers = Members(target);
                if (target == source && sourceShared && originalPeerId != peer)
                    targetPeers.RemoveAll(d => Text(d, "deviceID") == originalPeerId);
                if (target != null && Text(target, "type") != mode
                    && targetPeers.Any(d => Text(d, "deviceID") != identity && Text(d, "deviceID") != peer))
                    throw new IOException("其他链接也使用此目录。请沿用该目录当前的同步方式。");

                bool deviceChanged = PreparePhone(devices, peer) != null;
                bool newFolder = target == null;
                if (newFolder)
                {
                    target = Get("config/defaults/folder");
                    target["id"] = previousId ?? ("lingan-" + Guid.NewGuid().ToString("N"));
                    target["label"] = new DirectoryInfo(dir).Name; target["path"] = dir;
                    target["paused"] = sourceShared && Flag(source, "paused"); target["ignorePerms"] = true;
                    folders.Add(target);
                    targetPeers.Add(new JsonObject { { "deviceID", identity }, { "encryptionPassword", "" } });
                }
                bool removeOld = sourceShared && !sameLink;
                if (removeOld && source != target)
                    source["devices"] = Members(source).Where(d => Text(d, "deviceID") != originalPeerId).ToList();
                if (!targetShared) targetPeers.Add(new JsonObject { { "deviceID", peer }, { "encryptionPassword", "" } });
                bool folderChanged = newFolder || removeOld || !targetShared || Text(target, "type") != mode;
                target["devices"] = targetPeers;
                target["type"] = mode;
                string folderId = Text(target, "id");
                bool newOptions = EnableRemoteOptions((JsonObject)Value(config, "options"));

                if (deviceChanged || folderChanged || newOptions)
                {
                    // The wrapper serializes its own writes. Refuse to replace a snapshot another client has already changed.
                    if (json.Serialize(Get("config")) != snapshot) throw new IOException("同步配置刚刚发生变化，请刷新后重试。");
                    if (deviceChanged || newOptions)
                    {
                        config["devices"] = devices; config["folders"] = folders;
                        Request("PUT", "config", config);
                    }
                    else if (removeOld && source != target)
                        Request("PUT", "config/folders", folders);
                    else if (newFolder)
                        Request("POST", "config/folders", target);
                    else
                        Request("PATCH", "config/folders/" + Encode(folderId), new { devices = targetPeers, type = mode });
                }
                Remember(folderId, peer);
                return folderId;
            }
        }

        internal void SetPaused(string folderId, bool paused)
        {
            lock (gate)
            {
                Ready();
                if (!GetList("config/folders").Any(f => Text(f, "id") == folderId)) throw new IOException("此同步目录已不存在。");
                Request("PATCH", "config/folders/" + Encode(folderId), new { paused = paused });
            }
        }

        void Ready()
        {
            if (disposed || identity == null) throw new IOException("同步引擎尚未就绪。");
        }

        void StopOwned()
        {
            if(child==null) return;
            if(!child.HasExited)
            {
                try { Request("POST","system/shutdown",null); } catch(Exception) { /* Only the verified handle below can be terminated. */ }
                if(!child.WaitForExit(4000))
                {
                    try { child.Kill(); } catch(InvalidOperationException) { if(!child.HasExited) throw; }
                    if(!child.WaitForExit(5000)) throw new IOException("内置引擎尚未停止，请重试。");
                }
            }
            child.Dispose(); child=null; identity=null;
        }

        public void Dispose()
        {
            lock(gate)
            {
                if(disposed) return;
                StopOwned();
                if(lease!=null) { lease.Dispose(); lease=null; }
                disposed=true; apiKey=null;
            }
        }
    }
}
