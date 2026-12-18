package com.mutzini.realtimemetro;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.text.TextPaint;
import android.widget.RemoteViews;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Home-screen widget that draws the line: my station on top, the stations before it below,
 * and the coming trains as icons at their position, pointing up toward my station.
 */
public class TrackWidget extends AppWidgetProvider {
    private static final int ORANGE = 0xFFF26B1D, GREY = 0xFF8D8B8D, INK = 0xFF1D1C1D, MUTED = 0xFF616061,
            AUB = 0xFF3F0E40, RED = 0xFFE01E5A;

    @Override
    public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        update(c);
    }

    @Override
    public void onAppWidgetOptionsChanged(Context c, AppWidgetManager m, int id, Bundle o) {
        update(c);
    }

    static void update(Context c) {
        AppWidgetManager m = AppWidgetManager.getInstance(c);
        int[] ids = m.getAppWidgetIds(new ComponentName(c, TrackWidget.class));
        if (ids == null) return;
        for (int id : ids) {
            Bundle o = m.getAppWidgetOptions(id);
            int wDp = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 180);
            int hDp = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 250);
            RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_track);
            v.setImageViewBitmap(R.id.t_img, draw(c, Math.max(140, wDp), Math.max(160, hDp)));
            Intent r = new Intent(c, MetroWidget.class).setAction(MetroWidget.ACTION_REFRESH);
            v.setOnClickPendingIntent(R.id.t_refresh, PendingIntent.getBroadcast(c, 1, r,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            v.setOnClickPendingIntent(R.id.t_root, PendingIntent.getActivity(c, 2, open,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            m.updateAppWidget(id, v);
        }
    }

    private static final class Shown {
        Store.Train t;
        double p;
    }

    static Bitmap draw(Context c, int wDp, int hDp) {
        float s = Math.min(c.getResources().getDisplayMetrics().density, 2.5f);
        int W = Math.round(wDp * s), H = Math.round(hDp * s);
        Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);

        p.setColor(Color.WHITE);
        cv.drawRoundRect(new RectF(0, 0, W, H), 20 * s, 20 * s, p);

        JSONObject st = Store.state(c);
        List<Store.Fav> favs = Store.favs(st);
        if (favs.isEmpty()) {
            centerText(cv, tp, s, W, H, "앱을 열어 즐겨찾는 역을 추가하세요");
            return bmp;
        }
        Store.Fav f = favs.get(0);
        int color = Store.lineColor(f.line);
        JSONObject cache = Store.cache(c);
        long now = System.currentTimeMillis();

        // purple header band: line badge and direction, then the time of data under it
        p.setColor(AUB);
        cv.save();
        cv.clipRect(0, 0, W, 42 * s);
        cv.drawRoundRect(new RectF(0, 0, W, 42 * s + 24 * s), 20 * s, 20 * s, p);
        cv.restore();
        p.setColor(color);
        RectF badge = new RectF(12 * s, 10 * s, 12 * s + 24 * s, 10 * s + 22 * s);
        cv.drawRoundRect(badge, 6 * s, 6 * s, p);
        tp.setColor(MetroWidget.light(f.line) ? INK : Color.WHITE);
        tp.setTypeface(Typeface.DEFAULT_BOLD);
        tp.setTextSize(12 * s);
        tp.setTextAlign(Paint.Align.CENTER);
        cv.drawText(Store.lineShort(f.line), badge.centerX(), badge.centerY() - (tp.ascent() + tp.descent()) / 2, tp);
        tp.setTextAlign(Paint.Align.LEFT);
        tp.setColor(Color.WHITE);
        tp.setTextSize(13 * s);
        float hx = badge.right + 8 * s;
        String head = TextUtils.ellipsize(f.dir, tp, W - hx - 44 * s, TextUtils.TruncateAt.END).toString();
        cv.drawText(head, hx, badge.centerY() - (tp.ascent() + tp.descent()) / 2, tp);
        long last = Store.lastFetch(c);
        tp.setTypeface(Typeface.DEFAULT);
        tp.setColor(MUTED);
        tp.setTextSize(11 * s);
        cv.drawText(last == 0 ? "새로 고침을 눌러 주세요"
                : new SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(new Date(last)) + " 기준", 14 * s, 60 * s, tp);

        // trains and the station names they tell us
        List<Store.Train> ts = Store.trains(cache, f);
        Map<Integer, String> names = new HashMap<>();
        for (Store.Train t : ts) {
            if (!t.est && t.pos > 0 && t.pos == Math.rint(t.pos) && !TextUtils.isEmpty(t.cur)) {
                names.put((int) t.pos, t.cur);
            }
        }
        List<Shown> shown = new ArrayList<>();
        double far = 0;
        for (Store.Train t : ts) {
            if (t.pos < 0 || shown.size() >= 3) continue;
            double pos = t.livePos(now);
            if (t.est) {
                Integer known = null;
                for (Map.Entry<Integer, String> e : names.entrySet()) {
                    if (e.getValue().equals(t.cur)) known = e.getKey();
                }
                if (known != null) {
                    pos = Math.min(known, Math.max(known - 1, pos));
                } else if (!TextUtils.isEmpty(t.cur)) {
                    int r = (int) Math.max(1, Math.round(pos));
                    if (!names.containsKey(r)) names.put(r, t.cur);
                }
            }
            Shown x = new Shown();
            x.t = t;
            x.p = pos;
            shown.add(x);
            far = Math.max(far, pos);
        }
        final int maxN = H < 230 * s ? 3 : 5;
        double nearFar = 0;
        boolean hasFar = false;
        for (Shown x : shown) {
            if (x.p > maxN) hasFar = true;
            else nearFar = Math.max(nearFar, x.p);
        }
        int n = (int) Math.min(maxN, Math.max(3, Math.ceil(nearFar)));

        float trackX = 30 * s, top = 86 * s;
        float farZone = hasFar ? 50 * s : 0;
        float bottom = H - 20 * s - farZone;
        float step = (bottom - top) / n;
        if (hasFar) { // dotted line toward the trains that are further away
            p.setColor(color);
            for (float yy = bottom + 12 * s; yy < bottom + farZone - 16 * s; yy += 9 * s) {
                cv.drawCircle(trackX, yy, 2.6f * s, p);
            }
        }

        // the line
        p.setColor(color);
        cv.drawRoundRect(new RectF(trackX - 3 * s, top, trackX + 3 * s, bottom), 3 * s, 3 * s, p);

        // stations
        for (int k = 0; k <= n; k++) {
            float y = top + k * step;
            float r = (k == 0 ? 13 : 9) * s;
            p.setColor(color);
            cv.drawCircle(trackX, y, r, p);
            p.setColor(Color.WHITE);
            cv.drawCircle(trackX, y, r - 4 * s, p);
            p.setColor(color);
            cv.drawCircle(trackX, y, r - 7 * s, p);
            String label = k == 0 ? f.station : (names.containsKey(k) ? names.get(k) : k + "정거장 전");
            tp.setTextAlign(Paint.Align.LEFT);
            tp.setTypeface(k == 0 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tp.setColor(k == 0 ? INK : MUTED);
            tp.setTextSize((k == 0 ? 16 : 12) * s);
            float lx = trackX + 22 * s;
            label = TextUtils.ellipsize(label, tp, W - lx - 70 * s, TextUtils.TruncateAt.END).toString();
            cv.drawText(label, lx, y - (tp.ascent() + tp.descent()) / 2, tp);
        }

        // trains, farthest first so the nearest is drawn on top
        for (int i = shown.size() - 1; i >= 0; i--) {
            Shown x = shown.get(i);
            float y = x.p > maxN ? bottom + farZone - 2 * s : top + (float) Math.min(x.p, n) * step;
            boolean red = i == 0 && x.t.soon(now);
            int fill = red ? RED : (i == 0 ? ORANGE : GREY);
            drawTrain(cv, p, s, trackX, y, fill);
            // label at the right
            tp.setTextAlign(Paint.Align.RIGHT);
            float rx = W - 12 * s;
            String big;
            if (x.t.at > now) big = MetroWidget.remainText(x.t.at - now);
            else big = x.t.at > 0 ? "도착" : x.t.msg;
            boolean num = x.t.at > now;
            tp.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
            tp.setTextSize((num ? 20 : 14) * s);
            tp.setColor(red ? RED : (i == 0 ? 0xFFC4500F : INK));
            float bw = tp.measureText(big);
            p.setColor(0xEEFFFFFF);
            cv.drawRect(rx - bw - 6 * s, y - 14 * s, rx + 2 * s, y + 18 * s, p);
            cv.drawText(big, rx, y + 4 * s, tp);
            tp.setTypeface(Typeface.DEFAULT);
            tp.setTextSize(10 * s);
            tp.setColor(MUTED);
            String eta = Store.etaText(x.t);
            cv.drawText(x.t.dest + "행" + (eta.isEmpty() ? "" : " · " + eta.replace(" 도착", "")), rx, y + 16 * s, tp);
        }

        if (shown.isEmpty()) {
            tp.setTextAlign(Paint.Align.LEFT);
            tp.setTextSize(12 * s);
            tp.setColor(MUTED);
            cv.drawText(cache.has(f.station) ? "지금 이 방면 열차 정보가 없어요" : "", trackX + 22 * s, top + step * 0.5f, tp);
        }
        return bmp;
    }

    /** Rounded-square avatar with a small white train front, ringed in white so it sits on the line. */
    private static void drawTrain(Canvas cv, Paint p, float s, float x, float y, int fill) {
        float w = 30 * s;
        p.setColor(Color.WHITE);
        cv.drawRoundRect(new RectF(x - w / 2 - 3 * s, y - w / 2 - 3 * s, x + w / 2 + 3 * s, y + w / 2 + 3 * s), 9 * s, 9 * s, p);
        p.setColor(fill);
        cv.drawRoundRect(new RectF(x - w / 2, y - w / 2, x + w / 2, y + w / 2), 7 * s, 7 * s, p);
        p.setColor(Color.WHITE);
        cv.drawRoundRect(new RectF(x - 8 * s, y - 10 * s, x + 8 * s, y + 6 * s), 3 * s, 3 * s, p);
        p.setColor(fill);
        cv.drawRect(x - 5.5f * s, y - 7.5f * s, x + 5.5f * s, y - 2 * s, p);
        cv.drawCircle(x - 4 * s, y + 2.5f * s, 1.3f * s, p);
        cv.drawCircle(x + 4 * s, y + 2.5f * s, 1.3f * s, p);
        p.setColor(Color.WHITE);
        p.setStrokeWidth(2 * s);
        p.setStrokeCap(Paint.Cap.ROUND);
        cv.drawLine(x - 4 * s, y + 8 * s, x - 6.5f * s, y + 11 * s, p);
        cv.drawLine(x + 4 * s, y + 8 * s, x + 6.5f * s, y + 11 * s, p);
    }

    private static void centerText(Canvas cv, TextPaint tp, float s, int W, int H, String text) {
        tp.setColor(MUTED);
        tp.setTextSize(13 * s);
        tp.setTextAlign(Paint.Align.CENTER);
        cv.drawText(text, W / 2f, H / 2f, tp);
    }
}
