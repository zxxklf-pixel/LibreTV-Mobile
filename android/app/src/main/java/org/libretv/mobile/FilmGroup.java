package org.libretv.mobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class FilmGroup {
    final String title, year;
    final List<JSONObject> items;
    final String remarks, commonRemark;
    private static final Pattern COUNT = Pattern.compile("(\\d+)\\s*集");
    private static final Pattern FINISHED = Pattern.compile("完结|大结局|全集|剧终|(?:全|共)\\s*\\d+\\s*集|\\d+\\s*集\\s*全");
    boolean expanded;

    private FilmGroup(String title, String year, List<JSONObject> items) {
        this.title = title;
        this.year = year;
        this.items = items;
        int total = 0, progress = 0;
        boolean finished = false;
        String fallback = "", shared = null;
        for (JSONObject item : items) {
            String raw = value(item, "remarks");
            if (fallback.isEmpty()) fallback = raw;
            boolean done = FINISHED.matcher(raw).find();
            int count = count(raw);
            if (done) { finished = true; total = Math.max(total, count); }
            else progress = Math.max(progress, count);
            String label = compactRemark(item);
            if (shared == null) shared = label;
            else if (!shared.equals(label)) shared = "";
        }
        remarks = total > 0 ? "全" + total + "集" : finished ? "已完结" : progress > 0 ? "更新至" + progress + "集" : fallback;
        commonRemark = shared == null ? "" : shared;
    }

    private static int count(String raw) {
        Matcher match = COUNT.matcher(raw);
        if (!match.find()) return 0;
        try { return Integer.parseInt(match.group(1)); }
        catch (NumberFormatException ignored) { return 0; }
    }

    static String compactRemark(JSONObject item) {
        String raw = value(item, "remarks");
        int n = count(raw);
        if (n > 0) return n > 1 ? n + " 集" : "";
        return FINISHED.matcher(raw).find() ? "已完结" : raw;
    }

    static String value(JSONObject item, String field) {
        return item.isNull(field) ? "" : item.optString(field).trim();
    }

    String first(String field) {
        for (JSONObject item : items) {
            String text = value(item, field);
            if (!text.isEmpty()) return text;
        }
        return "";
    }

    static FilmGroup forItem(JSONArray hits, JSONObject item, LibreApi.Catalog catalog) {
        // Put the current instance first so the sheet can highlight it after JSON restoration.
        JSONArray candidates = new JSONArray().put(item);
        for (int i = 0; i < hits.length(); i++) {
            JSONObject hit = hits.optJSONObject(i);
            if (hit == null || (hit.optString("vodId").equals(item.optString("vodId"))
                    && catalog.sourceFor(hit) == catalog.sourceFor(item))) continue;
            candidates.put(hit);
        }
        for (FilmGroup group : collect(candidates)) if (group.items.contains(item)) return group;
        return null;
    }

    // Match the web client's aggregateResults, including its ambiguous-year bucket.
    static List<FilmGroup> collect(JSONArray results) {
        LinkedHashMap<String, List<JSONObject>> titles = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < results.length(); i++) {
            JSONObject hit = results.optJSONObject(i);
            if (hit == null) continue;
            String name = value(hit, "name");
            String url = value(hit, "sourceUrl").replaceFirst("/+$", "");
            String source = url.isEmpty() ? value(hit, "sourceKey") : url;
            String id = value(hit, "vodId");
            if (name.isEmpty() || id.isEmpty() || !seen.add(source + "\n" + id)) continue;
            titles.computeIfAbsent(name, unused -> new ArrayList<>()).add(hit);
        }
        List<FilmGroup> groups = new ArrayList<>();
        titles.forEach((name, hits) -> {
            LinkedHashMap<String, List<JSONObject>> years = new LinkedHashMap<>();
            for (JSONObject hit : hits) {
                years.computeIfAbsent(value(hit, "year"), unused -> new ArrayList<>()).add(hit);
            }
            List<JSONObject> unknown = years.remove("");
            if (years.size() <= 1) {
                groups.add(new FilmGroup(name, years.isEmpty() ? "" : years.keySet().iterator().next(), hits));
            } else {
                years.forEach((year, items) -> groups.add(new FilmGroup(name, year, items)));
                if (unknown != null) groups.add(new FilmGroup(name, "", unknown));
            }
        });
        return groups;
    }
}
