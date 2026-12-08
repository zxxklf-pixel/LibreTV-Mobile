package org.libretv.mobile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** A cursor belongs to a single channel, page and filter combination. */
final class DiscoveryFeed {
    static final String LIBRARY = "channel_list_second_page";
    static final String TMDB = "tmdb";
    static final String[] CHANNELS = {"tv", "movie", TMDB, "variety", "cartoon", "child", "doco"};
    static final String[] NAMES = {"电视剧", "电影", "TMDB", "综艺", "动漫", "少儿", "纪录片"};
    final ArrayList<JSONObject> items = new ArrayList<>();
    private final Set<String> ids = new HashSet<>(), cursors = new HashSet<>();
    String channel = "tv", selection = "", filter = "", page = "", cursor = "";
    JSONArray regions = new JSONArray();
    JSONArray tags = new JSONArray(), groups = new JSONArray();
    boolean loaded, more = true;
    int firstVisible, top, repeated;

    boolean isTmdb() { return TMDB.equals(channel); }
    String tmdbType() { return selection.isEmpty() ? "movie" : selection; }

    void select(String channel, String selection, String filter) {
        if (!channel.equals(this.channel)) tags = new JSONArray();
        this.channel = channel;
        this.selection = selection;
        this.filter = filter;
        page = selection;
        cursor = "";
        groups = new JSONArray();
        items.clear();
        ids.clear();
        cursors.clear();
        loaded = false;
        more = true;
        firstVisible = top = repeated = 0;
    }

    String path() {
        if (isTmdb()) {
            return "tmdb-recommend?type=" + tmdbType() + "&region=" + LibreApi.encode(filter.isEmpty() ? "all" : filter) + "&page=" + (cursor.isEmpty() ? "1" : cursor);
        }
        StringBuilder p = new StringBuilder("tencent-hot?channel=").append(LibreApi.encode(channel));
        if (!page.isEmpty()) p.append("&list_page_id=").append(LibreApi.encode(page));
        if (!filter.isEmpty()) p.append("&filter=").append(LibreApi.encode(filter));
        if (!cursor.isEmpty()) p.append("&cursor=").append(LibreApi.encode(cursor));
        return p.toString();
    }

    void accept(JSONObject response) throws JSONException {
        JSONArray list = response.getJSONArray("list");
        if (!response.getString("channel").equals(channel)) throw new JSONException("推荐频道不匹配");
        if (isTmdb() && !tmdbType().equals(response.getString("type"))) throw new JSONException("TMDB 类别不匹配");
        if (isTmdb()) {
            if (!response.optString("region", "all").equals(filter.isEmpty() ? "all" : filter))
                throw new JSONException("TMDB 地区不匹配");
            JSONArray choices = response.optJSONArray("regions");
            if (choices != null) regions = choices;
        }
        if (!loaded) {
            JSONArray filters = response.optJSONArray("filters");
            if (filters != null && (selection.isEmpty() || filters.length() > 0)) tags = filters;
            if (response.optJSONArray("groups") != null) groups = response.getJSONArray("groups");
        }
        int before = items.size();
        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null || item.optString("title").isEmpty()) continue;
            String id = item.optString("id");
            if (!id.isEmpty() && ids.add(id)) items.add(item);
        }
        repeated = items.size() == before ? repeated + 1 : 0;
        String next = response.isNull("nextCursor") ? "" : response.optString("nextCursor");
        more = !next.isEmpty() && cursors.add(next);
        cursor = next;
        if (!isTmdb() && page.isEmpty() && (!more || repeated >= 2)) {
            // The web home feed continues in the same channel's library.
            page = LIBRARY;
            cursor = "";
            cursors.clear();
            more = true;
            repeated = 0;
        }
        loaded = true;
    }

    String changeFilter(String key, String value) {
        LinkedHashMap<String, String> values = new LinkedHashMap<>();
        for (int i = 0; i < groups.length(); i++) {
            JSONObject g = groups.optJSONObject(i);
            if (g == null) continue;
            String k = g.optString("key");
            JSONArray choices = g.optJSONArray("options");
            if (k.equals(key)) values.put(k, value);
            else for (int j = 0; choices != null && j < choices.length(); j++) {
                JSONObject opt = choices.optJSONObject(j);
                if (opt != null && opt.optBoolean("selected")) values.put(k, opt.optString("value"));
            }
        }
        for (int i = 0; i < groups.length(); i++) {
            JSONObject g = groups.optJSONObject(i);
            if (g == null) continue;
            String parent = g.optString("parent");
            if (parent.isEmpty()) continue;
            for (String pair : parent.split("&")) {
                String[] parts = pair.split("=", 2);
                if (parts.length == 2 && !decode(parts[1]).equals(values.get(decode(parts[0])))) {
                    values.remove(g.optString("key"));
                }
            }
        }
        ArrayList<String> query = new ArrayList<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            query.add(LibreApi.encode(entry.getKey()) + "=" + LibreApi.encode(entry.getValue()));
        }
        return String.join("&", query);
    }

    private static String decode(String value) {
        try { return URLDecoder.decode(value, "UTF-8"); }
        catch (Exception ignored) { return value; }
    }
}
