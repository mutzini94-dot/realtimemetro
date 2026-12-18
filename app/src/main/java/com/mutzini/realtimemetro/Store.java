package com.mutzini.realtimemetro;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Settings written by the UI, the arrivals cache, the daily request count and the Seoul API. */
final class Store {
    private Store() {}

    static final int DAILY_LIMIT = 1000;
    private static final TimeZone SEOUL = TimeZone.getTimeZone("Asia/Seoul");

    static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("metro", Context.MODE_PRIVATE);
    }

    // ---------- settings ----------

    static String raw(Context c) {
        return sp(c).getString("state", "");
    }

    static void saveRaw(Context c, String json) {
        sp(c).edit().putString("state", json == null ? "" : json).commit();
    }

    static JSONObject state(Context c) {
        try {
            String s = raw(c);
            return s.isEmpty() ? new JSONObject() : new JSONObject(s);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    static String key(JSONObject st) {
        return st.optString("key", "").trim();
    }

    static int interval(JSONObject st) {
        JSONObject s = st.optJSONObject("S");
        int v = s == null ? 30 : s.optInt("interval", 30);
        return Math.max(15, Math.min(600, v));
    }

    static boolean opt(JSONObject st, String name, boolean def) {
        JSONObject s = st.optJSONObject("S");
        return s == null ? def : s.optBoolean(name, def);
    }

    static final class Fav {
        String station, updn, dir;
        int line;
    }

    static List<Fav> favs(JSONObject st) {
        List<Fav> out = new ArrayList<>();
        JSONArray a = st.optJSONArray("favs");
        if (a == null) return out;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            Fav f = new Fav();
            f.station = o.optString("station");
            f.line = o.optInt("line");
            f.updn = o.optString("updn");
            f.dir = o.optString("dir");
            out.add(f);
        }
        return out;
    }

    static Set<String> stations(JSONObject st) {
        Set<String> s = new LinkedHashSet<>();
        for (Fav f : favs(st)) s.add(f.station);
        return s;
    }

    // ---------- daily request count ----------

    private static String today() {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd", Locale.US);
        f.setTimeZone(SEOUL);
        return f.format(new Date());
    }

    static int quota(Context c) {
        SharedPreferences p = sp(c);
        return today().equals(p.getString("q_day", "")) ? p.getInt("q_n", 0) : 0;
    }

    private static synchronized void countRequest(Context c) {
        int n = quota(c) + 1;
        sp(c).edit().putString("q_day", today()).putInt("q_n", n).apply();
    }

    // ---------- cache ----------

    static synchronized JSONObject cache(Context c) {
        try {
            return new JSONObject(sp(c).getString("cache", "{}"));
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static synchronized void putCache(Context c, String station, JSONArray rows) {
        JSONObject all = cache(c);
        try {
            all.put(station, new JSONObject().put("at", System.currentTimeMillis()).put("rows", rows));
        } catch (JSONException ignored) {
        }
        sp(c).edit().putString("cache", all.toString()).apply();
    }

    static long lastFetch(Context c) {
        return sp(c).getLong("last_fetch", 0);
    }

    /**
     * Arrivals for every favorite station. Uses the cache unless it is older than maxAgeMs.
     * Returns {ok, stations:{name:{at, rows}}, quota, error?}.
     */
    static JSONObject arrivals(Context c, long maxAgeMs) {
        JSONObject st = state(c);
        JSONObject out = new JSONObject();
        JSONObject stations = new JSONObject();
        String error = null;
        JSONObject cache = cache(c);
        long now = System.currentTimeMillis();
        for (String s : stations(st)) {
            JSONObject hit = cache.optJSONObject(s);
            if (hit != null && now - hit.optLong("at") < maxAgeMs) {
                put(stations, s, hit);
                continue;
            }
            JSONObject r = fetch(c, key(st), s);
            if (r.optBoolean("ok")) {
                JSONObject entry = new JSONObject();
                put(entry, "at", now);
                put(entry, "rows", r.optJSONArray("rows"));
                put(stations, s, entry);
            } else {
                error = r.optString("error");
                if (hit != null) put(stations, s, hit);
            }
        }
        sp(c).edit().putLong("last_fetch", now).apply();
        addEta(c, st, stations, now);
        put(out, "ok", error == null || stations.length() > 0);
        put(out, "stations", stations);
        put(out, "quota", quota(c));
        if (error != null) put(out, "error", error);
        return out;
    }

    /**
     * Expected arrival time for each favorite's trains: the real-time countdown when the API gives
     * seconds ("live"), else the timetable ("table"), else about two minutes per stop ("est").
     */
    private static void addEta(Context c, JSONObject st, JSONObject stations, long now) {
        for (Fav f : favs(st)) {
            JSONObject e = stations.optJSONObject(f.station);
            JSONArray rows = e == null ? null : e.optJSONArray("rows");
            if (rows == null) continue;
            boolean changed = false;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.optJSONObject(i);
                if (r == null || r.optInt("line") != f.line || !f.updn.equals(r.optString("updn"))
                        || !f.dir.equals(r.optString("dir"))) continue;
                long at = r.optLong("at");
                double pos = r.optDouble("pos", -2);
                long eta = 0;
                String src = "";
                if (at > 0) {
                    eta = at;
                    src = "live";
                } else if (pos >= 0) {
                    // the same train keeps its timetable match between refreshes
                    long prev = r.optLong("eta");
                    eta = "table".equals(r.optString("etaSrc")) && prev > now - 60_000 ? prev
                            : Timetable.eta(c, st, f, r.optString("dest"), pos, now);
                    src = eta > 0 ? "table" : "";
                    if (eta == 0) {
                        eta = now + Math.round(pos * 120_000);
                        src = "est";
                    }
                }
                if (eta > 0) {
                    put(r, "eta", eta);
                    put(r, "etaSrc", src);
                    changed = true;
                }
            }
            if (changed) putCache(c, f.station, rows);
        }
    }

    private static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (JSONException ignored) {
        }
    }

    // ---------- Seoul real-time subway API ----------

    private static final Pattern NTH = Pattern.compile("\\[(\\d+)\\]번째 전역");
    private static final Pattern PAREN = Pattern.compile("\\s*\\(.*?\\)");

    /** Turns arvlMsg2 / arvlCd into a short label used when no seconds are given. */
    static String shortMsg(String msg, String code) {
        if ("1".equals(code)) return "도착";
        if ("0".equals(code)) return "진입";
        if ("2".equals(code)) return "출발";
        if (msg == null) return "";
        Matcher m = NTH.matcher(msg);
        if (m.find()) return m.group(1) + "정거장 전";
        return PAREN.matcher(msg).replaceAll("").trim();
    }

    /**
     * How many stops away the train is (fractions while it moves between stations),
     * -1 when it already left this station, -2 when unknown.
     */
    static double position(String code, String msg2, int sec) {
        switch (code == null ? "" : code) {
            case "1": return 0;      // 도착
            case "0": return 0.25;   // 진입
            case "2": return -1;     // 출발
            case "3": return 0.6;    // 전역 출발
            case "4": return 0.85;   // 전역 진입
            case "5": return 1;      // 전역 도착
            default:
        }
        if (msg2 != null) {
            Matcher m = NTH.matcher(msg2);
            if (m.find()) {
                try {
                    return Integer.parseInt(m.group(1));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (sec > 0) return sec / 120.0; // about two minutes between stations
        return -2;
    }

    private static long parseSeoul(String s) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            f.setTimeZone(SEOUL);
            Date d = f.parse(s);
            return d == null ? 0 : d.getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    /** One API call for a station. Returns {ok, rows:[...], error?}. */
    static JSONObject fetch(Context c, String key, String station) {
        JSONObject out = new JSONObject();
        if (key == null || key.isEmpty()) {
            put(out, "ok", false);
            put(out, "error", "설정에서 실시간 지하철 인증키를 입력하세요");
            return out;
        }
        HttpURLConnection con = null;
        try {
            String url = "http://swopenapi.seoul.go.kr/api/subway/" + enc(key)
                    + "/json/realtimeStationArrival/0/40/" + enc(station);
            con = (HttpURLConnection) new URL(url).openConnection();
            con.setConnectTimeout(8000);
            con.setReadTimeout(10000);
            countRequest(c);
            InputStream in = con.getResponseCode() >= 400 ? con.getErrorStream() : con.getInputStream();
            String body = read(in);
            JSONObject j = new JSONObject(body);
            JSONObject em = j.optJSONObject("errorMessage");
            String code = em != null ? em.optString("code") : j.optString("code");
            String message = em != null ? em.optString("message") : j.optString("message");
            if ("INFO-200".equals(code)) { // no data for this station right now
                put(out, "ok", true);
                put(out, "rows", new JSONArray());
                return out;
            }
            if (!"INFO-000".equals(code)) {
                put(out, "ok", false);
                put(out, "error", friendly(code, message));
                return out;
            }
            JSONArray list = j.optJSONArray("realtimeArrivalList");
            JSONArray rows = new JSONArray();
            long now = System.currentTimeMillis();
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject r = list.optJSONObject(i);
                    if (r == null) continue;
                    String tl = r.optString("trainLineNm");
                    int dash = tl.indexOf(" - ");
                    String dir = (dash >= 0 ? tl.substring(dash + 3) : tl).trim();
                    int sec = parseInt(r.optString("barvlDt"));
                    long base = parseSeoul(r.optString("recptnDt"));
                    if (base <= 0 || base > now + 60_000) base = now;
                    String arvlCd = r.optString("arvlCd");
                    JSONObject o = new JSONObject();
                    o.put("line", parseInt(r.optString("subwayId")));
                    o.put("updn", r.optString("updnLine"));
                    o.put("dir", dir);
                    o.put("dest", r.optString("bstatnNm"));
                    o.put("at", sec > 0 ? base + sec * 1000L : 0);
                    o.put("msg", shortMsg(r.optString("arvlMsg2"), arvlCd));
                    o.put("code", arvlCd);
                    o.put("exp", r.optString("btrainSttus"));
                    o.put("last", "1".equals(r.optString("lstcarAt")));
                    o.put("cur", r.optString("arvlMsg3"));
                    o.put("sec", sec);
                    o.put("pos", position(arvlCd, r.optString("arvlMsg2"), sec));
                    o.put("est", !arvlCd.matches("[0-5]") && !NTH.matcher(r.optString("arvlMsg2")).find());
                    rows.put(o);
                }
            }
            putCache(c, station, rows);
            put(out, "ok", true);
            put(out, "rows", rows);
        } catch (Exception e) {
            put(out, "ok", false);
            put(out, "error", "도착 정보를 불러오지 못했어요 (네트워크를 확인하세요)");
        } finally {
            if (con != null) con.disconnect();
        }
        return out;
    }

    private static String friendly(String code, String message) {
        if ("ERROR-338".equals(code)) return "일반 인증키예요. ‘실시간 지하철 인증키’를 넣어 주세요";
        if ("INFO-100".equals(code)) return "인증키가 올바르지 않아요";
        if (message != null && (message.contains("트래픽") || message.contains("초과"))) return "오늘 조회 한도를 다 썼어요 (" + code + ")";
        return (message == null || message.isEmpty() ? "알 수 없는 오류" : message) + " (" + code + ")";
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static String read(InputStream in) throws Exception {
        if (in == null) return "{}";
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        in.close();
        return b.toString("UTF-8");
    }

    // ---------- trains for a favorite ----------

    /** "14:31 도착", "약 14:34 도착" — the expected arrival as a clock time. */
    static String etaText(Train t) {
        if (t == null || t.eta <= 0) return "";
        String hm = new SimpleDateFormat("HH:mm", Locale.KOREA).format(new Date(t.eta));
        return ("live".equals(t.etaSrc) ? "" : "약 ") + hm + " 도착";
    }

    static final class Train {
        String dest, msg, exp, cur, etaSrc;
        long at, eta;
        int sec;
        double pos;
        boolean last, est;

        /** Red from one stop before: a minute or less left, or at / leaving / entering the previous station. */
        boolean soon(long now) {
            return (at > 0 && at - now <= 60_000) || (pos >= 0 && pos <= 1);
        }

        /** Position now: trains with a countdown keep moving toward the station between refreshes. */
        double livePos(long now) {
            if (pos < 0 || at <= 0 || sec <= 0) return pos;
            double f = Math.max(0, Math.min(1, (at - now) / (sec * 1000.0)));
            return pos * f;
        }
    }

    /** Matching trains for a favorite, soonest first (those with seconds before those with only a message). */
    static List<Train> trains(JSONObject cache, Fav f) {
        List<Train> out = new ArrayList<>();
        JSONObject e = cache.optJSONObject(f.station);
        if (e == null) return out;
        JSONArray rows = e.optJSONArray("rows");
        if (rows == null) return out;
        long now = System.currentTimeMillis();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.optJSONObject(i);
            if (r == null || r.optInt("line") != f.line || !f.updn.equals(r.optString("updn"))
                    || !f.dir.equals(r.optString("dir"))) continue;
            Train t = new Train();
            t.at = r.optLong("at");
            if (t.at > 0 && t.at < now - 30_000) continue;
            t.dest = r.optString("dest");
            t.msg = r.optString("msg");
            t.exp = r.optString("exp");
            t.last = r.optBoolean("last");
            t.cur = r.optString("cur");
            t.sec = r.optInt("sec");
            t.pos = r.optDouble("pos", -2);
            t.est = r.optBoolean("est");
            t.eta = r.optLong("eta");
            t.etaSrc = r.optString("etaSrc");
            out.add(t);
        }
        out.sort((a, b) -> Long.compare(a.at > 0 ? a.at : Long.MAX_VALUE, b.at > 0 ? b.at : Long.MAX_VALUE));
        return out;
    }

    static String lineName(int id) {
        switch (id) {
            case 1001: return "1호선";
            case 1002: return "2호선";
            case 1003: return "3호선";
            case 1004: return "4호선";
            case 1005: return "5호선";
            case 1006: return "6호선";
            case 1007: return "7호선";
            case 1008: return "8호선";
            case 1009: return "9호선";
            case 1061: return "중앙선";
            case 1063: return "경의중앙선";
            case 1065: return "공항철도";
            case 1067: return "경춘선";
            case 1075: return "수인분당선";
            case 1077: return "신분당선";
            case 1081: return "경강선";
            case 1092: return "우이신설선";
            case 1093: return "서해선";
            case 1094: return "신림선";
            case 1032: return "GTX-A";
            default: return id + "";
        }
    }

    static String lineShort(int id) {
        if (id >= 1001 && id <= 1009) return String.valueOf(id - 1000);
        switch (id) {
            case 1061: return "중앙";
            case 1063: return "경의";
            case 1065: return "공항";
            case 1067: return "경춘";
            case 1075: return "수인";
            case 1077: return "신분";
            case 1081: return "경강";
            case 1092: return "우이";
            case 1093: return "서해";
            case 1094: return "신림";
            case 1032: return "GTX";
            default: return "?";
        }
    }

    static int lineColor(int id) {
        switch (id) {
            case 1001: return 0xFF0052A4;
            case 1002: return 0xFF00A84D;
            case 1003: return 0xFFEF7C1C;
            case 1004: return 0xFF00A5DE;
            case 1005: return 0xFF996CAC;
            case 1006: return 0xFFCD7C2F;
            case 1007: return 0xFF747F00;
            case 1008: return 0xFFE6186C;
            case 1009: return 0xFFBDB092;
            case 1061: case 1063: return 0xFF77C4A3;
            case 1065: return 0xFF0090D2;
            case 1067: return 0xFF0C8E72;
            case 1075: return 0xFFF5A200;
            case 1077: return 0xFFD4003B;
            case 1081: return 0xFF003DA5;
            case 1092: return 0xFFB0CE18;
            case 1093: return 0xFF81A914;
            case 1094: return 0xFF6789CA;
            case 1032: return 0xFF9A6292;
            default: return 0xFF555555;
        }
    }

    // ---------- commute windows ----------

    private static int minutes(String hhmm) {
        String[] p = hhmm.split(":");
        try {
            return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]);
        } catch (Exception e) {
            return -1;
        }
    }

    private static boolean hasDay(JSONArray days, int d) {
        for (int i = 0; i < days.length(); i++) if (days.optInt(i, -1) == d) return true;
        return false;
    }

    /** End time of the window we are in now (schedules or "track for N minutes"), or 0. */
    static long activeUntil(Context c, long now) {
        long until = sp(c).getLong("track_until", 0);
        if (until <= now) until = 0;
        JSONArray a = state(c).optJSONArray("scheds");
        if (a == null) return until;
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(now);
        int dow = cal.get(Calendar.DAY_OF_WEEK) - 1;
        int mins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        for (int i = 0; i < a.length(); i++) {
            JSONObject s = a.optJSONObject(i);
            if (s == null || !s.optBoolean("on", true)) continue;
            JSONArray days = s.optJSONArray("days");
            int st = minutes(s.optString("start")), en = minutes(s.optString("end"));
            if (days == null || st < 0 || en <= st || !hasDay(days, dow)) continue;
            if (mins >= st && mins < en) {
                Calendar e = (Calendar) cal.clone();
                e.set(Calendar.HOUR_OF_DAY, en / 60);
                e.set(Calendar.MINUTE, en % 60);
                e.set(Calendar.SECOND, 0);
                e.set(Calendar.MILLISECOND, 0);
                until = Math.max(until, e.getTimeInMillis());
            }
        }
        return until;
    }

    /** Next schedule start after now, or 0. */
    static long nextStart(Context c, long now) {
        JSONArray a = state(c).optJSONArray("scheds");
        if (a == null) return 0;
        long best = 0;
        for (int d = 0; d <= 7; d++) {
            for (int i = 0; i < a.length(); i++) {
                JSONObject s = a.optJSONObject(i);
                if (s == null || !s.optBoolean("on", true)) continue;
                JSONArray days = s.optJSONArray("days");
                int st = minutes(s.optString("start"));
                if (days == null || st < 0) continue;
                Calendar cal = Calendar.getInstance();
                cal.setTimeInMillis(now);
                cal.add(Calendar.DAY_OF_MONTH, d);
                cal.set(Calendar.HOUR_OF_DAY, st / 60);
                cal.set(Calendar.MINUTE, st % 60);
                cal.set(Calendar.SECOND, 0);
                cal.set(Calendar.MILLISECOND, 0);
                long t = cal.getTimeInMillis();
                if (t > now && hasDay(days, cal.get(Calendar.DAY_OF_WEEK) - 1) && (best == 0 || t < best)) best = t;
            }
            if (best != 0) return best;
        }
        return best;
    }
}
