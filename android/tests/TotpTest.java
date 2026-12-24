import com.muse.sevenfvault.Core;
import com.muse.sevenfvault.NavPolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** TOTP tests: RFC 6238 Appendix B vectors, otpauth / bare-secret
 *  parsing, invalid-input rejection, Totp serialization round-trip,
 *  old-JSON compatibility, TOTP-tab list logic and navigation. */
public class TotpTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }
    static boolean rejects(String input) {
        try { Core.parseTotpInput(input); return false; }
        catch (IllegalArgumentException e) {
            return e.getMessage() != null && !e.getMessage().isEmpty();
        }
    }

    public static void main(String[] args) throws Exception {
        // ---- RFC 6238 Appendix B (8 digits, period 30) ----
        // Secrets are ASCII "1234567890..." of 20/32/64 bytes, Base32 here.
        long[] times = {59L, 1111111109L, 1111111111L, 1234567890L, 2000000000L, 20000000000L};
        String[][] vectors = {
            {"SHA1", "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
                "94287082", "07081804", "14050471", "89005924", "69279037", "65353130"},
            {"SHA256", "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZA",
                "46119246", "68084774", "67062674", "91819424", "90698825", "77737706"},
            {"SHA512", "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNA",
                "90693936", "25091201", "99943326", "93441116", "38618901", "47863826"},
        };
        for (String[] v : vectors) {
            String uri = "otpauth://totp/Test?secret=" + v[1]
                + "&issuer=Test&algorithm=" + v[0] + "&digits=8&period=30";
            for (int i = 0; i < times.length; i++)
                check("RFC6238 " + v[0] + " t=" + times[i],
                    Core.totpCode(uri, times[i]).equals(v[2 + i]));
        }
        // 6-digit truncation of the same vectors (last 6 digits).
        String sha1Six = "otpauth://totp/Test?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
            + "&issuer=Test&algorithm=SHA1&digits=6&period=30";
        check("6-digit t=59", Core.totpCode(sha1Six, 59).equals("287082"));
        check("6-digit leading zero t=1111111109",
            Core.totpCode(sha1Six, 1111111109L).equals("081804"));
        // Bare secret defaults: SHA1 / 6 digits / 30s.
        check("bare secret defaults",
            Core.totpCode("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", 59).equals("287082"));
        // Non-default period changes the counter.
        String period60 = sha1Six.replace("period=30", "period=60");
        check("period=60 counter", Core.totpCode(period60, 119).equals(
            Core.totpCode(sha1Six, 59))); // both counter 1
        check("remaining at boundary is full period", Core.totpRemaining(30, 60) == 30);
        check("remaining mid-period", Core.totpRemaining(30, 59) == 1
            && Core.totpRemaining(30, 31) == 29);
        check("remaining from uri", Core.totpRemaining(sha1Six, 45) == 15);
        check("format 6", Core.formatTotpCode("123456").equals("123 456"));
        check("format 8", Core.formatTotpCode("12345678").equals("1234 5678"));

        // ---- parsing / normalization ----
        String canonical = Core.parseTotpInput(
            "otpauth://totp/GitHub%3Auser%40example.com"
            + "?secret=jbsw y3dp-ehpk 3pxp&issuer=GitHub");
        check("otpauth normalized", canonical.equals(
            "otpauth://totp/GitHub%3Auser%40example.com"
            + "?secret=JBSWY3DPEHPK3PXP&issuer=GitHub"
            + "&algorithm=SHA1&digits=6&period=30"));
        check("canonical reparse stable", Core.parseTotpInput(canonical).equals(canonical));
        String bare = Core.parseTotpInput(" jbsw-y3dp ehpk3pxp ");
        check("bare secret normalized", bare.equals(
            "otpauth://totp/?secret=JBSWY3DPEHPK3PXP&issuer="
            + "&algorithm=SHA1&digits=6&period=30"));
        check("blank input is no TOTP", Core.parseTotpInput("  ").equals("")
            && Core.parseTotpInput(null).equals(""));
        String full = Core.parseTotpInput(
            "otpauth://totp/Issuer:acct?secret=JBSWY3DPEHPK3PXP"
            + "&algorithm=SHA-256&digits=8&period=60&image=https://x/y.png");
        check("algorithm/digits/period kept, issuer from label", full.equals(
            "otpauth://totp/Issuer%3Aacct?secret=JBSWY3DPEHPK3PXP&issuer=Issuer"
            + "&algorithm=SHA256&digits=8&period=60"));
        String padded = Core.parseTotpInput("JBSWY3DPEHPK3PXP====");
        check("padding tolerated", padded.contains("secret=JBSWY3DPEHPK3PXP&"));
        check("ensureTotpLabel fills name",
            Core.ensureTotpLabel(bare, "我的银行").equals(
                "otpauth://totp/%E6%88%91%E7%9A%84%E9%93%B6%E8%A1%8C"
                + "?secret=JBSWY3DPEHPK3PXP"
                + "&issuer=%E6%88%91%E7%9A%84%E9%93%B6%E8%A1%8C"
                + "&algorithm=SHA1&digits=6&period=30"));
        check("ensureTotpLabel keeps existing label",
            Core.ensureTotpLabel(canonical, "别的").equals(canonical));

        // ---- invalid input rejected with a reason ----
        check("reject hotp", rejects(
            "otpauth://hotp/X?secret=JBSWY3DPEHPK3PXP&counter=1"));
        check("reject missing secret", rejects("otpauth://totp/X?issuer=Y"));
        check("reject bad base32 chars", rejects("JBSWY3DPEHPK3PX!"));
        check("reject digits 0/1 in secret", rejects("JBSWY3DPEHPK3PX1"));
        check("reject bad length", rejects("JBSWY3DPE")); // 9 chars, rem 1
        check("reject too short", rejects("JBSWY3DP".substring(0, 2))); // 2 chars
        check("reject bad algorithm", rejects(
            "otpauth://totp/X?secret=JBSWY3DPEHPK3PXP&algorithm=MD5"));
        check("reject digits 7", rejects(
            "otpauth://totp/X?secret=JBSWY3DPEHPK3PXP&digits=7"));
        check("reject period 0", rejects(
            "otpauth://totp/X?secret=JBSWY3DPEHPK3PXP&period=0"));
        check("reject non-otpauth url", rejects("https://example.com/otp"));
        check("reject plain text", rejects("hello world this is not a secret!!"));

        // ---- serialization round-trip incl. Totp ----
        char[] master = "MasterPass123".toCharArray();
        Core.VaultData data = new Core.VaultData();
        Core.Entry e = new Core.Entry();
        e.title = "GitHub"; e.username = "user@example.com"; e.password = "FakePw123!";
        e.accounts.add(new Core.Account(e.username, e.password));
        e.totp = canonical;
        Core.Entry plain = new Core.Entry();
        plain.title = "无TOTP"; plain.username = "a@b.c"; plain.password = "FakePw456!";
        plain.accounts.add(new Core.Account(plain.username, plain.password));
        data.entries.add(e); data.entries.add(plain);
        Core.TotpRecord rec = new Core.TotpRecord();
        rec.id = "rec00001"; rec.name = "独立记录"; rec.account = "user@example.com";
        rec.totp = canonical;
        rec.createdAt = "2026-12-16T10:00:00Z"; rec.updatedAt = "2026-12-16T11:00:00Z";
        data.totps.add(rec);
        String plainJson = Core.decodeToPlaintextJson(Core.encryptVault(data, master), master);
        check("json has Totp key", plainJson.contains("\"Totp\""));
        check("json totp value canonical", plainJson.contains("JBSWY3DPEHPK3PXP"));
        Core.VaultData back = Core.decryptVault(Core.encryptVault(data, master), master);
        check("roundtrip totp", back.entries.get(0).totp.equals(canonical));
        check("roundtrip empty totp stays empty", back.entries.get(1).totp.equals(""));
        check("clone copies totp", Core.cloneEntry(e).totp.equals(canonical));
        check("json has Totps list with PascalCase record", plainJson.contains("\"Totps\"")
            && plainJson.contains("\"Name\": \"独立记录\"")
            && plainJson.contains("\"Account\": \"user@example.com\""));
        check("roundtrip totp record", back.totps.size() == 1
            && back.totps.get(0).id.equals("rec00001")
            && back.totps.get(0).name.equals("独立记录")
            && back.totps.get(0).totp.equals(canonical)
            && back.totps.get(0).updatedAt.equals("2026-12-16T11:00:00Z"));
        check("clone copies record", Core.cloneTotpRecord(rec).totp.equals(canonical)
            && Core.cloneTotpRecord(rec) != rec);
        check("plaintext text labels TOTP secret",
            Core.plaintextEntriesText(back).contains("TOTP 密钥：" + canonical));
        check("plaintext text has independent TOTP section",
            Core.plaintextEntriesText(back).contains("独立 TOTP 记录（共 1 条）")
            && Core.plaintextEntriesText(back).contains("【独立记录】"));
        check("entry hash changes with totp",
            !Core.entryHash(e).equals(Core.entryHash(plain)));

        // ---- old JSON without Totp reads as "" ----
        check("new entry totp default empty", new Core.Entry().totp.equals(""));
        {
            // Old-shape plaintext (pre-TOTP Windows/Android): no Totp key.
            Map<String,Object> oldEntry = new LinkedHashMap<>();
            oldEntry.put("Id", "old1"); oldEntry.put("Title", "旧条目");
            oldEntry.put("Username", "old@example.com");
            oldEntry.put("Password", "OldPw123!");
            oldEntry.put("Url", ""); oldEntry.put("Notes", "");
            oldEntry.put("Category", ""); oldEntry.put("Tags", new ArrayList<>());
            oldEntry.put("Favorite", false);
            oldEntry.put("CreatedAt", "2026-01-01T00:00:00Z");
            oldEntry.put("UpdatedAt", "2026-01-01T00:00:00Z");
            Map<String,Object> oldVault = new LinkedHashMap<>();
            oldVault.put("Version", 1);
            oldVault.put("Entries", Arrays.asList(oldEntry));
            java.lang.reflect.Method fromJson = Core.class
                .getDeclaredMethod("vaultFromJson", Map.class);
            fromJson.setAccessible(true);
            Core.VaultData oldBack = (Core.VaultData) fromJson.invoke(null, oldVault);
            check("old JSON without Totp/Totps -> empty",
                oldBack.entries.size() == 1 && oldBack.entries.get(0).totp.equals("")
                && oldBack.totps.isEmpty()
                && oldBack.entries.get(0).password.equals("OldPw123!"));
            // And with Totp present it is read back.
            oldEntry.put("Totp", canonical);
            Core.VaultData newBack = (Core.VaultData) fromJson.invoke(null, oldVault);
            check("JSON with Totp read back",
                newBack.entries.get(0).totp.equals(canonical));
        }

        // ---- TOTP tab list logic (records only) ----
        Core.VaultData tab = new Core.VaultData();
        Core.TotpRecord rb = new Core.TotpRecord(); rb.name = "Beta"; rb.totp = canonical;
        Core.TotpRecord ra = new Core.TotpRecord(); ra.name = "alpha"; ra.totp = bare;
        Core.TotpRecord rbad = new Core.TotpRecord(); rbad.name = "Bad"; rbad.totp = "not-a-secret!!";
        tab.totps.addAll(Arrays.asList(rb, rbad, ra));
        List<Core.TotpRecord> listed = Core.sortedTotpRecords(tab.totps);
        check("sortedTotpRecords sorts by name, keeps bad", listed.size() == 3
            && listed.get(0).name.equals("alpha")
            && listed.get(1).name.equals("Bad")
            && listed.get(2).name.equals("Beta"));
        check("sortedTotpRecords empty", Core.sortedTotpRecords(new ArrayList<>()).isEmpty()
            && Core.sortedTotpRecords(null).isEmpty());

        // ---- quick-add from TOTP tab creates a record, never an entry ----
        Core.VaultData qa = new Core.VaultData();
        Core.TotpRecord created = Core.quickAddTotpRecord(qa, " GitHub ",
            "otpauth://totp/GitHub:user%40example.com?secret=JBSWY3DPEHPK3PXP&issuer=GitHub");
        check("quickAddTotp creates record only", created != null
            && created.name.equals("GitHub") && qa.totps.size() == 1
            && qa.entries.isEmpty()
            && created.totp.contains("secret=JBSWY3DPEHPK3PXP"));
        check("quickAddTotp account from label",
            created.account.equals("user@example.com"));
        Core.TotpRecord created2 = Core.quickAddTotpRecord(qa, "银行", "jbsw y3dp ehpk 3pxp");
        check("quickAddTotp bare secret labeled by name", created2 != null
            && created2.totp.contains("issuer=%E9%93%B6%E8%A1%8C")
            && qa.entries.isEmpty());
        check("quickAddTotp blank name rejected",
            Core.quickAddTotpRecord(qa, "  ", "JBSWY3DPEHPK3PXP") == null
            && qa.totps.size() == 2);
        boolean qaRejects = false;
        try { Core.quickAddTotpRecord(qa, "X", "!!bad!!"); }
        catch (IllegalArgumentException ex) { qaRejects = true; }
        check("quickAddTotp bad secret rejected, nothing added",
            qaRejects && qa.totps.size() == 2);

        // ---- migration: TOTP-only out, password entry kept+cleared ----
        Core.VaultData mig = new Core.VaultData();
        Core.Entry only = new Core.Entry();
        only.id = "only0001"; only.title = "只有TOTP";
        only.username = "only@example.com";
        only.accounts.add(new Core.Account("only@example.com", ""));
        only.totp = canonical;
        only.createdAt = "2026-12-10T09:00:00Z"; only.updatedAt = "2026-12-11T09:00:00Z";
        Core.Entry withPw = new Core.Entry();
        withPw.id = "withpw01"; withPw.title = "有密码";
        withPw.username = "pw@example.com"; withPw.password = "FakePw999!";
        withPw.accounts.add(new Core.Account("pw@example.com", "FakePw999!"));
        withPw.totp = bare;
        withPw.createdAt = "2026-12-10T10:00:00Z"; withPw.updatedAt = "2026-12-11T10:00:00Z";
        Core.Entry labelOnly = new Core.Entry();
        labelOnly.id = "label001"; labelOnly.title = "标签账号";
        labelOnly.totp = canonical; // no accounts; account from label
        labelOnly.createdAt = "2026-12-10T11:00:00Z"; labelOnly.updatedAt = "2026-12-11T11:00:00Z";
        Core.Entry favOnly = new Core.Entry();
        favOnly.id = "fav00001"; favOnly.title = "收藏条目"; favOnly.favorite = true;
        favOnly.totp = bare;
        favOnly.createdAt = "2026-12-10T12:00:00Z"; favOnly.updatedAt = "2026-12-11T12:00:00Z";
        mig.entries.addAll(Arrays.asList(only, withPw, labelOnly, favOnly));
        Core.TotpMigrationResult mr = Core.migrateTotpRecords(mig);
        check("migration counts", mr.created == 4 && mr.removedEntriesCount == 2
            && mr.clearedEntriesCount == 2 && mr.changed());
        check("totp-only entries leave vault", mig.entries.size() == 2
            && mig.entries.stream().noneMatch(x -> x.id.equals("only0001"))
            && mig.entries.stream().noneMatch(x -> x.id.equals("label001")));
        Core.TotpRecord onlyRec = mig.totps.stream()
            .filter(x -> x.id.equals("only0001")).findFirst().orElse(null);
        check("totp-only record keeps entry id/name/account/times", onlyRec != null
            && onlyRec.name.equals("只有TOTP")
            && onlyRec.account.equals("only@example.com")
            && onlyRec.totp.equals(canonical)
            && onlyRec.createdAt.equals("2026-12-10T09:00:00Z")
            && onlyRec.updatedAt.equals("2026-12-11T09:00:00Z"));
        Core.TotpRecord labelRec = mig.totps.stream()
            .filter(x -> x.id.equals("label001")).findFirst().orElse(null);
        check("account falls back to otpauth label", labelRec != null
            && labelRec.account.equals("user@example.com"));
        String detId = Core.migratedTotpRecordId("withpw01");
        check("deterministic record id shape", detId.length() == 32
            && detId.matches("[0-9a-f]{32}")
            && detId.equals(Core.sha256Hex(
                "totp:withpw01".getBytes(StandardCharsets.UTF_8)).substring(0, 32)));
        Core.Entry keptPw = mig.entries.stream()
            .filter(x -> x.id.equals("withpw01")).findFirst().orElse(null);
        check("password entry kept, totp cleared, updatedAt bumped", keptPw != null
            && keptPw.totp.isEmpty() && keptPw.password.equals("FakePw999!")
            && Core.isoToMillis(keptPw.updatedAt)
                > Core.isoToMillis("2026-12-11T10:00:00Z"));
        check("favorite entry kept (not totp-only)", mig.entries.stream()
            .anyMatch(x -> x.id.equals("fav00001") && x.totp.isEmpty()));
        check("split record uses deterministic id", mig.totps.stream()
            .anyMatch(x -> x.id.equals(detId) && x.name.equals("有密码")
                && x.account.equals("pw@example.com")));
        // Idempotent: second run changes nothing, no duplicates.
        int recCount = mig.totps.size();
        String keptUpdated = keptPw.updatedAt;
        Core.TotpMigrationResult mr2 = Core.migrateTotpRecords(mig);
        check("migration idempotent", !mr2.changed() && mig.totps.size() == recCount
            && mig.entries.size() == 2 && keptPw.updatedAt.equals(keptUpdated));
        // Dedupe by Name+Totp and by Id: pre-existing record wins.
        Core.VaultData dup = new Core.VaultData();
        Core.TotpRecord pre = new Core.TotpRecord();
        pre.id = "pre00001"; pre.name = "同名"; pre.totp = canonical;
        dup.totps.add(pre);
        Core.Entry dupEntry = new Core.Entry();
        dupEntry.id = "dup00001"; dupEntry.title = "同名"; dupEntry.totp = canonical;
        dup.entries.add(dupEntry);
        Core.TotpMigrationResult dr = Core.migrateTotpRecords(dup);
        check("dedupe same Name+Totp", dr.created == 0 && dup.totps.size() == 1
            && dup.entries.isEmpty());
        Core.VaultData dupId = new Core.VaultData();
        Core.TotpRecord preId = new Core.TotpRecord();
        preId.id = "sameid01"; preId.name = "先有"; preId.totp = bare;
        dupId.totps.add(preId);
        Core.Entry dupIdEntry = new Core.Entry();
        dupIdEntry.id = "sameid01"; dupIdEntry.title = "后到"; dupIdEntry.totp = canonical;
        dupId.entries.add(dupIdEntry);
        Core.migrateTotpRecords(dupId);
        check("dedupe same Id", dupId.totps.size() == 1
            && dupId.totps.get(0).name.equals("先有") && dupId.entries.isEmpty());
        check("isTotpOnlyEntry rules", Core.isTotpOnlyEntry(only)
            && !Core.isTotpOnlyEntry(withPw));
        Core.Entry noted = new Core.Entry();
        noted.title = "有备注"; noted.totp = canonical; noted.notes = "note";
        check("notes entry not totp-only", !Core.isTotpOnlyEntry(noted));

        // ---- delete policy (testable part) ----
        check("delete auth biometric when available",
            Core.totpDeleteAuthMethod(true) == Core.TotpDeleteAuth.BIOMETRIC);
        check("delete auth master-password fallback",
            Core.totpDeleteAuthMethod(false) == Core.TotpDeleteAuth.MASTER_PASSWORD);
        check("verify master password", Core.verifyMasterPassword(
                "MasterPass123".toCharArray(), "MasterPass123")
            && !Core.verifyMasterPassword("MasterPass123".toCharArray(), "WrongPass123")
            && !Core.verifyMasterPassword("MasterPass123".toCharArray(), "")
            && !Core.verifyMasterPassword(null, "MasterPass123"));
        Core.VaultData delVault = new Core.VaultData();
        Core.TotpRecord delRec = Core.quickAddTotpRecord(delVault, "待删", canonical);
        Core.SyncState delState = new Core.SyncState();
        delState.pendingTotpUploads.put(delRec.id, Core.nowIso());
        Core.TotpRecord deleted = Core.deleteTotpRecord(delVault, delState, delRec.id);
        check("delete removes record + queues pending deletion", deleted != null
            && delVault.totps.isEmpty()
            && delState.pendingTotpDeletions.containsKey(delRec.id)
            && delState.pendingTotpDeletions.get(delRec.id).contains("待删")
            && delState.pendingTotpUploads.isEmpty());
        check("delete missing record is null",
            Core.deleteTotpRecord(delVault, delState, "nope") == null);

        // ---- decode import: totp file + legacy entry files ----
        Core.VaultData totpFile = new Core.VaultData();
        totpFile.kind = "totp";
        Core.TotpRecord fileRec = new Core.TotpRecord();
        fileRec.id = "file0001"; fileRec.name = "文件记录"; fileRec.totp = canonical;
        fileRec.updatedAt = "2026-12-15T10:00:00Z";
        totpFile.totps.add(fileRec);
        Core.VaultData impVault = new Core.VaultData();
        Core.ImportEntryResult ir = Core.importDecodedEntry(impVault, totpFile);
        check("import totp file merges record", "added".equals(ir.outcome)
            && ir.record != null && impVault.totps.size() == 1
            && impVault.entries.isEmpty());
        Core.ImportEntryResult ir2 = Core.importDecodedEntry(impVault, totpFile);
        check("re-import older totp file kept-local", "kept-local".equals(ir2.outcome)
            && impVault.totps.size() == 1);
        check("plaintext totp file", Core.plaintextEntriesText(totpFile)
            .contains("单个 TOTP 记录文件")
            && Core.plaintextEntriesText(totpFile).contains("【文件记录】"));
        Core.VaultData legacyOnlyFile = new Core.VaultData();
        legacyOnlyFile.kind = "entry";
        Core.Entry legacyOnly = new Core.Entry();
        legacyOnly.id = "legonly1"; legacyOnly.title = "旧只有TOTP";
        legacyOnly.totp = canonical;
        legacyOnlyFile.entries.add(legacyOnly);
        Core.VaultData impVault2 = new Core.VaultData();
        Core.ImportEntryResult ir3 = Core.importDecodedEntry(impVault2, legacyOnlyFile);
        check("import legacy totp-only entry becomes record, not vault list",
            "added".equals(ir3.outcome) && ir3.entry == null
            && ir3.record != null && ir3.record.id.equals("legonly1")
            && impVault2.entries.isEmpty() && impVault2.totps.size() == 1);
        Core.VaultData legacyPwFile = new Core.VaultData();
        legacyPwFile.kind = "entry";
        Core.Entry legacyPw = new Core.Entry();
        legacyPw.id = "legpw001"; legacyPw.title = "旧有密码";
        legacyPw.username = "a@b.c"; legacyPw.password = "FakePw111!";
        legacyPw.accounts.add(new Core.Account("a@b.c", "FakePw111!"));
        legacyPw.totp = bare;
        legacyPwFile.entries.add(legacyPw);
        Core.ImportEntryResult ir4 = Core.importDecodedEntry(impVault2, legacyPwFile);
        check("import legacy password entry cleared + record",
            "added".equals(ir4.outcome) && ir4.entry != null
            && ir4.entry.totp.isEmpty() && ir4.record != null
            && ir4.record.id.equals(Core.migratedTotpRecordId("legpw001"))
            && impVault2.entries.size() == 1 && impVault2.totps.size() == 2);
        Core.VaultData totpTomb = new Core.VaultData();
        totpTomb.kind = "totp-tombstone"; totpTomb.deletedId = "file0001";
        totpTomb.deletedAt = "2026-12-16T10:00:00Z"; totpTomb.deletedTitle = "文件记录";
        check("totp tombstone import rejected + plaintext",
            "rejected".equals(Core.importDecodedEntry(impVault, totpTomb).outcome)
            && Core.plaintextEntriesText(totpTomb).contains("TOTP 删除标记"));

        // ---- QR field extraction ----
        String[] qr = Core.totpFieldsFromQr(
            "otpauth://totp/GitHub:user%40example.com?secret=JBSWY3DPEHPK3PXP&issuer=GitHub");
        check("qr fields name+uri", qr != null && qr[0].equals("GitHub")
            && qr[1].contains("secret=JBSWY3DPEHPK3PXP"));
        String[] qrBare = Core.totpFieldsFromQr("JBSWY3DPEHPK3PXP");
        check("qr bare secret empty name", qrBare != null && qrBare[0].isEmpty()
            && qrBare[1].contains("secret=JBSWY3DPEHPK3PXP"));
        check("qr non-totp rejected", Core.totpFieldsFromQr("https://example.com") == null
            && Core.totpFieldsFromQr("hello") == null
            && Core.totpFieldsFromQr("") == null
            && Core.totpFieldsFromQr(null) == null);

        // ---- same-named vault entry matching ----
        Core.VaultData matchVault = new Core.VaultData();
        Core.Entry m1 = new Core.Entry(); m1.title = "GitHub";
        m1.accounts.add(new Core.Account("a@example.com", "FakePw1!"));
        m1.accounts.add(new Core.Account("b@example.com", "FakePw2!"));
        Core.Entry m2 = new Core.Entry(); m2.title = " github ";
        m2.accounts.add(new Core.Account("c@example.com", "FakePw3!"));
        Core.Entry m3 = new Core.Entry(); m3.title = "GitHub小号";
        Core.Entry m4 = new Core.Entry(); m4.title = "银行";
        matchVault.entries.addAll(Arrays.asList(m1, m2, m3, m4));
        List<Core.Entry> matches = Core.matchingVaultEntries(matchVault, "GITHUB");
        check("matching exact name case-insensitive", matches.size() == 2
            && matches.contains(m1) && matches.contains(m2));
        check("matching no partial match",
            Core.matchingVaultEntries(matchVault, "Git").isEmpty()
            && Core.matchingVaultEntries(matchVault, "不存在").isEmpty()
            && Core.matchingVaultEntries(matchVault, "  ").isEmpty()
            && Core.matchingVaultEntries(null, "GitHub").isEmpty());
        check("matching keeps all account groups",
            matches.get(0).accounts.size() == 2);
        // Names that look identical but differ invisibly (QR issuer /
        // IME artefacts) must still match: fullwidth, zero-width,
        // NBSP / fullwidth-space padding, inner double space.
        Core.VaultData cfVault = new Core.VaultData();
        Core.Entry cf = new Core.Entry(); cf.title = "Cloudflare";
        cf.accounts.add(new Core.Account("cf1@example.com", "FakeCf1!"));
        cf.accounts.add(new Core.Account("cf2@example.com", "FakeCf2!"));
        Core.Entry cfOther = new Core.Entry(); cfOther.title = "Cloudflare小号";
        cfVault.entries.addAll(Arrays.asList(cf, cfOther));
        check("matching cloudflare case/space variants",
            Core.matchingVaultEntries(cfVault, "cloudflare").size() == 1
            && Core.matchingVaultEntries(cfVault, " Cloudflare ").size() == 1
            && Core.matchingVaultEntries(cfVault, "CLOUDFLARE").size() == 1);
        check("matching fullwidth/zero-width/nbsp variants",
            Core.matchingVaultEntries(cfVault, "Ｃｌｏｕｄｆｌａｒｅ").size() == 1
            && Core.matchingVaultEntries(cfVault, "Cloud\u200Bflare").size() == 1
            && Core.matchingVaultEntries(cfVault, "\uFEFFCloudflare").size() == 1
            && Core.matchingVaultEntries(cfVault, "\u00A0Cloudflare\u3000").size() == 1);
        check("matching variant keeps multi accounts, no mis-match",
            Core.matchingVaultEntries(cfVault, "Ｃｌｏｕｄｆｌａｒｅ")
                    .get(0).accounts.size() == 2
            && Core.matchingVaultEntries(cfVault, "Cloudfare").isEmpty()
            && Core.matchingVaultEntries(cfVault, "Cloud").isEmpty());

        // ---- navigation for the tab ----
        check("totp tab back -> vault tab",
            NavPolicy.backAction(NavPolicy.Screen.MAIN_TOTP)
                == NavPolicy.BackAction.TO_VAULT_TAB);
        check("totp tab never exits directly",
            NavPolicy.backAction(NavPolicy.Screen.MAIN_TOTP)
                != NavPolicy.BackAction.EXIT);

        // ---- UI wiring (source-level, same style as LayoutTest) ----
        String src = Files.readString(Path.of(
            "src/com/muse/sevenfvault/MainActivity.java"));
        check("nav order vault/totp/generator/settings",
            src.indexOf("{\"vault\"") < src.indexOf("{\"totp\", \"TOTP验证\", \"ic_totp\"}")
            && src.indexOf("{\"totp\"") < src.indexOf("{\"generator\"")
            && src.indexOf("{\"generator\"") < src.indexOf("{\"settings\""));
        check("totp rows name-only by default",
            src.contains("row.body.view.setVisibility(View.GONE); // name only by default"));
        check("expand registers refresh",
            src.contains("registerTotpUpdater(row.body.updater)"));
        check("collapse unregisters refresh",
            src.contains("unregisterTotpUpdater(row.body.updater)"));
        check("single expanded row collapses others",
            src.contains("if (other != row && other.expanded) collapseTotpRow(other)"));
        check("vault detail has no totp card", !src.contains("totpCard") && !src.contains("buildTotpBody(e"));
        check("edit page has no totp field",
            !src.contains("TOTP 密钥 / otpauth 链接（可空，清空删除）"));
        check("totp page lists records only",
            src.contains("Core.sortedTotpRecords(data.totps)")
            && src.contains("Core.quickAddTotpRecord(data,"));
        check("delete button in expanded area",
            src.contains("删除此 TOTP") && src.contains("confirmDeleteTotp(r)"));
        check("edit button in expanded area",
            src.contains("编辑此 TOTP") && src.contains("showEditTotp(r)"));
        check("totp edit page name/secret + save queues upload",
            src.contains("detailShell(\"编辑 TOTP\")")
            && src.contains("saveNewTotpAndUpload(r)"));
        check("same-named entry section in expanded + edit",
            src.contains("同名保险库条目")
            && src.contains("Core.matchingVaultEntries(data, totpName)")
            && src.contains("addMatchingVaultEntries(body, r.name)")
            && src.contains("addMatchingVaultEntries(matchBox, name.getText().toString())"));
        check("totp hint line removed",
            !src.contains("点名称展开验证码"));
        check("delete requires biometric prompt",
            src.contains("QuickUnlock.promptForAction")
            && src.contains("Core.totpDeleteAuthMethod(QuickUnlock.authAvailable(this))"));
        check("delete master-password fallback",
            src.contains("Core.verifyMasterPassword(master,"));
        check("delete confirm dialog after auth, cancel keeps",
            src.contains("确认删除 TOTP「\" + r.name + \"」")
            && src.contains("dlgDanger(\"确认删除\", () -> doDeleteTotp(r))")
            && src.indexOf("deleteTotpAfterAuth(r)")
                < src.indexOf("doDeleteTotp(Core.TotpRecord r)"));
        check("copy uses auto-clear", src.contains(
            "copyWithAutoClear(\n            Core.totpCode(r.totp"));
        check("camera scan + gallery entry points",
            src.contains("相机扫码") && src.contains("相册选图")
            && src.contains("REQ_TOTP_GALLERY") && src.contains("QrDecode.decodeYuv")
            && src.contains("QrDecode.decodePixels"));
        check("camera permission on demand only",
            src.contains("requestPermissions(new String[]{Manifest.permission.CAMERA}")
            && src.contains("相机权限被拒绝，可用相册选图或手动粘贴密钥"));
        String manifest = Files.readString(Path.of("AndroidManifest.xml"));
        check("manifest camera permission + optional feature",
            manifest.contains("android.permission.CAMERA")
            && manifest.contains("android.hardware.camera")
            && manifest.contains("android:required=\"false\""));
        check("manifest version 3.9.10 code 34",
            manifest.contains("android:versionName=\"3.9.10\"")
            && manifest.contains("android:versionCode=\"34\""));

        System.out.println("TotpTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
