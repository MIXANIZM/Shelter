package net.typeblog.shelter.util;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

// The list of apps the user wants to have in the work profile, package name -> label.
// Kept in the main profile, so it survives removing and setting up the work profile again.
public class AppSet {
    private static final int VERSION = 1;

    public static Map<String, String> load() {
        String json = LocalStorageManager.getInstance().getString(LocalStorageManager.PREF_APP_SET);
        if (json == null) return new LinkedHashMap<>();
        try {
            return parse(json);
        } catch (JSONException e) {
            return new LinkedHashMap<>();
        }
    }

    public static void save(Map<String, String> apps) {
        LocalStorageManager.getInstance().setString(LocalStorageManager.PREF_APP_SET, format(apps));
    }

    public static String format(Map<String, String> apps) {
        try {
            JSONArray list = new JSONArray();
            for (Map.Entry<String, String> app : apps.entrySet()) {
                list.put(new JSONObject().put("package", app.getKey()).put("label", app.getValue()));
            }
            return new JSONObject().put("version", VERSION).put("apps", list).toString(2);
        } catch (JSONException e) {
            throw new RuntimeException(e);
        }
    }

    // Also used for files picked by the user, so nothing in there is trusted
    public static Map<String, String> parse(String json) throws JSONException {
        JSONArray list = new JSONObject(json).getJSONArray("apps");
        Map<String, String> apps = new LinkedHashMap<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject app = list.getJSONObject(i);
            String name = app.getString("package");
            if (!name.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))
                throw new JSONException("Not a package name");
            apps.put(name, app.optString("label", name));
        }
        return apps;
    }
}
