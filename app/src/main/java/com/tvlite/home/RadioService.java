package com.tvlite.home;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Plays a radio station in the background, so it keeps going on the home screen and in other apps.
 *
 * Old boxes (Android 5 to 7.0) lack newer root certificates, so an https stream is tried through a small
 * local relay that uses the app's own certificate store (Net), then over plain http, then as is.
 * The adhan pauses the radio and it comes back by itself afterwards.
 */
public class RadioService extends Service {

    public static final int IDLE = 0, CONNECTING = 1, PLAYING = 2, ADHAN = 3, FAILED = 4;

    private static final String ACTION_PLAY = "play", ACTION_STOP = "stop";
    private static final long CONNECT_TIMEOUT = 15000;

    private static RadioService instance;
    private static volatile int state = IDLE;
    private static volatile String stationId, stationName = "";
    private static volatile long sleepAt;
    private static Runnable listener;
    private static final Handler main = new Handler(Looper.getMainLooper());

    private MediaPlayer player;
    private Radio.Station station;
    private final List<String> candidates = new ArrayList<String>();
    private int attempt, drops;
    /** Channel up/down direction that started this station: when it fails we move on in that direction. */
    private int skipDir, skipped;
    private boolean ducked;
    private WifiManager.WifiLock wifiLock;
    private Relay relay;

    // ---------------------------------------------------------------- static API (main thread)

    public static int state() { return state; }
    /** True while the radio is on: playing, connecting, or waiting for the adhan to finish. */
    public static boolean isOn() { return state == PLAYING || state == CONNECTING || state == ADHAN; }
    public static String stationId() { return stationId; }
    public static String stationName() { return stationName; }

    public static String status() {
        switch (state) {
            case CONNECTING: return "جاري الاتصال…";
            case PLAYING: return "يبث الآن";
            case ADHAN: return "موقّف وقت الأذان";
            case FAILED: return "المحطة متوقفة من مصدرها الآن، جرّب غيرها";
            default: return "متوقف";
        }
    }

    /** Called on the main thread whenever the state changes. */
    public static void setListener(Runnable r) { listener = r; }

    private static void changed() {
        main.post(new Runnable() { public void run() { if (listener != null) listener.run(); } });
    }

    public static void play(Context c, String id) { play(c, id, 0, 0); }

    private static void play(Context c, String id, int dir, int skipped) {
        Intent i = new Intent(c, RadioService.class).setAction(ACTION_PLAY).putExtra("id", id)
                .putExtra("dir", dir).putExtra("skipped", skipped);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Exception e) {
            android.util.Log.w("TVLite", "radio start failed", e);
        }
    }

    public static void stop(Context c) {
        if (instance != null) instance.stopAll();
        else { state = IDLE; changed(); }
    }

    /** Play/stop key: stops if on, else plays the last station. */
    public static void toggle(Context c) {
        if (isOn()) { stop(c); return; }
        String id = stationId != null ? stationId : Radio.last(c);
        if (id == null && !Radio.all(c).isEmpty()) id = Radio.all(c).get(0).id;
        if (id != null) play(c, id);
    }

    /** Channel up/down: the next or previous station in the list it was picked from. */
    public static void step(Context c, int dir) {
        String id = stationId != null ? stationId : Radio.last(c);
        Radio.Station s = Radio.step(c, id, dir);
        if (s != null) play(c, s.id, dir, 0);
    }

    /** Sleep timer in minutes (0 = off). */
    public static void setSleep(int minutes) {
        sleepAt = minutes <= 0 ? 0 : System.currentTimeMillis() + minutes * 60000L;
        if (instance != null) instance.armSleep();
        changed();
    }

    /** Minutes left on the sleep timer, or 0. */
    public static int sleepLeft() {
        if (sleepAt == 0) return 0;
        long left = sleepAt - System.currentTimeMillis();
        return left <= 0 ? 0 : (int) ((left + 59999) / 60000);
    }

    /** The adhan is about to play: stop the stream (it is live, so we reconnect afterwards). */
    public static void pauseForAdhan() {
        main.post(new Runnable() {
            public void run() {
                RadioService s = instance;
                if (s == null || !(state == PLAYING || state == CONNECTING)) return;
                s.releasePlayer();
                state = ADHAN;
                changed();
                // Safety net: never stay silent for more than 20 minutes.
                main.postDelayed(resumeLater, 20 * 60 * 1000L);
            }
        });
    }

    private static final Runnable resumeLater = new Runnable() {
        public void run() { resumeAfterAdhan(); }
    };

    public static void resumeAfterAdhan() {
        main.post(new Runnable() {
            public void run() {
                main.removeCallbacks(resumeLater);
                RadioService s = instance;
                if (s == null || state != ADHAN || s.station == null) return;
                s.startStation(s.station);
            }
        });
    }

    // ---------------------------------------------------------------- service

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_PLAY.equals(intent.getAction())) {
            Radio.Station s = Radio.byId(this, intent.getStringExtra("id"));
            if (s != null) {
                stationId = s.id;
                stationName = s.name;
                skipDir = intent.getIntExtra("dir", 0);
                skipped = intent.getIntExtra("skipped", 0);
                foreground();
                Radio.setLast(this, s.id);
                Radio.addRecent(this, s.id);
                startStation(s);
                return START_NOT_STICKY;
            }
        }
        if (Build.VERSION.SDK_INT >= 26 && state == IDLE) foreground();
        if (intent == null || ACTION_STOP.equals(intent.getAction()) || station == null) stopAll();
        return START_NOT_STICKY;
    }

    private void startStation(Radio.Station s) {
        releasePlayer();
        main.removeCallbacks(resumeLater);
        station = s;
        candidates.clear();
        boolean oldCerts = Build.VERSION.SDK_INT < 25;
        // The link that worked last time goes first, then plain streams: some old boxes "play" HLS without any sound.
        String good = Radio.goodUrl(this, s.id);
        if (good != null) for (String u : s.urls) {
            if (good.equals(u) || good.equals(u + ";") || good.equals("http://" + u.substring(u.indexOf("://") + 3))) { add(good); break; }
        }
        List<String> urls = new ArrayList<String>();
        for (String u : s.urls) if (!isHls(u)) urls.add(u);
        for (String u : s.urls) if (isHls(u)) urls.add(u);
        for (String u : urls) {
            String http = u.startsWith("https://") ? "http://" + u.substring(8) : null;
            if (isPlaylistFile(u)) {
                // .pls / .m3u is a small text file that lists the real stream: the player can't open it, the relay can.
                add(relayUrl(u, false));
                add(u);
            } else if (isHls(u)) {
                // Android 5 and 6 often "play" HLS radio without sound, so there we join the
                // segments into one plain stream ourselves; the player's own HLS is the fallback.
                if (Build.VERSION.SDK_INT < 24) add(relayUrl(u, true));
                add(u);
                if (http != null) add(http);
                if (Build.VERSION.SDK_INT >= 24) add(relayUrl(u, true));
            } else if (http == null) {
                add(u);
                if (isServerRoot(u)) add(u + ";");               // SHOUTcast: "/;" is the stream itself
                add(relayUrl(u, false));                         // follows redirects to https and playlists
            } else if (oldCerts) {
                add(relayUrl(u, false));
                add(http);
                add(u);
            } else {
                add(u);
                add(relayUrl(u, false));
                add(http);
            }
        }
        attempt = 0;
        drops = 0;
        requestFocus();
        acquireWifi();
        armSleep();
        tryNext();
    }

    private void add(String u) { if (u != null && !candidates.contains(u)) candidates.add(u); }

    private static String path(String u) {
        String l = u.toLowerCase(Locale.US);
        int q = l.indexOf('?');
        return q < 0 ? l : l.substring(0, q);
    }

    private static boolean isHls(String u) { return path(u).endsWith(".m3u8") || u.toLowerCase(Locale.US).contains(".m3u8"); }

    private static boolean isPlaylistFile(String u) {
        String p = path(u);
        return p.endsWith(".pls") || p.endsWith(".m3u") || p.endsWith(".asx") || p.endsWith(".xspf");
    }

    /** http://host:port/ with nothing after it: a SHOUTcast/Icecast server root. */
    private static boolean isServerRoot(String u) {
        int slash = u.indexOf('/', u.indexOf("://") + 3);
        return slash < 0 || slash == u.length() - 1;
    }

    private final Runnable timeout = new Runnable() {
        public void run() {
            android.util.Log.w("TVLite", "radio timeout: " + current());
            tryNext();
        }
    };

    private String current() { return attempt > 0 && attempt <= candidates.size() ? candidates.get(attempt - 1) : ""; }

    private void tryNext() {
        releasePlayer();
        if (attempt >= candidates.size()) {
            if (station != null) Radio.markFailed(this, station.id);
            // Picked with channel up/down: move on to the next station instead of stopping on a dead one.
            if (skipDir != 0 && skipped < 8 && station != null) {
                Radio.Station next = Radio.step(this, station.id, skipDir);
                if (next != null && !next.id.equals(station.id)) {
                    play(this, next.id, skipDir, skipped + 1);
                    return;
                }
            }
            state = FAILED;
            changed();
            stopService();
            return;
        }
        open(candidates.get(attempt++));
    }

    private void open(final String url) {
        state = CONNECTING;
        changed();
        try {
            final MediaPlayer mp = new MediaPlayer();
            player = mp;
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            Map<String, String> headers = new HashMap<String, String>();
            headers.put("User-Agent", Radio.UA);
            mp.setDataSource(this, Uri.parse(url), headers);
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                public void onPrepared(MediaPlayer m) {
                    if (m != player) return;
                    main.removeCallbacks(timeout);
                    float v = ducked ? 0.3f : 1f;
                    m.setVolume(v, v);
                    m.start();
                    state = PLAYING;
                    drops = 0;
                    // A relay link has a new port each time, so only a direct link is remembered.
                    if (station != null) Radio.markPlayed(RadioService.this, station.id,
                            url.startsWith("http://127.0.0.1:") ? null : url);
                    changed();
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                public boolean onError(MediaPlayer m, int what, int extra) {
                    if (m != player) return true;
                    android.util.Log.w("TVLite", "radio error " + what + "/" + extra + ": " + url);
                    dropped();
                    return true;
                }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                public void onCompletion(MediaPlayer m) { if (m == player) dropped(); }
            });
            main.postDelayed(timeout, CONNECT_TIMEOUT);
            mp.prepareAsync();
        } catch (Exception e) {
            android.util.Log.w("TVLite", "radio open failed: " + url, e);
            main.post(new Runnable() { public void run() { tryNext(); } });
        }
    }

    /** An error while connecting moves to the next link; a stream that dropped while playing reconnects. */
    private void dropped() {
        main.removeCallbacks(timeout);
        if (state == PLAYING && drops < 5) {
            drops++;
            releasePlayer();
            state = CONNECTING;
            changed();
            final String url = current();
            main.postDelayed(new Runnable() {
                public void run() { if (state == CONNECTING && player == null) open(url); }
            }, 2000);
            return;
        }
        tryNext();
    }

    private void releasePlayer() {
        main.removeCallbacks(timeout);
        MediaPlayer mp = player;
        player = null;
        if (mp != null) {
            try { mp.reset(); } catch (Exception ignored) { }
            try { mp.release(); } catch (Exception ignored) { }
        }
    }

    private void stopAll() {
        releasePlayer();
        main.removeCallbacks(resumeLater);
        state = IDLE;
        sleepAt = 0;
        changed();
        stopService();
    }

    private void stopService() {
        main.removeCallbacks(sleepTick);
        abandonFocus();
        releaseWifi();
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        releasePlayer();
        abandonFocus();
        releaseWifi();
        main.removeCallbacks(sleepTick);
        if (relay != null) relay.close();
        relay = null;
        if (instance == this) instance = null;
        if (state != FAILED) state = IDLE;
        changed();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ---------------------------------------------------------------- sleep timer

    private final Runnable sleepTick = new Runnable() {
        public void run() {
            if (sleepAt == 0) return;
            if (System.currentTimeMillis() >= sleepAt) { stopAll(); return; }
            changed();
            main.postDelayed(this, 30000);
        }
    };

    private void armSleep() {
        main.removeCallbacks(sleepTick);
        if (sleepAt != 0) main.post(sleepTick);
    }

    // ---------------------------------------------------------------- audio focus, wifi, notification

    private final AudioManager.OnAudioFocusChangeListener focus = new AudioManager.OnAudioFocusChangeListener() {
        public void onAudioFocusChange(int change) {
            if (change == AudioManager.AUDIOFOCUS_LOSS) {
                stopAll();                                   // another app started playing
            } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                    || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                // Never go fully silent: some boxes take transient focus and never give it back.
                ducked = true;
                setVolume(0.3f);
                main.removeCallbacks(unduck);
                main.postDelayed(unduck, 60000);
            } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
                ducked = false;
                setVolume(1f);
            }
        }
    };

    private final Runnable unduck = new Runnable() {
        public void run() { ducked = false; setVolume(1f); }
    };

    private void setVolume(float v) {
        try { if (player != null && state == PLAYING) player.setVolume(v, v); } catch (Exception ignored) { }
    }

    @SuppressWarnings("deprecation")
    private void requestFocus() {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am != null) am.requestAudioFocus(focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        ducked = false;
    }

    @SuppressWarnings("deprecation")
    private void abandonFocus() {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am != null) am.abandonAudioFocus(focus);
    }

    private void acquireWifi() {
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm == null) return;
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL, "tvlite:radio");
                wifiLock.setReferenceCounted(false);
            }
            wifiLock.acquire();
        } catch (Exception ignored) { }
    }

    private void releaseWifi() {
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) { }
    }

    @SuppressWarnings("deprecation")
    private void foreground() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(
                    new NotificationChannel("radio", "الراديو", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, "radio");
        } else {
            b = new Notification.Builder(this);
        }
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = PendingIntent.getActivity(this, 3, new Intent(this, RadioActivity.class), flags);
        Notification n = b.setSmallIcon(getApplicationInfo().icon)
                .setContentTitle("📻 " + stationName)
                .setContentText("الراديو في شاشتي")
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        try {
            startForeground(8, n);
        } catch (Exception e) {
            android.util.Log.w("TVLite", "radio foreground failed", e);
        }
    }

    // ---------------------------------------------------------------- https relay for old boxes

    private String relayUrl(String url, boolean hls) {
        try {
            if (relay == null) relay = new Relay(this);
            return "http://127.0.0.1:" + relay.port() + (hls ? "/h" : "/s") + "?u=" + URLEncoder.encode(url, "UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    /** Fetches an https stream with the app's certificate store and hands it to the player over local http. */
    private static final class Relay implements Runnable {
        private final ServerSocket server;
        private final Context context;

        Relay(Context c) throws Exception {
            context = c.getApplicationContext();
            server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            Thread t = new Thread(this, "radio-relay");
            t.setDaemon(true);
            t.start();
        }

        int port() { return server.getLocalPort(); }

        void close() { try { server.close(); } catch (Exception ignored) { } }

        public void run() {
            while (!server.isClosed()) {
                try {
                    final Socket s = server.accept();
                    new Thread(new Runnable() { public void run() { serve(s); } }, "radio-relay-conn").start();
                } catch (Exception e) {
                    if (server.isClosed()) return;
                }
            }
        }

        private void serve(Socket s) {
            HttpURLConnection c = null;
            try {
                s.setSoTimeout(30000);
                InputStream in = s.getInputStream();
                String request = readHead(in);
                String line = request.split("\r\n", 2)[0];
                int q = line.indexOf("?u=");
                int sp = line.lastIndexOf(' ');
                if (q < 0 || sp <= q) throw new Exception("bad request");
                String url = URLDecoder.decode(line.substring(q + 3, sp), "UTF-8");
                Net.init(context);
                if (line.contains(" /h?")) { serveHls(s.getOutputStream(), url); return; }
                OutputStream out = s.getOutputStream();
                int code = 0;
                for (int hop = 0; hop < 8; hop++) {
                    c = Net.open(url);
                    c.setRequestProperty("User-Agent", Radio.UA);
                    c.setInstanceFollowRedirects(false);
                    code = c.getResponseCode();
                    if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                        url = new java.net.URL(new java.net.URL(url), c.getHeaderField("Location")).toString();
                        c.disconnect();
                        c = null;
                        continue;
                    }
                    // A .pls / .m3u playlist names the real stream: open that instead.
                    if (code == 200 && isPlaylist(url, c.getContentType())) {
                        String next = firstEntry(url, readSome(c.getInputStream(), 65536));
                        c.disconnect();
                        c = null;
                        if (next == null) break;
                        url = next;
                        continue;
                    }
                    break;
                }
                if (c == null || code != 200) {
                    out.write(("HTTP/1.0 502 Bad Gateway\r\nConnection: close\r\n\r\n").getBytes("US-ASCII"));
                    out.flush();
                    return;
                }
                String type = c.getContentType();
                out.write(("HTTP/1.0 200 OK\r\nContent-Type: " + (type == null ? "audio/mpeg" : type)
                        + "\r\nConnection: close\r\n\r\n").getBytes("US-ASCII"));
                InputStream src = c.getInputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = src.read(buf)) > 0) out.write(buf, 0, n);
            } catch (Exception ignored) {
                // the player closed the connection or the station dropped
            } finally {
                if (c != null) try { c.disconnect(); } catch (Exception ignored) { }
                try { s.close(); } catch (Exception ignored) { }
            }
        }

        // ------------------------------------------------------------ .pls / .m3u playlists

        private static boolean isPlaylist(String url, String type) {
            String t = type == null ? "" : type.toLowerCase(Locale.US);
            if (t.contains("scpls") || t.contains("x-mpegurl") || t.contains("audio/mpegurl") || t.contains("x-ms-asf")
                    || t.contains("xspf")) return true;
            return isPlaylistFile(url) && !t.startsWith("audio/mpeg") && !t.startsWith("audio/aac");
        }

        private static String readSome(InputStream in, int max) throws Exception {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while (out.size() < max && (n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return out.toString("UTF-8");
        }

        /** The first stream link in a .pls, .m3u, .asx or .xspf playlist, or null. */
        private static String firstEntry(String base, String text) {
            if (text.contains("#EXT-X-")) return null;                     // HLS, not a simple playlist
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(?i)(?:^File\\d+=|href=\"|<location>)\\s*(https?://[^\\s\"<]+)|^(https?://\\S+)", java.util.regex.Pattern.MULTILINE)
                    .matcher(text);
            while (m.find()) {
                String u = m.group(1) != null ? m.group(1) : m.group(2);
                try { return resolve(base, u.replace("&amp;", "&")); } catch (Exception ignored) { }
            }
            return null;
        }

        // ------------------------------------------------------------ HLS joined into one stream

        private static byte[] fetch(String url) throws Exception {
            HttpURLConnection c = Net.open(url);
            c.setRequestProperty("User-Agent", Radio.UA);
            try {
                int code = c.getResponseCode();
                if (code != 200) throw new Exception("HTTP " + code + " " + url);
                InputStream in = c.getInputStream();
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close();
                return out.toByteArray();
            } finally {
                c.disconnect();
            }
        }

        private static String resolve(String base, String ref) throws Exception {
            return new java.net.URL(new java.net.URL(base), ref.trim()).toString();
        }

        /** Follows a master playlist to its audio (lowest bandwidth) media playlist. */
        private static String mediaPlaylist(String url) throws Exception {
            for (int depth = 0; depth < 3; depth++) {
                String text = new String(fetch(url), "UTF-8");
                if (!text.contains("#EXT-X-STREAM-INF")) return url;
                String best = null;
                long bestBw = Long.MAX_VALUE;
                String[] lines = text.split("\\r?\\n");
                for (int i = 0; i < lines.length; i++) {
                    if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue;
                    long bw = Long.MAX_VALUE - 1;
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("BANDWIDTH=(\\d+)").matcher(lines[i]);
                    if (m.find()) bw = Long.parseLong(m.group(1));
                    for (int j = i + 1; j < lines.length; j++) {
                        String l = lines[j].trim();
                        if (l.length() == 0 || l.startsWith("#")) continue;
                        if (bw < bestBw) { bestBw = bw; best = resolve(url, l); }
                        break;
                    }
                }
                if (best == null) return url;
                url = best;
            }
            return url;
        }

        /** Strips the ID3 timestamp tag that starts each packed-audio (.aac) segment. */
        private static int skipId3(byte[] b) {
            int off = 0;
            while (b.length - off > 10 && b[off] == 'I' && b[off + 1] == 'D' && b[off + 2] == '3') {
                int size = ((b[off + 6] & 0x7f) << 21) | ((b[off + 7] & 0x7f) << 14) | ((b[off + 8] & 0x7f) << 7) | (b[off + 9] & 0x7f);
                off += 10 + size + ((b[off + 5] & 0x10) != 0 ? 10 : 0);
            }
            return Math.min(off, b.length);
        }

        private void serveHls(OutputStream out, String url) throws Exception {
            String media = mediaPlaylist(url);
            long nextSeq = -1;
            boolean headerSent = false;
            java.util.Set<String> sentUris = new java.util.HashSet<String>();
            while (true) {
                String text = new String(fetch(media), "UTF-8");
                if (text.contains("#EXT-X-MAP") || text.contains("METHOD=AES") || text.contains("METHOD=SAMPLE-AES")) {
                    throw new Exception("unsupported HLS");        // fMP4 or encrypted: let the player try
                }
                long seq = 0;
                int target = 6;
                List<String> segs = new ArrayList<String>();
                for (String raw : text.split("\\r?\\n")) {
                    String l = raw.trim();
                    if (l.startsWith("#EXT-X-MEDIA-SEQUENCE:")) seq = Long.parseLong(l.substring(22).trim());
                    else if (l.startsWith("#EXT-X-TARGETDURATION:")) target = Math.max(1, (int) Double.parseDouble(l.substring(22).trim()));
                    else if (l.length() > 0 && !l.startsWith("#")) segs.add(resolve(media, l));
                }
                if (segs.isEmpty()) throw new Exception("empty playlist");
                if (nextSeq > seq + segs.size() + 10) nextSeq = -1;                 // the stream restarted its numbering
                if (nextSeq < 0) nextSeq = Math.max(seq, seq + segs.size() - 3);  // start near live, 3 segments back
                boolean ended = text.contains("#EXT-X-ENDLIST");
                for (int i = 0; i < segs.size(); i++) {
                    long n = seq + i;
                    String u = segs.get(i);
                    if (n < nextSeq || sentUris.contains(u)) continue;
                    byte[] b = fetch(u);
                    int off = skipId3(b);
                    if (!headerSent) {
                        // MPEG-TS, ADTS AAC or plain MP3 frames (some radio HLS carries .mp3 segments).
                        boolean ts = b.length > off && b[off] == 0x47;
                        boolean adts = b.length > off + 1 && (b[off] & 0xFF) == 0xFF && (b[off + 1] & 0xF6) == 0xF0;
                        boolean mp3 = !ts && !adts && b.length > off + 1 && (b[off] & 0xFF) == 0xFF && (b[off + 1] & 0xE0) == 0xE0;
                        out.write(("HTTP/1.0 200 OK\r\nContent-Type: " + (ts ? "video/mp2t" : mp3 ? "audio/mpeg" : "audio/aac")
                                + "\r\nConnection: close\r\n\r\n").getBytes("US-ASCII"));
                        headerSent = true;
                    }
                    out.write(b, off, b.length - off);
                    out.flush();
                    nextSeq = n + 1;
                    sentUris.add(u);
                    if (sentUris.size() > 200) sentUris.clear();
                }
                if (ended) return;
                Thread.sleep(Math.max(1000, target * 500L));
            }
        }

        private static String readHead(InputStream in) throws Exception {
            StringBuilder sb = new StringBuilder();
            int b;
            while ((b = in.read()) >= 0) {
                sb.append((char) b);
                int n = sb.length();
                if (n >= 4 && sb.charAt(n - 1) == '\n' && sb.charAt(n - 2) == '\r' && sb.charAt(n - 3) == '\n') break;
                if (n > 8192) break;
            }
            return sb.toString();
        }
    }
}
