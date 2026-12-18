package com.mutzini.realtimemetro;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONException;
import org.json.JSONObject;

/** Hosts the UI (assets/index.html) and bridges it to the API, widget and background refresh. */
public class MainActivity extends Activity {
    private WebView web;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        PollService.channel(this);
        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setTextZoom(100);
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "SubwayApp");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        PollService.schedule(this, true);
        web.evaluateJavascript("window.__native&&window.__native()", null);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.__back?window.__back():false", v -> {
            if (!"true".equals(v)) finish();
        });
    }

    @Override
    protected void onDestroy() {
        web.destroy();
        super.onDestroy();
    }

    private void reply(String id, JSONObject o) {
        String js = "window.__cb(" + JSONObject.quote(id) + "," + JSONObject.quote(o.toString()) + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    private void open(Intent i) {
        try {
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {
            }
        }
    }

    final class Bridge {
        @JavascriptInterface
        public String getState() {
            return Store.raw(MainActivity.this);
        }

        @JavascriptInterface
        public void save(String json) {
            Store.saveRaw(MainActivity.this, json);
            PollService.schedule(MainActivity.this, true);
            MetroWidget.update(MainActivity.this);
        }

        @JavascriptInterface
        public void lookup(String station, String id) {
            new Thread(() -> {
                JSONObject r = Store.fetch(MainActivity.this, Store.key(Store.state(MainActivity.this)), station);
                reply(id, r);
                MetroWidget.update(MainActivity.this);
            }).start();
        }

        @JavascriptInterface
        public void arrivals(int force, String id) {
            new Thread(() -> {
                int interval = Store.interval(Store.state(MainActivity.this));
                JSONObject r = Store.arrivals(MainActivity.this, force == 1 ? 3_000 : interval * 1000L - 3_000);
                reply(id, r);
                MetroWidget.update(MainActivity.this);
            }).start();
        }

        @JavascriptInterface
        public void checkTimetableKey(String key, String id) {
            new Thread(() -> {
                String err = Timetable.check(MainActivity.this, key);
                JSONObject o = new JSONObject();
                try {
                    o.put("ok", err == null);
                    if (err != null) o.put("error", err);
                } catch (JSONException ignored) {
                }
                reply(id, o);
            }).start();
        }

        @JavascriptInterface
        public int quota() {
            return Store.quota(MainActivity.this);
        }

        @JavascriptInterface
        public void track(int minutes) {
            PollService.track(MainActivity.this, minutes);
        }

        @JavascriptInterface
        public boolean addWidget() {
            AppWidgetManager m = getSystemService(AppWidgetManager.class);
            if (m == null || !m.isRequestPinAppWidgetSupported()) return false;
            return m.requestPinAppWidget(new ComponentName(MainActivity.this, MetroWidget.class), null, null);
        }

        @JavascriptInterface
        public String perms() {
            JSONObject o = new JSONObject();
            try {
                boolean notif = Build.VERSION.SDK_INT < 33
                        || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
                o.put("notif", notif);
                android.app.AlarmManager am = getSystemService(android.app.AlarmManager.class);
                o.put("exact", Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms());
                o.put("battery", getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName()));
            } catch (JSONException ignored) {
            }
            return o.toString();
        }

        @JavascriptInterface
        public void openPerm(String which) {
            runOnUiThread(() -> {
                Uri pkg = Uri.parse("package:" + getPackageName());
                switch (which == null ? "" : which) {
                    case "notif":
                        open(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
                        break;
                    case "exact":
                        if (Build.VERSION.SDK_INT >= 31) open(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg));
                        break;
                    case "battery":
                        open(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg));
                        break;
                    default:
                        open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg));
                }
            });
        }
    }
}
