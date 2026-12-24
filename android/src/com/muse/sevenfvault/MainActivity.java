package com.muse.sevenfvault;

import android.Manifest;
import android.animation.*;
import android.view.animation.LinearInterpolator;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.*;
import android.hardware.camera2.*;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.*;
import android.text.*;
import android.text.method.PasswordTransformationMethod;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;

/** SevenfVault Android. White fresh UI, bottom navigation, no floating window.
 *  Vault file format identical to Windows version; Nextcloud WebDAV two-way sync. */
public class MainActivity extends Activity {
    // palette
    static final int BG = 0xFFF7FAF9, CARD = 0xFFFFFFFF, INK = 0xFF1F2A2E, SUB = 0xFF6B7B80;
    static final int ACCENT = 0xFF0E9F8A, ACCENT_DARK = 0xFF0B7E6D, LINE = 0xFFE3ECEA, DANGER = 0xFFD64545;
    static final int REQ_EXPORT = 41, REQ_IMPORT = 42, REQ_DECODE_PICK = 43, REQ_DECODE_EXPORT = 44;
    static final int REQ_TOTP_GALLERY = 45, REQ_CAMERA_PERM = 46;

    private FrameLayout root;
    // Unlocked session lives at process level, not in the Activity
    // instance: MIUI/HyperOS may destroy a backgrounded Activity while
    // the process survives, and recreating it must not force fingerprint
    // when the phone was never locked. Process death (杀后台) drops the
    // statics, so cold start still authenticates once.
    private static Core.VaultData data;
    private static char[] master;
    private static boolean screenLockedSinceUnlock = false;
    private static boolean awaitingUserPresent = false;
    private static BroadcastReceiver screenLockReceiver;
    private static java.lang.ref.WeakReference<MainActivity> liveActivity;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Core.SyncState syncState = new Core.SyncState();
    private boolean syncing = false;
    private boolean syncAgainRequested = false;
    private long lastActivity = System.currentTimeMillis();
    private String currentTab = "vault";
    private String searchQuery = "", categoryFilter = "全部";
    private boolean favoritesOnly = false;
    private TextView syncStatusView;
    // 立即同步 symbol button (vault page only): a static rounded
    // background container with the refresh icon inside; only the
    // icon rotates while syncing, the background never moves
    // (3.9.9), then the icon returns upright.
    private FrameLayout syncButton;
    private ImageView syncIcon;
    private ObjectAnimator syncSpinAnimator;
    private boolean unlockedViaMasterPassword = false;
    private boolean quickPromptShownForThisLock = false;
    private Runnable autoSyncTask;
    // Background upload bridge: UploadService (same process) asks the live
    // activity to run a sync and is told when it finishes. Only works while
    // the vault session is unlocked in memory; a locked/killed app keeps the
    // pending queue on disk and uploads after next unlock (status shown).
    static Runnable backgroundUploadRunner;
    static Runnable backgroundUploadDone;
    // Session policy: fingerprint only after device screen lock (or manual
    // lock / cold start). Background/inactivity never re-authenticates.
    private boolean activityResumed = false;
    // layered back navigation state
    private NavPolicy.Screen screen = NavPolicy.Screen.UNLOCK;
    private Core.Entry detailEntry;
    // TOTP live-code refresh: updaters registered only while a code is
    // actually visible (detail card, or the one expanded TOTP-tab row).
    // Collapsing / leaving the screen / locking unregisters them all.
    private final List<Runnable> totpUpdaters = new ArrayList<>();
    private Runnable totpTickerTask;
    private String expandedTotpId; // TOTP tab: at most one row expanded
    private boolean totpAddExpanded = false;
    // Scanned QR fields waiting to pre-fill the add-TOTP form.
    private String pendingTotpName, pendingTotpSecret;
    // Camera QR scan session (null when not scanning).
    private CameraDevice scanCamera;
    private CameraCaptureSession scanSession;
    private ImageReader scanReader;
    private boolean scanBusy = false, scanDone = false;
    private long lastScanAt = 0;
    private NavPolicy.Screen editReturn = NavPolicy.Screen.MAIN_VAULT;
    private long lastBackAtVault = 0;
    // decode-cloud-file state (never overwrites current vault unless user imports)
    private byte[] decodeBytes;
    private String decodeFileLabel = "";
    private Core.VaultData decodeData;
    private String decodePlainJson;
    private char[] decodeMaster;

    private File vaultFile() { return new File(getFilesDir(), "vault.mvlt"); }
    private SharedPreferences prefs() { return getSharedPreferences("sevenfvault", MODE_PRIVATE); }
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        // Screenshots allowed per Malan's request (no FLAG_SECURE).
        getWindow().setStatusBarColor(Color.WHITE);
        getWindow().setNavigationBarColor(Color.WHITE);
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(0, insets.getSystemWindowInsetTop(), 0, insets.getSystemWindowInsetBottom());
            return insets;
        });
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        loadSyncState();
        backgroundUploadRunner = () -> {
            if (data != null && anyPendingQueues()) syncNow(true, true);
            else if (backgroundUploadDone != null) backgroundUploadDone.run();
        };
        liveActivity = new java.lang.ref.WeakReference<>(this);
        registerScreenLockReceiver();
        if (UnlockPolicy.shouldRestoreSessionOnCreate(data != null, screenLockedSinceUnlock)) {
            // Activity was recreated (system reclaim while backgrounded)
            // but the process session is still unlocked and the phone was
            // never locked: go straight back into the vault, no fingerprint.
            publishTileState();
            showMain();
        } else {
            // Cold start / locked: clear any stale lit tile state left by
            // a killed process before showing the unlock screen.
            if (screenLockedSinceUnlock) wipeSession();
            publishTileState();
            showUnlock();
        }
    }

    /** Device screen lock locks the vault; fingerprint/master password is
     *  required on next entry after the phone is unlocked. Without a screen
     *  lock, leaving and re-entering never re-authenticates. Registered
     *  once per process on the application context so it keeps working
     *  even if the Activity is destroyed while backgrounded. */
    private void registerScreenLockReceiver() {
        if (screenLockReceiver != null) return;
        screenLockReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                MainActivity act = liveActivity == null ? null : liveActivity.get();
                if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                    if (UnlockPolicy.shouldLockOnScreenOff(data != null)) {
                        screenLockedSinceUnlock = true;
                        awaitingUserPresent = true;
                        if (act != null) act.lock();
                        else wipeSessionStatic(ctx);
                    }
                } else if (Intent.ACTION_USER_PRESENT.equals(intent.getAction())) {
                    awaitingUserPresent = false;
                    // Phone unlocked: if we are in front on the unlock
                    // screen, prompt fingerprint now.
                    if (act != null && act.activityResumed && data == null
                            && act.screen == NavPolicy.Screen.UNLOCK) {
                        act.quickPromptShownForThisLock = false;
                        act.showUnlock();
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        getApplicationContext().registerReceiver(screenLockReceiver, filter);
    }

    private static void wipeSessionStatic(Context ctx) {
        if (master != null) Arrays.fill(master, '\0');
        master = null;
        data = null;
        TilePolicy.setSessionUnlocked(false);
        ctx.getSharedPreferences("sevenfvault", MODE_PRIVATE).edit()
            .putBoolean("tileUnlocked", false).putBoolean("tileSyncing", false).commit();
        VaultTileService.requestRefresh(ctx);
    }
    private void wipeSession() {
        if (master != null) Arrays.fill(master, '\0');
        master = null;
        data = null;
    }

    @Override protected void onDestroy() {
        stopSyncSpin();
        stopTotpTicker();
        // Only an explicit exit (finishing) wipes the session and dims the
        // tile. System reclaim of a backgrounded Activity keeps the
        // in-process session, so switching back needs no fingerprint.
        // If the process is killed outright onDestroy may not run; the
        // statics reset in the fresh process covers that (tile dims,
        // cold start authenticates once).
        if (UnlockPolicy.shouldWipeSessionOnDestroy(isFinishing())) {
            wipeSession();
            syncing = false;
            publishTileState();
        }
        if (liveActivity != null && liveActivity.get() == this) liveActivity = null;
        super.onDestroy();
    }

    @Override public void onBackPressed() { handleBack(); }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // Quick Settings tile tap: unlocked -> vault home, locked -> unlock.
        if (intent != null && TilePolicy.ACTION_OPEN.equals(intent.getStringExtra("tile_action"))) {
            if (data != null) { currentTab = "vault"; showMain(); }
            else showUnlock();
        }
    }

    /** Layered back: sub-screens pop one level, tabs return to vault home,
     *  only vault home exits (double-press). Fixes back exiting the app. */
    private void handleBack() {
        switch (NavPolicy.backAction(screen)) {
            case EXIT:
                exitApp();
                break;
            case EXIT_CONFIRM:
                long now = System.currentTimeMillis();
                if (now - lastBackAtVault < 2000) exitApp();
                else { lastBackAtVault = now; toast("再按一次返回退出"); }
                break;
            case TO_UNLOCK:
                showUnlock();
                break;
            case TO_VAULT_TAB:
                expandedTotpId = null;
                currentTab = "vault"; showMain();
                break;
            case TO_MAIN:
                showMain();
                break;
            case TO_DETAIL:
                if (detailEntry != null) showDetail(detailEntry); else showMain();
                break;
            case TO_SETTINGS_TAB:
                currentTab = "settings"; showMain();
                break;
            case TO_EDIT_RETURN:
                if (editReturn == NavPolicy.Screen.DETAIL && detailEntry != null) showDetail(detailEntry);
                else if (editReturn == NavPolicy.Screen.MAIN_TOTP) { currentTab = "totp"; showMain(); }
                else if (editReturn == NavPolicy.Screen.MAIN_GENERATOR) { currentTab = "generator"; showMain(); }
                else if (editReturn == NavPolicy.Screen.MAIN_SETTINGS) { currentTab = "settings"; showMain(); }
                else { currentTab = "vault"; showMain(); }
                break;
        }
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        lastActivity = System.currentTimeMillis();
        return super.dispatchTouchEvent(ev);
    }
    @Override protected void onPause() {
        super.onPause();
        activityResumed = false;
        stopCameraScan();
        stopTotpTicker(); // codes do not refresh while backgrounded
        startBackgroundUploadIfPending();
        // No background auto-lock: without a device screen lock, returning
        // to the app does not require fingerprint again.
    }
    @Override protected void onResume() {
        super.onResume();
        activityResumed = true;
        liveActivity = new java.lang.ref.WeakReference<>(this);
        lastActivity = System.currentTimeMillis();
        // Never lock on a KeyguardManager reading alone: on MIUI
        // isKeyguardLocked() can report true during the resume transition
        // even though the phone was never locked, which forced fingerprint
        // on every switch-away-and-back. ACTION_SCREEN_OFF (recorded in
        // screenLockedSinceUnlock) is the authoritative lock signal.
        android.app.KeyguardManager km =
            (android.app.KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        boolean keyguardReading = km != null && km.isKeyguardLocked();
        if (data != null && UnlockPolicy.shouldLockOnResume(keyguardReading, screenLockedSinceUnlock)) {
            awaitingUserPresent = true;
            lock();
        } else if (data != null && screen == NavPolicy.Screen.DETAIL && detailEntry != null) {
            showDetail(detailEntry); // restart TOTP refresh stopped in onPause
        } else if (data != null && screen == NavPolicy.Screen.MAIN_TOTP) {
            showMain(); // expanded row (if any) resumes refreshing
        }
    }

    // ---------- TOTP live refresh ----------
    private void registerTotpUpdater(Runnable updater) {
        if (updater == null || totpUpdaters.contains(updater)) return;
        totpUpdaters.add(updater);
        updater.run();
        if (totpTickerTask == null) {
            totpTickerTask = new Runnable() {
                @Override public void run() {
                    if (data == null || !activityResumed || totpUpdaters.isEmpty()
                            || (screen != NavPolicy.Screen.DETAIL
                                && screen != NavPolicy.Screen.MAIN_TOTP)) {
                        stopTotpTicker();
                        return;
                    }
                    for (Runnable u : new ArrayList<>(totpUpdaters)) u.run();
                    handler.postDelayed(this, 250);
                }
            };
            handler.postDelayed(totpTickerTask, 250);
        }
    }
    private void unregisterTotpUpdater(Runnable updater) {
        if (updater != null) totpUpdaters.remove(updater);
        if (totpUpdaters.isEmpty() && totpTickerTask != null) {
            handler.removeCallbacks(totpTickerTask);
            totpTickerTask = null;
        }
    }
    private void stopTotpTicker() {
        totpUpdaters.clear();
        if (totpTickerTask != null) {
            handler.removeCallbacks(totpTickerTask);
            totpTickerTask = null;
        }
    }

    /** Thin countdown bar: accent fill draining with the period,
     *  turning red in the last 5 seconds. */
    private final class TotpProgressView extends View {
        private float fraction = 1f;
        private boolean urgent = false;
        TotpProgressView() { super(MainActivity.this); }
        void setProgress(float f, boolean urgent) {
            this.fraction = Math.max(0f, Math.min(1f, f));
            this.urgent = urgent;
            invalidate();
        }
        @Override protected void onMeasure(int wSpec, int hSpec) {
            setMeasuredDimension(MeasureSpec.getSize(wSpec), dp(6));
        }
        @Override protected void onDraw(Canvas canvas) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            float h = getHeight(), r = h / 2f;
            p.setColor(LINE);
            canvas.drawRoundRect(0, 0, getWidth(), h, r, r, p);
            if (fraction > 0) {
                p.setColor(urgent ? DANGER : ACCENT);
                canvas.drawRoundRect(0, 0, Math.max(h, getWidth() * fraction), h, r, r, p);
            }
        }
    }

    // ---------- small UI helpers ----------
    private TextView text(String s, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(size); t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }
    private GradientDrawable round(int color, int radiusDp, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color); d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) d.setStroke(dp(1), strokeColor);
        return d;
    }
    private Button button(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label); b.setTextSize(15);
        b.setAllCaps(false);
        b.setTextColor(primary ? Color.WHITE : ACCENT_DARK);
        b.setBackground(round(primary ? ACCENT : 0xFFEAF5F2, 12, 0));
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        b.setLayoutParams(lp);
        return b;
    }
    /** Symbol-only button for entry detail/edit; description keeps it understandable. */
    private Button symbolButton(String symbol, String description, boolean primary) {
        Button b = button(symbol, primary);
        b.setTextSize(19);
        b.setContentDescription(description);
        b.setMinWidth(dp(52));
        return b;
    }
    /** Line-art (简笔画) icon button, same stroke style for copy/eye/edit/star/delete. */
    private ImageButton iconButton(String drawable, String description, boolean primary, boolean danger) {
        return iconButton(drawable, description, primary, danger, 48);
    }
    private ImageButton iconButton(String drawable, String description, boolean primary,
                                   boolean danger, int sizeDp) {
        ImageButton b = new ImageButton(this);
        int id = getResources().getIdentifier(drawable, "drawable", getPackageName());
        if (id != 0) b.setImageResource(id);
        b.setContentDescription(description);
        b.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = Math.max(6, sizeDp / 4);
        b.setPadding(dp(pad), dp(pad), dp(pad), dp(pad));
        b.setBackground(round(primary ? ACCENT : danger ? 0xFFFDECEC : 0xFFEAF5F2, 10, 0));
        if (primary) b.setColorFilter(Color.WHITE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp));
        b.setLayoutParams(lp);
        return b;
    }
    /** Attach a line-art (简笔画) vector icon left of a text label,
     *  tinted to match the text; replaces all emoji in the UI. */
    private void applyLineIcon(TextView tv, String drawable, int tint) {
        int id = getResources().getIdentifier(drawable, "drawable", getPackageName());
        if (id == 0) return;
        Drawable d = getDrawable(id).mutate();
        d.setTint(tint);
        int size = dp(20);
        d.setBounds(0, 0, size, size);
        tv.setCompoundDrawables(d, null, null, null);
        tv.setCompoundDrawablePadding(dp(6));
        // CheckBox extends Button, but centering its icon+text group
        // (symmetric mega-padding + CENTER gravity) squeezed the
        // 收藏 label into a vertical sliver next to the box. Only
        // plain Buttons are centered; checkboxes stay left-aligned.
        if (tv instanceof Button && !(tv instanceof CompoundButton))
            centerIconTextGroup((Button) tv);
    }
    /** Center icon+text as one group. A left compound drawable alone
     *  pins the icon to the left padding while the text centers in the
     *  remaining space, so stacked icon buttons and plain buttons have
     *  visibly misaligned text. Symmetric side padding equal to
     *  (width - icon - gap - text) / 2 puts the whole group centered;
     *  every icon button then shares the same text offset. */
    private void centerIconTextGroup(Button b) {
        b.setGravity(Gravity.CENTER);
        b.addOnLayoutChangeListener((v, l, t, r, bo, ol, ot, or, ob) -> {
            int w = r - l;
            if (w <= 0) return;
            float textW = b.getPaint().measureText(b.getText().toString());
            int group = (int) Math.ceil(textW) + dp(20) + dp(6);
            int side = Math.max(dp(8), (w - group) / 2);
            if (b.getPaddingLeft() != side || b.getPaddingRight() != side) {
                b.setPadding(side, b.getPaddingTop(), side, b.getPaddingBottom());
            }
        });
    }
    private Button iconTextButton(String label, boolean primary, String drawable) {
        Button b = button(label, primary);
        applyLineIcon(b, drawable, primary ? Color.WHITE : ACCENT_DARK);
        return b;
    }
    /** Current versionName from the package, so the settings footer
     *  always matches the installed build (never hardcoded). */
    private String appVersionName() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v == null || v.isEmpty() ? "未知版本" : v;
        } catch (Exception e) {
            return "未知版本";
        }
    }
    private Button dangerButton(String label) {
        Button b = button(label, false);
        b.setTextColor(DANGER); b.setBackground(round(0xFFFDECEC, 12, 0));
        return b;
    }
    private EditText input(String hint, boolean password) {
        EditText e = new EditText(this);
        e.setHint(hint); e.setTextSize(16); e.setTextColor(INK);
        e.setHintTextColor(0xFF9DB3B0);
        e.setBackground(round(CARD, 12, LINE));
        // Clear the theme's minimum width/minEms: with them set, an
        // EditText in a weighted row (password + eye) or a padded card
        // measures wider than its share and the right edge is cut off
        // on device. Zero minimums let weight/MATCH_PARENT decide.
        e.setMinWidth(0);
        e.setMinEms(0);
        e.setMinHeight(0);
        e.setPadding(dp(14), dp(12), dp(14), dp(12));
        e.setSingleLine(!hint.contains("备注"));
        if (password) e.setTransformationMethod(PasswordTransformationMethod.getInstance());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        e.setLayoutParams(lp);
        return e;
    }
    private LinearLayout column(int paddingDp) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(paddingDp), dp(paddingDp), dp(paddingDp), dp(paddingDp));
        return l;
    }
    /** Page header row (title + symbol buttons) with a uniform
     *  16dp gap below it, so the first card/search box never touches
     *  the header buttons. */
    private LinearLayout pageHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(16);
        header.setLayoutParams(lp);
        return header;
    }
    private ScrollView scroll(View content) {
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        // Constrain content to viewport width: without this the column can
        // measure wider than the screen and inputs get cut off on the right.
        content.setLayoutParams(new ScrollView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        s.addView(content);
        return s;
    }
    private void setScreen(View v) { root.removeAllViews(); root.addView(v); }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
    // ---------- styled dialogs (same white fresh style as the app) ----------
    private interface DialogAction { void run(); }
    private static final class DialogButton {
        final String label; final boolean primary, danger; final DialogAction action;
        DialogButton(String label, boolean primary, boolean danger, DialogAction action) {
            this.label = label; this.primary = primary; this.danger = danger; this.action = action;
        }
    }
    private static DialogButton dlgBtn(String label, boolean primary, DialogAction a) {
        return new DialogButton(label, primary, false, a);
    }
    private static DialogButton dlgDanger(String label, DialogAction a) {
        return new DialogButton(label, true, true, a);
    }

    /** One dialog style for the whole app: rounded white card, ink title,
     *  muted message, pill buttons in the app accent. No stock dialogs. */
    private void styledDialog(String title, String msg, View content,
                              String[] items, java.util.function.IntConsumer onItem,
                              DialogButton... buttons) {
        Dialog dialog = new Dialog(this);
        LinearLayout card = column(22);
        card.setBackground(round(CARD, 20, LINE));
        if (title != null && !title.isEmpty()) {
            TextView t = text(title, 19, INK, true);
            t.setPadding(0, 0, 0, dp(10));
            card.addView(t);
        }
        if (msg != null && !msg.isEmpty()) {
            TextView m = text(msg, 15, SUB, false);
            m.setLineSpacing(0, 1.25f);
            m.setPadding(0, 0, 0, dp(6));
            card.addView(m);
        }
        if (content != null) card.addView(content);
        if (items != null) {
            ScrollView itemScroll = new ScrollView(this);
            LinearLayout itemCol = new LinearLayout(this);
            itemCol.setOrientation(LinearLayout.VERTICAL);
            itemCol.setPadding(0, dp(6), 0, 0);
            for (int i = 0; i < items.length; i++) {
                final int which = i;
                TextView row = text(items[i], 16, INK, false);
                row.setBackground(round(BG, 12, 0));
                row.setPadding(dp(14), dp(12), dp(14), dp(12));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = dp(8); row.setLayoutParams(rlp);
                row.setOnClickListener(v -> { dialog.dismiss(); if (onItem != null) onItem.accept(which); });
                itemCol.addView(row);
            }
            itemScroll.addView(itemCol);
            int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.45f);
            itemScroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            itemScroll.post(() -> {
                if (itemScroll.getHeight() > maxH) {
                    itemScroll.getLayoutParams().height = maxH;
                    itemScroll.requestLayout();
                }
            });
            card.addView(itemScroll);
        }
        if (buttons != null && buttons.length > 0) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBaselineAligned(false);
            row.setPadding(0, dp(14), 0, 0);
            for (DialogButton b : buttons) {
                Button btn = b.danger ? dangerButton(b.label) : button(b.label, b.primary);
                if (b.danger) { btn.setTextColor(Color.WHITE); btn.setBackground(round(DANGER, 12, 0)); }
                btn.setPadding(dp(20), dp(10), dp(20), dp(10));
                // Equal-width dialog buttons, uniformly aligned.
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, dp(48), 1f);
                if (row.getChildCount() > 0) blp.leftMargin = dp(8);
                btn.setLayoutParams(blp);
                btn.setOnClickListener(v -> { dialog.dismiss(); if (b.action != null) b.action.run(); });
                row.addView(btn);
            }
            card.addView(row);
        }
        dialog.setContentView(card);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int w = (int) (getResources().getDisplayMetrics().widthPixels * 0.88f);
            dialog.getWindow().setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
    }

    private void confirm(String title, String msg, Runnable onYes) {
        boolean danger = title.contains("删除") || title.contains("清除") || title.contains("风险");
        styledDialog(title, msg, null, null, null,
            dlgBtn("取消", false, null),
            danger ? dlgDanger("确定", onYes::run) : dlgBtn("确定", true, onYes::run));
    }
    private void info(String title, String msg) {
        styledDialog(title, msg, null, null, null, dlgBtn("好", true, null));
    }

    // ---------- unlock / create ----------
    private void showUnlock() {
        stopTotpTicker();
        expandedTotpId = null;
        screen = NavPolicy.Screen.UNLOCK;
        boolean exists = vaultFile().exists();
        LinearLayout col = column(24);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageView icon = new ImageView(this);
        icon.setImageResource(getResources().getIdentifier("ic_launcher", "mipmap", getPackageName()));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(96), dp(96));
        ilp.topMargin = dp(48); ilp.bottomMargin = dp(16);
        icon.setLayoutParams(ilp);
        col.addView(icon);
        TextView title = text("SevenfVault", 28, INK, true);
        title.setGravity(Gravity.CENTER); col.addView(title);
        TextView sub = text(exists ? "输入主密码解锁保险库" : "创建你的加密保险库", 15, SUB, false);
        sub.setGravity(Gravity.CENTER); sub.setPadding(0, dp(6), 0, dp(24)); col.addView(sub);

        EditText pw = input("主密码", true);
        col.addView(pw);
        EditText pw2 = null;
        if (!exists) {
            pw2 = input("再次输入主密码", true);
            col.addView(pw2);
            TextView warn = text("主密码忘记无法恢复，请务必记住。保险库只以加密形式存储和同步。", 13, SUB, false);
            warn.setPadding(0, 0, 0, dp(14)); col.addView(warn);
        }
        TextView status = text("", 14, DANGER, false);
        status.setPadding(0, 0, 0, dp(10)); col.addView(status);
        Button go = iconTextButton(exists ? "解锁" : "创建保险库", true, "ic_unlock");
        go.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        final EditText pw2f = pw2;
        go.setOnClickListener(v -> {
            String p = pw.getText().toString();
            if (p.length() < 8) { status.setText("主密码至少 8 位"); return; }
            if (!exists && !p.equals(pw2f.getText().toString())) { status.setText("两次输入不一致"); return; }
            status.setTextColor(SUB); status.setText(exists ? "解锁中…" : "创建中…");
            go.setEnabled(false);
            io.execute(() -> {
                try {
                    Core.VaultData d;
                    if (exists) {
                        d = Core.decryptVault(readFile(vaultFile()), p.toCharArray());
                    } else {
                        d = new Core.VaultData();
                        writeFile(vaultFile(), Core.encryptVault(d, p.toCharArray()));
                    }
                    handler.post(() -> { data = d; master = p.toCharArray(); unlockedViaMasterPassword = true; onUnlocked(); });
                } catch (Core.WrongPasswordException e) {
                    handler.post(() -> { status.setTextColor(DANGER); status.setText("主密码不正确"); go.setEnabled(true); });
                } catch (Exception e) {
                    handler.post(() -> { status.setTextColor(DANGER); status.setText(String.valueOf(e.getMessage())); go.setEnabled(true); });
                }
            });
        });
        col.addView(go);

        boolean canQuick = UnlockPolicy.canAttemptQuickUnlock(
                QuickUnlock.hasSaved(this), QuickUnlock.authAvailable(this), exists);
        if (canQuick) {
            sub.setText("指纹或锁屏解锁，或输入主密码");
            Button quick = iconTextButton("指纹 / 锁屏解锁", true, "ic_fingerprint");
            LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
            qlp.topMargin = dp(12); quick.setLayoutParams(qlp);
            quick.setOnClickListener(v -> attemptQuickUnlock(status));
            col.addView(quick);
            if (!quickPromptShownForThisLock && !awaitingUserPresent) {
                quickPromptShownForThisLock = true;
                handler.postDelayed(() -> {
                    if (data == null && !awaitingUserPresent) attemptQuickUnlock(status);
                }, 350);
            }
        }
        if (!exists) {
            Button fromNc = iconTextButton("已有保险库？从 Nextcloud 下载", false, "ic_cloud");
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
            lp.topMargin = dp(12); fromNc.setLayoutParams(lp);
            fromNc.setOnClickListener(v -> showDownloadFromNextcloud());
            col.addView(fromNc);
        }
        setScreen(scroll(col));
    }

    private void showDownloadFromNextcloud() {
        screen = NavPolicy.Screen.DOWNLOAD;
        LinearLayout col = column(24);
        col.addView(text("从 Nextcloud 下载保险库", 22, INK, true));
        TextView hint = text("填桌面版同步用的同一组配置，下载旧版单文件保险库后用原主密码解锁，首次同步会自动迁移为条目级同步。"
            + "如果远程已经是条目级同步（没有旧单文件），请返回先用相同主密码创建保险库，再到「同步设置」填同一组配置同步，条目会自动下载。", 14, SUB, false);
        hint.setPadding(0, dp(6), 0, dp(16)); col.addView(hint);
        EditText server = input("服务器地址，如 https://cloud.example.com", false);
        EditText user = input("Nextcloud 用户名", false);
        EditText appPw = input("应用密码", true);
        EditText path = input("远程路径", false);
        path.setText("SevenfVault/vault.mvlt");
        col.addView(server); col.addView(user); col.addView(appPw); col.addView(path);
        TextView status = text("", 14, DANGER, false); col.addView(status);
        Button dl = button("下载", true);
        dl.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        dl.setOnClickListener(v -> {
            Core.NextcloudConfig cfg = new Core.NextcloudConfig();
            cfg.enabled = true; cfg.serverUrl = server.getText().toString().trim();
            cfg.username = user.getText().toString().trim();
            cfg.appPassword = appPw.getText().toString();
            cfg.remotePath = Core.NextcloudConfig.normalizeRemotePath(
                path.getText().toString());
            if (cfg.serverUrl.isEmpty() || cfg.username.isEmpty() || cfg.appPassword.isEmpty()) {
                status.setText("服务器、用户名、应用密码都要填"); return;
            }
            status.setTextColor(SUB); status.setText("下载中…"); dl.setEnabled(false);
            io.execute(() -> {
                try {
                    String[] etag = {""};
                    byte[] remote = new Core.WebDavTransport().download(cfg, etag);
                    if (remote == null) throw new IOException("远程没有旧单文件保险库（可能已迁移为条目级同步）。"
                        + "请返回先用相同主密码创建保险库，再到「同步设置」填同一组配置同步，条目会自动下载。");
                    // validate it is a vault envelope before saving
                    String head = new String(remote, StandardCharsets.UTF_8);
                    if (!head.contains("MALANVAULT1")) throw new IOException("远程文件不是 SevenfVault 保险库");
                    writeFile(vaultFile(), remote);
                    syncState.lastSyncedHash = Core.sha256Hex(remote);
                    syncState.lastEtag = etag[0];
                    syncState.lastStatus = "已从 Nextcloud 下载";
                    syncState.lastSyncAtMillis = System.currentTimeMillis();
                    saveSyncState();
                    handler.post(() -> { toast("下载完成，用主密码解锁"); showUnlock(); });
                } catch (Exception e) {
                    handler.post(() -> { status.setTextColor(DANGER); status.setText(String.valueOf(e.getMessage())); dl.setEnabled(true); });
                }
            });
        });
        col.addView(dl);
        Button back = button("返回", false);
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        backLp.topMargin = dp(12); back.setLayoutParams(backLp);
        back.setOnClickListener(v -> showUnlock());
        col.addView(back);
        setScreen(scroll(col));
    }

    /** Record lock/sync state for the Quick Settings tile and refresh it.
     *  Only the boolean state is persisted, never any password. commit()
     *  (not apply()) so an exit right after still lands on disk, and the
     *  in-process session flag mirrors it: if the process is killed, the
     *  flag resets and the tile dims on next bind despite stale prefs. */
    private void publishTileState() {
        TilePolicy.setSessionUnlocked(data != null);
        prefs().edit()
            .putBoolean("tileUnlocked", data != null)
            .putBoolean("tileSyncing", syncing && data != null)
            .commit();
        VaultTileService.requestRefresh(this);
    }

    /** Exit path: wipe the session and publish tile-dim before finishing,
     *  so the tile does not stay lit after leaving the app. */
    private void exitApp() {
        stopSyncSpin();
        stopTotpTicker();
        expandedTotpId = null;
        if (master != null) Arrays.fill(master, '\0');
        master = null;
        data = null;
        syncing = false;
        publishTileState();
        finish();
    }

    private void onUnlocked() {
        awaitingUserPresent = false;
        screenLockedSinceUnlock = false;
        // Split entry-carried TOTP into independent records and save.
        // Removed TOTP-only entries that were synced queue a pending
        // deletion so their cloud entry file moves to trash + tombstone.
        boolean totpMigrated = false;
        if (data != null) {
            Core.TotpMigrationResult mig = Core.migrateTotpRecords(data);
            if (mig.changed()) {
                totpMigrated = true;
                for (Core.Entry removed : mig.removedEntries)
                    if (syncState.entryHashes.containsKey(removed.id)
                            || syncState.entryFiles.containsKey(removed.id))
                        syncState.pendingDeletions.put(removed.id, Core.nowIso());
                saveSyncState();
                saveVaultAsync(null);
            }
        }
        publishTileState();
        lastActivity = System.currentTimeMillis();
        currentTab = "vault";
        showMain();
        if (unlockedViaMasterPassword && UnlockPolicy.shouldOfferEnable(
                QuickUnlock.hasSaved(this), QuickUnlock.authAvailable(this),
                QuickUnlock.userDeclined(this))) {
            handler.postDelayed(this::offerEnableQuickUnlock, 600);
        }
        // Pending uploads/deletions retry on unlock even if auto-sync off.
        if (data.nextcloud.enabled
                && (data.nextcloud.autoSync || anyPendingQueues() || totpMigrated))
            syncNow(true);
        scheduleAutoSync();
    }


    // ---------- hybrid unlock: fingerprint / device credential ----------
    private void attemptQuickUnlock(TextView status) {
        CipherHolder holder = new CipherHolder();
        try {
            holder.cipher = QuickUnlock.decryptCipher(this);
        } catch (Exception e) {
            if (QuickUnlock.isKeyInvalidated(e)) {
                QuickUnlock.clear(this);
                status.setTextColor(DANGER);
                status.setText("指纹已变更，快速解锁已失效，请输入主密码后重新开启");
                showUnlock();
            } else {
                status.setTextColor(DANGER);
                status.setText("快速解锁不可用，请输入主密码");
            }
            return;
        }
        QuickUnlock.prompt(this, runnable -> handler.post(runnable), holder.cipher,
                "解锁 SevenfVault", "验证指纹或锁屏密码", new QuickUnlock.Callback() {
            public void onAuthenticated(javax.crypto.Cipher cipher) {
                io.execute(() -> {
                    try {
                        char[] pw = QuickUnlock.load(MainActivity.this, cipher);
                        Core.VaultData d = Core.decryptVault(readFile(vaultFile()), pw);
                        handler.post(() -> {
                            data = d; master = pw; unlockedViaMasterPassword = false;
                            onUnlocked();
                        });
                    } catch (Core.WrongPasswordException e) {
                        QuickUnlock.clear(MainActivity.this);
                        handler.post(() -> {
                            toast("已保存凭据与当前保险库不匹配，已清除，请输入主密码");
                            showUnlock();
                        });
                    } catch (Exception e) {
                        handler.post(() -> {
                            status.setTextColor(DANGER);
                            status.setText("快速解锁失败，请输入主密码");
                        });
                    }
                });
            }
            public void onError(int errorCode, CharSequence msg) {
                if (UnlockPolicy.onPromptError(errorCode)
                        == UnlockPolicy.Fallback.PASSWORD_FORM_CLEAR_SAVED) {
                    QuickUnlock.clear(MainActivity.this);
                    toast("快速解锁不可用，已清除保存凭据，请输入主密码");
                    showUnlock();
                } else {
                    status.setTextColor(SUB);
                    status.setText("已取消快速解锁，可输入主密码");
                }
            }
            public void onFailed() {
                status.setTextColor(DANGER);
                status.setText("验证未通过，再试一次或输入主密码");
            }
        });
    }

    private static final class CipherHolder { javax.crypto.Cipher cipher; }

    private void offerEnableQuickUnlock() {
        if (data == null || master == null) return;
        styledDialog("开启指纹 / 锁屏解锁？",
            "之后不用每次输主密码，验证指纹或锁屏密码即可解锁。"
                + "主密码仍是保险库钥匙，只以加密形式保存在手机安全芯片保护下；"
                + "换手机或指纹变更后需重新输入主密码。",
            null, null, null,
            dlgBtn("暂不", false, () -> QuickUnlock.setDeclined(this, true)),
            dlgBtn("开启", true, () -> enableQuickUnlock(null)));
    }

    private void enableQuickUnlock(Runnable after) {
        if (master == null) { toast("先用主密码解锁"); return; }
        if (!QuickUnlock.authAvailable(this)) {
            info("无法开启", "手机未设置指纹或锁屏密码，先在系统设置里设置后再开启。");
            return;
        }
        javax.crypto.Cipher cipher;
        try {
            QuickUnlock.clear(this);
            cipher = QuickUnlock.encryptCipher();
        } catch (Exception e) {
            info("开启失败", String.valueOf(e.getMessage()));
            return;
        }
        char[] pwCopy = master.clone();
        QuickUnlock.prompt(this, runnable -> handler.post(runnable), cipher,
                "开启快速解锁", "验证指纹或锁屏密码以保存凭据", new QuickUnlock.Callback() {
            public void onAuthenticated(javax.crypto.Cipher c) {
                try {
                    QuickUnlock.save(MainActivity.this, c, pwCopy);
                    toast("已开启指纹 / 锁屏解锁");
                } catch (Exception e) {
                    info("开启失败", String.valueOf(e.getMessage()));
                }
                if (after != null) after.run();
            }
            public void onError(int errorCode, CharSequence msg) {
                toast("未开启快速解锁");
                if (after != null) after.run();
            }
            public void onFailed() {}
        });
    }

    private void lock() {
        stopTotpTicker();
        expandedTotpId = null;
        decodeBytes = null; decodeData = null; decodePlainJson = null; decodeFileLabel = "";
        if (decodeMaster != null) Arrays.fill(decodeMaster, '\0');
        decodeMaster = null;
        quickPromptShownForThisLock = false;
        unlockedViaMasterPassword = false;
        if (autoSyncTask != null) handler.removeCallbacks(autoSyncTask);
        data = null;
        if (master != null) Arrays.fill(master, '\0');
        master = null;
        publishTileState();
        showUnlock();
    }

    // No inactivity auto-lock watcher: only device screen lock or manual
    // 立即锁定 locks the vault (see registerScreenLockReceiver).
    private void scheduleAutoSync() {
        if (autoSyncTask != null) handler.removeCallbacks(autoSyncTask);
        if (data == null || !data.nextcloud.enabled) return;
        boolean pendingRetry = anyPendingQueues();
        if (!data.nextcloud.autoSync && !pendingRetry) return;
        int mins = pendingRetry && !data.nextcloud.autoSync
            ? 1 : Math.max(1, data.nextcloud.intervalMinutes);
        autoSyncTask = () -> { if (data != null) { syncNow(true); scheduleAutoSync(); } };
        handler.postDelayed(autoSyncTask, mins * 60_000L);
    }

    // ---------- main shell with bottom navigation ----------
    private void showMain() {
        stopTotpTicker(); // rebuilt page re-registers only what is visible
        screen = currentTab.equals("totp") ? NavPolicy.Screen.MAIN_TOTP
            : currentTab.equals("generator") ? NavPolicy.Screen.MAIN_GENERATOR
            : currentTab.equals("settings") ? NavPolicy.Screen.MAIN_SETTINGS
            : NavPolicy.Screen.MAIN_VAULT;
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        FrameLayout content = new FrameLayout(this);
        content.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        shell.addView(content);
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(CARD);
        nav.setPadding(dp(8), dp(6), dp(8), dp(6));
        String[][] tabs = {{"vault", "保险库", "ic_lock"}, {"totp", "TOTP验证", "ic_totp"},
            {"generator", "生成器", "ic_dice"}, {"settings", "同步设置", "ic_cloud"}};
        for (String[] tab : tabs) {
            Button b = new Button(this);
            b.setText(tab[1]); b.setTextSize(13); b.setAllCaps(false);
            boolean active = currentTab.equals(tab[0]);
            b.setTextColor(active ? Color.WHITE : SUB);
            // Icon above label: with four tabs, icon+text side by side
            // overflows the tab width ("TOTP验证" would clip).
            int iconId = getResources().getIdentifier(tab[2], "drawable", getPackageName());
            if (iconId != 0) {
                Drawable icon = getDrawable(iconId).mutate();
                icon.setTint(active ? Color.WHITE : SUB);
                icon.setBounds(0, 0, dp(20), dp(20));
                b.setCompoundDrawables(null, icon, null, null);
                b.setCompoundDrawablePadding(dp(2));
            }
            b.setGravity(Gravity.CENTER);
            b.setPadding(dp(4), dp(6), dp(4), dp(4));
            b.setBackground(round(active ? ACCENT : Color.TRANSPARENT, 12, 0));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(56), 1f);
            lp.leftMargin = dp(4); lp.rightMargin = dp(4);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                if (!tab[0].equals("totp")) expandedTotpId = null; // leaving TOTP tab collapses
                currentTab = tab[0]; showMain();
            });
            nav.addView(b);
        }
        shell.addView(nav);
        View page;
        if (currentTab.equals("totp")) page = totpPage();
        else if (currentTab.equals("generator")) page = generatorPage();
        else if (currentTab.equals("settings")) page = settingsPage();
        else page = vaultPage();
        content.addView(page);
        setScreen(shell);
    }

    // ---------- vault page ----------
    private View vaultPage() {
        LinearLayout col = column(18);
        LinearLayout header = pageHeader();
        TextView title = text("保险库", 24, INK, true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(title);
        ImageButton add = iconButton("ic_plus", "新建条目", true, false);
        add.setOnClickListener(v -> showEdit(null));
        header.addView(add);
        stopSyncSpin(); // previous page instance is discarded
        // Background on the container (static), refresh glyph as a
        // child ImageView (the only part that spins, 3.9.9).
        FrameLayout syncBtn = new FrameLayout(this);
        syncBtn.setBackground(round(0xFFEAF5F2, 10, 0));
        syncBtn.setContentDescription("立即同步");
        syncBtn.setClickable(true);
        syncBtn.setFocusable(true);
        ImageView syncGlyph = new ImageView(this);
        int refreshId = getResources().getIdentifier(
            "ic_refresh", "drawable", getPackageName());
        if (refreshId != 0) syncGlyph.setImageResource(refreshId);
        syncGlyph.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        FrameLayout.LayoutParams glyphLp = new FrameLayout.LayoutParams(
            dp(24), dp(24), Gravity.CENTER);
        syncGlyph.setLayoutParams(glyphLp);
        syncBtn.addView(syncGlyph);
        syncButton = syncBtn;
        syncIcon = syncGlyph;
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(dp(48), dp(48));
        llp.leftMargin = dp(8); syncBtn.setLayoutParams(llp);
        syncBtn.setOnClickListener(v -> syncNow(false));
        header.addView(syncBtn);
        col.addView(header);
        applySyncButtonState(); // auto-sync may already be running

        // Search box with a line-art clear (×) button overlaid at its
        // right edge, shown only while there is text; tapping it clears
        // the query and restores the full list in one tap.
        FrameLayout searchWrap = new FrameLayout(this);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.bottomMargin = dp(12);
        searchWrap.setLayoutParams(swLp);
        EditText search = input("搜索条目名称", false);
        search.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // Keep typed text clear of the overlaid clear button.
        search.setPadding(dp(14), dp(12), dp(48), dp(12));
        search.setText(searchQuery);
        search.setSelection(searchQuery.length());
        searchWrap.addView(search);
        ImageButton clearSearch = iconButton("ic_clear", "清除搜索", false, false, 36);
        clearSearch.setBackground(round(Color.TRANSPARENT, 10, 0));
        FrameLayout.LayoutParams csLp = new FrameLayout.LayoutParams(dp(36), dp(36));
        csLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        csLp.rightMargin = dp(6);
        clearSearch.setLayoutParams(csLp);
        clearSearch.setVisibility(searchQuery.isEmpty() ? View.GONE : View.VISIBLE);
        clearSearch.setOnClickListener(v -> search.setText(""));
        searchWrap.addView(clearSearch);
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                String q = s.toString();
                clearSearch.setVisibility(q.isEmpty() ? View.GONE : View.VISIBLE);
                if (!q.equals(searchQuery)) { searchQuery = q; refreshListOnly(col); }
            }
        });
        col.addView(searchWrap);

        // category chips
        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        LinkedHashSet<String> cats = new LinkedHashSet<>();
        cats.add("全部"); cats.add("收藏");
        cats.addAll(Core.allCategories(data));
        for (String cat : cats) {
            boolean active = cat.equals("收藏") ? favoritesOnly : (!favoritesOnly && cat.equals(categoryFilter));
            Button chip = new Button(this);
            chip.setText(cat); chip.setTextSize(14); chip.setAllCaps(false);
            if (cat.equals("收藏")) applyLineIcon(chip, "ic_star", active ? Color.WHITE : ACCENT_DARK);
            chip.setTextColor(active ? Color.WHITE : ACCENT_DARK);
            chip.setBackground(round(active ? ACCENT : 0xFFEAF5F2, 16, 0));
            chip.setPadding(dp(14), dp(6), dp(14), dp(6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(8); chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                if (cat.equals("收藏")) favoritesOnly = true;
                else { favoritesOnly = false; categoryFilter = cat; }
                showMain();
            });
            if (!cat.equals("全部") && !cat.equals("收藏")) {
                chip.setOnLongClickListener(v -> { showCategoryEditDialog(cat); return true; });
            }
            chips.addView(chip);
        }
        chipScroll.addView(chips);
        // Add-category ＋ fixed at the right edge; chips scroll under it.
        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setGravity(Gravity.CENTER_VERTICAL);
        chipScroll.setLayoutParams(new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        chipRow.addView(chipScroll);
        Button addCat = new Button(this);
        addCat.setText("＋"); addCat.setTextSize(20); addCat.setAllCaps(false);
        addCat.setTextColor(Color.WHITE);
        addCat.setBackground(round(ACCENT, 16, 0));
        addCat.setPadding(0, 0, 0, dp(2));
        LinearLayout.LayoutParams acLp = new LinearLayout.LayoutParams(dp(44), dp(40));
        acLp.leftMargin = dp(8); addCat.setLayoutParams(acLp);
        addCat.setContentDescription("新增或管理分类（文件夹）");
        addCat.setOnClickListener(v -> showCategoryManageDialog());
        chipRow.addView(addCat);
        LinearLayout.LayoutParams cslp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cslp.bottomMargin = dp(14);
        chipRow.setLayoutParams(cslp);
        col.addView(chipRow);

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setTag("entryList");
        col.addView(list);
        fillEntryList(list);
        return scroll(col);
    }

    private void refreshListOnly(LinearLayout col) {
        View list = col.findViewWithTag("entryList");
        if (list instanceof LinearLayout) fillEntryList((LinearLayout) list);
    }

    private void fillEntryList(LinearLayout list) {
        list.removeAllViews();
        List<Core.Entry> shown = Core.filterEntries(
            data.entries, searchQuery, categoryFilter, favoritesOnly);
        Collections.sort(shown, new Comparator<Core.Entry>() {
            public int compare(Core.Entry a, Core.Entry b) {
                if (a.favorite != b.favorite) return a.favorite ? -1 : 1;
                return a.title.compareToIgnoreCase(b.title);
            }
        });
        if (shown.isEmpty()) {
            TextView empty = text(data.entries.isEmpty()
                ? "还没有条目，点右上角加号添加第一个账号。"
                : "没有符合条件的条目。", 15, SUB, false);
            empty.setPadding(dp(4), dp(24), dp(4), dp(24));
            list.addView(empty);
            return;
        }
        // Two entries per row: equal-width cards with a gap; an odd
        // last entry leaves an empty spacer so its card keeps half width.
        for (int i = 0; i < shown.size(); i += 2) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = dp(10);
            row.setLayoutParams(rowLp);
            for (int j = 0; j < 2; j++) {
                if (i + j >= shown.size()) {
                    View spacer = new View(this);
                    spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
                    row.addView(spacer);
                    break;
                }
                Core.Entry e = shown.get(i + j);
                LinearLayout card = column(14);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setMinimumHeight(dp(56));
                card.setBackground(round(CARD, 16, LINE));
                // WRAP_CONTENT height, never MATCH_PARENT: the row is
                // WRAP_CONTENT too, and a MATCH_PARENT card next to the
                // 1px odd-row spacer collapses the whole row to 1px —
                // a single search result (e.g. Apple) rendered invisible
                // on device while the filter itself had matched it.
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (j == 0) lp.rightMargin = dp(10);
                card.setLayoutParams(lp);
                // list item shows title only; tap to open detail.
                // Long titles ellipsize instead of pushing the card wider.
                TextView titleView = text(e.title, 16, INK, true);
                titleView.setSingleLine(true);
                titleView.setMaxLines(1);
                titleView.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(titleView);
                card.setOnClickListener(v -> showDetail(e));
                row.addView(card);
            }
            list.addView(row);
        }
    }

    // ---------- categories (folders): add / rename / delete / move ----------
    private void showCategoryManageDialog() {
        List<String> cats = Core.allCategories(data);
        String[] items = new String[cats.size() + 1];
        items[0] = "＋ 新增分类";
        for (int i = 0; i < cats.size(); i++) {
            long n = 0;
            for (Core.Entry e : data.entries) if (cats.get(i).equals(e.category)) n++;
            items[i + 1] = cats.get(i) + "（" + n + " 条）";
        }
        styledDialog("分类管理", "点分类可改名或删除；没有分类的条目显示在「全部」里。",
            null, items, which -> {
                if (which == 0) showCategoryAddDialog(null);
                else showCategoryEditDialog(cats.get(which - 1));
            }, dlgBtn("关闭", false, null));
    }
    private void showCategoryAddDialog(Runnable after) {
        EditText input = input("分类名称，如 工作 / 银行", false);
        LinearLayout wrap = column(0); wrap.addView(input);
        styledDialog("新增分类", null, wrap, null, null,
            dlgBtn("取消", false, null),
            dlgBtn("添加", true, () -> {
                String name = input.getText().toString().trim();
                if (Core.addCategory(data, name)) {
                    saveAndMaybeSync();
                    toast("已添加分类「" + name + "」");
                    if (after != null) after.run(); else showMain();
                } else {
                    toast(name.isEmpty() ? "分类名称不能为空"
                        : Core.DEFAULT_CATEGORY.equals(name) ? "不再有「默认」文件夹，换个名字"
                        : "分类已存在");
                }
            }));
    }
    private void showCategoryEditDialog(String cat) {
        EditText input = input("分类名称", false);
        input.setText(cat);
        LinearLayout wrap = column(0); wrap.addView(input);
        styledDialog("编辑分类「" + cat + "」", null, wrap, null, null,
            dlgDanger("删除", () ->
                confirm("删除分类「" + cat + "」",
                    "分类里的条目不会被删除，会变为未分类。确定？", () -> {
                        int moved = Core.deleteCategory(data, cat);
                        if (moved >= 0) {
                            if (cat.equals(categoryFilter)) categoryFilter = "全部";
                            saveAndMaybeSync();
                            toast("已删除分类" + (moved > 0 ? "，" + moved + " 条变为未分类" : ""));
                            showMain();
                        }
                    })),
            dlgBtn("取消", false, null),
            dlgBtn("改名", true, () -> {
                String name = input.getText().toString().trim();
                int moved = Core.renameCategory(data, cat, name);
                if (moved >= 0) {
                    if (cat.equals(categoryFilter)) categoryFilter = name;
                    saveAndMaybeSync();
                    toast("已改名为「" + name + "」" + (moved > 0 ? "，随之移动 " + moved + " 条" : ""));
                    showMain();
                } else toast(Core.DEFAULT_CATEGORY.equals(name)
                    ? "不再有「默认」文件夹，换个名字" : "改名无效：名称为空、未变化或分类不存在");
            }));
    }
    /** Pick a folder for an entry (detail 分类 row). */
    private void showMoveToCategoryDialog(Core.Entry e) {
        List<String> cats = Core.allCategories(data);
        String[] items = new String[cats.size() + 2];
        items[0] = "未分类" + (Core.normalizeCategory(e.category).isEmpty() ? "（当前）" : "");
        for (int i = 0; i < cats.size(); i++)
            items[i + 1] = cats.get(i) + (cats.get(i).equals(e.category) ? "（当前）" : "");
        items[cats.size() + 1] = "＋ 新增分类并移入";
        styledDialog("移动到文件夹", null, null, items, which -> {
            if (which == cats.size() + 1) {
                showCategoryAddDialog(() -> {
                    List<String> now = Core.allCategories(data);
                    String target = now.get(now.size() - 1);
                    if (Core.moveEntryToCategory(data, e, target)) {
                        saveAndMaybeSync();
                        toast("已移到「" + target + "」");
                    }
                    showDetail(e);
                });
            } else {
                String target = which == 0 ? "" : cats.get(which - 1);
                if (Core.moveEntryToCategory(data, e, target)) {
                    saveAndMaybeSync();
                    toast(target.isEmpty() ? "已变为未分类" : "已移到「" + target + "」");
                    showDetail(e);
                }
            }
        }, dlgBtn("取消", false, null));
    }
    /** Pick a category name into a text field (edit / generator add). */
    private void showCategoryPickDialog(EditText target) {
        List<String> cats = Core.allCategories(data);
        String[] items = new String[cats.size() + 2];
        items[0] = "未分类";
        for (int i = 0; i < cats.size(); i++) items[i + 1] = cats.get(i);
        items[cats.size() + 1] = "＋ 新增分类";
        styledDialog("选择分类", null, null, items, which -> {
            if (which == cats.size() + 1) {
                showCategoryAddDialog(() -> {
                    List<String> now = Core.allCategories(data);
                    target.setText(now.get(now.size() - 1));
                });
            } else target.setText(which == 0 ? "" : cats.get(which - 1));
        }, dlgBtn("取消", false, null));
    }

    private void copyWithAutoClear(String value, String label) {
        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("SevenfVault", value));
        toast(label + "已复制，20 秒后自动清除");
        handler.postDelayed(() -> {
            try {
                ClipData clip = cm.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0
                        && value.equals(String.valueOf(clip.getItemAt(0).getText()))) {
                    cm.setPrimaryClip(ClipData.newPlainText("", ""));
                }
            } catch (Exception ignored) {}
        }, 20_000);
    }

    // ---------- TOTP tab (independent records only) ----------
    /** One live TOTP code block (expanded TOTP-tab row). The updater
     *  is registered only while the block is visible. */
    private final class TotpBody {
        LinearLayout view;
        Runnable updater; // null when the stored secret is invalid
    }
    private final class TotpRow {
        Core.TotpRecord record;
        LinearLayout nameRow;
        TextView chevron;
        TotpBody body;
        boolean expanded = false;
    }

    private TotpBody buildTotpBody(Core.TotpRecord r) {
        TotpBody result = new TotpBody();
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        result.view = body;
        final Core.TotpConfig cfg;
        try {
            cfg = Core.parseTotpConfig(r.totp);
        } catch (IllegalArgumentException ex) {
            TextView err = text("TOTP 密钥无效：" + ex.getMessage() + "。删除后重新添加。",
                14, DANGER, false);
            err.setPadding(0, dp(6), 0, dp(6));
            body.addView(err);
            addMatchingVaultEntries(body, r.name);
            addTotpActionButtons(body, r);
            return result;
        }
        String labelAccount = cfg.label.contains(":")
            ? cfg.label.substring(cfg.label.indexOf(':') + 1).trim() : "";
        String sub = r.account != null && !r.account.isEmpty() ? r.account
            : !labelAccount.isEmpty() ? labelAccount
            : (!cfg.issuer.isEmpty() && !cfg.issuer.equals(r.name) ? cfg.issuer : "");
        if (!sub.isEmpty()) {
            TextView subView = text(sub, 13, SUB, false);
            subView.setSingleLine(true);
            subView.setEllipsize(TextUtils.TruncateAt.END);
            body.addView(subView);
        }
        LinearLayout codeRow = new LinearLayout(this);
        codeRow.setOrientation(LinearLayout.HORIZONTAL);
        codeRow.setGravity(Gravity.CENTER_VERTICAL);
        codeRow.setBaselineAligned(false);
        codeRow.setClipChildren(false); codeRow.setClipToPadding(false);
        TextView code = text(cfg.digits == 8 ? "---- ----" : "--- ---", 32, INK, true);
        code.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        code.setLetterSpacing(0.05f);
        code.setSingleLine(true);
        code.setMinWidth(0);
        code.setPadding(0, dp(6), 0, dp(6));
        code.setContentDescription("TOTP 验证码，点按复制");
        code.setLayoutParams(new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        code.setOnClickListener(v -> copyWithAutoClear(
            Core.totpCode(r.totp, System.currentTimeMillis() / 1000), "验证码"));
        codeRow.addView(code);
        ImageButton copy = iconButton("ic_copy", "复制验证码", false, false, 40);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(40), dp(40));
        clp.leftMargin = dp(6); copy.setLayoutParams(clp);
        copy.setOnClickListener(v -> copyWithAutoClear(
            Core.totpCode(r.totp, System.currentTimeMillis() / 1000), "验证码"));
        codeRow.addView(copy);
        body.addView(codeRow);
        TotpProgressView progress = new TotpProgressView();
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(4); plp.bottomMargin = dp(6);
        progress.setLayoutParams(plp);
        body.addView(progress);
        TextView remain = text("", 13, SUB, false);
        body.addView(remain);
        addMatchingVaultEntries(body, r.name);
        addTotpActionButtons(body, r);
        final String[] lastCode = {""};
        final int[] lastRemain = {-1};
        result.updater = () -> {
            long nowMs = System.currentTimeMillis();
            String fresh = Core.totpCode(r.totp, nowMs / 1000);
            if (!fresh.equals(lastCode[0])) {
                lastCode[0] = fresh;
                code.setText(Core.formatTotpCode(fresh));
            }
            int left = Core.totpRemaining(cfg.period, nowMs / 1000);
            if (left != lastRemain[0]) {
                lastRemain[0] = left;
                remain.setText(left + " 秒后刷新");
            }
            long periodMs = cfg.period * 1000L;
            float fraction = (periodMs - Math.floorMod(nowMs, periodMs)) / (float) periodMs;
            progress.setProgress(fraction, left <= 5);
        };
        return result;
    }

    /** Same-named vault entries (exact title match, case-insensitive)
     *  shown under the code: every account group, username/password
     *  copyable, password hidden until the eye is tapped. Nothing is
     *  shown when no entry shares the TOTP record's name. */
    private void addMatchingVaultEntries(LinearLayout body, String totpName) {
        if (data == null) return;
        List<Core.Entry> matches = Core.matchingVaultEntries(data, totpName);
        if (matches.isEmpty()) return;
        TextView label = text("同名保险库条目", 13, SUB, false);
        label.setPadding(0, dp(14), 0, dp(2));
        body.addView(label);
        for (Core.Entry e : matches) {
            if (matches.size() > 1) {
                TextView entryTitle = text(e.title, 15, INK, true);
                entryTitle.setPadding(0, dp(8), 0, 0);
                body.addView(entryTitle);
            }
            Core.normalizeAccounts(e);
            List<Core.Account> accs = e.accounts.isEmpty()
                ? java.util.Collections.singletonList(
                    new Core.Account(e.username, e.password))
                : e.accounts;
            for (int i = 0; i < accs.size(); i++) {
                Core.Account a = accs.get(i);
                String n = accs.size() > 1 ? " " + (i + 1) : "";
                addCredentialField(body, "用户名 / 邮箱" + n, a.username, false, null);
                boolean[] shown = {false};
                addCredentialField(body, "密码" + n, a.password, true, shown);
            }
        }
    }

    private void addTotpActionButtons(LinearLayout body, Core.TotpRecord r) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(12); row.setLayoutParams(rlp);
        Button edit = iconTextButton("编辑此 TOTP", false, "ic_edit");
        edit.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1f));
        edit.setContentDescription("编辑 TOTP " + r.name);
        edit.setOnClickListener(v -> showEditTotp(r));
        row.addView(edit);
        Button del = dangerButton("删除此 TOTP");
        applyLineIcon(del, "ic_delete", DANGER);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        dlp.leftMargin = dp(8); del.setLayoutParams(dlp);
        del.setContentDescription("删除 TOTP " + r.name + "，需指纹验证");
        del.setOnClickListener(v -> confirmDeleteTotp(r));
        row.addView(del);
        body.addView(row);
    }

    /** Edit one TOTP record's name/account/secret. The same-named
     *  vault entry section follows the name as it is typed. Saving
     *  queues the record for cloud upload; deletion stays on the
     *  expanded row behind fingerprint verification. */
    private void showEditTotp(Core.TotpRecord r) {
        stopTotpTicker();
        editReturn = NavPolicy.Screen.MAIN_TOTP;
        screen = NavPolicy.Screen.EDIT;
        LinearLayout col = detailShell("编辑 TOTP");
        EditText name = input("名称（必填），如 GitHub", false);
        name.setText(r.name);
        EditText account = input("账号（可空）", false);
        account.setText(r.account == null ? "" : r.account);
        EditText secret = input("otpauth:// 链接或 Base32 密钥", false);
        secret.setText(r.totp == null ? "" : r.totp);
        secret.setSingleLine(false);
        secret.setMinLines(2);
        secret.setInputType(InputType.TYPE_CLASS_TEXT
            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        col.addView(name); col.addView(account); col.addView(secret);
        LinearLayout matchBox = new LinearLayout(this);
        matchBox.setOrientation(LinearLayout.VERTICAL);
        col.addView(matchBox);
        Runnable refreshMatches = () -> {
            matchBox.removeAllViews();
            addMatchingVaultEntries(matchBox, name.getText().toString());
        };
        refreshMatches.run();
        name.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) { refreshMatches.run(); }
        });
        TextView err = text("", 14, DANGER, false);
        err.setPadding(0, dp(10), 0, dp(10));
        col.addView(err);
        Button save = button("保存", true);
        save.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        save.setOnClickListener(v -> {
            String newName = name.getText().toString().trim();
            if (newName.isEmpty()) { err.setText("名称必填"); return; }
            final String uri;
            try {
                uri = Core.ensureTotpLabel(
                    Core.parseTotpInput(secret.getText().toString()), newName);
                if (uri.isEmpty()) {
                    err.setText("请填写 TOTP 密钥或 otpauth 链接");
                    return;
                }
            } catch (IllegalArgumentException ex) {
                err.setText("TOTP 无效，未保存：" + ex.getMessage());
                return;
            }
            r.name = newName;
            String newAccount = account.getText().toString().trim();
            if (newAccount.isEmpty()) {
                try {
                    String label = Core.parseTotpConfig(uri).label;
                    if (label.contains(":"))
                        newAccount = label.substring(label.indexOf(':') + 1).trim();
                } catch (IllegalArgumentException ignored) {}
            }
            r.account = newAccount;
            r.totp = uri;
            r.updatedAt = Core.nowIso();
            expandedTotpId = r.id;
            saveNewTotpAndUpload(r);
            toast(data.nextcloud.enabled
                ? "已保存「" + r.name + "」，正在上传到云端…"
                : "已保存「" + r.name + "」");
            currentTab = "totp"; showMain();
        });
        col.addView(save);
        setScreen(scroll(col));
    }

    /** Deleting a TOTP record always requires authentication first:
     *  fingerprint / lock-screen credential when available, otherwise
     *  the master password. Cancel/failure deletes nothing. */
    private void confirmDeleteTotp(Core.TotpRecord r) {
        if (data == null) return;
        if (Core.totpDeleteAuthMethod(QuickUnlock.authAvailable(this))
                == Core.TotpDeleteAuth.BIOMETRIC) {
            QuickUnlock.promptForAction(this, runnable -> handler.post(runnable),
                "删除 TOTP「" + r.name + "」", "验证指纹或锁屏密码后删除",
                new QuickUnlock.ActionCallback() {
                    public void onAuthenticated() { deleteTotpAfterAuth(r); }
                    public void onError(int errorCode, CharSequence msg) {
                        toast("已取消，未删除「" + r.name + "」");
                    }
                    public void onFailed() {
                        toast("验证未通过，未删除「" + r.name + "」");
                    }
                });
        } else {
            EditText pw = input("输入主密码确认删除", true);
            styledDialog("删除 TOTP「" + r.name + "」",
                "本机没有可用的指纹或锁屏凭据，输入主密码确认删除。删除会同步到云端和其他设备。",
                pw, null, null,
                dlgBtn("取消", false, () -> toast("已取消，未删除「" + r.name + "」")),
                dlgDanger("删除", () -> {
                    if (Core.verifyMasterPassword(master, pw.getText().toString()))
                        deleteTotpAfterAuth(r);
                    else
                        toast("主密码不正确，未删除「" + r.name + "」");
                }));
        }
    }

    /** Authentication passed: one last confirmation dialog (app's own
     *  white rounded style) naming the record. Only 确认删除 deletes;
     *  取消 keeps the record. */
    private void deleteTotpAfterAuth(Core.TotpRecord r) {
        if (data == null) return;
        styledDialog("确认删除 TOTP「" + r.name + "」",
            "验证已通过。确认删除「" + r.name + "」吗？删除会同步到云端和其他设备，云端文件移入 trash 保留。",
            null, null, null,
            dlgBtn("取消", false, () -> toast("已取消，未删除「" + r.name + "」")),
            dlgDanger("确认删除", () -> doDeleteTotp(r)));
    }

    private void doDeleteTotp(Core.TotpRecord r) {
        if (data == null) return;
        Core.TotpRecord deleted = Core.deleteTotpRecord(data, syncState, r.id);
        if (deleted == null) { toast("这条 TOTP 已不存在"); showMain(); return; }
        if (r.id.equals(expandedTotpId)) expandedTotpId = null;
        saveSyncState();
        saveVaultAsync(() -> {
            if (data != null && data.nextcloud.enabled) {
                startBackgroundUploadIfPending();
                syncNow(true, true);
            }
        });
        toast(data.nextcloud.enabled
            ? "已删除「" + deleted.name + "」，正在同步删除到云端…"
            : "已删除「" + deleted.name + "」");
        showMain();
    }

    private void expandTotpRow(TotpRow row) {
        row.expanded = true;
        expandedTotpId = row.record.id;
        row.body.view.setVisibility(View.VISIBLE);
        row.chevron.setRotation(90);
        row.nameRow.setContentDescription(row.record.name + "，点按收起验证码");
        registerTotpUpdater(row.body.updater); // refresh only while expanded
    }
    private void collapseTotpRow(TotpRow row) {
        row.expanded = false;
        if (row.record.id.equals(expandedTotpId)) expandedTotpId = null;
        row.body.view.setVisibility(View.GONE);
        row.chevron.setRotation(0);
        row.nameRow.setContentDescription(row.record.name + "，点按展开验证码");
        unregisterTotpUpdater(row.body.updater); // collapsed rows never refresh
    }

    /** TOTP tab: independent TOTP records only, name by default; tap a
     *  name to expand its live code (one at a time), tap again to
     *  collapse. New records are added here (scan QR or paste). */
    private View totpPage() {
        LinearLayout col = column(18);
        LinearLayout header = pageHeader();
        TextView title = text("TOTP 验证", 24, INK, true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(title);
        ImageButton add = iconButton("ic_plus", "新增 TOTP", true, false);
        header.addView(add);
        col.addView(header);

        List<Core.TotpRecord> records = Core.sortedTotpRecords(data.totps);

        // Add form (collapsed unless opened, scanned, or nothing yet).
        LinearLayout form = detailCard();
        form.addView(text("新增 TOTP", 18, INK, true));
        LinearLayout scanRow = new LinearLayout(this);
        scanRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams scanLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scanLp.topMargin = dp(12); scanRow.setLayoutParams(scanLp);
        Button scanBtn = iconTextButton("相机扫码", false, "ic_camera");
        scanBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1f));
        scanBtn.setOnClickListener(v -> startCameraScan());
        scanRow.addView(scanBtn);
        Button galleryBtn = iconTextButton("相册选图", false, "ic_image");
        LinearLayout.LayoutParams galleryLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        galleryLp.leftMargin = dp(8); galleryBtn.setLayoutParams(galleryLp);
        galleryBtn.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.setType("image/*");
            startActivityForResult(intent, REQ_TOTP_GALLERY);
        });
        scanRow.addView(galleryBtn);
        form.addView(scanRow);
        EditText name = input("名称（必填），如 GitHub", false);
        name.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nameLp.topMargin = dp(12); nameLp.bottomMargin = dp(10);
        name.setLayoutParams(nameLp);
        form.addView(name);
        EditText secret = input("粘贴 otpauth:// 链接或 Base32 密钥", false);
        secret.setSingleLine(false);
        secret.setMinLines(2);
        secret.setInputType(InputType.TYPE_CLASS_TEXT
            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        form.addView(secret);
        if (pendingTotpName != null || pendingTotpSecret != null) {
            if (pendingTotpName != null && !pendingTotpName.isEmpty())
                name.setText(pendingTotpName);
            if (pendingTotpSecret != null) secret.setText(pendingTotpSecret);
            pendingTotpName = null; pendingTotpSecret = null;
            totpAddExpanded = true;
        }
        TextView note = text("扫网站给的二维码自动填名称和密钥，也可以手动粘贴。保存后自动同步到云端。",
            12, SUB, false);
        note.setPadding(0, 0, 0, dp(10));
        form.addView(note);
        TextView formErr = text("", 14, DANGER, false);
        form.addView(formErr);
        Button save = button("保存 TOTP", true);
        save.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        save.setOnClickListener(v -> {
            if (name.getText().toString().trim().isEmpty()) {
                formErr.setText("名称必填");
                return;
            }
            try {
                Core.TotpRecord created = Core.quickAddTotpRecord(data,
                    name.getText().toString(), secret.getText().toString());
                if (created == null) { formErr.setText("名称必填"); return; }
                expandedTotpId = created.id; // show its code right away
                totpAddExpanded = false;
                saveNewTotpAndUpload(created);
                toast(data.nextcloud.enabled
                    ? "已保存「" + created.name + "」，正在上传到云端…"
                    : "已保存「" + created.name + "」");
                showMain();
            } catch (IllegalArgumentException ex) {
                formErr.setText(ex.getMessage());
            }
        });
        form.addView(save);
        form.setVisibility(totpAddExpanded || records.isEmpty()
            ? View.VISIBLE : View.GONE);
        add.setOnClickListener(v -> {
            boolean show = form.getVisibility() != View.VISIBLE;
            totpAddExpanded = show;
            form.setVisibility(show ? View.VISIBLE : View.GONE);
        });
        col.addView(form);

        if (records.isEmpty()) {
            LinearLayout empty = detailCard();
            empty.addView(text("还没有 TOTP", 17, INK, true));
            TextView emptyHint = text("点「相机扫码」扫网站给的二维码，或「相册选图」识别截图，"
                + "也可以在上方填名称并粘贴 otpauth 链接或 Base32 密钥。",
                14, SUB, false);
            emptyHint.setPadding(0, dp(6), 0, 0);
            empty.addView(emptyHint);
            col.addView(empty);
            return scroll(col);
        }
        List<TotpRow> rows = new ArrayList<>();
        for (Core.TotpRecord r : records) {
            LinearLayout card = detailCard();
            TotpRow row = new TotpRow();
            row.record = r;
            LinearLayout nameRow = new LinearLayout(this);
            nameRow.setOrientation(LinearLayout.HORIZONTAL);
            nameRow.setGravity(Gravity.CENTER_VERTICAL);
            nameRow.setMinimumHeight(dp(52));
            nameRow.setPadding(0, dp(4), 0, dp(4));
            TextView nameView = text(r.name, 17, INK, true);
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameView.setMinWidth(0);
            nameView.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            nameRow.addView(nameView);
            TextView chevron = text("›", 22, SUB, false);
            chevron.setPadding(dp(12), 0, dp(2), 0);
            nameRow.addView(chevron);
            row.nameRow = nameRow;
            row.chevron = chevron;
            row.body = buildTotpBody(r);
            row.body.view.setVisibility(View.GONE); // name only by default
            nameRow.setContentDescription(r.name + "，点按展开验证码");
            nameRow.setOnClickListener(v -> {
                if (row.expanded) {
                    collapseTotpRow(row);
                } else {
                    for (TotpRow other : rows)
                        if (other != row && other.expanded) collapseTotpRow(other);
                    expandTotpRow(row);
                }
            });
            card.addView(nameRow);
            card.addView(row.body.view);
            rows.add(row);
            col.addView(card);
        }
        // Restore the one expanded row after a rebuild (resume / add).
        for (TotpRow row : rows)
            if (row.record.id.equals(expandedTotpId)) expandTotpRow(row);
        return scroll(col);
    }

    // ---------- QR scan (camera / gallery) ----------
    /** Apply decoded QR text to the add form, or say it is not a TOTP
     *  code and leave manual paste as the fallback. */
    private void applyScannedTotp(String content) {
        if (data == null) { showUnlock(); return; }
        String[] fields = Core.totpFieldsFromQr(content);
        if (fields == null) {
            info("没识别出 TOTP 二维码",
                "扫到的内容不是 otpauth TOTP 二维码。可以换一张清晰的图重试，或手动粘贴密钥。");
            currentTab = "totp"; totpAddExpanded = true; showMain();
            return;
        }
        pendingTotpName = fields[0];
        pendingTotpSecret = fields[1];
        totpAddExpanded = true;
        currentTab = "totp";
        toast(fields[0].isEmpty()
            ? "已识别密钥，填名称后保存" : "已识别「" + fields[0] + "」，确认后保存");
        showMain();
    }

    /** Camera permission is requested only when the user taps 相机扫码;
     *  denial keeps gallery + manual paste available. */
    private void startCameraScan() {
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA},
                REQ_CAMERA_PERM);
            return;
        }
        showCameraScan();
    }

    @Override public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA_PERM) return;
        if (grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            showCameraScan();
        } else {
            toast("相机权限被拒绝，可用相册选图或手动粘贴密钥");
        }
    }

    private void showCameraScan() {
        stopTotpTicker();
        scanDone = false; scanBusy = false; lastScanAt = 0;
        FrameLayout shell = new FrameLayout(this);
        shell.setBackgroundColor(Color.BLACK);
        TextureView preview = new TextureView(this);
        preview.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        shell.addView(preview);
        LinearLayout overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setGravity(Gravity.CENTER_HORIZONTAL);
        overlay.setPadding(dp(24), dp(24), dp(24), dp(24));
        FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        olp.gravity = Gravity.BOTTOM;
        overlay.setLayoutParams(olp);
        TextView hint = text("把 TOTP 二维码放进画面，识别后自动填充", 15, Color.WHITE, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, 0, 0, dp(14));
        overlay.addView(hint);
        Button cancel = button("取消扫码", false);
        cancel.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        cancel.setOnClickListener(v -> {
            stopCameraScan();
            currentTab = "totp"; totpAddExpanded = true; showMain();
        });
        overlay.addView(cancel);
        shell.addView(overlay);
        setScreen(shell);
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int w, int h) {
                openScanCamera(surface, w, h);
            }
            public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int w, int h) {}
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                stopCameraScan();
                return true;
            }
            public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
        });
        if (preview.isAvailable())
            openScanCamera(preview.getSurfaceTexture(),
                preview.getWidth(), preview.getHeight());
    }

    private void openScanCamera(SurfaceTexture surface, int viewW, int viewH) {
        try {
            CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
            String cameraId = null;
            for (String id : cm.getCameraIdList()) {
                Integer facing = cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    cameraId = id; break;
                }
                if (cameraId == null) cameraId = id;
            }
            if (cameraId == null) throw new IllegalStateException("没有可用相机");
            surface.setDefaultBufferSize(1280, 720);
            Surface previewSurface = new Surface(surface);
            scanReader = ImageReader.newInstance(1280, 720,
                ImageFormat.YUV_420_888, 2);
            scanReader.setOnImageAvailableListener(reader -> {
                Image image = null;
                try {
                    image = reader.acquireLatestImage();
                    if (image == null || scanDone || scanBusy) return;
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - lastScanAt < 300) return;
                    lastScanAt = nowMs;
                    Image.Plane plane = image.getPlanes()[0];
                    ByteBuffer buffer = plane.getBuffer();
                    byte[] yPlane = new byte[buffer.remaining()];
                    buffer.get(yPlane);
                    int w = image.getWidth(), h = image.getHeight();
                    int rowStride = plane.getRowStride();
                    scanBusy = true;
                    io.execute(() -> {
                        String content = QrDecode.decodeYuv(yPlane, w, h, rowStride);
                        handler.post(() -> {
                            scanBusy = false;
                            if (content != null && !scanDone) {
                                scanDone = true;
                                stopCameraScan();
                                applyScannedTotp(content);
                            }
                        });
                    });
                } catch (Exception ignored) {
                    // A dropped frame is fine; the next one retries.
                } finally {
                    if (image != null) image.close();
                }
            }, handler);
            cm.openCamera(cameraId, new CameraDevice.StateCallback() {
                public void onOpened(CameraDevice camera) {
                    scanCamera = camera;
                    try {
                        List<Surface> surfaces = Arrays.asList(
                            previewSurface, scanReader.getSurface());
                        camera.createCaptureSession(surfaces,
                            new CameraCaptureSession.StateCallback() {
                                public void onConfigured(CameraCaptureSession session) {
                                    scanSession = session;
                                    try {
                                        CaptureRequest.Builder builder =
                                            camera.createCaptureRequest(
                                                CameraDevice.TEMPLATE_PREVIEW);
                                        builder.addTarget(previewSurface);
                                        builder.addTarget(scanReader.getSurface());
                                        builder.set(CaptureRequest.CONTROL_AF_MODE,
                                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                        session.setRepeatingRequest(
                                            builder.build(), null, handler);
                                    } catch (Exception e) {
                                        handler.post(() -> scanFailed(e));
                                    }
                                }
                                public void onConfigureFailed(CameraCaptureSession session) {
                                    handler.post(() -> scanFailed(
                                        new IllegalStateException("相机预览启动失败")));
                                }
                            }, handler);
                    } catch (Exception e) {
                        handler.post(() -> scanFailed(e));
                    }
                }
                public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    if (scanCamera == camera) scanCamera = null;
                }
                public void onError(CameraDevice camera, int error) {
                    camera.close();
                    if (scanCamera == camera) scanCamera = null;
                    handler.post(() -> scanFailed(
                        new IllegalStateException("相机打开失败（" + error + "）")));
                }
            }, handler);
        } catch (Exception e) {
            scanFailed(e);
        }
    }

    private void scanFailed(Exception e) {
        if (scanDone) return;
        scanDone = true;
        stopCameraScan();
        info("扫码不可用", String.valueOf(e.getMessage())
            + "。可以用相册选图，或手动粘贴密钥。");
        currentTab = "totp"; totpAddExpanded = true; showMain();
    }

    private void stopCameraScan() {
        try { if (scanSession != null) scanSession.close(); } catch (Exception ignored) {}
        scanSession = null;
        try { if (scanCamera != null) scanCamera.close(); } catch (Exception ignored) {}
        scanCamera = null;
        try { if (scanReader != null) scanReader.close(); } catch (Exception ignored) {}
        scanReader = null;
        scanBusy = false;
    }

    // ---------- detail / edit ----------
    private LinearLayout detailShell(String titleText) {
        return detailShell(titleText, null);
    }
    private LinearLayout detailShell(String titleText, View headerAction) {
        LinearLayout col = column(18);
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        Button back = symbolButton("‹", "返回", false);
        back.setOnClickListener(v -> handleBack());
        header.addView(back);
        TextView t = text(titleText, 20, INK, true);
        t.setPadding(dp(12), 0, 0, 0);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setMinWidth(0);
        t.setLayoutParams(new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(t);
        if (headerAction != null) header.addView(headerAction); // right-aligned
        col.addView(header);
        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(1, dp(16)));
        col.addView(spacer);
        return col;
    }

    /** One small section card on the detail page (website / one account
     *  group / tags+notes), separated from its neighbours. */
    private LinearLayout detailCard() {
        LinearLayout card = column(14);
        card.setBackground(round(CARD, 16, LINE));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);
        return card;
    }

    private void showDetail(Core.Entry e) {
        stopTotpTicker();
        screen = NavPolicy.Screen.DETAIL;
        detailEntry = e;
        LinearLayout col = detailShell(e.title);

        // Category chip left-aligned on the same row as edit/favorite/delete
        // (right-aligned). Tapping category moves entry to a chosen folder.
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        String catName = Core.normalizeCategory(e.category).isEmpty() ? "未分类" : e.category;
        TextView catChip = text(catName + " ›", 15, INK, false);
        catChip.setBackground(round(CARD, 12, LINE));
        catChip.setPadding(dp(14), dp(10), dp(14), dp(10));
        catChip.setContentDescription("分类 " + catName + "，点按移动到文件夹");
        catChip.setOnClickListener(v -> showMoveToCategoryDialog(e));
        actions.addView(catChip);
        View actSpacer = new View(this);
        actSpacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        actions.addView(actSpacer);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.bottomMargin = dp(10); actions.setLayoutParams(alp);
        ImageButton edit = iconButton("ic_edit", "编辑", true, false);
        edit.setOnClickListener(v -> showEdit(e));
        actions.addView(edit);
        ImageButton fav = iconButton("ic_star", e.favorite ? "取消收藏" : "收藏", e.favorite, false);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(dp(48), dp(48));
        flp.leftMargin = dp(8); fav.setLayoutParams(flp);
        fav.setOnClickListener(v -> { e.favorite = !e.favorite; e.updatedAt = Core.nowIso(); saveAndMaybeSync(); showDetail(e); });
        actions.addView(fav);
        ImageButton del = iconButton("ic_delete", "删除", false, true);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(48), dp(48));
        dlp.leftMargin = dp(8); del.setLayoutParams(dlp);
        del.setOnClickListener(v -> confirm("删除条目", "确定删除「" + e.title + "」？此操作不可撤销。", () -> {
            data.entries.remove(e);
            saveAndMaybeSync();
            showMain();
        }));
        actions.addView(del);
        col.addView(actions);

        // Website first, above the account sections.
        if (!e.url.isEmpty()) {
            LinearLayout urlCard = detailCard();
            addField(urlCard, "网址", e.url, true);
            col.addView(urlCard);
        }
        // Each account group gets its own small section card; username and
        // password one line each, same box length, line-art show/copy
        // buttons right-aligned on the same row.
        Core.normalizeAccounts(e);
        List<Core.Account> accs = e.accounts.isEmpty()
            ? java.util.Collections.singletonList(new Core.Account(e.username, e.password))
            : e.accounts;
        for (int i = 0; i < accs.size(); i++) {
            Core.Account a = accs.get(i);
            String n = accs.size() > 1 ? " " + (i + 1) : "";
            LinearLayout accCard = detailCard();
            addCredentialField(accCard, "用户名 / 邮箱" + n, a.username, false, null);
            boolean[] shown = {false};
            addCredentialField(accCard, "密码" + n, a.password, true, shown);
            col.addView(accCard);
        }
        if (!e.tags.isEmpty() || !e.notes.isEmpty()) {
            LinearLayout metaCard = detailCard();
            if (!e.tags.isEmpty()) addField(metaCard, "标签", String.join("、", e.tags), false);
            if (!e.notes.isEmpty()) addField(metaCard, "备注", e.notes, false);
            col.addView(metaCard);
        }
        setScreen(scroll(col));
    }

    /** One-line credential box of uniform length. Password row carries the
     *  eye (show/hide) + copy line icons right-aligned; username row carries
     *  copy plus a same-width spacer so both boxes end at the same x. */
    private void addCredentialField(LinearLayout card, String label, String value,
                                    boolean isPassword, boolean[] shown) {
        TextView l = text(label, 13, SUB, false);
        l.setPadding(0, dp(10), 0, dp(6));
        card.addView(l);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView box = text(isPassword ? "••••••••" : (value.isEmpty() ? "—" : value), 16, INK, false);
        box.setSingleLine(true);
        box.setEllipsize(TextUtils.TruncateAt.END);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setBackground(round(BG, 12, LINE));
        box.setPadding(dp(14), 0, dp(14), 0);
        box.setMinWidth(0);
        box.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1f));
        row.addView(box);
        if (isPassword) {
            ImageButton eye = iconButton("ic_eye", "显示密码", false, false, 36);
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(dp(36), dp(36));
            elp.leftMargin = dp(6); eye.setLayoutParams(elp);
            eye.setOnClickListener(v -> {
                shown[0] = !shown[0];
                box.setText(shown[0] ? value : "••••••••");
                int id = getResources().getIdentifier(
                    shown[0] ? "ic_eye_off" : "ic_eye", "drawable", getPackageName());
                if (id != 0) eye.setImageResource(id);
                eye.setContentDescription(shown[0] ? "隐藏密码" : "显示密码");
            });
            row.addView(eye);
        }
        if (!isPassword) {
            // spacer matching eye button width: boxes align, copy stays right-aligned
            View spacer = new View(this);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(36), dp(36));
            slp.leftMargin = dp(6); spacer.setLayoutParams(slp);
            row.addView(spacer);
        }
        ImageButton copy = iconButton("ic_copy", "复制" + label, false, false, 36);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(36), dp(36));
        clp.leftMargin = dp(6); copy.setLayoutParams(clp);
        copy.setOnClickListener(v -> copyWithAutoClear(value, isPassword ? "密码" : label));
        row.addView(copy);
        card.addView(row);
    }

    private void addField(LinearLayout card, String label, String value, boolean copyable) {
        TextView l = text(label, 13, SUB, false);
        l.setPadding(0, dp(10), 0, dp(2));
        card.addView(l);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView v = text(value.isEmpty() ? "—" : value, 16, INK, false);
        v.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(v);
        if (copyable && !value.isEmpty()) {
            ImageButton copy = iconButton("ic_copy", "复制" + label, false, false);
            copy.setOnClickListener(x -> copyWithAutoClear(value, label));
            row.addView(copy);
        }
        card.addView(row);
    }

    private void showEdit(Core.Entry existing) {
        stopTotpTicker();
        editReturn = screen;
        screen = NavPolicy.Screen.EDIT;
        boolean isNew = existing == null;
        Core.Entry e = isNew ? new Core.Entry() : existing;
        ImageButton headerDelete = null;
        if (!isNew) {
            headerDelete = iconButton("ic_delete", "删除条目", false, true);
            headerDelete.setOnClickListener(v -> confirm("删除条目",
                "确定删除「" + e.title + "」？云端条目文件会移入 trash 保留，"
                + "删除会同步到其他设备。", () -> {
                    data.entries.remove(e);
                    saveAndMaybeSync();
                    currentTab = "vault"; showMain();
                }));
        }
        LinearLayout col = detailShell(isNew ? "新建条目" : "编辑条目", headerDelete);
        // Normalize BEFORE filling fields: accounts[0] is authoritative,
        // the username/password mirror may be stale (e.g. written by
        // another client). Filling from the mirror first would show —
        // and on save re-write — the old password.
        Core.normalizeAccounts(e);
        EditText title = input("标题（必填）", false); title.setText(e.title);
        // Username and password inputs: each its own line, identical length.
        EditText user = input("用户名 / 邮箱", false); user.setText(e.username);
        // Edit page: no random-generate button; password shown in plaintext
        // by default, eye toggles hiding.
        EditText pw = input("密码", false); pw.setText(e.password);
        // Password box shortened, eye toggle on the same row at its right end.
        LinearLayout pwRow = new LinearLayout(this);
        LinearLayout.LayoutParams pwRowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pwRowLp.bottomMargin = dp(10); pwRow.setLayoutParams(pwRowLp);
        pwRow.setOrientation(LinearLayout.HORIZONTAL);
        pwRow.setGravity(Gravity.CENTER_VERTICAL);
        // Baseline alignment with a baseline-less ImageButton shifts the
        // EditText up out of the row, clipping its top border/corners.
        pwRow.setBaselineAligned(false);
        pwRow.setClipChildren(false); pwRow.setClipToPadding(false);
        LinearLayout.LayoutParams pwLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        pw.setLayoutParams(pwLp); pw.setMinWidth(0);
        boolean[] pwShown = {true};
        ImageButton toggle = iconButton("ic_eye_off", "隐藏密码", false, false, 36);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(36), dp(36));
        tlp.leftMargin = dp(6); toggle.setLayoutParams(tlp);
        toggle.setOnClickListener(v -> {
            pwShown[0] = !pwShown[0];
            pw.setTransformationMethod(pwShown[0] ? null : PasswordTransformationMethod.getInstance());
            int id = getResources().getIdentifier(
                pwShown[0] ? "ic_eye_off" : "ic_eye", "drawable", getPackageName());
            if (id != 0) toggle.setImageResource(id);
            toggle.setContentDescription(pwShown[0] ? "隐藏密码" : "显示密码");
        });
        pwRow.addView(pw); pwRow.addView(toggle);
        // Collapsible multi-account section: one site may have several
        // accounts. First group is user/pw above; extra groups live here.
        Core.normalizeAccounts(e);
        List<EditText[]> extraGroups = new ArrayList<>();
        LinearLayout accOuter = column(14);
        accOuter.setBackground(round(CARD, 16, LINE));
        LinearLayout.LayoutParams aolp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aolp.bottomMargin = dp(10); accOuter.setLayoutParams(aolp);
        TextView accHeader = text("更多账号", 16, INK, true);
        accHeader.setPadding(0, dp(6), 0, dp(6));
        accOuter.addView(accHeader);
        LinearLayout accBody = new LinearLayout(this);
        accBody.setOrientation(LinearLayout.VERTICAL);
        boolean[] accExpanded = {e.accounts.size() > 1};
        accBody.setVisibility(accExpanded[0] ? View.VISIBLE : View.GONE);
        accHeader.setContentDescription("更多账号" + (accExpanded[0] ? "，点按收起" : "，点按展开"));
        accHeader.setOnClickListener(v -> {
            accExpanded[0] = !accExpanded[0];
            accBody.setVisibility(accExpanded[0] ? View.VISIBLE : View.GONE);
            accHeader.setContentDescription("更多账号" + (accExpanded[0] ? "，点按收起" : "，点按展开"));
        });
        accOuter.addView(accBody);
        java.util.function.Consumer<Core.Account> addExtraGroup = acc -> {
            LinearLayout group = new LinearLayout(this);
            group.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            group.setOrientation(LinearLayout.VERTICAL);
            EditText gu = input("用户名 / 邮箱", false); gu.setText(acc.username);
            EditText gp = input("密码", false); gp.setText(acc.password);
            LinearLayout gpRow = new LinearLayout(this);
            LinearLayout.LayoutParams gpRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            gpRowLp.bottomMargin = dp(10); gpRow.setLayoutParams(gpRowLp);
            gpRow.setOrientation(LinearLayout.HORIZONTAL);
            gpRow.setGravity(Gravity.CENTER_VERTICAL);
            gpRow.setBaselineAligned(false);
            gpRow.setClipChildren(false); gpRow.setClipToPadding(false);
            LinearLayout.LayoutParams gpLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
            gp.setLayoutParams(gpLp); gp.setMinWidth(0);
            boolean[] gShown = {true};
            ImageButton gToggle = iconButton("ic_eye_off", "隐藏密码", false, false, 36);
            LinearLayout.LayoutParams gtlp = new LinearLayout.LayoutParams(dp(36), dp(36));
            gtlp.leftMargin = dp(6); gToggle.setLayoutParams(gtlp);
            gToggle.setOnClickListener(v -> {
                gShown[0] = !gShown[0];
                gp.setTransformationMethod(gShown[0] ? null : PasswordTransformationMethod.getInstance());
                int id = getResources().getIdentifier(
                    gShown[0] ? "ic_eye_off" : "ic_eye", "drawable", getPackageName());
                if (id != 0) gToggle.setImageResource(id);
                gToggle.setContentDescription(gShown[0] ? "隐藏密码" : "显示密码");
            });
            ImageButton gDel = iconButton("ic_delete", "删除这组账号", false, true, 36);
            LinearLayout.LayoutParams gdlp = new LinearLayout.LayoutParams(dp(36), dp(36));
            gdlp.leftMargin = dp(6); gDel.setLayoutParams(gdlp);
            EditText[] pair = {gu, gp};
            gDel.setOnClickListener(v -> { extraGroups.remove(pair); accBody.removeView(group); });
            gpRow.addView(gp); gpRow.addView(gToggle); gpRow.addView(gDel);
            group.addView(gu); group.addView(gpRow);
            extraGroups.add(pair);
            accBody.addView(group, accBody.getChildCount() - 1); // before ＋ button
        };
        Button addAccBtn = button("＋ 添加账号", false);
        LinearLayout.LayoutParams ablp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        addAccBtn.setLayoutParams(ablp);
        addAccBtn.setOnClickListener(v -> {
            if (!accExpanded[0]) accHeader.performClick();
            addExtraGroup.accept(new Core.Account());
        });
        accBody.addView(addAccBtn);
        for (int i = 1; i < e.accounts.size(); i++) addExtraGroup.accept(e.accounts.get(i));
        EditText url = input("网址 https://…", false); url.setText(e.url);
        EditText cat = input("分类（点按选择文件夹，可空）", false); cat.setText(Core.normalizeCategory(e.category));
        cat.setFocusable(false);
        cat.setOnClickListener(v -> showCategoryPickDialog(cat));
        EditText tags = input("标签（逗号分隔）", false); tags.setText(String.join(",", e.tags));
        EditText notes = input("备注", false); notes.setText(e.notes);
        notes.setSingleLine(false); notes.setMinLines(2);
        // No favorite row on the edit page (removed per Malan); the
        // detail-page star still toggles favorite, and editing an
        // entry preserves its existing favorite state.
        TextView err = text("", 14, DANGER, false);
        col.addView(title); col.addView(user); col.addView(pwRow); col.addView(accOuter);
        col.addView(url); col.addView(cat); col.addView(tags); col.addView(notes);
        col.addView(err);
        Button save = button("保存", true);
        save.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        save.setOnClickListener(v -> {
            if (title.getText().toString().trim().isEmpty()) { err.setText("标题必填"); return; }
            e.title = title.getText().toString().trim();
            e.accounts = new ArrayList<>();
            e.accounts.add(new Core.Account(user.getText().toString().trim(), pw.getText().toString()));
            for (EditText[] pair : extraGroups) {
                String gu = pair[0].getText().toString().trim();
                String gp = pair[1].getText().toString();
                if (!gu.isEmpty() || !gp.isEmpty()) e.accounts.add(new Core.Account(gu, gp));
            }
            Core.normalizeAccounts(e);
            e.totp = ""; // TOTP lives in independent records, never on entries
            e.url = url.getText().toString().trim();
            e.category = Core.normalizeCategory(cat.getText().toString());
            if (!e.category.isEmpty()) Core.ensureCategory(data, e.category);
            e.tags = new ArrayList<>();
            for (String t : tags.getText().toString().split("[,，]"))
                if (!t.trim().isEmpty()) e.tags.add(t.trim());
            e.notes = notes.getText().toString();
            e.updatedAt = Core.nowIso();
            if (isNew) {
                // Same title + same account overwrites the original
                // entry's password (no duplicate); same title with a
                // different account merges in as a new account group.
                Core.UpsertResult up = Core.upsertNewEntry(data, e);
                saveNewEntryAndUpload(up.entry);
                toast(!data.nextcloud.enabled
                    ? (up.merged ? "已更新已有条目「" + up.entry.title + "」" : "已保存")
                    : up.passwordReplaced
                        ? "已更新已有条目「" + up.entry.title + "」的密码，正在上传到云端…"
                        : up.accountAdded
                            ? "已合并到已有条目「" + up.entry.title + "」（新增账号组），正在上传到云端…"
                            : "已保存，正在上传到云端…");
            } else {
                // Editing an existing entry no longer uploads
                // immediately: it enters the pending-sync queue and
                // goes up on manual 立即同步 or the background policy.
                saveEditedEntryPending(e);
                toast(data.nextcloud.enabled
                    ? "已保存，待同步（点右上角同步图标上传）" : "已保存");
            }
            showMain();
        });
        col.addView(save);
        setScreen(scroll(col));
    }

    // ---------- generator page ----------
    private String generateFromPrefs() {
        SharedPreferences p = prefs();
        return Core.generatePassword(p.getInt("genLength", 20),
            p.getBoolean("genUpper", true), p.getBoolean("genLower", true),
            p.getBoolean("genDigits", true), p.getBoolean("genSymbols", true));
    }
    private View generatorPage() {
        LinearLayout col = column(18);
        col.addView(text("密码生成器", 24, INK, true));
        TextView hint = text("配置保存在本机。生成的密码填入上方新增条目，可直接保存。", 14, SUB, false);
        hint.setPadding(0, dp(6), 0, dp(18)); col.addView(hint);
        // Layout order: add-entry section on top, generator config below.
        // Slots are placed now; both sections are built into them below.
        LinearLayout addSlot = new LinearLayout(this);
        addSlot.setOrientation(LinearLayout.VERTICAL);
        col.addView(addSlot);
        LinearLayout configSlot = new LinearLayout(this);
        configSlot.setOrientation(LinearLayout.VERTICAL);
        col.addView(configSlot);
        // Generator config section: tap title row to expand/collapse, no
        // chevron button, state persisted (same as settings sections).
        LinearLayout card = sectionBody(configSlot, "生成器配置", "generator", true, 14);
        SharedPreferences p = prefs();
        TextView lenLabel = text("长度：" + p.getInt("genLength", 20), 16, INK, true);
        card.addView(lenLabel);
        SeekBar len = new SeekBar(this);
        len.setMax(60); len.setProgress(p.getInt("genLength", 20) - 4);
        card.addView(len);
        CheckBox upper = genCheck("大写字母", "genUpper", true);
        CheckBox lower = genCheck("小写字母", "genLower", true);
        CheckBox digits = genCheck("数字", "genDigits", true);
        CheckBox symbols = genCheck("符号", "genSymbols", true);
        card.addView(upper); card.addView(lower); card.addView(digits); card.addView(symbols);
        EditText output = input("生成的密码", false);
        output.setText(generateFromPrefs());
        TextView strength = text("", 14, SUB, false);
        Runnable updateStrength = () -> strength.setText("强度：" + Core.strengthLabel(output.getText().toString())
            + "（约 " + Math.round(Core.strengthBits(output.getText().toString())) + " bits）");
        updateStrength.run();
        len.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                int length = progress + 4;
                lenLabel.setText("长度：" + length);
                p.edit().putInt("genLength", length).apply();
                output.setText(generateFromPrefs()); updateStrength.run();
            }
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {}
        });
        String[] genKeys = {"genUpper", "genLower", "genDigits", "genSymbols"};
        CheckBox[] genBoxes = {upper, lower, digits, symbols};
        for (int i = 0; i < genBoxes.length; i++) {
            final String key = genKeys[i];
            genBoxes[i].setOnCheckedChangeListener((b, checked) -> {
                prefs().edit().putBoolean(key, checked).apply();
                output.setText(generateFromPrefs()); updateStrength.run();
            });
        }
        card.addView(output);
        card.addView(strength);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(12), 0, 0);
        Button regen = button("重新生成", true);
        regen.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1f));
        regen.setOnClickListener(v -> { output.setText(generateFromPrefs()); updateStrength.run(); });
        row.addView(regen);
        Button copy = button("复制", false);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        clp.leftMargin = dp(8); copy.setLayoutParams(clp);
        copy.setOnClickListener(v -> copyWithAutoClear(output.getText().toString(), "密码"));
        row.addView(copy);
        card.addView(row);

        // add-entry section: save generated password directly as a new entry
        LinearLayout addCard = column(14);
        addCard.setBackground(round(CARD, 16, LINE));
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.bottomMargin = dp(0); addCard.setLayoutParams(alp);
        addCard.addView(text("新增条目", 18, INK, true));
        TextView addHint = text("填好信息，生成的密码直接保存并同步；同名同账号会更新已有条目的密码，不重复新建。", 13, SUB, false);
        addHint.setPadding(0, dp(4), 0, dp(14)); addCard.addView(addHint);
        EditText addTitle = input("标题（必填）", false);
        EditText addUrl = input("网站 https://…", false);
        EditText addUser = input("用户名 / 邮箱", false);
        EditText addCat = input("分类（点按选择，可空）", false);
        addCat.setFocusable(false);
        addCat.setOnClickListener(v -> showCategoryPickDialog(addCat));
        EditText addPw = input("密码（随生成器同步，可改）", false);
        addPw.setText(output.getText().toString());
        output.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence cs, int a, int b, int c) {}
            public void onTextChanged(CharSequence cs, int a, int b, int c) {}
            public void afterTextChanged(Editable ed) {
                if (!addPw.getText().toString().equals(ed.toString())) addPw.setText(ed.toString());
            }
        });
        // Password box with a line-art copy button on the same row,
        // right-aligned; tapping copies this password (auto-clear).
        LinearLayout addPwRow = new LinearLayout(this);
        LinearLayout.LayoutParams addPwRowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        addPwRowLp.bottomMargin = dp(10); addPwRow.setLayoutParams(addPwRowLp);
        addPwRow.setOrientation(LinearLayout.HORIZONTAL);
        addPwRow.setGravity(Gravity.CENTER_VERTICAL);
        addPwRow.setBaselineAligned(false);
        addPwRow.setClipChildren(false); addPwRow.setClipToPadding(false);
        LinearLayout.LayoutParams addPwLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        addPw.setLayoutParams(addPwLp); addPw.setMinWidth(0);
        ImageButton addPwCopy = iconButton("ic_copy", "复制密码", false, false, 36);
        LinearLayout.LayoutParams addPwCopyLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        addPwCopyLp.leftMargin = dp(6); addPwCopy.setLayoutParams(addPwCopyLp);
        addPwCopy.setOnClickListener(v ->
            copyWithAutoClear(addPw.getText().toString(), "密码"));
        addPwRow.addView(addPw); addPwRow.addView(addPwCopy);
        addCard.addView(addTitle); addCard.addView(addUrl); addCard.addView(addUser);
        addCard.addView(addCat); addCard.addView(addPwRow);
        TextView addErr = text("", 14, DANGER, false);
        addCard.addView(addErr);
        Button addSave = button("保存为新条目", true);
        addSave.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        addSave.setOnClickListener(v -> {
            Core.UpsertResult up = Core.quickAddEntryResult(data,
                addTitle.getText().toString(), addUser.getText().toString(),
                addPw.getText().toString(), addUrl.getText().toString(),
                addCat.getText().toString());
            if (up == null) { addErr.setText("标题和密码必填"); return; }
            saveNewEntryAndUpload(up.entry);
            toast(up.passwordReplaced
                ? "已更新已有条目「" + up.entry.title + "」的密码"
                    + (data.nextcloud.enabled ? "，正在上传到云端…" : "")
                : up.accountAdded
                    ? "已合并到已有条目「" + up.entry.title + "」（新增账号组）"
                        + (data.nextcloud.enabled ? "，正在上传到云端…" : "")
                    : data.nextcloud.enabled
                        ? "已保存「" + up.entry.title + "」，正在上传到云端…"
                        : "已保存「" + up.entry.title + "」");
            currentTab = "vault"; showMain();
        });
        addCard.addView(addSave);
        addSlot.addView(addCard);
        return scroll(col);
    }
    private CheckBox genCheck(String label, String key, boolean def) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label); cb.setTextSize(16);
        cb.setChecked(prefs().getBoolean(key, def));
        cb.setOnCheckedChangeListener((b, checked) -> prefs().edit().putBoolean(key, checked).apply());
        return cb;
    }

    /** Collapsible settings section: no chevron button; tapping the title
     *  row itself expands/collapses. Collapsed shows only the title row.
     *  State persisted per section. */
    private LinearLayout sectionBody(LinearLayout col, String title, String key,
                                     boolean defaultExpanded, int topMarginDp) {
        LinearLayout outer = column(18);
        outer.setBackground(round(CARD, 16, LINE));
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        olp.topMargin = dp(topMarginDp); olp.bottomMargin = dp(14); outer.setLayoutParams(olp);
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, dp(6), 0, dp(6));
        TextView t = text(title, 18, INK, true);
        t.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(t);
        outer.addView(header);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        boolean[] expanded = {prefs().getBoolean("section_" + key, defaultExpanded)};
        body.setVisibility(expanded[0] ? View.VISIBLE : View.GONE);
        outer.addView(body);
        header.setContentDescription(title + (expanded[0] ? "，点按收起" : "，点按展开"));
        header.setOnClickListener(v -> {
            expanded[0] = !expanded[0];
            body.setVisibility(expanded[0] ? View.VISIBLE : View.GONE);
            header.setContentDescription(title + (expanded[0] ? "，点按收起" : "，点按展开"));
            prefs().edit().putBoolean("section_" + key, expanded[0]).apply();
        });
        col.addView(outer);
        return body;
    }

    /** Settings tab pane card: same white card as sectionBody but
     *  no collapsible header -- the tab row above identifies it. */
    private LinearLayout settingsCard(LinearLayout parent) {
        LinearLayout outer = column(18);
        outer.setBackground(round(CARD, 16, LINE));
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        olp.bottomMargin = dp(14); outer.setLayoutParams(olp);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        outer.addView(body);
        parent.addView(outer);
        return body;
    }
    /** One row of distinct tab cards (同步设置/安全/加密备份/解码):
     *  selected card is accent-filled, the rest white with border;
     *  only the selected pane shows. Panes are built once, so
     *  typed input survives switching. */
    private void styleSettingsTabs(Button[] btns, LinearLayout[] panes, int selected) {
        for (int i = 0; i < btns.length; i++) {
            boolean sel = i == selected;
            btns[i].setBackground(round(sel ? ACCENT : CARD, 12, sel ? 0 : LINE));
            btns[i].setTextColor(sel ? Color.WHITE : INK);
            btns[i].setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            btns[i].setContentDescription(btns[i].getText() + (sel ? "，已选中" : "，点按切换"));
            panes[i].setVisibility(sel ? View.VISIBLE : View.GONE);
        }
    }

    /** Android 13+: ask system to add our QS tile; older: manual instructions. */
    private void requestAddTile() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                android.app.StatusBarManager sbm =
                    (android.app.StatusBarManager) getSystemService(STATUS_BAR_SERVICE);
                sbm.requestAddTileService(VaultTileService.component(this),
                    "SevenfVault",
                    android.graphics.drawable.Icon.createWithResource(this,
                        getResources().getIdentifier("ic_tile_app", "drawable", getPackageName())),
                    Runnable::run,
                    result -> handler.post(() -> toast(
                        result == android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
                            ? "磁贴已在控制中心"
                            : result == android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED
                            ? "已添加，下拉控制中心就能看到"
                            : "未添加，可下拉控制中心点编辑手动添加 SevenfVault")));
                return;
            } catch (Exception ignored) { /* fall through to instructions */ }
        }
        info("添加快速入口", "下拉状态栏打开控制中心，点编辑（铅笔图标），"
            + "找到 SevenfVault 磁贴，拖到常用区即可。之后下拉一点就打开。");
    }

    // ---------- settings / sync page ----------
    private View settingsPage() {
        LinearLayout col = column(18);
        col.addView(text("同步与设置", 24, INK, true));
        // Sub-pages as one row of tab cards at the top (3.9.8,
        // Windows parity): 同步设置 / 安全 / 加密备份 / 解码.
        String[][] settingsTabs = {{"nextcloud", "同步设置"}, {"security", "安全"},
            {"backup", "加密备份"}, {"decode", "解码"}};
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tabRowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabRowLp.topMargin = dp(16); tabRowLp.bottomMargin = dp(14);
        tabRow.setLayoutParams(tabRowLp);
        LinearLayout panes = new LinearLayout(this);
        panes.setOrientation(LinearLayout.VERTICAL);
        Button[] tabBtns = new Button[settingsTabs.length];
        LinearLayout[] paneViews = new LinearLayout[settingsTabs.length];
        int initialTab = 0;
        String savedTab = prefs().getString("settings_tab", "nextcloud");
        for (int i = 0; i < settingsTabs.length; i++) {
            if (settingsTabs[i][0].equals(savedTab)) initialTab = i;
            paneViews[i] = new LinearLayout(this);
            paneViews[i].setOrientation(LinearLayout.VERTICAL);
            panes.addView(paneViews[i]);
            Button b = button(settingsTabs[i][1], false);
            b.setTextSize(14);
            b.setSingleLine(true);
            b.setMinWidth(0);
            b.setPadding(dp(2), dp(10), dp(2), dp(10));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, dp(48), 1f);
            if (i > 0) blp.leftMargin = dp(6);
            b.setLayoutParams(blp);
            final int idx = i;
            b.setOnClickListener(v -> {
                prefs().edit().putString("settings_tab", settingsTabs[idx][0]).apply();
                styleSettingsTabs(tabBtns, paneViews, idx);
            });
            tabBtns[i] = b;
            tabRow.addView(b);
        }
        col.addView(tabRow);
        col.addView(panes);
        // Nextcloud sync pane
        LinearLayout ncCard = settingsCard(paneViews[0]);
        TextView ncHint = text("与桌面版条目级同步：每条条目单独加密上传，改一条只传一条；删除会同步到其他设备。同步配置只保存在本地加密保险库内，不上传云端。", 13, SUB, false);
        ncHint.setPadding(0, dp(4), 0, dp(14)); ncCard.addView(ncHint);
        Core.NextcloudConfig cfg = data.nextcloud;
        cfg.normalize(); // legacy MalanVault/ or SevenfVault/ shown corrected
        CheckBox enabled = new CheckBox(this);
        enabled.setText("启用同步"); enabled.setTextSize(16); enabled.setChecked(cfg.enabled);
        ncCard.addView(enabled);
        EditText server = input("服务器地址，如 https://cloud.example.com", false); server.setText(cfg.serverUrl);
        EditText user = input("Nextcloud 用户名", false); user.setText(cfg.username);
        EditText appPw = input("应用密码（在 Nextcloud 安全设置里创建）", true); appPw.setText(cfg.appPassword);
        EditText path = input("远程路径", false); path.setText(cfg.remotePath);
        EditText interval = input("自动同步间隔（分钟）", false);
        interval.setInputType(InputType.TYPE_CLASS_NUMBER);
        interval.setText(String.valueOf(cfg.intervalMinutes));
        CheckBox auto = new CheckBox(this);
        auto.setText("自动同步（解锁、保存、定时）"); auto.setTextSize(16); auto.setChecked(cfg.autoSync);
        ncCard.addView(server); ncCard.addView(user); ncCard.addView(appPw);
        ncCard.addView(path); ncCard.addView(interval); ncCard.addView(auto);
        syncStatusView = text(syncStatusText(), 14, SUB, false);
        syncStatusView.setPadding(0, dp(10), 0, dp(12));
        ncCard.addView(syncStatusView);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button saveCfg = button("保存配置", true);
        saveCfg.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        saveCfg.setOnClickListener(v -> {
            String oldServer = cfg.serverUrl, oldUser = cfg.username,
                oldPath = cfg.remotePath;
            cfg.enabled = enabled.isChecked();
            cfg.serverUrl = server.getText().toString().trim();
            cfg.username = user.getText().toString().trim();
            cfg.appPassword = appPw.getText().toString();
            cfg.remotePath = Core.NextcloudConfig.normalizeRemotePath(
                path.getText().toString());
            path.setText(cfg.remotePath); // show the corrected path back
            cfg.autoSync = auto.isChecked();
            try { cfg.intervalMinutes = Math.max(1, Math.min(1440, Integer.parseInt(interval.getText().toString()))); }
            catch (Exception e) { cfg.intervalMinutes = 5; }
            // New server/account/path: remote directories must be
            // re-ensured on the next sync (dirsEnsured is per-target).
            if (!oldServer.equals(cfg.serverUrl) || !oldUser.equals(cfg.username)
                    || !oldPath.equals(cfg.remotePath)) {
                syncState.dirsEnsured = false;
                saveSyncState();
            }
            scheduleAutoSync();
            toast("配置已保存（加密存储在保险库内）");
            saveVaultAsync(() -> { if (cfg.enabled) syncNow(false); });
        });
        row.addView(saveCfg);
        ncCard.addView(row);

        // security pane
        LinearLayout secCard = settingsCard(paneViews[1]);
        TextView sessionHint = text("解锁规则：只有手机锁屏后再进入才需要指纹/主密码验证；"
            + "没锁屏时切后台再回来、放着不用，都不需要重新验证。"
            + "想立刻上锁用下方「立即锁定」。注意：App 被系统杀掉后重新打开也需要验证一次。", 13, SUB, false);
        sessionHint.setPadding(0, dp(4), 0, dp(12));
        secCard.addView(sessionHint);
        CheckBox quickBox = new CheckBox(this);
        quickBox.setText("指纹 / 锁屏解锁（主密码加密保存在本机）");
        quickBox.setTextSize(16);
        quickBox.setChecked(QuickUnlock.hasSaved(this));
        quickBox.setOnCheckedChangeListener((b, checked) -> {
            if (checked) {
                if (!QuickUnlock.hasSaved(this)) enableQuickUnlock(() ->
                    quickBox.setChecked(QuickUnlock.hasSaved(this)));
            } else {
                QuickUnlock.clear(this);
                toast("已关闭快速解锁并清除保存凭据");
            }
        });
        secCard.addView(quickBox);
        TextView quickHint = text(QuickUnlock.authAvailable(this)
                ? "开启后，手机锁屏后再进入验证指纹/锁屏即可；主密码仍是保险库钥匙，同步和桌面版互通不变。"
                : "手机未设置指纹或锁屏密码，快速解锁暂不可用。", 13, SUB, false);
        quickHint.setPadding(0, dp(4), 0, dp(8));
        secCard.addView(quickHint);
        Button clearQuick = dangerButton("清除已保存的快速解锁凭据");
        applyLineIcon(clearQuick, "ic_delete", DANGER);
        // Full width like 添加到下拉控制中心 / 立即锁定 below, so the
        // stacked security buttons align uniformly (icon+text centered).
        clearQuick.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        clearQuick.setOnClickListener(v -> confirm("清除凭据",
                "清除后下次必须输入主密码解锁，保险库本身不受影响。确定？", () -> {
                    QuickUnlock.clear(this);
                    quickBox.setChecked(false);
                    toast("已清除");
                }));
        secCard.addView(clearQuick);
        Button addTile = iconTextButton("添加到下拉控制中心", false, "ic_folder");
        LinearLayout.LayoutParams atlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        atlp.topMargin = dp(12); addTile.setLayoutParams(atlp);
        addTile.setOnClickListener(v -> requestAddTile());
        secCard.addView(addTile);
        TextView tileHint = text("状态栏下拉的快速入口：应用图标磁贴，解锁时点亮、锁定（退出）时熄灭，点开直接解锁/打开保险库。"
            + "也可以下拉控制中心点编辑，把 SevenfVault 磁贴拖到常用区。", 13, SUB, false);
        tileHint.setPadding(0, dp(6), 0, dp(4));
        secCard.addView(tileHint);
        Button lockNow = iconTextButton("立即锁定", false, "ic_lock");
        LinearLayout.LayoutParams lnlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        lnlp.topMargin = dp(12); lockNow.setLayoutParams(lnlp);
        lockNow.setOnClickListener(v -> lock());
        secCard.addView(lockNow);

        // backup pane
        LinearLayout bkCard = settingsCard(paneViews[2]);
        TextView bkHint = text("备份文件本身加密，没有主密码打不开，可与桌面版互通。", 13, SUB, false);
        bkHint.setPadding(0, dp(4), 0, dp(14)); bkCard.addView(bkHint);
        LinearLayout bkRow = new LinearLayout(this);
        bkRow.setOrientation(LinearLayout.HORIZONTAL);
        Button exportBtn = iconTextButton("导出备份", false, "ic_download");
        exportBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1f));
        exportBtn.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.setType("application/octet-stream");
            intent.putExtra(Intent.EXTRA_TITLE,
                "vault-backup-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(new Date()) + ".mvlt");
            startActivityForResult(intent, REQ_EXPORT);
        });
        bkRow.addView(exportBtn);
        Button importBtn = iconTextButton("导入备份", false, "ic_folder");
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        ilp.leftMargin = dp(8); importBtn.setLayoutParams(ilp);
        importBtn.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_IMPORT);
        });
        bkRow.addView(importBtn);
        bkCard.addView(bkRow);

        // decode pane
        LinearLayout dcCard = settingsCard(paneViews[3]);
        TextView dcHint = text("选择从 Nextcloud 下载的保险库文件（旧单文件 vault.mvlt、单个条目/TOTP 文件或删除标记文件都可以），输入它的主密码，解码查看明文。不会覆盖当前保险库。", 13, SUB, false);
        dcHint.setPadding(0, dp(4), 0, dp(14)); dcCard.addView(dcHint);
        Button openDecode = iconTextButton("打开解码", true, "ic_unlock");
        openDecode.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        openDecode.setOnClickListener(v -> showDecode());
        dcCard.addView(openDecode);

        styleSettingsTabs(tabBtns, paneViews, initialTab);
        TextView about = text("SevenfVault Android " + appVersionName() + " · 发布者 Muse\n保险库格式与 Windows 版一致，条目级同步互通。", 13, SUB, false);
        about.setPadding(dp(4), dp(18), dp(4), dp(24));
        col.addView(about);
        return scroll(col);
    }

    // ---------- decode cloud vault file to plaintext ----------
    private void showDecode() {
        screen = NavPolicy.Screen.DECODE;
        LinearLayout col = column(18);
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        Button back = symbolButton("‹", "返回", false);
        back.setOnClickListener(v -> handleBack());
        header.addView(back);
        TextView t = text("解码云端文件", 20, INK, true);
        t.setPadding(dp(12), 0, 0, 0);
        header.addView(t);
        col.addView(header);
        TextView hint = text("选择从 Nextcloud 下载的保险库文件（旧单文件、单个条目/TOTP 文件或删除标记文件都可以），输入它的主密码解码为明文。解码不会覆盖当前保险库；明文含密码，注意保管。", 13, SUB, false);
        hint.setPadding(0, dp(10), 0, dp(16)); col.addView(hint);

        Button pick = iconTextButton(decodeBytes == null ? "选择保险库文件" : "重新选择文件", false, "ic_folder");
        pick.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        pick.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_DECODE_PICK);
        });
        col.addView(pick);
        TextView fileLabel = text(decodeBytes == null ? "尚未选择文件" : "已选：" + decodeFileLabel, 14, SUB, false);
        fileLabel.setPadding(0, dp(8), 0, dp(12)); col.addView(fileLabel);

        EditText pw = input("该文件的主密码", true);
        col.addView(pw);
        TextView status = text("", 14, DANGER, false);
        status.setPadding(0, 0, 0, dp(10)); col.addView(status);
        Button decodeBtn = iconTextButton("解码", true, "ic_unlock");
        decodeBtn.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        decodeBtn.setOnClickListener(v -> {
            if (decodeBytes == null) { status.setText("先选择保险库文件"); return; }
            String p = pw.getText().toString();
            if (p.isEmpty()) { status.setText("输入该文件的主密码"); return; }
            status.setTextColor(SUB); status.setText("解码中…"); decodeBtn.setEnabled(false);
            byte[] bytes = decodeBytes;
            io.execute(() -> {
                try {
                    Core.VaultData d = Core.decryptVault(bytes, p.toCharArray());
                    String json = Core.decodeToPlaintextJson(bytes, p.toCharArray());
                    handler.post(() -> {
                        decodeData = d; decodePlainJson = json; decodeMaster = p.toCharArray();
                        showDecode();
                    });
                } catch (Core.WrongPasswordException e) {
                    handler.post(() -> {
                        status.setTextColor(DANGER);
                        status.setText("主密码错误，无法解码这个文件");
                        decodeBtn.setEnabled(true);
                    });
                } catch (Exception e) {
                    handler.post(() -> {
                        status.setTextColor(DANGER);
                        status.setText("解码失败：" + e.getMessage());
                        decodeBtn.setEnabled(true);
                    });
                }
            });
        });
        col.addView(decodeBtn);

        if (decodeData != null && decodePlainJson != null) {
            LinearLayout card = column(18);
            card.setBackground(round(CARD, 16, LINE));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.topMargin = dp(16); card.setLayoutParams(clp);
            card.addView(text("明文条目", 18, INK, true));
            TextView entries = text(Core.plaintextEntriesText(decodeData), 15, INK, false);
            entries.setTextIsSelectable(true);
            entries.setPadding(0, dp(8), 0, dp(8));
            card.addView(entries);
            card.addView(text("明文 JSON", 18, INK, true));
            TextView jsonView = text(decodePlainJson, 12, SUB, false);
            jsonView.setTypeface(Typeface.MONOSPACE);
            jsonView.setTextIsSelectable(true);
            jsonView.setPadding(0, dp(8), 0, dp(8));
            card.addView(jsonView);
            col.addView(card);

            Button copyJson = iconTextButton("复制明文 JSON", false, "ic_copy");
            LinearLayout.LayoutParams cpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
            cpLp.topMargin = dp(14); copyJson.setLayoutParams(cpLp);
            copyJson.setOnClickListener(v -> copyWithAutoClear(decodePlainJson, "明文 JSON"));
            col.addView(copyJson);

            Button exportPlain = dangerButton("导出明文文件");
            applyLineIcon(exportPlain, "ic_download", DANGER);
            LinearLayout.LayoutParams exLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
            exLp.topMargin = dp(10); exportPlain.setLayoutParams(exLp);
            exportPlain.setOnClickListener(v -> confirm("导出明文风险",
                "导出的文件是明文，包含全部账号密码和 Nextcloud 应用密码，任何拿到文件的人都能直接看。"
                + "请只存放在安全位置，用完删除。确定导出？", () -> {
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.setType("application/json");
                    intent.putExtra(Intent.EXTRA_TITLE,
                        "vault-plaintext-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(new Date()) + ".json");
                    startActivityForResult(intent, REQ_DECODE_EXPORT);
                }));
            col.addView(exportPlain);

            boolean singleEntry = decodeData != null
                && ("entry".equals(decodeData.kind) || "totp".equals(decodeData.kind));
            boolean tombstone = decodeData != null
                && ("tombstone".equals(decodeData.kind)
                    || "totp-tombstone".equals(decodeData.kind));
            Button importDecoded = iconTextButton(
                singleEntry ? "导入当前这条" : "导入为当前保险库", false, "ic_download");
            LinearLayout.LayoutParams imLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
            imLp.topMargin = dp(10); importDecoded.setLayoutParams(imLp);
            importDecoded.setOnClickListener(v -> {
                if (tombstone) {
                    info("不能导入", "这是删除标记（墓碑）文件，不含账号密码，只能查看，不能导入。");
                    return;
                }
                if (singleEntry) {
                    if (data == null || master == null) {
                        info("不能导入", "保险库已锁定，先解锁再导入这一条。");
                        return;
                    }
                    String title = !decodeData.entries.isEmpty()
                        ? decodeData.entries.get(0).title
                        : decodeData.totps != null && !decodeData.totps.isEmpty()
                            ? decodeData.totps.get(0).name : "";
                    confirm("导入当前这条",
                        "把「" + title + "」合并进当前保险库，不覆盖整库。"
                        + "同条目已存在时保留较新版本。确定？", () -> {
                            Core.ImportEntryResult r =
                                Core.importDecodedEntry(data, decodeData);
                            if ("rejected".equals(r.outcome)) {
                                info("不能导入", r.message);
                                return;
                            }
                            if ("kept-local".equals(r.outcome)) {
                                info("未导入", r.message);
                                return;
                            }
                            // Resurrecting a deleted entry/record: drop its
                            // tombstone markers so sync does not delete it again.
                            if (r.entry != null) {
                                syncState.knownTombstones.remove(r.entry.id);
                                syncState.pendingDeletions.remove(r.entry.id);
                            }
                            if (r.record != null) {
                                syncState.knownTotpTombstones.remove(r.record.id);
                                syncState.pendingTotpDeletions.remove(r.record.id);
                            }
                            toast(r.message);
                            saveImportedAndUpload(r.entry, r.record);
                            currentTab = r.entry != null ? "vault" : "totp";
                            showMain();
                        });
                    return;
                }
                confirm("导入为当前保险库",
                "这会用解码的文件替换当前保险库，并改用该文件的主密码。确定？", () ->
                io.execute(() -> {
                    try {
                        Core.migrateTotpRecords(decodeData);
                        writeFile(vaultFile(),
                            Core.encryptVault(decodeData, decodeMaster));
                        syncState = new Core.SyncState();
                        saveSyncState();
                        handler.post(() -> {
                            data = decodeData; master = decodeMaster.clone();
                            toast("已导入");
                            currentTab = "vault"; showMain();
                        });
                    } catch (Exception e) {
                        handler.post(() -> info("导入失败", String.valueOf(e.getMessage())));
                    }
                }));
            });
            col.addView(importDecoded);
        }
        setScreen(scroll(col));
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent intent) {
        super.onActivityResult(requestCode, resultCode, intent);
        if (resultCode != RESULT_OK || intent == null || intent.getData() == null) return;
        Uri uri = intent.getData();
        if (requestCode == REQ_TOTP_GALLERY) {
            io.execute(() -> {
                try {
                    String content = decodeQrFromImage(uri);
                    handler.post(() -> {
                        if (content == null) {
                            info("没识别出二维码",
                                "这张图里没找到二维码。换一张清晰的截图重试，或手动粘贴密钥。");
                            currentTab = "totp"; totpAddExpanded = true; showMain();
                        } else {
                            applyScannedTotp(content);
                        }
                    });
                } catch (Exception e) {
                    handler.post(() -> info("读取图片失败",
                        String.valueOf(e.getMessage()) + "。可手动粘贴密钥。"));
                }
            });
            return;
        }
        if (requestCode == REQ_DECODE_PICK) {
            io.execute(() -> {
                try {
                    byte[] bytes;
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192]; int n;
                        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                        bytes = bos.toByteArray();
                    }
                    String label = uri.getLastPathSegment();
                    handler.post(() -> {
                        decodeBytes = bytes;
                        decodeFileLabel = label == null ? "vault.mvlt" : label;
                        decodeData = null; decodePlainJson = null;
                        showDecode();
                    });
                } catch (Exception e) {
                    handler.post(() -> info("读取失败", String.valueOf(e.getMessage())));
                }
            });
            return;
        }
        if (requestCode == REQ_DECODE_EXPORT) {
            if (decodePlainJson == null) { toast("先解码再导出"); return; }
            String json = decodePlainJson;
            io.execute(() -> {
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    out.write(json.getBytes(StandardCharsets.UTF_8));
                    handler.post(() -> toast("明文已导出，注意保管，用完删除"));
                } catch (Exception e) {
                    handler.post(() -> info("导出失败", String.valueOf(e.getMessage())));
                }
            });
            return;
        }
        if (data == null || master == null) { toast("保险库已锁定，请解锁后重试"); return; }
        if (requestCode == REQ_EXPORT) {
            io.execute(() -> {
                try {
                    byte[] bytes = Core.encryptVault(data, master);
                    try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                        out.write(bytes);
                    }
                    handler.post(() -> toast("备份已导出"));
                } catch (Exception e) {
                    handler.post(() -> info("导出失败", String.valueOf(e.getMessage())));
                }
            });
        } else if (requestCode == REQ_IMPORT) {
            confirm("导入备份", "导入会替换当前保险库（主密码须与备份一致）。确定继续？", () ->
                io.execute(() -> {
                    try {
                        byte[] bytes;
                        try (InputStream in = getContentResolver().openInputStream(uri)) {
                            ByteArrayOutputStream bos = new ByteArrayOutputStream();
                            byte[] buf = new byte[8192]; int n;
                            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                            bytes = bos.toByteArray();
                        }
                        Core.VaultData imported = Core.decryptVault(bytes, master);
                        Core.migrateTotpRecords(imported);
                        writeFile(vaultFile(), Core.encryptVault(imported, master));
                        syncState = new Core.SyncState();
                        saveSyncState();
                        handler.post(() -> {
                            data = imported;
                            showMain();
                            info("导入完成", "备份已导入并解锁。");
                        });
                    } catch (Core.WrongPasswordException e) {
                        handler.post(() -> info("导入失败", "备份的主密码与当前主密码不同，无法导入。"));
                    } catch (Exception e) {
                        handler.post(() -> info("导入失败", String.valueOf(e.getMessage())));
                    }
                }));
        }
    }

    // ---------- persistence + sync ----------
    private byte[] readFile(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }
    private void writeFile(File f, byte[] bytes) throws IOException {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) { out.write(bytes); }
        if (!tmp.renameTo(f)) {
            try (OutputStream out = new FileOutputStream(f)) { out.write(bytes); }
            tmp.delete();
        }
    }
    private void saveVaultAsync(Runnable after) {
        if (data == null) return;
        data.updatedAt = Core.nowIso();
        // Deep clone: encrypting the live object on the io thread can
        // capture a half-edited vault or be overwritten by a sync
        // result landing mid-encrypt.
        Core.VaultData snapshot = Core.cloneVault(data);
        char[] pw = master.clone();
        io.execute(() -> {
            try { writeFile(vaultFile(), Core.encryptVault(snapshot, pw)); }
            catch (Exception e) { handler.post(() -> toast("保存失败：" + e.getMessage())); }
            if (after != null) handler.post(after);
        });
    }
    private void saveAndMaybeSync() {
        saveVaultAsync(() -> {
            if (data != null && data.nextcloud.enabled && data.nextcloud.autoSync) syncNow(true);
        });
    }
    /** New entry: queue it and upload immediately (no manual 立即同步,
     *  regardless of the auto-sync interval toggle). Offline failures stay
     *  in pendingUploads and retry on unlock / next sync. */
    private void saveNewEntryAndUpload(Core.Entry e) {
        syncState.pendingUploads.put(e.id, Core.nowIso());
        saveSyncState();
        saveVaultAsync(() -> {
            if (data != null && data.nextcloud.enabled) {
                startBackgroundUploadIfPending();
                syncNow(true, true);
            }
        });
    }
    /** Edited existing entry: NO immediate upload. The change enters
     *  the pending-sync queue (persisted, shown as 待同步) and goes up
     *  on manual 立即同步 or the background policy (auto-sync interval
     *  / pending retry / next unlock). The queue entry also makes the
     *  next sync treat this local version as explicit user intent. */
    private void saveEditedEntryPending(Core.Entry e) {
        syncState.pendingUploads.put(e.id, Core.nowIso());
        saveSyncState();
        saveVaultAsync(() -> {
            refreshSyncLabel();
            scheduleAutoSync();
        });
    }
    /** New TOTP record: same immediate-upload queue as new entries. */
    private void saveNewTotpAndUpload(Core.TotpRecord r) {
        syncState.pendingTotpUploads.put(r.id, Core.nowIso());
        saveSyncState();
        saveVaultAsync(() -> {
            if (data != null && data.nextcloud.enabled) {
                startBackgroundUploadIfPending();
                syncNow(true, true);
            }
        });
    }
    /** Imported entry and/or TOTP record: queue both, upload once. */
    private void saveImportedAndUpload(Core.Entry e, Core.TotpRecord r) {
        if (e != null) syncState.pendingUploads.put(e.id, Core.nowIso());
        if (r != null) syncState.pendingTotpUploads.put(r.id, Core.nowIso());
        saveSyncState();
        saveVaultAsync(() -> {
            if (data != null && data.nextcloud.enabled) {
                startBackgroundUploadIfPending();
                syncNow(true, true);
            }
        });
    }
    /** Any offline queue (entry/TOTP uploads or deletions) non-empty. */
    private boolean anyPendingQueues() {
        return !syncState.pendingUploads.isEmpty()
            || !syncState.pendingDeletions.isEmpty()
            || !syncState.pendingTotpUploads.isEmpty()
            || !syncState.pendingTotpDeletions.isEmpty();
    }
    /** Gallery image -> QR text (downscaled first), null if none. */
    private String decodeQrFromImage(Uri uri) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        int sample = 1;
        while (bounds.outWidth / (sample * 2) >= 800
                && bounds.outHeight / (sample * 2) >= 800) sample *= 2;
        opts.inSampleSize = sample;
        Bitmap bitmap;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            bitmap = BitmapFactory.decodeStream(in, null, opts);
        }
        if (bitmap == null) return null;
        try {
            int w = bitmap.getWidth(), h = bitmap.getHeight();
            int[] pixels = new int[w * h];
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
            return QrDecode.decodePixels(pixels, w, h);
        } finally {
            bitmap.recycle();
        }
    }

    private String syncStatusText() {
        if (data == null || !data.nextcloud.enabled) return "Nextcloud 同步未启用";
        String when = syncState.lastSyncAtMillis > 0
            ? " · " + new SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new Date(syncState.lastSyncAtMillis))
            : "";
        int pendingCount = syncState.pendingUploads.size()
            + syncState.pendingTotpUploads.size();
        String pending = pendingCount == 0 ? ""
            : " · 待同步 " + pendingCount + " 条（点右上角同步图标上传）";
        String bg = prefs().getString("bgUploadStatus", "");
        return "同步：" + syncState.lastStatus + when + pending
            + (bg == null || bg.isEmpty() ? "" : " · " + bg);
    }
    private void refreshSyncLabel() {
        if (syncStatusView != null) syncStatusView.setText(syncStatusText());
    }
    private void loadSyncState() {
        SharedPreferences p = prefs();
        String json = p.getString("syncStateJson", "");
        if (json != null && !json.isEmpty()) {
            syncState = Core.syncStateFromJson(json);
            return;
        }
        // Legacy keys from single-file sync versions.
        syncState.lastSyncedHash = p.getString("syncHash", "");
        syncState.lastEtag = p.getString("syncEtag", "");
        syncState.lastStatus = p.getString("syncStatus", "从未同步");
        syncState.lastSyncAtMillis = p.getLong("syncAt", 0);
    }
    private void saveSyncState() {
        prefs().edit()
            .putString("syncStateJson", Core.syncStateToJson(syncState))
            // Legacy keys kept for compatibility/downgrade.
            .putString("syncHash", syncState.lastSyncedHash)
            .putString("syncEtag", syncState.lastEtag)
            .putString("syncStatus", syncState.lastStatus)
            .putLong("syncAt", syncState.lastSyncAtMillis)
            .apply();
    }

    /** Keep pending uploads going after leaving the app: a foreground
     *  service holds the process (and unlocked session) alive until the
     *  queue drains or retries are exhausted. */
    private void startBackgroundUploadIfPending() {
        if (data == null || !data.nextcloud.enabled || !anyPendingQueues()) return;
        try {
            Intent i = new Intent(this, UploadService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Exception ignored) { /* queue persists; next unlock retries */ }
    }
    /** 立即同步 button state: while syncing the refresh icon spins
     *  and the button is disabled (no repeat taps); on completion or
     *  failure the icon stops upright and the button re-enables.
     *  Safe to call when the vault page is not showing. */
    private void applySyncButtonState() {
        if (syncButton == null) return;
        syncButton.setEnabled(!syncing);
        if (syncIcon != null) syncIcon.setAlpha(syncing ? 0.65f : 1f);
        if (syncing) startSyncSpin(); else stopSyncSpin();
    }
    private void startSyncSpin() {
        if (syncIcon == null) return;
        if (syncSpinAnimator != null && syncSpinAnimator.isRunning()) return;
        syncIcon.setRotation(0f);
        // Rotate ONLY the glyph; the button background is on the
        // container and stays still (3.9.9).
        ObjectAnimator animator = ObjectAnimator.ofFloat(syncIcon, "rotation", 0f, 360f);
        animator.setDuration(900);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        syncSpinAnimator = animator;
        animator.start();
    }
    private void stopSyncSpin() {
        if (syncSpinAnimator != null) {
            syncSpinAnimator.cancel();
            syncSpinAnimator = null;
        }
        // Restore the initial upright state when sync ends.
        if (syncIcon != null) syncIcon.setRotation(0f);
    }
    private void syncNow(boolean silent) { syncNow(silent, false); }
    private void syncNow(boolean silent, boolean newUpload) {
        if (data == null) return;
        if (syncing) { syncAgainRequested = true; return; }
        Core.NextcloudConfig cfg = data.nextcloud;
        if (!cfg.enabled) {
            if (!silent) info("同步未启用", "先在「同步设置」里配置 Nextcloud 并启用。");
            return;
        }
        syncing = true;
        publishTileState();
        handler.post(this::applySyncButtonState);
        syncState.lastStatus = "同步中…"; refreshSyncLabel();
        // Deep-clone snapshot: syncing the live object let a sync that
        // started before an edit finish afterwards and overwrite the
        // edit (memory + disk + state hashes), so the new password
        // never uploaded. The clone is also the base for re-applying
        // edits made while this sync was in flight.
        Core.VaultData snapshot = Core.cloneVault(data);
        char[] pw = master.clone();
        io.execute(() -> {
            try {
                Core.EntrySyncResult result = Core.syncEntries(
                    snapshot.nextcloud, snapshot, pw, syncState,
                    new Core.WebDavTransport());
                writeFile(vaultFile(), Core.encryptVault(result.data, pw));
                saveSyncState();
                handler.post(() -> {
                    if (data == null) return; // locked mid-sync: stay locked
                    // Edits made during the sync win over the result
                    // and go back into the pending-sync queue.
                    java.util.Set<String> chE = new java.util.HashSet<>();
                    java.util.Set<String> delE = new java.util.HashSet<>();
                    java.util.Set<String> chT = new java.util.HashSet<>();
                    java.util.Set<String> delT = new java.util.HashSet<>();
                    int concurrent = 0;
                    try {
                        concurrent = Core.reapplyConcurrentChanges(
                            snapshot, data, result.data, chE, delE, chT, delT);
                    } catch (Exception ignored) { /* keep sync result */ }
                    data = result.data;
                    if (concurrent > 0) {
                        String now = Core.nowIso();
                        for (String id : chE) syncState.pendingUploads.put(id, now);
                        for (String id : delE) syncState.pendingDeletions.put(id, now);
                        for (String id : chT) syncState.pendingTotpUploads.put(id, now);
                        for (String id : delT) syncState.pendingTotpDeletions.put(id, now);
                        saveSyncState();
                        saveVaultAsync(null);
                    }
                    refreshSyncLabel();
                    // Re-render the vault list so downloaded/deleted entries show.
                    // Other screens keep their place (settings may hold typed
                    // input); their sync label is refreshed above.
                    if (screen == NavPolicy.Screen.MAIN_VAULT) showMain();
                    else if (screen == NavPolicy.Screen.MAIN_TOTP
                            && (result.totpDownloaded > 0 || result.totpDeleted > 0))
                        showMain();
                    if (result.conflicts > 0) {
                        info("同步完成（有冲突）", result.message
                            + "\n双边都改过的条目已保留新版本，旧版本另存为「（冲突副本）」，请检查后处理。");
                    } else if (result.skipped > 0) {
                        info("同步完成（有跳过）", result.message);
                    } else if (concurrent > 0) {
                        toast("同步期间的修改已保留，待同步（点右上角同步图标上传）");
                    } else if (newUpload) {
                        toast("已上传到云端");
                    } else if (!silent) {
                        info("同步完成", result.message);
                    }
                });
            } catch (Exception e) {
                // Persist pendingDeletions/migrationPending recorded before the
                // failure so offline deletions/migration retry next time.
                syncState.lastStatus = "同步失败：" + e.getMessage();
                saveSyncState();
                handler.post(() -> {
                    refreshSyncLabel();
                    if (newUpload && anyPendingQueues())
                        toast("已保存，暂时上传失败，已进待同步队列，联网后自动补传");
                    else if (!silent) info("同步失败", e.getMessage() + "\n离线时可继续使用，下次自动重试。");
                });
            } finally {
                syncing = false;
                handler.post(() -> {
                    publishTileState();
                    if (syncAgainRequested && data != null) {
                        syncAgainRequested = false;
                        syncNow(true, newUpload);
                    }
                    if (!syncing) applySyncButtonState(); // stop spin, re-enable
                    scheduleAutoSync();
                    if (backgroundUploadDone != null) backgroundUploadDone.run();
                });
            }
        });
    }

}
