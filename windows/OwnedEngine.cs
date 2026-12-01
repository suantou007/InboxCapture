using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Net;
using System.IO;
using System.Management;
using System.Runtime.InteropServices;

namespace LinganDesktop
{
    internal static class OwnedEngine
    {
        internal static bool SamePath(string first, string second)
        {
            return !String.IsNullOrWhiteSpace(first) && String.Equals(Path.GetFullPath(first),Path.GetFullPath(second),StringComparison.OrdinalIgnoreCase);
        }

        // Filter by our own executable first. Another --home belongs to a different engine.
        internal static Process Find(string executable, string profile)
        {
            string literal = executable.Replace("\\","\\\\").Replace("'","\\'");
            using (var query = new ManagementObjectSearcher("SELECT ProcessId,CommandLine FROM Win32_Process WHERE ExecutablePath='" + literal + "'"))
            using (var rows = query.Get())
            {
                foreach (ManagementObject row in rows)
                {
                    int count;
                    string command = Convert.ToString(row["CommandLine"]);
                    if (String.IsNullOrEmpty(command)) continue;
                    IntPtr argv = CommandLineToArgvW(command,out count);
                    if (argv == IntPtr.Zero) continue;
                    try
                    {
                        if (count != 6) continue;
                        var args=new string[count];
                        for (int i=0;i<count;i++) args[i]=Marshal.PtrToStringUni(Marshal.ReadIntPtr(argv,i*IntPtr.Size));
                        if (!SamePath(args[0],executable) || args[1]!="serve" ||
                            !String.Equals(args[2],"--home="+profile,StringComparison.OrdinalIgnoreCase)
                            || args[3]!="--no-browser" || args[4]!="--no-restart" || args[5]!="--no-upgrade") continue;
                        Process process;
                        try { process=Process.GetProcessById(Convert.ToInt32(row["ProcessId"])); }
                        catch (ArgumentException) { continue; }
                        try
                        {
                            if (!process.HasExited && SamePath(process.MainModule.FileName,executable) && process.Handle!=IntPtr.Zero)
                                return process;
                        }
                        catch (InvalidOperationException) { }
                        process.Dispose();
                    }
                    finally { LocalFree(argv); }
                }
                return null;
            }
        }

        [DllImport("shell32.dll",CharSet=CharSet.Unicode)] static extern IntPtr CommandLineToArgvW(string command,out int count);
        [DllImport("kernel32.dll")] static extern IntPtr LocalFree(IntPtr ptr);
        [DllImport("iphlpapi.dll")] static extern uint GetExtendedTcpTable(IntPtr table,ref int bytes,bool sort,int family,int tableClass,uint reserved);

        internal static int ListenerPid(int port)
        {
            foreach (var entry in ListeningSockets(false))
                if (entry.Value.Port == port && entry.Value.Address.Equals(IPAddress.Loopback)) return entry.Key;
            return 0;
        }

        internal static List<IPEndPoint> TcpListeners(int owner)
        {
            return ListeningSockets(false).Concat(ListeningSockets(true))
                .Where(entry=>entry.Key==owner).Select(entry=>entry.Value).ToList();
        }

        // IP Helper's TCP_TABLE_OWNER_PID_LISTENER returns MIB_TCPROW_OWNER_PID or MIB_TCP6ROW_OWNER_PID.
        static IEnumerable<KeyValuePair<int,IPEndPoint>> ListeningSockets(bool ipv6)
        {
            int family = ipv6 ? 23 : 2;
            int bytes=0;
            uint code=GetExtendedTcpTable(IntPtr.Zero,ref bytes,false,family,3,0);
            if (ipv6 && code==50) yield break; // No IPv6 stack.
            int rowSize=ipv6 ? 56 : 24, portOffset=ipv6 ? 20 : 8, ownerOffset=ipv6 ? 52 : 20;
            for (int attempt=0;attempt<3 && bytes>0;attempt++)
            {
                IntPtr table=Marshal.AllocHGlobal(bytes);
                try
                {
                    code=GetExtendedTcpTable(table,ref bytes,false,family,3,0);
                    if (code==122) continue;
                    if (code!=0) throw new IOException("无法核实内置引擎的本机端口。");
                    int rows=Marshal.ReadInt32(table);
                    for(int n=0;n<rows;n++)
                    {
                        int row=4+n*rowSize;
                        int port=Marshal.ReadByte(table,row+portOffset)*256+Marshal.ReadByte(table,row+portOffset+1);
                        var address=new byte[ipv6 ? 16 : 4];
                        Marshal.Copy(IntPtr.Add(table,row+(ipv6 ? 0 : 4)),address,0,address.Length);
                        var ip=ipv6 ? new IPAddress(address,(uint)Marshal.ReadInt32(table,row+16)) : new IPAddress(address);
                        yield return new KeyValuePair<int,IPEndPoint>(Marshal.ReadInt32(table,row+ownerOffset),new IPEndPoint(ip,port));
                    }
                    yield break;
                }
                finally { Marshal.FreeHGlobal(table); }
            }
            throw new IOException("无法核实内置引擎的本机端口。");
        }
    }
}
