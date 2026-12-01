using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using System.Web.Script.Serialization;

namespace LinganDesktop
{
    internal sealed class LinkDrafts
    {
        internal sealed class Draft
        {
            public string id { get; set; }
            public string path { get; set; }
            public string deviceId { get; set; }
            public string pairedDeviceId { get; set; }
            public string type { get; set; }
            public string detachedFrom { get; set; }
            public string title { get; set; }
        }

        internal sealed class Receipt
        {
            public string id { get; set; }
            public string request { get; set; }
            public string folderId { get; set; }
        }

        internal sealed class Data
        {
            public int version { get; set; }
            public List<Draft> drafts { get; set; }
            public Dictionary<string,Dictionary<string,string>> titles { get; set; }
            public List<string> hiddenFolders { get; set; }
            public List<Receipt> recent { get; set; }

            public Data()
            {
                version = 2;
                drafts = new List<Draft>();
                titles = new Dictionary<string,Dictionary<string,string>>(StringComparer.Ordinal);
                hiddenFolders = new List<string>();
                recent = new List<Receipt>();
            }

            internal Dictionary<string,string> TitlesFor(string folderId)
            {
                Dictionary<string,string> values;
                return titles.TryGetValue(folderId,out values) ? values : new Dictionary<string,string>();
            }
            internal string Title(string folderId,string peer)
            {
                string value;
                return TitlesFor(folderId).TryGetValue(peer,out value) ? value : "";
            }
            internal void SetTitle(string folderId,string peer,string title)
            {
                var values = TitlesFor(folderId);
                if (String.IsNullOrEmpty(title)) {
                    values.Remove(peer);
                    if (values.Count == 0) titles.Remove(folderId);
                } else {
                    values[peer] = title;
                    titles[folderId] = values;
                }
            }
        }

        private readonly string file;
        private readonly object gate = new object();
        private readonly JavaScriptSerializer json = new JavaScriptSerializer();

        internal LinkDrafts(string appDirectory) { file = Path.Combine(appDirectory,"link-drafts.json"); }

        private Data Load()
        {
            if (!File.Exists(file)) return new Data();
            var raw = File.ReadAllText(file,Encoding.UTF8);
            // Version 1 stored just the draft array. Its first subsequent edit migrates the data atomically.
            Data data = raw.TrimStart().StartsWith("[",StringComparison.Ordinal)
                ? new Data { drafts = json.Deserialize<List<Draft>>(raw) }
                : json.Deserialize<Data>(raw);
            if (data == null || data.version != 2 || data.drafts == null || data.titles == null || data.recent == null)
                throw new InvalidDataException("无法读取本机链接信息。");
            if (data.hiddenFolders == null) data.hiddenFolders = new List<string>();
            foreach (var row in data.drafts) if (row.title == null) row.title = "";
            return data;
        }

        private void Write(Data data)
        {
            Directory.CreateDirectory(Path.GetDirectoryName(file));
            string temp=file+"."+Guid.NewGuid().ToString("N")+".tmp";
            try {
                File.WriteAllText(temp,json.Serialize(data),new UTF8Encoding(false));
                if(File.Exists(file)) File.Replace(temp,file,null); else File.Move(temp,file);
            } finally { if(File.Exists(temp)) File.Delete(temp); }
        }

        internal object View(Func<Data,object> read) { lock(gate) return read(Load()); }

        internal void HideFolder(string folderId)
        {
            lock (gate) {
                var data = Load();
                if (data.hiddenFolders.Contains(folderId)) return;
                data.hiddenFolders.Add(folderId);
                Write(data);
            }
        }

        internal string Save(string id,string path,string peer,string mode)
        {
            if(mode=="") mode="sendreceive";
            if(path.Length>4096 || peer.Length>512 || (mode!="sendreceive" && mode!="sendonly" && mode!="receiveonly"))
                throw new InvalidDataException("草稿字段无效。");
            lock(gate) {
                var data=Load();
                Draft draft;
                if(String.IsNullOrEmpty(id)) {
                    draft=new Draft{id=Guid.NewGuid().ToString("N"),title=""};
                    data.drafts.Insert(0,draft);
                } else draft=RequireDraft(data,id);
                draft.path=path; draft.deviceId=peer; draft.type=mode;
                Write(data);
                return draft.id;
            }
        }

        internal string Rename(string draftId,string folderId,string title,Func<string> currentPeer)
        {
            if ((draftId.Length==0)==(folderId.Length==0)) throw new InvalidDataException("请选择要改名的一条链接。");
            title=title.Trim();
            if (title.Length>120 || title.Any(Char.IsControl)) throw new InvalidDataException("链接标题限一行，最多 120 个字符。");
            lock(gate) {
                var data=Load();
                if(draftId.Length!=0) RequireDraft(data,draftId).title=title;
                else data.SetTitle(folderId,currentPeer(),title);
                Write(data);
                return title;
            }
        }

        internal void Discard(string id)
        {
            if(String.IsNullOrEmpty(id)) return;
            lock(gate) {
                var data=Load();
                if(data.drafts.RemoveAll(d=>d.id==id)>0) Write(data);
            }
        }

        private static Draft RequireDraft(Data data,string id)
        {
            var draft = data.drafts.FirstOrDefault(row => row.id == id);
            if (draft == null) throw new InvalidOperationException("这条草稿已被移除或保存，请刷新链接列表。");
            return draft;
        }

        internal string PairPhone(string id, Func<string> pair)
        {
            lock (gate) {
                var data = Load();
                var draft = RequireDraft(data, id);
                string peer = pair();
                draft.deviceId = draft.pairedDeviceId = peer;
                Write(data);
                return peer;
            }
        }

        internal void ClearPhone(string id, string expectedPeer)
        {
            lock (gate) {
                var data = Load();
                var draft = RequireDraft(data, id);
                if (!String.IsNullOrEmpty(draft.pairedDeviceId) && draft.pairedDeviceId != expectedPeer)
                    throw new InvalidOperationException("这条链接的手机已更换，请刷新后重试。");
                draft.deviceId = draft.pairedDeviceId = "";
                Write(data);
            }
        }

        internal void UnsharePhone(string folderId,string peer,Func<SyncFolder> unshare)
        {
            lock (gate) {
                var data = Load();
                var folder = unshare();
                string title = data.Title(folderId,peer);
                string origin = folderId + "/" + peer;
                var detached = data.drafts.FirstOrDefault(row=>row.detachedFrom==origin);
                if (detached != null && title=="") return; // retry of a completed detach
                if (folder.DeviceIds.Count==0) {
                    if (title!="") data.SetTitle(folderId,"",title);
                } else if (detached==null) {
                    data.drafts.Insert(0,new Draft { id=Guid.NewGuid().ToString("N"),path=folder.Path,
                        type=folder.Mode,deviceId="",pairedDeviceId="",detachedFrom=origin,title=title });
                } else if (title!="") detached.title=title;
                data.SetTitle(folderId,peer,"");
                Write(data);
            }
        }

        internal void RemoveLink(string folderId,string peer,Func<bool> remove)
        {
            lock(gate) {
                var data=Load();
                bool gone=remove();
                if (gone) {
                    data.titles.Remove(folderId);
                    data.hiddenFolders.Remove(folderId);
                } else data.SetTitle(folderId,peer,"");
                data.recent.RemoveAll(r=>r.folderId==folderId && (gone || ReceiptForPeer(r,peer)));
                foreach (var draft in data.drafts) {
                    string origin=draft.detachedFrom;
                    if (origin==folderId+"/"+peer || (gone && origin!=null && origin.StartsWith(folderId+"/",StringComparison.Ordinal)))
                        draft.detachedFrom="";
                }
                Write(data);
            }
        }

        private bool ReceiptForPeer(Receipt r,string peer)
        {
            // Complete stores [source folder, source peer, destination path, destination peer, mode].
            string[] fields=json.Deserialize<string[]>(r.request);
            return fields.Length==5 && String.Equals(fields[3].Replace("-",""),peer.Replace("-",""),StringComparison.OrdinalIgnoreCase);
        }

        internal string Complete(string id,string oldFolder,string oldPeer,string path,string enteredPeer,string mode,
            Func<Tuple<string,string>> saveLink)
        {
            lock(gate) {
                var data=Load();
                string request=json.Serialize(new [] {oldFolder,oldPeer,path,enteredPeer,mode});
                Draft draft=null;
                if(id.Length!=0) {
                    draft=data.drafts.FirstOrDefault(d=>d.id==id);
                    if(draft==null) {
                        var done=data.recent.FirstOrDefault(r=>r.id==id && r.request==request);
                        if(done!=null) return done.folderId;
                        throw new InvalidOperationException("这条草稿已经移除或保存，请刷新。");
                    }
                }
                var target=saveLink();
                string folder=target.Item1,peer=target.Item2;
                if (String.IsNullOrEmpty(folder)||String.IsNullOrEmpty(peer)) throw new InvalidOperationException("未能确认保存的链接，请重试。");
                data.hiddenFolders.Remove(folder);
                string title=draft!=null ? draft.title : data.Title(oldFolder,oldPeer);
                if(oldFolder!=folder || oldPeer!=peer) data.SetTitle(oldFolder,oldPeer,"");
                // A named empty folder row becomes a real link when its first phone is added.
                string emptyTitle=data.Title(folder,"");
                if(title!="") data.SetTitle(folder,peer,title);
                else if(emptyTitle!="" && data.Title(folder,peer)=="") data.SetTitle(folder,peer,emptyTitle);
                data.SetTitle(folder,"","");
                // A new binding may later be detached again while an older draft still exists.
                foreach (var row in data.drafts.Where(d=>d.detachedFrom==folder+"/"+peer)) row.detachedFrom="";
                if(draft!=null) {
                    data.drafts.Remove(draft);
                    data.recent.Insert(0,new Receipt{id=id,request=request,folderId=folder});
                    if(data.recent.Count>64) data.recent.RemoveRange(64,data.recent.Count-64);
                }
                Write(data);
                return folder;
            }
        }
    }
}
