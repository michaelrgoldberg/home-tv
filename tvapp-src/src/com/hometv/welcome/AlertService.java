package com.hometv.welcome;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.webkit.WebView;
import android.webkit.WebSettings;
import android.webkit.WebViewClient;
import android.view.KeyEvent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;

// Draws interactive game-alert cards and a persistent scorebug on top of whatever is playing.
// The laptop score-watcher POSTs events to this service over the LAN (port 8777).
public class AlertService extends Service {
  static AlertService cur;
  static long muteUntil = 0;             // epoch ms; while in the future, alerts are suppressed
  final Handler h = new Handler(Looper.getMainLooper());
  WindowManager wm;
  View card;            // focusable interactive pop-up
  View bug;             // non-focusable persistent scorebug
  WebView propCard;     // non-focusable persistent prop-tracker card (bottom-left)
  WebView gamecast;     // focusable gamecast panel (left), D-pad switches games
  WebView ticker;       // non-focusable full-width score ticker along the bottom (off / all / mine / props)
  // Native ticker: the page keeps doing the thinking (decrypt, live stats) and hands finished
  // chips over OV.setTickerItems; we draw them in real views and slide them on the GPU, which
  // stays smooth where a WebView CSS crawl judders (Hisense panel over 4K video).
  FrameLayout tickerWrap; LinearLayout tickerStrip; FrameLayout tickerClip;
  volatile int tickerSpeed = 24; volatile boolean tickerFlip = false; Runnable flipRun; float tickerX = 0; long tickerLastT = 0; int tickerCopyW = 0; int tickerFrame = 0; String tickerSig = null, tickerLastJson = null;
  android.view.Choreographer.FrameCallback tickerCb;
  final java.util.HashMap<String, Bitmap> faceCache = new java.util.HashMap<String, Bitmap>();
  // Big-moment "jump": a short banner over whatever's playing; one tap of MENU switches to that game's app.
  static volatile String jumpUri = null; static volatile long jumpUntil = 0;
  View jumpBar;
  static boolean jumpActive() { return jumpUri != null && System.currentTimeMillis() < jumpUntil; }
  volatile boolean homeFront = false;  // welcome screen in front -> it has its own ticker, so hide ours
  TextView bugText; ImageView bugLogo;
  ServerSocket server;
  volatile boolean running = false;

  @Override public IBinder onBind(Intent i) { return null; }

  boolean autoCardPosted = false;
  @Override public int onStartCommand(Intent i, int flags, int id) { self = this;
    cur = this;
    wm = (WindowManager) getSystemService(WINDOW_SERVICE);
    // Bet pop-ups live in the prop-card overlay, so it has to exist even when nothing opened it.
    // In quiet mode the page keeps the card itself hidden and only pops up. Off only if turned off in ☰☰.
    if (!autoCardPosted) { autoCardPosted = true; h.postDelayed(new Runnable(){ public void run(){ if (propCard == null && cfg().getBoolean("propcard", true)) showPropCard(); } }, 8000); }
    Notification note;
    if (Build.VERSION.SDK_INT >= 26) {
      NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
      nm.createNotificationChannel(new NotificationChannel("alerts", "Game alerts", NotificationManager.IMPORTANCE_MIN));
      note = new Notification.Builder(this, "alerts").setContentTitle("Game alerts ready").setSmallIcon(android.R.drawable.ic_menu_info_details).build();
    } else {
      note = new Notification.Builder(this).setContentTitle("Game alerts ready").setSmallIcon(android.R.drawable.ic_menu_info_details).setPriority(Notification.PRIORITY_MIN).build();
    }
    startForeground(8, note);
    final String act = i != null ? i.getAction() : null;
    if ("mute".equals(act)) { int m = i.getIntExtra("min", 60); muteUntil = m <= 0 ? 0 : System.currentTimeMillis() + m * 60000L; if (muteUntil > System.currentTimeMillis()) h.post(new Runnable(){ public void run(){ clearBug(); dismissCard(); } }); }
    else if ("propcard.toggle".equals(act)) h.post(new Runnable(){ public void run(){ togglePropCard(); } });
    else if ("propcard.show".equals(act)) h.post(new Runnable(){ public void run(){ showPropCard(); } });
    else if ("propcard.hide".equals(act)) h.post(new Runnable(){ public void run(){ hidePropCard(); } });
    else if ("menu.toggle".equals(act)) h.post(new Runnable(){ public void run(){ toggleMenu(); } });
    else if ("gamecast.toggle".equals(act)) h.post(new Runnable(){ public void run(){ toggleGamecast(); } });
    else if ("jump.go".equals(act)) { final String u = jumpUri; if (jumpActive() && u != null) { h.post(new Runnable(){ public void run(){ hideJump(); } }); openWatch(u); } }
    else if ("gamecast.show".equals(act)) h.post(new Runnable(){ public void run(){ showGamecast(); } });
    else if ("gamecast.hide".equals(act)) h.post(new Runnable(){ public void run(){ hideGamecast(); } });
    if (!running) { running = true; new Thread(new Server()).start(); h.postDelayed(new Runnable(){ public void run(){ syncTicker(); } }, 3000); h.postDelayed(homeWatch, 4000); h.postDelayed(sbPoll, 5000); }
    return START_STICKY;
  }

  // ---- helpers ----
  int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }
  static AlertService self;
  boolean muted() { return muteUntil > System.currentTimeMillis(); }
  // persistent switches from the dashboard / Gamecast settings: alerts=all game alerts, banners=top banner + scorebug only
  boolean bannersOn() { SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE); return sp.getBoolean("alerts", true) && sp.getBoolean("banners", true); }
  void setAlertPrefs(boolean alerts, boolean banners) { getSharedPreferences("cfg", MODE_PRIVATE).edit().putBoolean("alerts", alerts).putBoolean("banners", banners).apply(); if (!(alerts && banners)) { clearBug(); h.post(new Runnable(){ public void run(){ dismissCard(); } }); }
    tvOverlay("{\"displayFixedNotifications\":" + (alerts && banners) + ",\"displayNotifications\":" + alerts + "}"); }
  // TvOverlay (separate app on this TV, port 5001) shows the laptop watcher's top-right score; keep it in step with our switches
  void tvOverlay(final String json) { new Thread(new Runnable() { public void run() { try {
    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new URL("http://127.0.0.1:5001/set/notifications").openConnection();
    c.setRequestMethod("POST"); c.setDoOutput(true); c.setConnectTimeout(2000); c.setReadTimeout(2000); c.setRequestProperty("Content-Type", "application/json");
    OutputStream o = c.getOutputStream(); o.write(json.getBytes("UTF-8")); o.close(); c.getResponseCode(); c.disconnect(); } catch (Exception e) {} } }).start(); }

  // ---------- Home guard without accessibility (older Fire OS, e.g. the projector Fire Stick) ----------
  // Watches which app is in front (usage access) and brings the welcome screen back whenever the Amazon home shows up.
  String hwFg = null; long hwSeqStart = 0; int hwSeq = 0; String hwOrigin = null; long hwLast = 0;
  // "Someone is using this screen" heartbeat for the privacy re-lock. Kept in SharedPreferences, which
  // survive an app update (web storage could lose its last minutes and fake an hour away).
  long lastBeat = 0;
  void heartbeat() { try { long now = System.currentTimeMillis(); if (now - lastBeat < 55000) return;
      android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
      if (pm != null && !pm.isInteractive()) return; lastBeat = now; cfg().edit().putLong("seenAt", now).apply(); } catch (Exception e) {} }
  static long seenAt(android.content.Context c) { return c.getSharedPreferences("cfg", MODE_PRIVATE).getLong("seenAt", 0); }
  final Runnable homeWatch = new Runnable() { public void run() { heartbeat();
    long delay = 250;
    try {
      android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
      if (GcAccessibilityService.alive || !pm.isInteractive()) delay = 2000;
      else {
        android.app.usage.UsageStatsManager um = (android.app.usage.UsageStatsManager) getSystemService("usagestats");
        long now = System.currentTimeMillis();
        android.app.usage.UsageEvents ev = um.queryEvents(Math.max(hwLast, now - 10000), now + 1000);
        android.app.usage.UsageEvents.Event e = new android.app.usage.UsageEvents.Event();
        String pkg = null, cls = null;
        while (ev.hasNextEvent()) { ev.getNextEvent(e); if (e.getEventType() == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND) { pkg = e.getPackageName(); cls = e.getClassName(); hwLast = e.getTimeStamp() + 1; } }
        if (pkg != null) onFg(pkg, cls == null ? "" : cls);
      }
    } catch (Exception ex) { delay = 3000; }
    h.postDelayed(this, delay);
  } };
  void onFg(String pkg, String cls) {
    if (pkg.equals("com.amazon.tv.launcher")) { if (cls.contains("HomeActivity")) hwHome(); return; }
    if (pkg.equals(getPackageName())) { if (cls.endsWith("MainActivity")) hwFg = pkg; return; }
    if (GcAccessibilityService.ignored(pkg)) return;
    hwFg = pkg; cfg().edit().putString("lastApp", pkg).apply();
  }
  void hwHome() {
    if (System.currentTimeMillis() < GcAccessibilityService.graceUntil) return;
    if (!cfg().getBoolean("homeGuard", true)) return;
    long now = android.os.SystemClock.uptimeMillis();
    if (now - hwSeqStart > 1600) { hwSeqStart = now; hwSeq = 1; hwOrigin = hwFg; } else hwSeq++;
    if (hwSeq >= 2 && getPackageName().equals(hwOrigin) && GcAccessibilityService.returnToLastApp(this)) { hwSeqStart = 0; return; }
    showCover();
    try { startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP)); } catch (Exception ex) {}
  }
  // Android holds new screens ~5 s after Home; an overlay may appear at once, so hide the Amazon home behind one until ours opens.
  View cover;
  final Runnable coverTimeout = new Runnable() { public void run() { hideCover(); } };
  void showCover() {
    if (cover != null) return;
    try {
      LinearLayout box = new LinearLayout(this) {
        @Override public boolean dispatchKeyEvent(KeyEvent e) {   // swallow the remote while we wait; OK = back to the last app
          if (e.getAction() == KeyEvent.ACTION_UP && (e.getKeyCode() == KeyEvent.KEYCODE_DPAD_CENTER || e.getKeyCode() == KeyEvent.KEYCODE_ENTER)) { hideCover(); GcAccessibilityService.returnToLastApp(AlertService.this); }
          if (e.getKeyCode() == KeyEvent.KEYCODE_BACK && e.getAction() == KeyEvent.ACTION_UP) hideCover();
          return true; }
      };
      box.setOrientation(LinearLayout.VERTICAL); box.setGravity(Gravity.CENTER);
      GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF0E1A33, 0xFF060A14}); box.setBackground(bg);
      TextView t = new TextView(this); t.setText("\u2302  Home"); t.setTextColor(Color.WHITE); t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30); t.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL)); t.setGravity(Gravity.CENTER);
      TextView s2 = new TextView(this); String app = GcAccessibilityService.lastAppLabel(this);
      s2.setText("Opening your home screen\u2026" + (app.length() > 0 ? "\nPress OK to go back to " + app : "")); s2.setTextColor(0xFF9FB0D6); s2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15); s2.setGravity(Gravity.CENTER); s2.setPadding(0, dp(10), 0, 0);
      box.addView(t); box.addView(s2);
      WindowManager.LayoutParams p = overlayParams(true);
      p.width = ViewGroup.LayoutParams.MATCH_PARENT; p.height = ViewGroup.LayoutParams.MATCH_PARENT; p.gravity = Gravity.TOP | Gravity.START; p.x = 0; p.y = 0;
      cover = box; wm.addView(cover, p); box.setFocusable(true); box.requestFocus();
      h.removeCallbacks(coverTimeout); h.postDelayed(coverTimeout, 9000);
    } catch (Exception e) { cover = null; }
  }
  final Runnable jumpTimeout = new Runnable() { public void run() { hideJump(); } };
  void showJump(String title, String uri) {
    if (muted() || title == null || uri == null) return;
    jumpUri = uri; jumpUntil = System.currentTimeMillis() + 12000;
    h.post(new Runnable(){ public void run(){
      hideJump2();
      try {
        LinearLayout box = new LinearLayout(AlertService.this); box.setOrientation(LinearLayout.HORIZONTAL); box.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable(); bg.setColor(0xF0101A30); bg.setCornerRadius(dp(10)); bg.setStroke(dp(2), 0xFFE5533C); box.setBackground(bg);
        box.setPadding(dp(14), dp(8), dp(14), dp(8));
        TextView t = new TextView(AlertService.this); t.setText(title + (GcAccessibilityService.alive ? "   —   press \u2630 to watch" : "")); t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15); t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        box.addView(t);
        WindowManager.LayoutParams p = overlayParams(false);
        p.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL; p.x = 0; p.y = dp(tickerWanted() ? 52 : 16);
        p.width = ViewGroup.LayoutParams.WRAP_CONTENT; p.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        jumpBar = box; wm.addView(jumpBar, p);
        h.removeCallbacks(jumpTimeout); h.postDelayed(jumpTimeout, 12000);
      } catch (Exception e) { jumpBar = null; }
    } });
  }
  void hideJump() { jumpUri = null; jumpUntil = 0; h.post(new Runnable(){ public void run(){ hideJump2(); } }); }
  void hideJump2() { h.removeCallbacks(jumpTimeout); if (jumpBar != null) { try { wm.removeView(jumpBar); } catch (Exception e) {} jumpBar = null; } }
  void hideCover() { h.removeCallbacks(coverTimeout); if (cover != null) { try { wm.removeView(cover); } catch (Exception e) {} cover = null; } }

  // ---------- view settings: Gamecast size, bottom ticker ----------
  SharedPreferences cfg() { return getSharedPreferences("cfg", MODE_PRIVATE); }
  int[] gcDims() { return gcDimsFor(cfg().getString("gcSize", "s")); }
  int[] gcDimsFor(String s) { if ("l".equals(s)) return new int[]{dp(460), dp(468)}; if ("m".equals(s)) return new int[]{dp(270), dp(176)}; return new int[]{dp(232), dp(118)}; }
  void gcTemp(final String s) { h.post(new Runnable(){ public void run(){ if (gamecast == null) return; try { WindowManager.LayoutParams p = (WindowManager.LayoutParams) gamecast.getLayoutParams(); int[] d = gcDimsFor(s); if (p.width == d[0] && p.height == d[1]) return; p.width = d[0]; p.height = d[1]; wm.updateViewLayout(gamecast, p); placePropCard(); } catch (Exception e) {} } }); }
  void setGamecastSize(String s) { cfg().edit().putString("gcSize", s).apply(); h.post(new Runnable(){ public void run(){
    if (gamecast == null) return; try { WindowManager.LayoutParams p = (WindowManager.LayoutParams) gamecast.getLayoutParams(); int[] d = gcDims(); p.width = d[0]; p.height = d[1]; wm.updateViewLayout(gamecast, p); placePropCard(); } catch (Exception e) {} } }); }
  boolean tickerWanted() { String m = cfg().getString("ticker", "off"); return m.length() > 0 && !"off".equals(m); }
  void setTicker(String m) { cfg().edit().putString("ticker", m).apply(); h.post(new Runnable(){ public void run(){ syncTicker(); } }); }
  void setHomeFront(boolean on) { homeFront = on; if (on) h.postDelayed(new Runnable(){ public void run(){ hideCover(); } }, 400); h.post(new Runnable(){ public void run(){ syncTicker(); } }); }
  int tickerH() { return dp(44); }
  void syncTicker() { homeFront = MainActivity.resumed; if (tickerWanted() && !homeFront) showTicker(); else hideTicker(); placeGamecast(); placePropCard(); }
  void showTicker() {
    if (tickerWrap != null) return;
    try {
      // Light mode: no web page of its own. The bet-card page (already running for pop-ups) works out
      // the chips and hands them over, so the TV fetches and decrypts everything once, not twice.
      if (propCard == null) showPropCard();
      FrameLayout wrap = new FrameLayout(this);
      // native strip (hidden until the page hands us chips; the WebView stays as fallback)
      boolean top = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("tickerTop", false); // top keeps the broadcast's own score bar visible
      LinearLayout col = new LinearLayout(this); col.setOrientation(LinearLayout.VERTICAL); col.setVisibility(View.GONE);
      View line = new View(this); line.setBackgroundColor(0xCCFFCC00);
      tickerClip = new FrameLayout(this); tickerClip.setBackgroundColor(0xC00A101F); tickerClip.setClipChildren(true);
      tickerStrip = new LinearLayout(this); tickerStrip.setOrientation(LinearLayout.HORIZONTAL); tickerStrip.setGravity(Gravity.CENTER_VERTICAL);
      tickerClip.addView(tickerStrip, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
      if (top) { // strip first, gold line underneath it
        col.addView(tickerClip, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30)));
        col.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2)));
      } else {
        col.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2)));
        col.addView(tickerClip, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30)));
      }
      FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
      cp.gravity = top ? Gravity.TOP : Gravity.BOTTOM; wrap.addView(col, cp);
      WindowManager.LayoutParams p = overlayParams(false);
      p.flags |= WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
      p.gravity = (top ? Gravity.TOP : Gravity.BOTTOM) | Gravity.START; p.x = 0; p.y = 0;
      p.width = ViewGroup.LayoutParams.MATCH_PARENT; p.height = tickerH();
      tickerWrap = wrap; wm.addView(tickerWrap, p);
      if (propCard != null) try { propCard.evaluateJavascript("window.TK_NATIVE&&TK_NATIVE()", null); } catch (Exception e) {}
    } catch (Exception e) { android.util.Log.e("HOMETV", "ticker fail", e); tickerWrap = null; tickerStrip = null; tickerClip = null; }
  }
  void hideTicker() {
    tickerAnimStop();
    if (tickerWrap != null) { try { wm.removeView(tickerWrap); } catch (Exception e) {} }
    if (ticker != null) { try { ticker.destroy(); } catch (Exception e) {} }
    ticker = null; tickerWrap = null; tickerStrip = null; tickerClip = null; tickerCopyW = 0; tickerX = 0; tickerSig = null; tickerLastJson = null;
  }
  // ----- native ticker drawing -----
  // Flip mode: show one screenful, hold, fade to the next. The TV draws a few frames every few seconds
  // instead of 60 a second, so it looks clean even when YouTube TV has the box maxed out.
  void flipStart() { if (flipRun != null) return; flipRun = new Runnable(){ public void run(){
      if (flipRun != this || tickerStrip == null || tickerClip == null) return;
      final int lane = tickerClip.getWidth() > 0 ? tickerClip.getWidth() : getResources().getDisplayMetrics().widthPixels;
      int cur = (int) -tickerX, next = 0, x = 0, lim = tickerCopyW;
      for (int i = 0; i < tickerStrip.getChildCount(); i++) { View c = tickerStrip.getChildAt(i);
        ViewGroup.MarginLayoutParams mp = (ViewGroup.MarginLayoutParams) c.getLayoutParams(); int w = c.getMeasuredWidth() + mp.leftMargin + mp.rightMargin;
        if (x >= lim) { next = 0; break; }
        if (x > cur && x + w > cur + lane) { next = x; break; } x += w; }
      final int target = next;
      tickerStrip.animate().alpha(0f).setDuration(180).withEndAction(new Runnable(){ public void run(){
        if (tickerStrip == null) return; tickerX = -target; tickerStrip.setTranslationX(tickerX); tickerStrip.animate().alpha(1f).setDuration(220).start(); } }).start();
      h.postDelayed(this, Math.max(3500, Math.min(9000, 6000 * 30 / Math.max(10, tickerSpeed)))); } };
    h.postDelayed(flipRun, 5000); }
  void tickerAnimStart() {
    if (tickerFlip) { tickerCb = null; flipStart(); return; }
    flipRun = null; if (tickerStrip != null) tickerStrip.setAlpha(1f);
    if (tickerCb != null) return; tickerLastT = 0;
    tickerCb = new android.view.Choreographer.FrameCallback() { public void doFrame(long t) {
      if (tickerStrip == null || tickerCb == null) return;
      if (tickerLastT != 0 && tickerCopyW > 0) {
        // Move a whole number of pixels on a steady cadence: fractional steps (0.8 px/frame) made
        // the text jump 1,1,1,0,1 and read as stutter. Dropped frames are made up so speed stays true.
        float dt = (t - tickerLastT) / 1e9f; if (dt > 0.2f) dt = 0.2f;
        int frames = Math.max(1, Math.round(dt * 60f));
        float pxPerFrame = tickerSpeed * getResources().getDisplayMetrics().density / 60f;
        int step, every;
        if (pxPerFrame < 0.75f) { step = 1; every = 2; } else { step = Math.max(1, Math.round(pxPerFrame)); every = 1; }
        tickerFrame += frames; int moves = tickerFrame / every; tickerFrame -= moves * every;
        tickerX -= moves * step;
        if (-tickerX >= tickerCopyW) tickerX += tickerCopyW;
        if (-tickerX >= tickerCopyW) tickerX = 0;   // self-heal: never let the offset outrun the content
        tickerStrip.setTranslationX(tickerX);
      }
      tickerLastT = t;
      android.view.Choreographer.getInstance().postFrameCallback(this);
    } };
    android.view.Choreographer.getInstance().postFrameCallback(tickerCb);
  }
  void tickerAnimStop() { tickerCb = null; flipRun = null; }
  void tickerApply(String json) {
    if (tickerStrip == null || tickerClip == null) return;
    try {
      JSONObject o = new JSONObject(json);
      tickerSpeed = Math.max(6, o.optInt("speed", 24)); boolean wasFlip = tickerFlip; tickerFlip = "flip".equals(o.optString("style", "")); if (wasFlip != tickerFlip) tickerAnimStop();
      JSONArray a = o.getJSONArray("items");
      int real = 0; for (int i = 0; i < a.length(); i++) if (a.getJSONObject(i).optString("t", "").trim().length() > 0) real++;
      android.util.Log.i("HOMETV", "tickerApply items=" + a.length() + " real=" + real + " x=" + (int) tickerX + " copyW=" + tickerCopyW);
      if (real == 0 && tickerStrip.getChildCount() > 0) return;           // a blank update never wipes a strip that has content
      if (json.equals(tickerLastJson)) return;                              // nothing changed: leave the strip alone
      String sig = tickerShape(a);
      if (sig.equals(tickerSig) && tickerStrip.getChildCount() > 0 && tickerUpdateInPlace(a)) { tickerLastJson = json; return; }
      tickerSig = sig; tickerLastJson = json;
      if (ticker != null) ticker.setVisibility(View.INVISIBLE);           // page keeps running, stops drawing
      ((View) tickerClip.getParent()).setVisibility(View.VISIBLE);        // the native column
      tickerStrip.removeAllViews();
      for (int copy = 0; copy < 2; copy++) {
        for (int i = 0; i < a.length(); i++) addChip(a.getJSONObject(i));
        View gap = new View(this); tickerStrip.addView(gap, new LinearLayout.LayoutParams(dp(28), 1));
      }
      // measure synchronously: waiting for layout races the next rebuild and can read 0,
      // which parked the strip as "fits on one screen" when it didn't
      int n = tickerStrip.getChildCount() / 2, w = 0, wAll = 0;
      for (int i = 0; i < tickerStrip.getChildCount(); i++) {
        View c = tickerStrip.getChildAt(i);
        c.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                  View.MeasureSpec.makeMeasureSpec(dp(24), View.MeasureSpec.AT_MOST));
        ViewGroup.MarginLayoutParams mp = (ViewGroup.MarginLayoutParams) c.getLayoutParams();
        int cw = c.getMeasuredWidth() + mp.leftMargin + mp.rightMargin;
        wAll += cw; if (i < n) w += cw;
      }
      tickerCopyW = w;
      // CRITICAL: a wrap-content row gets capped at screen width, which silently clipped every
      // chip past the first screenful. Give the row its real width so all chips exist.
      tickerStrip.setLayoutParams(new FrameLayout.LayoutParams(Math.max(wAll, 1), ViewGroup.LayoutParams.MATCH_PARENT));
      tickerStrip.setClipChildren(false);
      int lane = tickerClip.getWidth(); if (lane <= 0) lane = getResources().getDisplayMetrics().widthPixels;
      if (w <= lane - dp(10)) { // fits on one screen: park it, drop the duplicate copy
        while (tickerStrip.getChildCount() > n) tickerStrip.removeViewAt(n);
        tickerAnimStop(); tickerX = 0; tickerStrip.setTranslationX(0); tickerCopyW = 0;
      } else {
        if (-tickerX >= w) tickerX = 0;
        tickerStrip.setTranslationX(tickerX);
        tickerAnimStart();
      }
    } catch (Exception e) { android.util.Log.e("HOMETV", "tickerApply", e); }
  }
  // the "shape" of the strip: which chips, which pictures, how many parts. Same shape = just new numbers.
  String tickerShape(JSONArray a) {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < a.length(); i++) { JSONObject it = a.optJSONObject(i); if (it == null || it.optString("t", "").trim().length() == 0) { b.append('_'); continue; }
      b.append(it.optInt("lab", 0)).append(it.optInt("tab", 0)).append(it.optInt("g", 0)).append(it.optString("d", "").length() > 3 ? 'd' : '-').append(it.optString("i", "")).append('|');
      JSONArray ps = it.optJSONArray("p"); if (ps != null) for (int k = 0; k < ps.length(); k++) { JSONObject pt = ps.optJSONObject(k); if (pt == null) continue; b.append(pt.optString("i", "")).append(pt.optString("t", "").length() > 0 ? 'T' : '-').append(pt.optInt("k", 0)).append(','); }
      b.append(';'); }
    return b.toString(); }
  boolean tickerUpdateInPlace(JSONArray a) {
    try {
      java.util.List<JSONObject> real = new java.util.ArrayList<>(); for (int i = 0; i < a.length(); i++) { JSONObject it = a.getJSONObject(i); if (it.optString("t", "").trim().length() > 0) real.add(it); }
      int ci = 0, perCopy = real.size(), copies = tickerCopyW > 0 ? 2 : 1;
      for (int copy = 0; copy < copies; copy++) {
        for (int i = 0; i < perCopy; i++) { View v = tickerStrip.getChildAt(ci++); if (!(v instanceof LinearLayout)) return false; updateChip((LinearLayout) v, real.get(i)); }
        if (copies == 2) ci++; // the gap after each copy
      }
      // re-measure: a score going 9 -> 10 widens its chip a little
      int n = copies == 2 ? perCopy + 1 : perCopy, w = 0, wAll = 0;
      for (int i = 0; i < tickerStrip.getChildCount(); i++) { View c = tickerStrip.getChildAt(i);
        c.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED), View.MeasureSpec.makeMeasureSpec(dp(32), View.MeasureSpec.AT_MOST));
        ViewGroup.MarginLayoutParams mp = (ViewGroup.MarginLayoutParams) c.getLayoutParams(); int cw = c.getMeasuredWidth() + mp.leftMargin + mp.rightMargin; wAll += cw; if (i < n) w += cw; }
      if (copies == 2) { tickerCopyW = w; while (-tickerX >= tickerCopyW && tickerCopyW > 0) tickerX += tickerCopyW; }
      ViewGroup.LayoutParams lp = tickerStrip.getLayoutParams(); if (lp.width != wAll) { lp.width = Math.max(wAll, 1); tickerStrip.setLayoutParams(lp); }
      return true;
    } catch (Exception e) { return false; }
  }
  void updateChip(LinearLayout chip, JSONObject it) {
    JSONArray parts = it.optJSONArray("p"); int vi = 0;
    if (parts != null) {
      for (int k = 0; k < parts.length(); k++) { JSONObject pt = parts.optJSONObject(k); if (pt == null) continue;
        if (pt.optString("i", "").length() > 4) vi++;
        String t2 = pt.optString("t", ""); if (t2.length() > 0) { View v = chip.getChildAt(vi++); if (v instanceof TextView) { TextView tv = (TextView) v; if (!t2.contentEquals(tv.getText())) tv.setText(t2);
          int kind = pt.optInt("k", 0); tv.setTextColor(kind == 1 ? 0xFF8F9BB8 : kind == 2 ? (pt.optInt("live", 0) == 1 ? 0xFFFFCC00 : 0xFFB5C0DA) : 0xFFFFFFFF); } } }
      return; }
    if (it.optString("i", "").length() > 4) vi++;
    View v = chip.getChildAt(vi++); String txt = it.optString("t", "").trim();
    if (v instanceof TextView && !txt.contentEquals(((TextView) v).getText())) ((TextView) v).setText(txt);
    String d = it.optString("d", ""); View dot = chip.getChildAt(vi);
    if (d.length() > 3 && dot != null && dot.getBackground() instanceof GradientDrawable) { try { ((GradientDrawable) dot.getBackground()).setColor(Color.parseColor(d)); } catch (Exception e) {} }
  }
  void addChip(JSONObject it) {
    String txt = it.optString("t", "").trim(); if (txt.length() == 0) return;
    boolean lab = it.optInt("lab", 0) == 1, tab = it.optInt("tab", 0) == 1, grouped = it.optInt("g", 0) == 1;
    LinearLayout chip = new LinearLayout(this); chip.setOrientation(LinearLayout.HORIZONTAL); chip.setGravity(Gravity.CENTER_VERTICAL);
    GradientDrawable bg = new GradientDrawable(); bg.setCornerRadius(dp(12));
    if (tab || lab) { bg.setColor(0xFFFFCC00); } else { bg.setColor(0xE0121C36); if (grouped) bg.setStroke(dp(1), 0x88FFCC00); }
    chip.setBackground(bg); chip.setPadding(dp(8), 0, dp(8), 0);
    org.json.JSONArray parts = it.optJSONArray("p");
    if (parts != null) {
      // game chip: logo, ABBR score, logo, ABBR score, status — each part laid out with real spacing
      for (int k = 0; k < parts.length(); k++) {
        JSONObject pt = parts.optJSONObject(k); if (pt == null) continue;
        String pi = pt.optString("i", ""), pt2 = pt.optString("t", "");
        if (pi.length() > 4) { ImageView iv = new ImageView(this); iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
          LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(24), dp(24)); ip.rightMargin = dp(4); if (k > 0) ip.leftMargin = dp(8);
          chip.addView(iv, ip); loadFace(iv, pi); }
        if (pt2.length() > 0) { TextView t2 = new TextView(this); t2.setText(pt2); t2.setTypeface(Typeface.DEFAULT_BOLD); t2.setSingleLine(true);
          int kind = pt.optInt("k", 0); // 0 normal, 1 loser (dim), 2 status
          t2.setTextSize(TypedValue.COMPLEX_UNIT_DIP, kind == 2 ? 11.5f : 13.5f);
          t2.setTextColor(kind == 1 ? 0xFF8F9BB8 : kind == 2 ? (pt.optInt("live", 0) == 1 ? 0xFFFFCC00 : 0xFFB5C0DA) : 0xFFFFFFFF);
          LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
          if (kind == 2) tp.leftMargin = dp(10); chip.addView(t2, tp); }
      }
      LinearLayout.LayoutParams lpg = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
      lpg.leftMargin = dp(4); lpg.rightMargin = dp(4); tickerStrip.addView(chip, lpg); return;
    }
    String img = it.optString("i", "");
    if (img.length() > 4) {
      final ImageView iv = new ImageView(this); iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
      LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(18), dp(18)); ip.rightMargin = dp(4);
      chip.addView(iv, ip); loadFace(iv, img);
    }
    TextView tv = new TextView(this); tv.setText(txt); tv.setTypeface(Typeface.DEFAULT_BOLD);
    tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f); tv.setSingleLine(true);
    tv.setTextColor((tab || lab) ? 0xFF141414 : 0xFFF2F6FF);
    chip.addView(tv);
    String d = it.optString("d", "");
    if (d.length() > 3) { View dot = new View(this); GradientDrawable db = new GradientDrawable(); db.setShape(GradientDrawable.OVAL);
      int c = 0xFFF1C40F; try { c = Color.parseColor(d); } catch (Exception e) {}
      db.setColor(c); dot.setBackground(db);
      LinearLayout.LayoutParams dpm = new LinearLayout.LayoutParams(dp(8), dp(8)); dpm.leftMargin = dp(5); chip.addView(dot, dpm); }
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24));
    lp.leftMargin = dp(3); lp.rightMargin = dp(3);
    tickerStrip.addView(chip, lp);
  }
  // Pictures are fetched once, then shrunk to about the size they're drawn at: a full ESPN headshot
  // is ~350px and 80 of them at full size ate memory the TV doesn't have.
  Bitmap smallBitmap(String url, int px) throws Exception {
    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); InputStream is = new URL(url).openStream();
    byte[] buf = new byte[16384]; int n; while ((n = is.read(buf)) > 0) bo.write(buf, 0, n); is.close(); byte[] b = bo.toByteArray();
    BitmapFactory.Options o = new BitmapFactory.Options(); o.inJustDecodeBounds = true; BitmapFactory.decodeByteArray(b, 0, b.length, o);
    int ss = 1; while (Math.max(o.outWidth, o.outHeight) / (ss * 2) >= px) ss *= 2;
    BitmapFactory.Options o2 = new BitmapFactory.Options(); o2.inSampleSize = ss; Bitmap bm = BitmapFactory.decodeByteArray(b, 0, b.length, o2);
    if (bm == null) return null; int big = Math.max(bm.getWidth(), bm.getHeight());
    if (big > px * 1.4f) { float k = px / (float) big; Bitmap sm = Bitmap.createScaledBitmap(bm, Math.max(1, Math.round(bm.getWidth() * k)), Math.max(1, Math.round(bm.getHeight() * k)), true); if (sm != bm) bm.recycle(); bm = sm; }
    return bm; }
  void loadFace(final ImageView iv, final String url) {
    Bitmap c; synchronized (faceCache) { c = faceCache.get(url); }
    if (c != null) { iv.setImageBitmap(c); return; }
    new Thread(new Runnable() { public void run() {
      try { final Bitmap bm = smallBitmap(url, dp(36));
        if (bm != null) { synchronized (faceCache) { if (faceCache.size() > 60) faceCache.clear(); faceCache.put(url, bm); }
          h.post(new Runnable(){ public void run(){ iv.setImageBitmap(bm); } }); }
      } catch (Exception e) {}
    } }).start();
  }
  int propY() { int y = dp(14) + (tickerWrap != null ? tickerH() + dp(4) : 0); if (gamecast != null && gcBottom()) { try { y += ((WindowManager.LayoutParams) gamecast.getLayoutParams()).height + dp(6); } catch (Exception e) {} } return y; }
  void placePropCard() { if (propCard == null) return; try { WindowManager.LayoutParams p = (WindowManager.LayoutParams) propCard.getLayoutParams(); if (p.y != propY()) { p.y = propY(); wm.updateViewLayout(propCard, p); } } catch (Exception e) {} }

  GradientDrawable bgCard() { GradientDrawable g = new GradientDrawable(); g.setColor(0xF00B1020); g.setCornerRadius(dp(14)); g.setStroke(dp(2), 0xFFFFCC00); return g; }

  void loadLogo(final ImageView iv, final String url) {
    if (url == null || url.length() == 0) { iv.setVisibility(View.GONE); return; }
    new Thread(new Runnable() { public void run() {
      try { final Bitmap bm = smallBitmap(url, dp(48));
        if (bm != null) h.post(new Runnable(){ public void run(){ iv.setImageBitmap(bm); } }); } catch (Exception e) {}
    } }).start();
  }

  // ---------- persistent scorebug ----------
  void showBug(final String text, final String logo) {
    h.post(new Runnable() { public void run() {
      if (muted() || !bannersOn()) return;
      if (bug == null) {
        LinearLayout row = new LinearLayout(AlertService.this); row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable g = new GradientDrawable(); g.setColor(0xD9000000); g.setCornerRadius(dp(10)); g.setStroke(dp(2), 0xFFFFCC00);
        row.setBackground(g); row.setPadding(dp(10), dp(5), dp(12), dp(5));
        bugLogo = new ImageView(AlertService.this); LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(26), dp(26)); lp.rightMargin = dp(8); row.addView(bugLogo, lp);
        bugText = new TextView(AlertService.this); bugText.setTextColor(Color.WHITE); bugText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15); bugText.setTypeface(Typeface.DEFAULT_BOLD); row.addView(bugText);
        WindowManager.LayoutParams p = overlayParams(false);
        p.gravity = Gravity.TOP | Gravity.START; p.x = dp(16); p.y = dp(12);
        bug = row; wm.addView(bug, p);
      }
      bugText.setText(text); loadLogo(bugLogo, logo);
    } });
  }
  // ---------- corner score bug for one followed team (polls ESPN itself, no page needed) ----------
  LinearLayout sbView; ImageView sbL1, sbL2; TextView sbT1, sbT2, sbSt; String sbU1 = "", sbU2 = "";
  final Runnable sbPoll = new Runnable() { public void run() { sbTick(); } };
  void sbTick() {
    final SharedPreferences p = getSharedPreferences("cfg", MODE_PRIVATE);
    final String lg = p.getString("sbLg", ""), team = p.getString("sbTeam", "");
    long fin = p.getLong("sbFinal", 0), now = System.currentTimeMillis();
    if (lg.length() == 0 || now > p.getLong("sbUntil", 0) || (fin > 0 && now - fin > 10 * 60000L)) { sbHide(); return; }
    new Thread(new Runnable() { public void run() {
      try {
        InputStream is = new URL("https://site.api.espn.com/apis/site/v2/sports/" + lg + "/scoreboard").openStream();
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); byte[] buf = new byte[8192]; int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n); is.close();
        JSONArray ev = new JSONObject(bo.toString("UTF-8")).optJSONArray("events");
        JSONObject hit = null; String want = team.toLowerCase();
        for (int i = 0; ev != null && i < ev.length() && hit == null; i++) {
          JSONObject c = ev.getJSONObject(i).getJSONArray("competitions").getJSONObject(0); JSONArray cs = c.getJSONArray("competitors");
          for (int k = 0; k < cs.length(); k++) { JSONObject t = cs.getJSONObject(k).optJSONObject("team"); if (t == null) continue;
            if (want.equals(t.optString("abbreviation").toLowerCase()) || t.optString("displayName").toLowerCase().contains(want)) { hit = ev.getJSONObject(i); break; } } }
        if (hit != null) {
          JSONObject c = hit.getJSONArray("competitions").getJSONObject(0); JSONArray cs = c.getJSONArray("competitors");
          JSONObject a = cs.getJSONObject(0), b = cs.getJSONObject(1);
          if ("home".equals(a.optString("homeAway"))) { JSONObject t = a; a = b; b = t; } // away first, home second
          JSONObject st = hit.optJSONObject("status"); JSONObject ty = st != null ? st.optJSONObject("type") : null;
          final String state = ty != null ? ty.optString("state") : "pre";
          final String det = ty != null ? ty.optString("shortDetail") : "";
          final String t1 = a.getJSONObject("team").optString("abbreviation") + (state.equals("pre") ? "" : "  " + a.optString("score"));
          final String t2 = b.getJSONObject("team").optString("abbreviation") + (state.equals("pre") ? "" : "  " + b.optString("score"));
          final String u1 = a.getJSONObject("team").optString("logo"), u2 = b.getJSONObject("team").optString("logo");
          if ("post".equals(state) && p.getLong("sbFinal", 0) == 0) p.edit().putLong("sbFinal", System.currentTimeMillis()).apply();
          h.post(new Runnable() { public void run() { sbShow(u1, t1, u2, t2, det, "in".equals(state)); } });
        }
      } catch (Exception e) { android.util.Log.e("HOMETV", "sb", e); }
      h.postDelayed(sbPoll, 20000);
    } }).start();
  }
  void sbShow(String u1, String t1, String u2, String t2, String det, boolean live) {
    if (muted()) { sbHide(); return; }
    if (sbView == null) {
      LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
      GradientDrawable g = new GradientDrawable(); g.setColor(0xD90B1020); g.setCornerRadius(dp(10)); g.setStroke(dp(1), 0x99FFCC00);
      row.setBackground(g); row.setPadding(dp(10), dp(5), dp(12), dp(5));
      sbL1 = new ImageView(this); sbT1 = sbText(14); sbL2 = new ImageView(this); sbT2 = sbText(14); sbSt = sbText(11);
      LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(dp(24), dp(24)); l1.rightMargin = dp(5); row.addView(sbL1, l1); row.addView(sbT1);
      LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(dp(24), dp(24)); l2.leftMargin = dp(12); l2.rightMargin = dp(5); row.addView(sbL2, l2); row.addView(sbT2);
      LinearLayout.LayoutParams ls = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT); ls.leftMargin = dp(12); row.addView(sbSt, ls);
      WindowManager.LayoutParams wp = overlayParams(false); wp.gravity = Gravity.TOP | Gravity.START; wp.x = dp(16); wp.y = dp(12);
      try { wm.addView(row, wp); sbView = row; } catch (Exception e) { android.util.Log.e("HOMETV", "sbShow", e); return; }
    }
    sbT1.setText(t1); sbT2.setText(t2); sbSt.setText(det); sbSt.setTextColor(live ? 0xFFFFCC00 : 0xFFB5C0DA);
    if (!u1.equals(sbU1)) { sbU1 = u1; loadFace(sbL1, u1); } if (!u2.equals(sbU2)) { sbU2 = u2; loadFace(sbL2, u2); }
  }
  TextView sbText(float sz) { TextView t = new TextView(this); t.setTextColor(Color.WHITE); t.setTypeface(Typeface.DEFAULT_BOLD); t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sz); t.setSingleLine(true); return t; }
  void sbHide() { h.post(new Runnable() { public void run() { if (sbView != null) { try { wm.removeView(sbView); } catch (Exception e) {} sbView = null; sbU1 = ""; sbU2 = ""; } } }); }
  void clearBug() { h.post(new Runnable(){ public void run(){ if (bug != null) { try { wm.removeView(bug); } catch (Exception e) {} bug = null; } } }); }

  // ---------- floating prop-tracker card (bottom-left, non-focusable so it never steals the remote) ----------
  String baseUrl() { SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE); String home = sp.getString("home", ""); return home.replaceAll("[?#].*$", ""); }
  boolean propFocused = false;
  // ☰ double-press: show -> take the remote -> hide
  void togglePropCard() { if (propCard == null) showPropCard(); else if (!propFocused) focusPropCard(); else hidePropCard(); }
  void setPropFocusable(boolean on) {
    if (propCard == null) return;
    try { WindowManager.LayoutParams p = (WindowManager.LayoutParams) propCard.getLayoutParams();
      if (on) p.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE; else p.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
      wm.updateViewLayout(propCard, p); propFocused = on;
      if (on) { propCard.setFocusable(true); propCard.setFocusableInTouchMode(true); propCard.requestFocus(); }
      propCard.evaluateJavascript("window.PROPS&&PROPS.focus&&PROPS.focus(" + (on ? "true" : "false") + ")", null);
    } catch (Exception e) {}
  }
  void focusPropCard() { setPropFocusable(true); }
  void releasePropCard() { setPropFocusable(false); if (gamecast != null) { try { WindowManager.LayoutParams p = (WindowManager.LayoutParams) gamecast.getLayoutParams(); wm.updateViewLayout(gamecast, p); gamecast.requestFocus(); } catch (Exception e) {} } }
  void showPropCard() {
    if (propCard != null) { if (cfg().getBoolean("propcard", true)) try { propCard.evaluateJavascript("window.PROPS&&PROPS.showCard&&PROPS.showCard()", null); } catch (Exception e) {} return; }
    String base = baseUrl(); if (base.length() == 0) return;
    try {
      WebView wv = new WebView(this);
      wv.setBackgroundColor(0x00000000);
      WebSettings s = wv.getSettings(); s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true); s.setDatabaseEnabled(true);
      try { s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW); } catch (Exception e) {}
      s.setMediaPlaybackRequiresUserGesture(false);
      wv.setWebViewClient(new WebViewClient());
      wv.setWebChromeClient(new android.webkit.WebChromeClient(){ @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage m){ android.util.Log.i("HOMETV", "js["+m.lineNumber()+"] "+m.message()); return true; } });

      wv.loadUrl(base + "props.html?corner=1" + (cfg().getBoolean("propcard", true) ? "" : "&nocard=1") + "&t=" + (System.currentTimeMillis() / 300000L));
      wv.addJavascriptInterface(new OverlayBridge(), "OV");
      wv.setOnKeyListener(new android.view.View.OnKeyListener() {
        public boolean onKey(android.view.View v, int code, KeyEvent ev) {
          if (!propFocused) return false;
          if (ev.getAction() != KeyEvent.ACTION_UP) return code == KeyEvent.KEYCODE_BACK;
          if (code == KeyEvent.KEYCODE_BACK) { releasePropCard(); return true; }
          if (code == KeyEvent.KEYCODE_DPAD_UP && gamecast != null) { releasePropCard(); return true; }
          return false;
        }
      });
      WindowManager.LayoutParams p = overlayParams(false);
      p.flags |= WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
      p.gravity = Gravity.BOTTOM | Gravity.START; p.x = dp(14); p.y = propY();
      p.width = dp(250); p.height = dp(300);
      propCard = wv; wm.addView(propCard, p);
      android.util.Log.i("HOMETV", "propcard shown");
      try { propCard.evaluateJavascript("window.PROPS&&PROPS.summon&&PROPS.summon()", null); } catch (Exception e) {}
    } catch (Exception e) { android.util.Log.e("HOMETV", "propcard fail", e); propCard = null; }
  }
  void hidePropCard() { propFocused = false; if (tickerWrap != null && propCard != null) { try { propCard.evaluateJavascript("window.PROPS&&PROPS.hideCard&&PROPS.hideCard()", null); } catch (Exception e) {} return; }
    if (propCard != null) { try { wm.removeView(propCard); } catch (Exception e) {} try { propCard.destroy(); } catch (Exception e) {} propCard = null; } }

  volatile boolean gcHandoffOk = true;   // gamecast page says whether ▾ should hand off (false while expanded / in settings)
  class OverlayBridge {
    @android.webkit.JavascriptInterface public void handoff(boolean ok) { gcHandoffOk = ok; }
    @android.webkit.JavascriptInterface public void focusProps() { h.post(new Runnable(){ public void run(){ if (propCard == null) showPropCard(); focusPropCard(); } }); }
    @android.webkit.JavascriptInterface public void focusGamecast() { h.post(new Runnable(){ public void run(){ releasePropCard(); } }); }
    @android.webkit.JavascriptInterface public void openGamecast() { h.post(new Runnable(){ public void run(){ if (gamecast == null) showGamecast(); releasePropCard(); } }); }
    @android.webkit.JavascriptInterface public void hideProps() { h.post(new Runnable(){ public void run(){ hidePropCard(); } }); }
    @android.webkit.JavascriptInterface public void hideGamecast() { h.post(new Runnable(){ public void run(){ AlertService.this.hideGamecast(); } }); }
    @android.webkit.JavascriptInterface public boolean propsShown() { return propCard != null; }
    @android.webkit.JavascriptInterface public boolean gamecastShown() { return gamecast != null; }
    @android.webkit.JavascriptInterface public void setAlertPrefs(boolean alerts, boolean banners) { AlertService.this.setAlertPrefs(alerts, banners); }
    @android.webkit.JavascriptInterface public void setTicker(String m) { AlertService.this.setTicker(m); }
    @android.webkit.JavascriptInterface public void setTickerItems(final String json) { h.post(new Runnable(){ public void run(){ tickerApply(json); } }); }
    @android.webkit.JavascriptInterface public void setGamecastSize(String s) { AlertService.this.setGamecastSize(s); }
    @android.webkit.JavascriptInterface public void showJump(String title, String uri) { AlertService.this.showJump(title, uri); }
    @android.webkit.JavascriptInterface public boolean canJump() { return true; }
    // ----- overlay menu (☰ double-press) -----
    @android.webkit.JavascriptInterface public String seenAt() { return String.valueOf(AlertService.seenAt(AlertService.this)); }
    @android.webkit.JavascriptInterface public void setGcPos(String pos) { AlertService.this.setGcPos(pos); }
    @android.webkit.JavascriptInterface public String gcPos() { return cfg().getString("gcPos", "tl"); }
    @android.webkit.JavascriptInterface public void gcTemp(String sz) { AlertService.this.gcTemp(sz); }
    @android.webkit.JavascriptInterface public void closeMenu() { h.post(new Runnable(){ public void run(){ hideMenu(); } }); }
    @android.webkit.JavascriptInterface public String tickerMode() { return cfg().getString("ticker", "off"); }
    @android.webkit.JavascriptInterface public boolean tickerTop() { return cfg().getBoolean("tickerTop", false); }
    @android.webkit.JavascriptInterface public void setTickerTop(final boolean top) { cfg().edit().putBoolean("tickerTop", top).apply(); h.post(new Runnable(){ public void run(){ if (tickerWrap != null) { hideTicker(); showTicker(); } } }); }
    @android.webkit.JavascriptInterface public void setGamecast(final boolean on) { h.post(new Runnable(){ public void run(){ if (on) { if (gamecast == null) showGamecast(); } else hideGamecast(); } }); }
    @android.webkit.JavascriptInterface public void setPropCard(final boolean on) { cfg().edit().putBoolean("propcard", on).apply(); h.post(new Runnable(){ public void run(){ if (on) { if (propCard == null) showPropCard(); } else hidePropCard(); } }); }
    @android.webkit.JavascriptInterface public void cardTakeRemote() { h.post(new Runnable(){ public void run(){ hideMenu(); if (propCard == null) showPropCard(); focusPropCard(); } }); }
    @android.webkit.JavascriptInterface public boolean isMuted() { return muted(); }
    @android.webkit.JavascriptInterface public void setMuted(final boolean on) { muteUntil = on ? System.currentTimeMillis() + 60 * 60000L : 0; if (on) h.post(new Runnable(){ public void run(){ clearBug(); dismissCard(); } }); }
    @android.webkit.JavascriptInterface public boolean alertsOn() { return cfg().getBoolean("alerts", true); }
    @android.webkit.JavascriptInterface public boolean bannersOn() { return cfg().getBoolean("banners", true); }
  }
  WebView menu;
  void toggleMenu() { if (menu != null) hideMenu(); else showMenu(); }
  void showMenu() {
    if (menu != null) return;
    String base = baseUrl(); if (base.length() == 0) return;
    try {
      WebView wv = makeWeb(base + "menu.html?t=" + (System.currentTimeMillis() / 300000L));
      wv.addJavascriptInterface(new OverlayBridge(), "OV");
      wv.setFocusable(true); wv.setFocusableInTouchMode(true);
      wv.setOnKeyListener(new android.view.View.OnKeyListener() {
        public boolean onKey(android.view.View v, int code, KeyEvent ev) {
          if (code == KeyEvent.KEYCODE_BACK && ev.getAction() == KeyEvent.ACTION_UP && menu != null) { final WebView mv = menu;
            mv.evaluateJavascript("(window.MENU_BACK&&MENU_BACK())?'1':'0'", new android.webkit.ValueCallback<String>(){ public void onReceiveValue(String v){ if (v == null || !v.contains("1")) hideMenu(); } }); return true; }
          if (code == KeyEvent.KEYCODE_MENU && ev.getAction() == KeyEvent.ACTION_UP) { hideMenu(); return true; }
          if (ev.getAction() == KeyEvent.ACTION_DOWN) { h.removeCallbacks(menuIdle); h.postDelayed(menuIdle, 45000); }
          return code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MENU;
        }
      });
      WindowManager.LayoutParams p = overlayParams(true);
      p.flags |= WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
      p.gravity = Gravity.END | Gravity.CENTER_VERTICAL; p.x = dp(24); p.y = 0; p.width = dp(400); p.height = dp(470);
      menu = wv; wm.addView(menu, p); wv.requestFocus();
      h.postDelayed(menuIdle, 45000);
    } catch (Exception e) { android.util.Log.e("HOMETV", "menu fail", e); menu = null; }
  }
  final Runnable menuIdle = new Runnable() { public void run() { hideMenu(); } };
  void hideMenu() { h.removeCallbacks(menuIdle); if (menu != null) { try { wm.removeView(menu); } catch (Exception e) {} try { menu.destroy(); } catch (Exception e) {} menu = null; } }
  WebView makeWeb(String url) {
    WebView wv = new WebView(this);
    wv.setBackgroundColor(0x00000000);
    WebSettings s = wv.getSettings(); s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true); s.setDatabaseEnabled(true);
    try { s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW); } catch (Exception e) {}
    s.setMediaPlaybackRequiresUserGesture(false);
    wv.setWebViewClient(new WebViewClient());
      wv.setWebChromeClient(new android.webkit.WebChromeClient(){ @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage m){ android.util.Log.i("HOMETV", "js["+m.lineNumber()+"] "+m.message()); return true; } });

    wv.loadUrl(url);
    return wv;
  }

  // ---------- gamecast panel (focusable, left side): D-pad ◂▸ switches games, OK expands, Back hides ----------
  void toggleGamecast() { if (gamecast != null) hideGamecast(); else showGamecast(); }
  boolean gcBottom() { return "bl".equals(cfg().getString("gcPos", "tl")); }
  int gcY() { return gcBottom() ? dp(14) + (tickerWrap != null ? tickerH() + dp(4) : 0) : dp(20); }
  void placeGamecast() { if (gamecast == null) return; try { WindowManager.LayoutParams p = (WindowManager.LayoutParams) gamecast.getLayoutParams();
      int g = Gravity.START | (gcBottom() ? Gravity.BOTTOM : Gravity.TOP); if (p.gravity != g || p.y != gcY()) { p.gravity = g; p.y = gcY(); wm.updateViewLayout(gamecast, p); } } catch (Exception e) {} placePropCard(); }
  void setGcPos(String pos) { cfg().edit().putString("gcPos", "bl".equals(pos) ? "bl" : "tl").apply(); h.post(new Runnable(){ public void run(){ placeGamecast(); } }); }
  boolean gcPassive = false;
  void showGamecast() { showGamecast(false); }
  // passive: just show it, the remote stays with what you're watching (hold ☰ still gives it the remote)
  void showGamecast(boolean passive) {
    if (gamecast != null) { if (!passive) try { gcPassive = false; WindowManager.LayoutParams p = (WindowManager.LayoutParams) gamecast.getLayoutParams(); p.flags &= ~(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL); wm.updateViewLayout(gamecast, p); gamecast.requestFocus(); } catch (Exception e) {} return; }
    String base = baseUrl(); if (base.length() == 0) return;
    try {
      WebView wv = makeWeb(base + "gamecast.html?overlay=1&t=" + (System.currentTimeMillis() / 300000L));
      wv.addJavascriptInterface(new OverlayBridge(), "OV");
      wv.setFocusable(true); wv.setFocusableInTouchMode(true);
      wv.setOnKeyListener(new android.view.View.OnKeyListener() {
        public boolean onKey(android.view.View v, int code, KeyEvent ev) {
          if (code == KeyEvent.KEYCODE_BACK && ev.getAction() == KeyEvent.ACTION_UP) { hideGamecast(); return true; }
          if (code == KeyEvent.KEYCODE_DPAD_DOWN && ev.getAction() == KeyEvent.ACTION_UP && propCard != null && gcHandoffOk) { if (gamecast != null) gamecast.evaluateJavascript("window.GC&&GC.blur&&GC.blur()", null); focusPropCard(); return true; }
          return false;
        }
      });
      WindowManager.LayoutParams p = overlayParams(!passive); gcPassive = passive;
      p.flags |= WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
      // top-left by default; bottom-left sits above the ticker and pushes the bet card up above it
      p.gravity = Gravity.START | (gcBottom() ? Gravity.BOTTOM : Gravity.TOP); p.x = dp(14); p.y = gcY();
      int[] gd = gcDims(); p.width = gd[0]; p.height = gd[1];
      gamecast = wv; wm.addView(gamecast, p); if (!passive) wv.requestFocus(); placePropCard();
      android.util.Log.i("HOMETV", "gamecast shown");
    } catch (Exception e) { android.util.Log.e("HOMETV", "gamecast fail", e); gamecast = null; }
  }
  void hideGamecast() { if (gamecast != null) { try { wm.removeView(gamecast); } catch (Exception e) {} try { gamecast.destroy(); } catch (Exception e) {} gamecast = null; } placePropCard(); }

  WindowManager.LayoutParams overlayParams(boolean focusable) {
    int flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
    if (!focusable) flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
    WindowManager.LayoutParams p = new WindowManager.LayoutParams(
      ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
      Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE, flags, android.graphics.PixelFormat.TRANSLUCENT);
    return p;
  }

  // ---------- interactive pop-up card ----------
  Runnable autoClose = new Runnable() { public void run() { dismissCard(); } };

  void showCard(final JSONObject ev) {
    h.post(new Runnable() { public void run() {
      if (muted() || !bannersOn()) return;
      dismissCard();
      final String title = ev.optString("title", "Update");
      final String message = ev.optString("message", "");
      final String logo = ev.optString("logo", "");
      final String watchUrl = ev.optString("watchUrl", "");
      final JSONArray stats = ev.optJSONArray("stats");

      final FrameLayout rootF = new FrameLayout(AlertService.this);
      final LinearLayout cardL = new LinearLayout(AlertService.this); cardL.setOrientation(LinearLayout.VERTICAL);
      cardL.setBackground(bgCard()); cardL.setPadding(dp(14), dp(12), dp(14), dp(12));
      cardL.setMinimumWidth(dp(330));

      // header: logo + title
      LinearLayout head = new LinearLayout(AlertService.this); head.setOrientation(LinearLayout.HORIZONTAL); head.setGravity(Gravity.CENTER_VERTICAL);
      ImageView lg = new ImageView(AlertService.this); LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(dp(34), dp(34)); llp.rightMargin = dp(10); head.addView(lg, llp); loadLogo(lg, logo);
      TextView tv = new TextView(AlertService.this); tv.setText(title); tv.setTextColor(Color.WHITE); tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19); tv.setTypeface(Typeface.DEFAULT_BOLD); head.addView(tv);
      cardL.addView(head);

      TextView msg = new TextView(AlertService.this); msg.setText(message); msg.setTextColor(0xFFD5DEF5); msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15); LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(-2, -2); mp.topMargin = dp(6); cardL.addView(msg, mp);

      // expandable area (stats + watch), hidden until expanded
      final LinearLayout extra = new LinearLayout(AlertService.this); extra.setOrientation(LinearLayout.VERTICAL); extra.setVisibility(View.GONE);
      LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(-2, -2); ep.topMargin = dp(8); cardL.addView(extra, ep);
      if (stats != null) for (int k = 0; k < stats.length(); k++) {
        TextView s = new TextView(AlertService.this); s.setText("• " + stats.optString(k)); s.setTextColor(0xFFBFC9E6); s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14); s.setPadding(0, dp(2), 0, dp(2)); extra.addView(s);
      }

      // hint / action row
      final TextView hint = new TextView(AlertService.this);
      hint.setTextColor(0xFF9AA3C0); hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
      LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(-2, -2); hp.topMargin = dp(10); cardL.addView(hint, hp);

      rootF.addView(cardL);
      final boolean[] expanded = {false};
      final int[] focus = {0}; // 0 = card, 1 = mute
      final Runnable paint = new Runnable() { public void run() {
        cardL.setBackground(bgCard());
        GradientDrawable g = (GradientDrawable) cardL.getBackground();
        g.setStroke(dp(2), focus[0] == 0 ? 0xFFFFFFFF : 0xFFFFCC00);
        hint.setText(focus[0] == 1 ? "🔕 Mute game alerts (1 hr) — press OK"
          : (expanded[0] ? (watchUrl.length() > 0 ? "OK ▶ Watch the game   ·   ▾ Mute   ·   Back closes" : "▾ Mute   ·   Back closes")
            : "OK: more stats" + (watchUrl.length() > 0 ? " + watch" : "") + "   ·   ▾ Mute   ·   Back closes"));
      } };

      rootF.setFocusable(true); rootF.setFocusableInTouchMode(true);
      rootF.setOnKeyListener(new View.OnKeyListener() {
        public boolean onKey(View v, int code, KeyEvent e) {
          if (e.getAction() != KeyEvent.ACTION_DOWN) return false;
          h.removeCallbacks(autoClose);
          if (code == KeyEvent.KEYCODE_DPAD_DOWN) { focus[0] = 1; paint.run(); return true; }
          if (code == KeyEvent.KEYCODE_DPAD_UP) { focus[0] = 0; paint.run(); return true; }
          if (code == KeyEvent.KEYCODE_BACK) { dismissCard(); return true; }
          if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
            if (focus[0] == 1) { muteUntil = System.currentTimeMillis() + 60 * 60000L; clearBug(); dismissCard(); return true; }
            if (!expanded[0]) { expanded[0] = true; extra.setVisibility(View.VISIBLE); paint.run(); return true; }
            if (watchUrl.length() > 0) { openWatch(watchUrl); dismissCard(); return true; }
            return true;
          }
          return false;
        }
      });
      paint.run();
      WindowManager.LayoutParams p = overlayParams(true);
      p.gravity = Gravity.TOP | Gravity.END; p.x = dp(16); p.y = dp(12);
      p.windowAnimations = android.R.style.Animation_Toast;
      card = rootF; wm.addView(card, p); rootF.requestFocus();
      h.postDelayed(autoClose, ev.optBoolean("big", false) ? 14000 : 10000);
    } });
  }
  void dismissCard() { h.removeCallbacks(autoClose); if (card != null) { try { wm.removeView(card); } catch (Exception e) {} card = null; } }

  void openWatch(String url) {
    try { Intent i;
      if (url.startsWith("intent:")) i = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
      else i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
      i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(i);
    } catch (Exception e) {}
  }

  // ---------- tiny HTTP server ----------
  class Server implements Runnable {
    public void run() {
      try { server = new ServerSocket(8777);
        while (running) { try { Socket s = server.accept(); handle(s); } catch (Exception e) { if (running) {} } }
      } catch (Exception e) {}
    }
    void handle(Socket s) {
      try {
        BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream()));
        String line = r.readLine(); if (line == null) { s.close(); return; }
        String[] parts = line.split(" "); String method = parts.length > 0 ? parts[0] : "GET"; String path = parts.length > 1 ? parts[1] : "/";
        int clen = 0; String h2;
        while ((h2 = r.readLine()) != null && h2.length() > 0) { if (h2.toLowerCase().startsWith("content-length:")) clen = Integer.parseInt(h2.substring(15).trim()); }
        char[] body = new char[clen]; int got = 0; while (got < clen) { int n = r.read(body, got, clen - got); if (n < 0) break; got += n; }
        String b = new String(body, 0, got);
        String resp = "ok";
        if (path.startsWith("/ping")) resp = "ok";
        else if (path.startsWith("/muted")) resp = "{\"muted\":" + muted() + ",\"minutesLeft\":" + (muted() ? (int) Math.ceil((muteUntil - System.currentTimeMillis()) / 60000.0) : 0) + "}";
        else if (path.startsWith("/mute")) { muteUntil = System.currentTimeMillis() + 60 * 60000L; clearBug(); dismissCard(); resp = "muted"; }
        else if (path.startsWith("/unmute")) { muteUntil = 0; resp = "on"; }
        else if (path.startsWith("/popup")) { try { showCard(new JSONObject(b)); } catch (Exception e) {} }
        else if (path.startsWith("/propcard/toggle")) h.post(new Runnable(){ public void run(){ togglePropCard(); } });
        else if (path.startsWith("/propcard/show")) h.post(new Runnable(){ public void run(){ showPropCard(); } });
        else if (path.startsWith("/propcard/hide")) h.post(new Runnable(){ public void run(){ hidePropCard(); } });
        else if (path.startsWith("/menu/toggle")) h.post(new Runnable(){ public void run(){ toggleMenu(); } });
        else if (path.startsWith("/gamecast/toggle")) h.post(new Runnable(){ public void run(){ toggleGamecast(); } });
        else if (path.startsWith("/gamecast/pos/")) { final String gp = path.substring(14); setGcPos(gp.startsWith("b") ? "bl" : "tl"); }
        else if (path.startsWith("/gamecast/show")) { final boolean pas = path.contains("passive"); h.post(new Runnable(){ public void run(){ showGamecast(pas); } }); }
        else if (path.startsWith("/gamecast/hide")) h.post(new Runnable(){ public void run(){ hideGamecast(); } });
        else if (path.startsWith("/ticker/pos/")) { boolean top = path.substring(12).startsWith("top");
          getSharedPreferences("cfg", MODE_PRIVATE).edit().putBoolean("tickerTop", top).apply();
          h.post(new Runnable(){ public void run(){ if (tickerWrap != null) { hideTicker(); showTicker(); } } }); }
        else if (path.startsWith("/ticker/")) { final String m = path.substring(8).replaceAll("[^a-z]", ""); setTicker(m.length() > 0 ? m : "off"); }
        else if (path.startsWith("/jump/clear")) hideJump();
        else if (path.startsWith("/jump")) { try { JSONObject o = new JSONObject(b); showJump(o.optString("title"), o.optString("uri")); } catch (Exception e) {} }
        else if (path.startsWith("/sb/off")) { getSharedPreferences("cfg", MODE_PRIVATE).edit().putString("sbLg", "").apply(); sbHide(); }
        else if (path.startsWith("/sb/")) { // /sb/basketball/nba/NY  -> follow that team in the corner bug for 6 hours
          String[] q = path.substring(4).split("/");
          if (q.length >= 3) { getSharedPreferences("cfg", MODE_PRIVATE).edit().putString("sbLg", q[0] + "/" + q[1]).putString("sbTeam", Uri.decode(q[2]))
              .putLong("sbUntil", System.currentTimeMillis() + 6 * 3600000L).putLong("sbFinal", 0).apply();
            h.removeCallbacks(sbPoll); h.post(sbPoll); } }
        else if (path.startsWith("/bug/clear")) clearBug();
        else if (path.startsWith("/bug")) { try { JSONObject o = new JSONObject(b); showBug(o.optString("text"), o.optString("logo")); } catch (Exception e) {} }
        OutputStream o = s.getOutputStream();
        byte[] rb = resp.getBytes("UTF-8");
        o.write(("HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Type: application/json\r\nContent-Length: " + rb.length + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        o.write(rb); o.flush(); s.close();
      } catch (Exception e) { try { s.close(); } catch (Exception e2) {} }
    }
  }

  @Override public void onDestroy() { running = false; h.removeCallbacks(homeWatch); try { if (server != null) server.close(); } catch (Exception e) {} dismissCard(); clearBug(); hidePropCard(); hideGamecast(); hideTicker(); hideJump2(); hideMenu(); h.removeCallbacks(sbPoll); sbHide(); if (cur == this) cur = null; super.onDestroy(); }
}
