package com.tvlite.home;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Plays a radio station in the background, so it keeps going on the home screen and in other apps.
 *
 * Playback uses ExoPlayer (Media3), not the system MediaPlayer: the old boxes' MediaPlayer can't play
 * fMP4 HLS or Ogg/Opus, won't follow https->http redirects and "plays" some HLS without sound.
 * Https uses the app's own certificate store (Net), so old boxes with outdated roots still connect.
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

    private ExoPlayer player;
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
        // The link that worked last time goes first.
        String good = Radio.goodUrl(this, s.id);
        if (good != null) for (String u : s.urls) {
            if (good.equals(u) || good.equals(u + ";") || good.equals(rootStream(u))
                    || good.equals("http://" + u.substring(u.indexOf("://") + 3))) { add(good); break; }
        }
        // ExoPlayer plays HLS (also fMP4), MP3, AAC/HE-AAC, Ogg/Opus, follows https<->http redirects and
        // uses the app's certificate store, so each link is tried as is first. Fallbacks: the plain-http
        // twin of an https link, and the local relay, which also opens .pls / .m3u playlists.
        for (String u : s.urls) {
            String http = u.startsWith("https://") ? "http://" + u.substring(8) : null;
            if (isPlaylistFile(u)) {
                add(relayUrl(u));
                add(u);
            } else {
                add(u);
                if (isServerRoot(u)) add(rootStream(u));        // SHOUTcast: "/;" is the stream itself
                if (http != null) add(http);
                if (!isHls(u)) add(relayUrl(u));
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

    private static String rootStream(String u) { return u.endsWith("/") ? u + ";" : u + "/;"; }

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

    private ExoPlayer newPlayer() {
        Net.init(this);
        Net.useForHttps();
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent(Radio.UA)
                .setConnectTimeoutMs(12000)
                .setReadTimeoutMs(30000)
                .setAllowCrossProtocolRedirects(true);
        DefaultMediaSourceFactory sources = new DefaultMediaSourceFactory(new DefaultDataSource.Factory(this, http));
        ExoPlayer p = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(sources)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build();
        p.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false);
        return p;
    }

    private void open(final String url) {
        state = CONNECTING;
        changed();
        try {
            final ExoPlayer p = newPlayer();
            player = p;
            p.addListener(new Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int s) {
                    if (p != player) return;
                    if (s == Player.STATE_READY && state != PLAYING) {
                        main.removeCallbacks(timeout);
                        p.setVolume(ducked ? 0.3f : 1f);
                        state = PLAYING;
                        // A relay link has a new port each time, so only a direct link is remembered.
                        if (station != null) Radio.markPlayed(RadioService.this, station.id,
                                url.startsWith("http://127.0.0.1:") ? null : url);
                        changed();
                    } else if (s == Player.STATE_ENDED) {
                        later(p, new Runnable() { public void run() { dropped(); } });  // the server closed the live stream
                    }
                }

                @Override
                public void onPlayerError(PlaybackException e) {
                    if (p != player) return;
                    android.util.Log.w("TVLite", "radio error " + e.getErrorCodeName() + ": " + url, e);
                    if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                        // Live HLS fell behind (slow network): jump back to the live edge.
                        p.seekToDefaultPosition();
                        p.prepare();
                        return;
                    }
                    later(p, new Runnable() { public void run() { dropped(); } });
                }
            });
            MediaItem.Builder item = new MediaItem.Builder().setUri(Uri.parse(url));
            if (isHls(url)) item.setMimeType(MimeTypes.APPLICATION_M3U8);
            p.setMediaItem(item.build());
            p.setPlayWhenReady(true);
            main.postDelayed(timeout, CONNECT_TIMEOUT);
            p.prepare();
        } catch (Exception e) {
            android.util.Log.w("TVLite", "radio open failed: " + url, e);
            main.post(new Runnable() { public void run() { tryNext(); } });
        }
    }

    /** Runs r on the next turn of the main loop (never release the player inside its own callback), if p is still current. */
    private void later(final ExoPlayer p, final Runnable r) {
        main.post(new Runnable() { public void run() { if (p == player) r.run(); } });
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
        ExoPlayer p = player;
        player = null;
        if (p != null) {
            try { p.release(); } catch (Exception ignored) { }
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
        try { if (player != null && state == PLAYING) player.setVolume(v); } catch (Exception ignored) { }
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

    private String relayUrl(String url) {
        try {
            if (relay == null) relay = new Relay(this);
            return "http://127.0.0.1:" + relay.port() + "/s?u=" + URLEncoder.encode(url, "UTF-8");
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

        private static String resolve(String base, String ref) throws Exception {
            return new java.net.URL(new java.net.URL(base), ref.trim()).toString();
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
