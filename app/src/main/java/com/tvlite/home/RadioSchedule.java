package com.tvlite.home;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/**
 * Scheduled radio: turns a station on at a set time, for a set length (then the sleep timer stops it),
 * every day or once. Keeps exactly one alarm set, for the nearest start.
 */
public final class RadioSchedule {

    public static final String ACTION = "com.tvlite.home.RADIO_SCHEDULE";
    private static final String EXTRA_ID = "sid";

    private RadioSchedule() {}

    public static final class Item {
        public long id;
        public String stationId, stationName;
        public int hour, minute;     // Saudi time
        public int minutes;          // how long it plays; 0 = until stopped
        public boolean daily;
        public long once;            // for a one-off: the start time (millis), 0 once fired

        JSONObject json() throws Exception {
            return new JSONObject().put("id", id).put("st", stationId).put("sn", stationName)
                    .put("h", hour).put("m", minute).put("len", minutes).put("daily", daily).put("once", once);
        }

        static Item from(JSONObject o) {
            Item s = new Item();
            s.id = o.optLong("id");
            s.stationId = o.optString("st");
            s.stationName = o.optString("sn");
            s.hour = o.optInt("h");
            s.minute = o.optInt("m");
            s.minutes = o.optInt("len");
            s.daily = o.optBoolean("daily", true);
            s.once = o.optLong("once");
            return s;
        }

        /** Next start after now, or 0 if a one-off has passed. */
        public long next(long now) {
            if (!daily) return once > now ? once : 0;
            return nextAt(hour, minute, now);
        }

        public String label() {
            String t = time(hour, minute) + "  ·  " + stationName;
            t += "  ·  " + (minutes == 0 ? "بدون إيقاف" : "لمدة " + length(minutes));
            t += "  ·  " + (daily ? "كل يوم" : "مرة وحدة");
            return t;
        }
    }

    public static long nextAt(int hour, int minute, long now) {
        Calendar c = Clock.cal();
        c.setTimeInMillis(now);
        c.set(Calendar.HOUR_OF_DAY, hour);
        c.set(Calendar.MINUTE, minute);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        if (c.getTimeInMillis() <= now + 1000) c.add(Calendar.DAY_OF_MONTH, 1);
        return c.getTimeInMillis();
    }

    public static String time(int h, int m) {
        int h12 = h % 12 == 0 ? 12 : h % 12;
        String part = h < 12 ? (h < 4 ? "فجراً" : "صباحاً") : h < 18 ? (h < 15 ? "ظهراً" : "عصراً") : "مساءً";
        return h12 + ":" + (m < 10 ? "0" : "") + m + " " + part;
    }

    public static String length(int m) {
        if (m < 60) return m + " دقيقة";
        if (m == 60) return "ساعة";
        if (m == 90) return "ساعة ونص";
        if (m == 120) return "ساعتين";
        if (m % 60 == 0) return (m / 60) + " ساعات";
        return m + " دقيقة";
    }

    // ---------------------------------------------------------------- storage

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("radio", Context.MODE_PRIVATE);
    }

    public static List<Item> all(Context c) {
        List<Item> out = new ArrayList<Item>();
        try {
            JSONArray a = new JSONArray(prefs(c).getString("schedules", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(Item.from(a.getJSONObject(i)));
        } catch (Exception ignored) { }
        return out;
    }

    private static void save(Context c, List<Item> list) {
        JSONArray a = new JSONArray();
        try { for (Item s : list) a.put(s.json()); } catch (Exception ignored) { }
        prefs(c).edit().putString("schedules", a.toString()).apply();
        scheduleNext(c);
    }

    public static void add(Context c, Item s) {
        List<Item> list = all(c);
        s.id = System.currentTimeMillis();
        if (!s.daily) s.once = nextAt(s.hour, s.minute, Clock.now());
        list.add(s);
        // Only starts from now on count (a time earlier today must not start it right away).
        prefs(c).edit().putLong("sched_done_" + s.id, Clock.now()).apply();
        save(c, list);
    }

    public static void remove(Context c, long id) {
        List<Item> list = all(c);
        for (int i = list.size() - 1; i >= 0; i--) if (list.get(i).id == id) list.remove(i);
        prefs(c).edit().remove("sched_done_" + id).apply();
        save(c, list);
    }

    /** The nearest upcoming start, or null. */
    public static Item upcoming(Context c) {
        long now = Clock.now(), best = 0;
        Item pick = null;
        for (Item s : all(c)) {
            long at = s.next(now);
            if (at > 0 && (best == 0 || at < best)) { best = at; pick = s; }
        }
        return pick;
    }

    // ---------------------------------------------------------------- alarm

    private static PendingIntent pending(Context c, long id) {
        Intent i = new Intent(c, AdhanReceiver.class).setAction(ACTION).putExtra(EXTRA_ID, id);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(c, 3, i, flags);
    }

    public static void scheduleNext(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long now = Clock.now(), best = 0;
        Item pick = null;
        for (Item s : all(c)) {
            long at = s.next(now);
            if (at > 0 && (best == 0 || at < best)) { best = at; pick = s; }
        }
        if (pick == null) { am.cancel(pending(c, 0)); return; }
        PendingIntent pi = pending(c, pick.id);
        long at = Clock.toSystem(best);
        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else if (Build.VERSION.SDK_INT >= 23) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (SecurityException e) {
            am.set(AlarmManager.RTC_WAKEUP, at, pi);
        }
    }

    /** The alarm went off: start whatever is due (the alarm may be late, so check them all). */
    public static void onAlarm(Context c, Intent intent) {
        checkDue(c);
        scheduleNext(c);
    }

    /** The most recent start of this schedule at or before now, or 0. */
    private static long lastStart(Item s, long now) {
        if (!s.daily) return s.once > 0 && s.once <= now ? s.once : 0;
        return nextAt(s.hour, s.minute, now) - 24 * 3600 * 1000L;   // Saudi time has no DST
    }

    /**
     * Starts any schedule whose start time has come and that has not been started yet.
     * Called by the alarm and also every minute while شاشتي is on screen, so a late or
     * blocked alarm (Android 12+ limits them) still turns the radio on.
     */
    public static void checkDue(Context c) {
        long now = Clock.now();
        SharedPreferences p = prefs(c);
        List<Item> list = all(c);
        boolean changed = false;
        for (int i = list.size() - 1; i >= 0; i--) {
            Item s = list.get(i);
            long start = lastStart(s, now);
            if (start == 0) continue;
            // Still worth starting: inside its play time (or the first half hour when it has no length).
            long window = (s.minutes > 0 ? s.minutes : 30) * 60000L;
            long done = p.getLong("sched_done_" + s.id, 0);
            if (start > done && now - start < window) {
                p.edit().putLong("sched_done_" + s.id, start).commit();
                int left = s.minutes > 0 ? (int) Math.max(1, (start + s.minutes * 60000L - now + 30000) / 60000) : 0;
                RadioService.setSleep(left);
                RadioService.play(c, s.stationId);
                android.util.Log.i("TVLite", "scheduled radio start: " + s.stationId);
            }
            if (!s.daily && now >= s.once) { list.remove(i); changed = true; }
        }
        if (changed) save(c, list);
    }
}
