package com.muse.sevenfvault;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Quick Settings tile: status-bar pull-down shortcut in the Xiaomi
 *  control-center style (system draws the circular background, icon is the
 *  app icon). Active/lit while unlocked, inactive/dim while locked.
 *  Click opens SevenfVault: locked -> unlock screen
 *  (fingerprint prompt), unlocked -> vault. State/subtitle follow the
 *  lock/sync state MainActivity records in SharedPreferences.
 *  User adds it via control-center edit (long-press a tile / edit button);
 *  Android 13+ can also be prompted from inside the app. */
public class VaultTileService extends TileService {

    public static ComponentName component(Context ctx) {
        return new ComponentName(ctx, VaultTileService.class);
    }

    /** Ask SystemUI to refresh the tile after lock/unlock/sync changes. */
    public static void requestRefresh(Context ctx) {
        try {
            TileService.requestListeningState(ctx, component(ctx));
        } catch (Exception ignored) {
            // Tile not added yet; nothing to refresh.
        }
    }

    @Override public void onTileAdded() { updateTile(); }
    @Override public void onStartListening() { updateTile(); }

    private void updateTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        SharedPreferences p = getSharedPreferences("sevenfvault", MODE_PRIVATE);
        boolean persistedUnlocked = p.getBoolean("tileUnlocked", false);
        boolean persistedSyncing = p.getBoolean("tileSyncing", false);
        // Persisted state alone is not enough: after exit or killing the
        // app from recents, the persisted booleans can still say
        // unlocked/syncing while no live session exists. Only light the
        // tile when this process actually holds an unlocked vault, and
        // self-heal the stale persisted values so they do not linger.
        boolean session = TilePolicy.sessionUnlocked();
        boolean unlocked = TilePolicy.effectiveUnlocked(persistedUnlocked, session);
        boolean syncing = TilePolicy.effectiveSyncing(persistedSyncing, session);
        if ((persistedUnlocked && !unlocked) || (persistedSyncing && !syncing)) {
            p.edit().putBoolean("tileUnlocked", unlocked)
                    .putBoolean("tileSyncing", syncing).apply();
        }
        String syncStatus = p.getString("syncStatus", "");
        tile.setLabel(TilePolicy.label());
        if (Build.VERSION.SDK_INT >= 29) {
            tile.setSubtitle(TilePolicy.subtitle(unlocked, syncing, syncStatus));
        }
        tile.setState(TilePolicy.tileState(unlocked, syncing));
        // App icon artwork (Muse holding a key) as a plain drawable.
        // The adaptive launcher icon (mipmap) cannot render in the QS
        // panel: MIUI showed it as a blue rounded square.
        int iconId = getResources().getIdentifier("ic_tile_app", "drawable", getPackageName());
        if (iconId != 0) tile.setIcon(Icon.createWithResource(this, iconId));
        tile.updateTile();
    }

    @Override public void onClick() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.putExtra("tile_action", TilePolicy.ACTION_OPEN);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (Build.VERSION.SDK_INT >= 34) {
            PendingIntent pi = PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            startActivityAndCollapse(pi);
        } else {
            // Pre-Android-14 path; unlock device first if needed.
            unlockAndRun(() -> startActivityAndCollapse(intent));
        }
        updateTile();
    }
}
