package com.zao.inboxcapture;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** A private connection hint for one device. Syncthing authenticates the pasted ID over TLS. */
final class SyncPeerHint {
    private static final String NAME = "syncthing-peer.json";
    final String id;
    final List<String> addresses;

    private SyncPeerHint(String id, List<String> addresses) {
        this.id = id;
        this.addresses = addresses;
    }

    static SyncPeerHint parse(String input) throws IOException {
        String text = input.trim();
        if (text.length() > 2048) throw invalidHint();
        List<String> addresses = new ArrayList<>();
        String id;
        if (text.regionMatches(true, 0, "lingan:", 0, 7)) {
            try {
                URI uri = new URI(text);
                if (!"pair".equalsIgnoreCase(uri.getRawAuthority()) || !"".equals(uri.getRawPath())
                        || uri.getRawQuery() == null || uri.getRawFragment() != null) throw invalidHint();
                id = null;
                for (String param : uri.getRawQuery().split("&", -1)) {
                    int separator = param.indexOf('=');
                    if (separator < 1) throw invalidHint();
                    String name = param.substring(0, separator);
                    String value = URLDecoder.decode(param.substring(separator + 1), "UTF-8");
                    if ("id".equals(name) && id == null) {
                        id = value;
                    } else if ("address".equals(name)) {
                        String address = SyncPairing.tcpAddress(value);
                        if (!addresses.contains(address)) addresses.add(address);
                        if (addresses.size() > 16) throw invalidHint();
                    } else throw invalidHint();
                }
                if (addresses.isEmpty()) throw invalidHint();
            } catch (URISyntaxException | IllegalArgumentException invalid) {
                throw invalidHint();
            }
        } else {
            id = text.replaceAll("\\s+", "");
        }
        if (id == null || id.length() > 100 || !id.matches("[-A-Za-z0-9]+")) throw invalidHint();
        return new SyncPeerHint(id, addresses);
    }

    private static IOException invalidHint() {
        return new IOException("请在灵感电脑版复制配对信息，再完整粘贴");
    }

    static String fromRelease(Context context, String peer) {
        String saved = Prefs.treeUri(context);
        if (saved.isEmpty()) return "";
        ContentResolver resolver = context.getContentResolver();
        Uri tree = Uri.parse(saved);
        try {
            String release = LocalUpdateInstaller.findReleaseDirectory(resolver, tree);
            if (release == null) return "";
            try (Cursor files = LocalUpdateInstaller.listChildren(resolver, tree, release)) {
                while (files.moveToNext()) {
                    String name = files.getString(1);
                    if (!NAME.equals(name) && !("syncthing-peer-" + peer + ".json").equals(name)) continue;
                    Uri hint = DocumentsContract.buildDocumentUriUsingTree(tree, files.getString(0));
                    try (InputStream input = resolver.openInputStream(hint)) {
                        String address = read(input, peer);
                        if (!address.isEmpty()) return address;
                    } catch (IOException | JSONException invalid) { /* Continue with other hints. */ }
                }
            }
        } catch (IOException | RuntimeException unavailable) {
            // The folder can be unavailable or mid-sync. Retain any known working route.
        }
        return "";
    }

    static String resolve(Context context, String peer) throws IOException {
        String address = fromRelease(context, peer);
        if (!address.isEmpty()) return address;
        try (InputStream input = context.getAssets().open(NAME)) {
            address = read(input, peer);
        } catch (IOException | JSONException unavailable) {
            // A generic build has no computer-specific asset.
        }
        if (address.isEmpty()) throw new IOException("首次连接请在灵感电脑版点击「复制配对信息」，再粘贴到这里");
        return address;
    }

    private static String read(InputStream input, String peer) throws IOException, JSONException {
        if (input == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[512];
        int n;
        while ((n = input.read(buf)) != -1) {
            if (out.size() + n > 4096) return "";
            out.write(buf, 0, n);
        }
        JSONObject hint = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        if (!peer.equals(hint.optString("id"))) return "";
        return SyncPairing.tcpAddress(hint.getString("address"));
    }

}
