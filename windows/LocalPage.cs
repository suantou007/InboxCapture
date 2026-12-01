using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

namespace LinganDesktop
{
    internal sealed class LocalPage : IDisposable
    {
        private readonly DesktopApp app;
        private const int PreferredPort = 18385;
        private TcpListener listener;
        private readonly SemaphoreSlim workers = new SemaphoreSlim(16,16);
        private string authority;
        internal string Page { get; private set; }
        private readonly string token;
        private readonly string html;
        private readonly LinkDrafts drafts;
        private readonly PairInvitations invitations = new PairInvitations();
        private readonly object snapshotGate = new object();
        private readonly string snapshotPath;
        private SyncState lastView;
        private string snapshotJson;
        private volatile bool closing;

        internal LocalPage(DesktopApp app,string appDirectory)
        {
            this.app = app;
            drafts = new LinkDrafts(appDirectory);
            snapshotPath = Path.Combine(appDirectory,"link-view.json");
            try {
                if (File.Exists(snapshotPath)) {
                    snapshotJson=File.ReadAllText(snapshotPath,Encoding.UTF8);
                    var cached=new JavaScriptSerializer().Deserialize<SyncState>(snapshotJson);
                    if (cached!=null && !String.IsNullOrEmpty(cached.LocalId) && cached.Folders!=null && cached.Devices!=null)
                        lastView=OfflineState(cached);
                }
            } catch (IOException) {} catch (UnauthorizedAccessException) {} catch (ArgumentException) {} catch (InvalidOperationException) {}
            byte[] bytes = new byte[32];
            using (var random = RandomNumberGenerator.Create()) random.GetBytes(bytes);
            token = Convert.ToBase64String(bytes);
            using (var input = Assembly.GetExecutingAssembly().GetManifestResourceStream("index.html"))
            using (var reader = new StreamReader(input, Encoding.UTF8)) html = reader.ReadToEnd().Replace("__LINGAN_TOKEN__", token);
        }

        internal void Start()
        {
            try { listener=Listen(PreferredPort); }
            catch (SocketException ex) {
                // Windows also reports access denied when another listener holds an exclusive bind.
                if (ex.SocketErrorCode!=SocketError.AddressAlreadyInUse && ex.SocketErrorCode!=SocketError.AccessDenied) throw;
                listener=Listen(0);
            }
            var endpoint=(IPEndPoint)listener.LocalEndpoint;
            Uri page=new UriBuilder("http",endpoint.Address.ToString(),endpoint.Port,"/lingan/").Uri;
            authority=page.Authority;
            Page=page.AbsoluteUri;
            SetConnectionsEnabled(app.Enabled);
            new Thread(Accept) { IsBackground = true }.Start();
        }

        private static TcpListener Listen(int port)
        {
            var socket=new TcpListener(IPAddress.Loopback,port);
            try {
                socket.Server.ExclusiveAddressUse=true;
                socket.Start();
                return socket;
            } catch { socket.Stop(); throw; }
        }

        internal void SetConnectionsEnabled(bool enabled) { invitations.SetEnabled(enabled); }

        // Cache only the local link inventory. Network addresses, pending invitations and live status expire with the engine.
        private static SyncState OfflineState(SyncState current) {
            return new SyncState {
                LocalId=current==null ? "" : current.LocalId, PairAddresses=new List<string>(), Pending=new List<SyncPeer>(),
                Folders=current==null ? new List<SyncFolder>() : current.Folders.Select(f=>new SyncFolder {
                    Id=f.Id,Label=f.Label,Path=f.Path,Mode=f.Mode,Paused=f.Paused,DeviceIds=f.DeviceIds.ToList(),State=""
                }).ToList(),
                Devices=current==null ? new List<SyncPeer>() : current.Devices.Select(p=>new SyncPeer {
                    Id=p.Id,Name=p.Name,Paused=p.Paused,Connected=false
                }).ToList()
            };
        }

        internal void Observe(SyncState state) {
            invitations.Observe(state);
            var clean=OfflineState(state);
            string encoded=new JavaScriptSerializer().Serialize(clean);
            lock (snapshotGate) {
                lastView=clean;
                if (encoded==snapshotJson) return;
                string next=snapshotPath+".tmp";
                try {
                    Directory.CreateDirectory(Path.GetDirectoryName(snapshotPath));
                    File.WriteAllText(next,encoded,new UTF8Encoding(false));
                    if (File.Exists(snapshotPath)) File.Replace(next,snapshotPath,null); else File.Move(next,snapshotPath);
                    snapshotJson=encoded;
                } catch (IOException) {} catch (UnauthorizedAccessException) {}
            }
        }

        private SyncState CachedState() { lock(snapshotGate) return lastView ?? OfflineState(null); }

        private void Accept()
        {
            while (!closing) {
                TcpClient client;
                try { client = listener.AcceptTcpClient(); }
                catch (SocketException) { if (closing) return; Thread.Sleep(100); continue; }
                catch (ObjectDisposedException) { return; }
                if (!workers.Wait(0)) { client.Close(); continue; }
                var accepted = client;
                ThreadPool.QueueUserWorkItem(delegate {
                    try { using (accepted) Serve(accepted); }
                    catch (IOException) { }
                    catch (SocketException) { }
                    finally { workers.Release(); }
                });
            }
        }

        private void Serve(TcpClient client)
        {
            client.ReceiveTimeout = 6000;
            client.SendTimeout = 10000;
            var io = client.GetStream();
            var json = new JavaScriptSerializer();
            try {
                int budget = 16384;
                var request = ReadLine(io,ref budget).Split(' ');
                if (request.Length != 3 || !request[2].StartsWith("HTTP/1.",StringComparison.Ordinal))
                    throw new InvalidDataException("请求格式无效");
                var headers = new Dictionary<string,string>(StringComparer.OrdinalIgnoreCase);
                string line;
                while ((line=ReadLine(io,ref budget)).Length!=0) {
                    int sep=line.IndexOf(':');
                    if (sep<1 || headers.ContainsKey(line.Substring(0,sep))) throw new InvalidDataException("请求标头无效");
                    headers.Add(line.Substring(0,sep),line.Substring(sep+1).Trim());
                }
                string host, origin, site;
                if (!headers.TryGetValue("Host",out host) || host!=authority ||
                    (headers.TryGetValue("Origin",out origin) && origin!="http://"+authority) ||
                    (headers.TryGetValue("Sec-Fetch-Site",out site) && site=="cross-site" && request[0]!="GET")) {
                    Reply(io,403,"text/plain","请从本机灵感网页操作。"); return;
                }
                var path=request[1];
                if (request[0]=="GET" && (path=="/lingan/" || path=="/" || path=="/lingan")) {
                    if (path!="/lingan/") { Reply(io,302,"text/plain","","Location: /lingan/\r\n"); return; }
                    Reply(io,200,"text/html",html); return;
                }
                string receivedToken;
                if (request[0]=="GET" && path=="/lingan/api/state") {
                    object state=drafts.View(saved=>{
                        if (!app.Enabled) return State(CachedState(),saved,false,null);
                        try { return app.WithCore(c=>{var current=c.Read(); Observe(current); return State(current,saved,true,null);}); }
                        catch (Exception ex) {
                            bool enabled=app.Enabled;
                            return State(CachedState(),saved,enabled,enabled ? ex.GetBaseException().Message : null);
                        }
                    });
                    Reply(io,200,"application/json",json.Serialize(state)); return;
                }
                if (request[0]!="POST" || !path.StartsWith("/lingan/api/",StringComparison.Ordinal)) {
                    Reply(io,404,"text/plain","页面不存在"); return;
                }
                string size;
                int length;
                if (headers.ContainsKey("Transfer-Encoding") || !headers.TryGetValue("Content-Length",out size)
                    || !Int32.TryParse(size,out length) || length<0 || length>24576) throw new InvalidDataException("请求大小无效");
                byte[] body=new byte[length];
                for (int n=0;n<length;) { int got=io.Read(body,n,length-n); if(got==0) throw new EndOfStreamException(); n+=got; }
                if (!headers.TryGetValue("X-Lingan-Token",out receivedToken) || receivedToken!=token ||
                    !headers.ContainsKey("Content-Type") || headers["Content-Type"].Split(';')[0].Trim()!="application/json") {
                    Reply(io,403,"application/json",json.Serialize(new {error="请刷新灵感网页后重试。"})); return;
                }
                var data=json.Deserialize<Dictionary<string,object>>(Encoding.UTF8.GetString(body));
                if (data==null) throw new InvalidDataException("请求内容无效");
                object result;
                switch (path) {
                case "/lingan/api/connection":
                    object setting;
                    if (!data.TryGetValue("enabled",out setting) || !(setting is bool)) throw new InvalidDataException("连接开关无效。");
                    app.SetEnabled((bool)setting);
                    result=new {enabled=app.Enabled}; break;
                case "/lingan/api/directories":
                    result=DirectoryChoices.List(Field(data,"path")); break;
                case "/lingan/api/drop":
                    if (Field(data,"path").Length>0)
                        result=new {path=DirectoryChoices.Existing(Field(data,"path"))};
                    else result=new {candidates=DirectoryChoices.ExplorerCandidates(Field(data,"name"))};
                    break;
                case "/lingan/api/draft":
                    result=new {id=drafts.Save(Field(data,"id"),Field(data,"path"),Field(data,"deviceId"),Field(data,"type"))}; break;
                case "/lingan/api/rename-link":
                    string renameFolder=Field(data,"folderId");
                    object supplied;
                    if (!data.TryGetValue("title",out supplied) || !(supplied is string)) throw new InvalidDataException("缺少链接标题。");
                    string renamed=drafts.Rename(Field(data,"draftId"),renameFolder,(string)supplied,()=>
                        app.Enabled ? app.WithCore(c=>TitlePeer(c.Read(),renameFolder,Field(data,"deviceId"))) :
                        TitlePeer(CachedState(),renameFolder,Field(data,"deviceId")));
                    result=new {title=renamed}; break;
                case "/lingan/api/discard":
                    drafts.Discard(Field(data,"id")); result=new {ok=true}; break;
                case "/lingan/api/remove-link":
                    string removeFolder=Field(data,"folderId");
                    object removeDevice;
                    if (removeFolder.Length==0 || !data.TryGetValue("deviceId",out removeDevice) || !(removeDevice is string))
                        throw new InvalidDataException("请选择要移除的链接。");
                    string removePeer=CanonicalKey(((string)removeDevice).Trim());
                    drafts.RemoveLink(removeFolder,removePeer,()=>app.WithCore(c=>{
                        bool gone=c.RemoveLink(removeFolder,removePeer);
                        ObserveAfterChange(c);
                        return gone;
                    }));
                    result=new {ok=true}; break;
                case "/lingan/api/hide-folder":
                    string hiddenId=Field(data,"folderId"), hiddenPath=Field(data,"path");
                    bool matches=app.WithCore(c=>c.Read().Folders.Any(f=>f.Id==hiddenId
                        && String.Equals(f.Path,hiddenPath,StringComparison.OrdinalIgnoreCase)));
                    if (!matches) throw new InvalidOperationException("文件夹已变化，请刷新后重试。");
                    drafts.HideFolder(hiddenId);
                    result=new {ok=true}; break;
                case "/lingan/api/pair-phone":
                    string paired=drafts.PairPhone(Field(data,"draftId"),()=>
                        app.WithCore(c=>{var id=c.PairPhone(Field(data,"deviceId")); var current=c.Read();
                            Observe(current); invitations.Invite(current,id); return id;}));
                    result=new {deviceId=paired}; break;
                case "/lingan/api/unpair-phone":
                    string draftId=Field(data,"draftId"), folderId=Field(data,"folderId"), peer=CanonicalKey(Field(data,"deviceId"));
                    if ((draftId.Length==0)==(folderId.Length==0)) throw new InvalidDataException("请选择要解除的链接。");
                    if (draftId.Length!=0) drafts.ClearPhone(draftId,peer);
                    else drafts.UnsharePhone(folderId,peer,()=>app.WithCore(c=>{
                        var unshared=c.UnsharePhone(folderId,peer);
                        ObserveAfterChange(c); return unshared;
                    }));
                    invitations.Cancel(peer);
                    result=new {ok=true}; break;
                case "/lingan/api/save-link":
                    string sourceFolder=Field(data,"folderId"), sourcePeer=CanonicalKey(Field(data,"oldDeviceId"));
                    string destPath=Field(data,"path"), destPeer=Field(data,"deviceId"), destMode=Field(data,"type");
                    object resume;
                    bool resumePrevious=data.TryGetValue("resumePrevious",out resume) && resume is bool && (bool)resume;
                    string saved=drafts.Complete(Field(data,"draftId"),sourceFolder,sourcePeer,destPath,destPeer,destMode,
                        ()=>app.WithCore(c=>{
                            string target=c.SaveLink(sourceFolder,sourcePeer,destPath,destPeer,destMode,resumePrevious);
                            var current=c.Read();
                            Observe(current);
                            invitations.Invite(current,current.PeerId);
                            return Tuple.Create(target,current.PeerId);
                        }));
                    result=new {ok=true,folderId=saved}; break;
                case "/lingan/api/share":
                    string shared=drafts.Complete("","","",Field(data,"path"),Field(data,"deviceId"),Field(data,"type"),
                        ()=>app.WithCore(c => {
                        string id=Field(data,"folderId"), selected=Field(data,"path");
                        if (id.Length!=0) {
                            var folder=c.Read().Folders.FirstOrDefault(f=>f.Id==id);
                            if (folder==null || (selected.Length!=0 && !String.Equals(folder.Path,selected,StringComparison.OrdinalIgnoreCase)))
                                throw new InvalidOperationException("文件夹已变化，请重新选择。");
                            selected=folder.Path;
                        }
                        if (selected.Length==0) throw new InvalidDataException("请选择文件夹。");
                        c.Configure(selected,Field(data,"deviceId"),Field(data,"type"));
                        var linked=c.Read();
                        Observe(linked);
                        invitations.Invite(linked,linked.PeerId);
                        return Tuple.Create(linked.FolderId,linked.PeerId);
                    })); result=new {ok=true,folderId=shared}; break;
                case "/lingan/api/pause":
                    if (!data.ContainsKey("paused") || !(data["paused"] is bool)) throw new InvalidDataException("暂停状态无效");
                    result=app.WithCore(c=>{ c.SetPaused(Field(data,"folderId"),(bool)data["paused"]); ObserveAfterChange(c); return new {ok=true}; }); break;
                default: Reply(io,404,"text/plain","操作不存在"); return;
                }
                Reply(io,200,"application/json",json.Serialize(result));
            } catch (LegacyShareConfirmation ex) {
                Reply(io,400,"application/json",json.Serialize(new {error=ex.Message,code="confirm-previous-share"}));
            } catch (Exception ex) {
                if (ex is EndOfStreamException) return;
                Reply(io,400,"application/json",json.Serialize(new { error=ex.GetBaseException().Message }));
            }
        }

        private static string CanonicalKey(string id)
        {
            var plain=id.Replace("-","").ToUpperInvariant();
            if (plain.Length!=56) return id;
            return String.Join("-",Enumerable.Range(0,8).Select(i=>plain.Substring(i*7,7)));
        }

        private static string TitlePeer(SyncState s,string folderId,string peer)
        {
            var folder=s.Folders.FirstOrDefault(f=>f.Id==folderId);
            if (folder!=null) {
                var ids=folder.DeviceIds.Where(id=>id!=s.LocalId);
                if (peer=="" && !ids.Any()) return "";
                string canonical=CanonicalKey(peer);
                if (ids.Contains(canonical)) return canonical;
            }
            throw new InvalidOperationException("这条链接已经变化，请刷新后再改名。");
        }

        private void ObserveAfterChange(SyncCore core) {
            try { Observe(core.Read()); } catch (Exception) { /* An applied change will be reflected by the next successful poll. */ }
        }

        private static object State(SyncState s,LinkDrafts.Data saved,bool enabled,string error)
        {
            var known = new HashSet<string>(s.Devices.Select(p=>p.Id),StringComparer.Ordinal);
            var link = s.PairAddresses.Count==0 ? "" : "lingan://pair?id="+Uri.EscapeDataString(s.LocalId)
                +String.Concat(s.PairAddresses.Take(16).Select(x=>"&address="+Uri.EscapeDataString(x)));
            return new {
                enabled=enabled, error=error, localId=s.LocalId, pairLink=link, drafts=saved.drafts,
                folders=s.Folders.Where(f=>!saved.hiddenFolders.Contains(f.Id)).Select(f=>new {id=f.Id,label=f.Label,path=f.Path,type=f.Mode,paused=f.Paused,state=f.State,problem=f.Problem,devices=f.DeviceIds,
                    linkTitles=saved.TitlesFor(f.Id).Where(t=>t.Key=="" ? !f.DeviceIds.Any(id=>id!=s.LocalId) :
                        t.Key!=s.LocalId && f.DeviceIds.Contains(t.Key)).ToDictionary(t=>t.Key,t=>t.Value)}),
                hiddenFolders=s.Folders.Where(f=>saved.hiddenFolders.Contains(f.Id)).Select(f=>new {id=f.Id,path=f.Path,type=f.Mode,devices=f.DeviceIds}),
                devices=s.Devices.Where(p=>p.Id!=s.LocalId).Select(p=>new {id=p.Id,name=p.Name,connected=p.Connected,paused=p.Paused,pending=false})
                    .Concat(s.Pending.Where(p=>p.Id!=s.LocalId&&!known.Contains(p.Id)).Select(p=>new {id=p.Id,name=p.Name,connected=p.Connected,paused=false,pending=true}))
            };
        }

        private static string Field(Dictionary<string,object> data,string key)
        {
            object v;
            return data.TryGetValue(key,out v) && v is string ? ((string)v).Trim() : "";
        }

        private static string ReadLine(Stream io,ref int budget)
        {
            var s=new StringBuilder();
            while (budget-- > 0) {
                int c=io.ReadByte();
                if(c<0) throw new EndOfStreamException();
                if(c==13) { if(budget--<=0||io.ReadByte()!=10) break; return s.ToString(); }
                if(c<32||c>126) break;
                s.Append((char)c);
            }
            throw new InvalidDataException("请求标头无效");
        }

        private static void Reply(Stream io,int code,string mime,string body,string extra="")
        {
            byte[] data=Encoding.UTF8.GetBytes(body);
            string status=code==200?"OK":code==302?"Found":code==403?"Forbidden":code==404?"Not Found":"Bad Request";
            byte[] headers=Encoding.ASCII.GetBytes("HTTP/1.1 "+code+" "+status+"\r\nContent-Type: "+mime+"; charset=utf-8\r\n"
                +"Content-Length: "+data.Length+"\r\nConnection: close\r\nCache-Control: no-store\r\n"
                +"X-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\n"
                +"Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; form-action 'none'; base-uri 'none'\r\n"+extra+"\r\n");
            io.Write(headers,0,headers.Length);
            io.Write(data,0,data.Length);
        }

        public void Dispose() { closing=true; if(listener!=null) listener.Stop(); invitations.Dispose(); }
    }
}
