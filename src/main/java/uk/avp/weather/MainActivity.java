package uk.avp.weather;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final String HOST = "appassets.androidplatform.net";
    private static final int LOCATION_REQUEST = 1;
    private static final long LOCATION_TIMEOUT_MS = 12000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private WebViewAssetLoader loader;
    private WebView web;

    // Held while Android asks the user for location permission
    private String pendingOrigin;
    private GeolocationPermissions.Callback pendingCallback;
    private String pendingLocId;
    private long pendingLocMaxAge;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        installCrashLogger();

        // Serves the bundled index.html from a proper https origin,
        // so fetch(), localStorage and location behave as they do on a website.
        loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        createWebView();
    }

    // Saves the details of any crash, so the page can show what happened on the next launch
    private void installCrashLogger() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                StringWriter sw = new StringWriter();
                error.printStackTrace(new PrintWriter(sw));
                String text = sw.toString();
                if (text.length() > 1500) text = text.substring(0, 1500);
                saveDiag(text, true);
            } catch (Throwable ignored) {
            }
            if (previous != null) previous.uncaughtException(thread, error);
        });
    }

    private void saveDiag(String text, boolean now) {
        android.content.SharedPreferences.Editor e =
                getSharedPreferences("diag", MODE_PRIVATE).edit().putString("crash", text);
        if (now) e.commit(); else e.apply();
    }

    private void createWebView() {
        web = new WebView(this);
        web.setBackgroundColor(0xFF0A0E14);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setGeolocationEnabled(true);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (HOST.equals(request.getUrl().getHost())) return false;
                // Links elsewhere (such as the Met Office warning pages) open in the phone's browser
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl()));
                } catch (Exception ignored) {
                }
                return true;
            }

            // Android can shut down the page engine (to free memory while the app is in the
            // background, or if it crashes). Without this, that takes the whole app down.
            // Instead, record it and start a fresh page.
            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                boolean crashed = Build.VERSION.SDK_INT >= 26 && detail != null && detail.didCrash();
                saveDiag(crashed ? "The page engine crashed and was restarted"
                                 : "Android closed the page engine to free memory; it was restarted", false);
                main.post(() -> {
                    if (web == view) {
                        try { view.destroy(); } catch (Exception ignored) { }
                        createWebView();
                    }
                });
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                if (hasLocationPermission()) {
                    callback.invoke(origin, true, false);
                } else {
                    pendingOrigin = origin;
                    pendingCallback = callback;
                    askLocationPermission();
                }
            }
        });

        web.addJavascriptInterface(new Bridge(), "AVPBridge");

        setContentView(web);
        web.loadUrl("https://" + HOST + "/assets/index.html");
    }

    // Things the page can ask the app to do
    private class Bridge {
        // Reads the Met Office warnings feed, which web pages can't fetch directly.
        // Only Met Office addresses are allowed through.
        @JavascriptInterface
        public void fetchText(final String id, final String url) {
            if (url == null || !url.startsWith("https://weather.metoffice.gov.uk/")) {
                deliver(id, false, "address not allowed");
                return;
            }
            new Thread(() -> {
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(10000);
                    c.setRequestProperty("User-Agent", "WeatherDashboard/1.0 (Android)");
                    int code = c.getResponseCode();
                    InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    if (in != null) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        in.close();
                    }
                    String body = out.toString("UTF-8");
                    deliver(id, code < 400, code < 400 ? body : "HTTP " + code);
                } catch (Throwable e) {
                    deliver(id, false, e.getClass().getSimpleName());
                } finally {
                    if (c != null) c.disconnect();
                }
            }).start();
        }

        // The phone's position, straight from Android rather than through the page engine
        @JavascriptInterface
        public void getLocation(final String id, final double maxAgeMs) {
            main.post(() -> startLocation(id, (long) maxAgeMs));
        }

        // What went wrong last time, if anything (cleared once read)
        @JavascriptInterface
        public String lastCrash() {
            android.content.SharedPreferences p = getSharedPreferences("diag", MODE_PRIVATE);
            String s = p.getString("crash", "");
            p.edit().remove("crash").apply();
            return s;
        }
    }

    private void startLocation(final String id, final long maxAge) {
        if (!hasLocationPermission()) {
            pendingLocId = id;
            pendingLocMaxAge = maxAge;
            askLocationPermission();
            return;
        }
        try {
            LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);

            // Newest position Android already knows, from any source: instant
            Location best = null;
            for (String p : lm.getProviders(true)) {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            }
            long age = best == null ? Long.MAX_VALUE : System.currentTimeMillis() - best.getTime();
            if (best != null && age <= maxAge) {
                deliverLocation(id, best);
                return;
            }

            String provider = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ? LocationManager.NETWORK_PROVIDER
                    : lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ? LocationManager.GPS_PROVIDER : null;
            final Location fallback = best;
            if (provider == null) {
                if (fallback != null) deliverLocation(id, fallback);
                else deliver(id, false, "location is switched off");
                return;
            }

            // Ask for a fresh position; if none comes in time, use the older one
            final boolean[] done = {false};
            final Runnable timeout = () -> {
                if (done[0]) return;
                done[0] = true;
                if (fallback != null) deliverLocation(id, fallback);
                else deliver(id, false, "location timed out");
            };
            main.postDelayed(timeout, LOCATION_TIMEOUT_MS);

            if (Build.VERSION.SDK_INT >= 30) {
                lm.getCurrentLocation(provider, null, getMainExecutor(), loc -> {
                    if (done[0]) return;
                    done[0] = true;
                    main.removeCallbacks(timeout);
                    if (loc != null) deliverLocation(id, loc);
                    else if (fallback != null) deliverLocation(id, fallback);
                    else deliver(id, false, "no location fix");
                });
            } else {
                lm.requestSingleUpdate(provider, new LocationListener() {
                    @Override
                    public void onLocationChanged(Location loc) {
                        if (done[0]) return;
                        done[0] = true;
                        main.removeCallbacks(timeout);
                        deliverLocation(id, loc);
                    }
                    @Override public void onStatusChanged(String p, int status, Bundle extras) { }
                    @Override public void onProviderEnabled(String p) { }
                    @Override public void onProviderDisabled(String p) { }
                }, Looper.getMainLooper());
            }
        } catch (Throwable e) {
            deliver(id, false, "location error: " + e.getClass().getSimpleName());
        }
    }

    private void deliverLocation(String id, Location l) {
        long age = Math.max(0, System.currentTimeMillis() - l.getTime());
        deliver(id, true, String.format(Locale.US, "{\"lat\":%.6f,\"lon\":%.6f,\"acc\":%.0f,\"age\":%d}",
                l.getLatitude(), l.getLongitude(), l.getAccuracy(), age));
    }

    private void deliver(final String id, final boolean ok, final String text) {
        final String js = "window.__bridgeDone && window.__bridgeDone("
                + JSONObject.quote(id) + "," + ok + "," + JSONObject.quote(text) + ")";
        main.post(() -> {
            try {
                if (web != null) web.evaluateJavascript(js, null);
            } catch (Exception ignored) {
            }
        });
    }

    private void askLocationPermission() {
        requestPermissions(new String[] {
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
        }, LOCATION_REQUEST);
    }

    private boolean hasLocationPermission() {
        if (Build.VERSION.SDK_INT < 23) return true;
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != LOCATION_REQUEST) return;
        if (pendingCallback != null) {
            pendingCallback.invoke(pendingOrigin, hasLocationPermission(), false);
            pendingCallback = null;
            pendingOrigin = null;
        }
        if (pendingLocId != null) {
            String id = pendingLocId;
            pendingLocId = null;
            if (hasLocationPermission()) startLocation(id, pendingLocMaxAge);
            else deliver(id, false, "location permission refused");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
    }

    @Override
    protected void onPause() {
        if (web != null) web.onPause();
        super.onPause();
    }
}
