package com.mutzini.realtimemetro;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Station timetables from the national transit API (국토교통부 TAGO 지하철정보, data.go.kr),
 * which covers every line, including Korail and private lines such as 경의중앙선 and 신분당선.
 * Used to give an expected arrival time to trains the real-time API reports only as "N stops away".
 */
final class Timetable {
    private Timetable() {}

    private static final TimeZone SEOUL = TimeZone.getTimeZone("Asia/Seoul");
    // the service moved to capitalised operation names; try the new path first, then the old one
    private static final String[][] OPS = {
            {"https://apis.data.go.kr/1613000/SubwayInfo/GetKwrdFndSubwaySttnList",
                    "https://apis.data.go.kr/1613000/SubwayInfo/GetSubwaySttnAcctoSchdulList"},
            {"https://apis.data.go.kr/1613000/SubwayInfoService/getKwrdFndSubwaySttnList",
                    "https://apis.data.go.kr/1613000/SubwayInfoService/getSubwaySttnAcctoSchdulList"},
    };

    static final class Entry {
        int sec;     // seconds after midnight
        String end;  // terminal station
    }

    static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("timetable", Context.MODE_PRIVATE);
    }

    static String key(JSONObject st) {
        return st.optString("tkey", "").trim();
    }

    private static String encKey(String k) throws Exception {
        // data.go.kr shows an already-encoded key and a decoded one; accept either
        return k.contains("%") ? k : URLEncoder.encode(k, "UTF-8");
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }

    private static String get(String url) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(8000);
        con.setReadTimeout(12000);
        try {
            InputStream in = con.getResponseCode() >= 400 ? con.getErrorStream() : con.getInputStream();
            if (in == null) return "";
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            in.close();
            return b.toString("UTF-8");
        } finally {
            con.disconnect();
        }
    }

    /** response.body.items.item as an array, whether the API sent one object, an array or nothing. */
    private static JSONArray items(String body) throws Exception {
        String t = body.trim();
        if (!t.startsWith("{")) throw new Exception(t.contains("SERVICE_KEY") || t.contains("SERVICE KEY")
                ? "공공데이터포털 인증키가 올바르지 않거나 아직 활성화되지 않았어요" : "시간표 응답을 읽지 못했어요");
        JSONObject j = new JSONObject(t);
        JSONObject resp = j.optJSONObject("response");
        if (resp == null) throw new Exception("시간표 응답을 읽지 못했어요");
        JSONObject head = resp.optJSONObject("header");
        String code = head == null ? "00" : head.optString("resultCode", "00");
        if (!"00".equals(code) && !"0".equals(code)) {
            throw new Exception("시간표 API 오류: " + (head == null ? code : head.optString("resultMsg", code)));
        }
        JSONObject body2 = resp.optJSONObject("body");
        if (body2 == null) return new JSONArray();
        Object its = body2.opt("items");
        if (!(its instanceof JSONObject)) return new JSONArray();
        Object it = ((JSONObject) its).opt("item");
        if (it instanceof JSONArray) return (JSONArray) it;
        JSONArray a = new JSONArray();
        if (it instanceof JSONObject) a.put(it);
        return a;
    }

    /** Calls operation op (0 = station search, 1 = timetable) on whichever API path answers. */
    private static JSONArray call(Context c, int op, String query) throws Exception {
        SharedPreferences p = sp(c);
        int first = p.getInt("path", 0);
        Exception last = null;
        for (int k = 0; k < OPS.length; k++) {
            int i = (first + k) % OPS.length;
            try {
                String body = get(OPS[i][op] + "?" + query);
                if (body.contains("API not found") || body.contains("Unexpected errors")
                        || body.trim().isEmpty()) {
                    throw new Exception("시간표 API 주소를 찾지 못했어요");
                }
                JSONArray a = items(body);
                if (i != first) p.edit().putInt("path", i).apply();
                return a;
            } catch (Exception e) {
                last = e;
                if (e.getMessage() != null && e.getMessage().contains("인증키")) break;
            }
        }
        throw last == null ? new Exception("시간표를 불러오지 못했어요") : last;
    }

    /** Checks a key with a station search; returns null when fine, else a message for the person. */
    static String check(Context c, String key) {
        try {
            JSONArray a = call(c, 0, "serviceKey=" + encKey(key) + "&_type=json&numOfRows=5&pageNo=1&subwayStationName=" + enc("서울"));
            return a.length() > 0 ? null : "인증키는 맞지만 역 검색 결과가 비어 있어요";
        } catch (Exception e) {
            return e.getMessage() == null ? "시간표 API에 연결하지 못했어요" : e.getMessage();
        }
    }

    private static String norm(String s) {
        return s == null ? "" : s.replace(" ", "").replace("수도권", "").replace("·", "")
                .replace("선", "").replace("호", "").replace("역", "");
    }

    /** TAGO station id for a favorite (station + line), cached for good once found. */
    static String stationId(Context c, String key, Store.Fav f) throws Exception {
        String pk = "id_" + f.station + "_" + f.line;
        SharedPreferences p = sp(c);
        String id = p.getString(pk, "");
        if (!id.isEmpty()) return id;
        JSONArray a = call(c, 0, "serviceKey=" + encKey(key) + "&_type=json&numOfRows=50&pageNo=1&subwayStationName=" + enc(f.station));
        String want = norm(Store.lineName(f.line));
        String digit = f.line >= 1001 && f.line <= 1009 ? String.valueOf(f.line - 1000) : null;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            String name = norm(o.optString("subwayStationName"));
            String route = norm(o.optString("subwayRouteName"));
            if (!name.equals(norm(f.station))) continue;
            boolean match = digit != null ? route.endsWith(digit) || route.contains(digit + "") && route.length() <= 4
                    : route.contains(want) || want.contains(route) && !route.isEmpty();
            if (match) {
                id = o.optString("subwayStationId");
                if (!id.isEmpty()) {
                    p.edit().putString(pk, id).apply();
                    return id;
                }
            }
        }
        return "";
    }

    /** 01 weekday, 02 Saturday, 03 Sunday (public holidays are not detected). */
    static String dayType(long now) {
        Calendar cal = Calendar.getInstance(SEOUL);
        cal.setTimeInMillis(now);
        int d = cal.get(Calendar.DAY_OF_WEEK);
        return d == Calendar.SATURDAY ? "02" : d == Calendar.SUNDAY ? "03" : "01";
    }

    private static int toSec(String hhmmss) {
        String t = hhmmss == null ? "" : hhmmss.replace(":", "").trim();
        if (t.length() < 4 || !t.matches("\\d+")) return -1;
        while (t.length() < 6) t = t + "0";
        int h = Integer.parseInt(t.substring(0, 2)), m = Integer.parseInt(t.substring(2, 4)), s = Integer.parseInt(t.substring(4, 6));
        if (h == 0 && m == 0 && s == 0) return -1;
        return h * 3600 + m * 60 + s;
    }

    /** One direction's timetable for today, cached per day. */
    static List<Entry> table(Context c, String key, String id, String ud, String day) throws Exception {
        String today = new java.text.SimpleDateFormat("yyyyMMdd", Locale.US) {{ setTimeZone(SEOUL); }}.format(new java.util.Date());
        String pk = "tt_" + id + "_" + ud + "_" + day;
        SharedPreferences p = sp(c);
        JSONArray rows;
        if (today.equals(p.getString(pk + "_d", ""))) {
            rows = new JSONArray(p.getString(pk, "[]"));
        } else {
            JSONArray a = call(c, 1, "serviceKey=" + encKey(key) + "&_type=json&numOfRows=600&pageNo=1&subwayStationId="
                    + enc(id) + "&dailyTypeCode=" + day + "&upDownTypeCode=" + ud);
            rows = new JSONArray();
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                int s = toSec(o.optString("arrTime"));
                if (s < 0) s = toSec(o.optString("depTime"));
                if (s < 0) continue;
                rows.put(new JSONObject().put("s", s).put("e", o.optString("endSubwayStationNm")));
            }
            p.edit().putString(pk, rows.toString()).putString(pk + "_d", today).apply();
        }
        List<Entry> out = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject o = rows.optJSONObject(i);
            Entry e = new Entry();
            e.sec = o.optInt("s");
            e.end = o.optString("e");
            out.add(e);
        }
        return out;
    }

    private static boolean sameEnd(String a, String b) {
        String x = norm(a), y = norm(b);
        return !x.isEmpty() && !y.isEmpty() && (x.equals(y) || x.startsWith(y) || y.startsWith(x));
    }

    /**
     * Expected arrival (epoch ms) of a train heading to dest that is about pos stops away,
     * matched against the timetable; 0 when no key, no station or no matching train.
     */
    static long eta(Context c, JSONObject st, Store.Fav f, String dest, double pos, long now) {
        String key = key(st);
        if (key.isEmpty()) return 0;
        SharedPreferences p = sp(c);
        String fk = f.station + "_" + f.line + "_" + f.updn + "_" + f.dir;
        if (p.getLong("fail_" + fk, 0) > now - 10 * 60_000) return 0; // back off after an error
        try {
            String id = stationId(c, key, f);
            if (id.isEmpty()) {
                p.edit().putLong("fail_" + fk, now).apply();
                return 0;
            }
            String day = dayType(now);
            String ud = p.getString("ud_" + fk, "");
            String[] tries = ud.isEmpty() ? new String[]{"U", "D"} : new String[]{ud};
            Calendar cal = Calendar.getInstance(SEOUL);
            cal.setTimeInMillis(now);
            int nowSec = cal.get(Calendar.HOUR_OF_DAY) * 3600 + cal.get(Calendar.MINUTE) * 60 + cal.get(Calendar.SECOND);
            long midnight = now - nowSec * 1000L;
            double target = nowSec + Math.max(0, pos) * 120;
            for (String d : tries) {
                List<Entry> t = table(c, key, id, d, day);
                Entry best = null;
                double bestGap = Double.MAX_VALUE;
                boolean anyDest = false;
                for (Entry e : t) {
                    if (!sameEnd(e.end, dest)) continue;
                    anyDest = true;
                    if (e.sec < nowSec - 60 || e.sec > nowSec + 90 * 60) continue;
                    double gap = Math.abs(e.sec - target) + (e.sec < nowSec ? 120 : 0);
                    if (gap < bestGap) {
                        bestGap = gap;
                        best = e;
                    }
                }
                if (anyDest && ud.isEmpty()) p.edit().putString("ud_" + fk, d).apply(); // this direction serves that terminal
                if (best != null) return midnight + best.sec * 1000L;
            }
        } catch (Exception e) {
            p.edit().putLong("fail_" + fk, now).putString("err", e.getMessage() == null ? "" : e.getMessage()).apply();
        }
        return 0;
    }
}
