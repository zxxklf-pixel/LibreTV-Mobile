package org.libretv.mobile;

import android.app.Application;
import android.content.SharedPreferences;

import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public final class LibreApplication extends Application {
    @Override public void onCreate() {
        super.onCreate();
        SharedPreferences settings = getSharedPreferences("connection", MODE_PRIVATE);
        // MediaPlayer fetches HLS playlists, keys and segments separately. Only our
        // own proxy endpoint needs the session, including when following a redirect.
        CookieHandler.setDefault(new CookieManager() {
            @Override public Map<String, List<String>> get(URI uri, Map<String, List<String>> headers) {
                String address = settings.getString("origin", "");
                String session = settings.getString("session", "");
                if (session.isEmpty() || !LibreApi.isProxyEndpoint(address, uri)) return Collections.emptyMap();
                return Collections.singletonMap("Cookie", Collections.singletonList("ltv_session=" + session));
            }

            @Override public void put(URI uri, Map<String, List<String>> headers) {
                // LibreApi handles the first-party login response explicitly.
            }
        });
    }
}
