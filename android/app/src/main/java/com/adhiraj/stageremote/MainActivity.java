package com.adhiraj.stageremote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Stage Remote: one tap on the phone = one animation on the laptop.
 *
 * Talks to laptop/server.py over plain HTTP on the same Wi-Fi:
 *   GET /api/next, /api/prev, /api/reset, /api/state
 * and finds the laptop by listening for its UDP broadcast on port 8788.
 */
public class MainActivity extends Activity {

    private static final int OBSIDIAN = 0xFF11151D;
    private static final int PANEL = 0xFF161B25;
    private static final int LINE = 0xFF2A303C;
    private static final int IVORY = 0xFFF4F2EC;
    private static final int SOFT = 0xFF8A93A6;
    private static final int ELECTRIC = 0xFF6C91FF;
    private static final int GREEN = 0xFF22C55E;
    private static final int ORANGE = 0xFFF97316;
    private static final int DEFAULT_PORT = 8787;
    private static final int BEACON_PORT = 8788;
    private static final String BEACON_PREFIX = "STAGE-REMOTE ";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService commands = Executors.newSingleThreadExecutor();
    private ScheduledExecutorService poller;
    private SharedPreferences prefs;

    private String host;            // "192.168.1.5:8787"
    private boolean connected;
    private boolean searching;
    private long lastTap;

    private View dot;
    private TextView status, sceneLabel, note, nextLabel, counter;
    private Ticks ticks;
    private LinearLayout pad;

    // ------------------------------------------------------------------ life cycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("stage", MODE_PRIVATE);
        host = prefs.getString("host", null);
        setContentView(buildUi());
        render(null);
        if (host == null) discover();
    }

    @Override
    protected void onResume() {
        super.onResume();
        poller = Executors.newSingleThreadScheduledExecutor();
        poller.scheduleWithFixedDelay(() -> {
            if (host != null && !searching) send("state", false);
        }, 0, 2, TimeUnit.SECONDS);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (poller != null) poller.shutdownNow();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_SPACE:
                if (event.getRepeatCount() == 0) next();
                return true;
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (event.getRepeatCount() == 0) back();
                return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        // swallow volume key-ups so the system volume panel never appears mid-talk
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) return true;
        return super.onKeyUp(keyCode, event);
    }

    // ------------------------------------------------------------------ actions

    private void next() { tap("next"); }
    private void back() { tap("prev"); }

    private void tap(String action) {
        long now = SystemClock.uptimeMillis();
        if (now - lastTap < 180) return; // ignore accidental double taps
        lastTap = now;
        pad.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY,
                HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
        flash();
        if (host == null) {
            openSettings();
            return;
        }
        send(action, true);
    }

    private void send(String action, boolean fromUser) {
        final String target = host;
        commands.execute(() -> {
            try {
                JSONObject st = request(target, action);
                ui.post(() -> {
                    connected = true;
                    render(st);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    boolean was = connected;
                    connected = false;
                    render(null);
                    if (fromUser || was) {
                        status.setText("Can’t reach " + target + " · tap ⚙");
                    }
                });
            }
        });
    }

    private static JSONObject request(String host, String action) throws Exception {
        URL url = new URL("http://" + host + "/api/" + action);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(2500);
        c.setReadTimeout(2500);
        c.setRequestProperty("X-Remote", "phone");
        c.setUseCaches(false);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IllegalStateException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return new JSONObject(out.toString("UTF-8"));
            }
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------------ discovery

    /** Listen for the laptop's "I am here" broadcast for a few seconds. */
    private void discover() {
        if (searching) return;
        searching = true;
        status.setText("Looking for your laptop…");
        dot.setBackground(circle(ORANGE));
        new Thread(() -> {
            String found = null;
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            WifiManager.MulticastLock lock = null;
            DatagramSocket socket = null;
            try {
                if (wifi != null) {
                    lock = wifi.createMulticastLock("stage-remote");
                    lock.setReferenceCounted(false);
                    lock.acquire();
                }
                socket = new DatagramSocket(null);
                socket.setReuseAddress(true);
                socket.setBroadcast(true);
                socket.bind(new InetSocketAddress(BEACON_PORT));
                socket.setSoTimeout(5000);
                byte[] buf = new byte[1024];
                long until = SystemClock.uptimeMillis() + 5000;
                while (found == null && SystemClock.uptimeMillis() < until) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    socket.receive(p);
                    String msg = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                    if (msg.startsWith(BEACON_PREFIX)) {
                        JSONObject info = new JSONObject(msg.substring(BEACON_PREFIX.length()));
                        found = p.getAddress().getHostAddress() + ":" + info.optInt("port", DEFAULT_PORT);
                    }
                }
            } catch (Exception ignored) {
                // timeout or no Wi-Fi: fall through to manual entry
            } finally {
                if (socket != null) socket.close();
                if (lock != null && lock.isHeld()) lock.release();
            }
            final String result = found;
            ui.post(() -> {
                searching = false;
                if (result != null) {
                    saveHost(result);
                    send("state", true);
                } else {
                    render(null);
                    status.setText("Couldn’t find it · tap ⚙ to type the address");
                }
            });
        }).start();
    }

    private void saveHost(String raw) {
        String h = raw.trim().replace("http://", "").replace("https://", "");
        while (h.endsWith("/")) h = h.substring(0, h.length() - 1);
        if (h.isEmpty()) return;
        if (!h.contains(":")) h = h + ":" + DEFAULT_PORT;
        host = h;
        prefs.edit().putString("host", h).apply();
    }

    // ------------------------------------------------------------------ UI

    private void render(JSONObject st) {
        if (searching) return;
        dot.setBackground(circle(connected ? GREEN : ORANGE));
        if (host == null) {
            status.setText("Not connected · tap ⚙");
        } else if (connected) {
            status.setText("Connected · " + host);
        } else {
            status.setText("Connecting to " + host + "…");
        }
        if (st == null) {
            if (!connected) {
                sceneLabel.setText("STAGE REMOTE");
                note.setText(host == null
                        ? "Start server.py on your laptop, then tap ⚙ to connect."
                        : "Waiting for the laptop…");
                nextLabel.setText("");
            }
            return;
        }
        int index = st.optInt("index"), total = st.optInt("total");
        int scene = st.optInt("scene"), scenes = st.optInt("scenes");
        int sStep = st.optInt("sceneStep"), sSteps = st.optInt("sceneSteps");
        sceneLabel.setText(index == 0
                ? "READY · " + total + " STEPS"
                : "PAGE " + scene + " / " + scenes + "  ·  STEP " + sStep + " OF " + sSteps);
        note.setText(st.optString("note"));
        nextLabel.setText(st.optBoolean("done") ? "■  End of presentation" : "NEXT ▸  " + st.optString("nextLabel"));
        counter.setText(index + " / " + total);
        ticks.set(index, total);
    }

    private void flash() {
        pad.setBackgroundColor(0xFF1A2130);
        ui.postDelayed(() -> pad.setBackgroundColor(Color.TRANSPARENT), 120);
    }

    private void openSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        TextView help = text("Type the Phone address that server.py shows on your laptop, e.g. 192.168.1.5:8787", 14, SOFT);
        box.addView(help);
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint("192.168.1.5:8787");
        input.setSingleLine(true);
        if (host != null) input.setText(host);
        box.addView(input);

        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Connect to laptop")
                .setView(box)
                .setPositiveButton("Connect", (d, w) -> {
                    saveHost(input.getText().toString());
                    connected = false;
                    render(null);
                    send("state", true);
                })
                .setNeutralButton("Find automatically", (d, w) -> discover())
                .setNegativeButton("Restart slides", (d, w) -> {
                    if (host != null) send("reset", true);
                })
                .show();
    }

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(OBSIDIAN);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(18), dp(20), dp(20));
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));

        // status bar
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        dot = new View(this);
        top.addView(dot, new LinearLayout.LayoutParams(dp(10), dp(10)));
        status = text("", 13, SOFT);
        status.setPadding(dp(10), 0, 0, 0);
        status.setSingleLine(true);
        top.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        TextView gear = text("⚙", 24, IVORY);
        gear.setPadding(dp(14), dp(6), dp(4), dp(6));
        gear.setOnClickListener(v -> openSettings());
        top.addView(gear);
        col.addView(top);

        sceneLabel = text("", 13, ELECTRIC);
        sceneLabel.setTypeface(Typeface.MONOSPACE);
        sceneLabel.setLetterSpacing(0.1f);
        sceneLabel.setPadding(0, dp(18), 0, dp(10));
        col.addView(sceneLabel);

        ticks = new Ticks(this);
        col.addView(ticks, new LinearLayout.LayoutParams(-1, dp(6)));

        // the big tap pad = NEXT
        pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.setGravity(Gravity.CENTER_VERTICAL);
        pad.setPadding(dp(4), dp(16), dp(4), dp(16));
        note = text("", 27, IVORY);
        note.setTypeface(Typeface.SERIF);
        note.setLineSpacing(0, 1.15f);
        pad.addView(note);
        nextLabel = text("", 14, SOFT);
        nextLabel.setTypeface(Typeface.MONOSPACE);
        nextLabel.setPadding(0, dp(22), 0, 0);
        pad.addView(nextLabel);
        TextView hint = text("Tap anywhere for the next animation · Volume ↓ next · Volume ↑ back", 12, 0xFF5A6375);
        hint.setPadding(0, dp(18), 0, 0);
        pad.addView(hint);
        pad.setOnClickListener(v -> next());
        col.addView(pad, new LinearLayout.LayoutParams(-1, 0, 1));

        // bottom controls
        LinearLayout bottom = new LinearLayout(this);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        TextView backBtn = button("‹  BACK", false);
        backBtn.setOnClickListener(v -> back());
        bottom.addView(backBtn, new LinearLayout.LayoutParams(0, dp(84), 1));
        counter = text("0 / 0", 14, SOFT);
        counter.setTypeface(Typeface.MONOSPACE);
        counter.setGravity(Gravity.CENTER);
        bottom.addView(counter, new LinearLayout.LayoutParams(dp(78), -2));
        TextView nextBtn = button("NEXT  ›", true);
        nextBtn.setOnClickListener(v -> next());
        bottom.addView(nextBtn, new LinearLayout.LayoutParams(0, dp(84), 2));
        col.addView(bottom);
        return root;
    }

    private TextView button(String label, boolean primary) {
        TextView b = text(label, 17, primary ? OBSIDIAN : IVORY);
        b.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        b.setGravity(Gravity.CENTER);
        b.setLetterSpacing(0.08f);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        if (primary) bg.setColor(ELECTRIC);
        else { bg.setColor(PANEL); bg.setStroke(dp(1), LINE); }
        b.setBackground(bg);
        b.setClickable(true);
        return b;
    }

    private TextView text(String s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        return t;
    }

    private GradientDrawable circle(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    /** A thin row of segments, one per step; filled ones are done. */
    static class Ticks extends View {
        private final Paint on = new Paint(Paint.ANTI_ALIAS_FLAG), off = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int index, total;

        Ticks(Context c) {
            super(c);
            on.setColor(ELECTRIC);
            off.setColor(LINE);
        }

        void set(int index, int total) {
            this.index = index;
            this.total = total;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (total <= 0) return;
            float gap = getResources().getDisplayMetrics().density * 3;
            float w = (getWidth() - gap * (total - 1)) / total;
            for (int i = 0; i < total; i++) {
                float x = i * (w + gap);
                canvas.drawRect(x, 0, x + w, getHeight(), i < index ? on : off);
            }
        }
    }
}
