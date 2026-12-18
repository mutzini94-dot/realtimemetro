package com.mutzini.realtimemetro;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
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
            v.setInt(BADGE[i], "setBackgroundColor", Store.lineColor(f.line));
            v.setTextViewText(NAME[i], f.station + " · " + f.dir);

            List<Store.Train> ts = Store.trains(cache, f);
            Store.Train t = ts.isEmpty() ? null : ts.get(0);
            Store.Train nx = ts.size() > 1 ? ts.get(1) : null;
            String sub = Store.lineName(f.line) + " " + f.updn;
            if (t != null) sub = t.dest + "행" + (t.last ? " · 막차" : "");
            if (nx != null) {
                sub += " · 다음 " + (nx.at > 0 ? remainText(nx.at - now) : nx.msg);
            }
            v.setTextViewText(SUB[i], sub);

            if (t != null && t.at > now) {
                long base = SystemClock.elapsedRealtime() + (t.at - now);
                v.setChronometer(CD[i], base, null, true);
                v.setChronometerCountDown(CD[i], true);
                v.setTextColor(CD[i], t.soon(now) ? 0xFFE4002B : 0xFF111111);
                v.setViewVisibility(CD[i], View.VISIBLE);
                v.setViewVisibility(MSG[i], View.GONE);
            } else {
                v.setViewVisibility(CD[i], View.GONE);
                v.setViewVisibility(MSG[i], View.VISIBLE);
                v.setTextViewText(MSG[i], t != null ? (t.at > 0 ? "도착" : t.msg)
                        : (cache.has(f.station) ? "열차 없음" : "—"));
                v.setTextColor(MSG[i], t != null && (t.at > 0 || t.soon(now)) ? 0xFFE4002B : 0xFF111111);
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
