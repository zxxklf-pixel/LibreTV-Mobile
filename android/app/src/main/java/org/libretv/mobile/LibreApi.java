package org.libretv.mobile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpCookie;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Transport for the JSON contracts shared with the LibreTV web client. */
final class LibreApi {
    static final String DEFAULT_SITE = BuildConfig.LIBRETV_SERVER_URL;
    final String baseUrl;
    String session;

    LibreApi(String address, String session) {
        this.baseUrl = baseUrl(address);
        this.session = session;
    }

    static String baseUrl(String address) {
        String raw = address.trim();
        if (!raw.contains("://")) raw = "https://" + raw;
        URI uri = URI.create(raw);
        if (uri.getScheme() == null) throw new IllegalArgumentException("无效的站点地址");
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!(scheme.equals("https") || scheme.equals("http")) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("请输入 LibreTV 站点地址，可带端口和部署路径");
        }
        String path = uri.getRawPath().replaceFirst("/+$", "");
        for (String segment : uri.getPath().split("/")) {
            if (segment.equals(".") || segment.equals("..")) throw new IllegalArgumentException("无效的站点路径");
        }
        int port = uri.getPort();
        boolean standard = port == -1 || port == (scheme.equals("https") ? 443 : 80);
        return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (standard ? "" : ":" + port) + path;
    }

    static boolean isProxyEndpoint(String baseUrl, URI uri) {
        if (baseUrl.isEmpty() || uri.getUserInfo() != null) return false;
        URI expected = URI.create(baseUrl + "/api/proxy");
        return expected.getScheme().equalsIgnoreCase(uri.getScheme())
                && expected.getHost().equalsIgnoreCase(uri.getHost())
                && effectivePort(expected) == effectivePort(uri)
                && expected.getRawPath().equals(uri.getRawPath());
    }

    private static int effectivePort(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
    }

    static String encode(String value) {
        try { return URLEncoder.encode(value, "UTF-8"); }
        catch (java.io.UnsupportedEncodingException e) { throw new AssertionError(e); }
    }

    static final class HttpError extends IOException {
        final int status;
        HttpError(int status, String message) { super(message); this.status = status; }
    }

    JSONObject request(String path, JSONObject body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new java.net.URL(baseUrl + "/api/" + path).openConnection();
        try {
            c.setConnectTimeout(12000);
            c.setReadTimeout(70000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("Accept", "application/json");
            if (!session.isEmpty()) c.setRequestProperty("Cookie", "ltv_session=" + session);
            if (body != null) {
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(payload.length);
                try (OutputStream out = c.getOutputStream()) { out.write(payload); }
            }
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) throw new IOException("站点发生跳转，请填写跳转后的站点根地址");
            InputStream stream = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String raw = "";
            if (stream != null) try (InputStream in = stream) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                raw = out.toString("UTF-8");
            }
            JSONObject data;
            try { data = new JSONObject(raw); }
            catch (JSONException e) {
                throw new HttpError(code, "服务器未返回 LibreTV JSON（HTTP " + code + "）");
            }
            if (code < 200 || code >= 300) throw new HttpError(code, data.optString("error", "HTTP " + code));
            if (path.equals("auth") && body != null) {
                session = "";
                for (Map.Entry<String, List<String>> h : c.getHeaderFields().entrySet()) {
                    if (!"Set-Cookie".equalsIgnoreCase(h.getKey())) continue;
                    for (String line : h.getValue()) {
                        for (HttpCookie cookie : HttpCookie.parse(line)) {
                            if (cookie.getName().equals("ltv_session")) session = cookie.getValue();
                        }
                    }
                }
                if (session.isEmpty()) throw new IOException("服务器没有返回登录会话");
            }
            return data;
        } finally { c.disconnect(); }
    }

    JSONObject connect(String password) throws Exception {
        JSONObject status = request("status", null);
        if (!status.has("passwordRequired")) throw new IOException("该地址未返回兼容的 LibreTV 站点状态");
        if (!status.getBoolean("passwordRequired")) throw new IOException("请先在服务器设置 PASSWORD");
        if (!status.optBoolean("verified")) {
            if (password.isEmpty()) throw new HttpError(401, "请输入站点访问密码");
            request("auth", new JSONObject().put("password", password));
        }
        return status;
    }

    static final class Catalog {
        final LinkedHashMap<String, JSONObject> sources = new LinkedHashMap<>();
        final List<String> warnings = new ArrayList<>();
        final java.util.Set<String> subscriptions = new java.util.HashSet<>();

        Catalog enabled(java.util.Set<String> disabled) {
            Catalog enabled = new Catalog();
            sources.forEach((url, source) -> { if (!disabled.contains(url)) enabled.sources.put(url, source); });
            return enabled;
        }

        JSONObject sourceFor(JSONObject hit) {
            // The shared server cache is indexed by source URL, even when the
            // browser that warmed it assigned a different sourceKey.
            JSONObject byUrl = sources.get(hit.optString("sourceUrl").replaceFirst("/+$", ""));
            return byUrl != null ? byUrl : sources.get(hit.optString("sourceKey"));
        }

        void addAll(JSONArray array) throws JSONException {
            if (array == null) return;
            for (int i = 0; i < array.length(); i++) {
                JSONObject record = array.optJSONObject(i);
                if (record == null || record.optBoolean("isAdult")) continue;
                String url = record.optString("url").trim().replaceFirst("/+$", "");
                if (!url.startsWith("https://") && !url.startsWith("http://")) continue;
                if (sources.containsKey(url)) continue;
                JSONObject source = new JSONObject(record.toString());
                // Subscriptions may omit keys or reuse one across different lists.
                source.put("url", url).put("key", url);
                if (source.optString("name").isEmpty()) source.put("name", url);
                sources.put(url, source);
            }
        }
    }

    Catalog loadCatalog(String password, android.content.SharedPreferences privateStore) throws Exception {
        String saved = privateStore.getString("sourceCatalogV1", "");
        if (!saved.isEmpty()) {
            Catalog cached = new Catalog();
            try {
                JSONObject data = new JSONObject(saved);
                cached.addAll(data.getJSONArray("sources"));
                JSONArray subscriptions = data.getJSONArray("subscriptions");
                for (int i = 0; i < subscriptions.length(); i++) cached.subscriptions.add(subscriptions.getString(i));
            } catch (JSONException invalid) {
                cached.sources.clear();
            }
            if (!cached.sources.isEmpty()) {
                if (session.isEmpty() || !request("auth", null).getBoolean("verified")) {
                    if (password.isEmpty()) throw new HttpError(401, "请输入站点访问密码");
                    request("auth", new JSONObject().put("password", password));
                }
                return cached;
            }
        }
        Catalog loaded = catalog(connect(password), null);
        if (!loaded.sources.isEmpty() && loaded.warnings.isEmpty()) {
            JSONObject snapshot = new JSONObject().put("sources", new JSONArray(loaded.sources.values()))
                    .put("subscriptions", new JSONArray(loaded.subscriptions));
            privateStore.edit().putString("sourceCatalogV1", snapshot.toString()).apply();
        }
        return loaded;
    }

    Catalog catalog(JSONObject status, JSONArray custom) throws Exception {
        Catalog catalog = new Catalog();
        catalog.addAll(status.optJSONArray("defaultSources"));
        catalog.addAll(custom);
        JSONArray subs = status.optJSONArray("defaultSubscriptions");
        for (int i = 0; subs != null && i < subs.length(); i++) {
            JSONObject sub = subs.optJSONObject(i);
            String url = sub == null ? subs.optString(i) : sub.optString("url");
            if (url.isEmpty()) continue;
            try {
                JSONArray entries = request("source-list?url=" + encode(url), null).getJSONArray("sources");
                Catalog subscription = new Catalog();
                subscription.addAll(entries);
                for (Map.Entry<String, JSONObject> entry : subscription.sources.entrySet()) {
                    if (!catalog.sources.containsKey(entry.getKey())) catalog.subscriptions.add(entry.getKey());
                    catalog.sources.putIfAbsent(entry.getKey(), entry.getValue());
                }
            } catch (Exception e) {
                if (e instanceof HttpError && ((HttpError) e).status == 401) throw e;
                catalog.warnings.add(sub == null ? url : sub.optString("name", url));
            }
        }
        return catalog;
    }

    JSONObject search(String query, Catalog catalog) throws Exception {
        // The server accepts at most 50 sources per POST. Preserve all configured sources.
        List<JSONObject> sources = new ArrayList<>(catalog.sources.values());
        JSONArray hits = new JSONArray();
        JSONArray failures = new JSONArray();
        for (int i = 0; i < sources.size(); i += 50) {
            JSONArray batch = new JSONArray(sources.subList(i, Math.min(i + 50, sources.size())));
            JSONObject result = request("search", new JSONObject().put("wd", query)
                    .put("sources", batch).put("filterAdult", true));
            append(hits, result.getJSONArray("list"));
            append(failures, result.optJSONArray("failures"));
        }
        return new JSONObject().put("list", hits).put("failures", failures);
    }

    private static void append(JSONArray list, JSONArray items) throws JSONException {
        for (int i = 0; items != null && i < items.length(); i++) list.put(items.get(i));
    }

    JSONObject testSource(String url) throws Exception {
        return request("source/test", new JSONObject().put("url", url));
    }

    JSONObject quality(JSONObject source, String id) throws Exception {
        JSONObject item = new JSONObject().put("source", source).put("id", id);
        JSONArray results = request("quality", new JSONObject().put("items", new JSONArray().put(item))).getJSONArray("results");
        return results.getJSONObject(0);
    }

    JSONObject detail(String id, JSONObject source) throws Exception {
        return request("detail?id=" + encode(id) + "&source=" + encode(source.toString()), null);
    }
}
