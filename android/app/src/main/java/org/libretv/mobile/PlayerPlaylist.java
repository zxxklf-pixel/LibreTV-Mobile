package org.libretv.mobile;

import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Keep episode URLs out of Binder intents, including when Android restores the activity. */
final class PlayerPlaylist {
    static final class Episode {
        final String key, url, title, filename;
        final int number;
        Episode(String key, String url, String title, String filename, int number) {
            this.key = key; this.url = url; this.title = title; this.filename = filename; this.number = number;
        }
    }

    final LibreApi.Catalog catalog;
    final JSONObject item, source;
    final JSONArray urls;
    FilmGroup film;
    final List<Episode> episodes = new ArrayList<>();

    PlayerPlaylist(JSONObject item, JSONObject source, JSONArray urls, FilmGroup film, LibreApi.Catalog catalog) throws JSONException {
        this.item = item; this.source = source; this.urls = urls; this.film = film; this.catalog = catalog;
        String title = item.getString("name");
        for (int i = 0; i < urls.length(); i++) {
            String key = new JSONArray().put(source.getString("url")).put(item.getString("vodId")).put(i).toString();
            episodes.add(new Episode(key, urls.getString(i), title + " · 第 " + (i + 1) + " 集",
                    title + (urls.length() > 1 ? " 第" + (i + 1) + "集" : ""), i + 1));
        }
    }

    private PlayerPlaylist() { item = source = null; urls = null; catalog = null; }

    static PlayerPlaylist downloaded(Downloads library, String site, Episode selected) {
        PlayerPlaylist list = new PlayerPlaylist();
        list.episodes.add(selected);
        try {
            JSONArray key = new JSONArray(selected.key);
            for (Downloads.Entry entry : library.newest()) {
                if (!site.equals(entry.site) || selected.key.equals(entry.key)
                        || !(Downloads.RUNNING.equals(entry.status) || library.file(entry) != null)) continue;
                try {
                    JSONArray other = new JSONArray(entry.key);
                    if (key.getString(0).equals(other.getString(0)) && key.getString(1).equals(other.getString(1))) {
                        list.episodes.add(new Episode(entry.key, entry.url, entry.title, entry.title, other.getInt(2) + 1));
                    }
                } catch (JSONException ignored) { }
            }
        } catch (JSONException ignored) { }
        list.episodes.sort(Comparator.comparingInt(e -> e.number));
        return list;
    }

    void save(SharedPreferences prefs, String id) throws JSONException {
        JSONObject context = new JSONObject().put("item", item).put("source", source).put("episodes", urls)
                .put("catalog", new JSONArray(catalog.sources.values()));
        if (film != null) context.put("variants", new JSONArray(film.items));
        prefs.edit().putString("playerContextId", id).putString("playerContext", context.toString()).apply();
    }

    static PlayerPlaylist restore(SharedPreferences prefs, String id) throws JSONException {
        if (id == null || !id.equals(prefs.getString("playerContextId", ""))) return null;
        JSONObject data = new JSONObject(prefs.getString("playerContext", "{}"));
        LibreApi.Catalog catalog = new LibreApi.Catalog();
        catalog.addAll(data.getJSONArray("catalog"));
        JSONObject item = data.getJSONObject("item");
        JSONArray hits = data.optJSONArray("variants");
        FilmGroup group = hits == null ? null : FilmGroup.forItem(hits, item, catalog);
        return new PlayerPlaylist(item, data.getJSONObject("source"), data.getJSONArray("episodes"), group, catalog);
    }

    void remember(SharedPreferences prefs, int index) {
        if (item == null) return;
        try {
            JSONObject record = new JSONObject().put("title", item.getString("name")).put("item", item)
                    .put("source", source).put("index", index);
            prefs.edit().putString("recent", record.toString()).apply();
        } catch (JSONException ignored) { }
    }
}
