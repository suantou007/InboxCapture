using System;
using System.Collections.Generic;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;

namespace LinganDesktop
{
    // Only a user with the other device's full ID can address an invitation.
    // These datagrams carry routing hints. The sync engine authenticates the peer over TLS.
    internal sealed class PairInvitations : IDisposable
    {
        internal const int Port = 38473;
        private readonly object gate = new object();
        private readonly Dictionary<string,DateTime> outgoing = new Dictionary<string,DateTime>();
        private readonly Dictionary<IPAddress,DateTime> replies = new Dictionary<IPAddress,DateTime>();
        private readonly Timer timer;
        private string localId = "", localTarget = "";
        private string[] addresses = new string[0];
        private UdpClient receiver;
        private bool enabled, closed;

        internal PairInvitations() { timer = new Timer(SendPending,null,Timeout.Infinite,Timeout.Infinite); }

        internal void SetEnabled(bool value) {
            lock (gate) {
                if (closed || enabled==value) return;
                enabled=value;
                if (value) { timer.Change(3000,3000); return; }
                timer.Change(Timeout.Infinite,Timeout.Infinite);
                if (receiver!=null) { receiver.Close(); receiver=null; }
                localId=localTarget="";
                addresses=new string[0];
                outgoing.Clear();
                replies.Clear();
            }
        }

        private static bool IsId(string id) {
            return id != null && id.Length == 63 && Regex.IsMatch(id, @"^(?:[A-Z2-7]{7}-){7}[A-Z2-7]{7}$");
        }
        internal static string Target(string id) {
            using (var sha = SHA256.Create())
                return BitConverter.ToString(sha.ComputeHash(Encoding.ASCII.GetBytes(id))).Replace("-","").ToLowerInvariant();
        }

        internal void Observe(SyncState state) {
            if (!IsId(state.LocalId)) return;
            lock (gate) {
                if (closed || !enabled) return;
                if (localId != state.LocalId) {localId=state.LocalId; localTarget=Target(localId); outgoing.Clear();}
                addresses=state.PairAddresses.ToArray();
                foreach (var peer in state.Devices.Where(p=>p.Connected)) outgoing.Remove(peer.Id);
                if (receiver==null && addresses.Length!=0) {
                    try { receiver=new UdpClient(new IPEndPoint(IPAddress.Any,Port)); }
                    catch (SocketException) { return; } // Outgoing invitations still work if the lookup port is busy.
                    new Thread(Listen){IsBackground=true,Name="Lingan pairing requests"}.Start(receiver);
                }
            }
        }
        internal void Invite(SyncState state,string peerId) {
            Observe(state);
            if (!IsId(peerId) || peerId==state.LocalId || state.Devices.Any(p=>p.Id==peerId&&p.Connected)) return;
            lock (gate) {
                if (closed || !enabled || localId!=state.LocalId) return;
                outgoing[peerId]=DateTime.UtcNow.AddMinutes(2);
            }
            ThreadPool.QueueUserWorkItem(SendPending);
        }
        internal void Cancel(string peer) { lock(gate) outgoing.Remove(peer); }

        private sealed class Route {
            internal IPAddress Ip, Broadcast;
            internal byte[] Mask;
            internal int TcpPort;
            internal bool Contains(IPAddress remote) {
                byte[] a=Ip.GetAddressBytes(), b=remote.GetAddressBytes();
                if (b.Length!=4 || remote.Equals(Ip) || remote.Equals(Broadcast)) return false;
                for (int i=0;i<4;i++) if ((a[i]&Mask[i])!=(b[i]&Mask[i])) return false;
                return true;
            }
        }
        private static IEnumerable<Route> Routes(string[] hints) {
            var ports=new Dictionary<IPAddress,int>();
            foreach (var item in hints) {
                Uri uri; IPAddress ip;
                if (Uri.TryCreate("tcp://"+item,UriKind.Absolute,out uri) && uri.Port>0 && IPAddress.TryParse(uri.Host,out ip))
                    ports[ip]=uri.Port;
            }
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces()) {
                if (nic.OperationalStatus!=OperationalStatus.Up) continue;
                var kind=nic.NetworkInterfaceType;
                if (kind!=NetworkInterfaceType.Ethernet && kind!=NetworkInterfaceType.Wireless80211 && kind!=NetworkInterfaceType.GigabitEthernet) continue;
                foreach (var address in nic.GetIPProperties().UnicastAddresses) {
                    int port;
                    if (address.Address.AddressFamily!=AddressFamily.InterNetwork || !ports.TryGetValue(address.Address,out port) || address.IPv4Mask==null) continue;
                    byte[] raw=address.Address.GetAddressBytes(), mask=address.IPv4Mask.GetAddressBytes(), destination=new byte[4];
                    if (mask.All(b=>b==0) || (mask[3]&0xfe)==0xfe) continue;
                    for(int i=0;i<4;i++) destination[i]=(byte)(raw[i] | ~mask[i]);
                    yield return new Route {Ip=address.Address,Mask=mask,Broadcast=new IPAddress(destination),TcpPort=port};
                }
            }
        }
        private static void Transmit(string computer,string phone,Route route,IPAddress destination) {
            var body=new JavaScriptSerializer().Serialize(new {type="lingan-pair-v1",target=Target(phone),
                device=computer,port=route.TcpPort,name=Environment.MachineName});
            byte[] payload=Encoding.UTF8.GetBytes(body);
            using (var socket=new UdpClient(new IPEndPoint(route.Ip,0))) {
                socket.EnableBroadcast=destination.Equals(route.Broadcast);
                socket.Send(payload,payload.Length,new IPEndPoint(destination,Port));
            }
        }
        private void SendPending(object unused) {
            string id; string[] peers,hints;
            lock(gate) {
                if(closed || !enabled || outgoing.Count==0) return;
                var now=DateTime.UtcNow;
                foreach(var key in outgoing.Where(p=>p.Value<=now).Select(p=>p.Key).ToArray()) outgoing.Remove(key);
                peers=outgoing.Keys.ToArray(); id=localId; hints=addresses;
            }
            try {
                foreach(var route in Routes(hints)) foreach(var peer in peers) {
                    lock(gate) {
                        if(closed || !enabled || localId!=id) return;
                        if (!outgoing.ContainsKey(peer)) continue;
                        try {Transmit(id,peer,route,route.Broadcast);} catch(SocketException) {}
                    }
                }
            } catch(NetworkInformationException) { }
        }
        private void Listen(object state) {
            var socket=(UdpClient)state;
            var json=new JavaScriptSerializer{MaxJsonLength=768,RecursionLimit=4};
            while(true) {
                try {
                    IPEndPoint remote=null; byte[] bytes=socket.Receive(ref remote);
                    if(bytes.Length>768 || bytes.Length==0) continue;
                    string id,target; string[] hints;
                    lock(gate) {if(closed || !enabled || receiver!=socket) return; id=localId; target=localTarget; hints=addresses;}
                    var data=json.DeserializeObject(Encoding.UTF8.GetString(bytes)) as Dictionary<string,object>;
                    object kind,to,sender;
                    if(data==null || !data.TryGetValue("type",out kind) || !Object.Equals(kind,"lingan-lookup-v1") ||
                        !data.TryGetValue("target",out to) || !Object.Equals(to,target) || !data.TryGetValue("device",out sender)) continue;
                    string peer=sender as string;
                    if(!IsId(peer) || peer==id) continue;
                    var route=Routes(hints).FirstOrDefault(r=>r.Contains(remote.Address));
                    if(route==null) continue;
                    lock(gate) {
                        if(closed || !enabled || receiver!=socket || id!=localId) return;
                        var now=DateTime.UtcNow;
                        foreach(var stale in replies.Where(p=>p.Value<=now).Select(p=>p.Key).ToArray()) replies.Remove(stale);
                        if(replies.Count>=128 || replies.ContainsKey(remote.Address)) continue;
                        replies[remote.Address]=now.AddSeconds(3);
                        Transmit(id,peer,route,remote.Address);
                    }
                } catch (ObjectDisposedException) {return;}
                catch (SocketException) {lock(gate) if(closed || !enabled || receiver!=socket) return;}
                catch (NetworkInformationException) { }
                catch (ArgumentException) { }
                catch (InvalidOperationException) { }
                catch (FormatException) { }
            }
        }
        public void Dispose() {
            lock(gate) {closed=true; timer.Dispose(); if(receiver!=null) receiver.Close();}
        }
    }
}
