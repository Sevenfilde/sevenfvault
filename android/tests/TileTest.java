import com.muse.sevenfvault.TilePolicy;

public class TileTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }
    public static void main(String[] args) {
        check("locked tile inactive (grey circle)",
            TilePolicy.tileState(false, false) == TilePolicy.STATE_INACTIVE);
        check("unlocked tile active",
            TilePolicy.tileState(true, false) == TilePolicy.STATE_ACTIVE);
        check("syncing tile active even if locked flag stale",
            TilePolicy.tileState(false, true) == TilePolicy.STATE_ACTIVE);
        check("locked subtitle prompts unlock",
            TilePolicy.subtitle(false, false, "").contains("已锁定"));
        check("syncing subtitle wins",
            TilePolicy.subtitle(true, true, "已同步").contains("同步中"));
        check("unlocked subtitle shows sync status",
            TilePolicy.subtitle(true, false, "同步完成").contains("同步完成"));
        check("unlocked no-status subtitle",
            TilePolicy.subtitle(true, false, "从未同步").contains("已解锁"));
        check("null sync status safe",
            TilePolicy.subtitle(true, false, null).contains("已解锁"));
        // Exit/kill regression: persisted state must not light the tile
        // without a live unlocked session in this process.
        check("persisted unlocked + live session = lit",
            TilePolicy.effectiveUnlocked(true, true));
        check("persisted unlocked + dead session (killed) = dim",
            !TilePolicy.effectiveUnlocked(true, false));
        check("persisted locked + live session flag = dim",
            !TilePolicy.effectiveUnlocked(false, true));
        check("persisted syncing + dead session = not syncing",
            !TilePolicy.effectiveSyncing(true, false));
        check("persisted syncing + live session = syncing",
            TilePolicy.effectiveSyncing(true, true));
        check("killed mid-sync tile inactive",
            TilePolicy.tileState(
                TilePolicy.effectiveUnlocked(true, false),
                TilePolicy.effectiveSyncing(true, false))
                == TilePolicy.STATE_INACTIVE);
        // Simulate process lifecycle: unlock sets session, process death
        // resets it (fresh process static), tile must dim despite the
        // persisted boolean still reading true.
        TilePolicy.setSessionUnlocked(true);
        check("session flag set on unlock", TilePolicy.sessionUnlocked());
        check("lit while session alive",
            TilePolicy.tileState(
                TilePolicy.effectiveUnlocked(true, TilePolicy.sessionUnlocked()),
                false) == TilePolicy.STATE_ACTIVE);
        TilePolicy.setSessionUnlocked(false); // exit / lock / fresh process
        check("dim after exit or process rebuild",
            TilePolicy.tileState(
                TilePolicy.effectiveUnlocked(true, TilePolicy.sessionUnlocked()),
                TilePolicy.effectiveSyncing(true, TilePolicy.sessionUnlocked()))
                == TilePolicy.STATE_INACTIVE);
        check("subtitle locked after kill",
            TilePolicy.subtitle(
                TilePolicy.effectiveUnlocked(true, TilePolicy.sessionUnlocked()),
                false, "").contains("已锁定"));
        check("tile label", "SevenfVault".equals(TilePolicy.label()));
        check("tile click action opens app", "open".equals(TilePolicy.ACTION_OPEN));
        System.out.println("TileTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
