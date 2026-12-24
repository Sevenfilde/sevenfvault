import com.muse.sevenfvault.Core;
import java.util.*;

/** Category (folder) editing tests. Fake data only. */
public class CategoryTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }
    static Core.Entry entry(String id, String title, String cat) {
        Core.Entry e = new Core.Entry();
        e.id = id; e.title = title; e.category = cat;
        e.username = "u@example.com"; e.password = "FakePw123!";
        return e;
    }
    public static void main(String[] args) throws Exception {
        Core.VaultData d = new Core.VaultData();
        d.entries.add(entry("c1", "条目甲", "工作"));
        d.entries.add(entry("c2", "条目乙", "工作"));
        d.entries.add(entry("c3", "条目丙", "默认"));

        check("no default folder; legacy 默认 entry uncategorized",
            Core.allCategories(d).equals(Arrays.asList("工作")));
        check("add category", Core.addCategory(d, "银行")
            && Core.allCategories(d).contains("银行"));
        check("add duplicate rejected", !Core.addCategory(d, "银行"));
        check("add blank rejected", !Core.addCategory(d, "  "));

        check("move entry to folder", Core.moveEntryToCategory(d, d.entries.get(2), "银行")
            && d.entries.get(2).category.equals("银行"));
        check("move creates new folder", Core.moveEntryToCategory(d, d.entries.get(2), "新文件夹")
            && Core.allCategories(d).contains("新文件夹"));

        int moved = Core.renameCategory(d, "工作", "公司");
        check("rename moves entries", moved == 2
            && d.entries.get(0).category.equals("公司")
            && !Core.allCategories(d).contains("工作"));
        check("rename onto existing merges", Core.renameCategory(d, "公司", "银行") == 2
            && d.entries.get(0).category.equals("银行"));
        check("rename invalid rejected", Core.renameCategory(d, "不存在", "x") == -1
            && Core.renameCategory(d, "银行", "银行") == -1);

        int back = Core.deleteCategory(d, "银行");
        check("delete category entries become uncategorized", back == 2
            && d.entries.get(0).category.equals("")
            && !Core.allCategories(d).contains("银行"));
        check("add 默认 rejected", !Core.addCategory(d, "默认")
            && !Core.allCategories(d).contains("默认"));
        check("move to uncategorized", Core.moveEntryToCategory(d, d.entries.get(2), "")
            && d.entries.get(2).category.equals(""));
        check("quickAdd no category stays uncategorized",
            Core.quickAddEntry(d, "无分类条目", "u", "FakePw123!", "", "").category.equals(""));

        // categories persist in whole-vault JSON, entry files stay clean
        Core.addCategory(d, "空文件夹");
        char[] pw = "MasterPass123".toCharArray();
        Core.VaultData round = Core.decryptVault(Core.encryptVault(d, pw), pw);
        check("categories persist in vault file", round.categories.contains("空文件夹")
            && Core.allCategories(round).contains("空文件夹"));
        check("quickAdd registers category",
            Core.quickAddEntry(d, "新条目", "u", "FakePw123!", "", "快速分类") != null
            && Core.allCategories(d).contains("快速分类"));

        Core.VaultData legacy = new Core.VaultData();
        legacy.entries.add(entry("old1", "旧条目", "默认"));
        legacy.categories.add("默认");
        Core.VaultData migrated = Core.decryptVault(Core.encryptVault(legacy, pw), pw);
        check("legacy 默认 migrates to uncategorized",
            migrated.entries.get(0).category.equals("")
            && Core.allCategories(migrated).isEmpty());

        System.out.println("CategoryTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
