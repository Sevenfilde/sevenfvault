package com.muse.sevenfvault;

/** Pure decision logic for the Quick Settings tile (status-bar pull-down
 *  shortcut, Xiaomi control-center style circular tile). Kept Android-free
 *  so it is unit-testable. Tile state mirrors lock/sync state written by
 *  MainActivity into SharedPreferences. */
public final class TilePolicy {
    private TilePolicy() {}

    /** Clicking the tile always opens the app; if locked it lands on the
     *  unlock screen (fingerprint prompt), if unlocked on the vault. */
    public static final String ACTION_OPEN = "open";

    /** android.service.quicksettings.Tile state values. */
    public static final int STATE_UNAVAILABLE = 0;
    public static final int STATE_INACTIVE = 1;
    public static final int STATE_ACTIVE = 2;

    /** In-process session flag: true only while THIS process holds an
     *  unlocked vault. TileService runs in the app process, so after the
     *  user kills the app from recents the next tile bind creates a fresh
     *  process where this is false again, even though the persisted
     *  tileUnlocked boolean still says true. That stale persisted value
     *  was the bug: tile stayed lit after exit / kill. */
    private static volatile boolean sessionUnlocked = false;

    public static void setSessionUnlocked(boolean unlocked) {
        sessionUnlocked = unlocked;
    }

    public static boolean sessionUnlocked() { return sessionUnlocked; }

    /** Effective unlocked for tile display: persisted state counts only
     *  when the current process session is actually unlocked. */
    public static boolean effectiveUnlocked(boolean persistedUnlocked,
                                            boolean sessionUnlocked) {
        return persistedUnlocked && sessionUnlocked;
    }

    /** A persisted "syncing" flag from a killed process must not keep
     *  the tile lit either. */
    public static boolean effectiveSyncing(boolean persistedSyncing,
                                           boolean sessionUnlocked) {
        return persistedSyncing && sessionUnlocked;
    }

    public static int tileState(boolean unlocked, boolean syncing) {
        // Active (highlighted circle) while unlocked or syncing, inactive
        // (grey circle, like the reference screenshot) while locked.
        return (unlocked || syncing) ? STATE_ACTIVE : STATE_INACTIVE;
    }

    public static String subtitle(boolean unlocked, boolean syncing, String syncStatus) {
        if (syncing) return "同步中…";
        if (!unlocked) return "已锁定 · 点击解锁";
        if (syncStatus != null && !syncStatus.isEmpty() && !"从未同步".equals(syncStatus)) {
            return "已解锁 · " + syncStatus;
        }
        return "已解锁 · 点击打开";
    }

    public static String label() { return "SevenfVault"; }
}
