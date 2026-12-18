package com.mutzini.realtimemetro;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;

import org.json.JSONObject;

import java.util.List;

/**
 * Runs only during the commute windows the user set (or "track for 15 minutes"):
 * refreshes arrivals on the chosen interval, redraws the widget and shows the next
 * train as a live countdown notification.
 */
public class PollService extends Service {
    static final String CH = "arrivals";
    static final int NID = 1;
    static final String ACT_STOP = "stop";

    private HandlerThread thread;
    private Handler h;
    private PowerManager.WakeLock wl;
    private long buzzedFor;
    private final Runnable tick = this::poll;
    // between refreshes, redraw the line widget so the trains keep moving (no network)
    private final Runnable redraw = new Runnable() {
        @Override
        public void run() {
            TrackWidget.update(PollService.this);
            h.postDelayed(this, 5_000);
        }
    };

    // ---------- scheduling ----------

    /** Registers the next window start, and starts the service now if we are inside a window. */
    static void schedule(Context c, boolean startIfActive) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        PendingIntent p = PendingIntent.getBroadcast(c, 0, new Intent(c, AlarmRx.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        am.cancel(p);
        long now = System.currentTimeMillis();
        long next = Store.nextStart(c, now);
        if (next > 0) {
            try {
                if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, p);
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, p);
                }
            } catch (SecurityException e) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, p);
            }
        }
        if (startIfActive && Store.activeUntil(c, now) > now) start(c);
    }

    static void start(Context c) {
        try {
            c.startForegroundService(new Intent(c, PollService.class));
        } catch (Exception ignored) {
        }
    }

    static void track(Context c, int minutes) {
        Store.sp(c).edit().putLong("track_until", System.currentTimeMillis() + minutes * 60_000L).commit();
        start(c);
    }

    // ---------- service ----------

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        channel(this);
        thread = new HandlerThread("poll");
        thread.start();
        h = new Handler(thread.getLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startFg(base().setContentTitle("지하철 도착").setContentText("도착 정보를 불러오는 중").build());
        if (intent != null && ACT_STOP.equals(intent.getAction())) {
            Store.sp(this).edit().putLong("track_until", 0).putLong("stopped_until",
                    Store.activeUntil(this, System.currentTimeMillis())).commit();
            finish();
            return START_NOT_STICKY;
        }
        h.removeCallbacks(tick);
        h.post(tick);
        h.removeCallbacks(redraw);
        h.postDelayed(redraw, 5_000);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        h.removeCallbacksAndMessages(null);
        thread.quitSafely();
        if (wl != null && wl.isHeld()) wl.release();
        super.onDestroy();
    }

    private void startFg(Notification n) {
        if (Build.VERSION.SDK_INT >= 34) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(NID, n);
    }

    private void finish() {
        h.removeCallbacksAndMessages(null);
        stopForeground(STOP_FOREGROUND_REMOVE);
        MetroWidget.update(this);
        schedule(this, false);
        stopSelf();
    }

    private void poll() {
        long now = System.currentTimeMillis();
        long until = Store.activeUntil(this, now);
        long stopped = Store.sp(this).getLong("stopped_until", 0);
        if (until <= now || (stopped >= until && Store.sp(this).getLong("track_until", 0) <= now)) {
            finish();
            return;
        }
        if (wl == null) {
            wl = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "metro:poll");
            wl.setReferenceCounted(false);
        }
        wl.acquire(Math.min(until - now + 60_000, 3 * 60 * 60_000L));

        JSONObject st = Store.state(this);
        int interval = Store.interval(st);
        Store.arrivals(this, interval * 1000L - 3_000);
        MetroWidget.update(this);
        notifyNext(st, until);

        long next = Math.min(interval * 1000L, Math.max(1_000, until - System.currentTimeMillis()));
        h.postDelayed(tick, next);
    }

    // ---------- notification ----------

    static void channel(Context c) {
        NotificationChannel ch = new NotificationChannel(CH, "도착 정보", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("자동 갱신 중 다음 열차까지 남은 시간");
        ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        ch.setShowBadge(false);
        c.getSystemService(NotificationManager.class).createNotificationChannel(ch);
    }

    private Notification.Builder base() {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Intent stop = new Intent(this, PollService.class).setAction(ACT_STOP);
        return new Notification.Builder(this, CH)
                .setSmallIcon(R.drawable.ic_stat)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_STATUS)
                .setContentIntent(PendingIntent.getActivity(this, 3, open, PendingIntent.FLAG_IMMUTABLE))
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat),
                        "자동 갱신 끄기", PendingIntent.getService(this, 4, stop,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build());
    }

    private void notifyNext(JSONObject st, long until) {
        List<Store.Fav> favs = Store.favs(st);
        Notification.Builder b = base();
        long now = System.currentTimeMillis();
        String untilText = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.KOREA).format(new java.util.Date(until));
        if (favs.isEmpty() || !Store.opt(st, "notif", true)) {
            b.setContentTitle("지하철 도착 자동 갱신 중").setContentText(untilText + "까지 위젯을 새로 고쳐요");
        } else {
            Store.Fav f = favs.get(0);
            List<Store.Train> ts = Store.trains(Store.cache(this), f);
            Store.Train t = ts.isEmpty() ? null : ts.get(0);
            Store.Train nx = ts.size() > 1 ? ts.get(1) : null;
            b.setContentTitle(f.station + " " + Store.lineName(f.line) + " · " + f.dir)
                    .setColor(Store.lineColor(f.line));
            String text;
            if (t == null) {
                text = "지금 이 방면 열차 정보가 없어요";
            } else {
                String eta = Store.etaText(t);
                text = (eta.isEmpty() ? "" : eta + " · ") + t.dest + "행" + (t.last ? " · 막차" : "");
                if (t.at > now) {
                    b.setWhen(t.at).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true);
                    if (Build.VERSION.SDK_INT >= 36) { // status-bar chip (Live Update)
                        Bundle x = new Bundle();
                        x.putBoolean("android.requestPromotedOngoing", true);
                        b.addExtras(x);
                    }
                    if (t.at - now <= 60_000 && buzzedFor != t.at / 30_000 && Store.opt(st, "vib", true)) {
                        buzzedFor = t.at / 30_000;
                        Vibrator v = getSystemService(Vibrator.class);
                        try {
                            if (v != null) v.vibrate(VibrationEffect.createOneShot(250, VibrationEffect.DEFAULT_AMPLITUDE));
                        } catch (Exception ignored) {
                        }
                    }
                } else {
                    text = (t.at > 0 ? "도착" : t.msg) + " · " + text;
                }
                if (nx != null) text += " · 다음 " + (nx.at > 0 ? MetroWidget.remainText(nx.at - now) : nx.msg);
            }
            b.setContentText(text).setSubText(untilText + "까지 자동 갱신");
        }
        getSystemService(NotificationManager.class).notify(NID, b.build());
    }
}
