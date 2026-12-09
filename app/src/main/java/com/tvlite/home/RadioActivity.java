package com.tvlite.home;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Radio screen, driven by the remote: categories on the right, stations on the left.
 * OK plays, long OK or MENU adds to favourites, CH+/CH- change station, BACK leaves (the radio keeps playing).
 */
public class RadioActivity extends Activity {

    private static final int[] SLEEP = {15, 30, 45, 60, 90, 120};

    private final Handler handler = new Handler();
    private final List<Object[]> cats = new ArrayList<Object[]>();   // {label, kind, key}
    private List<Radio.Station> shown = new ArrayList<Radio.Station>();
    private int catIndex = -1;

    private ListView catList;
    private GridView grid;
    private TextView empty, npName, npStatus, playBtn, favBtn, sleepBtn;
    private BaseAdapter catAdapter, stationAdapter;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);
        setContentView(build());
        buildCats();
        int start = 0;
        if (Radio.favorites(this).isEmpty()) {
            for (int i = 0; i < cats.size(); i++) if ("SA".equals(cats.get(i)[2])) { start = i; break; }
        }
        catList.setSelection(start);
        showCategory(start);
        focusPlaying();
        new Thread(new Runnable() {
            public void run() {
                if (!Radio.refresh(RadioActivity.this)) return;
                handler.post(new Runnable() {
                    public void run() {
                        int keep = catIndex;
                        buildCats();
                        showCategory(Math.min(Math.max(keep, 0), cats.size() - 1));
                    }
                });
            }
        }).start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        RadioService.setListener(new Runnable() { public void run() { refreshNowPlaying(); } });
        refreshNowPlaying();
        handler.post(sleepTick);
    }

    @Override
    protected void onPause() {
        RadioService.setListener(null);
        handler.removeCallbacks(sleepTick);
        super.onPause();
    }

    private final Runnable sleepTick = new Runnable() {
        public void run() {
            updateSleepLabel();
            handler.postDelayed(this, 20000);
        }
    };

    // ---------------------------------------------------------------- layout

    private View build() {
        Context c = this;
        FrameLayout root = new FrameLayout(c);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.setBackgroundDrawable(Backgrounds.gradient("g:0"));

        LinearLayout main = Ui.column(c);
        int pad = Ui.dp(c, 22);
        main.setPadding(pad, Ui.dp(c, 16), pad, Ui.dp(c, 10));
        root.addView(main, new FrameLayout.LayoutParams(-1, -1));

        // header: title | now playing | buttons
        LinearLayout head = Ui.row(c);
        TextView title = Ui.text(c, 26, Ui.TEXT, true);
        title.setText("📻  الراديو");
        head.addView(title, Ui.lp(-2, -2, 0));

        LinearLayout np = Ui.card(c);
        np.setPadding(Ui.dp(c, 14), Ui.dp(c, 8), Ui.dp(c, 14), Ui.dp(c, 8));
        npName = Ui.text(c, 18, Ui.TEXT, true);
        npName.setEllipsize(TextUtils.TruncateAt.END);
        npStatus = Ui.text(c, 13, Ui.MUTED, false);
        npStatus.setPadding(0, Ui.dp(c, 4), 0, 0);
        np.addView(npName);
        np.addView(npStatus);
        LinearLayout.LayoutParams nplp = Ui.lp(0, -2, 1);
        nplp.setMargins(Ui.dp(c, 18), 0, Ui.dp(c, 10), 0);
        head.addView(np, nplp);

        playBtn = button(new View.OnClickListener() {
            public void onClick(View v) { RadioService.toggle(RadioActivity.this); }
        });
        favBtn = button(new View.OnClickListener() {
            public void onClick(View v) {
                String id = RadioService.stationId() != null ? RadioService.stationId() : Radio.last(RadioActivity.this);
                if (id != null) toggleFav(id);
            }
        });
        sleepBtn = button(new View.OnClickListener() {
            public void onClick(View v) { pickSleep(); }
        });
        head.addView(playBtn);
        head.addView(favBtn);
        head.addView(sleepBtn);
        main.addView(head, Ui.lp(-1, -2, 0));

        // body: categories | stations
        LinearLayout body = Ui.row(c);
        body.setGravity(Gravity.TOP);
        body.setPadding(0, Ui.dp(c, 12), 0, 0);

        catList = new ListView(c);
        catList.setDivider(null);
        catList.setSelector(Ui.round(c, Ui.CARD_HI, 10));
        catList.setBackgroundDrawable(Ui.round(c, 0x22000000, 14));
        catList.setPadding(Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6));
        catList.setClipToPadding(false);
        catAdapter = new BaseAdapter() {
            public int getCount() { return cats.size(); }
            public Object getItem(int i) { return cats.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View v, ViewGroup parent) {
                TextView t = v instanceof TextView ? (TextView) v : Ui.text(RadioActivity.this, 16, Ui.TEXT, false);
                t.setPadding(Ui.dp(t.getContext(), 14), Ui.dp(t.getContext(), 11), Ui.dp(t.getContext(), 14), Ui.dp(t.getContext(), 11));
                t.setText((String) cats.get(i)[0]);
                t.setTextColor(i == catIndex ? Ui.ACCENT : Ui.TEXT);
                t.setTypeface(null, i == catIndex ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
                return t;
            }
        };
        catList.setAdapter(catAdapter);
        catList.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (catList.hasFocus()) showCategory(pos);
            }
            public void onNothingSelected(AdapterView<?> p) { }
        });
        catList.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                showCategory(pos);
                if (!shown.isEmpty()) grid.requestFocus();
            }
        });
        body.addView(catList, new LinearLayout.LayoutParams(Ui.dp(c, 230), -1));

        FrameLayout right = new FrameLayout(c);
        grid = new GridView(c);
        grid.setNumColumns(3);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setHorizontalSpacing(Ui.dp(c, 8));
        grid.setVerticalSpacing(Ui.dp(c, 8));
        android.graphics.drawable.GradientDrawable sel = Ui.round(c, 0x332E7D5B, 12);
        sel.setStroke(Ui.dp(c, 3), Ui.ACCENT);
        grid.setSelector(sel);
        grid.setDrawSelectorOnTop(true);
        grid.setPadding(Ui.dp(c, 4), 0, Ui.dp(c, 4), Ui.dp(c, 4));
        grid.setClipToPadding(false);
        stationAdapter = new BaseAdapter() {
            public int getCount() { return shown.size(); }
            public Object getItem(int i) { return shown.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View v, ViewGroup parent) { return stationView(shown.get(i), v); }
        };
        grid.setAdapter(stationAdapter);
        grid.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                if (pos < 0 || pos >= shown.size()) return;
                Radio.setPlaylist(RadioActivity.this, shown);
                RadioService.play(RadioActivity.this, shown.get(pos).id);
            }
        });
        grid.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            public boolean onItemLongClick(AdapterView<?> p, View v, int pos, long id) {
                if (pos >= 0 && pos < shown.size()) toggleFav(shown.get(pos).id);
                return true;
            }
        });
        right.addView(grid, new FrameLayout.LayoutParams(-1, -1));
        empty = Ui.text(c, 17, Ui.MUTED, false);
        empty.setSingleLine(false);
        empty.setGravity(Gravity.CENTER);
        empty.setVisibility(View.GONE);
        right.addView(empty, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout.LayoutParams rlp = Ui.lp(0, -1, 1);
        rlp.setMargins(Ui.dp(c, 12), 0, 0, 0);
        body.addView(right, rlp);
        main.addView(body, Ui.lp(-1, 0, 1));

        TextView hint = Ui.text(c, 13, Ui.MUTED, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, Ui.dp(c, 8), 0, 0);
        hint.setText("OK تشغيل  ·  🌙 فوق: مؤقت الإيقاف  ·  ضغطة طويلة أو زر القائمة: مفضلة  ·  CH+ / CH-: المحطة التالية  ·  رجوع: الراديو يكمل بالخلفية");
        main.addView(hint, Ui.lp(-1, -2, 0));
        return root;
    }

    private TextView button(View.OnClickListener l) {
        Context c = this;
        final TextView b = Ui.text(c, 16, Ui.TEXT, true);
        b.setGravity(Gravity.CENTER);
        b.setFocusable(true);
        b.setClickable(true);
        b.setPadding(Ui.dp(c, 14), Ui.dp(c, 10), Ui.dp(c, 14), Ui.dp(c, 10));
        b.setBackgroundDrawable(Ui.round(c, Ui.CARD, 12));
        b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            public void onFocusChange(View v, boolean has) {
                v.setBackgroundDrawable(Ui.round(v.getContext(), has ? Ui.CARD_HI : Ui.CARD, 12));
            }
        });
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = Ui.lp(-2, -2, 0);
        lp.setMargins(Ui.dp(c, 4), 0, Ui.dp(c, 4), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private static int badgeColor(String cat) {
        if ("quran".equals(cat)) return 0xFF1E8449;
        if ("news".equals(cat)) return 0xFFC0392B;
        if ("religious".equals(cat)) return 0xFF16A085;
        if ("music".equals(cat)) return 0xFF8E44AD;
        if ("talk".equals(cat)) return 0xFF2E86C1;
        if ("kids".equals(cat)) return 0xFFD68910;
        return 0xFF566573;
    }

    private View stationView(Radio.Station s, View reuse) {
        Context c = this;
        LinearLayout row;
        TextView badge, name, sub;
        if (reuse instanceof LinearLayout && reuse.getTag() instanceof TextView[]) {
            row = (LinearLayout) reuse;
            TextView[] t = (TextView[]) reuse.getTag();
            badge = t[0]; name = t[1]; sub = t[2];
        } else {
            row = Ui.row(c);
            row.setPadding(Ui.dp(c, 10), Ui.dp(c, 9), Ui.dp(c, 10), Ui.dp(c, 9));
            row.setBackgroundDrawable(Ui.round(c, Ui.CARD, 12));
            badge = Ui.text(c, 18, Ui.TEXT, true);
            badge.setGravity(Gravity.CENTER);
            row.addView(badge, new LinearLayout.LayoutParams(Ui.dp(c, 40), Ui.dp(c, 40)));
            LinearLayout col = Ui.column(c);
            col.setPadding(Ui.dp(c, 10), 0, 0, 0);
            name = Ui.text(c, 15, Ui.TEXT, true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            sub = Ui.text(c, 12, Ui.MUTED, false);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setPadding(0, Ui.dp(c, 4), 0, 0);
            col.addView(name, Ui.lp(-1, -2, 0));
            col.addView(sub, Ui.lp(-1, -2, 0));
            row.addView(col, Ui.lp(0, -2, 1));
            row.setTag(new TextView[]{badge, name, sub});
        }
        boolean playing = s.id.equals(RadioService.stationId()) && RadioService.isOn();
        String first = s.name.length() > 0 ? s.name.substring(0, s.name.offsetByCodePoints(0, 1)) : "?";
        badge.setText(playing ? "▶" : first.toUpperCase());
        badge.setBackgroundDrawable(Ui.round(c, playing ? 0xFFE67E22 : badgeColor(s.cat), 20));
        name.setText((Radio.isFavorite(c, s.id) ? "★ " : "") + s.name);
        name.setTextColor(playing ? Ui.ACCENT : Ui.TEXT);
        sub.setText(s.countryName + " · " + s.catName);
        return row;
    }

    // ---------------------------------------------------------------- categories

    private void buildCats() {
        cats.clear();
        cats.add(new Object[]{"★  المفضلة", "fav", ""});
        cats.add(new Object[]{"🕘  استمعت مؤخراً", "recent", ""});
        for (String[] k : Radio.CATS) {
            int n = Radio.byCat(this, k[0]).size();
            if (n > 0) cats.add(new Object[]{k[1] + "  (" + n + ")", "cat", k[0]});
        }
        for (String[] co : Radio.countries(this)) {
            int n = Radio.byCountry(this, co[0]).size();
            cats.add(new Object[]{"🌍 " + co[1] + "  (" + n + ")", "country", co[0]});
        }
        cats.add(new Object[]{"الكل  (" + Radio.all(this).size() + ")", "all", ""});
        catAdapter.notifyDataSetChanged();
    }

    private List<Radio.Station> listFor(Object[] cat) {
        String kind = (String) cat[1], key = (String) cat[2];
        if ("fav".equals(kind)) return Radio.favorites(this);
        if ("recent".equals(kind)) return Radio.recent(this);
        if ("cat".equals(kind)) return Radio.byCat(this, key);
        if ("country".equals(kind)) return Radio.byCountry(this, key);
        return new ArrayList<Radio.Station>(Radio.all(this));
    }

    private void showCategory(int i) {
        if (i < 0 || i >= cats.size()) return;
        boolean same = i == catIndex;
        catIndex = i;
        shown = listFor(cats.get(i));
        stationAdapter.notifyDataSetChanged();
        catAdapter.notifyDataSetChanged();
        if (!same) grid.setSelection(0);
        String kind = (String) cats.get(i)[1];
        if (shown.isEmpty()) {
            empty.setText("fav".equals(kind)
                    ? "ما عندك مفضلة لسا.\nاضغط ضغطة طويلة على أي محطة، أو زر القائمة، عشان تضيفها هنا."
                    : "ما سمعت شي لسا.");
            empty.setVisibility(View.VISIBLE);
        } else {
            empty.setVisibility(View.GONE);
        }
    }

    private void focusPlaying() {
        String id = RadioService.isOn() ? RadioService.stationId() : Radio.last(this);
        for (int k = 0; k < shown.size(); k++) {
            if (shown.get(k).id.equals(id)) { grid.setSelection(k); break; }
        }
        if (!shown.isEmpty()) grid.requestFocus();
        else catList.requestFocus();
    }

    private void toggleFav(String id) {
        boolean on = Radio.toggleFavorite(this, id);
        Radio.Station s = Radio.byId(this, id);
        toast((on ? "أضيفت للمفضلة: " : "شيلت من المفضلة: ") + (s == null ? "" : s.name));
        if (catIndex >= 0 && "fav".equals(cats.get(catIndex)[1])) {
            int sel = grid.getSelectedItemPosition();
            showCategory(catIndex);
            if (!shown.isEmpty()) grid.setSelection(Math.max(0, Math.min(sel, shown.size() - 1)));
        } else {
            stationAdapter.notifyDataSetChanged();
        }
        refreshNowPlaying();
    }

    // ---------------------------------------------------------------- now playing

    private void refreshNowPlaying() {
        String id = RadioService.stationId() != null ? RadioService.stationId() : Radio.last(this);
        Radio.Station s = Radio.byId(this, id);
        boolean on = RadioService.isOn();
        npName.setText(s == null ? "اختر محطة" : s.name);
        int st = RadioService.state();
        int left = RadioService.sleepLeft();
        npStatus.setText((s == null ? "" : (st == RadioService.IDLE ? "متوقف" : RadioService.status()))
                + (left > 0 ? "   ·   🌙 يطفي بعد " + left + " دقيقة" : ""));
        npStatus.setTextColor(st == RadioService.PLAYING ? 0xFF58D68D : st == RadioService.FAILED ? Ui.LIVE : Ui.MUTED);
        playBtn.setText(on ? "■  إيقاف" : "▶  تشغيل");
        favBtn.setText(s != null && Radio.isFavorite(this, s.id) ? "★" : "☆");
        updateSleepLabel();
        stationAdapter.notifyDataSetChanged();
    }

    private void updateSleepLabel() {
        int left = RadioService.sleepLeft();
        sleepBtn.setText(left > 0 ? "🌙  يطفي بعد " + left + " د" : "🌙  مؤقت الإيقاف");
        sleepBtn.setTextColor(left > 0 ? Ui.ACCENT : Ui.TEXT);
    }

    /** Remote-friendly list: pick how long the radio plays before it switches itself off. */
    private void pickSleep() {
        final int left = RadioService.sleepLeft();
        final String[] items = new String[SLEEP.length + (left > 0 ? 1 : 0)];
        for (int i = 0; i < SLEEP.length; i++) {
            int m = SLEEP[i];
            items[i] = m < 60 ? m + " دقيقة" : m == 60 ? "ساعة" : m == 90 ? "ساعة ونص" : "ساعتين";
        }
        if (left > 0) items[SLEEP.length] = "إلغاء المؤقت (باقي " + left + " د)";
        android.app.AlertDialog d = new android.app.AlertDialog.Builder(this, android.app.AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle("🌙  الراديو يطفي بعد…")
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface dlg, int which) {
                        int m = which < SLEEP.length ? SLEEP[which] : 0;
                        RadioService.setSleep(m);
                        refreshNowPlaying();
                        toast(m == 0 ? "ألغيت مؤقت الإيقاف" : "الراديو يطفي بعد " + items[which]);
                    }
                })
                .setNegativeButton("رجوع", null)
                .create();
        d.show();
    }

    private void toast(String msg) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show();
    }

    // ---------------------------------------------------------------- keys

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        boolean up = e.getAction() == KeyEvent.ACTION_UP;
        switch (k) {
            case KeyEvent.KEYCODE_MENU:
                if (up && grid.hasFocus()) {
                    int pos = grid.getSelectedItemPosition();
                    if (pos >= 0 && pos < shown.size()) toggleFav(shown.get(pos).id);
                }
                return true;
            case KeyEvent.KEYCODE_INFO:
            case KeyEvent.KEYCODE_GUIDE:
            case KeyEvent.KEYCODE_PROG_BLUE:
                if (up) pickSleep();
                return true;
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                if (up) RadioService.step(this, 1);
                return true;
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                if (up) RadioService.step(this, -1);
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_STOP:
                if (up) RadioService.toggle(this);
                return true;
            default:
                return super.dispatchKeyEvent(e);
        }
    }
}
