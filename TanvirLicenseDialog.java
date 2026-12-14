package com.tanvirmods.license;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Tanvir Mods - License Dialog (dependency-free: Firebase REST API, no Firebase SDK).
 * Hook:  invoke-static {p0}, Lcom/tanvirmods/license/TanvirLicenseDialog;->show(Landroid/app/Activity;)V
 * Permissions: INTERNET
 */
public final class TanvirLicenseDialog {

    // ================= APNAR FIREBASE CONFIG BOSAN =================
    private static final String DB_URL = "https://YOUR_PROJECT-default-rtdb.firebaseio.com"; // sesh e "/" nai
    private static final String API_KEY = "YOUR_WEB_API_KEY";
    private static final String DEFAULT_NAME = "Tanvir Mods";
    private static final long POLL_MS = 15_000L;       // online thakle koto second por por server check
    // ===============================================================

    private static TanvirLicenseDialog inst;

    public static void show(Activity a) {
        if (inst == null) inst = new TanvirLicenseDialog();
        inst.begin(a);
    }

    // ---------------------------------------------------------------- state
    private Activity act;
    private SharedPreferences sp;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private String deviceId = "";
    private boolean started, unlocked, blocked;
    private long expiresAt, lastBeat;
    private JSONObject cfg;
    private String typed = "", lockErr = null, lastNotice = null, dialogSig = "";
    private final Map<String, Dialog> dlgs = new HashMap<>();
    private MediaPlayer mp;
    private TextView lockErrView;
    private Button lockBtn;

    // network auth
    private String idToken;
    private long tokenExp;

    // ---------------------------------------------------------------- begin
    private void begin(Activity a) {
        act = a;
        if (started) {
            dismissAll();
            if (!unlocked) showLock();
            if (blocked) showBlocked();
            applyCfg();
            return;
        }
        started = true;
        sp = a.getApplicationContext().getSharedPreferences("tanvir_license", 0);
        deviceId = makeDeviceId();

        long now = System.currentTimeMillis();
        long last = sp.getLong("last", 0);
        expiresAt = sp.getLong("exp", 0);
        if (last > now + 5 * 60_000L) {
            clearKey();
            lockErr = "Phone time looks wrong. Fix the time and enter your key again.";
        } else {
            sp.edit().putLong("last", Math.max(last, now)).apply();
        }

        String key = sp.getString("key", null);
        if (key != null && !expired()) {
            unlocked = true;
            toast("Welcome back, " + sp.getString("name", "") + "  •  " + remaining());
        } else {
            if (key != null) { clearKey(); lockErr = "Your key has expired. Enter a new key."; }
            showLock();
        }
        h.post(tick);
        h.post(poll);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            long now = System.currentTimeMillis();
            sp.edit().putLong("last", Math.max(sp.getLong("last", 0), now)).apply();
            if (unlocked && expired()) relock("Your key has expired. Enter a new key.");
            h.postDelayed(this, 30_000);
        }
    };

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            io.execute(new Runnable() { @Override public void run() { sync(); } });
            h.postDelayed(this, POLL_MS);
        }
    };

    private boolean expired() { return expiresAt > 0 && System.currentTimeMillis() >= expiresAt; }

    // ---------------------------------------------------------------- sync (background thread)
    private void sync() {
        try {
            Object c = dbGet("config");
            final JSONObject cj = c instanceof JSONObject ? (JSONObject) c : new JSONObject();
            h.post(new Runnable() { @Override public void run() { onCfg(cj); } });

            final String key = sp.getString("key", null);
            if (key == null || !unlocked) return;
            Object k = dbGet("keys/" + key);
            final JSONObject kj = k instanceof JSONObject ? (JSONObject) k : null;
            if (kj != null) {
                JSONObject devs = kj.optJSONObject("devices");
                if (devs != null && devs.has(deviceId) && System.currentTimeMillis() - lastBeat > 60_000L) {
                    lastBeat = System.currentTimeMillis();
                    String base = "keys/" + key + "/devices/" + deviceId + "/";
                    dbPut(base + "lastSeen", "{\".sv\":\"timestamp\"}");
                    dbPut(base + "version", String.valueOf(myVersion()));
                    dbPut(base + "model", JSONObject.quote(Build.MANUFACTURER + " " + Build.MODEL));
                }
            }
            h.post(new Runnable() { @Override public void run() { onKey(kj); } });
        } catch (Exception ignored) {
            // offline / server error: cholte thakbe
        }
    }

    // ---------------------------------------------------------------- key events (UI thread)
    private void onKey(JSONObject s) {
        if (!unlocked) return;
        JSONObject devs = s == null ? null : s.optJSONObject("devices");
        if (s == null || devs == null || !devs.has(deviceId)) {
            relock("Your device was unlinked or the key was removed. Enter a key again.");
            return;
        }
        long activated = lng(s, "activatedAt", 0), dur = lng(s, "durationMinutes", 0);
        expiresAt = (activated > 0 && dur > 0) ? activated + dur * 60_000L : 0;
        sp.edit().putLong("exp", expiresAt).putString("name", str(s, "name", "")).putString("bio", str(s, "bio", "")).apply();
        if (expired()) { relock("Your key has expired. Enter a new key."); return; }

        boolean isBlocked = "blocked".equals(str(s, "status", "active"));
        if (isBlocked) {
            if (!blocked) { blocked = true; showBlocked(); }
        } else if (blocked) {
            blocked = false;
            dismiss("block");
            showInfo("✅ Unlocked", "Your app has been unlocked. You can continue.");
        }

        JSONObject m = s.optJSONObject("message");
        long ts = lng(m, "ts", 0);
        String txt = str(m, "text", "");
        if (ts != 0 && !txt.isEmpty() && ts != sp.getLong("msgts", 0)) {
            sp.edit().putLong("msgts", ts).apply();
            showInfo("📩 Message from admin", txt);
        }
        applyCfg();
    }

    private void relock(String msg) {
        clearKey();
        unlocked = false; blocked = false;
        dismissAll();
        lockErr = msg;
        showLock();
    }

    private void clearKey() {
        sp.edit().remove("key").remove("exp").remove("name").remove("bio").remove("msgts").apply();
        expiresAt = 0;
    }

    // ---------------------------------------------------------------- activation
    private void submit(String raw) {
        final String k = raw.trim().toUpperCase();
        if (k.isEmpty()) { fail("Enter your key."); return; }
        if (!k.matches("[A-Z0-9\\-]{6,64}")) { fail("Invalid key."); return; }
        lockBusy(true);
        io.execute(new Runnable() {
            @Override public void run() {
                try {
                    Object o = dbGet("keys/" + k);
                    if (!(o instanceof JSONObject)) { failUi("Invalid key."); return; }
                    JSONObject s = (JSONObject) o;
                    if ("blocked".equals(str(s, "status", "active"))) { failUi("This key is blocked. Contact support."); return; }
                    JSONObject devs = s.optJSONObject("devices");
                    boolean has = devs != null && devs.has(deviceId);
                    int count = devs == null ? 0 : devs.length();
                    long max = lng(s, "maxDevices", 1), activated = lng(s, "activatedAt", 0), dur = lng(s, "durationMinutes", 0);
                    if (activated > 0 && dur > 0 && System.currentTimeMillis() >= activated + dur * 60_000L) { failUi("This key has expired."); return; }
                    if (!has && count >= max) { failUi("Device limit reached (" + max + " device)."); return; }
                    if (!has) {
                        JSONObject dev = new JSONObject();
                        dev.put("authKey", deviceId);
                        dev.put("model", Build.MANUFACTURER + " " + Build.MODEL);
                        dev.put("version", myVersion());
                        dev.put("linkedAt", new JSONObject().put(".sv", "timestamp"));
                        try { dbPut("keys/" + k + "/devices/" + deviceId, dev.toString()); }
                        catch (IOException e) { failUi("Could not use this key (blocked or device limit)."); return; }
                        if (activated == 0) {
                            try { dbPut("keys/" + k + "/activatedAt", "{\".sv\":\"timestamp\"}"); } catch (IOException ignored) { }
                        }
                    }
                    Object o2 = dbGet("keys/" + k);
                    final JSONObject s2 = o2 instanceof JSONObject ? (JSONObject) o2 : s;
                    lastBeat = 0;
                    h.post(new Runnable() { @Override public void run() { finishActivate(k, s2); } });
                } catch (Exception e) {
                    failUi("No internet or server error. Try again.");
                }
            }
        });
    }

    private void finishActivate(String k, JSONObject s) {
        long activated = lng(s, "activatedAt", 0), dur = lng(s, "durationMinutes", 0);
        expiresAt = (activated > 0 && dur > 0) ? activated + dur * 60_000L : 0;
        sp.edit().putString("key", k).putLong("exp", expiresAt)
                .putLong("last", Math.max(sp.getLong("last", 0), System.currentTimeMillis()))
                .putString("name", str(s, "name", "")).putString("bio", str(s, "bio", "")).apply();
        typed = ""; lockErr = null; unlocked = true;
        dismiss("lock");
        String bio = str(s, "bio", "");
        showInfo("Welcome " + str(s, "name", ""), bio.isEmpty() ? "Key activated successfully." : bio);
        applyCfg();
    }

    private void failUi(final String m) { h.post(new Runnable() { @Override public void run() { fail(m); } }); }

    private void fail(String m) {
        lockErr = m;
        if (lockErrView != null) lockErrView.setText(m);
        lockBusy(false);
    }

    private void lockBusy(boolean b) {
        if (lockBtn != null) { lockBtn.setEnabled(!b); lockBtn.setText(b ? "Checking..." : "Unlock"); }
    }

    // ---------------------------------------------------------------- config (UI thread)
    private void onCfg(JSONObject c) {
        cfg = c;
        SharedPreferences.Editor e = sp.edit();
        StringBuilder sig = new StringBuilder();
        JSONObject d = c.optJSONObject("dialog");
        for (String f : new String[]{"name", "bio", "iconUrl", "color", "getKeyUrl", "supportUrl", "audioUrl", "audioEnabled"}) {
            String v = str(d, f, "");
            e.putString("d_" + f, v);
            sig.append(v).append('|');
        }
        e.apply();
        if (dlgs.containsKey("lock") && !sig.toString().equals(dialogSig)) showLock();
        dialogSig = sig.toString();
        applyCfg();
    }

    private String dv(String k, String def) {
        String v = sp.getString("d_" + k, "");
        return v.isEmpty() ? def : v;
    }

    private void applyCfg() {
        if (cfg == null) return;
        JSONObject m = cfg.optJSONObject("maintenance");
        if (bool(m, "enabled")) showMaint(str(m, "title", "Under Maintenance"), str(m, "message", ""), col(str(m, "color", "#F39C12")));
        else dismiss("maint");

        JSONObject u = cfg.optJSONObject("update");
        if (bool(u, "enabled") && lng(u, "versionCode", 0) > myVersion())
            showUpdate(str(u, "byName", ""), str(u, "message", ""), str(u, "apkUrl", ""));
        else dismiss("update");

        if (!unlocked || blocked) return;
        JSONObject n = cfg.optJSONObject("notice");
        if (bool(n, "enabled")) {
            String t = str(n, "text", "");
            if (!t.isEmpty() && !t.equals(lastNotice)) { lastNotice = t; showInfo("📢 Notice", t); }
        } else lastNotice = null;

        JSONObject b = cfg.optJSONObject("broadcast");
        long ts = lng(b, "ts", 0);
        if (bool(b, "enabled") && ts != 0 && ts != sp.getLong("bts", 0)) {
            sp.edit().putLong("bts", ts).apply();
            if (System.currentTimeMillis() - ts < 15 * 60_000L) showInfo("📩 Message from admin", str(b, "text", ""));
        }
    }

    // ---------------------------------------------------------------- Firebase REST
    private static final class HttpEx extends IOException {
        final int code;
        HttpEx(int code, String body) { super("HTTP " + code + " " + body); this.code = code; }
    }

    private synchronized String token() throws Exception {
        long now = System.currentTimeMillis();
        if (idToken != null && now < tokenExp - 60_000L) return idToken;
        String rt = sp.getString("rt", null);
        if (rt != null) {
            try {
                String r = request("POST", "https://securetoken.googleapis.com/v1/token?key=" + API_KEY,
                        "application/x-www-form-urlencoded", "grant_type=refresh_token&refresh_token=" + URLEncoder.encode(rt, "UTF-8"));
                JSONObject j = new JSONObject(r);
                idToken = j.getString("id_token");
                sp.edit().putString("rt", j.getString("refresh_token")).apply();
                tokenExp = now + Long.parseLong(j.getString("expires_in")) * 1000L;
                return idToken;
            } catch (HttpEx e) {
                if (e.code >= 500) throw e; // 4xx: refresh token bad, notun anonymous login korbo
            }
        }
        String r = request("POST", "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=" + API_KEY,
                "application/json", "{\"returnSecureToken\":true}");
        JSONObject j = new JSONObject(r);
        idToken = j.getString("idToken");
        sp.edit().putString("rt", j.getString("refreshToken")).apply();
        tokenExp = now + Long.parseLong(j.getString("expiresIn")) * 1000L;
        return idToken;
    }

    private Object dbGet(String path) throws Exception {
        try {
            String r = request("GET", DB_URL + "/" + path + ".json?auth=" + token(), null, null);
            return new JSONTokener(r).nextValue();
        } catch (HttpEx e) { if (e.code == 401) idToken = null; throw e; }
    }

    private void dbPut(String path, String json) throws Exception {
        try {
            request("PUT", DB_URL + "/" + path + ".json?auth=" + token(), "application/json", json);
        } catch (HttpEx e) { if (e.code == 401) idToken = null; throw e; }
    }

    private String request(String method, String u, String ctype, String body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        try {
            c.setRequestMethod(method);
            c.setConnectTimeout(8000);
            c.setReadTimeout(10000);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", ctype);
                OutputStream os = c.getOutputStream();
                os.write(body.getBytes("UTF-8"));
                os.close();
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String s = "";
            if (in != null) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                in.close();
                s = bo.toString("UTF-8");
            }
            if (code >= 400) throw new HttpEx(code, s);
            return s;
        } finally {
            c.disconnect();
        }
    }

    // ---------------------------------------------------------------- dialogs
    private void showLock() {
        if (act == null) return;
        int accent = col(dv("color", "#6C5CE7"));
        LinearLayout box = card();
        box.addView(iconView(dv("iconUrl", ""), accent));
        box.addView(text(dv("name", DEFAULT_NAME), 22, Color.WHITE, true));
        box.addView(text(dv("bio", "Enter your key to continue"), 14, 0xFFB0B0C3, false));

        final EditText et = new EditText(act);
        et.setHint("XXXX-XXXX-XXXX-XXXX");
        et.setHintTextColor(0xFF6E6E85);
        et.setTextColor(Color.WHITE);
        et.setTextSize(16);
        et.setSingleLine(true);
        et.setGravity(Gravity.CENTER);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        et.setBackground(bg(0xFF262640, 14));
        et.setPadding(dp(14), dp(12), dp(14), dp(12));
        et.setText(typed);
        et.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) { typed = c.toString(); }
            @Override public void afterTextChanged(Editable e) { }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(18);
        box.addView(et, lp);

        lockErrView = text(lockErr == null ? "" : lockErr, 13, 0xFFFF6B6B, false);
        box.addView(lockErrView);

        lockBtn = button("Unlock", accent, Color.WHITE, new View.OnClickListener() {
            @Override public void onClick(View v) {
                lockErr = null; lockErrView.setText("");
                submit(et.getText().toString());
            }
        });
        box.addView(lockBtn);

        final String getKey = dv("getKeyUrl", "");
        if (!getKey.isEmpty())
            box.addView(button("Get Key", 0x00000000, accent, new View.OnClickListener() {
                @Override public void onClick(View v) { open(getKey); }
            }));
        final String sup = dv("supportUrl", "");
        if (!sup.isEmpty()) {
            TextView s = text("Need help? Contact support", 13, 0xFF8E8EA8, false);
            s.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { open(sup); }
            });
            box.addView(s);
        }
        show(base("lock", box));

        String au = dv("audioUrl", "");
        if (mp == null && "true".equals(dv("audioEnabled", "")) && !au.isEmpty()) playAudio(au);
    }

    private void showBlocked() {
        LinearLayout box = card();
        box.addView(text("🚫", 44, Color.WHITE, false));
        box.addView(text("Access Blocked", 20, 0xFFFF6B6B, true));
        box.addView(text("Your access has been blocked. To get unblocked, contact support.", 14, 0xFFB0B0C3, false));
        final String sup = dv("supportUrl", "");
        if (!sup.isEmpty()) box.addView(button("Contact Support", col(dv("color", "#6C5CE7")), Color.WHITE, new View.OnClickListener() {
            @Override public void onClick(View v) { open(sup); }
        }));
        show(base("block", box));
    }

    private void showUpdate(String by, String msg, final String url) {
        LinearLayout box = card();
        box.addView(text("⬇️", 40, Color.WHITE, false));
        box.addView(text("Update Required", 20, Color.WHITE, true));
        box.addView(text(msg.isEmpty() ? "A new version is available. Update to continue." : msg, 14, 0xFFB0B0C3, false));
        if (!by.isEmpty()) box.addView(text("Updated by: " + by, 13, 0xFF8E8EA8, false));
        box.addView(button("Download Update", col(dv("color", "#6C5CE7")), Color.WHITE, new View.OnClickListener() {
            @Override public void onClick(View v) { open(url); }
        }));
        show(base("update", box));
    }

    private void showMaint(String title, String msg, int color) {
        LinearLayout box = card();
        box.addView(text("🛠️", 40, Color.WHITE, false));
        box.addView(text(title, 20, color, true));
        box.addView(text(msg, 14, 0xFFB0B0C3, false));
        show(base("maint", box));
    }

    private void showInfo(String title, String msg) {
        LinearLayout box = card();
        box.addView(text(title, 18, Color.WHITE, true));
        box.addView(text(msg, 14, 0xFFC8C8D8, false));
        final String tag = "info" + System.nanoTime();
        box.addView(button("OK", col(dv("color", "#6C5CE7")), Color.WHITE, new View.OnClickListener() {
            @Override public void onClick(View v) { dismiss(tag); }
        }));
        Dialog d = base(tag, box);
        d.setCancelable(true);
        show(d);
    }

    // ---------------------------------------------------------------- ui helpers
    private Dialog base(String tag, LinearLayout box) {
        Dialog old = dlgs.remove(tag);
        if (old != null) try { old.dismiss(); } catch (Exception ignored) { }
        Dialog d = new Dialog(act);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        ScrollView sv = new ScrollView(act);
        sv.addView(box);
        d.setContentView(sv);
        d.setCancelable(false);
        d.setCanceledOnTouchOutside(false);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        dlgs.put(tag, d);
        return d;
    }

    private void show(Dialog d) {
        if (act == null || act.isFinishing() || (Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) return;
        try {
            d.show();
            Window w = d.getWindow();
            if (w != null) w.setLayout((int) (act.getResources().getDisplayMetrics().widthPixels * 0.88f), ViewGroup.LayoutParams.WRAP_CONTENT);
        } catch (Exception ignored) { }
    }

    private void dismiss(String tag) {
        Dialog d = dlgs.remove(tag);
        if (d != null) try { d.dismiss(); } catch (Exception ignored) { }
        if (tag.equals("lock")) { stopAudio(); lockErrView = null; lockBtn = null; }
    }

    private void dismissAll() {
        for (String t : new ArrayList<>(dlgs.keySet())) dismiss(t);
        stopAudio();
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(act);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER_HORIZONTAL);
        l.setPadding(dp(24), dp(28), dp(24), dp(24));
        l.setBackground(bg(0xFF1C1C2E, 26));
        return l;
    }

    private ImageView iconView(final String url, int accent) {
        final ImageView iv = new ImageView(act);
        int s = dp(76);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(s, s);
        lp.bottomMargin = dp(12);
        iv.setLayoutParams(lp);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor((accent & 0x00FFFFFF) | 0x55000000);
        iv.setBackground(g);
        iv.setClipToOutline(true);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (!url.isEmpty()) new Thread(new Runnable() {
            @Override public void run() {
                try {
                    InputStream in = new URL(url).openStream();
                    final Bitmap bm = BitmapFactory.decodeStream(in);
                    in.close();
                    if (bm != null) h.post(new Runnable() { @Override public void run() { iv.setImageBitmap(bm); } });
                } catch (Exception ignored) { }
            }
        }).start();
        return iv;
    }

    private TextView text(String s, int size, int color, boolean bold) {
        TextView t = new TextView(act);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        t.setLayoutParams(lp);
        return t;
    }

    private Button button(String label, int fill, int textColor, View.OnClickListener c) {
        Button b = new Button(act);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable g = bg(fill, 14);
        if (Color.alpha(fill) == 0) g.setStroke(dp(1), textColor);
        b.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(48));
        lp.topMargin = dp(12);
        b.setLayoutParams(lp);
        b.setOnClickListener(c);
        return b;
    }

    private GradientDrawable bg(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private int dp(int v) { return (int) (v * act.getResources().getDisplayMetrics().density); }

    private void open(String url) {
        if (url == null || url.isEmpty()) return;
        try { act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) { }
    }

    private void toast(String s) { Toast.makeText(act, s, Toast.LENGTH_LONG).show(); }

    // ---------------------------------------------------------------- audio
    private void playAudio(String url) {
        try {
            mp = new MediaPlayer();
            mp.setDataSource(url);
            mp.setLooping(true);
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer p) { p.start(); }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer p, int w, int x) { stopAudio(); return true; }
            });
            mp.prepareAsync();
        } catch (Exception e) { stopAudio(); }
    }

    private void stopAudio() {
        if (mp != null) { try { mp.release(); } catch (Exception ignored) { } mp = null; }
    }

    // ---------------------------------------------------------------- misc
    private String remaining() {
        if (expiresAt == 0) return "Lifetime";
        long ms = expiresAt - System.currentTimeMillis();
        if (ms <= 0) return "Expired";
        long m = ms / 60_000L, d = m / 1440, hr = (m % 1440) / 60;
        if (d > 0) return d + "d " + hr + "h left";
        if (hr > 0) return hr + "h " + (m % 60) + "m left";
        return m + "m left";
    }

    private long myVersion() {
        try {
            PackageInfo pi = act.getPackageManager().getPackageInfo(act.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) { return 0; }
    }

    private String makeDeviceId() {
        try {
            String aid = Settings.Secure.getString(act.getContentResolver(), Settings.Secure.ANDROID_ID);
            byte[] b = MessageDigest.getInstance("SHA-256").digest((aid + "|tanvirmods").getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                if (i > 0 && i % 2 == 0) sb.append('-');
                sb.append(String.format("%02X", b[i]));
            }
            return sb.toString();
        } catch (Exception e) { return "UNKNOWN-DEVICE-0000"; }
    }

    private static int col(String c) {
        try { return Color.parseColor(c); } catch (Exception e) { return 0xFF6C5CE7; }
    }

    private static String str(JSONObject o, String k, String def) {
        if (o == null) return def;
        Object v = o.opt(k);
        return (v == null || v == JSONObject.NULL) ? def : String.valueOf(v);
    }

    private static long lng(JSONObject o, String k, long def) {
        if (o == null) return def;
        Object v = o.opt(k);
        return v instanceof Number ? ((Number) v).longValue() : def;
    }

    private static boolean bool(JSONObject o, String k) {
        return o != null && Boolean.TRUE.equals(o.opt(k));
    }
}
