import java.nio.file.*;

// Layout regression checks for the edit/new password row truncation.
// No emulator is available, so this verifies (a) the source keeps the
// zero-minimum-width guards that let a weighted EditText shrink to its
// share instead of measuring wider than the screen, and (b) the row
// width arithmetic fits common phone widths at several densities.
public class LayoutTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }
    public static void main(String[] args) throws Exception {
        String src = Files.readString(Path.of(
            "src/com/muse/sevenfvault/MainActivity.java"));
        check("input clears minWidth", src.contains("e.setMinWidth(0)"));
        check("input clears minEms", src.contains("e.setMinEms(0)"));
        check("pw row MATCH_PARENT", src.contains("pwRow.setLayoutParams"));
        check("extra pw row MATCH_PARENT", src.contains("gpRow.setLayoutParams"));
        check("input clears minHeight", src.contains("e.setMinHeight(0)"));
        check("pw row baseline off", src.contains("pwRow.setBaselineAligned(false)"));
        check("extra pw row baseline off", src.contains("gpRow.setBaselineAligned(false)"));
        check("pw row no clip", src.contains("pwRow.setClipChildren(false)"));
        check("pw fixed height 52", src.contains("new LinearLayout.LayoutParams(0, dp(52), 1f)"));
        check("detail website card before accounts",
            src.indexOf("detailCard();\n            addField(urlCard")
                < src.indexOf("LinearLayout accCard = detailCard()"));
        check("each account own card", src.contains("LinearLayout accCard = detailCard()"));

        // Width arithmetic: screen dp - page padding 18*2 - (card padding
        // 14*2 for extra groups) - eye 36 - margin 6 (- delete 36+6 extra)
        // must leave a positive, usable password box on narrow phones.
        for (int screenDp : new int[]{320, 360, 393, 412}) {
            int main = screenDp - 36 - 36 - 6;
            int extra = screenDp - 36 - 28 - 36 - 6 - 36 - 6;
            check("main pw fits " + screenDp + "dp", main >= 180);
            check("extra pw fits " + screenDp + "dp", extra >= 140);
        }
        // No emoji anywhere in UI source; icons are line-art drawables.
        boolean noEmoji = src.codePoints().noneMatch(cp ->
            (cp >= 0x1F000 && cp <= 0x1FAFF) || (cp >= 0x2600 && cp <= 0x27BF)
            || cp == 0xFE0F || (cp >= 0x2B00 && cp <= 0x2BFF));
        check("no emoji in MainActivity", noEmoji);
        check("bottom nav line icons", src.contains("\"ic_lock\"")
            && src.contains("\"ic_dice\"") && src.contains("\"ic_cloud\""));
        check("settings version dynamic", src.contains("appVersionName()")
            && !src.contains("SevenfVault Android 3."));
        check("generator add-entry above config",
            src.indexOf("col.addView(addSlot)") < src.indexOf("col.addView(configSlot)")
            && src.contains("sectionBody(configSlot"));
        check("add-entry title no plus", src.contains("text(\"新增条目\"")
            && !src.contains("＋ 新增条目"));
        // Icon+text buttons center as one group so stacked buttons'
        // text aligns (decode page copy/export/import regression).
        check("icon text group centered", src.contains("centerIconTextGroup")
            && src.contains("(w - group) / 2"));
        check("decode import has icon", src.contains(
            "singleEntry ? \"导入当前这条\" : \"导入为当前保险库\", false, \"ic_download\""));
        check("decode copy/export icons", src.contains(
            "iconTextButton(\"复制明文 JSON\", false, \"ic_copy\")")
            && src.contains("applyLineIcon(exportPlain, \"ic_download\", DANGER)"));
        // Search clear button: line-art ic_clear overlaid at the right
        // edge, visible only with text, one tap clears the query.
        check("search clear icon", src.contains(
            "iconButton(\"ic_clear\", \"清除搜索\", false, false, 36)"));
        check("search clear at right edge", src.contains(
            "csLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL"));
        check("search clear toggles with text", src.contains(
            "clearSearch.setVisibility(q.isEmpty() ? View.GONE : View.VISIBLE)"));
        check("search clear one tap", src.contains(
            "clearSearch.setOnClickListener(v -> search.setText(\"\"))"));
        check("ic_clear drawable exists", Files.exists(Path.of(
            "res/drawable/ic_clear.xml")));
        // Entry list: two entries per row, long titles ellipsize.
        check("entries two per row", src.contains(
            "for (int i = 0; i < shown.size(); i += 2)"));
        check("entry title ellipsize", src.contains(
            "titleView.setEllipsize(TextUtils.TruncateAt.END)")
            && src.contains("titleView.setSingleLine(true)"));
        // Card height must be WRAP_CONTENT: MATCH_PARENT inside a
        // WRAP_CONTENT row collapses a lone (odd) card row to the 1px
        // spacer height, making a single search result invisible.
        check("entry card half width wrap height", src.contains(
            "0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)"));
        // Stacked buttons uniform width: clear-credentials full width
        // like 添加到下拉控制中心 below it; other stacked/side-by-side
        // buttons equal width too.
        check("clearQuick full width", src.contains(
            "clearQuick.setLayoutParams(new LinearLayout.LayoutParams(\n"
            + "            ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))"));
        check("dialog buttons equal width", src.contains(
            "new LinearLayout.LayoutParams(0, dp(48), 1f)"));
        check("saveCfg full width", src.contains(
            "saveCfg.setLayoutParams(new LinearLayout.LayoutParams("));
        check("export/import equal width", src.contains(
            "exportBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1f))"));
        check("regen/copy equal width", src.contains(
            "regen.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1f))"));
        // Edit page has no favorite row at all (removed); the
        // detail-page star keeps the favorite toggle. The
        // CompoundButton guard stays so no checkbox can be
        // icon-centered into a sliver again.
        check("edit page no favorite row", !src.contains("CheckBox fav")
            && !src.contains("e.favorite = fav.isChecked()"));
        check("detail star favorite kept", src.contains(
            "e.favorite = !e.favorite"));
        check("checkbox not icon-centered", src.contains(
            "tv instanceof Button && !(tv instanceof CompoundButton)"));
        // Edit-entry header trash: right-aligned, existing entries
        // only, confirm dialog, same delete path as detail.
        check("edit header trash right-aligned existing only", src.contains(
            "detailShell(isNew ? \"新建条目\" : \"编辑条目\", headerDelete)")
            && src.contains("if (!isNew) {\n            headerDelete = iconButton(\"ic_delete\""));
        check("edit header trash confirm + delete", src.contains(
            "云端条目文件会移入 trash 保留")
            && src.contains("data.entries.remove(e);"));
        // Generator add-entry password row: line-art copy button on the
        // same row at the right edge, password box weighted + fixed
        // height, baseline off (same anti-clipping guards as edit page).
        check("generator add pw copy icon right-aligned",
            src.contains("iconButton(\"ic_copy\", \"复制密码\", false, false, 36)")
            && src.contains("addPwRow.addView(addPw); addPwRow.addView(addPwCopy)"));
        check("generator add pw row guards",
            src.contains("addPwRow.setBaselineAligned(false)")
            && src.contains("new LinearLayout.LayoutParams(0, dp(52), 1f)")
            && src.contains("addPwCopyLp.leftMargin = dp(6)"));
        for (int screenDp : new int[]{320, 360, 393, 412}) {
            // page padding 18*2 + card padding 18*2 + copy 36 + margin 6
            int addPw = screenDp - 36 - 36 - 36 - 6;
            check("generator add pw fits " + screenDp + "dp", addPw >= 180);
        }
        // Edit-existing save is pending-sync only (no immediate upload);
        // new entries still upload at once.
        check("edit save pending not immediate",
            src.contains("saveEditedEntryPending(e)")
            && src.contains("待同步（点右上角同步图标上传）")
            && src.contains("saveNewEntryAndUpload(up.entry)"));
        // 3.9.5: 立即同步 refresh icon spins while syncing, button
        // disabled against repeat taps, stops on finish/failure;
        // vault page no longer shows the sync-status sentence
        // (settings page keeps it).
        // 3.9.9: only the refresh glyph spins; the rounded
        // background sits on the container and never rotates.
        check("sync button spin wiring",
            src.contains("ObjectAnimator.ofFloat(syncIcon, \"rotation\", 0f, 360f)")
            && !src.contains("ObjectAnimator.ofFloat(syncButton")
            && !src.contains("syncButton.setRotation")
            && src.contains("syncButton.setEnabled(!syncing)")
            && src.contains("if (!syncing) applySyncButtonState()")
            && src.contains("handler.post(this::applySyncButtonState)")
            && src.contains("syncIcon.setRotation(0f)")
            && src.contains("syncBtn.setBackground(round(0xFFEAF5F2, 10, 0))")
            && src.contains("syncBtn.addView(syncGlyph)"));
        // 3.9.6: vault top-right 新建/立即同步 and TOTP 新增 are
        // symbol-only line-art buttons (plus / refresh), no text.
        check("vault header symbol buttons",
            src.contains("iconButton(\"ic_plus\", \"新建条目\", true, false)")
            && src.contains("\"ic_refresh\", \"drawable\", getPackageName()")
            && src.contains("syncBtn.setContentDescription(\"立即同步\")")
            && !src.contains("button(\"＋ 新建\"")
            && !src.contains("iconTextButton(\"立即同步\""));
        check("totp add symbol button",
            src.contains("iconButton(\"ic_plus\", \"新增 TOTP\", true, false)")
            && !src.contains("button(\"＋ 新增\""));
        check("vault page no sync status sentence",
            !src.contains("syncStatusView = text(syncStatusText(), 13, SUB, false)")
            && src.contains("syncStatusView = text(syncStatusText(), 14, SUB, false)"));
        // 3.9.7: page headers carry a uniform 16dp gap below so the
        // first card/search box never touches the symbol buttons.
        check("page header spacing uniform",
            src.contains("private LinearLayout pageHeader()")
            && src.contains("lp.bottomMargin = dp(16);")
            && src.contains("LinearLayout header = pageHeader();")
            && !src.contains("swLp.topMargin"));
        check("category delete label short", src.contains("dlgDanger(\"删除\","));
        // 3.9.8: settings sub-pages are one row of tab cards
        // (同步设置/安全/加密备份/解码), only the selected pane shows,
        // no collapsible section headers left on the settings page.
        check("settings tab cards one row",
            src.contains("String[][] settingsTabs")
            && src.contains("{\"nextcloud\", \"同步设置\"}")
            && src.contains("{\"security\", \"安全\"}")
            && src.contains("{\"backup\", \"加密备份\"}")
            && src.contains("{\"decode\", \"解码\"}")
            && src.contains("col.addView(tabRow)")
            && src.contains("styleSettingsTabs(tabBtns, paneViews, idx)")
            && src.contains("settingsCard(paneViews[0])")
            && src.contains("settingsCard(paneViews[3])")
            && !src.contains("sectionBody(col, \"Nextcloud 同步\"")
            && !src.contains("sectionBody(col, \"解码云端文件\""));
        for (int screenDp : new int[]{320, 360, 393, 412}) {
            // page padding 18*2 + 3 gaps of 6dp, four equal tabs;
            // widest label 同步设置/加密备份 is 4 chars at 14sp.
            int tab = (screenDp - 36 - 18) / 4;
            check("settings tab fits " + screenDp + "dp", tab >= 60);
        }
        System.out.println("LayoutTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
