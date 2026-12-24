import com.muse.sevenfvault.Core;
import java.util.*;

public class SearchTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }
    static Core.Entry entry(String title, String user, String cat, boolean fav, String... tags) {
        Core.Entry e = new Core.Entry();
        e.title = title; e.username = user; e.category = cat; e.favorite = fav;
        e.tags.addAll(Arrays.asList(tags));
        Core.normalizeAccounts(e);
        return e;
    }
    public static void main(String[] args) {
        List<Core.Entry> all = Arrays.asList(
            entry("SevenfVault", "a@x.com", "", false),
            entry("163mail", "b@x.com", "", false),
            entry("Altare", "c@x.com", "", false),
            entry("Apple", "d@icloud.com", "", true, "重要"),
            entry("Baidu", "e@x.com", "工作", false),
            entry("Resend", "f@x.com", "", false));
        // The reported bug: Apple exists, searching Apple must find it.
        check("exact Apple", Core.filterEntries(all, "Apple", "全部", false).size() == 1);
        check("lower apple", Core.filterEntries(all, "apple", "全部", false).size() == 1);
        check("upper APPLE", Core.filterEntries(all, "APPLE", "全部", false).size() == 1);
        check("partial app", Core.filterEntries(all, "app", "全部", false).size() == 1);
        check("partial ppl", Core.filterEntries(all, "ppl", "全部", false).size() == 1);
        check("fullwidth Ａｐｐｌｅ", Core.filterEntries(all, "Ａｐｐｌｅ", "全部", false).size() == 1);
        check("trailing space", Core.filterEntries(all, " Apple ", "全部", false).size() == 1);
        check("zero-width in query", Core.filterEntries(all, "App\u200Ble", "全部", false).size() == 1);
        // Title only: username / tag / password / url never match.
        check("username no match", Core.filterEntries(all, "icloud", "全部", false).isEmpty());
        check("tag no match", Core.filterEntries(all, "重要", "全部", false).isEmpty());
        check("category+search hit", Core.filterEntries(all, "bai", "工作", false).size() == 1);
        check("category+search miss", Core.filterEntries(all, "apple", "工作", false).isEmpty());
        check("favorites+search", Core.filterEntries(all, "apple", "全部", true).size() == 1);
        check("empty query all", Core.filterEntries(all, "", "全部", false).size() == all.size());
        check("no match", Core.filterEntries(all, "zzzz", "全部", false).isEmpty());
        // multi-account usernames / passwords never match either
        Core.Entry multi = entry("Site", "first@x.com", "", false);
        multi.password = "hunter2secret";
        Core.Account second = new Core.Account();
        second.username = "SecondUser@x.com"; second.password = "x";
        multi.accounts.add(second);
        check("second account no match",
            Core.filterEntries(Arrays.asList(multi), "seconduser", "全部", false).isEmpty());
        check("password no match",
            Core.filterEntries(Arrays.asList(multi), "hunter2", "全部", false).isEmpty());
        check("title still matches",
            Core.filterEntries(Arrays.asList(multi), "site", "全部", false).size() == 1);
        System.out.println(passed + "/" + (passed + failed));
        if (failed > 0) System.exit(1);
    }
}
