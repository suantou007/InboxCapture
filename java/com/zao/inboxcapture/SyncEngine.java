package com.zao.inboxcapture;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

/** Owns the app-private Syncthing process. Only the service starts and stops it. */
final class SyncEngine {
    private static Process child;
    private static Set<String> activePeers = Collections.emptySet();
    private static final Object trustLock = new Object();
    private static volatile String apiKey = "";
    private static volatile String failure = "";

    private SyncEngine() {}

    static String failure() { return failure; }
    static String deviceId(Context context) { return pairing(context).getString("localID",""); }
    static void rememberId(Context context, String id) {
        if (!id.isEmpty() && !id.equals(deviceId(context))) pairing(context).edit().putString("localID",id).apply();
    }
    static void setStartDenied() { failure = "系统暂未允许启动同步，请重新打开连接电脑"; }

    private static File home(Context context) {
        return new File(context.getNoBackupFilesDir(), "sync");
    }

    private static File socket(Context context) {
        return new File(home(context), "api.sock");
    }

    private static SharedPreferences pairing(Context context) {
        return context.getSharedPreferences("computer_pairing", Context.MODE_PRIVATE);
    }

    private static Set<String> confirmed(Context context) {
        synchronized (trustLock) {
            SharedPreferences p = pairing(context);
            Set<String> peers = new HashSet<>(p.getStringSet("confirmedPeers", Collections.emptySet()));
            String old = p.getString("confirmedPeer", "");
            if (!old.isEmpty()) peers.add(old);
            old = p.getString("peer", "");
            if (!old.isEmpty() && p.getBoolean("seen",false)) peers.add(old);
            return peers;
        }
    }

    static boolean wasConfirmed(Context context, String peer) { return confirmed(context).contains(peer); }

    static void confirm(Context context, String peer) {
        if (peer == null || peer.isEmpty()) return;
        synchronized (trustLock) {
            Set<String> peers = confirmed(context);
            peers.add(peer);
            pairing(context).edit().putStringSet("confirmedPeers",peers).apply();
        }
    }

    static void forget(Context context, String peer) {
        synchronized (trustLock) {
            SharedPreferences p = pairing(context);
            Set<String> peers = confirmed(context);
            peers.remove(peer);
            SharedPreferences.Editor edit = p.edit().putStringSet("confirmedPeers",peers);
            if (peer.equals(p.getString("confirmedPeer",""))) edit.remove("confirmedPeer");
            if (peer.equals(p.getString("peer",""))) edit.remove("peer").remove("seen");
            edit.apply();
        }
    }

    private static void rememberConnections(Context c) {
        try {
            JSONObject links = new JSONObject(request(c,"GET","/rest/system/connections",null)).getJSONObject("connections");
            Set<String> known = confirmed(c);
            for (String id : activePeers) {
                JSONObject link=links.optJSONObject(id);
                if (link!=null && link.optBoolean("connected") && !known.contains(id)) confirm(c,id);
            }
        } catch (Exception unavailable) { /* Recheck after the local engine is ready. */ }
    }

    private static boolean updateRoutes(Context c) {
        try {
            JSONObject cfg = new JSONObject(request(c,"GET","/rest/config",null));
            Set<String> requested = new HashSet<>(), ignored = new HashSet<>();
            JSONArray devices=cfg.getJSONArray("devices"), excluded=cfg.optJSONArray("remoteIgnoredDevices");
            if (excluded!=null) for(int i=0;i<excluded.length();i++) ignored.add(excluded.getJSONObject(i).optString("deviceID"));
            String self=deviceId(c);
            if (self.isEmpty()) return true;
            for (int i=0;i<devices.length();i++) {
                JSONObject device=devices.getJSONObject(i);
                String id=device.getString("deviceID");
                if (self.equals(id) || ignored.contains(id) || device.optBoolean("paused")
                        || device.optBoolean("autoAcceptFolders") || !device.optString("introducedBy","").isEmpty()) continue;
                requested.add(id);
                if (activePeers.isEmpty() || activePeers.contains(id)) continue;
                JSONArray current=device.getJSONArray("addresses");
                JSONArray next=SyncPairing.routesWithDiscovery(Collections.emptyList(),current);
                JSONArray limits=device.optJSONArray("allowedNetworks");
                if (!next.toString().equals(current.toString()) || limits!=null && limits.length()!=0)
                    request(c,"PATCH","/rest/config/devices/"+id,new JSONObject().put("addresses",next).put("allowedNetworks",new JSONArray()));
            }
            if (requested.isEmpty()!=activePeers.isEmpty()) return false;
            activePeers=requested;
            return true;
        } catch (Exception unavailable) { return true; } // A temporary REST failure does not restart active transfers.
    }

    // Used by pairing callbacks and by the foreground service's periodic supervision.
    static synchronized void pairingChanged(Context context) {
        if (child != null && child.isAlive()) ensureStarted(context);
    }

    static synchronized void routeChanged(Context context) {
        if (child == null || !child.isAlive()) return;
        if (activePeers.isEmpty()) return;
        // An old TCP/relay stream may still look connected long after Android moved the
        // default route. Recreate both peer and discovery sockets on the new network.
        stop(context);
        ensureStarted(context);
    }

    // Called on the service's single worker. generate never listens on the network.
    static synchronized void ensureStarted(Context context) {
        if (child != null && child.isAlive()) {
            rememberConnections(context);
            if (updateRoutes(context)) return;
            stop(context);
        }
        child = null;
        try {
            File dir = home(context);
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建同步配置目录");
            File executable = new File(context.getApplicationInfo().nativeLibraryDir, "libsyncthing.so");
            if (!executable.canExecute()) throw new IOException("此设备无法运行安装包中的同步引擎");
            File config = new File(dir, "config.xml");
            if (!config.isFile()) {
                byte[] secret = new byte[32];
                new SecureRandom().nextBytes(secret);
                String password = Base64.encodeToString(secret, Base64.NO_WRAP | Base64.URL_SAFE);
                Process generate = command(context, executable, dir, "generate", "--gui-user=lingan",
                        "--gui-password=-", "--no-port-probing").start();
                try {
                    try (OutputStream input = generate.getOutputStream()) {
                        input.write((password + "\n").getBytes(StandardCharsets.US_ASCII));
                    }
                    if (!generate.waitFor(25, TimeUnit.SECONDS) || generate.exitValue() != 0)
                        throw new IOException("同步引擎初始化失败");
                } finally {
                    if (generate.isAlive()) generate.destroyForcibly();
                }
            }
            Document doc = readConfig(config);
            Element gui = section(doc.getDocumentElement(), "gui");
            apiKey = value(gui, "apikey");
            if (apiKey.isEmpty() || value(gui, "password").isEmpty() || value(gui, "user").isEmpty())
                throw new IOException("同步引擎的本机身份配置不完整");

            // A child surviving Java process recreation has lost its Wi-Fi socket owner.
            // Restart it with this service's new endpoint, including after an app upgrade.
            if (socket(context).exists()) {
                boolean running = false;
                try {
                    request(context, "GET", "/rest/system/ping", null);
                    running = true;
                } catch (IOException unavailable) {
                    // Go replaces stale Unix socket files when the listener starts.
                }
                if (running) {
                    request(context, "POST", "/rest/system/shutdown", null);
                    for (int i = 0; i < 50; i++) {
                        Thread.sleep(100);
                        try { request(context, "GET", "/rest/system/ping", null); }
                        catch (IOException stopped) { running = false; break; }
                    }
                    if (running) throw new IOException("正在关闭上次的同步连接");
                    doc = readConfig(config);
                }
            }
            // Upgrade the legacy single-peer configuration even when the old trust preference was lost.
            String legacy = pairing(context).getString("peer","");
            if (!legacy.isEmpty() && sharesFolder(doc.getDocumentElement(),legacy)) confirm(context,legacy);
            String local = readDeviceId(context,executable,dir);
            SharedPreferences legacySwitch = context.getSharedPreferences("sync_service", Context.MODE_PRIVATE);
            if (!legacySwitch.getBoolean("enabled",true))
                migratePausedDevices(doc,local);
            Set<String> requested=registeredPeers(doc,local);
            configure(doc, config, socket(context).getAbsolutePath(), requested);
            if (legacySwitch.contains("enabled") && !legacySwitch.edit().remove("enabled").commit())
                throw new IOException("暂时无法保存电脑连接设置，请重试");
            ProcessBuilder serve = command(context, executable, dir, "serve", "--no-browser",
                    "--no-upgrade", "--no-restart");
            // Run the server itself, so Service.onDestroy can stop the actual child.
            serve.environment().put("STMONITORED", "yes");
            for (String key : new String[]{"ALL_PROXY", "all_proxy", "ALL_PROXY_NO_FALLBACK"})
                serve.environment().remove(key);
            child = serve.start();
            activePeers = requested;
            child.getOutputStream().close();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < deadline) {
                if (!child.isAlive()) throw new IOException("同步引擎启动失败（" + child.exitValue() + "）");
                try {
                    JSONObject status = new JSONObject(request(context,"GET","/rest/system/status",null));
                    String id = status.getString("myID");
                    rememberId(context,id);
                    SyncLanInvites.identifyDevice(id);
                    failure = "";
                    return;
                } catch (IOException unavailable) {
                    Thread.sleep(100);
                }
            }
            throw new IOException("同步引擎启动超时");
        } catch (Exception error) {
            failure = error instanceof IOException && error.getMessage() != null
                    ? error.getMessage() : "同步引擎初始化失败";
            if (child != null && child.isAlive()) child.destroy();
        }
    }

    private static ProcessBuilder command(Context context, File executable, File dir,
                                          String action, String... arguments) {
        List<String> command = new ArrayList<>(Arrays.asList(executable.getPath(), action, "--home=" + dir));
        command.addAll(Arrays.asList(arguments));
        ProcessBuilder process = new ProcessBuilder(command).directory(dir).redirectErrorStream(true);
        process.redirectOutput(new File("/dev/null"));
        process.environment().put("HOME", dir.getPath());
        process.environment().put("TMPDIR", context.getCacheDir().getPath());
        process.environment().put("STNOUPGRADE", "1");
        return process;
    }

    // Read the native certificate's ID, including for an old installation without a cached ID.
    private static String readDeviceId(Context context, File executable, File dir) throws Exception {
        Process p = command(context,executable,dir,"device-id").redirectOutput(ProcessBuilder.Redirect.PIPE).start();
        try (java.io.BufferedReader lines = new java.io.BufferedReader(new java.io.InputStreamReader(
                p.getInputStream(), StandardCharsets.UTF_8))) {
            if (p.waitFor(8,TimeUnit.SECONDS) && p.exitValue() == 0) {
                for (String line; (line = lines.readLine()) != null; )
                    if (line.trim().matches("[A-Z2-7]{7}(?:-[A-Z2-7]{7}){7}")) return line.trim();
            }
            throw new IOException("暂时无法读取本手机设备 ID，请重试");
        } finally {
            if (p.isAlive()) p.destroyForcibly();
        }
    }

    // v0.22 had one master switch. Preserve its off state before serve opens any sockets.
    private static void migratePausedDevices(Document doc, String local) {
        for (Node n = doc.getDocumentElement().getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element) || !"device".equals(n.getNodeName())) continue;
            Element peer = (Element)n;
            if (!local.equals(peer.getAttribute("id"))) section(peer,"paused").setTextContent("true");
        }
    }

    private static Document readConfig(File file) throws Exception {
        byte[] xml = Files.readAllBytes(file.toPath());
        if (new String(xml, StandardCharsets.UTF_8).contains("<!DOCTYPE"))
            throw new IOException("同步配置格式无效");
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
    }

    private static Element section(Element parent, String tag) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element && tag.equals(node.getNodeName())) return (Element) node;
        }
        Element result = parent.getOwnerDocument().createElement(tag);
        parent.appendChild(result);
        return result;
    }

    private static String value(Element parent, String tag) { return section(parent, tag).getTextContent().trim(); }

    private static void removeChildren(Element parent, String tag) {
        for (Node node = parent.getLastChild(); node != null;) {
            Node previous = node.getPreviousSibling();
            if (tag.equals(node.getNodeName())) parent.removeChild(node);
            node = previous;
        }
    }

    private static boolean sharesFolder(Element root, String peer) {
        for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element) || !"folder".equals(n.getNodeName())) continue;
            for (Node d = n.getFirstChild(); d != null; d = d.getNextSibling())
                if (d instanceof Element && "device".equals(d.getNodeName()) &&
                        peer.equals(((Element) d).getAttribute("id"))) return true;
        }
        return false;
    }

    static Set<String> registeredPeers(Document doc,String localId) {
        Set<String> ids=new HashSet<>(), ignored=new HashSet<>();
        for(Node n=doc.getDocumentElement().getFirstChild();n!=null;n=n.getNextSibling()) {
            if (!(n instanceof Element)) continue;
            Element e=(Element)n;
            String id=e.getAttribute("id");
            if ("remoteIgnoredDevice".equals(e.getTagName())) ignored.add(id);
            if (!"device".equals(e.getTagName()) || id.isEmpty() || localId.equals(id) || !e.getAttribute("introducedBy").isEmpty()) continue;
            boolean enabled=true;
            for (Node child=e.getFirstChild();child!=null;child=child.getNextSibling())
                if (("paused".equals(child.getNodeName()) || "autoAcceptFolders".equals(child.getNodeName()))
                        && Boolean.parseBoolean(child.getTextContent().trim())) enabled=false;
            if(enabled)ids.add(id);
        }
        ids.removeAll(ignored);
        return ids;
    }

    // Runs before serve, including upgrades from versions that required a first LAN handshake.
    static boolean configure(Document doc, File file, String socketPath, Set<String> requested) throws Exception {
        Element root = doc.getDocumentElement();
        Element gui = section(root, "gui");
        if (!value(gui, "address").startsWith("/")) {
            // A newly generated profile may contain Syncthing's stock "default" folder.
            for (Node node = root.getLastChild(); node != null;) {
                Node previous = node.getPreviousSibling();
                if (node instanceof Element && "folder".equals(node.getNodeName()) &&
                        "default".equals(((Element) node).getAttribute("id"))) root.removeChild(node);
                node = previous;
            }
        }
        gui.setAttribute("enabled", "true");
        gui.setAttribute("tls", "false");
        section(gui, "address").setTextContent(socketPath);
        section(gui, "unixSocketPermissions").setTextContent("0600");
        boolean remote = false;
        for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element) || !"device".equals(n.getNodeName())) continue;
            Element paired = (Element)n;
            if (!requested.contains(paired.getAttribute("id"))) continue;
            remote = true;
            removeChildren(paired,"allowedNetwork");
            for (Node addr=paired.getLastChild();addr!=null;) {
                Node previous=addr.getPreviousSibling();
                if ("address".equals(addr.getNodeName()) && ("dynamic".equals(addr.getTextContent().trim())
                        || SyncPairing.NO_ROUTE.equals(addr.getTextContent().trim()))) paired.removeChild(addr);
                addr=previous;
            }
            paired.appendChild(doc.createElement("address")).setTextContent("dynamic");
        }
        Element options = section(root, "options");
        for (String key : new String[]{"localAnnounceEnabled",
                "natEnabled", "startBrowser", "announceLANAddresses", "crashReportingEnabled"}) {
            section(options, key).setTextContent("false");
        }
        section(options, "globalAnnounceEnabled").setTextContent(Boolean.toString(remote));
        section(options, "relaysEnabled").setTextContent(Boolean.toString(remote));
        removeChildren(options, "globalAnnounceServer");
        section(options, "globalAnnounceServer").setTextContent("default");
        section(options, "urAccepted").setTextContent("-1");
        section(options, "autoUpgradeIntervalH").setTextContent("0");
        section(options, "reconnectionIntervalS").setTextContent("15");
        removeChildren(options, "listenAddress");
        // A relay-pool listener is an OUTBOUND registration; never create public TCP/QUIC listeners.
        section(options, "listenAddress").setTextContent(remote
                ? "dynamic+https://relays.syncthing.net/endpoint" : "tcp://127.0.0.1:0");

        File temporary = File.createTempFile("sync-config-", ".xml", file.getParentFile());
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                TransformerFactory.newInstance().newTransformer().transform(new DOMSource(doc), new StreamResult(output));
                output.getFD().sync();
            }
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            temporary.delete();
        }
        return remote;
    }

    static synchronized void stop(Context context) {
        try {
            // A previous app process can leave its private native child alive while Java has no handle.
            if (apiKey.isEmpty() && socket(context).exists()) {
                Document config = readConfig(new File(home(context),"config.xml"));
                apiKey = value(section(config.getDocumentElement(),"gui"),"apikey");
            }
            if (!apiKey.isEmpty()) exchange(context, "POST", "/rest/system/shutdown", null);
        } catch (Exception ignored) {}
        if (child != null) {
            try {
                if (!child.waitFor(3, TimeUnit.SECONDS)) {
                    child.destroy();
                    if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly();
                }
            } catch (InterruptedException interrupted) {
                child.destroy();
                Thread.currentThread().interrupt();
            }
            child = null;
        }
        apiKey = "";
        activePeers = Collections.emptySet();
        failure = "";
    }

    // No TCP GUI: the filesystem socket and its containing directory are app-private.
    static String request(Context context, String method, String path, JSONObject json) throws IOException {
        try {
            return exchange(context, method, path, json);
        } catch (IOException first) {
            // A disconnected/restarting local engine can close the socket between connect and read.
            // Only replay idempotent reads, and never retry a response that carried an HTTP error.
            if (!"GET".equals(method) || first instanceof RestFailure || apiKey.isEmpty()) throw first;
            try { Thread.sleep(120); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw first;
            }
            return exchange(context, method, path, null);
        }
    }

    private static String exchange(Context context, String method, String path, JSONObject json) throws IOException {
        String token = apiKey;
        if (token.isEmpty()) throw new IOException("同步引擎正在启动");
        if (!method.matches("GET|POST|PATCH|PUT|DELETE") || !path.startsWith("/rest/") ||
                !path.matches("[!-~]+")) throw new IOException("无效的同步请求");
        byte[] body = json == null ? new byte[0] : json.toString().getBytes(StandardCharsets.UTF_8);
        try (LocalSocket local = new LocalSocket()) {
            local.connect(new LocalSocketAddress(socket(context).getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
            local.setSoTimeout(5000);
            writeRequest(local.getOutputStream(),method,path,token,body);
            return response(new BufferedInputStream(local.getInputStream()));
        }
    }

    static void writeRequest(OutputStream out, String method, String path, String token, byte[] body) throws IOException {
        String headers = method + " " + path + " HTTP/1.0\r\nHost: localhost\r\nX-API-Key: " + token +
                "\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\n\r\n";
        byte[] message = headers.getBytes(StandardCharsets.US_ASCII);
        if (body.length > 0) {
            int offset = message.length;
            message = Arrays.copyOf(message,offset + body.length);
            System.arraycopy(body,0,message,offset,body.length);
        }
        // LocalSocket's unbuffered stream submits the complete frame before a fast peer can close.
        out.write(message);
    }

    private static final class RestFailure extends IOException {
        RestFailure(String status) { super("同步引擎请求失败（" + status + "）"); }
    }

    static String response(InputStream in) throws IOException {
        ByteArrayOutputStream header = new ByteArrayOutputStream(256);
        int end = 0;
        while (end != 0x0D0A0D0A) {
            int next = in.read();
            if (next < 0 || header.size() > 32768) throw new IOException("同步引擎响应不完整");
            end = (end << 8) | next;
            header.write(next);
        }
        String[] lines = header.toString("US-ASCII").split("\r\n");
        if (lines.length == 0) throw new IOException("同步引擎响应格式无效");
        String[] status = lines[0].split(" ",3);
        if (status.length < 2 || !("HTTP/1.0".equals(status[0]) || "HTTP/1.1".equals(status[0])) ||
                !status[1].matches("[1-5][0-9]{2}")) throw new IOException("同步引擎响应格式无效");
        if (status[1].charAt(0) != '2') throw new RestFailure(status[1]);
        if ("204".equals(status[1]) || "205".equals(status[1])) return "";
        final int limit = 4 * 1024 * 1024;
        int remaining = -1;
        for (int i = 1; i < lines.length; i++) {
            int split = lines[i].indexOf(':');
            if (split < 1) throw new IOException("同步引擎响应格式无效");
            String field = lines[i].substring(0,split);
            String value = lines[i].substring(split+1).trim();
            if ("Content-Length".equalsIgnoreCase(field)) {
                if (!value.matches("[0-9]+")) throw new IOException("同步引擎响应长度无效");
                long count;
                try { count = Long.parseLong(value); }
                catch (NumberFormatException tooLarge) { throw new IOException("同步引擎响应过大"); }
                if (count > limit) throw new IOException("同步引擎响应过大");
                if (remaining >= 0 && remaining != count) throw new IOException("同步引擎响应长度不一致");
                remaining = (int)count;
            } else if ("Transfer-Encoding".equalsIgnoreCase(field) && !"identity".equalsIgnoreCase(value)) {
                throw new IOException("同步引擎响应编码无效");
            }
        }
        if (remaining < 0 && !"HTTP/1.0".equals(status[0])) throw new IOException("同步引擎响应缺少长度");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (remaining != 0) {
            int count = in.read(buffer,0,remaining < 0 ? buffer.length : Math.min(remaining,buffer.length));
            if (count < 0) {
                if (remaining > 0) throw new IOException("同步引擎响应不完整");
                break;
            }
            if (bytes.size() + count > limit) throw new IOException("同步引擎响应过大");
            bytes.write(buffer, 0, count);
            if (remaining > 0) remaining -= count;
        }
        return bytes.toString("UTF-8");
    }
}
