package com.tvlite.home;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Arabic radio stations from the user's arabic-radio project (stations.json).
 * A copy ships in the APK; a fresh list is fetched from GitHub once a day and cached.
 */
public final class Radio {

    public static final class Station {
        public String id, name, country, countryName, cat, catName;
        public String[] urls;
        public boolean hls;
        public int popularity;
    }

    private static final String[] SOURCES = {
            "https://raw.githubusercontent.com/etawasol/arabic-radio/main/stations.json",
            "https://etawasol.github.io/arabic-radio/stations.json",
    };
    private static final long DAY = 24 * 60 * 60 * 1000L;

    /**
     * User-Agent for radio streams. It must not say "Mozilla": SHOUTcast and some Icecast servers
     * then send their HTML status page instead of the audio, and some (mp3quran's backup server) refuse it.
     * Android's own player name works with every server we tested.
     */
    public static final String UA = "stagefright/1.2 (Linux;Android " + android.os.Build.VERSION.RELEASE + ")";

    /** Categories in the order they appear on screen: {key, label}. */
    public static final String[][] CATS = {
            {"quran", "القرآن الكريم"},
            {"news", "أخبار"},
            {"religious", "إسلامية ودينية"},
            {"music", "موسيقى وأغانٍ"},
            {"general", "عامة"},
            {"talk", "حوارية وثقافية"},
            {"kids", "أطفال"},
    };

    private static List<Station> all;
    private static final Map<String, Station> byId = new LinkedHashMap<String, Station>();

    private Radio() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("radio", Context.MODE_PRIVATE);
    }

    private static File cacheFile(Context c) { return new File(c.getFilesDir(), "stations.json"); }

    /** All stations, most listened first. Loads from the cache or the bundled copy the first time. */
    public static synchronized List<Station> all(Context c) {
        if (all != null) return all;
        List<Station> list = null;
        File f = cacheFile(c);
        if (f.exists()) {
            try { list = parse(read(new FileInputStream(f))); } catch (Exception ignored) { }
        }
        if (list == null || list.isEmpty()) {
            try { list = parse(read(c.getAssets().open("stations.json"))); } catch (Exception e) {
                list = new ArrayList<Station>();
            }
        }
        set(list);
        return all;
    }

    private static void set(List<Station> list) {
        Collections.sort(list, new Comparator<Station>() {
            public int compare(Station a, Station b) { return b.popularity - a.popularity; }
        });
        all = list;
        byId.clear();
        for (Station s : list) byId.put(s.id, s);
    }

    public static synchronized Station byId(Context c, String id) {
        all(c);
        return id == null ? null : byId.get(id);
    }

    /** Fetches a newer list if the cached one is a day old. Returns true when the list changed. Call off the UI thread. */
    public static boolean refresh(Context c) {
        SharedPreferences p = prefs(c);
        if (Clock.now() - p.getLong("fetched", 0) < DAY && cacheFile(c).exists()) return false;
        Net.init(c);
        for (String url : SOURCES) {
            try {
                String json = Net.get(url);
                List<Station> list = parse(json);
                if (list.size() < 20) continue;
                FileOutputStream out = new FileOutputStream(cacheFile(c));
                out.write(json.getBytes("UTF-8"));
                out.close();
                p.edit().putLong("fetched", Clock.now()).apply();
                synchronized (Radio.class) { set(list); }
                return true;
            } catch (Exception e) {
                android.util.Log.w("TVLite", "stations " + url + " failed", e);
            }
        }
        return false;
    }

    static List<Station> parse(String json) throws Exception {
        JSONArray arr = new JSONObject(json).getJSONArray("stations");
        List<Station> out = new ArrayList<Station>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            JSONArray u = o.optJSONArray("u");
            if (u == null || u.length() == 0) continue;
            Station s = new Station();
            s.id = o.optString("id");
            s.name = o.optString("n").trim();
            s.country = o.optString("c");
            s.countryName = o.optString("cn");
            s.cat = o.optString("k");
            s.catName = o.optString("kn");
            s.hls = o.optBoolean("h");
            s.popularity = o.optInt("p");
            s.urls = new String[u.length()];
            for (int k = 0; k < u.length(); k++) s.urls[k] = u.getString(k);
            if (s.id.length() > 0 && s.name.length() > 0) out.add(s);
        }
        return out;
    }

    private static String read(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toString("UTF-8");
    }

    // ---------------------------------------------------------------- lists

    public static List<Station> byCat(Context c, String cat) {
        List<Station> r = new ArrayList<Station>();
        for (Station s : all(c)) if (cat.equals(s.cat)) r.add(s);
        return r;
    }

    public static List<Station> byCountry(Context c, String country) {
        List<Station> r = new ArrayList<Station>();
        for (Station s : all(c)) if (country.equals(s.country)) r.add(s);
        return r;
    }

    /** Countries with stations, Saudi Arabia first then by number of stations: {code, name}. */
    public static List<String[]> countries(Context c) {
        final Map<String, int[]> count = new LinkedHashMap<String, int[]>();
        final Map<String, String> names = new LinkedHashMap<String, String>();
        for (Station s : all(c)) {
            if (s.country.length() == 0) continue;
            int[] n = count.get(s.country);
            if (n == null) { n = new int[1]; count.put(s.country, n); names.put(s.country, s.countryName); }
            n[0]++;
        }
        List<String> codes = new ArrayList<String>(count.keySet());
        Collections.sort(codes, new Comparator<String>() {
            public int compare(String a, String b) {
                if (a.equals("SA")) return -1;
                if (b.equals("SA")) return 1;
                return count.get(b)[0] - count.get(a)[0];
            }
        });
        List<String[]> r = new ArrayList<String[]>();
        for (String code : codes) r.add(new String[]{code, names.get(code)});
        return r;
    }

    private static List<String> ids(Context c, String key) {
        List<String> r = new ArrayList<String>();
        for (String id : prefs(c).getString(key, "").split(",")) if (id.length() > 0) r.add(id);
        return r;
    }

    private static void saveIds(Context c, String key, List<String> ids) {
        StringBuilder sb = new StringBuilder();
        for (String id : ids) { if (sb.length() > 0) sb.append(','); sb.append(id); }
        prefs(c).edit().putString(key, sb.toString()).apply();
    }

    private static List<Station> stations(Context c, List<String> ids) {
        List<Station> r = new ArrayList<Station>();
        for (String id : ids) { Station s = byId(c, id); if (s != null) r.add(s); }
        return r;
    }

    public static List<Station> favorites(Context c) { return stations(c, ids(c, "fav")); }
    public static List<Station> recent(Context c) { return stations(c, ids(c, "recent")); }

    public static boolean isFavorite(Context c, String id) { return ids(c, "fav").contains(id); }

    /** Adds or removes a favourite; returns the new state. */
    public static boolean toggleFavorite(Context c, String id) {
        List<String> f = ids(c, "fav");
        boolean on = !f.remove(id);
        if (on) f.add(id);
        saveIds(c, "fav", f);
        return on;
    }

    public static void addRecent(Context c, String id) {
        List<String> r = ids(c, "recent");
        r.remove(id);
        r.add(0, id);
        while (r.size() > 20) r.remove(r.size() - 1);
        saveIds(c, "recent", r);
    }

    // ---------------------------------------------------------------- station health

    /** The link that last played for this station, tried first next time. */
    public static String goodUrl(Context c, String id) { return prefs(c).getString("ok_" + id, null); }

    /** The station played; url is the direct link that worked (null for a relayed one). */
    public static void markPlayed(Context c, String id, String url) {
        SharedPreferences.Editor e = prefs(c).edit().remove("fail_" + id);
        if (url != null) e.putString("ok_" + id, url);
        e.apply();
    }

    // Failure marks use "fail_": the old "bad_" marks came from the system MediaPlayer, which failed on stations ExoPlayer plays.

    /** None of the station's links worked. */
    public static void markFailed(Context c, String id) {
        prefs(c).edit().putLong("fail_" + id, Clock.now()).remove("ok_" + id).apply();
    }

    /** True when the station failed on its last try in the past three days (shown with a mark in the list). */
    public static boolean isBad(Context c, String id) {
        long t = prefs(c).getLong("fail_" + id, 0);
        return t != 0 && Clock.now() - t < 3 * DAY;
    }

    public static String last(Context c) { return prefs(c).getString("last", null); }
    public static void setLast(Context c, String id) { prefs(c).edit().putString("last", id).apply(); }

    /** The list the current station was picked from, so channel up/down moves within it. */
    public static List<String> playlist(Context c) { return ids(c, "playlist"); }
    public static void setPlaylist(Context c, List<Station> list) {
        List<String> ids = new ArrayList<String>();
        for (Station s : list) ids.add(s.id);
        saveIds(c, "playlist", ids);
    }

    /** The station before (dir -1) or after (dir 1) the given one in the current playlist. */
    public static Station step(Context c, String id, int dir) {
        List<String> pl = playlist(c);
        if (pl.isEmpty()) for (Station s : all(c)) pl.add(s.id);
        if (pl.isEmpty()) return null;
        int i = pl.indexOf(id);
        int n = pl.size();
        int j = i < 0 ? 0 : ((i + dir) % n + n) % n;
        return byId(c, pl.get(j));
    }
}
