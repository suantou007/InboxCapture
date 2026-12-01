using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text.RegularExpressions;
using System.Web.Script.Serialization;
using Microsoft.Win32.SafeHandles;

namespace LinganDesktop
{
    internal sealed class LegacyShareConfirmation : InvalidOperationException
    {
        internal LegacyShareConfirmation() : base("请先在旧同步程序中暂停这个文件夹，再由灵感继续共享。") { }
    }

    internal static class LegacySelection
    {
        // Only reclaim the exact phone and folder recorded by an earlier Lingan installation.
        internal static string Match(string home, string path, string localId, string phoneId)
        {
            string selection = Path.Combine(home, "selection.json");
            try
            {
                if (!IsSmallFile(new FileInfo(selection))) return null;
                var record = new JavaScriptSerializer().Deserialize<Dictionary<string, string>>(File.ReadAllText(selection));
                string oldId, folderId, priorPhone;
                if (record == null || !record.TryGetValue("local", out oldId) || oldId == null || oldId == localId
                    || !Regex.IsMatch(oldId, @"\A[A-Z2-7]{7}(-[A-Z2-7]{7}){7}\z")
                    || !record.TryGetValue("folder", out folderId) || String.IsNullOrEmpty(folderId)
                    || !Regex.IsMatch(folderId, @"\A[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}\z")
                    || !record.TryGetValue("peer", out priorPhone) || priorPhone != phoneId) return null;

                return MarkerMatches(path,folderId) ? folderId : null;
            }
            catch (IOException) { return null; }
            catch (UnauthorizedAccessException) { return null; }
            catch (ArgumentException) { return null; }
            catch (InvalidOperationException) { return null; }
        }

        internal static bool MarkerMatches(string path, string folderId)
        {
            string marker = Path.Combine(path, ".stfolder");
            try
            {
                if (!Directory.Exists(marker) || (File.GetAttributes(marker) & FileAttributes.ReparsePoint) != 0) return false;
                bool found = false;
                foreach (var file in new DirectoryInfo(marker).EnumerateFiles("syncthing-folder-*.txt"))
                {
                    if (!IsSmallFile(file)) return false;
                    var lines = File.ReadAllLines(file.FullName);
                    if (Array.IndexOf(lines, "# This directory is a Syncthing folder marker.") < 0) return false;
                    var ids = Array.FindAll(lines, line => line.StartsWith("folderID:", StringComparison.Ordinal));
                    if (ids.Length != 1 || ids[0].Substring("folderID:".Length).Trim() != folderId) return false;
                    found = true;
                }
                return found;
            }
            catch (IOException) { return false; }
            catch (UnauthorizedAccessException) { return false; }
        }

        private static bool IsSmallFile(FileInfo file)
        {
            return file.Exists && (file.Attributes & FileAttributes.ReparsePoint) == 0 && file.Length <= 4096;
        }
    }

    internal static class RemovedFolders
    {
        // The engine removes its marker on a normal DELETE. Bind this receipt to the actual
        // directory as well as its name so a different folder later created there starts fresh.
        [StructLayout(LayoutKind.Sequential)]
        struct FileInformation
        {
            public uint Attributes;
            public System.Runtime.InteropServices.ComTypes.FILETIME Created, Accessed, Written;
            public uint Volume, SizeHigh, SizeLow, Links, IndexHigh, IndexLow;
        }

        [DllImport("kernel32.dll", CharSet=CharSet.Unicode)]
        static extern SafeFileHandle CreateFile(string path, uint access, uint sharing, IntPtr security,
            uint creation, uint flags, IntPtr template);
        [DllImport("kernel32.dll")]
        static extern bool GetFileInformationByHandle(SafeFileHandle handle, out FileInformation info);

        static string DirectoryKey(string path)
        {
            using(var handle=CreateFile(path,0,7,IntPtr.Zero,3,0x02200000,IntPtr.Zero))
            {
                FileInformation info;
                if(handle.IsInvalid || !GetFileInformationByHandle(handle,out info) ||
                    (info.Attributes & ((uint)FileAttributes.Directory | (uint)FileAttributes.ReparsePoint)) != (uint)FileAttributes.Directory ||
                    (info.IndexHigh==0 && info.IndexLow==0)) return null;
                return String.Format("{0:X8}-{1:X8}{2:X8}-{3:X8}{4:X8}",info.Volume,info.IndexHigh,info.IndexLow,
                    info.Created.dwHighDateTime,info.Created.dwLowDateTime);
            }
        }

        class Receipt
        {
            public string Local { get; set; }
            public string Path { get; set; }
            public string DirectoryKey { get; set; }
            public string Id { get; set; }
        }

        static List<Receipt> Read(string file)
        {
            var info=new FileInfo(file);
            if(!info.Exists) return new List<Receipt>();
            if((info.Attributes & FileAttributes.ReparsePoint)!=0 || info.Length > 1024*1024)
                throw new IOException("灵感的已移除目录记录无效。");
            var records=new JavaScriptSerializer().Deserialize<List<Receipt>>(File.ReadAllText(file));
            if(records==null || records.Count>256 || records.Any(r=>r==null))
                throw new IOException("灵感的已移除目录记录无效。");
            return records;
        }

        internal static string Match(string home, string path, string local, bool hasMarker)
        {
            var records=Read(System.IO.Path.Combine(home,"removed-folders.json"));
            var receipt=records.FirstOrDefault(r=>r.Local==local && String.Equals(r.Path,path,StringComparison.OrdinalIgnoreCase));
            if(receipt==null || String.IsNullOrEmpty(receipt.Id) || !Regex.IsMatch(receipt.Id,@"\A[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}\z") ||
                String.IsNullOrEmpty(receipt.DirectoryKey) || DirectoryKey(path)!=receipt.DirectoryKey) return null;
            return !hasMarker || LegacySelection.MarkerMatches(path,receipt.Id) ? receipt.Id : null;
        }

        internal static void Remember(string home, string path, string local, string id)
        {
            string file=System.IO.Path.Combine(home,"removed-folders.json");
            string key=DirectoryKey(path);
            var records=Read(file);
            int replaced=records.RemoveAll(r=>r.Local==local && (r.Id==id || String.Equals(r.Path,path,StringComparison.OrdinalIgnoreCase)));
            if(key==null && replaced==0) return;
            if(key!=null) records.Insert(0,new Receipt {Local=local,Path=path,DirectoryKey=key,Id=id});
            string tmp=file+"."+Guid.NewGuid().ToString("N");
            try
            {
                File.WriteAllText(tmp,new JavaScriptSerializer().Serialize(records.Take(256).ToArray()));
                if(File.Exists(file)) File.Replace(tmp,file,null);
                else File.Move(tmp,file);
            }
            finally {if(File.Exists(tmp)) File.Delete(tmp);}
        }
    }
}
