package com.mutzini.realtimemetro;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.RemoteViews;
import android.widget.Toast;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Home-screen widget: the first two favorites, with a live countdown to the next train. */
public class MetroWidget extends AppWidgetProvider {
    static final String ACTION_REFRESH = "com.mutzini.realtimemetro.WIDGET_REFRESH";

    private static final int[] ROW = {R.id.w_row1, R.id.w_row2};
    private static final int[] BADGE = {R.id.w_badge1, R.id.w_badge2};
    private static final int[] NAME = {R.id.w_name1, R.id.w_name2};
    private static final int[] SUB = {R.id.w_sub1, R.id.w_sub2};
    private static final int[] CD = {R.id.w_cd1, R.id.w_cd2};
    private static final int[] MSG = {R.id.w_msg1, R.id.w_msg2};

    @Override
    public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        update(c);
    }

    @Override
    public void onEnabled(Context c) {
        update(c);
    }

    @Override
    public void onReceive(Context c, Intent intent) {
        super.onReceive(c, intent);
        if (ACTION_REFRESH.equals(intent.getAction())) {
            final PendingResult pr = goAsync();
            final Context app = c.getApplicationContext();
            new Thread(() -> {
                try {
                    JSONObject r = Store.arrivals(app, 5_000);
                    update(app);
                    String msg;
                    if (Store.favs(Store.state(app)).isEmpty()) msg = "앱을 열어 즐겨찾는 역을 추가하세요";
                    else if (r.has("error")) msg = r.optString("error");
                    else msg = "새로 고쳤어요 · " + new SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(new Date());
                    new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(app, msg, Toast.LENGTH_SHORT).show());
                } finally {
                    pr.finish();
                }
            }).start();
        }
    }

    static boolean light(int line) {
        int c = Store.lineColor(line);
        return c == 0xFF77C4A3 || c == 0xFFBDB092 || c == 0xFFB0CE18 || c == 0xFFF5A200;
    }

    /** Rounded badge in the line color (Android 12+ can tint it; older versions get a square). */
    static void tint(RemoteViews v, int id, int color) {
        if (Build.VERSION.SDK_INT >= 31) v.setColorStateList(id, "setBackgroundTintList", ColorStateList.valueOf(color));
        else v.setInt(id, "setBackgroundColor", color);
    }

    /** Red pill with white text when the train is one stop away; plain dark text otherwise. */
    static void pill(RemoteViews v, int id, boolean red) {
        if (red && Build.VERSION.SDK_INT >= 31) {
            v.setInt(id, "setBackgroundResource", R.drawable.pill_bg);
            v.setColorStateList(id, "setBackgroundTintList", ColorStateList.valueOf(0xFFE01E5A));
            v.setTextColor(id, 0xFFFFFFFF);
        } else {
            v.setInt(id, "setBackgroundResource", 0);
            v.setTextColor(id, red ? 0xFFE01E5A : 0xFF1D1C1D);
        }
    }

    static String remainText(long ms) {
        long s = Math.max(0, (ms + 999) / 1000);
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
    }

    /** Redraws every widget from the cache. Cheap: no network. */
    static void update(Context c) {
        TrackWidget.update(c);
        AppWidgetManager m = AppWidgetManager.getInstance(c);
        int[] ids = m.getAppWidgetIds(new ComponentName(c, MetroWidget.class));
        if (ids == null || ids.length == 0) return;

        RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget);
        JSONObject st = Store.state(c);
        List<Store.Fav> favs = Store.favs(st);
        JSONObject cache = Store.cache(c);
        long now = System.currentTimeMillis();

        long last = Store.lastFetch(c);
        String when = last == 0 ? "새로 고침을 눌러 주세요"
                : new SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(new Date(last)) + " 기준";
        if (Store.activeUntil(c, now) > now) when += " · 자동 갱신 중";
        v.setTextViewText(R.id.w_time, when);

        v.setViewVisibility(R.id.w_empty, favs.isEmpty() ? View.VISIBLE : View.GONE);
        for (int i = 0; i < 2; i++) {
            if (i >= favs.size()) {
                v.setViewVisibility(ROW[i], View.GONE);
                continue;
            }
            Store.Fav f = favs.get(i);
            v.setViewVisibility(ROW[i], View.VISIBLE);
            v.setTextViewText(BADGE[i], Store.lineShort(f.line));
            tint(v, BADGE[i], Store.lineColor(f.line));
            v.setTextColor(BADGE[i], light(f.line) ? 0xFF1D1C1D : 0xFFFFFFFF);
            v.setTextViewText(NAME[i], f.station + " · " + f.dir);

            List<Store.Train> ts = Store.trains(cache, f);
            Store.Train t = ts.isEmpty() ? null : ts.get(0);
            Store.Train nx = ts.size() > 1 ? ts.get(1) : null;
            String sub = Store.lineName(f.line) + " " + f.updn;
            if (t != null) {
                String eta = Store.etaText(t);
                sub = (eta.isEmpty() ? "" : eta + " · ") + t.dest + "행" + (t.last ? " · 막차" : "");
            }
            if (nx != null) {
                sub += " · 다음 " + (nx.at > 0 ? remainText(nx.at - now) : nx.msg);
            }
            v.setTextViewText(SUB[i], sub);

            if (t != null && t.at > now) {
                long base = SystemClock.elapsedRealtime() + (t.at - now);
                v.setChronometer(CD[i], base, null, true);
                v.setChronometerCountDown(CD[i], true);
                pill(v, CD[i], t.soon(now));
                v.setViewVisibility(CD[i], View.VISIBLE);
                v.setViewVisibility(MSG[i], View.GONE);
            } else {
                v.setViewVisibility(CD[i], View.GONE);
                v.setViewVisibility(MSG[i], View.VISIBLE);
                v.setTextViewText(MSG[i], t != null ? (t.at > 0 ? "도착" : t.msg)
                        : (cache.has(f.station) ? "열차 없음" : "—"));
                pill(v, MSG[i], t != null && (t.at > 0 || t.soon(now)));
            }
        }

        Intent r = new Intent(c, MetroWidget.class).setAction(ACTION_REFRESH);
        v.setOnClickPendingIntent(R.id.w_refresh, PendingIntent.getBroadcast(c, 1, r,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        v.setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(c, 2, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));

        m.updateAppWidget(ids, v);
    }
}
