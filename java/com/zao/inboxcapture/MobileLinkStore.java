package com.zao.inboxcapture;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Presentation-only data. Creating or editing a draft never changes the engine configuration. */
final class MobileLinkStore {
    static final class Draft {
        String id = UUID.randomUUID().toString(), title = "", input = "", peer = "", uri = "";
        String mode = SyncPairing.BOTH;
        boolean useCapture;
    }

    final List<Draft> drafts = new ArrayList<>();
    private final SharedPreferences prefs;

    MobileLinkStore(Context context) {
        prefs = context.getSharedPreferences("mobile_sync_links", Context.MODE_PRIVATE);
        try {
            JSONArray array = new JSONArray(prefs.getString("drafts", "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject data = array.getJSONObject(i);
                Draft d = new Draft();
                d.id = data.getString("id");
                d.title = data.optString("title");
                d.input = data.optString("input");
                d.peer = data.optString("peer");
                d.uri = data.optString("uri");
                d.useCapture = data.optBoolean("capture");
                d.mode = data.optString("mode", SyncPairing.BOTH);
                drafts.add(d);
            }
        } catch (JSONException ignored) {}
    }

    Draft find(String id) {
        for (Draft d : drafts) if (d.id.equals(id)) return d;
        return null;
    }

    Draft add() {
        Draft d = new Draft();
        drafts.add(d);
        save();
        return d;
    }

    void remove(Draft d) {
        drafts.remove(d);
        save();
    }

    void save() {
        JSONArray array = new JSONArray();
        for (Draft d : drafts) {
            JSONObject data = new JSONObject();
            try {
                data.put("id", d.id).put("title", d.title).put("input", d.input)
                    .put("peer", d.peer).put("uri", d.uri).put("mode", d.mode).put("capture", d.useCapture);
            } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
            array.put(data);
        }
        prefs.edit().putString("drafts", array.toString()).apply();
    }

    String title(String peer, String folder) { return prefs.getString("name:" + peer + ":" + folder, ""); }

    void title(String peer, String folder, String value) {
        prefs.edit().putString("name:" + peer + ":" + folder, value).apply();
    }
}
