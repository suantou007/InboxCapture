using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;

namespace LinganDesktop
{
    internal static class DirectoryChoices
    {
        internal static string Existing(string path)
        {
            if (String.IsNullOrWhiteSpace(path) || path.Length<3 || !Char.IsLetter(path[0]) ||
                path[1]!=':' || (path[2]!='\\' && path[2]!='/'))
                throw new InvalidDataException("请选择电脑上的文件夹。");
            var directory=new DirectoryInfo(Path.GetFullPath(path));
            if (!directory.Exists) throw new DirectoryNotFoundException("文件夹不存在或无法访问。");
            for (var node=directory; node!=null; node=node.Parent)
                if ((node.Attributes & FileAttributes.ReparsePoint)!=0)
                    throw new IOException("请选择文件夹的实际位置。");
            return directory.FullName;
        }

        internal static object List(string path)
        {
            if(path.Length==0) {
                var drives=DriveInfo.GetDrives().Where(d=>d.IsReady && (d.DriveType==DriveType.Fixed ||
                    d.DriveType==DriveType.Removable || d.DriveType==DriveType.Ram))
                    .Select(d=>new {name=d.Name,path=d.RootDirectory.FullName}).ToArray();
                return new {path="",parent="",entries=drives};
            }
            var dir=new DirectoryInfo(Existing(path));
            var items=dir.EnumerateDirectories().Where(d=>(d.Attributes & (FileAttributes.Hidden|FileAttributes.System|FileAttributes.ReparsePoint))==0)
                .OrderBy(d=>d.Name,StringComparer.CurrentCultureIgnoreCase).Select(d=>new{name=d.Name,path=d.FullName}).ToArray();
            return new {path=dir.FullName,parent=dir.Parent==null?"":dir.Parent.FullName,entries=items};
        }

        // Browsers redact filesystem paths. Offer only explicit Explorer selections for human confirmation.
        internal static string[] ExplorerCandidates(string name)
        {
            if (String.IsNullOrWhiteSpace(name) || name.IndexOfAny(Path.GetInvalidFileNameChars())>=0) return new string[0];
            var paths=new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            object shell=null, windows=null;
            try {
                shell=Activator.CreateInstance(Type.GetTypeFromProgID("Shell.Application",true));
                windows=Member(shell,"Windows");
                int count=Convert.ToInt32(Member(windows,"Count"));
                for (int i=0;i<count;i++) {
                    object win=null, doc=null, items=null;
                    try {
                        win=Member(windows,"Item",i);
                        if (win==null || !String.Equals(Path.GetFileName(Convert.ToString(Member(win,"FullName"))),"explorer.exe",StringComparison.OrdinalIgnoreCase)) continue;
                        doc=Member(win,"Document");
                        items=Member(doc,"SelectedItems");
                        int selected=Convert.ToInt32(Member(items,"Count"));
                        for(int k=0;k<selected;k++) {
                            object item=null;
                            try {
                                item=Member(items,"Item",k);
                                string path=Convert.ToString(Member(item,"Path"));
                                if (String.Equals(Path.GetFileName(path),name,StringComparison.OrdinalIgnoreCase) && Directory.Exists(path))
                                    paths.Add(Existing(path));
                            } catch (Exception) { /* A virtual or unavailable shell item. */ }
                            finally { Release(item); }
                        }
                    } catch(Exception) { /* Explorer window closed or not a filesystem view. */ }
                    finally { Release(items); Release(doc); Release(win); }
                }
            } catch(Exception) { /* Manual inline browsing is available. */ }
            finally { Release(windows); Release(shell); }
            return paths.OrderBy(s=>s,StringComparer.CurrentCultureIgnoreCase).ToArray();
        }

        private static object Member(object value,string name,params object[] args)
        {
            return value.GetType().InvokeMember(name, BindingFlags.GetProperty|BindingFlags.InvokeMethod,null,value,args);
        }
        private static void Release(object o) { if(o!=null && Marshal.IsComObject(o)) Marshal.ReleaseComObject(o); }
    }
}
