package com.zao.inboxcapture;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Configured devices and per-device folder memberships are owned by Syncthing. */
final class SyncPairing {
    static final String BOTH = "sendreceive", READ = "receiveonly", WRITE = "sendonly";
    static final String NO_ROUTE = "tcp://127.0.0.1:1"; // Placeholder written by earlier LAN-only versions.

    static final class Peer {
        final String id, name;
        final boolean connected, paused;
        boolean confirmed;
        final List<Folder> folders = new ArrayList<>();
        Peer(String id, String name, boolean connected, boolean confirmed, boolean paused) {
            this.id = id; this.name = name; this.connected = connected; this.confirmed = confirmed; this.paused = paused;
        }
    }
    static final class Folder {
        final String id, label, path, mode, problem;
        Folder(JSONObject f, String problem) throws Exception {
            id = f.getString("id"); label = f.optString("label", ""); path = f.getString("path");
            mode = f.getString("type"); this.problem = problem;
        }
    }
    static final class DeviceRequest {
        final String id, name, address;
        DeviceRequest(String id, String name, String address) {
            this.id = id; this.name = name; this.address = address;
        }
    }
    static final class Offer {
        final String peer, id, label;
        final boolean encrypted;
        Offer(String peer, String id, JSONObject offered) {
            this.peer = peer; this.id = id; label = offered.optString("label", "");
            encrypted = offered.optBoolean("receiveEncrypted") || offered.optBoolean("remoteEncrypted");
        }
    }
    static final class State {
        String local, defaultMode;
        final List<Peer> peers = new ArrayList<>();
        final List<DeviceRequest> requests = new ArrayList<>();
        final List<Offer> offers = new ArrayList<>();

        String displayKey() {
            StringBuilder key = new StringBuilder();
            append(key, local, defaultMode);
            for (Peer p : peers) {
                append(key, "peer", p.id, p.name, Boolean.toString(p.connected), Boolean.toString(p.confirmed), Boolean.toString(p.paused));
                for (Folder f : p.folders) append(key, "folder", f.id, f.label, f.path, f.mode, f.problem);
            }
            for (DeviceRequest d : requests) append(key, "request", d.id, d.name);
            for (Offer o : offers) append(key, "offer", o.peer, o.id, o.label, Boolean.toString(o.encrypted));
            return key.toString();
        }
        private static void append(StringBuilder key, String... values) {
            for (String value : values) key.append(value.length()).append(':').append(value);
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("computer_pairing", Context.MODE_PRIVATE);
    }

    static String summary(Context c) {
        SharedPreferences p = prefs(c);
        Set<String> ids = p.getStringSet("peers", null);
        if (ids == null) {
            if (p.getString("peer", "").isEmpty()) return "未配对";
            return p.getBoolean("seen", false) ? "已配对" : "待确认";
        }
        if (ids.isEmpty()) return "未配对";
        if (ids.size() > 1) return ids.size() + " 台电脑";
        return SyncEngine.wasConfirmed(c, ids.iterator().next()) ? "已配对" : "待确认";
    }

    private static JSONObject get(Context c, String route) throws Exception {
        return new JSONObject(SyncEngine.request(c, "GET", "/rest/" + route, null));
    }

    private static JSONArray list(Context c, String route) throws Exception {
        return new JSONArray(SyncEngine.request(c, "GET", "/rest/" + route, null));
    }

    private static void write(Context c, String method, String route, JSONObject value) throws Exception {
        SyncEngine.request(c, method, "/rest/" + route, value);
    }

    private static JSONObject find(JSONArray list, String key, String value) throws Exception {
        if (list != null) for (int i = 0; i < list.length(); i++) {
            JSONObject obj = list.getJSONObject(i);
            if (value.equals(obj.optString(key))) return obj;
        }
        return null;
    }

    private static String deviceName(JSONObject device) {
        String name = device.optString("name", "").trim();
        return name.isEmpty() ? "电脑" : name;
    }

    static synchronized State read(Context c) throws Exception {
        State s = new State();
        s.local = get(c, "system/status").getString("myID");
        SyncEngine.rememberId(c,s.local);
        SharedPreferences p = prefs(c);
        s.defaultMode = p.getString("mode", BOTH);
        JSONObject config = get(c, "config");
        JSONArray devices = config.getJSONArray("devices"), folders = config.getJSONArray("folders");
        JSONObject connections = get(c, "system/connections").getJSONObject("connections");
        Map<String,Peer> peers = new LinkedHashMap<>();
        for (int i = 0; i < devices.length(); i++) {
            JSONObject device = devices.getJSONObject(i);
            String id = device.getString("deviceID");
            if (id.equals(s.local)) continue;
            JSONObject remote = connections.optJSONObject(id);
            boolean paused = device.optBoolean("paused");
            boolean connected = remote != null && remote.optBoolean("connected") && !paused;
            boolean confirmed = SyncEngine.wasConfirmed(c, id) || connected;
            peers.put(id, new Peer(id, deviceName(device), connected, confirmed, paused));
        }
        for (int i = 0; i < folders.length(); i++) {
            JSONObject folder = folders.getJSONObject(i);
            List<Peer> shared = new ArrayList<>();
            JSONArray members = folder.getJSONArray("devices");
            for (int j = 0; j < members.length(); j++) {
                Peer peer = peers.get(members.getJSONObject(j).getString("deviceID"));
                if (peer != null) shared.add(peer);
            }
            if (shared.isEmpty()) continue;
            String problem = "";
            if (folder.optBoolean("paused")) problem = "此文件夹已暂停";
            else {
                try {
                    JSONObject status = get(c, "db/status?folder=" + Uri.encode(folder.getString("id")));
                    if ("error".equals(status.optString("state"))) problem = "请检查目录和存储权限";
                    else if (status.optInt("pullErrors", 0) > 0) problem = "部分文件尚未同步";
                } catch (IOException unavailable) { problem = "等待文件夹状态"; }
            }
            Folder model = new Folder(folder, problem);
            for (Peer peer : shared) {
                peer.folders.add(model);
                peer.confirmed = true;
            }
        }
        s.peers.addAll(peers.values());
        s.peers.sort(Comparator.comparing(peer -> peer.id));
        for (Peer peer : s.peers) peer.folders.sort(Comparator.comparing(folder -> folder.id));

        JSONObject devicesPending = get(c, "cluster/pending/devices");
        Map<String, DeviceRequest> requests = new LinkedHashMap<>();
        Iterator<String> candidates = devicesPending.keys();
        while (candidates.hasNext()) {
            String id = candidates.next();
            if (s.local.equals(id) || peers.containsKey(id)) continue;
            JSONObject pending = devicesPending.getJSONObject(id);
            requests.put(id, new DeviceRequest(id, deviceName(pending), pending.optString("address", "")));
        }
        for (SyncLanInvites.Invite invite : SyncLanInvites.list(c, s.local)) {
            if (!peers.containsKey(invite.id) && !s.local.equals(invite.id))
                requests.put(invite.id, new DeviceRequest(invite.id, invite.name, invite.address));
        }
        s.requests.addAll(requests.values());
        s.requests.sort(Comparator.comparing(request -> request.id));

        JSONObject pendingFolders = get(c, "cluster/pending/folders");
        Iterator<String> ids = pendingFolders.keys();
        while (ids.hasNext()) {
            String id = ids.next();
            JSONObject offeredBy = pendingFolders.getJSONObject(id).getJSONObject("offeredBy");
            Iterator<String> by = offeredBy.keys();
            while (by.hasNext()) {
                String peer = by.next();
                if (!peers.containsKey(peer) || peers.get(peer).paused) continue;
                boolean bound = false;
                for (Folder f : peers.get(peer).folders) if (f.id.equals(id)) { bound = true; break; }
                if (!bound) s.offers.add(new Offer(peer, id, offeredBy.getJSONObject(peer)));
            }
        }
        s.offers.sort(Comparator.comparing((Offer o) -> o.peer).thenComparing(o -> o.id));

        Set<String> savedTrust = p.getStringSet("confirmedPeers", java.util.Collections.emptySet());
        for (Peer peer : s.peers)
            if (peer.confirmed && !savedTrust.contains(peer.id)) SyncEngine.confirm(c, peer.id);
        Set<String> previous = p.getStringSet("peers", null);
        if (previous == null || !previous.equals(peers.keySet())) {
            p.edit().putStringSet("peers", new HashSet<>(peers.keySet())).apply();
        }
        if (!peers.isEmpty() && !SyncService.isConfigured(c)) SyncService.markPaired(c);
        if (peers.isEmpty() && SyncService.isConfigured(c)) SyncService.clearPaired(c);
        return s;
    }

    /** Literal private LAN IPs only. Never resolve names or dial a default/public service. */
    static String tcpAddress(String input) throws IOException {
        String raw = input.trim();
        String host = raw, port = "22000";
        boolean ipv6 = raw.startsWith("[") || raw.indexOf(':') != raw.lastIndexOf(':');
        if (ipv6 && raw.startsWith("[")) {
            int end = raw.indexOf(']');
            if (end <= 1) throw invalidAddress();
            host = raw.substring(1, end);
            if (end + 1 < raw.length()) {
                if (raw.charAt(end + 1) != ':') throw invalidAddress();
                port = raw.substring(end + 2);
            }
        } else if (!ipv6 && raw.contains(":")) {
            int n = raw.indexOf(':');
            host = raw.substring(0, n);
            port = raw.substring(n + 1);
        }
        if (!port.matches("[0-9]{1,5}")) throw invalidAddress();
        int number = Integer.parseInt(port);
        if (number < 1 || number > 65535) throw invalidAddress();
        if (ipv6) {
            if (!host.matches("[0-9a-fA-F:]+") || !host.contains(":")) throw invalidAddress();
            InetAddress parsed;
            try { parsed = InetAddress.getByName(host); } catch (Exception invalid) { throw invalidAddress(); }
            if (!(parsed instanceof Inet6Address) || (parsed.getAddress()[0] & 0xfe) != 0xfc) throw invalidAddress();
            return "tcp://[" + host.toLowerCase(Locale.ROOT) + "]:" + number;
        }
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) throw invalidAddress();
        int[] n = new int[4];
        for (int i = 0; i < 4; i++) {
            if (!parts[i].matches("0|[1-9][0-9]{0,2}")) throw invalidAddress();
            n[i] = Integer.parseInt(parts[i]);
            if (n[i] > 255) throw invalidAddress();
        }
        boolean privateIp = n[0] == 10 || (n[0] == 192 && n[1] == 168)
                || (n[0] == 172 && n[1] >= 16 && n[1] <= 31) || (n[0] == 169 && n[1] == 254);
        if (!privateIp) throw invalidAddress();
        return "tcp://" + host + ":" + number;
    }

    private static IOException invalidAddress() {
        return new IOException("配对信息中的局域网地址无效，请在灵感电脑版重新复制");
    }


    private static String verified(Context c, String input) throws Exception {
        if (input == null || input.isEmpty()) throw new IOException("请填写电脑设备 ID");
        String id = get(c, "svc/deviceid?id=" + Uri.encode(input)).optString("id", "");
        if (id.isEmpty()) throw new IOException("设备 ID 校验失败，请重新复制");
        if (id.equals(get(c, "system/status").getString("myID"))) throw new IOException("请填写电脑的设备 ID");
        return id;
    }

    private static String wifiAddress(Context c, String source) {
        if (source == null) return "";
        try {
            String address = tcpAddress(source.startsWith("tcp://") ? source.substring(6) : source);
            return SyncLanInvites.isOnWifi(c, address) ? address : "";
        } catch (IOException invalid) { return ""; }
    }

    static synchronized String configureDevice(Context c, String input) throws Exception {
        return configureDevice(c,input,null);
    }

    static synchronized void retryDevice(Context c, String expected, String input) throws Exception {
        configureDevice(c,input.trim().isEmpty() ? expected : input,expected);
    }

    private static String configureDevice(Context c, String input, String expected) throws Exception {
        SyncPeerHint hint = SyncPeerHint.parse(input);
        String id = verified(c, hint.id);
        if (expected != null && !expected.equals(id)) throw new IOException("请粘贴这台电脑的配对信息");
        JSONObject device = find(list(c, "config/devices"), "deviceID", id);
        if (expected != null && (device == null || device.optBoolean("paused")))
            throw new IOException("电脑连接已变更，请刷新");
        List<String> addresses = new ArrayList<>(hint.addresses);
        if (addresses.isEmpty() && (expected != null || device == null || !SyncEngine.wasConfirmed(c, id))) {
            String local = get(c, "system/status").getString("myID");
            String fromWifi = SyncLanInvites.lookup(c, local, id);
            if (!fromWifi.isEmpty()) addresses.add(fromWifi);
            try {
                String saved=SyncPeerHint.resolve(c,id);
                if (!saved.isEmpty() && !addresses.contains(saved)) addresses.add(saved);
            } catch (IOException noHint) { /* A complete device ID also works through native discovery. */ }
        }
        register(c, id, "", addresses, device);
        return id;
    }

    private static void register(Context c, String id, String name, List<String> hints, JSONObject device)
            throws Exception {
        JSONObject update = device == null ? get(c, "config/defaults/device") : new JSONObject();
        if (device == null || (!name.isEmpty() && device.optString("name", "").trim().isEmpty()))
            update.put("name", name);
        update.put("autoAcceptFolders", false).put("introducer", false);
        if (device == null) update.put("paused",false);
        update.put("addresses",routesWithDiscovery(hints,device==null ? null : device.optJSONArray("addresses")))
                .put("allowedNetworks", new JSONArray());
        if (device == null) write(c, "POST", "config/devices", update.put("deviceID", id));
        else write(c, "PATCH", "config/devices/" + Uri.encode(id), update);
        SharedPreferences p = prefs(c);
        Set<String> ids = new HashSet<>(p.getStringSet("peers", java.util.Collections.emptySet()));
        ids.add(id);
        p.edit().putStringSet("peers", ids).apply();
        SyncService.markPaired(c);
        SyncService.refreshTransport(c);
    }

    static JSONArray routesWithDiscovery(List<String> hints, JSONArray previous) {
        java.util.LinkedHashSet<String> routes=new java.util.LinkedHashSet<>(hints);
        if (previous!=null) for(int i=0;i<previous.length();i++) {
            String route=previous.optString(i);
            if (!route.isEmpty()) routes.add(route);
        }
        routes.remove(NO_ROUTE);
        routes.remove("dynamic");
        routes.add("dynamic");
        return new JSONArray(routes);
    }

    static synchronized void acceptDevice(Context c, String deviceId) throws Exception {
        String id = verified(c, deviceId);
        State state = read(c);
        for (Peer p : state.peers) if (p.id.equals(id)) return;
        for (DeviceRequest request : state.requests) {
            if (!request.id.equals(id)) continue;
            String local = state.local;
            SyncLanInvites.Invite invite = SyncLanInvites.find(c, local, id);
            // A native pending address can be a relay or an ephemeral source port.
            // Only the targeted LAN invitation advertises an actual listening endpoint.
            List<String> hints = new ArrayList<>();
            if (invite != null && !wifiAddress(c, invite.address).isEmpty()) hints.add(invite.address);
            register(c, id, request.name, hints, null);
            SyncLanInvites.dismiss(id);
            return;
        }
        throw new IOException("配对申请已失效，请在电脑重新发送");
    }

    static synchronized void setDevicePaused(Context c, String id, boolean paused) throws Exception {
        String peer = verified(c,id);
        String route = "config/devices/" + Uri.encode(peer);
        JSONObject device = get(c,route);
        if (!peer.equals(device.optString("deviceID"))) throw new IOException("电脑连接已变更，请刷新");
        if (device.optBoolean("paused") != paused) {
            write(c,"PATCH",route,new JSONObject().put("paused",paused));
            SyncService.refreshTransport(c);
        }
    }

    static synchronized void dismissDevice(Context c, String deviceId) throws Exception {
        String id = verified(c, deviceId);
        write(c, "DELETE", "cluster/pending/devices?device=" + Uri.encode(id), null);
        SyncLanInvites.dismiss(id);
    }

    private static void checkMode(String mode) throws IOException {
        if (!BOTH.equals(mode) && !READ.equals(mode) && !WRITE.equals(mode)) throw new IOException("同步方式无效");
    }

    private static boolean overlaps(File a, File b) {
        return a.toPath().startsWith(b.toPath()) || b.toPath().startsWith(a.toPath());
    }

    static synchronized void accept(Context c, String peer, String folderId, String mode, String destinationUri)
            throws Exception {
        checkMode(mode);
        if (folderId == null || folderId.isEmpty()) throw new IOException("请选择要接受的文件夹");
        State state = read(c);
        boolean known = false;
        for (Peer candidate : state.peers) if (candidate.id.equals(peer)) known = true;
        if (!known) throw new IOException("请先确认电脑配对");
        File directory = SyncStorage.authorizedPath(c, destinationUri).getCanonicalFile();

        JSONArray folders = list(c, "config/folders");
        JSONObject folder = null;
        for (int i = 0; i < folders.length(); i++) {
            JSONObject other = folders.getJSONObject(i);
            File path = new File(other.getString("path")).getCanonicalFile();
            if (folderId.equals(other.getString("id"))) {
                if (!directory.equals(path)) throw new IOException("这个共享已使用其他手机目录，请选择原目录");
                if (!mode.equals(other.getString("type"))) throw new IOException("这个共享已使用其他同步方式，请选择相同方式");
                folder = other;
            } else if (overlaps(directory, path)) {
                throw new IOException("目录已被其他共享使用，请选择独立的文件夹");
            }
        }
        JSONArray devices = folder == null ? new JSONArray().put(new JSONObject().put("deviceID", state.local))
                : folder.getJSONArray("devices");
        if (find(devices, "deviceID", peer) != null) return;
        Offer offer = null;
        for (Offer candidate : state.offers)
            if (candidate.id.equals(folderId) && candidate.peer.equals(peer)) offer = candidate;
        if (offer == null) throw new IOException("共享申请已失效，请从电脑重新共享");
        if (offer.encrypted) throw new IOException("请从电脑共享普通文件夹");
        devices.put(new JSONObject().put("deviceID", peer));
        if (folder == null) {
            folder = get(c, "config/defaults/folder");
            folder.put("id", folderId).put("label", offer.label.isEmpty() ? directory.getName() : offer.label)
                    .put("path", directory.getPath()).put("type", mode).put("paused", false)
                    .put("ignorePerms", true).put("fsWatcherEnabled", true).put("devices", devices);
            write(c, "POST", "config/folders", folder);
        } else {
            write(c, "PATCH", "config/folders/" + Uri.encode(folderId), new JSONObject().put("devices", devices));
        }
        SyncEngine.confirm(c, peer);
        SyncService.refreshTransport(c);
    }

    static synchronized void dismissOffer(Context c, String peer, String folderId) throws Exception {
        if (folderId == null || folderId.isEmpty()) throw new IOException("请选择共享申请");
        String id = verified(c, peer);
        write(c, "DELETE", "cluster/pending/folders?folder=" + Uri.encode(folderId) + "&device=" + Uri.encode(id), null);
    }

    static synchronized void disconnect(Context c, String peer, String folderId) throws Exception {
        String id = verified(c, peer);
        JSONObject config = get(c, "config");
        JSONArray folders = config.getJSONArray("folders");
        if (folderId != null && !folderId.isEmpty()) {
            JSONObject folder = find(folders, "id", folderId);
            if (folder == null) return;
            JSONArray members = folder.getJSONArray("devices");
            if (find(members, "deviceID", id) == null) return;
            JSONArray retained = new JSONArray();
            String local = get(c, "system/status").getString("myID");
            boolean otherRemote = false;
            for (int i = 0; i < members.length(); i++) {
                JSONObject member = members.getJSONObject(i);
                String memberId = member.getString("deviceID");
                if (id.equals(memberId)) continue;
                retained.put(member);
                if (!local.equals(memberId)) otherRemote = true;
            }
            String route = "config/folders/" + Uri.encode(folderId);
            if (otherRemote) write(c, "PATCH", route, new JSONObject().put("devices", retained));
            else write(c, "DELETE", route, null);
            return;
        }
        for (int i = 0; i < folders.length(); i++) {
            if (find(folders.getJSONObject(i).getJSONArray("devices"), "deviceID", id) != null)
                throw new IOException("请先解除这台电脑的文件夹共享");
        }
        if (find(config.getJSONArray("devices"), "deviceID", id) != null)
            write(c, "DELETE", "config/devices/" + Uri.encode(id), null);
        SyncEngine.forget(c, id);
        SharedPreferences p = prefs(c);
        SharedPreferences.Editor edit = p.edit();
        if (id.equals(p.getString("peer", ""))) edit.remove("peer").remove("seen");
        Set<String> remaining = new HashSet<>(p.getStringSet("peers", java.util.Collections.emptySet()));
        remaining.remove(id);
        edit.putStringSet("peers", remaining).apply();
        if (remaining.isEmpty()) SyncService.clearPaired(c);
        SyncService.refreshTransport(c);
    }

    static synchronized void setMode(Context c, String peer, String folderId, String mode) throws Exception {
        checkMode(mode);
        if (folderId == null || folderId.isEmpty()) throw new IOException("请先选择已共享的文件夹");
        JSONObject folder = get(c, "config/folders/" + Uri.encode(folderId));
        JSONArray members = folder.getJSONArray("devices");
        String local = get(c, "system/status").getString("myID");
        if (local.equals(peer) || find(members, "deviceID", peer) == null) throw new IOException("共享关系已变化，请刷新");
        if (mode.equals(folder.getString("type"))) return;
        for (int i = 0; i < members.length(); i++) {
            String id = members.getJSONObject(i).getString("deviceID");
            if (!id.equals(local) && !id.equals(peer)) throw new IOException("此文件夹与多台电脑共享，无法单独修改方向");
        }
        write(c, "PATCH", "config/folders/" + Uri.encode(folderId), new JSONObject().put("type", mode));
    }

    private SyncPairing() {}
}
