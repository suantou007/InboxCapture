package com.zao.inboxcapture;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.InetAddresses;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Address hints for an explicitly named device. Trust is established later by Syncthing TLS. */
final class SyncLanInvites {
    private static final int PORT = 38473;
    private static final long MAX_AGE = 120_000;
    private static final String ID = "[A-Z2-7]{7}(?:-[A-Z2-7]{7}){7}";
    private static SyncLanInvites current;
    private static boolean screen, service;
    private static String identity = "";

    static final class Invite {
        final String id, name, address;
        final long when = SystemClock.elapsedRealtime();
        Invite(String id, String name, String address) {
            this.id = id; this.name = name; this.address = address;
        }
    }

    private final Context context;
    private final ConnectivityManager connectivity;
    private final LinkedHashMap<String,Invite> invites = new LinkedHashMap<>();
    private final LinkedHashMap<String,Long> dismissed = new LinkedHashMap<>();
    private final ConnectivityManager.NetworkCallback routes = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network n) { attach(n); }
        @Override public void onLost(Network n) {
            synchronized (SyncLanInvites.class) { if (n.equals(network)) detach(); }
        }
    };
    private Network network;
    private DatagramSocket socket;
    private WifiManager.MulticastLock wifiLock;
    private String target = "", local = "";

    private SyncLanInvites(Context c) {
        context = c.getApplicationContext();
        connectivity = context.getSystemService(ConnectivityManager.class);
    }

    static synchronized void open(Context c) {
        screen = true;
        start(c);
    }

    static synchronized void close() {
        screen = false;
        if (!service) stop();
    }

    static synchronized void background(Context c, boolean enabled) {
        service = enabled;
        if (enabled) start(c); else if (!screen) stop();
    }

    static synchronized void identifyDevice(String id) {
        if (!id.matches(ID)) return;
        identity = id;
        if (current != null) current.identify(id);
    }

    private static void start(Context c) {
        if (current != null) return;
        SyncLanInvites next = new SyncLanInvites(c);
        next.identify(identity);
        current = next;
        try {
            next.connectivity.registerNetworkCallback(new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), next.routes);
        } catch (RuntimeException unavailable) { current = null; }
    }

    private static void stop() {
        if (current == null) return;
        SyncLanInvites old = current;
        current = null;
        try { old.connectivity.unregisterNetworkCallback(old.routes); } catch (RuntimeException alreadyGone) {}
        old.detach();
    }

    private void detach() {
        if (socket != null) socket.close();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        socket = null; wifiLock = null; network = null;
        invites.clear(); dismissed.clear();
        SyncLanInvites.class.notifyAll();
    }

    private void attach(Network n) {
        synchronized (SyncLanInvites.class) {
            if (current != this || n.equals(network)) return;
            detach();
            try {
                socket = new DatagramSocket(null);
                socket.setReuseAddress(true);
                socket.setBroadcast(true);
                n.bindSocket(socket);
                socket.bind(new InetSocketAddress(PORT));
                WifiManager manager = context.getSystemService(WifiManager.class);
                if (manager != null) {
                    wifiLock = manager.createMulticastLock("lingan-pair");
                    wifiLock.setReferenceCounted(false);
                    wifiLock.acquire();
                }
                network = n;
                final DatagramSocket receiver = socket;
                new Thread(() -> receive(receiver, n), "lingan-pair-wifi").start();
                SyncLanInvites.class.notifyAll();
            } catch (Exception unavailable) { detach(); }
        }
    }

    private static String digest(String id) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.US_ASCII));
            char[] hex = "0123456789abcdef".toCharArray(), result = new char[64];
            for (int i = 0; i < bytes.length; i++) {
                result[2*i] = hex[(bytes[i] & 255) >>> 4]; result[2*i+1] = hex[bytes[i] & 15];
            }
            return new String(result);
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private void identify(String myId) {
        if (!local.equals(myId) && myId.matches(ID)) { local = myId; target = digest(myId); }
    }

    private static boolean sameNetwork(LinkProperties link, InetAddress address) {
        if (link == null || address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isMulticastAddress()) return false;
        byte[] remote = address.getAddress();
        for (LinkAddress la : link.getLinkAddresses()) {
            byte[] own = la.getAddress().getAddress();
            int bits = la.getPrefixLength();
            if (own.length != remote.length || bits <= 0 || la.getAddress().equals(address)) continue;
            boolean match = true;
            for (int i = 0; i < own.length && bits > 0; i++, bits -= 8) {
                int mask = 0xff << (8 - Math.min(bits,8));
                if (((own[i] ^ remote[i]) & mask & 0xff) != 0) { match = false; break; }
            }
            if (match) return true;
        }
        return false;
    }

    private static InetAddress host(String raw) {
        try {
            String value = new URI(raw.contains("://") ? raw : "tcp://" + raw).getHost();
            if (value == null) return null;
            if (value.startsWith("[")) value = value.substring(1,value.length()-1);
            return InetAddresses.parseNumericAddress(value);
        } catch (Exception invalid) { return null; }
    }

    static boolean isOnWifi(Context c, String raw) {
        InetAddress ip = host(raw);
        if (ip == null) return false;
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities cap = cm.getNetworkCapabilities(n);
            if (cap != null && cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) && sameNetwork(cm.getLinkProperties(n),ip)) return true;
        }
        return false;
    }

    private void receive(DatagramSocket listener, Network n) {
        byte[] bytes = new byte[769];
        while (!listener.isClosed()) {
            DatagramPacket packet = new DatagramPacket(bytes,bytes.length);
            try { listener.receive(packet); } catch (java.io.IOException closed) { return; }
            if (packet.getLength() > 768 || !sameNetwork(connectivity.getLinkProperties(n),packet.getAddress())) continue;
            try {
                JSONObject data = new JSONObject(new String(bytes,0,packet.getLength(),StandardCharsets.UTF_8));
                if (!"lingan-pair-v1".equals(data.optString("type"))) continue;
                String peer = data.optString("device"); int port = data.optInt("port",0);
                String name = data.optString("name","").replaceAll("[\\p{Cntrl}\\p{Cf}]","").trim();
                if (!peer.matches(ID) || port < 1 || port > 65535) continue;
                String addr = SyncPairing.tcpAddress(packet.getAddress().getHostAddress() + ":" + port);
                Invite offer = new Invite(peer, name.substring(0,Math.min(64,name.length())), addr);
                boolean changed;
                synchronized (SyncLanInvites.class) {
                    if (socket != listener || target.isEmpty() || !target.equals(data.optString("target")) || local.equals(peer)) continue;
                    prune();
                    if (dismissed.containsKey(peer)) continue;
                    Invite old = invites.get(peer);
                    if (old == null && invites.size() >= 24) continue;
                    invites.put(peer,offer);
                    changed = old == null || !addr.equals(old.address);
                    SyncLanInvites.class.notifyAll();
                }
                if (changed) fillWaitingAddress(context,offer);
            } catch (Exception invalidOrStopped) { /* Invalid datagrams and closed sockets are ignored. */ }
        }
    }

    // An already accepted ID can learn its direct Wi-Fi address if it has only discovery so far.
    private static void fillWaitingAddress(Context c, Invite offer) throws Exception {
        synchronized (SyncPairing.class) {
            String route = "/rest/config/devices/" + offer.id;
            JSONObject device = new JSONObject(SyncEngine.request(c,"GET",route,null));
            JSONArray old = device.optJSONArray("addresses");
            if (device.optBoolean("paused") || device.optBoolean("autoAcceptFolders")
                    || !device.optString("introducedBy","").isEmpty() || old == null) return;
            for (int i=0;i<old.length();i++) if (!"dynamic".equals(old.optString(i))
                    && !SyncPairing.NO_ROUTE.equals(old.optString(i))) return;
            JSONArray addresses=SyncPairing.routesWithDiscovery(java.util.Collections.singletonList(offer.address),old);
            SyncEngine.request(c,"PATCH",route,new JSONObject().put("addresses",addresses));
        }
    }

    private void prune() {
        long cutoff = SystemClock.elapsedRealtime() - MAX_AGE;
        invites.values().removeIf(invite -> invite.when < cutoff);
        dismissed.values().removeIf(when -> when < cutoff);
    }

    static synchronized List<Invite> list(Context c, String localId) {
        if (current == null) return new ArrayList<>();
        current.identify(localId);
        current.prune();
        return new ArrayList<>(current.invites.values());
    }

    static synchronized Invite find(Context c, String localId, String id) {
        for (Invite invite : list(c,localId)) if (invite.id.equals(id)) return invite;
        return null;
    }

    static synchronized void dismiss(String id) {
        if (current != null && current.invites.remove(id) != null)
            current.dismissed.put(id,SystemClock.elapsedRealtime());
    }

    // The caller already knows this ID and requested a connection. Only its owner needs to reply.
    static synchronized String lookup(Context c, String localId, String peerId) {
        if (current == null || !peerId.matches(ID) || !localId.matches(ID)) return "";
        SyncLanInvites session = current;
        session.identify(localId);
        session.dismissed.remove(peerId);
        long end = SystemClock.elapsedRealtime()+3200;
        try {
            byte[] message = new JSONObject().put("type","lingan-lookup-v1").put("target",digest(peerId))
                    .put("device",localId).toString().getBytes(StandardCharsets.UTF_8);
            while (current == session && SystemClock.elapsedRealtime() < end) {
                Invite invite = find(c,localId,peerId);
                if (invite != null) return invite.address;
                if (session.socket != null) session.query(message);
                SyncLanInvites.class.wait(600);
            }
        } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
        catch (Exception unavailable) { /* The configured ID can wait for an invitation. */ }
        return "";
    }

    private void query(byte[] bytes) throws java.io.IOException {
        LinkProperties links = connectivity.getLinkProperties(network);
        if (links == null) return;
        for (LinkAddress la : links.getLinkAddresses()) {
            int prefix = la.getPrefixLength();
            if (!(la.getAddress() instanceof Inet4Address) || prefix <= 0 || prefix >= 31) continue;
            byte[] ip = la.getAddress().getAddress();
            for (int i=prefix;i<32;i++) ip[i/8] |= (byte)(1 << (7-i%8));
            socket.send(new DatagramPacket(bytes,bytes.length,InetAddress.getByAddress(ip),PORT));
        }
    }
}
