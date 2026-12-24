package com.muse.sevenfvault;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import javax.crypto.*;
import javax.crypto.spec.*;
import javax.net.ssl.*;

/** SevenfVault core: vault format byte-compatible with the Windows (C#) version.
 *  Envelope JSON: Magic=MALANVAULT1, PBKDF2-HMAC-SHA256 600k, AES-256-GCM,
 *  Ciphertext = base64(ciphertext||tag). Plaintext JSON uses PascalCase fields. */
public final class Core {
    private Core() {}

    // ---------- models ----------
    /** One account group of an entry (a site may have several accounts). */
    public static final class Account {
        public String username = "", password = "";
        public Account() {}
        public Account(String u, String p) { username = u == null ? "" : u; password = p == null ? "" : p; }
    }
    public static final class Entry {
        public String id = UUID.randomUUID().toString().replace("-", "");
        public String title = "", username = "", password = "", url = "", notes = "";
        /** All account groups; username/password mirror the first group for
         *  old-version readers. Old data without Accounts migrates to group 1. */
        public List<Account> accounts = new ArrayList<>();
        /** Legacy field, kept for old-data compatibility only: since
         *  3.9.3 TOTP lives in independent TotpRecords and migration
         *  leaves this permanently "". Serialized as "Totp". */
        public String totp = "";
        public String category = ""; // "" = uncategorized (no 默认 folder)
        public List<String> tags = new ArrayList<>();
        public boolean favorite = false;
        public String createdAt = nowIso(), updatedAt = nowIso();
    }
    public static final class NextcloudConfig {
        public boolean enabled = false;
        public String serverUrl = "", username = "", appPassword = "";
        public String remotePath = "SevenfVault/vault.mvlt";
        public boolean autoSync = true;
        public int intervalMinutes = 5;

        /** Legacy/directory-only remote path correction (Windows
         *  parity, 3.9.8): "MalanVault/..." -> "SevenfVault/..."
         *  keeping the file name; a directory-only path such as
         *  "SevenfVault/" or bare "SevenfVault" gains the default
         *  file name, because sync derives the base directory by
         *  dropping the last segment -- without a file name the
         *  base was empty and entries/backup/... were created at
         *  the DAV root (.../files/admin/backup). Custom base
         *  directories are otherwise untouched. */
        public static String normalizeRemotePath(String path) {
            if (path == null || path.trim().isEmpty()) return "SevenfVault/vault.mvlt";
            String trimmed = path.trim();
            boolean directoryOnly = trimmed.endsWith("/") || trimmed.endsWith("\\");
            List<String> parts = new ArrayList<>();
            for (String part : trimmed.replace('\\', '/').split("/")) {
                String t = part.trim();
                if (!t.isEmpty() && !t.equals(".")) parts.add(t);
            }
            if (parts.isEmpty()) return "SevenfVault/vault.mvlt";
            if (parts.get(0).equalsIgnoreCase("MalanVault")) parts.set(0, "SevenfVault");
            if (parts.size() == 1)
                return parts.get(0).toLowerCase(Locale.ROOT).endsWith(".mvlt")
                    ? "SevenfVault/" + parts.get(0)
                    : parts.get(0) + "/vault.mvlt";
            String joined = String.join("/", parts);
            return directoryOnly ? joined + "/vault.mvlt" : joined;
        }
        public void normalize() {
            if (serverUrl == null) serverUrl = "";
            if (username == null) username = "";
            if (appPassword == null) appPassword = "";
            remotePath = normalizeRemotePath(remotePath);
        }
    }
    /** Independent TOTP record (3.9.3+): the vault holds account/password
     *  entries only; TOTP secrets live here and sync as their own cloud
     *  files. JSON PascalCase: Id/Name/Account/Totp/CreatedAt/UpdatedAt,
     *  identical on Windows. */
    public static final class TotpRecord {
        public String id = UUID.randomUUID().toString().replace("-", "");
        public String name = "", account = "";
        /** Normalized otpauth://totp/... URI. */
        public String totp = "";
        public String createdAt = nowIso(), updatedAt = nowIso();
    }
    public static final class VaultData {
        public int version = 1;
        public List<Entry> entries = new ArrayList<>();
        /** Independent TOTP records; JSON "Totps". Whole-vault/local and
         *  backup files carry them; entry files leave this empty, a
         *  "totp" sync file carries exactly one. */
        public List<TotpRecord> totps = new ArrayList<>();
        public NextcloudConfig nextcloud = new NextcloudConfig();
        public String updatedAt = nowIso();
        /** "" = whole vault (legacy/local), "entry" = single-entry sync
         *  file, "tombstone" = entry deletion marker, "totp" = single
         *  TOTP record file, "totp-tombstone" = TOTP deletion marker.
         *  Old files have no Kind field. */
        public String kind = "";
        public String deletedId = "", deletedAt = ""; // tombstone only
        public String deletedTitle = ""; // tombstone only, for identifiable file name
        /** User-managed categories (folders), incl. empty ones. Whole-vault
         *  files only; entry files carry the category on the entry itself. */
        public List<String> categories = new ArrayList<>();
    }
    /** Ensure accounts list and legacy username/password mirror agree. */
    public static void normalizeAccounts(Entry e) {
        if (e.accounts == null) e.accounts = new ArrayList<>();
        e.accounts.removeIf(a -> a == null);
        if (e.accounts.isEmpty()) {
            if (!e.username.isEmpty() || !e.password.isEmpty())
                e.accounts.add(new Account(e.username, e.password));
        } else {
            e.username = e.accounts.get(0).username;
            e.password = e.accounts.get(0).password;
        }
    }
    public static Entry cloneEntry(Entry e) {
        normalizeAccounts(e);
        Entry c = new Entry();
        c.id = e.id; c.title = e.title; c.username = e.username; c.password = e.password;
        for (Account a : e.accounts) c.accounts.add(new Account(a.username, a.password));
        c.totp = e.totp == null ? "" : e.totp;
        c.url = e.url; c.notes = e.notes; c.category = e.category;
        c.tags = new ArrayList<>(e.tags); c.favorite = e.favorite;
        c.createdAt = e.createdAt; c.updatedAt = e.updatedAt;
        return c;
    }
    public static TotpRecord cloneTotpRecord(TotpRecord r) {
        TotpRecord c = new TotpRecord();
        c.id = r.id; c.name = r.name == null ? "" : r.name;
        c.account = r.account == null ? "" : r.account;
        c.totp = r.totp == null ? "" : r.totp;
        c.createdAt = r.createdAt; c.updatedAt = r.updatedAt;
        return c;
    }
    public static NextcloudConfig cloneConfig(NextcloudConfig cfg) {
        NextcloudConfig c = new NextcloudConfig();
        if (cfg == null) return c;
        c.enabled = cfg.enabled; c.serverUrl = cfg.serverUrl; c.username = cfg.username;
        c.appPassword = cfg.appPassword; c.remotePath = cfg.remotePath;
        c.autoSync = cfg.autoSync; c.intervalMinutes = cfg.intervalMinutes;
        c.normalize();
        return c;
    }
    /** Deep copy of a whole vault (entries, TOTP records, config,
     *  categories). Snapshots for async save/sync must be clones, never
     *  aliases of the live vault: a sync that started before an edit
     *  otherwise completes with the pre-edit entry and overwrites the
     *  edit in memory, on disk, and in the sync state hashes, so the
     *  new password never reaches the cloud. */
    public static VaultData cloneVault(VaultData d) {
        VaultData c = new VaultData();
        if (d == null) return c;
        c.version = d.version;
        for (Entry e : d.entries) c.entries.add(cloneEntry(e));
        if (d.totps != null) for (TotpRecord r : d.totps)
            if (r != null) c.totps.add(cloneTotpRecord(r));
        c.nextcloud = cloneConfig(d.nextcloud);
        c.updatedAt = d.updatedAt;
        c.kind = d.kind == null ? "" : d.kind;
        c.deletedId = d.deletedId; c.deletedAt = d.deletedAt;
        c.deletedTitle = d.deletedTitle;
        if (d.categories != null) c.categories = new ArrayList<>(d.categories);
        return c;
    }

    /** Identity key for title/username matching: trim, collapse inner
     *  whitespace to one space, case-fold. " GitHub " == "github". */
    public static String normalizeIdentityKey(String s) {
        if (s == null) return "";
        return s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    /** Outcome of adding a supposedly-new entry: either a fresh entry,
     *  or a merge into an existing same-title entry (same account =
     *  password overwrite; different account = new account group). */
    public static final class UpsertResult {
        public Entry entry;
        /** True when merged into an existing entry (id preserved). */
        public boolean merged;
        /** True when an existing account group's password was replaced. */
        public boolean passwordReplaced;
        /** True when a new account group was added to the entry. */
        public boolean accountAdded;
    }

    /** Add {@code candidate} as a new entry, merging instead of
     *  duplicating when an entry with the same title (case/whitespace
     *  normalized) already exists:
     *  - same account name (any account group, normalized): that
     *    group's password is overwritten — re-creating an entry to
     *    change its password updates the original, id/category/
     *    favorite/createdAt preserved;
     *  - different account name: candidate accounts become extra
     *    account groups of the existing entry (one site, several
     *    accounts), no duplicate entry.
     *  Non-empty candidate url/notes/tags update the entry; empty
     *  ones never wipe existing values. Category: the existing
     *  category wins unless it is empty. */
    public static UpsertResult upsertNewEntry(VaultData data, Entry candidate) {
        UpsertResult r = new UpsertResult();
        normalizeAccounts(candidate);
        if (candidate.accounts.isEmpty())
            candidate.accounts.add(new Account(
                candidate.username == null ? "" : candidate.username.trim(),
                candidate.password == null ? "" : candidate.password));
        String titleKey = normalizeIdentityKey(candidate.title);
        Entry sameTitle = null, accountMatch = null;
        for (Entry e : data.entries) {
            if (e.id.equals(candidate.id)) continue;
            if (!normalizeIdentityKey(e.title).equals(titleKey)) continue;
            if (sameTitle == null) sameTitle = e;
            normalizeAccounts(e);
            for (Account a : e.accounts)
                for (Account ca : candidate.accounts)
                    if (normalizeIdentityKey(a.username)
                            .equals(normalizeIdentityKey(ca.username)))
                        accountMatch = e;
            if (accountMatch != null) break;
        }
        Entry target = accountMatch != null ? accountMatch : sameTitle;
        if (target == null) {
            candidate.updatedAt = nowIso();
            normalizeAccounts(candidate);
            data.entries.add(candidate);
            ensureCategory(data, candidate.category);
            data.updatedAt = nowIso();
            r.entry = candidate;
            return r;
        }
        r.merged = true;
        normalizeAccounts(target);
        for (Account ca : candidate.accounts) {
            Account hit = null;
            for (Account a : target.accounts)
                if (normalizeIdentityKey(a.username)
                        .equals(normalizeIdentityKey(ca.username))) { hit = a; break; }
            if (hit != null) {
                if (!hit.password.equals(ca.password)) r.passwordReplaced = true;
                hit.username = ca.username.trim();
                hit.password = ca.password;
            } else {
                target.accounts.add(new Account(ca.username.trim(), ca.password));
                r.accountAdded = true;
            }
        }
        if (candidate.url != null && !candidate.url.trim().isEmpty())
            target.url = candidate.url.trim();
        if (candidate.notes != null && !candidate.notes.trim().isEmpty())
            target.notes = candidate.notes;
        if (candidate.tags != null && !candidate.tags.isEmpty())
            target.tags = new ArrayList<>(candidate.tags);
        if (normalizeCategory(target.category).isEmpty()
                && !normalizeCategory(candidate.category).isEmpty())
            target.category = normalizeCategory(candidate.category);
        target.updatedAt = nowIso();
        normalizeAccounts(target);
        ensureCategory(data, target.category);
        data.updatedAt = nowIso();
        r.entry = target;
        return r;
    }

    /** True when the credential material differs between two versions
     *  of an entry: any account password changed, or accounts were
     *  added/removed. Username-only or metadata edits return false.
     *  Drives the trash-the-old-cloud-file rule on password update. */
    public static boolean passwordsChanged(Entry oldE, Entry newE) {
        if (oldE == null || newE == null) return oldE != newE;
        Entry o = cloneEntry(oldE), n = cloneEntry(newE);
        List<String> op = new ArrayList<>(), np = new ArrayList<>();
        for (Account a : o.accounts) op.add(a.password);
        for (Account a : n.accounts) np.add(a.password);
        Collections.sort(op); Collections.sort(np);
        return !op.equals(np);
    }

    /** Re-apply edits made while a sync was in flight. {@code base} is
     *  the snapshot the sync started from, {@code current} the live
     *  vault now, {@code merged} the sync result. Entries/records
     *  added or changed in current (vs base) overwrite merged; ones
     *  deleted in current are removed from merged. Returns the ids
     *  that now differ from the cloud (changed/added entry ids in
     *  {@code changedEntryIds}, deleted in {@code deletedEntryIds},
     *  same for TOTP) so the caller can queue them as pending instead
     *  of letting the sync result silently revert the user's edit. */
    public static int reapplyConcurrentChanges(VaultData base, VaultData current,
            VaultData merged, Set<String> changedEntryIds,
            Set<String> deletedEntryIds, Set<String> changedTotpIds,
            Set<String> deletedTotpIds) throws Exception {
        int count = 0;
        Map<String,Entry> baseE = new HashMap<>(), curE = new HashMap<>();
        for (Entry e : base.entries) baseE.put(e.id, e);
        for (Entry e : current.entries) curE.put(e.id, e);
        for (Entry e : current.entries) {
            Entry b = baseE.get(e.id);
            if (b == null || !entryHash(b).equals(entryHash(e))) {
                merged.entries.removeIf(x -> x.id.equals(e.id));
                merged.entries.add(cloneEntry(e));
                changedEntryIds.add(e.id); count++;
            }
        }
        for (String id : baseE.keySet())
            if (!curE.containsKey(id)) {
                merged.entries.removeIf(x -> x.id.equals(id));
                deletedEntryIds.add(id); count++;
            }
        Map<String,TotpRecord> baseT = new HashMap<>(), curT = new HashMap<>();
        if (base.totps != null) for (TotpRecord r : base.totps) baseT.put(r.id, r);
        if (current.totps != null) for (TotpRecord r : current.totps) curT.put(r.id, r);
        if (merged.totps == null) merged.totps = new ArrayList<>();
        for (TotpRecord r : curT.values()) {
            TotpRecord b = baseT.get(r.id);
            if (b == null || !totpHash(b).equals(totpHash(r))) {
                merged.totps.removeIf(x -> x.id.equals(r.id));
                merged.totps.add(cloneTotpRecord(r));
                changedTotpIds.add(r.id); count++;
            }
        }
        for (String id : baseT.keySet())
            if (!curT.containsKey(id)) {
                merged.totps.removeIf(x -> x.id.equals(id));
                deletedTotpIds.add(id); count++;
            }
        if (current.categories != null)
            for (String c : current.categories) ensureCategory(merged, c);
        return count;
    }

    /** Quick-add used by generator page: validate, trim, then upsert
     *  (same title+account overwrites the password instead of creating
     *  a duplicate). Returns null if title/password empty. */
    public static UpsertResult quickAddEntryResult(VaultData data, String title,
            String username, String password, String url, String category) {
        String t = title == null ? "" : title.trim();
        if (t.isEmpty() || password == null || password.isEmpty()) return null;
        Entry e = new Entry();
        e.title = t;
        e.username = username == null ? "" : username.trim();
        e.password = password;
        e.accounts.add(new Account(e.username, e.password));
        e.url = url == null ? "" : url.trim();
        String cat = category == null ? "" : category.trim();
        e.category = normalizeCategory(cat);
        e.updatedAt = nowIso();
        return upsertNewEntry(data, e);
    }
    public static Entry quickAddEntry(VaultData data, String title, String username,
                                      String password, String url, String category) {
        UpsertResult r = quickAddEntryResult(data, title, username, password, url, category);
        return r == null ? null : r.entry;
    }

    // ---------- TOTP (RFC 6238) ----------
    /** Parsed TOTP parameters. secret is normalized Base32 (uppercase,
     *  no spaces/padding); algorithm is SHA1/SHA256/SHA512. */
    public static final class TotpConfig {
        public String label = "", issuer = "", secret = "", algorithm = "SHA1";
        public int digits = 6, period = 30;
    }

    /** Parse user input into the canonical stored form:
     *  otpauth://totp/{label}?secret={BASE32}&issuer={issuer}
     *  &algorithm=SHA1|SHA256|SHA512&digits=6|8&period=30
     *  Accepts an otpauth://totp/... link or a bare Base32 secret
     *  (spaces / hyphens / lowercase tolerated). Returns "" for blank
     *  input (no TOTP); throws IllegalArgumentException with a
     *  user-readable reason for anything invalid. */
    public static String parseTotpInput(String input) {
        if (input == null || input.trim().isEmpty()) return "";
        return totpToUri(parseTotpConfig(input));
    }

    /** Parse an otpauth link or bare Base32 secret into parameters.
     *  Throws IllegalArgumentException with a readable reason. */
    public static TotpConfig parseTotpConfig(String input) {
        if (input == null || input.trim().isEmpty())
            throw new IllegalArgumentException("TOTP 密钥为空");
        String s = input.trim();
        TotpConfig c = new TotpConfig();
        if (s.toLowerCase(Locale.ROOT).startsWith("otpauth://")) {
            String rest = s.substring("otpauth://".length());
            int slash = rest.indexOf('/');
            String type = slash < 0 ? rest : rest.substring(0, slash);
            if (!"totp".equalsIgnoreCase(type))
                throw new IllegalArgumentException("只支持 TOTP 验证，不支持 " + type);
            String tail = slash < 0 ? "" : rest.substring(slash + 1);
            int q = tail.indexOf('?');
            String rawLabel = q < 0 ? tail : tail.substring(0, q);
            String query = q < 0 ? "" : tail.substring(q + 1);
            c.label = urlDecode(rawLabel).trim();
            Map<String,String> params = new LinkedHashMap<>();
            for (String pair : query.split("&")) {
                if (pair.isEmpty()) continue;
                int eq = pair.indexOf('=');
                String k = (eq < 0 ? pair : pair.substring(0, eq)).trim().toLowerCase(Locale.ROOT);
                String v = eq < 0 ? "" : urlDecode(pair.substring(eq + 1));
                params.put(k, v);
            }
            c.secret = normalizeBase32Secret(params.getOrDefault("secret", ""));
            c.issuer = params.getOrDefault("issuer", "").trim();
            if (c.issuer.isEmpty() && c.label.contains(":"))
                c.issuer = c.label.substring(0, c.label.indexOf(':')).trim();
            String algo = params.getOrDefault("algorithm", "SHA1")
                .trim().toUpperCase(Locale.ROOT).replace("-", "").replace("_", "");
            if (!algo.equals("SHA1") && !algo.equals("SHA256") && !algo.equals("SHA512"))
                throw new IllegalArgumentException("不支持的 TOTP 算法：" + params.get("algorithm"));
            c.algorithm = algo;
            c.digits = parseTotpInt(params.get("digits"), 6, "位数");
            if (c.digits != 6 && c.digits != 8)
                throw new IllegalArgumentException("TOTP 位数只支持 6 或 8");
            c.period = parseTotpInt(params.get("period"), 30, "周期");
            if (c.period < 1 || c.period > 3600)
                throw new IllegalArgumentException("TOTP 周期不合法");
        } else if (s.contains("://")) {
            throw new IllegalArgumentException("不是 otpauth://totp 链接，也不是 Base32 密钥");
        } else {
            c.secret = normalizeBase32Secret(s);
        }
        // Validate the secret really decodes (and is not trivially short).
        byte[] key = base32Decode(c.secret);
        if (key.length < 5)
            throw new IllegalArgumentException("TOTP 密钥太短");
        return c;
    }

    private static int parseTotpInt(String v, int def, String what) {
        if (v == null || v.trim().isEmpty()) return def;
        try { return Integer.parseInt(v.trim()); }
        catch (NumberFormatException e) {
            throw new IllegalArgumentException("TOTP " + what + "不合法：" + v.trim());
        }
    }

    /** Canonical otpauth URI for parsed parameters (stored form). */
    public static String totpToUri(TotpConfig c) {
        return "otpauth://totp/" + urlEncode(c.label == null ? "" : c.label)
            + "?secret=" + c.secret
            + "&issuer=" + urlEncode(c.issuer == null ? "" : c.issuer)
            + "&algorithm=" + c.algorithm
            + "&digits=" + c.digits
            + "&period=" + c.period;
    }

    /** Fill label/issuer from the entry name when the pasted secret had
     *  none, so the stored URI still identifies the account elsewhere. */
    public static String ensureTotpLabel(String totpUri, String name) {
        if (totpUri == null || totpUri.isEmpty() || name == null || name.trim().isEmpty())
            return totpUri == null ? "" : totpUri;
        try {
            TotpConfig c = parseTotpConfig(totpUri);
            boolean changed = false;
            if (c.label.isEmpty()) { c.label = name.trim(); changed = true; }
            if (c.issuer.isEmpty()) { c.issuer = name.trim(); changed = true; }
            return changed ? totpToUri(c) : totpUri;
        } catch (IllegalArgumentException e) {
            return totpUri;
        }
    }

    /** Normalize a Base32 secret: strip spaces/hyphens/padding, uppercase.
     *  Throws IllegalArgumentException on illegal characters/length. */
    public static String normalizeBase32Secret(String secret) {
        if (secret == null) throw new IllegalArgumentException("缺少 TOTP 密钥（secret）");
        String s = secret.replaceAll("[\\s\\-]", "").toUpperCase(Locale.ROOT);
        while (s.endsWith("=")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) throw new IllegalArgumentException("缺少 TOTP 密钥（secret）");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (!((ch >= 'A' && ch <= 'Z') || (ch >= '2' && ch <= '7')))
                throw new IllegalArgumentException("TOTP 密钥含非法字符「" + ch + "」，应为 Base32（A-Z、2-7）");
        }
        int rem = s.length() % 8;
        if (rem == 1 || rem == 3 || rem == 6)
            throw new IllegalArgumentException("TOTP 密钥长度不合法");
        return s;
    }

    /** RFC 4648 Base32 decode (no padding required). Input must already
     *  be normalized by normalizeBase32Secret. */
    public static byte[] base32Decode(String s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buffer = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            int v = (ch >= 'A' && ch <= 'Z') ? ch - 'A' : ch - '2' + 26;
            buffer = (buffer << 5) | v;
            bits += 5;
            if (bits >= 8) {
                bits -= 8;
                out.write((buffer >>> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    /** Current TOTP code for a stored otpauth URI (a bare Base32 secret
     *  also works) at the given epoch second, zero-padded to digits. */
    public static String totpCode(String totpUri, long epochSeconds) {
        TotpConfig c = parseTotpConfig(totpUri);
        long counter = Math.floorDiv(epochSeconds, c.period);
        byte[] msg = new byte[8];
        for (int i = 7; i >= 0; i--) { msg[i] = (byte) (counter & 0xFF); counter >>>= 8; }
        String macAlgo = c.algorithm.equals("SHA256") ? "HmacSHA256"
            : c.algorithm.equals("SHA512") ? "HmacSHA512" : "HmacSHA1";
        byte[] hash;
        try {
            Mac mac = Mac.getInstance(macAlgo);
            mac.init(new SecretKeySpec(base32Decode(c.secret), macAlgo));
            hash = mac.doFinal(msg);
        } catch (Exception e) {
            throw new IllegalStateException("TOTP 计算失败：" + e.getMessage());
        }
        int offset = hash[hash.length - 1] & 0x0F;
        int binary = ((hash[offset] & 0x7F) << 24)
            | ((hash[offset + 1] & 0xFF) << 16)
            | ((hash[offset + 2] & 0xFF) << 8)
            | (hash[offset + 3] & 0xFF);
        int mod = c.digits == 8 ? 100_000_000 : 1_000_000;
        return String.format(Locale.ROOT, "%0" + c.digits + "d", binary % mod);
    }

    /** Seconds until the code rolls over (1..period; at an exact
     *  boundary the fresh code has the full period left). */
    public static int totpRemaining(int period, long epochSeconds) {
        if (period < 1) throw new IllegalArgumentException("TOTP 周期不合法");
        return period - (int) Math.floorMod(epochSeconds, period);
    }
    public static int totpRemaining(String totpUri, long epochSeconds) {
        return totpRemaining(parseTotpConfig(totpUri).period, epochSeconds);
    }

    /** Group a code for display: 123456 -> "123 456", 8 digits -> "1234 5678". */
    public static String formatTotpCode(String code) {
        if (code == null || code.length() < 4) return code == null ? "" : code;
        int half = code.length() / 2;
        return code.substring(0, half) + " " + code.substring(half);
    }

    /** TOTP records sorted by name, for the TOTP tab. Records whose
     *  stored URI is unparseable are kept (the UI shows an error row)
     *  so a bad synced value is visible, not hidden. */
    public static List<TotpRecord> sortedTotpRecords(List<TotpRecord> records) {
        List<TotpRecord> out = new ArrayList<>();
        if (records != null) for (TotpRecord r : records) if (r != null) out.add(r);
        Collections.sort(out, new Comparator<TotpRecord>() {
            public int compare(TotpRecord a, TotpRecord b) {
                return (a.name == null ? "" : a.name)
                    .compareToIgnoreCase(b.name == null ? "" : b.name);
            }
        });
        return out;
    }

    /** Quick-add from the TOTP tab: name + otpauth link / Base32 secret
     *  creates an independent TotpRecord only (never a vault entry);
     *  account name taken from the otpauth label when present. Returns
     *  null if the name is blank; throws IllegalArgumentException for
     *  an invalid secret. */
    public static TotpRecord quickAddTotpRecord(VaultData data, String name, String totpInput) {
        String t = name == null ? "" : name.trim();
        if (t.isEmpty()) return null;
        String uri = parseTotpInput(totpInput);
        if (uri.isEmpty()) throw new IllegalArgumentException("请粘贴 TOTP 密钥或 otpauth 链接");
        TotpConfig c = parseTotpConfig(uri);
        TotpRecord r = new TotpRecord();
        r.name = t;
        r.account = c.label.contains(":")
            ? c.label.substring(c.label.indexOf(':') + 1).trim() : "";
        r.totp = ensureTotpLabel(uri, t);
        r.createdAt = nowIso(); r.updatedAt = r.createdAt;
        if (data.totps == null) data.totps = new ArrayList<>();
        data.totps.add(r);
        data.updatedAt = nowIso();
        return r;
    }

    /** Vault entries whose title matches a TOTP record name under the
     *  same normalization as search (NFKC fullwidth->halfwidth,
     *  zero-width/BOM stripped, whitespace incl. NBSP collapsed,
     *  case-insensitive), so names that look identical but carry
     *  invisible/fullwidth characters from a QR issuer or an IME
     *  still match. Exact after normalization, never partial, so
     *  different names never mis-match. Empty when the name is
     *  blank or nothing matches. */
    public static List<Entry> matchingVaultEntries(VaultData data, String totpName) {
        List<Entry> out = new ArrayList<>();
        String name = normalizeSearch(totpName);
        if (data == null || name.isEmpty() || data.entries == null) return out;
        for (Entry e : data.entries)
            if (e != null && normalizeSearch(e.title).equals(name))
                out.add(e);
        return out;
    }

    /** Fields to auto-fill from a scanned QR code: {name, otpauthUri}.
     *  Name comes from the issuer, else the label's issuer part, else
     *  the label; a bare Base32 secret yields an empty name. Returns
     *  null when the scanned text is not a valid TOTP secret/link, so
     *  the caller can say so and leave manual paste untouched. */
    public static String[] totpFieldsFromQr(String content) {
        if (content == null || content.trim().isEmpty()) return null;
        try {
            String uri = parseTotpInput(content.trim());
            if (uri.isEmpty()) return null;
            TotpConfig c = parseTotpConfig(uri);
            String name = !c.issuer.isEmpty() ? c.issuer
                : c.label.contains(":")
                    ? c.label.substring(0, c.label.indexOf(':')).trim()
                    : c.label.trim();
            return new String[]{name, uri};
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Account part of an otpauth label ("Issuer:account"), "" if none
     *  or the stored value is unparseable (migration must not lose it). */
    static String totpLabelAccount(String totpUri) {
        try {
            String label = parseTotpConfig(totpUri).label;
            return label.contains(":")
                ? label.substring(label.indexOf(':') + 1).trim() : "";
        } catch (Exception e) { return ""; }
    }

    /** Deterministic record id for a TOTP split out of an entry that
     *  stays in the vault: first 32 hex chars of sha256("totp:"+entryId).
     *  Both ends derive the same id, so migrating on either device (or
     *  both) never duplicates the record. */
    public static String migratedTotpRecordId(String entryId) {
        try {
            return sha256Hex(("totp:" + entryId).getBytes(StandardCharsets.UTF_8))
                .substring(0, 32);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Outcome of migrateTotpRecords. removedEntries/clearedEntries are
     *  clones of the entries as they were before migration (title /
     *  updatedAt), for cloud tombstone/trash handling by the caller. */
    public static final class TotpMigrationResult {
        public int created, removedEntriesCount, clearedEntriesCount;
        public final List<Entry> removedEntries = new ArrayList<>();
        public final List<Entry> clearedEntries = new ArrayList<>();
        public final List<TotpRecord> createdRecords = new ArrayList<>();
        public boolean changed() {
            return created > 0 || removedEntriesCount > 0 || clearedEntriesCount > 0;
        }
    }

    /** True when an entry carries nothing but its TOTP: every account
     *  password empty, url/notes/tags empty, not a favorite. Such an
     *  entry moves wholly into a TotpRecord; anything else stays in
     *  the vault with its Totp field cleared. */
    public static boolean isTotpOnlyEntry(Entry e) {
        normalizeAccounts(e);
        if (e.favorite) return false;
        if (e.password != null && !e.password.isEmpty()) return false;
        for (Account a : e.accounts)
            if (a.password != null && !a.password.isEmpty()) return false;
        if (e.url != null && !e.url.trim().isEmpty()) return false;
        if (e.notes != null && !e.notes.trim().isEmpty()) return false;
        if (e.tags != null) for (String t : e.tags)
            if (t != null && !t.trim().isEmpty()) return false;
        return true;
    }

    /** Move every entry-carried TOTP into independent TotpRecords.
     *  Idempotent and lossless: a TOTP-only entry leaves the vault and
     *  its record keeps the entry Id; an entry with real content stays,
     *  its Totp is cleared and updatedAt bumped, and the record id is
     *  the deterministic migratedTotpRecordId. A record with the same
     *  Id, or the same Name+Totp, is never duplicated. Run after
     *  unlock-load, after sync merge, and after import/decode-import;
     *  the caller persists and, for removed entries that were synced,
     *  registers pendingDeletions so the cloud entry file moves to
     *  trash with a tombstone. */
    public static TotpMigrationResult migrateTotpRecords(VaultData data) {
        TotpMigrationResult result = new TotpMigrationResult();
        if (data == null) return result;
        if (data.entries == null) data.entries = new ArrayList<>();
        if (data.totps == null) data.totps = new ArrayList<>();
        data.totps.removeIf(r -> r == null);
        for (TotpRecord r : data.totps) {
            if (r.id == null || r.id.isEmpty())
                r.id = UUID.randomUUID().toString().replace("-", "");
            if (r.name == null) r.name = "";
            if (r.account == null) r.account = "";
            if (r.totp == null) r.totp = "";
            if (r.createdAt == null || r.createdAt.isEmpty()) r.createdAt = nowIso();
            if (r.updatedAt == null || r.updatedAt.isEmpty()) r.updatedAt = r.createdAt;
        }
        for (Entry e : new ArrayList<>(data.entries)) {
            if (e == null) continue;
            if (e.totp == null || e.totp.trim().isEmpty()) { e.totp = ""; continue; }
            normalizeAccounts(e);
            boolean totpOnly = isTotpOnlyEntry(e);
            String recordId = totpOnly ? e.id : migratedTotpRecordId(e.id);
            boolean exists = false;
            for (TotpRecord r : data.totps) {
                if (recordId.equals(r.id)
                        || (e.title.equals(r.name) && e.totp.equals(r.totp))) {
                    exists = true; break;
                }
            }
            if (!exists) {
                TotpRecord r = new TotpRecord();
                r.id = recordId;
                r.name = e.title;
                String firstUser = e.accounts.isEmpty() ? ""
                    : (e.accounts.get(0).username == null
                        ? "" : e.accounts.get(0).username.trim());
                r.account = !firstUser.isEmpty() ? firstUser
                    : totpLabelAccount(e.totp);
                r.totp = e.totp;
                r.createdAt = e.createdAt == null || e.createdAt.isEmpty()
                    ? nowIso() : e.createdAt;
                r.updatedAt = e.updatedAt == null || e.updatedAt.isEmpty()
                    ? r.createdAt : e.updatedAt;
                data.totps.add(r);
                result.created++;
                result.createdRecords.add(cloneTotpRecord(r));
            }
            if (totpOnly) {
                result.removedEntries.add(cloneEntry(e));
                data.entries.remove(e);
                result.removedEntriesCount++;
            } else {
                result.clearedEntries.add(cloneEntry(e));
                e.totp = "";
                e.updatedAt = nowIso();
                result.clearedEntriesCount++;
            }
        }
        if (result.changed()) data.updatedAt = nowIso();
        return result;
    }

    // ---------- TOTP deletion policy ----------
    /** How a TOTP deletion must be confirmed: fingerprint / device
     *  credential when available, otherwise the master password. */
    public enum TotpDeleteAuth { BIOMETRIC, MASTER_PASSWORD }
    public static TotpDeleteAuth totpDeleteAuthMethod(boolean authAvailable) {
        return authAvailable ? TotpDeleteAuth.BIOMETRIC
            : TotpDeleteAuth.MASTER_PASSWORD;
    }
    /** Master-password fallback check for TOTP deletion. */
    public static boolean verifyMasterPassword(char[] master, String input) {
        if (master == null || input == null || input.isEmpty()) return false;
        return MessageDigest.isEqual(
            new String(master).getBytes(StandardCharsets.UTF_8),
            input.getBytes(StandardCharsets.UTF_8));
    }
    /** Pending TOTP deletion value: deletedAt, optionally followed by
     *  "\n" + record name so the tombstone/trash file keeps its title
     *  after the record itself is gone. Plain deletedAt also parses. */
    static String pendingTotpDeletionValue(String deletedAt, String name) {
        return name == null || name.isEmpty() ? deletedAt : deletedAt + "\n" + name;
    }
    static String pendingTotpDeletedAt(String value) {
        if (value == null) return "";
        int nl = value.indexOf('\n');
        return nl < 0 ? value : value.substring(0, nl);
    }
    static String pendingTotpTitle(String value) {
        if (value == null) return "";
        int nl = value.indexOf('\n');
        return nl < 0 ? "" : value.substring(nl + 1);
    }
    /** Delete one TOTP record locally and queue its cloud deletion
     *  (tombstone + trash move on next sync; offline queue retries).
     *  Caller must have authenticated first (see totpDeleteAuthMethod),
     *  then persists vault + sync state and triggers sync. Returns the
     *  deleted record, or null if it was not found. */
    public static TotpRecord deleteTotpRecord(VaultData data, SyncState state, String id) {
        if (data == null || data.totps == null || id == null) return null;
        TotpRecord found = null;
        for (TotpRecord r : data.totps) if (id.equals(r.id)) { found = r; break; }
        if (found == null) return null;
        data.totps.remove(found);
        data.updatedAt = nowIso();
        if (state != null) {
            state.pendingTotpDeletions.put(id,
                pendingTotpDeletionValue(nowIso(), found.name));
            state.pendingTotpUploads.remove(id);
        }
        return found;
    }

    private static String urlEncode(String s) {
        StringBuilder sb = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int v = b & 0xFF;
            boolean unreserved = (v >= 'A' && v <= 'Z') || (v >= 'a' && v <= 'z')
                || (v >= '0' && v <= '9') || v == '-' || v == '_' || v == '.' || v == '~';
            if (unreserved) sb.append((char) v);
            else sb.append(String.format(Locale.ROOT, "%%%02X", v));
        }
        return sb.toString();
    }
    private static String urlDecode(String s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '%' && i + 2 < s.length()) {
                try {
                    out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                    i += 2;
                    continue;
                } catch (NumberFormatException ignored) { /* keep literal % */ }
            }
            if (ch == '+') { out.write(' '); continue; }
            byte[] bytes = String.valueOf(ch).getBytes(StandardCharsets.UTF_8);
            out.write(bytes, 0, bytes.length);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    // ---------- search ----------
    /** Normalize for search: NFKC (fullwidth->halfwidth), strip zero-width
     *  / BOM characters some IMEs insert, collapse whitespace, lowercase.
     *  Case never affects matching: "Apple", "apple", "APPLE" all match. */
    public static String normalizeSearch(String s) {
        if (s == null) return "";
        String n = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC);
        n = n.replaceAll("[\u200B-\u200D\uFEFF\u00AD]", "");
        return n.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
    /** Entry title only (Malan's rule: 搜索只搜索条目名称，不搜索账户名
     *  或密码等信息), case-insensitive partial match. Empty query
     *  matches everything. */
    public static boolean matchesSearch(Entry e, String query) {
        String q = normalizeSearch(query);
        if (q.isEmpty()) return true;
        return normalizeSearch(e.title).contains(q);
    }
    /** Category/favorites filter combined with search. "全部" = no
     *  category restriction, so searching under 全部 finds every match. */
    public static List<Entry> filterEntries(List<Entry> entries, String query,
                                            String categoryFilter, boolean favoritesOnly) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            if (favoritesOnly && !e.favorite) continue;
            if (!favoritesOnly && categoryFilter != null
                    && !"全部".equals(categoryFilter)
                    && !normalizeCategory(e.category).equals(categoryFilter)) continue;
            if (!matchesSearch(e, query)) continue;
            out.add(e);
        }
        return out;
    }

    // ---------- categories (folders) ----------
    /** Legacy default folder name; migrated to uncategorized (""). */
    public static final String DEFAULT_CATEGORY = "默认";

    /** "" means uncategorized. The old 默认 folder no longer exists:
     *  entries filed under it migrate to uncategorized. */
    public static String normalizeCategory(String name) {
        String c = name == null ? "" : name.trim();
        return DEFAULT_CATEGORY.equals(c) ? "" : c;
    }

    /** All categories: managed list, then any category used by entries
     *  (e.g. synced from desktop), de-duplicated. No default folder. */
    public static List<String> allCategories(VaultData data) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (data.categories != null) for (String c : data.categories) {
            String n = normalizeCategory(c);
            if (!n.isEmpty()) out.add(n);
        }
        for (Entry e : data.entries) {
            String n = normalizeCategory(e.category);
            if (!n.isEmpty()) out.add(n);
        }
        return new ArrayList<>(out);
    }
    public static boolean ensureCategory(VaultData data, String name) {
        String c = normalizeCategory(name);
        if (c.isEmpty()) return false;
        if (data.categories == null) data.categories = new ArrayList<>();
        for (String x : data.categories) if (x.equals(c)) return false;
        data.categories.add(c);
        return true;
    }
    /** Add a category. Returns false if blank or already exists. */
    public static boolean addCategory(VaultData data, String name) {
        String c = normalizeCategory(name);
        if (c.isEmpty() || allCategories(data).contains(c)) return false;
        return ensureCategory(data, c);
    }
    /** Rename a category; entries move with it (updatedAt bumped so the
     *  change syncs). Renaming onto an existing category merges. Returns
     *  number of entries moved, or -1 if invalid. */
    public static int renameCategory(VaultData data, String oldName, String newName) {
        String o = normalizeCategory(oldName);
        String n = normalizeCategory(newName);
        if (o.isEmpty() || n.isEmpty() || o.equals(n)) return -1;
        if (!allCategories(data).contains(o)) return -1;
        int moved = 0;
        for (Entry e : data.entries) if (o.equals(e.category)) {
            e.category = n; e.updatedAt = nowIso(); moved++;
        }
        if (data.categories != null) data.categories.remove(o);
        ensureCategory(data, n);
        data.updatedAt = nowIso();
        return moved;
    }
    /** Delete a category; its entries become uncategorized (never deleted).
     *  Returns number of entries moved, or -1 if invalid. */
    public static int deleteCategory(VaultData data, String name) {
        String c = normalizeCategory(name);
        if (c.isEmpty()) return -1;
        if (!allCategories(data).contains(c)) return -1;
        int moved = 0;
        for (Entry e : data.entries) if (c.equals(e.category)) {
            e.category = ""; e.updatedAt = nowIso(); moved++;
        }
        if (data.categories != null) data.categories.remove(c);
        data.updatedAt = nowIso();
        return moved;
    }
    /** Move one entry into a category folder (created if new);
     *  empty/默认 name moves it to uncategorized. */
    public static boolean moveEntryToCategory(VaultData data, Entry e, String name) {
        String c = normalizeCategory(name);
        if (e == null) return false;
        e.category = c;
        e.updatedAt = nowIso();
        ensureCategory(data, c);
        data.updatedAt = nowIso();
        return true;
    }

    public static String nowIso() { return Instant.now().toString(); }
    public static long isoToMillis(String s) {
        if (s == null || s.isEmpty()) return 0;
        try { return OffsetDateTime.parse(s).toInstant().toEpochMilli(); }
        catch (Exception e) {
            try { return Instant.parse(s).toEpochMilli(); } catch (Exception e2) { return 0; }
        }
    }

    public static final class WrongPasswordException extends Exception {
        public WrongPasswordException() { super("主密码不正确"); }
        public WrongPasswordException(String msg) { super(msg); }
    }
    /** Etag compare form: strip W/ prefix and quotes (PROPFIND vs PUT
     *  response formats differ; mismatch must not fake a remote change). */
    public static String normalizeEtag(String etag) {
        if (etag == null) return "";
        String e = etag.trim();
        if (e.startsWith("W/") || e.startsWith("w/")) e = e.substring(2).trim();
        if (e.length() >= 2 && e.startsWith("\"") && e.endsWith("\""))
            e = e.substring(1, e.length() - 1);
        return e;
    }

    // ---------- crypto ----------
    public static final int ITERATIONS = 600_000;
    private static final SecureRandom RNG = new SecureRandom();

    /** PBKDF2-HMAC-SHA256 implemented manually (identical output to .NET
     *  Rfc2898DeriveBytes.Pbkdf2). Iteration buffers are reused instead of
     *  allocating a fresh byte[] per round (600k allocations per file);
     *  the derivation itself — algorithm and iteration count — is unchanged. */
    public static byte[] pbkdf2(char[] password, byte[] salt, int iterations, int dkLen) throws Exception {
        byte[] pw = new String(password).getBytes(StandardCharsets.UTF_8);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(pw, "HmacSHA256"));
        int hLen = mac.getMacLength();
        byte[] dk = new byte[dkLen];
        byte[] u = new byte[hLen];
        byte[] t = new byte[hLen];
        byte[] blockNum = new byte[4];
        int blocks = (dkLen + hLen - 1) / hLen;
        for (int block = 1; block <= blocks; block++) {
            blockNum[0] = (byte)(block >>> 24); blockNum[1] = (byte)(block >>> 16);
            blockNum[2] = (byte)(block >>> 8); blockNum[3] = (byte) block;
            mac.update(salt);
            mac.update(blockNum);
            mac.doFinal(u, 0);
            System.arraycopy(u, 0, t, 0, hLen);
            for (int i = 1; i < iterations; i++) {
                mac.update(u, 0, hLen);
                mac.doFinal(u, 0);
                for (int j = 0; j < hLen; j++) t[j] ^= u[j];
            }
            System.arraycopy(t, 0, dk, (block - 1) * hLen, Math.min(hLen, dkLen - (block - 1) * hLen));
        }
        Arrays.fill(pw, (byte) 0);
        Arrays.fill(u, (byte) 0);
        Arrays.fill(t, (byte) 0);
        return dk;
    }

    public static byte[] encryptVault(VaultData data, char[] password) throws Exception {
        byte[] salt = new byte[16]; RNG.nextBytes(salt);
        byte[] nonce = new byte[12]; RNG.nextBytes(nonce);
        byte[] key = pbkdf2(password, salt, ITERATIONS, 32);
        try {
            byte[] plain = Json.write(vaultToJson(data)).getBytes(StandardCharsets.UTF_8);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            byte[] combined = c.doFinal(plain); // ciphertext||tag, same as .NET concatenation
            Map<String,Object> env = new LinkedHashMap<>();
            env.put("Magic", "MALANVAULT1");
            env.put("Version", 1);
            env.put("Kdf", "PBKDF2-HMAC-SHA256");
            env.put("Iterations", ITERATIONS);
            env.put("Salt", Base64.getEncoder().encodeToString(salt));
            env.put("Nonce", Base64.getEncoder().encodeToString(nonce));
            env.put("Ciphertext", Base64.getEncoder().encodeToString(combined));
            env.put("UpdatedAt", data.updatedAt);
            // Compact envelope (same fields/format; JSON whitespace was
            // ~30% of a small entry file's upload size). Both ends parse
            // JSON, so pretty vs compact is invisible to readers.
            return Json.write(env).getBytes(StandardCharsets.UTF_8);
        } finally { Arrays.fill(key, (byte) 0); }
    }

    public static VaultData decryptVault(byte[] bytes, char[] password) throws Exception {
        Object parsed;
        try { parsed = Json.parse(new String(bytes, StandardCharsets.UTF_8)); }
        catch (Exception e) { throw new IOException("保险库文件损坏或格式不对"); }
        if (!(parsed instanceof Map)) throw new IOException("保险库文件损坏");
        Map<String,Object> env = castMap(parsed);
        if (!"MALANVAULT1".equals(str(env, "Magic"))) throw new IOException("不是 SevenfVault 保险库文件");
        byte[] salt = Base64.getDecoder().decode(str(env, "Salt"));
        byte[] nonce = Base64.getDecoder().decode(str(env, "Nonce"));
        byte[] combined = Base64.getDecoder().decode(str(env, "Ciphertext"));
        int iterations = env.get("Iterations") instanceof Number ? ((Number) env.get("Iterations")).intValue() : ITERATIONS;
        if (combined.length < 16) throw new IOException("保险库文件损坏");
        byte[] key = pbkdf2(password, salt, iterations, 32);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            byte[] plain;
            try { plain = c.doFinal(combined); }
            catch (AEADBadTagException e) { throw new WrongPasswordException(); }
            Object dataObj = Json.parse(new String(plain, StandardCharsets.UTF_8));
            if (!(dataObj instanceof Map)) throw new IOException("保险库内容损坏");
            return vaultFromJson(castMap(dataObj));
        } finally { Arrays.fill(key, (byte) 0); }
    }

    /** Decode a downloaded vault file to plaintext JSON. Wrong password -> WrongPasswordException.
     *  Does not touch the current vault; caller decides whether to import. */
    public static String decodeToPlaintextJson(byte[] bytes, char[] password) throws Exception {
        VaultData d = decryptVault(bytes, password);
        return Json.writePretty(vaultToJson(d));
    }

    /** Human-readable plaintext list for the decode screen: entries
     *  plus an independent TOTP-record section. */
    public static String plaintextEntriesText(VaultData d) {
        if ("tombstone".equals(d.kind) || "totp-tombstone".equals(d.kind)) {
            boolean totp = "totp-tombstone".equals(d.kind);
            return "这是" + (totp ? " TOTP " : "") + "删除标记（墓碑）文件，不含"
                + (totp ? " TOTP 密钥" : "账号密码") + "。\n"
                + (d.deletedTitle.isEmpty() ? "" : "标题：" + d.deletedTitle + "\n")
                + (totp ? "TOTP 记录 " : "条目 ") + d.deletedId
                + " 已于 " + d.deletedAt + " 删除。\n";
        }
        StringBuilder sb = new StringBuilder();
        if ("entry".equals(d.kind)) sb.append("单个条目文件\n");
        if ("totp".equals(d.kind)) sb.append("单个 TOTP 记录文件\n");
        List<TotpRecord> records = d.totps == null
            ? new ArrayList<>() : sortedTotpRecords(d.totps);
        sb.append("共 ").append(d.entries.size()).append(" 条");
        if (!records.isEmpty())
            sb.append("，TOTP 记录 ").append(records.size()).append(" 条");
        sb.append("\n");
        for (Entry e : d.entries) {
            sb.append("\n【").append(e.title).append("】");
            if (e.favorite) sb.append("（收藏）");
            normalizeAccounts(e);
            if (e.accounts.isEmpty()) {
                sb.append("\n账号：").append(e.username);
                sb.append("\n密码：").append(e.password);
            } else {
                for (int i = 0; i < e.accounts.size(); i++) {
                    Account a = e.accounts.get(i);
                    String n = e.accounts.size() > 1 ? String.valueOf(i + 1) : "";
                    sb.append("\n账号").append(n).append("：").append(a.username);
                    sb.append("\n密码").append(n).append("：").append(a.password);
                }
            }
            if (!e.url.isEmpty()) sb.append("\n网址：").append(e.url);
            if (e.totp != null && !e.totp.isEmpty())
                sb.append("\nTOTP 密钥：").append(e.totp);
            sb.append("\n分类：").append(normalizeCategory(e.category).isEmpty() ? "未分类" : e.category);
            if (!e.tags.isEmpty()) sb.append("\n标签：").append(String.join("、", e.tags));
            if (!e.notes.isEmpty()) sb.append("\n备注：").append(e.notes);
            sb.append("\n");
        }
        if (!records.isEmpty()) {
            sb.append("\n独立 TOTP 记录（共 ").append(records.size()).append(" 条）\n");
            for (TotpRecord r : records) {
                sb.append("\n【").append(r.name).append("】");
                if (r.account != null && !r.account.isEmpty())
                    sb.append("\n账号：").append(r.account);
                sb.append("\nTOTP 密钥：").append(r.totp);
                sb.append("\n");
            }
        }
        return sb.toString();
    }

    /** Outcome of importing one decoded file into the current vault. */
    public static final class ImportEntryResult {
        public String outcome = ""; // added / updated / kept-local / rejected
        public Entry entry;         // entry now in the vault (null if none)
        public TotpRecord record;   // TOTP record now in the vault (null if none)
        public String message = "";
    }

    /** Merge one imported TOTP record: same Id, newer UpdatedAt wins,
     *  local newer/equal kept. An applied import is stamped now
     *  (explicit resurrection intent, beats an earlier tombstone).
     *  Returns added / updated / kept-local. */
    static String mergeImportedTotpRecord(VaultData data, TotpRecord incoming,
                                          ImportEntryResult r) {
        if (data.totps == null) data.totps = new ArrayList<>();
        for (int i = 0; i < data.totps.size(); i++) {
            TotpRecord local = data.totps.get(i);
            if (!local.id.equals(incoming.id)) continue;
            if (isoToMillis(incoming.updatedAt) > isoToMillis(local.updatedAt)) {
                incoming.updatedAt = nowIso();
                data.totps.set(i, incoming);
                data.updatedAt = nowIso();
                r.record = incoming;
                return "updated";
            }
            r.record = local;
            return "kept-local";
        }
        incoming.updatedAt = nowIso();
        data.totps.add(incoming);
        data.updatedAt = nowIso();
        r.record = incoming;
        return "added";
    }

    /** Merge a decoded single-entry or single-TOTP file into the
     *  current vault (never replaces the whole vault). Same Id: newer
     *  UpdatedAt wins; local newer/equal is kept and reported. A legacy
     *  entry file carrying a Totp is migrated on import: a TOTP-only
     *  entry becomes a record and never enters the vault list, an
     *  entry with content is imported cleared plus its record.
     *  Tombstone / whole-vault / empty files are rejected with a
     *  reason. Caller persists + syncs (queue entry/record uploads). */
    public static ImportEntryResult importDecodedEntry(VaultData data, VaultData decoded) {
        ImportEntryResult r = new ImportEntryResult();
        if (decoded == null
                || (!"entry".equals(decoded.kind) && !"totp".equals(decoded.kind))) {
            r.outcome = "rejected";
            r.message = decoded != null
                    && ("tombstone".equals(decoded.kind)
                        || "totp-tombstone".equals(decoded.kind))
                ? "这是删除标记（墓碑）文件，不含条目，不能导入。"
                : "这不是单个条目或 TOTP 文件，不能按单条导入。";
            return r;
        }
        if ("totp".equals(decoded.kind)) {
            if (decoded.totps == null || decoded.totps.isEmpty()) {
                r.outcome = "rejected"; r.message = "TOTP 文件里没有记录，不能导入。";
                return r;
            }
            TotpRecord incoming = cloneTotpRecord(decoded.totps.get(0));
            r.outcome = mergeImportedTotpRecord(data, incoming, r);
            r.message = "kept-local".equals(r.outcome)
                ? "本地 TOTP「" + r.record.name + "」版本较新或相同，未覆盖。"
                : "已导入 TOTP「" + incoming.name + "」到当前保险库。";
            return r;
        }
        if (decoded.entries.isEmpty()) {
            r.outcome = "rejected"; r.message = "条目文件里没有条目，不能导入。";
            return r;
        }
        // Migrate the incoming entry in isolation first: its TOTP (if
        // any) becomes a record; a TOTP-only entry leaves no entry.
        VaultData incomingVault = new VaultData();
        incomingVault.entries.add(cloneEntry(decoded.entries.get(0)));
        String incomingUpdatedAt = incomingVault.entries.get(0).updatedAt;
        migrateTotpRecords(incomingVault);
        // Migration bumps a cleared entry to now; restore the file's own
        // UpdatedAt so the newer-wins comparison stays honest (an applied
        // import is stamped now below anyway).
        for (Entry e : incomingVault.entries) e.updatedAt = incomingUpdatedAt;
        String recordOutcome = null;
        for (TotpRecord rec : incomingVault.totps)
            recordOutcome = mergeImportedTotpRecord(data, cloneTotpRecord(rec), r);
        if (incomingVault.entries.isEmpty()) {
            r.outcome = recordOutcome == null ? "rejected" : recordOutcome;
            r.message = "kept-local".equals(r.outcome)
                ? "本地 TOTP「" + r.record.name + "」版本较新或相同，未覆盖。"
                : "已导入 TOTP「" + r.record.name
                    + "」到当前保险库（原条目只有 TOTP，不进保险库列表）。";
            return r;
        }
        Entry incoming = incomingVault.entries.get(0);
        incoming.category = normalizeCategory(incoming.category);
        for (int i = 0; i < data.entries.size(); i++) {
            Entry local = data.entries.get(i);
            if (!local.id.equals(incoming.id)) continue;
            if (isoToMillis(incoming.updatedAt) > isoToMillis(local.updatedAt)) {
                // Explicit import is a resurrection intent: stamp it now so
                // a tombstone from an earlier deletion (deletedAt newer
                // than the file's UpdatedAt) cannot delete it again on
                // the upload sync.
                incoming.updatedAt = nowIso();
                data.entries.set(i, incoming);
                ensureCategory(data, incoming.category);
                data.updatedAt = nowIso();
                r.outcome = "updated"; r.entry = incoming;
                r.message = "已更新「" + incoming.title + "」（导入的版本较新）。"
                    + (r.record != null && !"kept-local".equals(recordOutcome)
                        ? "TOTP 已作为独立记录导入。" : "");
            } else {
                r.outcome = r.record != null && !"kept-local".equals(recordOutcome)
                    ? recordOutcome : "kept-local";
                r.entry = local;
                r.message = "kept-local".equals(r.outcome)
                    ? "本地「" + local.title + "」版本较新或相同，未覆盖。"
                    : "本地条目版本较新未覆盖，TOTP 已作为独立记录导入。";
            }
            return r;
        }
        // Same resurrection stamp for a re-imported deleted entry: its
        // file UpdatedAt predates the tombstone, so without this the
        // auto-upload sync resolves tombstone-wins and deletes it again.
        incoming.updatedAt = nowIso();
        data.entries.add(incoming);
        ensureCategory(data, incoming.category);
        data.updatedAt = nowIso();
        r.outcome = "added"; r.entry = incoming;
        r.message = "已导入「" + incoming.title + "」到当前保险库。"
            + (r.record != null && !"kept-local".equals(recordOutcome)
                ? "TOTP 已作为独立记录导入。" : "");
        return r;
    }

    public static String sha256Hex(byte[] bytes) throws Exception {
        byte[] h = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : h) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    // ---------- JSON mapping (PascalCase, same as desktop) ----------
    @SuppressWarnings("unchecked")
    static Map<String,Object> castMap(Object o) { return (Map<String,Object>) o; }
    static String str(Map<String,Object> m, String k) { Object v = m.get(k); return v == null ? "" : v.toString(); }
    static boolean bool(Map<String,Object> m, String k) { return Boolean.TRUE.equals(m.get(k)); }
    static int integer(Map<String,Object> m, String k, int def) {
        return m.get(k) instanceof Number ? ((Number) m.get(k)).intValue() : def;
    }

    static Map<String,Object> entryToJson(Entry e) {
        normalizeAccounts(e);
        Map<String,Object> em = new LinkedHashMap<>();
        em.put("Id", e.id); em.put("Title", e.title); em.put("Username", e.username);
        em.put("Password", e.password);
        List<Object> accs = new ArrayList<>();
        for (Account a : e.accounts) {
            Map<String,Object> am = new LinkedHashMap<>();
            am.put("Username", a.username); am.put("Password", a.password);
            accs.add(am);
        }
        em.put("Accounts", accs);
        em.put("Url", e.url); em.put("Notes", e.notes);
        em.put("Totp", e.totp == null ? "" : e.totp);
        em.put("Category", normalizeCategory(e.category)); em.put("Tags", new ArrayList<Object>(e.tags));
        em.put("Favorite", e.favorite); em.put("CreatedAt", e.createdAt); em.put("UpdatedAt", e.updatedAt);
        return em;
    }
    static Entry entryFromJson(Map<String,Object> em) {
        Entry e = new Entry();
        e.id = str(em, "Id"); if (e.id.isEmpty()) e.id = UUID.randomUUID().toString().replace("-", "");
        e.title = str(em, "Title"); e.username = str(em, "Username");
        e.password = str(em, "Password");
        Object accs = em.get("Accounts");
        if (accs instanceof List) for (Object o : (List<?>) accs) {
            if (!(o instanceof Map)) continue;
            Map<String,Object> am = castMap(o);
            e.accounts.add(new Account(str(am, "Username"), str(am, "Password")));
        }
        normalizeAccounts(e); // old single-account data -> first group
        e.url = str(em, "Url"); e.notes = str(em, "Notes");
        e.totp = str(em, "Totp"); // old data without Totp -> ""
        e.category = normalizeCategory(str(em, "Category"));
        Object tags = em.get("Tags");
        if (tags instanceof List) for (Object t : (List<?>) tags) if (t != null) e.tags.add(t.toString());
        e.favorite = bool(em, "Favorite");
        e.createdAt = str(em, "CreatedAt"); e.updatedAt = str(em, "UpdatedAt");
        return e;
    }
    /** Local-only change-detection hash of one entry's plaintext JSON. */
    public static String entryHash(Entry e) throws Exception {
        return sha256Hex(Json.write(entryToJson(e)).getBytes(StandardCharsets.UTF_8));
    }
    static Map<String,Object> totpRecordToJson(TotpRecord r) {
        Map<String,Object> rm = new LinkedHashMap<>();
        rm.put("Id", r.id); rm.put("Name", r.name == null ? "" : r.name);
        rm.put("Account", r.account == null ? "" : r.account);
        rm.put("Totp", r.totp == null ? "" : r.totp);
        rm.put("CreatedAt", r.createdAt); rm.put("UpdatedAt", r.updatedAt);
        return rm;
    }
    static TotpRecord totpRecordFromJson(Map<String,Object> rm) {
        TotpRecord r = new TotpRecord();
        r.id = str(rm, "Id");
        if (r.id.isEmpty()) r.id = UUID.randomUUID().toString().replace("-", "");
        r.name = str(rm, "Name"); r.account = str(rm, "Account");
        r.totp = str(rm, "Totp");
        r.createdAt = str(rm, "CreatedAt"); r.updatedAt = str(rm, "UpdatedAt");
        if (r.createdAt.isEmpty()) r.createdAt = nowIso();
        if (r.updatedAt.isEmpty()) r.updatedAt = r.createdAt;
        return r;
    }
    /** Local-only change-detection hash of one TOTP record's JSON. */
    public static String totpHash(TotpRecord r) throws Exception {
        return sha256Hex(Json.write(totpRecordToJson(r)).getBytes(StandardCharsets.UTF_8));
    }

    static Map<String,Object> vaultToJson(VaultData d) {
        Map<String,Object> m = new LinkedHashMap<>();
        m.put("Version", d.version);
        List<Object> entries = new ArrayList<>();
        for (Entry e : d.entries) entries.add(entryToJson(e));
        m.put("Entries", entries);
        List<Object> totps = new ArrayList<>();
        if (d.totps != null) for (TotpRecord r : d.totps)
            if (r != null) totps.add(totpRecordToJson(r));
        m.put("Totps", totps);
        Map<String,Object> nc = new LinkedHashMap<>();
        nc.put("Enabled", d.nextcloud.enabled); nc.put("ServerUrl", d.nextcloud.serverUrl);
        nc.put("Username", d.nextcloud.username); nc.put("AppPassword", d.nextcloud.appPassword);
        nc.put("RemotePath", d.nextcloud.remotePath); nc.put("AutoSync", d.nextcloud.autoSync);
        nc.put("IntervalMinutes", d.nextcloud.intervalMinutes);
        m.put("Nextcloud", nc);
        m.put("UpdatedAt", d.updatedAt);
        if ((d.kind == null || d.kind.isEmpty()) && d.categories != null && !d.categories.isEmpty())
            m.put("Categories", new ArrayList<Object>(d.categories));
        // Entry/tombstone sync files only; whole-vault files stay byte-shape
        // compatible with old versions (no Kind field). Readers default "".
        if (d.kind != null && !d.kind.isEmpty()) m.put("Kind", d.kind);
        if (d.deletedId != null && !d.deletedId.isEmpty()) m.put("DeletedId", d.deletedId);
        if (d.deletedAt != null && !d.deletedAt.isEmpty()) m.put("DeletedAt", d.deletedAt);
        if (d.deletedTitle != null && !d.deletedTitle.isEmpty()) m.put("DeletedTitle", d.deletedTitle);
        return m;
    }

    static VaultData vaultFromJson(Map<String,Object> m) {
        VaultData d = new VaultData();
        d.version = integer(m, "Version", 1);
        d.updatedAt = str(m, "UpdatedAt");
        d.kind = str(m, "Kind");
        d.deletedId = str(m, "DeletedId");
        d.deletedAt = str(m, "DeletedAt");
        d.deletedTitle = str(m, "DeletedTitle");
        Object entries = m.get("Entries");
        if (entries instanceof List) {
            for (Object o : (List<?>) entries) {
                if (!(o instanceof Map)) continue;
                d.entries.add(entryFromJson(castMap(o)));
            }
        }
        Object totps = m.get("Totps"); // old data without Totps -> empty
        if (totps instanceof List) {
            for (Object o : (List<?>) totps) {
                if (!(o instanceof Map)) continue;
                d.totps.add(totpRecordFromJson(castMap(o)));
            }
        }
        Object cats = m.get("Categories");
        if (cats instanceof List) for (Object o : (List<?>) cats)
            if (o != null && !normalizeCategory(o.toString()).isEmpty()) d.categories.add(normalizeCategory(o.toString()));
        Object ncObj = m.get("Nextcloud");
        if (ncObj instanceof Map) {
            Map<String,Object> nc = castMap(ncObj);
            d.nextcloud.enabled = bool(nc, "Enabled");
            d.nextcloud.serverUrl = str(nc, "ServerUrl");
            d.nextcloud.username = str(nc, "Username");
            d.nextcloud.appPassword = str(nc, "AppPassword");
            d.nextcloud.remotePath =
                NextcloudConfig.normalizeRemotePath(str(nc, "RemotePath"));
            d.nextcloud.autoSync = !nc.containsKey("AutoSync") || bool(nc, "AutoSync");
            d.nextcloud.intervalMinutes = integer(nc, "IntervalMinutes", 5);
        }
        return d;
    }

    // ---------- password generator (same charsets as desktop) ----------
    public static String generatePassword(int length, boolean upper, boolean lower, boolean digits, boolean symbols) {
        length = Math.max(4, Math.min(128, length));
        List<String> sets = new ArrayList<>();
        if (upper) sets.add("ABCDEFGHJKLMNPQRSTUVWXYZ");
        if (lower) sets.add("abcdefghijkmnpqrstuvwxyz");
        if (digits) sets.add("23456789");
        if (symbols) sets.add("!@#$%^&*()-_=+[]{};:,.<>?");
        if (sets.isEmpty()) sets.add("abcdefghijkmnpqrstuvwxyz23456789");
        StringBuilder all = new StringBuilder();
        for (String s : sets) all.append(s);
        char[] chars = new char[length];
        for (int i = 0; i < sets.size() && i < length; i++)
            chars[i] = sets.get(i).charAt(RNG.nextInt(sets.get(i).length()));
        for (int i = sets.size(); i < length; i++)
            chars[i] = all.charAt(RNG.nextInt(all.length()));
        for (int i = length - 1; i > 0; i--) {
            int j = RNG.nextInt(i + 1);
            char t = chars[i]; chars[i] = chars[j]; chars[j] = t;
        }
        return new String(chars);
    }

    public static String strengthLabel(String pw) {
        if (pw == null || pw.isEmpty()) return "空";
        int pool = 0;
        boolean lo=false, up=false, di=false, sy=false;
        for (char c : pw.toCharArray()) {
            if (Character.isLowerCase(c)) lo = true;
            else if (Character.isUpperCase(c)) up = true;
            else if (Character.isDigit(c)) di = true;
            else sy = true;
        }
        if (lo) pool += 26; if (up) pool += 26; if (di) pool += 10; if (sy) pool += 32;
        double bits = pw.length() * (Math.log(Math.max(pool, 2)) / Math.log(2));
        if (bits < 40) return "弱";
        if (bits < 65) return "一般";
        if (bits < 90) return "强";
        return "很强";
    }
    public static double strengthBits(String pw) {
        if (pw == null || pw.isEmpty()) return 0;
        int pool = 0; boolean lo=false, up=false, di=false, sy=false;
        for (char c : pw.toCharArray()) {
            if (Character.isLowerCase(c)) lo = true;
            else if (Character.isUpperCase(c)) up = true;
            else if (Character.isDigit(c)) di = true;
            else sy = true;
        }
        if (lo) pool += 26; if (up) pool += 26; if (di) pool += 10; if (sy) pool += 32;
        return pw.length() * (Math.log(Math.max(pool, 2)) / Math.log(2));
    }

    // ---------- Nextcloud WebDAV sync (same decision logic as desktop) ----------
    public static final class SyncState {
        public String lastSyncedHash = "", lastEtag = "", lastStatus = "从未同步";
        public long lastSyncAtMillis = 0;
        // Entry-level sync state (local only, never uploaded).
        public Map<String,String> entryHashes = new LinkedHashMap<>();   // id -> plaintext hash at last sync
        public Map<String,String> entryEtags = new LinkedHashMap<>();    // id -> remote etag at last sync
        public Map<String,String> knownTombstones = new LinkedHashMap<>(); // id -> deletedAt
        public Map<String,String> pendingDeletions = new LinkedHashMap<>(); // id -> deletedAt (offline queue)
        public Map<String,String> entryFiles = new LinkedHashMap<>();   // id -> remote file name (title-based)
        public Map<String,String> tombstoneFiles = new LinkedHashMap<>(); // id -> remote tombstone file name
        public Map<String,String> pendingUploads = new LinkedHashMap<>(); // id -> queuedAt (new entries awaiting upload)
        // TOTP-record sync state (local only, same shapes as entries).
        public Map<String,String> totpHashes = new LinkedHashMap<>();   // id -> plaintext hash at last sync
        public Map<String,String> totpFiles = new LinkedHashMap<>();    // id -> remote file name in totp/ (name-based)
        public Map<String,String> totpTombstoneFiles = new LinkedHashMap<>(); // id -> remote file name in totp-tombstones/
        public Map<String,String> knownTotpTombstones = new LinkedHashMap<>(); // id -> deletedAt
        public Map<String,String> pendingTotpDeletions = new LinkedHashMap<>(); // id -> deletedAt[\nname] (offline queue)
        public Map<String,String> pendingTotpUploads = new LinkedHashMap<>(); // id -> queuedAt (new records awaiting upload)
        // Etag/title caches so unchanged tombstone/TOTP files are not
        // re-downloaded and re-decrypted (PBKDF2 600k each) every sync.
        // Local only; absent in old state JSON -> first sync re-derives.
        public Map<String,String> totpEtags = new LinkedHashMap<>();          // id -> remote etag at last sync
        public Map<String,String> tombstoneEtags = new LinkedHashMap<>();     // id -> remote etag at last sync
        public Map<String,String> tombstoneTitles = new LinkedHashMap<>();    // id -> deleted entry title
        public Map<String,String> totpTombstoneEtags = new LinkedHashMap<>(); // id -> remote etag at last sync
        public Map<String,String> totpTombstoneTitles = new LinkedHashMap<>();// id -> deleted record name
        /** Remote sync directories already created; skips 6 MKCOLs per
         *  sync. Upload/trash fall back to re-ensuring if a dir vanished. */
        public boolean dirsEnsured = false;
        /** Whole-vault cloud backup is at most once a day (per-entry
         *  files still update on every sync). lastCloudBackupAtMillis
         *  is the newest known backup time (own or a peer's, from the
         *  backup file name); cloudBackupPending remembers that a
         *  changed sync was throttled, so the first sync after a day
         *  backs up even if that round itself changed nothing. */
        public long lastCloudBackupAtMillis = 0;
        public boolean cloudBackupPending = false;
        public boolean migrated = false;
        /** Set when a legacy migration merge has begun but not finished, so a
         *  retry re-merges the legacy file even if some entries uploaded. */
        public boolean migrationPending = false;
        SyncState copy() {
            SyncState s = new SyncState();
            s.lastSyncedHash = lastSyncedHash; s.lastEtag = lastEtag;
            s.lastStatus = lastStatus; s.lastSyncAtMillis = lastSyncAtMillis;
            s.entryHashes = new LinkedHashMap<>(entryHashes);
            s.entryEtags = new LinkedHashMap<>(entryEtags);
            s.knownTombstones = new LinkedHashMap<>(knownTombstones);
            s.pendingDeletions = new LinkedHashMap<>(pendingDeletions);
            s.entryFiles = new LinkedHashMap<>(entryFiles);
            s.tombstoneFiles = new LinkedHashMap<>(tombstoneFiles);
            s.pendingUploads = new LinkedHashMap<>(pendingUploads);
            s.totpHashes = new LinkedHashMap<>(totpHashes);
            s.totpFiles = new LinkedHashMap<>(totpFiles);
            s.totpTombstoneFiles = new LinkedHashMap<>(totpTombstoneFiles);
            s.knownTotpTombstones = new LinkedHashMap<>(knownTotpTombstones);
            s.pendingTotpDeletions = new LinkedHashMap<>(pendingTotpDeletions);
            s.pendingTotpUploads = new LinkedHashMap<>(pendingTotpUploads);
            s.totpEtags = new LinkedHashMap<>(totpEtags);
            s.tombstoneEtags = new LinkedHashMap<>(tombstoneEtags);
            s.tombstoneTitles = new LinkedHashMap<>(tombstoneTitles);
            s.totpTombstoneEtags = new LinkedHashMap<>(totpTombstoneEtags);
            s.totpTombstoneTitles = new LinkedHashMap<>(totpTombstoneTitles);
            s.dirsEnsured = dirsEnsured;
            s.lastCloudBackupAtMillis = lastCloudBackupAtMillis;
            s.cloudBackupPending = cloudBackupPending;
            s.migrated = migrated; s.migrationPending = migrationPending;
            return s;
        }
        void commitFrom(SyncState s) {
            lastSyncedHash = s.lastSyncedHash; lastEtag = s.lastEtag;
            lastStatus = s.lastStatus; lastSyncAtMillis = s.lastSyncAtMillis;
            entryHashes = s.entryHashes; entryEtags = s.entryEtags;
            knownTombstones = s.knownTombstones; pendingDeletions = s.pendingDeletions;
            entryFiles = s.entryFiles; tombstoneFiles = s.tombstoneFiles;
            pendingUploads = s.pendingUploads;
            totpHashes = s.totpHashes; totpFiles = s.totpFiles;
            totpTombstoneFiles = s.totpTombstoneFiles;
            knownTotpTombstones = s.knownTotpTombstones;
            pendingTotpDeletions = s.pendingTotpDeletions;
            pendingTotpUploads = s.pendingTotpUploads;
            totpEtags = s.totpEtags;
            tombstoneEtags = s.tombstoneEtags;
            tombstoneTitles = s.tombstoneTitles;
            totpTombstoneEtags = s.totpTombstoneEtags;
            totpTombstoneTitles = s.totpTombstoneTitles;
            dirsEnsured = s.dirsEnsured;
            lastCloudBackupAtMillis = s.lastCloudBackupAtMillis;
            cloudBackupPending = s.cloudBackupPending;
            migrated = s.migrated; migrationPending = s.migrationPending;
        }
    }
    public static String syncStateToJson(SyncState s) {
        Map<String,Object> m = new LinkedHashMap<>();
        m.put("syncHash", s.lastSyncedHash); m.put("syncEtag", s.lastEtag);
        m.put("syncStatus", s.lastStatus); m.put("syncAt", (double) s.lastSyncAtMillis);
        m.put("entryHashes", new LinkedHashMap<String,Object>(s.entryHashes));
        m.put("entryEtags", new LinkedHashMap<String,Object>(s.entryEtags));
        m.put("knownTombstones", new LinkedHashMap<String,Object>(s.knownTombstones));
        m.put("pendingDeletions", new LinkedHashMap<String,Object>(s.pendingDeletions));
        m.put("entryFiles", new LinkedHashMap<String,Object>(s.entryFiles));
        m.put("tombstoneFiles", new LinkedHashMap<String,Object>(s.tombstoneFiles));
        m.put("pendingUploads", new LinkedHashMap<String,Object>(s.pendingUploads));
        m.put("totpHashes", new LinkedHashMap<String,Object>(s.totpHashes));
        m.put("totpFiles", new LinkedHashMap<String,Object>(s.totpFiles));
        m.put("totpTombstoneFiles", new LinkedHashMap<String,Object>(s.totpTombstoneFiles));
        m.put("knownTotpTombstones", new LinkedHashMap<String,Object>(s.knownTotpTombstones));
        m.put("pendingTotpDeletions", new LinkedHashMap<String,Object>(s.pendingTotpDeletions));
        m.put("pendingTotpUploads", new LinkedHashMap<String,Object>(s.pendingTotpUploads));
        m.put("totpEtags", new LinkedHashMap<String,Object>(s.totpEtags));
        m.put("tombstoneEtags", new LinkedHashMap<String,Object>(s.tombstoneEtags));
        m.put("tombstoneTitles", new LinkedHashMap<String,Object>(s.tombstoneTitles));
        m.put("totpTombstoneEtags", new LinkedHashMap<String,Object>(s.totpTombstoneEtags));
        m.put("totpTombstoneTitles", new LinkedHashMap<String,Object>(s.totpTombstoneTitles));
        m.put("dirsEnsured", s.dirsEnsured);
        m.put("lastCloudBackupAt", (double) s.lastCloudBackupAtMillis);
        m.put("cloudBackupPending", s.cloudBackupPending);
        m.put("migrated", s.migrated); m.put("migrationPending", s.migrationPending);
        return Json.write(m);
    }
    public static SyncState syncStateFromJson(String json) {
        SyncState s = new SyncState();
        if (json == null || json.isEmpty()) return s;
        try {
            Object o = Json.parse(json);
            if (!(o instanceof Map)) return s;
            Map<String,Object> m = castMap(o);
            s.lastSyncedHash = str(m, "syncHash"); s.lastEtag = str(m, "syncEtag");
            String st = str(m, "syncStatus"); if (!st.isEmpty()) s.lastStatus = st;
            if (m.get("syncAt") instanceof Number)
                s.lastSyncAtMillis = ((Number) m.get("syncAt")).longValue();
            s.entryHashes = strMap(m.get("entryHashes"));
            s.entryEtags = strMap(m.get("entryEtags"));
            s.knownTombstones = strMap(m.get("knownTombstones"));
            s.pendingDeletions = strMap(m.get("pendingDeletions"));
            s.entryFiles = strMap(m.get("entryFiles"));
            s.tombstoneFiles = strMap(m.get("tombstoneFiles"));
            s.pendingUploads = strMap(m.get("pendingUploads"));
            s.totpHashes = strMap(m.get("totpHashes"));
            s.totpFiles = strMap(m.get("totpFiles"));
            s.totpTombstoneFiles = strMap(m.get("totpTombstoneFiles"));
            s.knownTotpTombstones = strMap(m.get("knownTotpTombstones"));
            s.pendingTotpDeletions = strMap(m.get("pendingTotpDeletions"));
            s.pendingTotpUploads = strMap(m.get("pendingTotpUploads"));
            s.totpEtags = strMap(m.get("totpEtags"));
            s.tombstoneEtags = strMap(m.get("tombstoneEtags"));
            s.tombstoneTitles = strMap(m.get("tombstoneTitles"));
            s.totpTombstoneEtags = strMap(m.get("totpTombstoneEtags"));
            s.totpTombstoneTitles = strMap(m.get("totpTombstoneTitles"));
            s.dirsEnsured = bool(m, "dirsEnsured");
            if (m.get("lastCloudBackupAt") instanceof Number)
                s.lastCloudBackupAtMillis = ((Number) m.get("lastCloudBackupAt")).longValue();
            s.cloudBackupPending = bool(m, "cloudBackupPending");
            s.migrated = bool(m, "migrated");
            s.migrationPending = bool(m, "migrationPending");
        } catch (Exception ignored) { /* corrupt state -> fresh; next sync re-derives */ }
        return s;
    }
    private static Map<String,String> strMap(Object o) {
        Map<String,String> out = new LinkedHashMap<>();
        if (o instanceof Map)
            for (Map.Entry<String,Object> e : castMap(o).entrySet())
                if (e.getValue() != null) out.put(e.getKey(), e.getValue().toString());
        return out;
    }
    public enum SyncOutcome { UPLOADED, DOWNLOADED, UP_TO_DATE, CONFLICT, REMOTE_MISSING_UPLOADED }
    public static final class SyncResult {
        public final SyncOutcome outcome; public final byte[] remoteBytes; public final String message;
        SyncResult(SyncOutcome o, byte[] r, String m) { outcome = o; remoteBytes = r; message = m; }
    }
    public interface Transport {
        /** @return bytes or null if 404; etag via holder[0] */
        byte[] download(NextcloudConfig cfg, String[] etagHolder) throws Exception;
        String upload(NextcloudConfig cfg, byte[] bytes) throws Exception;
    }

    public static SyncResult sync(NextcloudConfig cfg, byte[] localBytes, SyncState state, Transport t) throws Exception {
        String localHash = sha256Hex(localBytes);
        String[] etag = {""};
        byte[] remote = t.download(cfg, etag);
        if (remote == null) {
            String newEtag = t.upload(cfg, localBytes);
            state.lastSyncedHash = localHash; state.lastEtag = newEtag;
            state.lastSyncAtMillis = System.currentTimeMillis(); state.lastStatus = "已上传（远程新建）";
            return new SyncResult(SyncOutcome.REMOTE_MISSING_UPLOADED, null, state.lastStatus);
        }
        String remoteHash = sha256Hex(remote);
        boolean localChanged = !state.lastSyncedHash.isEmpty() && !localHash.equals(state.lastSyncedHash);
        boolean remoteChanged = !state.lastSyncedHash.isEmpty() && !remoteHash.equals(state.lastSyncedHash);
        if (localHash.equals(remoteHash)) {
            state.lastSyncedHash = localHash; state.lastEtag = etag[0];
            state.lastSyncAtMillis = System.currentTimeMillis(); state.lastStatus = "已是最新";
            return new SyncResult(SyncOutcome.UP_TO_DATE, null, state.lastStatus);
        }
        if (state.lastSyncedHash.isEmpty())
            return new SyncResult(SyncOutcome.CONFLICT, remote, "首次同步发现远程已有不同保险库，需要合并");
        if (localChanged && remoteChanged)
            return new SyncResult(SyncOutcome.CONFLICT, remote, "本地和远程都改过，需要合并");
        if (remoteChanged) {
            state.lastSyncedHash = remoteHash; state.lastEtag = etag[0];
            state.lastSyncAtMillis = System.currentTimeMillis(); state.lastStatus = "已下载远程更新";
            return new SyncResult(SyncOutcome.DOWNLOADED, remote, state.lastStatus);
        }
        String upEtag = t.upload(cfg, localBytes);
        state.lastSyncedHash = localHash; state.lastEtag = upEtag;
        state.lastSyncAtMillis = System.currentTimeMillis(); state.lastStatus = "已上传本地更新";
        return new SyncResult(SyncOutcome.UPLOADED, null, state.lastStatus);
    }

    /** Merge by entry Id, newer UpdatedAt wins (same as desktop). */
    public static VaultData merge(VaultData local, VaultData remote) {
        Map<String,Entry> map = new LinkedHashMap<>();
        for (Entry e : remote.entries) map.put(e.id, e);
        for (Entry e : local.entries) {
            Entry existing = map.get(e.id);
            if (existing == null || isoToMillis(e.updatedAt) >= isoToMillis(existing.updatedAt))
                map.put(e.id, e);
        }
        Map<String,TotpRecord> totpMap = new LinkedHashMap<>();
        if (remote.totps != null) for (TotpRecord r : remote.totps) totpMap.put(r.id, r);
        if (local.totps != null) for (TotpRecord r : local.totps) {
            TotpRecord existing = totpMap.get(r.id);
            if (existing == null || isoToMillis(r.updatedAt) >= isoToMillis(existing.updatedAt))
                totpMap.put(r.id, r);
        }
        VaultData merged = new VaultData();
        merged.entries = new ArrayList<>(map.values());
        merged.totps = new ArrayList<>(totpMap.values());
        merged.categories = new ArrayList<>(local.categories);
        Collections.sort(merged.entries, new Comparator<Entry>() {
            public int compare(Entry a, Entry b) { return a.title.compareToIgnoreCase(b.title); }
        });
        merged.nextcloud = local.nextcloud.enabled ? local.nextcloud : remote.nextcloud;
        merged.updatedAt = nowIso();
        return merged;
    }

    // ---------- entry-level sync ----------
    /** Paths are relative to the base directory (parent of RemotePath):
     *  entries/{标题}.mvlt, tombstones/{标题}.mvlt, trash/{标题}.mvlt
     *  (deleted entries are moved there and kept, never synced back),
     *  legacy file name alone.
     *  Per Malan's explicit request the entry title appears in plaintext in
     *  the Nextcloud file name; content stays encrypted. Duplicate titles
     *  get a short-id suffix; illegal characters are replaced. Old
     *  UUID-named files are migrated to title names on sync. */
    public interface EntryTransport {
        List<RemoteFile> list(NextcloudConfig cfg, String dir) throws Exception;
        /** @return bytes or null if 404; etag via holder[0] */
        byte[] download(NextcloudConfig cfg, String relPath, String[] etagHolder) throws Exception;
        /** @return new etag (may be "") */
        String upload(NextcloudConfig cfg, String relPath, byte[] bytes) throws Exception;
        void delete(NextcloudConfig cfg, String relPath) throws Exception;
        void move(NextcloudConfig cfg, String fromRel, String toRel) throws Exception;
        void ensureDir(NextcloudConfig cfg, String relDir) throws Exception;
    }
    public static final class RemoteFile {
        public final String name, etag;
        public RemoteFile(String name, String etag) { this.name = name; this.etag = etag == null ? "" : etag; }
    }
    public static final class EntrySyncResult {
        public VaultData data;
        public int uploaded, downloaded, deleted, conflicts, skipped;
        public int totpUploaded, totpDownloaded, totpDeleted;
        public boolean migrated;
        public String message = "";
    }
    public static String entryRelPath(String fileName) { return "entries/" + fileName; }
    public static String tombstoneRelPath(String fileName) { return "tombstones/" + fileName; }
    public static String totpRelPath(String fileName) { return "totp/" + fileName; }
    public static String totpTombstoneRelPath(String fileName) {
        return "totp-tombstones/" + fileName;
    }
    public static String trashRelPath(String fileName) { return "trash/" + fileName; }
    public static String backupRelPath(String fileName) { return "backup/" + fileName; }
    /** Cloud backups kept in backup/ (newest first); older are pruned. */
    public static final int CLOUD_BACKUP_KEEP = 10;
    /** Whole-vault cloud backup at most once per this interval.
     *  Per-entry/TOTP files are not throttled: they update on sync. */
    public static final long CLOUD_BACKUP_INTERVAL_MS = 24L * 60 * 60 * 1000;
    /** Bounded parallelism for sync downloads/decrypts and directory
     *  listing: enough to hide per-request latency and spread the
     *  PBKDF2-600k decrypts over cores, small enough not to hammer
     *  the user's Nextcloud. Decision logic stays serial. */
    static final int SYNC_PARALLELISM = 4;

    /** One remote file fetched (and decrypted) by the parallel prefetch. */
    private static final class Fetched {
        RemoteFile file; VaultData data; boolean missing; boolean undecryptable;
    }
    /** Run tasks on a bounded pool, results in task order. The first
     *  failure (in task order) is rethrown unwrapped. */
    private static <T> List<T> parallelAll(List<Callable<T>> tasks) throws Exception {
        if (tasks.isEmpty()) return new ArrayList<>();
        if (tasks.size() == 1) {
            List<T> one = new ArrayList<>();
            one.add(tasks.get(0).call());
            return one;
        }
        ExecutorService pool = Executors.newFixedThreadPool(
            Math.min(SYNC_PARALLELISM, tasks.size()), r -> {
                Thread th = new Thread(r, "sevenfvault-sync");
                th.setDaemon(true);
                return th;
            });
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) futures.add(pool.submit(task));
            List<T> out = new ArrayList<>();
            Exception firstFailure = null;
            for (Future<T> f : futures) {
                try { out.add(f.get()); }
                catch (ExecutionException e) {
                    out.add(null);
                    if (firstFailure == null)
                        firstFailure = e.getCause() instanceof Exception
                            ? (Exception) e.getCause() : e;
                }
            }
            if (firstFailure != null) throw firstFailure;
            return out;
        } finally { pool.shutdownNow(); }
    }
    /** Download + decrypt the given remote files in parallel (bounded).
     *  A download failure aborts (network/auth), a decrypt failure is
     *  flagged per file so the caller can isolate it, exactly as the
     *  old serial loops did. Results keep list order; merging stays
     *  serial so duplicate/skipped handling is unchanged. */
    private static List<Fetched> fetchDecryptAll(NextcloudConfig cfg, char[] password,
            EntryTransport transport, List<RemoteFile> files,
            Function<String,String> relPath) throws Exception {
        List<Callable<Fetched>> tasks = new ArrayList<>();
        for (RemoteFile f : files) {
            tasks.add(() -> {
                Fetched out = new Fetched();
                out.file = f;
                String[] etag = {""};
                byte[] bytes = transport.download(cfg, relPath.apply(f.name), etag);
                if (bytes == null) { out.missing = true; return out; }
                try { out.data = decryptVault(bytes, password); }
                catch (Exception undecryptable) { out.undecryptable = true; }
                return out;
            });
        }
        return parallelAll(tasks);
    }
    /** True when the etag proves the remote file is the version from
     *  the last sync, so downloading/decrypting it again is waste. */
    private static boolean etagUnchanged(String remoteEtag, String stateEtag) {
        return stateEtag != null && !normalizeEtag(remoteEtag).isEmpty()
            && normalizeEtag(remoteEtag).equals(normalizeEtag(stateEtag));
    }
    /** Backup time encoded in vault-backup-yyyyMMdd-HHmmss.mvlt (the
     *  creating device's local time), or 0 when unparseable. Lets a
     *  device respect a peer's backup from today without downloading. */
    public static long cloudBackupNameMillis(String name) {
        if (name == null || !name.startsWith("vault-backup-")
                || !name.endsWith(".mvlt")) return 0;
        String stamp = name.substring("vault-backup-".length(),
            name.length() - ".mvlt".length());
        try {
            return LocalDateTime.parse(stamp,
                    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (Exception e) { return 0; }
    }

    /** Title -> safe file-name base: illegal/control chars become '_',
     *  trailing dots/spaces stripped, leading dots replaced, length capped,
     *  Windows reserved names suffixed, empty becomes 未命名. */
    public static String sanitizeFileTitle(String title) {
        String t = title == null ? "" : title.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c < 0x20 || c == 0x7F || "\\/:*?\"<>|".indexOf(c) >= 0) sb.append('_');
            else sb.append(c);
        }
        String out = sb.toString().trim();
        while (out.startsWith(".")) out = "_" + out.substring(1);
        while (out.endsWith(".") || out.endsWith(" ")) out = out.substring(0, out.length() - 1);
        if (out.length() > 60) {
            out = out.substring(0, 60);
            if (Character.isHighSurrogate(out.charAt(out.length() - 1)))
                out = out.substring(0, out.length() - 1);
            while (out.endsWith(".") || out.endsWith(" ")) out = out.substring(0, out.length() - 1);
        }
        if (out.isEmpty()) out = "未命名";
        String upper = out.toUpperCase(Locale.ROOT);
        if (upper.equals("CON") || upper.equals("PRN") || upper.equals("AUX") || upper.equals("NUL")
                || upper.matches("(COM|LPT)[1-9]")) out = out + "_";
        return out;
    }
    static String shortId(String id) {
        return id == null ? "" : id.substring(0, Math.min(8, id.length()));
    }
    /** File name for an entry among {@code all}: {标题}.mvlt, or
     *  {标题} ({短ID}).mvlt when another entry shares the sanitized title. */
    public static String entryFileName(Entry e, Collection<Entry> all) {
        String base = sanitizeFileTitle(e.title);
        for (Entry o : all) {
            if (o != null && !o.id.equals(e.id)
                    && sanitizeFileTitle(o.title).equalsIgnoreCase(base)) {
                return base + " (" + shortId(e.id) + ").mvlt";
            }
        }
        return base + ".mvlt";
    }
    /** Tombstone file name from the deleted entry's title; short-id suffix
     *  when another tombstone already uses the plain name. */
    public static String tombstoneFileName(String id, String title,
                                           Map<String,String> existingById) {
        String base = sanitizeFileTitle(title == null || title.isEmpty() ? id : title);
        String plain = base + ".mvlt";
        for (Map.Entry<String,String> en : existingById.entrySet()) {
            if (!en.getKey().equals(id) && plain.equalsIgnoreCase(en.getValue()))
                return base + " (" + shortId(id) + ").mvlt";
        }
        return plain;
    }

    /** File name for a TOTP record among {@code all}: {Name}.mvlt, or
     *  {Name} ({短ID}).mvlt on a duplicate sanitized name (same rule as
     *  entry files). */
    public static String totpFileName(TotpRecord r, Collection<TotpRecord> all) {
        String base = sanitizeFileTitle(r.name);
        for (TotpRecord o : all) {
            if (o != null && !o.id.equals(r.id)
                    && sanitizeFileTitle(o.name).equalsIgnoreCase(base)) {
                return base + " (" + shortId(r.id) + ").mvlt";
            }
        }
        return base + ".mvlt";
    }

    private static NextcloudConfig emptyConfig() {
        NextcloudConfig c = new NextcloudConfig();
        c.remotePath = ""; // sync files carry no config at all; config stays local
        return c;
    }
    static VaultData entryFileData(Entry e) {
        VaultData d = new VaultData();
        d.kind = "entry";
        d.entries.add(cloneEntry(e));
        d.nextcloud = emptyConfig();
        d.updatedAt = e.updatedAt;
        return d;
    }
    static VaultData tombstoneFileData(String id, String deletedAt, String title) {
        VaultData d = new VaultData();
        d.kind = "tombstone";
        d.deletedId = id; d.deletedAt = deletedAt;
        d.deletedTitle = title == null ? "" : title;
        d.nextcloud = emptyConfig();
        d.updatedAt = deletedAt;
        return d;
    }
    static VaultData totpFileData(TotpRecord r) {
        VaultData d = new VaultData();
        d.kind = "totp";
        d.totps.add(cloneTotpRecord(r));
        d.nextcloud = emptyConfig();
        d.updatedAt = r.updatedAt;
        return d;
    }
    static VaultData totpTombstoneFileData(String id, String deletedAt, String title) {
        VaultData d = new VaultData();
        d.kind = "totp-tombstone";
        d.deletedId = id; d.deletedAt = deletedAt;
        d.deletedTitle = title == null ? "" : title;
        d.nextcloud = emptyConfig();
        d.updatedAt = deletedAt;
        return d;
    }
    /** Deterministic copy id: retrying the same conflict reuses the same copy
     *  instead of piling up duplicates. */
    static Entry makeConflictCopy(Entry loser) throws Exception {
        Entry copy = cloneEntry(loser);
        copy.id = UUID.nameUUIDFromBytes(
            (loser.id + "|" + entryHash(loser)).getBytes(StandardCharsets.UTF_8))
            .toString().replace("-", "");
        copy.title = loser.title + "（冲突副本）";
        copy.createdAt = nowIso(); copy.updatedAt = nowIso();
        return copy;
    }

    private static final class EntrySyncCtx {
        NextcloudConfig cfg; char[] pw; EntryTransport t;
        SyncState state;
        Map<String,Entry> local; // live local set, for duplicate-title naming
        int uploaded, downloaded, deleted, conflicts, renamed;
        Map<String,String> remoteEntryEtags = new LinkedHashMap<>(); // id -> etag
        Map<String,String> remoteEntryFiles = new LinkedHashMap<>(); // id -> file name
        Map<String,Entry> remoteEntryCache = new HashMap<>();        // id -> downloaded entry
        Map<String,String> tombstones = new LinkedHashMap<>(); // id -> deletedAt
        Map<String,String> tombstoneTitles = new LinkedHashMap<>(); // id -> title
        Map<String,String> remoteTombstoneFiles = new LinkedHashMap<>(); // id -> file name
        Map<String,String> remoteTombstoneEtags = new LinkedHashMap<>(); // id -> etag
        Set<String> handledCopyIds = new HashSet<>();
        List<String> skippedFiles = new ArrayList<>(); // undecryptable remote files, isolated
        Set<String> skippedEntryFileNames = new HashSet<>();
        Set<String> skippedIds = new HashSet<>();
        // TOTP-record sync (same round, after entries, before backup).
        Map<String,TotpRecord> localTotps; // live local set, for naming
        int totpUploaded, totpDownloaded, totpDeleted;
        Map<String,String> remoteTotpFiles = new LinkedHashMap<>(); // id -> file name
        Map<String,String> remoteTotpEtags = new LinkedHashMap<>(); // id -> etag
        Map<String,TotpRecord> remoteTotpCache = new HashMap<>();   // id -> downloaded record
        Map<String,String> totpTombstones = new LinkedHashMap<>(); // id -> deletedAt
        Map<String,String> totpTombstoneTitles = new LinkedHashMap<>(); // id -> name
        Map<String,String> remoteTotpTombstoneFiles = new LinkedHashMap<>(); // id -> file name
        Map<String,String> remoteTotpTombstoneEtags = new LinkedHashMap<>(); // id -> etag
        Set<String> skippedTotpFileNames = new HashSet<>();
        Set<String> skippedTotpIds = new HashSet<>();

        /** Desired file name, never overwriting another entry's remote file. */
        String desiredEntryFileName(Entry e) {
            String desired = entryFileName(e, local.values());
            for (Map.Entry<String,String> en : remoteEntryFiles.entrySet()) {
                if (!en.getKey().equals(e.id) && desired.equalsIgnoreCase(en.getValue()))
                    return sanitizeFileTitle(e.title) + " (" + shortId(e.id) + ").mvlt";
            }
            for (String skipped : skippedEntryFileNames)
                if (desired.equalsIgnoreCase(skipped))
                    return sanitizeFileTitle(e.title) + " (" + shortId(e.id) + ").mvlt";
            return desired;
        }

        String titleHintFor(String id, Entry remoteE) {
            if (remoteE != null && !remoteE.title.isEmpty()) return remoteE.title;
            String known = tombstoneTitles.get(id);
            if (known != null && !known.isEmpty()) return known;
            String file = state.entryFiles.get(id);
            if (file != null && file.endsWith(".mvlt")) {
                String base = file.substring(0, file.length() - 5);
                if (!base.equals(id)) return base;
            }
            return "";
        }
        void uploadEntry(Entry e) throws Exception {
            // Password update rule: the old cloud entry file is MOVEd
            // to trash/ (kept, never synced back) BEFORE the new
            // version is uploaded to entries/, so the newest password
            // is the only live one and the old version stays
            // recoverable in trash. Metadata-only edits (favorite,
            // category, notes) overwrite in place without trashing.
            String old = remoteEntryFiles.get(e.id);
            if (old != null) {
                Entry remoteE = null;
                boolean compareFailed = false;
                try { remoteE = downloadEntry(e.id); }
                catch (Exception undecryptable) { compareFailed = true; }
                if (compareFailed || (remoteE != null && passwordsChanged(remoteE, e))) {
                    trashEntryFile(old, e.id);
                    remoteEntryFiles.remove(e.id);
                    remoteEntryEtags.remove(e.id);
                    remoteEntryCache.remove(e.id);
                    old = null;
                }
            }
            String desired = desiredEntryFileName(e);
            String etag = t.upload(cfg, entryRelPath(desired), encryptVault(entryFileData(e), pw));
            uploaded++;
            if (old != null && !old.equals(desired)) t.delete(cfg, entryRelPath(old));
            remoteEntryFiles.put(e.id, desired);
            remoteEntryEtags.put(e.id, etag == null ? "" : etag);
            remoteEntryCache.put(e.id, cloneEntry(e));
        }
        /** Rename remote file to the title name (UUID migration / retitle)
         *  without re-uploading content; falls back to upload+delete. */
        void renameRemoteEntry(Entry e) throws Exception {
            String cur = remoteEntryFiles.get(e.id);
            if (cur == null) return;
            String desired = desiredEntryFileName(e);
            if (cur.equals(desired)) return;
            try {
                t.move(cfg, entryRelPath(cur), entryRelPath(desired));
                remoteEntryFiles.put(e.id, desired);
                renamed++;
            } catch (Exception moveFailed) {
                uploadEntry(e); // uploads to desired name and deletes old
                renamed++;
            }
        }
        void uploadTombstone(String id, String deletedAt, String title) throws Exception {
            String desired = tombstoneFileName(id, title, remoteTombstoneFiles);
            String etag = t.upload(cfg, tombstoneRelPath(desired),
                encryptVault(tombstoneFileData(id, deletedAt, title), pw));
            String old = remoteTombstoneFiles.get(id);
            if (old != null && !old.equals(desired)) t.delete(cfg, tombstoneRelPath(old));
            tombstones.put(id, deletedAt);
            if (title != null && !title.isEmpty()) tombstoneTitles.put(id, title);
            remoteTombstoneFiles.put(id, desired);
            remoteTombstoneEtags.put(id, etag == null ? "" : etag);
        }
        /** Move a cloud entry file into trash/ and keep it there
         *  (deletion policy: local entry removed, cloud file preserved
         *  in trash, tombstone stops other devices resurrecting it;
         *  trash/ is never listed or downloaded by sync). Name clashes
         *  in trash get a short-id / counter suffix (MOVE is
         *  Overwrite: F). A missing source counts as already gone. */
        void trashEntryFile(String fileName, String id) throws Exception {
            String base = fileName.endsWith(".mvlt")
                ? fileName.substring(0, fileName.length() - 5) : fileName;
            String[] candidates = {fileName,
                base + " (" + shortId(id) + ").mvlt",
                base + " (" + shortId(id) + "-2).mvlt",
                base + " (" + shortId(id) + "-3).mvlt"};
            moveToTrash(entryRelPath(fileName), candidates);
        }
        /** MOVE into trash/ trying name candidates; if every move fails
         *  (e.g. trash/ was deleted on the server while dirsEnsured
         *  skipped re-creating it), re-ensure trash/ once and retry. */
        void moveToTrash(String fromRel, String[] candidates) throws Exception {
            Exception last = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                for (String cand : candidates) {
                    try {
                        t.move(cfg, fromRel, trashRelPath(cand));
                        return;
                    } catch (Exception moveFailed) {
                        last = moveFailed;
                        String[] etag = {""};
                        if (t.download(cfg, fromRel, etag) == null)
                            return; // source already gone (peer trashed it)
                    }
                }
                if (attempt == 0) {
                    try { t.ensureDir(cfg, "trash"); }
                    catch (Exception ensureFailed) { break; }
                }
            }
            throw last;
        }
        void deleteRemoteEntry(String id) throws Exception {
            String file = remoteEntryFiles.remove(id);
            trashEntryFile(file != null ? file : id + ".mvlt", id);
            remoteEntryEtags.remove(id);
            remoteEntryCache.remove(id);
        }
        void deleteRemoteTombstone(String id) throws Exception {
            String file = remoteTombstoneFiles.remove(id);
            if (file != null) t.delete(cfg, tombstoneRelPath(file));
            remoteTombstoneEtags.remove(id);
            tombstones.remove(id);
            tombstoneTitles.remove(id);
        }
        Entry downloadEntry(String id) throws Exception {
            Entry cached = remoteEntryCache.get(id);
            if (cached != null) return cloneEntry(cached);
            String file = remoteEntryFiles.get(id);
            String[] etag = {""};
            byte[] bytes = t.download(cfg, entryRelPath(file != null ? file : id + ".mvlt"), etag);
            if (bytes == null) { remoteEntryEtags.remove(id); remoteEntryFiles.remove(id); return null; }
            VaultData d = decryptVault(bytes, pw);
            if (d.entries.isEmpty()) throw new IOException("远程条目文件损坏：" + id);
            remoteEntryEtags.put(id, etag[0] == null ? "" : etag[0]);
            Entry e = d.entries.get(0);
            remoteEntryCache.put(id, cloneEntry(e));
            return e;
        }

        /** Desired TOTP file name, never overwriting another record's
         *  remote file or an undecryptable skipped file. */
        String desiredTotpFileName(TotpRecord r) {
            String desired = totpFileName(r, localTotps.values());
            for (Map.Entry<String,String> en : remoteTotpFiles.entrySet()) {
                if (!en.getKey().equals(r.id) && desired.equalsIgnoreCase(en.getValue()))
                    return sanitizeFileTitle(r.name) + " (" + shortId(r.id) + ").mvlt";
            }
            for (String skipped : skippedTotpFileNames)
                if (desired.equalsIgnoreCase(skipped))
                    return sanitizeFileTitle(r.name) + " (" + shortId(r.id) + ").mvlt";
            return desired;
        }
        String totpTitleHintFor(String id, TotpRecord remoteR, String pendingValue) {
            String pendingTitle = pendingTotpTitle(pendingValue);
            if (!pendingTitle.isEmpty()) return pendingTitle;
            if (remoteR != null && !remoteR.name.isEmpty()) return remoteR.name;
            String known = totpTombstoneTitles.get(id);
            if (known != null && !known.isEmpty()) return known;
            String file = state.totpFiles.get(id);
            if (file != null && file.endsWith(".mvlt")) {
                String base = file.substring(0, file.length() - 5);
                if (!base.equals(id)) return base;
            }
            return "";
        }
        void uploadTotp(TotpRecord r) throws Exception {
            String desired = desiredTotpFileName(r);
            String etag = t.upload(cfg, totpRelPath(desired),
                encryptVault(totpFileData(r), pw));
            totpUploaded++;
            String old = remoteTotpFiles.get(r.id);
            if (old != null && !old.equals(desired)) t.delete(cfg, totpRelPath(old));
            remoteTotpFiles.put(r.id, desired);
            remoteTotpEtags.put(r.id, etag == null ? "" : etag);
            remoteTotpCache.put(r.id, cloneTotpRecord(r));
        }
        /** Remote TOTP record content, downloading only when the etag
         *  skip left it unfetched and a decision actually needs it. */
        TotpRecord downloadTotp(String id) throws Exception {
            TotpRecord cached = remoteTotpCache.get(id);
            if (cached != null) return cloneTotpRecord(cached);
            String file = remoteTotpFiles.get(id);
            if (file == null) return null;
            String[] etag = {""};
            byte[] bytes = t.download(cfg, totpRelPath(file), etag);
            if (bytes == null) {
                remoteTotpFiles.remove(id); remoteTotpEtags.remove(id);
                return null;
            }
            VaultData d = decryptVault(bytes, pw);
            if (d.totps == null || d.totps.isEmpty())
                throw new IOException("远程 TOTP 文件损坏：" + id);
            remoteTotpEtags.put(id, etag[0] == null ? "" : etag[0]);
            TotpRecord r = d.totps.get(0);
            remoteTotpCache.put(id, cloneTotpRecord(r));
            return r;
        }
        void renameRemoteTotp(TotpRecord r) throws Exception {
            String cur = remoteTotpFiles.get(r.id);
            if (cur == null) return;
            String desired = desiredTotpFileName(r);
            if (cur.equals(desired)) return;
            try {
                t.move(cfg, totpRelPath(cur), totpRelPath(desired));
                remoteTotpFiles.put(r.id, desired);
                renamed++;
            } catch (Exception moveFailed) {
                uploadTotp(r); // uploads to desired name and deletes old
                renamed++;
            }
        }
        void uploadTotpTombstone(String id, String deletedAt, String title) throws Exception {
            String desired = tombstoneFileName(id, title, remoteTotpTombstoneFiles);
            String etag = t.upload(cfg, totpTombstoneRelPath(desired),
                encryptVault(totpTombstoneFileData(id, deletedAt, title), pw));
            String old = remoteTotpTombstoneFiles.get(id);
            if (old != null && !old.equals(desired))
                t.delete(cfg, totpTombstoneRelPath(old));
            totpTombstones.put(id, deletedAt);
            if (title != null && !title.isEmpty()) totpTombstoneTitles.put(id, title);
            remoteTotpTombstoneFiles.put(id, desired);
            remoteTotpTombstoneEtags.put(id, etag == null ? "" : etag);
        }
        /** Move a cloud TOTP file into trash/ as totp-{Name}.mvlt and
         *  keep it there (same deletion policy as entries; clashes get
         *  a short-id / counter suffix, a missing source is already
         *  gone). */
        void trashTotpFile(String fileName, String id) throws Exception {
            String base = fileName.endsWith(".mvlt")
                ? fileName.substring(0, fileName.length() - 5) : fileName;
            String[] candidates = {"totp-" + fileName,
                "totp-" + base + " (" + shortId(id) + ").mvlt",
                "totp-" + base + " (" + shortId(id) + "-2).mvlt",
                "totp-" + base + " (" + shortId(id) + "-3).mvlt"};
            moveToTrash(totpRelPath(fileName), candidates);
        }
        void deleteRemoteTotp(String id) throws Exception {
            String file = remoteTotpFiles.remove(id);
            trashTotpFile(file != null ? file : id + ".mvlt", id);
            remoteTotpEtags.remove(id);
            remoteTotpCache.remove(id);
        }
        void deleteRemoteTotpTombstone(String id) throws Exception {
            String file = remoteTotpTombstoneFiles.remove(id);
            if (file != null) t.delete(cfg, totpTombstoneRelPath(file));
            remoteTotpTombstoneEtags.remove(id);
            totpTombstones.remove(id);
            totpTombstoneTitles.remove(id);
        }
    }

    /**
     * Entry-level two-way sync, with independent TOTP records synced in
     * the same round (totp/ + totp-tombstones/, after entries, before
     * the cloud backup). On success {@code state} is updated in place
     * and the result carries the merged vault. On failure it throws
     * and state is left untouched except the pending queues /
     * migrationPending (offline intent), which the caller must persist
     * even on failure. Already-uploaded files are idempotent, so a
     * retry simply redoes the decisions.
     */
    public static EntrySyncResult syncEntries(NextcloudConfig cfg, VaultData localData,
            char[] password, SyncState state, EntryTransport transport) throws Exception {
        // Split any entry-carried TOTP into records first. A removed
        // TOTP-only entry that was synced registers a pending deletion
        // below (known-id auto-detection), so its cloud entry file
        // moves to trash with a tombstone in this same round.
        migrateTotpRecords(localData);
        Map<String,Entry> local = new LinkedHashMap<>();
        for (Entry e : localData.entries) local.put(e.id, cloneEntry(e));
        Map<String,TotpRecord> localTotps = new LinkedHashMap<>();
        if (localData.totps != null) for (TotpRecord r : localData.totps)
            localTotps.put(r.id, cloneTotpRecord(r));

        // Record locally-deleted ids into the offline queue before any network
        // I/O, so a failed/offline sync still persists the deletion intent.
        String now = nowIso();
        Set<String> knownIds = new HashSet<>(state.entryHashes.keySet());
        knownIds.addAll(state.pendingDeletions.keySet());
        for (String id : knownIds)
            if (!local.containsKey(id) && !state.pendingDeletions.containsKey(id))
                state.pendingDeletions.put(id, now);
        state.pendingDeletions.keySet().removeAll(local.keySet());
        // Uploads explicitly queued before this sync (new/imported entry
        // auto-upload, or an edited entry saved into the pending queue)
        // are user intent: they override a tombstone, bypass the etag
        // shortcut, and win over a differing remote version (loser kept
        // as conflict copy / old file moved to trash on password change).
        Set<String> explicitUploads = new HashSet<>(state.pendingUploads.keySet());
        // New entries queue for upload immediately; the queue persists in
        // state so an offline failure retries on the next sync/unlock.
        for (String id : local.keySet())
            if (!state.entryHashes.containsKey(id) && !state.pendingUploads.containsKey(id))
                state.pendingUploads.put(id, now);
        state.pendingUploads.keySet().retainAll(local.keySet());
        // Same offline queues for TOTP records.
        Set<String> knownTotpIds = new HashSet<>(state.totpHashes.keySet());
        knownTotpIds.addAll(state.pendingTotpDeletions.keySet());
        for (String id : knownTotpIds)
            if (!localTotps.containsKey(id) && !state.pendingTotpDeletions.containsKey(id))
                state.pendingTotpDeletions.put(id, now);
        state.pendingTotpDeletions.keySet().removeAll(localTotps.keySet());
        Set<String> explicitTotpUploads = new HashSet<>(state.pendingTotpUploads.keySet());
        for (String id : localTotps.keySet())
            if (!state.totpHashes.containsKey(id) && !state.pendingTotpUploads.containsKey(id))
                state.pendingTotpUploads.put(id, now);
        state.pendingTotpUploads.keySet().retainAll(localTotps.keySet());

        EntrySyncCtx ctx = new EntrySyncCtx();
        ctx.cfg = cfg; ctx.pw = password; ctx.t = transport;
        ctx.state = state; ctx.local = local; ctx.localTotps = localTotps;
        // Remote directories: created once, then remembered in state
        // (6 MKCOLs saved per sync; upload/trash re-ensure on failure
        // if a directory vanished server-side). First creation and the
        // four directory listings run in parallel (bounded).
        if (!state.dirsEnsured) {
            List<Callable<Void>> ensureTasks = new ArrayList<>();
            for (String dir : new String[]{"entries", "tombstones", "totp",
                    "totp-tombstones", "trash", "backup"}) {
                ensureTasks.add(() -> { transport.ensureDir(cfg, dir); return null; });
            }
            parallelAll(ensureTasks);
            state.dirsEnsured = true; // truthful even if a later step fails
        }
        List<Callable<List<RemoteFile>>> listTasks = new ArrayList<>();
        for (String dir : new String[]{"entries", "tombstones", "totp", "totp-tombstones"}) {
            listTasks.add(() -> transport.list(cfg, dir));
        }
        List<List<RemoteFile>> listings = parallelAll(listTasks);
        List<RemoteFile> remoteEntryList = listings.get(0);
        List<RemoteFile> remoteTombstoneList = listings.get(1);
        List<RemoteFile> remoteTotpList = listings.get(2);
        List<RemoteFile> remoteTotpTombstoneList = listings.get(3);
        // Identify remote entry files: title names no longer encode the id,
        // so use the state id->file map when the etag proves it unchanged,
        // recognize legacy UUID names, otherwise download+decrypt to learn
        // the id (and cache the entry for the decision loop). Downloads
        // and PBKDF2 decrypts run in parallel; merging stays in list order.
        Map<String,String> stateIdByFile = new HashMap<>();
        for (Map.Entry<String,String> en : state.entryFiles.entrySet())
            stateIdByFile.put(en.getValue(), en.getKey());
        List<RemoteFile> entryFilesToFetch = new ArrayList<>();
        Map<String,String> fetchKnownIdByFile = new HashMap<>();
        for (RemoteFile f : remoteEntryList) {
            if (!f.name.endsWith(".mvlt")) continue;
            String knownId = stateIdByFile.get(f.name);
            if (knownId == null) {
                String base = f.name.substring(0, f.name.length() - 5);
                if (state.entryEtags.containsKey(base)) knownId = base; // legacy UUID name
            }
            if (knownId != null && etagUnchanged(f.etag, state.entryEtags.get(knownId))
                    && !ctx.remoteEntryFiles.containsKey(knownId)) {
                ctx.remoteEntryFiles.put(knownId, f.name);
                ctx.remoteEntryEtags.put(knownId, f.etag);
                continue;
            }
            entryFilesToFetch.add(f);
            if (knownId != null) fetchKnownIdByFile.put(f.name, knownId);
        }
        for (Fetched fetched : fetchDecryptAll(cfg, password, transport,
                entryFilesToFetch, Core::entryRelPath)) {
            RemoteFile f = fetched.file;
            if (fetched.missing) continue;
            if (fetched.undecryptable || fetched.data.entries.isEmpty()) {
                // Isolate: one foreign/corrupt cloud file must not block
                // uploading new entries or merging other updates.
                ctx.skippedFiles.add("entries/" + f.name);
                ctx.skippedEntryFileNames.add(f.name);
                String knownId = fetchKnownIdByFile.get(f.name);
                if (knownId != null) ctx.skippedIds.add(knownId);
                continue;
            }
            Entry remoteE = fetched.data.entries.get(0);
            String id = remoteE.id;
            String existingFile = ctx.remoteEntryFiles.get(id);
            if (existingFile != null) {
                // Two files for one id (rename race): keep newer, delete stale.
                Entry existing = ctx.remoteEntryCache.get(id);
                if (existing == null) {
                    // Existing file was etag-skipped; fetch it now (rare)
                    // so the newer version really wins.
                    try { existing = ctx.downloadEntry(id); }
                    catch (Exception undecryptable) { existing = null; }
                }
                boolean thisNewer = existing == null
                    || isoToMillis(remoteE.updatedAt) > isoToMillis(existing.updatedAt);
                if (thisNewer) {
                    ctx.trashEntryFile(existingFile, id);
                    ctx.remoteEntryFiles.put(id, f.name);
                    ctx.remoteEntryEtags.put(id, f.etag);
                    ctx.remoteEntryCache.put(id, cloneEntry(remoteE));
                } else {
                    ctx.trashEntryFile(f.name, id);
                }
                continue;
            }
            ctx.remoteEntryFiles.put(id, f.name);
            ctx.remoteEntryEtags.put(id, f.etag);
            ctx.remoteEntryCache.put(id, cloneEntry(remoteE));
        }
        if (!ctx.skippedFiles.isEmpty() && ctx.remoteEntryFiles.isEmpty()
                && state.entryHashes.isEmpty()) {
            // Nothing at all decrypts: this really is a master-password
            // mismatch (or every cloud file is corrupt) - say so precisely.
            throw new WrongPasswordException("云端 " + ctx.skippedFiles.size()
                + " 个条目文件都用当前主密码解不开（如 " + ctx.skippedFiles.get(0)
                + "），主密码可能与云端保险库不一致，或文件已损坏。本地条目未上传，避免覆盖云端数据。");
        }
        // Tombstones: unchanged ones (etag + known deletedAt/title in
        // state) are not re-downloaded/re-decrypted every sync.
        Map<String,String> stateTombIdByFile = new HashMap<>();
        for (Map.Entry<String,String> en : state.tombstoneFiles.entrySet())
            stateTombIdByFile.put(en.getValue(), en.getKey());
        List<RemoteFile> tombFilesToFetch = new ArrayList<>();
        for (RemoteFile f : remoteTombstoneList) {
            if (!f.name.endsWith(".mvlt")) continue;
            String knownId = stateTombIdByFile.get(f.name);
            if (knownId != null && etagUnchanged(f.etag, state.tombstoneEtags.get(knownId))
                    && state.knownTombstones.containsKey(knownId)
                    && !ctx.remoteTombstoneFiles.containsKey(knownId)) {
                ctx.tombstones.put(knownId, state.knownTombstones.get(knownId));
                String title = state.tombstoneTitles.get(knownId);
                if (title != null && !title.isEmpty()) ctx.tombstoneTitles.put(knownId, title);
                ctx.remoteTombstoneFiles.put(knownId, f.name);
                ctx.remoteTombstoneEtags.put(knownId, f.etag);
                continue;
            }
            tombFilesToFetch.add(f);
        }
        for (Fetched fetched : fetchDecryptAll(cfg, password, transport,
                tombFilesToFetch, Core::tombstoneRelPath)) {
            RemoteFile f = fetched.file;
            if (fetched.missing) continue;
            if (fetched.undecryptable) {
                ctx.skippedFiles.add("tombstones/" + f.name);
                continue;
            }
            VaultData d = fetched.data;
            String fileId = f.name.substring(0, f.name.length() - 5);
            String id = d.deletedId.isEmpty() ? fileId : d.deletedId;
            String at = d.deletedAt.isEmpty() ? d.updatedAt : d.deletedAt;
            String existingAt = ctx.tombstones.get(id);
            if (existingAt != null && isoToMillis(existingAt) >= isoToMillis(at)
                    && ctx.remoteTombstoneFiles.containsKey(id)) {
                transport.delete(cfg, tombstoneRelPath(f.name)); // stale duplicate
                continue;
            }
            String oldFile = ctx.remoteTombstoneFiles.get(id);
            if (oldFile != null && !oldFile.equals(f.name))
                transport.delete(cfg, tombstoneRelPath(oldFile));
            ctx.tombstones.put(id, at);
            if (!d.deletedTitle.isEmpty()) ctx.tombstoneTitles.put(id, d.deletedTitle);
            ctx.remoteTombstoneFiles.put(id, f.name);
            ctx.remoteTombstoneEtags.put(id, f.etag);
        }
        for (Map.Entry<String,String> e : state.knownTombstones.entrySet())
            if (!ctx.tombstones.containsKey(e.getKey())) ctx.tombstones.put(e.getKey(), e.getValue());

        // Migration from the legacy single file.
        boolean didMigration = false;
        String[] parts = remoteParts(cfg);
        String legacyName = parts[parts.length - 1];
        if (!state.migrated && (ctx.remoteEntryEtags.isEmpty() || state.migrationPending)) {
            String[] etag = {""};
            byte[] legacyBytes = transport.download(cfg, legacyName, etag);
            if (legacyBytes != null) {
                VaultData legacy = decryptVault(legacyBytes, password);
                state.migrationPending = true; // persist via caller even if uploads fail
                didMigration = true;
                for (Entry le : legacy.entries) {
                    // A local deletion not yet propagated, or a newer tombstone,
                    // must not be resurrected by the legacy copy.
                    if (state.pendingDeletions.containsKey(le.id)) continue;
                    String tombAt = ctx.tombstones.get(le.id);
                    if (tombAt != null && isoToMillis(tombAt) >= isoToMillis(le.updatedAt)
                            && !local.containsKey(le.id)) continue;
                    Entry cur = local.get(le.id);
                    if (cur == null) { local.put(le.id, cloneEntry(le)); continue; }
                    if (entryHash(cur).equals(entryHash(le))) continue;
                    boolean legacyWins = isoToMillis(le.updatedAt) > isoToMillis(cur.updatedAt);
                    Entry loser = legacyWins ? cur : le;
                    if (legacyWins) local.put(le.id, cloneEntry(le));
                    Entry copy = makeConflictCopy(loser);
                    if (!local.containsKey(copy.id)) local.put(copy.id, copy);
                    ctx.conflicts++;
                }
            }
        }

        SyncState next = state.copy();
        Set<String> ids = new LinkedHashSet<>();
        ids.addAll(local.keySet());
        ids.addAll(ctx.remoteEntryEtags.keySet());
        ids.addAll(ctx.tombstones.keySet());
        ids.addAll(state.entryHashes.keySet());
        ids.addAll(state.pendingDeletions.keySet());

        // Prefetch (parallel, best-effort) the etag-skipped remote
        // entries the decision loop will need content for: local
        // changed/explicit uploads compare against the remote version
        // (password-change trash rule), remote-only and tombstoned
        // ids compare timestamps. Unchanged pairs stay unfetched.
        // Failures are left uncached; the loop's downloadEntry then
        // retries in context and surfaces the error as before.
        {
            List<RemoteFile> needFetch = new ArrayList<>();
            Map<String,String> needIdByFile = new HashMap<>();
            for (String id : ids) {
                String file = ctx.remoteEntryFiles.get(id);
                if (file == null || ctx.remoteEntryCache.containsKey(id)
                        || ctx.skippedIds.contains(id)) continue;
                Entry localE = local.get(id);
                boolean need = localE == null
                    || explicitUploads.contains(id)
                    || ctx.tombstones.containsKey(id)
                    || state.entryHashes.get(id) == null
                    || !entryHash(localE).equals(state.entryHashes.get(id));
                if (need) {
                    needFetch.add(new RemoteFile(file, ctx.remoteEntryEtags.get(id)));
                    needIdByFile.put(file, id);
                }
            }
            if (!needFetch.isEmpty()) {
                try {
                    for (Fetched fetched : fetchDecryptAll(cfg, password,
                            transport, needFetch, Core::entryRelPath)) {
                        if (fetched.missing || fetched.undecryptable
                                || fetched.data.entries.isEmpty()) continue;
                        String id = needIdByFile.get(fetched.file.name);
                        if (id != null && fetched.data.entries.get(0).id.equals(id))
                            ctx.remoteEntryCache.put(id,
                                cloneEntry(fetched.data.entries.get(0)));
                    }
                } catch (Exception prefetchFailed) { /* loop retries serially */ }
            }
        }

        for (String id : ids) {
            if (ctx.handledCopyIds.contains(id)) continue;
            if (ctx.skippedIds.contains(id)) continue; // foreign/corrupt remote: leave both sides alone
            Entry localE = local.get(id);
            boolean remoteExists = ctx.remoteEntryEtags.containsKey(id);
            String tombAt = ctx.tombstones.get(id);
            String pendingAt = next.pendingDeletions.get(id);

            if (localE == null && pendingAt != null) {
                // Deleted locally; propagate unless a newer remote edit wins.
                Entry remoteE = remoteExists ? ctx.downloadEntry(id) : null;
                if (remoteE != null && isoToMillis(remoteE.updatedAt) > isoToMillis(pendingAt)
                        && (tombAt == null || isoToMillis(remoteE.updatedAt) > isoToMillis(tombAt))) {
                    local.put(id, remoteE); ctx.downloaded++;
                    next.pendingDeletions.remove(id);
                    ctx.deleteRemoteTombstone(id);
                    continue;
                }
                if (tombAt == null || isoToMillis(pendingAt) > isoToMillis(tombAt))
                    ctx.uploadTombstone(id, pendingAt, ctx.titleHintFor(id, remoteE));
                if (remoteE != null) ctx.deleteRemoteEntry(id);
                next.pendingDeletions.remove(id);
                ctx.deleted++;
                continue;
            }
            if (localE == null && !remoteExists) continue; // tombstone/state only
            if (localE == null) { // only remote
                Entry remoteE = ctx.downloadEntry(id);
                if (remoteE == null) continue;
                if (tombAt != null && isoToMillis(tombAt) >= isoToMillis(remoteE.updatedAt)) {
                    ctx.deleteRemoteEntry(id); ctx.deleted++;
                    continue;
                }
                if (tombAt != null) ctx.deleteRemoteTombstone(id);
                local.put(id, remoteE); ctx.downloaded++;
                continue;
            }
            // Local present; resolve tombstone first.
            if (tombAt != null) {
                if (explicitUploads.contains(id)) {
                    ctx.deleteRemoteTombstone(id); // explicit re-import resurrects
                } else if (isoToMillis(tombAt) >= isoToMillis(localE.updatedAt)) {
                    Entry remoteE = remoteExists ? ctx.downloadEntry(id) : null;
                    if (remoteE != null && isoToMillis(remoteE.updatedAt) > isoToMillis(tombAt)) {
                        local.put(id, remoteE); ctx.downloaded++;
                        ctx.deleteRemoteTombstone(id);
                        continue;
                    }
                    local.remove(id); ctx.deleted++;
                    if (remoteE != null) ctx.deleteRemoteEntry(id);
                    continue;
                }
                ctx.deleteRemoteTombstone(id); // local edit is newer: resurrect
            }
            if (!remoteExists) { ctx.uploadEntry(localE); continue; }

            // Both present.
            String localHash = entryHash(localE);
            String stateHash = state.entryHashes.get(id);
            boolean localChanged = stateHash == null || !localHash.equals(stateHash);
            // Explicitly queued upload (new entry, import, or an edit
            // saved into the pending queue): the user asked for this
            // local version to reach the cloud. Never let the etag
            // shortcut or a poisoned state hash (hash recorded for a
            // version that never actually uploaded) skip it — download
            // the remote content and compare hashes for real.
            boolean explicit = explicitUploads.contains(id);
            String stateEtag = state.entryEtags.get(id);
            String remoteEtag = ctx.remoteEntryEtags.get(id);
            Entry remoteE = null; String remoteHash = null; boolean remoteChanged;
            if (!explicit && stateHash != null && stateEtag != null
                    && !normalizeEtag(stateEtag).isEmpty()
                    && normalizeEtag(stateEtag).equals(normalizeEtag(remoteEtag))) {
                remoteChanged = false; // etag proves remote untouched; skip download
            } else {
                remoteE = ctx.downloadEntry(id);
                if (remoteE == null) { ctx.uploadEntry(localE); continue; }
                remoteHash = entryHash(remoteE);
                remoteChanged = stateHash == null || !remoteHash.equals(stateHash);
            }
            if (remoteHash != null && remoteHash.equals(localHash)) continue;
            if (explicit && remoteHash != null) {
                // Local queued version wins. If the remote also really
                // changed since last sync (both sides edited), keep the
                // remote loser as a conflict copy; if only the state
                // hash was poisoned, the remote is just the pre-edit
                // version and uploadEntry moves it to trash.
                if (localChanged && remoteChanged) {
                    ctx.conflicts++;
                    Entry copy = makeConflictCopy(remoteE);
                    ctx.handledCopyIds.add(copy.id);
                    if (!local.containsKey(copy.id)) {
                        local.put(copy.id, copy);
                        ctx.uploadEntry(copy);
                    }
                }
                ctx.uploadEntry(localE);
                continue;
            }
            if (!localChanged && !remoteChanged) continue;
            if (localChanged && !remoteChanged) { ctx.uploadEntry(localE); continue; }
            if (!localChanged && remoteChanged) {
                local.put(id, remoteE); ctx.downloaded++;
                continue;
            }
            // Both changed and content differs: newer wins, loser kept as copy.
            ctx.conflicts++;
            boolean remoteWins = isoToMillis(remoteE.updatedAt) > isoToMillis(localE.updatedAt);
            Entry loser = remoteWins ? localE : remoteE;
            Entry copy = makeConflictCopy(loser);
            ctx.handledCopyIds.add(copy.id);
            if (!local.containsKey(copy.id)) {
                local.put(copy.id, copy);
                ctx.uploadEntry(copy);
            }
            if (remoteWins) { local.put(id, remoteE); ctx.downloaded++; }
            else ctx.uploadEntry(localE);
        }

        // Migrate TOTP out of entries that arrived this round (remote
        // downloads, legacy merge, conflict copies). A removed
        // TOTP-only entry's cloud file moves to trash with a tombstone
        // (deletedAt at least its UpdatedAt, so peers drop the entry
        // and keep the record); a cleared entry is re-uploaded without
        // its Totp so the secret lives only in the record file.
        {
            VaultData mergedForMigration = new VaultData();
            mergedForMigration.entries = new ArrayList<>(local.values());
            mergedForMigration.totps = new ArrayList<>(localTotps.values());
            TotpMigrationResult mig = migrateTotpRecords(mergedForMigration);
            if (mig.changed()) {
                local.clear();
                for (Entry e : mergedForMigration.entries) local.put(e.id, e);
                localTotps.clear();
                for (TotpRecord r : mergedForMigration.totps) localTotps.put(r.id, r);
                ctx.localTotps = localTotps;
                for (Entry removed : mig.removedEntries) {
                    if (ctx.remoteEntryFiles.containsKey(removed.id)) {
                        String deletedAt = isoToMillis(removed.updatedAt)
                                > System.currentTimeMillis()
                            ? removed.updatedAt : nowIso();
                        String tombAt = ctx.tombstones.get(removed.id);
                        if (tombAt == null
                                || isoToMillis(deletedAt) > isoToMillis(tombAt))
                            ctx.uploadTombstone(removed.id, deletedAt, removed.title);
                        ctx.deleteRemoteEntry(removed.id);
                        ctx.deleted++;
                    }
                    next.pendingDeletions.remove(removed.id);
                    next.pendingUploads.remove(removed.id);
                }
                for (Entry clearedBefore : mig.clearedEntries) {
                    Entry cleared = local.get(clearedBefore.id);
                    if (cleared != null && !ctx.skippedIds.contains(cleared.id))
                        ctx.uploadEntry(cleared);
                }
            }
        }

        // ---- TOTP record sync (after entries, before backup) ----
        {
            Map<String,String> stateTotpIdByFile = new HashMap<>();
            for (Map.Entry<String,String> en : state.totpFiles.entrySet())
                stateTotpIdByFile.put(en.getValue(), en.getKey());
            int totpSkippedBefore = ctx.skippedFiles.size();
            // Unchanged TOTP files (etag + known hash in state) are not
            // re-downloaded/re-decrypted; content is fetched lazily by
            // downloadTotp only when a decision needs it. Changed or
            // unknown files download+decrypt in parallel.
            List<RemoteFile> totpFilesToFetch = new ArrayList<>();
            Map<String,String> totpFetchKnownIdByFile = new HashMap<>();
            for (RemoteFile f : remoteTotpList) {
                if (!f.name.endsWith(".mvlt")) continue;
                String knownId = stateTotpIdByFile.get(f.name);
                if (knownId != null && etagUnchanged(f.etag, state.totpEtags.get(knownId))
                        && state.totpHashes.containsKey(knownId)
                        && !ctx.remoteTotpFiles.containsKey(knownId)) {
                    ctx.remoteTotpFiles.put(knownId, f.name);
                    ctx.remoteTotpEtags.put(knownId, f.etag);
                    continue;
                }
                totpFilesToFetch.add(f);
                if (knownId != null) totpFetchKnownIdByFile.put(f.name, knownId);
            }
            for (Fetched fetched : fetchDecryptAll(cfg, password, transport,
                    totpFilesToFetch, Core::totpRelPath)) {
                RemoteFile f = fetched.file;
                if (fetched.missing) continue;
                if (fetched.undecryptable || fetched.data.totps == null
                        || fetched.data.totps.isEmpty()) {
                    // Isolate one bad TOTP file; it never drags down
                    // entry sync or the other records.
                    ctx.skippedFiles.add("totp/" + f.name);
                    ctx.skippedTotpFileNames.add(f.name);
                    String knownId = totpFetchKnownIdByFile.get(f.name);
                    if (knownId != null) ctx.skippedTotpIds.add(knownId);
                    continue;
                }
                TotpRecord remoteR = fetched.data.totps.get(0);
                String id = remoteR.id;
                String existingFile = ctx.remoteTotpFiles.get(id);
                if (existingFile != null) {
                    // Two files for one id (rename race): keep newer,
                    // trash the stale copy.
                    TotpRecord existing = ctx.remoteTotpCache.get(id);
                    if (existing == null) {
                        try { existing = ctx.downloadTotp(id); }
                        catch (Exception undecryptable) { existing = null; }
                    }
                    boolean thisNewer = existing == null
                        || isoToMillis(remoteR.updatedAt) > isoToMillis(existing.updatedAt);
                    if (thisNewer) {
                        ctx.trashTotpFile(existingFile, id);
                        ctx.remoteTotpFiles.put(id, f.name);
                        ctx.remoteTotpEtags.put(id, f.etag);
                        ctx.remoteTotpCache.put(id, cloneTotpRecord(remoteR));
                    } else {
                        ctx.trashTotpFile(f.name, id);
                    }
                    continue;
                }
                ctx.remoteTotpFiles.put(id, f.name);
                ctx.remoteTotpEtags.put(id, f.etag);
                ctx.remoteTotpCache.put(id, cloneTotpRecord(remoteR));
            }
            Map<String,String> stateTotpTombIdByFile = new HashMap<>();
            for (Map.Entry<String,String> en : state.totpTombstoneFiles.entrySet())
                stateTotpTombIdByFile.put(en.getValue(), en.getKey());
            List<RemoteFile> totpTombFilesToFetch = new ArrayList<>();
            for (RemoteFile f : remoteTotpTombstoneList) {
                if (!f.name.endsWith(".mvlt")) continue;
                String knownId = stateTotpTombIdByFile.get(f.name);
                if (knownId != null
                        && etagUnchanged(f.etag, state.totpTombstoneEtags.get(knownId))
                        && state.knownTotpTombstones.containsKey(knownId)
                        && !ctx.remoteTotpTombstoneFiles.containsKey(knownId)) {
                    ctx.totpTombstones.put(knownId, state.knownTotpTombstones.get(knownId));
                    String title = state.totpTombstoneTitles.get(knownId);
                    if (title != null && !title.isEmpty())
                        ctx.totpTombstoneTitles.put(knownId, title);
                    ctx.remoteTotpTombstoneFiles.put(knownId, f.name);
                    ctx.remoteTotpTombstoneEtags.put(knownId, f.etag);
                    continue;
                }
                totpTombFilesToFetch.add(f);
            }
            for (Fetched fetched : fetchDecryptAll(cfg, password, transport,
                    totpTombFilesToFetch, Core::totpTombstoneRelPath)) {
                RemoteFile f = fetched.file;
                if (fetched.missing) continue;
                if (fetched.undecryptable) {
                    ctx.skippedFiles.add("totp-tombstones/" + f.name);
                    continue;
                }
                VaultData d = fetched.data;
                String fileId = f.name.substring(0, f.name.length() - 5);
                String id = d.deletedId.isEmpty() ? fileId : d.deletedId;
                String at = d.deletedAt.isEmpty() ? d.updatedAt : d.deletedAt;
                String existingAt = ctx.totpTombstones.get(id);
                if (existingAt != null && isoToMillis(existingAt) >= isoToMillis(at)
                        && ctx.remoteTotpTombstoneFiles.containsKey(id)) {
                    transport.delete(cfg, totpTombstoneRelPath(f.name));
                    continue;
                }
                String oldFile = ctx.remoteTotpTombstoneFiles.get(id);
                if (oldFile != null && !oldFile.equals(f.name))
                    transport.delete(cfg, totpTombstoneRelPath(oldFile));
                ctx.totpTombstones.put(id, at);
                if (!d.deletedTitle.isEmpty())
                    ctx.totpTombstoneTitles.put(id, d.deletedTitle);
                ctx.remoteTotpTombstoneFiles.put(id, f.name);
                ctx.remoteTotpTombstoneEtags.put(id, f.etag);
            }
            for (Map.Entry<String,String> e : state.knownTotpTombstones.entrySet())
                if (!ctx.totpTombstones.containsKey(e.getKey()))
                    ctx.totpTombstones.put(e.getKey(), e.getValue());
            if (ctx.skippedFiles.size() > totpSkippedBefore
                    && ctx.remoteTotpFiles.isEmpty()
                    && ctx.remoteEntryFiles.isEmpty()
                    && state.entryHashes.isEmpty() && state.totpHashes.isEmpty()) {
                // Every cloud file (entries and TOTP) is undecryptable:
                // master-password mismatch, not isolated corruption.
                throw new WrongPasswordException("云端 "
                    + ctx.skippedFiles.size()
                    + " 个文件都用当前主密码解不开（如 "
                    + ctx.skippedFiles.get(totpSkippedBefore)
                    + "），主密码可能与云端保险库不一致，或文件已损坏。本地数据未上传，避免覆盖云端数据。");
            }

            Set<String> totpIds = new LinkedHashSet<>();
            totpIds.addAll(localTotps.keySet());
            totpIds.addAll(ctx.remoteTotpFiles.keySet());
            totpIds.addAll(ctx.totpTombstones.keySet());
            totpIds.addAll(state.totpHashes.keySet());
            totpIds.addAll(state.pendingTotpDeletions.keySet());
            for (String id : totpIds) {
                if (ctx.skippedTotpIds.contains(id)) continue; // bad remote: leave both sides
                TotpRecord localR = localTotps.get(id);
                TotpRecord remoteR = ctx.remoteTotpCache.get(id);
                boolean remoteExists = ctx.remoteTotpFiles.containsKey(id);
                String tombAt = ctx.totpTombstones.get(id);
                String pendingValue = next.pendingTotpDeletions.get(id);
                String pendingAt = pendingValue == null
                    ? null : pendingTotpDeletedAt(pendingValue);

                if (localR == null && pendingAt != null) {
                    // Deleted locally; propagate unless a newer remote
                    // edit wins (record UpdatedAt vs DeletedAt).
                    if (remoteExists && remoteR == null) {
                        remoteR = ctx.downloadTotp(id);
                        remoteExists = ctx.remoteTotpFiles.containsKey(id);
                    }
                    if (remoteR != null
                            && isoToMillis(remoteR.updatedAt) > isoToMillis(pendingAt)
                            && (tombAt == null
                                || isoToMillis(remoteR.updatedAt) > isoToMillis(tombAt))) {
                        localTotps.put(id, cloneTotpRecord(remoteR));
                        ctx.totpDownloaded++;
                        next.pendingTotpDeletions.remove(id);
                        ctx.deleteRemoteTotpTombstone(id);
                        continue;
                    }
                    if (tombAt == null || isoToMillis(pendingAt) > isoToMillis(tombAt))
                        ctx.uploadTotpTombstone(id, pendingAt,
                            ctx.totpTitleHintFor(id, remoteR, pendingValue));
                    if (remoteExists) ctx.deleteRemoteTotp(id);
                    next.pendingTotpDeletions.remove(id);
                    ctx.totpDeleted++;
                    continue;
                }
                if (localR == null && !remoteExists) continue; // tombstone/state only
                if (localR == null) { // only remote
                    if (remoteR == null) remoteR = ctx.downloadTotp(id);
                    if (remoteR == null) continue;
                    if (tombAt != null
                            && isoToMillis(tombAt) >= isoToMillis(remoteR.updatedAt)) {
                        ctx.deleteRemoteTotp(id); ctx.totpDeleted++;
                        continue;
                    }
                    if (tombAt != null) ctx.deleteRemoteTotpTombstone(id);
                    localTotps.put(id, cloneTotpRecord(remoteR));
                    ctx.totpDownloaded++;
                    continue;
                }
                // Local present; resolve tombstone first.
                if (tombAt != null) {
                    if (explicitTotpUploads.contains(id)) {
                        ctx.deleteRemoteTotpTombstone(id); // explicit re-import resurrects
                    } else if (isoToMillis(tombAt) >= isoToMillis(localR.updatedAt)) {
                        if (remoteExists && remoteR == null) {
                            remoteR = ctx.downloadTotp(id);
                            remoteExists = ctx.remoteTotpFiles.containsKey(id);
                        }
                        if (remoteR != null
                                && isoToMillis(remoteR.updatedAt) > isoToMillis(tombAt)) {
                            localTotps.put(id, cloneTotpRecord(remoteR));
                            ctx.totpDownloaded++;
                            ctx.deleteRemoteTotpTombstone(id);
                            continue;
                        }
                        localTotps.remove(id); ctx.totpDeleted++;
                        if (remoteExists) ctx.deleteRemoteTotp(id);
                        continue;
                    } else {
                        ctx.deleteRemoteTotpTombstone(id); // local edit newer: resurrect
                    }
                }
                if (!remoteExists) { ctx.uploadTotp(localR); continue; }
                String localHash = totpHash(localR);
                if (remoteR == null) {
                    // Etag proved the remote file is the last-synced
                    // version: unchanged local needs nothing, changed
                    // local uploads without downloading the remote.
                    if (!localHash.equals(state.totpHashes.get(id)))
                        ctx.uploadTotp(localR);
                    continue;
                }
                String remoteHash = totpHash(remoteR);
                if (localHash.equals(remoteHash)) continue;
                String stateHash = state.totpHashes.get(id);
                boolean localChanged = stateHash == null || !localHash.equals(stateHash);
                boolean remoteChanged = stateHash == null || !remoteHash.equals(stateHash);
                if (!localChanged && !remoteChanged) continue;
                if (localChanged && !remoteChanged) { ctx.uploadTotp(localR); continue; }
                if (!localChanged && remoteChanged) {
                    localTotps.put(id, cloneTotpRecord(remoteR));
                    ctx.totpDownloaded++;
                    continue;
                }
                // Both changed and differ: newer UpdatedAt wins.
                if (isoToMillis(remoteR.updatedAt) > isoToMillis(localR.updatedAt)) {
                    localTotps.put(id, cloneTotpRecord(remoteR));
                    ctx.totpDownloaded++;
                } else {
                    ctx.uploadTotp(localR);
                }
            }
            // Rename pass for records and their tombstones.
            for (TotpRecord r : new ArrayList<>(localTotps.values()))
                ctx.renameRemoteTotp(r);
            for (Map.Entry<String,String> en
                    : new ArrayList<>(ctx.remoteTotpTombstoneFiles.entrySet())) {
                if (localTotps.containsKey(en.getKey())) continue;
                String title = ctx.totpTombstoneTitles.get(en.getKey());
                if (title == null || title.isEmpty()) continue;
                String desired = tombstoneFileName(
                    en.getKey(), title, ctx.remoteTotpTombstoneFiles);
                if (!desired.equals(en.getValue())) {
                    try {
                        transport.move(cfg, totpTombstoneRelPath(en.getValue()),
                            totpTombstoneRelPath(desired));
                        ctx.remoteTotpTombstoneFiles.put(en.getKey(), desired);
                        ctx.renamed++;
                    } catch (Exception ignored) { /* next sync retries */ }
                }
            }
        }

        // Rename pass: UUID-named files migrate to title names, retitled
        // entries rename remotely, duplicate-title suffixes settle.
        for (Entry e : new ArrayList<>(local.values())) ctx.renameRemoteEntry(e);
        for (Map.Entry<String,String> en : new ArrayList<>(ctx.remoteTombstoneFiles.entrySet())) {
            if (local.containsKey(en.getKey())) continue;
            String title = ctx.tombstoneTitles.get(en.getKey());
            if (title == null || title.isEmpty()) continue; // unknown title: keep name
            String desired = tombstoneFileName(en.getKey(), title, ctx.remoteTombstoneFiles);
            if (!desired.equals(en.getValue())) {
                try {
                    transport.move(cfg, tombstoneRelPath(en.getValue()), tombstoneRelPath(desired));
                    ctx.remoteTombstoneFiles.put(en.getKey(), desired);
                    ctx.renamed++;
                } catch (Exception ignored) { /* next sync retries */ }
            }
        }

        if (didMigration) {
            String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .withZone(ZoneId.systemDefault()).format(Instant.now());
            try { transport.move(cfg, legacyName, "vault-legacy-backup-" + stamp + ".mvlt"); }
            catch (Exception ignored) { /* backup rename is best-effort; keep legacy */ }
            next.migrated = true;
            next.migrationPending = false;
        }

        // Cloud backup (whole vault): at most once a day. Per-entry
        // and per-TOTP files above already updated with this sync;
        // the whole-vault snapshot is only a recovery copy, so a
        // changed sync inside the day window just marks it pending
        // and the first sync after a day takes it (even if that round
        // changed nothing). When due, the newest backup file name is
        // checked first so a peer device's backup today also counts.
        // Backup failure never fails the sync itself; it stays
        // pending and retries on the next sync.
        String backupNote = "";
        boolean backupChanged = ctx.uploaded > 0 || ctx.downloaded > 0 || ctx.deleted > 0
            || ctx.conflicts > 0 || ctx.renamed > 0 || didMigration
            || ctx.totpUploaded > 0 || ctx.totpDownloaded > 0 || ctx.totpDeleted > 0;
        long backupNow = System.currentTimeMillis();
        boolean backupDue = next.lastCloudBackupAtMillis <= 0
            || backupNow - next.lastCloudBackupAtMillis >= CLOUD_BACKUP_INTERVAL_MS;
        if (!backupDue) {
            if (backupChanged) next.cloudBackupPending = true;
        } else {
            try {
                List<RemoteFile> existingBackups = new ArrayList<>();
                for (RemoteFile f : transport.list(cfg, "backup"))
                    if (f.name.startsWith("vault-backup-") && f.name.endsWith(".mvlt"))
                        existingBackups.add(f);
                long newestBackupAt = 0;
                for (RemoteFile f : existingBackups)
                    newestBackupAt = Math.max(newestBackupAt, cloudBackupNameMillis(f.name));
                if (newestBackupAt > 0
                        && backupNow - newestBackupAt < CLOUD_BACKUP_INTERVAL_MS) {
                    // A backup from today already exists (peer device,
                    // or pre-upgrade state that never recorded it).
                    next.lastCloudBackupAtMillis = Math.min(newestBackupAt, backupNow);
                    if (backupChanged) next.cloudBackupPending = true;
                    existingBackups.sort((x, y) -> y.name.compareTo(x.name));
                    for (int i = CLOUD_BACKUP_KEEP; i < existingBackups.size(); i++)
                        transport.delete(cfg, backupRelPath(existingBackups.get(i).name));
                } else if ((backupChanged || next.cloudBackupPending
                        || existingBackups.isEmpty())
                        && (!local.isEmpty() || !localTotps.isEmpty())) {
                    VaultData snapshot = new VaultData();
                    snapshot.entries = new ArrayList<>();
                    for (Entry e : local.values()) snapshot.entries.add(cloneEntry(e));
                    snapshot.totps = new ArrayList<>();
                    for (TotpRecord r : localTotps.values())
                        snapshot.totps.add(cloneTotpRecord(r));
                    snapshot.categories = new ArrayList<>(localData.categories);
                    snapshot.nextcloud = emptyConfig();
                    snapshot.updatedAt = nowIso();
                    String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                        .withZone(ZoneId.systemDefault()).format(Instant.now());
                    String name = "vault-backup-" + stamp + ".mvlt";
                    transport.upload(cfg, backupRelPath(name),
                        encryptVault(snapshot, password));
                    boolean replaced = false;
                    for (RemoteFile f : existingBackups)
                        if (f.name.equals(name)) replaced = true;
                    if (!replaced) existingBackups.add(new RemoteFile(name, ""));
                    existingBackups.sort((x, y) -> y.name.compareTo(x.name));
                    for (int i = CLOUD_BACKUP_KEEP; i < existingBackups.size(); i++)
                        transport.delete(cfg, backupRelPath(existingBackups.get(i).name));
                    next.lastCloudBackupAtMillis = backupNow;
                    next.cloudBackupPending = false;
                    backupNote = "、云端备份已更新（保留最近 " + CLOUD_BACKUP_KEEP + " 份）";
                } else {
                    // Due but nothing changed since the last backup and
                    // one exists: the snapshot would be identical.
                    if (newestBackupAt > 0)
                        next.lastCloudBackupAtMillis = Math.min(newestBackupAt, backupNow);
                    next.cloudBackupPending = false;
                    existingBackups.sort((x, y) -> y.name.compareTo(x.name));
                    for (int i = CLOUD_BACKUP_KEEP; i < existingBackups.size(); i++)
                        transport.delete(cfg, backupRelPath(existingBackups.get(i).name));
                }
            } catch (Exception backupFailed) {
                next.cloudBackupPending = true;
                backupNote = "、云端备份失败：" + backupFailed.getMessage();
            }
        }

        next.entryHashes.clear(); next.entryEtags.clear();
        for (Entry e : local.values()) {
            // A skipped (undecryptable) remote file keeps its OLD hash
            // and etag: recording the new local hash here would mark a
            // never-uploaded edit as synced, and every later sync
            // would skip it (etag unchanged, hash "unchanged") while
            // the cloud keeps the old password.
            String oldHash = state.entryHashes.get(e.id);
            if (ctx.skippedIds.contains(e.id) && oldHash != null)
                next.entryHashes.put(e.id, oldHash);
            else if (!ctx.skippedIds.contains(e.id))
                next.entryHashes.put(e.id, entryHash(e));
            String et = ctx.remoteEntryEtags.get(e.id);
            if (et == null && ctx.skippedIds.contains(e.id))
                et = state.entryEtags.get(e.id);
            if (et != null) next.entryEtags.put(e.id, et);
        }
        next.knownTombstones.clear();
        for (Map.Entry<String,String> e : ctx.tombstones.entrySet())
            if (!local.containsKey(e.getKey())) next.knownTombstones.put(e.getKey(), e.getValue());
        next.pendingDeletions.keySet().removeAll(local.keySet());
        // Everything local is on the cloud except skipped entries,
        // whose queued upload must survive for the next attempt.
        next.pendingUploads.keySet().retainAll(ctx.skippedIds);
        next.pendingUploads.keySet().retainAll(local.keySet());
        next.entryFiles.clear();
        for (Entry e : local.values()) {
            String file = ctx.remoteEntryFiles.get(e.id);
            if (file == null && ctx.skippedIds.contains(e.id))
                file = state.entryFiles.get(e.id);
            if (file != null) next.entryFiles.put(e.id, file);
        }
        next.tombstoneFiles.clear();
        for (Map.Entry<String,String> en : ctx.remoteTombstoneFiles.entrySet())
            if (!local.containsKey(en.getKey())) next.tombstoneFiles.put(en.getKey(), en.getValue());
        next.tombstoneEtags.clear(); next.tombstoneTitles.clear();
        for (Map.Entry<String,String> en : ctx.remoteTombstoneEtags.entrySet())
            if (!local.containsKey(en.getKey())) next.tombstoneEtags.put(en.getKey(), en.getValue());
        for (Map.Entry<String,String> en : ctx.tombstoneTitles.entrySet())
            if (!local.containsKey(en.getKey())) next.tombstoneTitles.put(en.getKey(), en.getValue());
        next.totpHashes.clear();
        for (TotpRecord r : localTotps.values()) {
            // A skipped (undecryptable) remote file keeps its old hash
            // so a local change still uploads once the file is fixed.
            String oldHash = state.totpHashes.get(r.id);
            if (ctx.skippedTotpIds.contains(r.id) && oldHash != null)
                next.totpHashes.put(r.id, oldHash);
            else if (!ctx.skippedTotpIds.contains(r.id))
                next.totpHashes.put(r.id, totpHash(r));
        }
        next.knownTotpTombstones.clear();
        for (Map.Entry<String,String> e : ctx.totpTombstones.entrySet())
            if (!localTotps.containsKey(e.getKey()))
                next.knownTotpTombstones.put(e.getKey(), e.getValue());
        next.pendingTotpDeletions.keySet().removeAll(localTotps.keySet());
        next.pendingTotpUploads.keySet().retainAll(ctx.skippedTotpIds);
        next.pendingTotpUploads.keySet().retainAll(localTotps.keySet());
        next.totpFiles.clear();
        for (TotpRecord r : localTotps.values()) {
            String file = ctx.remoteTotpFiles.get(r.id);
            if (file == null && ctx.skippedTotpIds.contains(r.id))
                file = state.totpFiles.get(r.id);
            if (file != null) next.totpFiles.put(r.id, file);
        }
        next.totpTombstoneFiles.clear();
        for (Map.Entry<String,String> en : ctx.remoteTotpTombstoneFiles.entrySet())
            if (!localTotps.containsKey(en.getKey()))
                next.totpTombstoneFiles.put(en.getKey(), en.getValue());
        next.totpEtags.clear();
        for (TotpRecord r : localTotps.values()) {
            String et = ctx.remoteTotpEtags.get(r.id);
            if (et == null && ctx.skippedTotpIds.contains(r.id))
                et = state.totpEtags.get(r.id);
            if (et != null) next.totpEtags.put(r.id, et);
        }
        next.totpTombstoneEtags.clear(); next.totpTombstoneTitles.clear();
        for (Map.Entry<String,String> en : ctx.remoteTotpTombstoneEtags.entrySet())
            if (!localTotps.containsKey(en.getKey()))
                next.totpTombstoneEtags.put(en.getKey(), en.getValue());
        for (Map.Entry<String,String> en : ctx.totpTombstoneTitles.entrySet())
            if (!localTotps.containsKey(en.getKey()))
                next.totpTombstoneTitles.put(en.getKey(), en.getValue());

        EntrySyncResult result = new EntrySyncResult();
        VaultData data = new VaultData();
        data.version = localData.version;
        data.entries = new ArrayList<>(local.values());
        data.totps = sortedTotpRecords(new ArrayList<>(localTotps.values()));
        data.categories = new ArrayList<>(localData.categories);
        for (Entry e : data.entries) ensureCategory(data, e.category);
        data.nextcloud = cloneConfig(localData.nextcloud);
        data.updatedAt = nowIso();
        result.data = data;
        result.uploaded = ctx.uploaded; result.downloaded = ctx.downloaded;
        result.skipped = ctx.skippedFiles.size();
        result.deleted = ctx.deleted; result.conflicts = ctx.conflicts;
        result.totpUploaded = ctx.totpUploaded;
        result.totpDownloaded = ctx.totpDownloaded;
        result.totpDeleted = ctx.totpDeleted;
        result.migrated = didMigration;
        boolean totpChanged = ctx.totpUploaded > 0
            || ctx.totpDownloaded > 0 || ctx.totpDeleted > 0;
        result.message = "已同步：上传 " + ctx.uploaded + "、下载 " + ctx.downloaded
            + "、删除 " + ctx.deleted + "、冲突 " + ctx.conflicts
            + (totpChanged ? "、TOTP 上传 " + ctx.totpUploaded
                + "、下载 " + ctx.totpDownloaded + "、删除 " + ctx.totpDeleted : "")
            + (ctx.renamed > 0 ? "、改名 " + ctx.renamed : "")
            + (ctx.deleted > 0 ? "（云端条目文件已移入 trash 保留）" : "")
            + (ctx.totpDeleted > 0 ? "（云端 TOTP 文件已移入 trash 保留）" : "")
            + backupNote
            + (ctx.skippedFiles.isEmpty() ? ""
                : "、跳过 " + ctx.skippedFiles.size() + " 个无法解码的云端文件（"
                  + ctx.skippedFiles.get(0) + "，主密码可能不同或文件损坏，未覆盖它）")
            + (didMigration ? "（旧保险库已迁移为条目级同步）" : "");
        next.lastStatus = result.message;
        next.lastSyncAtMillis = System.currentTimeMillis();
        state.commitFrom(next);
        return result;
    }

    /** Strip whitespace users paste around/inside an app password. */
    static String cleanAppPassword(String pw) {
        return pw == null ? "" : pw.replaceAll("\\s+", "");
    }
    static String[] remoteParts(NextcloudConfig cfg) {
        cfg.normalize(); // auto-correct MalanVault/ and directory-only paths
        List<String> out = new ArrayList<>();
        for (String part : cfg.remotePath.trim().split("/")) {
            String t = part.trim();
            if (!t.isEmpty() && !t.equals(".")) out.add(t);
        }
        if (out.isEmpty()) out.add("vault.mvlt");
        return out.toArray(new String[0]);
    }
    /** Normalize whatever the user pasted into the DAV root for their files:
     *  accepts bare host, trailing slash, /index.php, .../remote.php/dav,
     *  .../remote.php/dav/files, .../remote.php/dav/files/{user}, .../remote.php/webdav. */
    public static String buildDavRoot(NextcloudConfig cfg) throws Exception {
        String server = cfg.serverUrl.trim();
        while (server.endsWith("/")) server = server.substring(0, server.length() - 1);
        if (!server.toLowerCase(Locale.ROOT).startsWith("http")) server = "https://" + server;
        int q = server.indexOf('?'); if (q >= 0) server = server.substring(0, q);
        int h = server.indexOf('#'); if (h >= 0) server = server.substring(0, h);
        while (server.endsWith("/")) server = server.substring(0, server.length() - 1);
        String low = server.toLowerCase(Locale.ROOT);
        if (low.endsWith("/index.php")) {
            server = server.substring(0, server.length() - "/index.php".length());
            low = server.toLowerCase(Locale.ROOT);
        }
        String user = escape(cfg.username.trim());
        if (low.endsWith("/remote.php/webdav")) return server;
        int dav = low.indexOf("/remote.php/dav");
        if (dav >= 0) {
            String tail = server.substring(dav + "/remote.php/dav".length());
            if (tail.isEmpty()) return server + "/files/" + user;
            if (tail.equalsIgnoreCase("/files")) return server + "/" + user;
            return server; // already .../dav/files/{user} (or deeper)
        }
        return server + "/remote.php/dav/files/" + user;
    }
    public static String buildFileUrl(NextcloudConfig cfg) throws Exception {
        StringBuilder sb = new StringBuilder(buildDavRoot(cfg));
        for (String part : remoteParts(cfg)) sb.append('/').append(escape(part));
        return sb.toString();
    }
    /** Base directory parts = RemotePath's parent (default SevenfVault). */
    static String[] baseParts(NextcloudConfig cfg) {
        String[] parts = remoteParts(cfg);
        // Never empty: an empty base puts entries/backup/... at the
        // DAV root. normalizeRemotePath already guarantees a file
        // name; this guards the splice itself regardless.
        return parts.length > 1
            ? Arrays.copyOf(parts, parts.length - 1)
            : new String[]{"SevenfVault"};
    }
    public static String buildBaseUrl(NextcloudConfig cfg) throws Exception {
        StringBuilder sb = new StringBuilder(buildDavRoot(cfg));
        for (String part : baseParts(cfg)) sb.append('/').append(escape(part));
        return sb.toString();
    }
    /** URL for a path relative to the base directory, e.g. entries/{id}.mvlt. */
    public static String buildRelUrl(NextcloudConfig cfg, String relPath) throws Exception {
        StringBuilder sb = new StringBuilder(buildBaseUrl(cfg));
        if (relPath != null)
            for (String part : relPath.split("/"))
                if (!part.isEmpty() && !part.equals(".")) sb.append('/').append(escape(part));
        return sb.toString();
    }
    static String escape(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20")
            .replace("%7E", "~").replace("*", "%2A");
    }
    /** URL path only (no password ever in it) for error messages. */
    static String displayPath(String url) {
        try {
            URI u = new URI(url);
            return u.getScheme() + "://" + u.getHost()
                + (u.getPort() > 0 ? ":" + u.getPort() : "")
                + (u.getRawPath() == null ? "/" : u.getRawPath());
        } catch (Exception e) { return url; }
    }

    /**
     * WebDAV transport over a raw socket.
     * Why not HttpURLConnection: on Android it only allows
     * GET/POST/HEAD/OPTIONS/PUT/DELETE/TRACE and throws ProtocolException
     * for MKCOL, so creating the SevenfVault folder on first sync silently
     * failed and the PUT then returned HTTP 404. Desktop Java allows MKCOL,
     * which is why desktop-side tests never exposed this.
     */
    public static final class WebDavTransport implements Transport, EntryTransport {
        public static final class Resp {
            public int code; public Map<String,String> headers = new HashMap<>(); public byte[] body = new byte[0];
            /** Body framing was exact (chunked / content-length / empty
             *  status) and the server did not ask to close: the
             *  connection may be reused for the next request. */
            public boolean reusable;
            public String header(String name) { String v = headers.get(name.toLowerCase(Locale.ROOT)); return v == null ? "" : v; }
            String etag() {
                String e = header("etag");
                return normalizeEtag(e.isEmpty() ? header("oc-etag") : e);
            }
        }
        private Resp request(NextcloudConfig cfg, String method, String url, byte[] body) throws Exception {
            return request(cfg, method, url, body, null, null);
        }
        /** Gateway retry backoff (3.9.8); tests zero it. */
        public static long[] gatewayRetryDelaysMs = {600, 1500};
        static boolean isGatewayError(int code) {
            return code == 502 || code == 503 || code == 504;
        }
        private Resp request(NextcloudConfig cfg, String method, String url, byte[] body,
                             Map<String,String> extraHeaders, String contentType) throws Exception {
            // 502/503/504 = reverse proxy in front of Nextcloud
            // (backend down/restarting), not credentials: retry the
            // same request up to 3 attempts with short backoff
            // (honouring a capped Retry-After), then surface the
            // last response so httpError can explain it.
            for (int attempt = 0; ; attempt++) {
                Resp r = requestFollowingRedirects(cfg, method, url, body,
                    extraHeaders, contentType);
                if (!isGatewayError(r.code) || attempt >= 2) return r;
                long delay = gatewayRetryDelaysMs[Math.min(attempt,
                    gatewayRetryDelaysMs.length - 1)];
                try {
                    long retryAfterSec = Long.parseLong(r.header("retry-after").trim());
                    if (retryAfterSec * 1000 > delay)
                        delay = Math.min(retryAfterSec * 1000, 5000);
                } catch (Exception ignored) { /* no/invalid Retry-After */ }
                if (delay > 0) {
                    try { Thread.sleep(delay); }
                    catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("同步已中断");
                    }
                }
            }
        }
        private Resp requestFollowingRedirects(NextcloudConfig cfg, String method,
                String url, byte[] body, Map<String,String> extraHeaders,
                String contentType) throws Exception {
            String current = url; String m = method; byte[] payload = body;
            for (int hop = 0; hop <= 5; hop++) {
                Resp r = requestOnce(cfg, m, current, payload, extraHeaders, contentType);
                if (r.code == 301 || r.code == 302 || r.code == 303 || r.code == 307 || r.code == 308) {
                    String loc = r.header("location");
                    if (loc.isEmpty() || hop == 5) return r;
                    current = new URI(current).resolve(loc).toString();
                    if (r.code == 303) { m = "GET"; payload = null; }
                    continue;
                }
                return r;
            }
            throw new IOException("Nextcloud 重定向过多：" + displayPath(url));
        }
        // Keep-alive connection pool (per transport instance = per
        // sync): every request used to pay a fresh TCP+TLS handshake.
        // Connections idle over 4s are dropped instead of reused, so
        // a server-side keep-alive timeout rarely surfaces; if a
        // reused connection still turns out stale, idempotent
        // methods retry once on a fresh connection.
        private static final class Pooled {
            Socket socket; BufferedInputStream in; OutputStream out; long lastUsed;
        }
        private static final class StaleConnection extends IOException {
            StaleConnection(String msg) { super(msg); }
        }
        private final Map<String, Deque<Pooled>> idleConns = new HashMap<>();
        private final Set<String> ensuredDirs = ConcurrentHashMap.newKeySet();

        private Pooled checkout(String key) {
            long now = System.currentTimeMillis();
            synchronized (idleConns) {
                Deque<Pooled> deque = idleConns.get(key);
                if (deque == null) return null;
                Pooled conn;
                while ((conn = deque.pollFirst()) != null) {
                    if (!conn.socket.isClosed() && now - conn.lastUsed <= 4000)
                        return conn;
                    try { conn.socket.close(); } catch (Exception ignored) {}
                }
                return null;
            }
        }
        private void checkin(String key, Pooled conn) {
            conn.lastUsed = System.currentTimeMillis();
            synchronized (idleConns) {
                Deque<Pooled> deque = idleConns.computeIfAbsent(
                    key, k -> new ArrayDeque<>());
                if (deque.size() < SYNC_PARALLELISM) { deque.addFirst(conn); return; }
            }
            try { conn.socket.close(); } catch (Exception ignored) {}
        }

        private Resp requestOnce(NextcloudConfig cfg, String method, String url, byte[] body,
                                 Map<String,String> extraHeaders, String contentType) throws Exception {
            try {
                return requestOnceInner(cfg, method, url, body, extraHeaders, contentType, false);
            } catch (StaleConnection stale) {
                // Reused connection was closed by the server. Safe to
                // retry once fresh for idempotent methods (PUT resends
                // the same bytes, DELETE/MKCOL tolerate already-done);
                // MOVE is not retried, its outcome would be ambiguous.
                if (method.equals("GET") || method.equals("PUT")
                        || method.equals("DELETE") || method.equals("PROPFIND")
                        || method.equals("MKCOL") || method.equals("HEAD"))
                    return requestOnceInner(cfg, method, url, body, extraHeaders, contentType, true);
                throw stale;
            }
        }
        private Resp requestOnceInner(NextcloudConfig cfg, String method, String url, byte[] body,
                                 Map<String,String> extraHeaders, String contentType,
                                 boolean forceNew) throws Exception {
            URI u = new URI(url);
            String scheme = u.getScheme() == null ? "https" : u.getScheme().toLowerCase(Locale.ROOT);
            boolean tls = scheme.equals("https");
            if (!tls && !scheme.equals("http")) throw new IOException("不支持的服务器地址协议：" + scheme);
            String host = u.getHost();
            if (host == null) throw new IOException("服务器地址不正确：" + displayPath(url));
            int port = u.getPort() > 0 ? u.getPort() : (tls ? 443 : 80);
            String path = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
            if (u.getRawQuery() != null) path += "?" + u.getRawQuery();
            String poolKey = scheme + "://" + host + ":" + port;
            Pooled conn = forceNew ? null : checkout(poolKey);
            boolean reused = conn != null;
            if (conn == null) {
                Socket socket;
                if (tls) {
                    SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
                    SSLSocket ss = (SSLSocket) f.createSocket();
                    SSLParameters params = ss.getSSLParameters();
                    params.setEndpointIdentificationAlgorithm("HTTPS");
                    if (!host.matches("[0-9.]+") && !host.contains(":"))
                        params.setServerNames(Collections.singletonList(new SNIHostName(host)));
                    ss.setSSLParameters(params);
                    socket = ss;
                } else socket = new Socket();
                try {
                    socket.connect(new InetSocketAddress(host, port), 15000);
                    socket.setSoTimeout(30000);
                    if (socket instanceof SSLSocket) ((SSLSocket) socket).startHandshake();
                } catch (Exception connectFailed) {
                    try { socket.close(); } catch (Exception ignored) {}
                    throw connectFailed;
                }
                conn = new Pooled();
                conn.socket = socket;
                conn.in = new BufferedInputStream(socket.getInputStream());
                conn.out = socket.getOutputStream();
            }
            try {
                StringBuilder req = new StringBuilder();
                req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
                req.append("Host: ").append(host.contains(":") ? "[" + host + "]" : host);
                if (u.getPort() > 0) req.append(':').append(port);
                req.append("\r\n");
                String token = Base64.getEncoder().encodeToString(
                    (cfg.username.trim() + ":" + cleanAppPassword(cfg.appPassword))
                        .getBytes(StandardCharsets.UTF_8));
                req.append("Authorization: Basic ").append(token).append("\r\n");
                req.append("User-Agent: SevenfVault/3.9.10\r\nAccept: */*\r\nConnection: keep-alive\r\n");
                if (extraHeaders != null)
                    for (Map.Entry<String,String> h : extraHeaders.entrySet())
                        req.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
                if (body != null) {
                    req.append("Content-Type: ")
                       .append(contentType == null ? "application/octet-stream" : contentType)
                       .append("\r\n");
                    req.append("Content-Length: ").append(body.length).append("\r\n");
                } else if (method.equals("PUT") || method.equals("MKCOL") || method.equals("POST")) {
                    req.append("Content-Length: 0\r\n");
                }
                req.append("\r\n");
                conn.out.write(req.toString().getBytes(StandardCharsets.UTF_8));
                if (body != null) conn.out.write(body);
                conn.out.flush();
                Resp resp = readResponse(conn.in);
                if (resp.reusable) checkin(poolKey, conn);
                else try { conn.socket.close(); } catch (Exception ignored) {}
                return resp;
            } catch (IOException io) {
                try { conn.socket.close(); } catch (Exception ignored) {}
                if (reused) throw new StaleConnection(
                    "Nextcloud 连接已断开（" + io.getMessage() + "），请重试同步");
                throw io;
            }
        }
        /** Visible for tests: parses one HTTP response (status/headers/chunked or length body). */
        public static Resp readResponse(BufferedInputStream in) throws Exception {
            Resp r = new Resp();
            String status = readLine(in);
            if (status == null) throw new IOException("Nextcloud 无响应（连接被关闭）");
            String[] sp = status.split(" ", 3);
            if (sp.length < 2) throw new IOException("Nextcloud 响应异常：" + status);
            r.code = Integer.parseInt(sp[1]);
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) r.headers.put(line.substring(0, c).trim().toLowerCase(Locale.ROOT),
                                         line.substring(c + 1).trim());
            }
            if (r.code == 100) return readResponse(in);
            boolean closeAfter = r.header("connection")
                .toLowerCase(Locale.ROOT).contains("close");
            if (r.code == 204 || r.code == 304) {
                r.body = new byte[0]; r.reusable = !closeAfter; return r;
            }
            String te = r.header("transfer-encoding").toLowerCase(Locale.ROOT);
            if (te.contains("chunked")) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                while (true) {
                    String sizeLine = readLine(in);
                    if (sizeLine == null) break;
                    int semi = sizeLine.indexOf(';');
                    int size = Integer.parseInt((semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim(), 16);
                    if (size == 0) { // trailers until blank line
                        String t; while ((t = readLine(in)) != null && !t.isEmpty()) {}
                        break;
                    }
                    copyN(in, bos, size);
                    readLine(in); // trailing CRLF
                }
                r.body = bos.toByteArray();
                r.reusable = !closeAfter;
            } else if (!r.header("content-length").isEmpty()) {
                int len = Integer.parseInt(r.header("content-length").trim());
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                copyN(in, bos, len);
                r.body = bos.toByteArray();
                r.reusable = !closeAfter;
            } else {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192]; int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                r.body = bos.toByteArray();
            }
            return r;
        }
        private static String readLine(InputStream in) throws Exception {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            int c; boolean any = false;
            while ((c = in.read()) >= 0) {
                any = true;
                if (c == '\n') break;
                if (c != '\r') bos.write(c);
            }
            if (!any && bos.size() == 0) return null;
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
        private static void copyN(InputStream in, OutputStream out, int n) throws Exception {
            byte[] buf = new byte[8192]; int left = n;
            while (left > 0) {
                int read = in.read(buf, 0, Math.min(buf.length, left));
                if (read < 0) break;
                out.write(buf, 0, read); left -= read;
            }
        }
        private IOException httpError(String what, int code, String url) {
            if (code == 401 || code == 403)
                return new IOException("Nextcloud 认证失败（HTTP " + code + "）：检查用户名和应用密码，路径 "
                    + displayPath(url));
            if (isGatewayError(code))
                return new IOException("Nextcloud " + what + "失败：服务器网关错误（HTTP " + code
                    + "），不是账号密码问题。已自动重试仍失败，请稍后重试，"
                    + "并检查 Nextcloud 服务/反向代理是否正常。路径 " + displayPath(url));
            return new IOException("Nextcloud " + what + "失败（HTTP " + code + "），路径 " + displayPath(url));
        }
        // ----- legacy single-file transport (first-download flow) -----
        public byte[] download(NextcloudConfig cfg, String[] etagHolder) throws Exception {
            String[] parts = remoteParts(cfg);
            return download(cfg, parts[parts.length - 1], etagHolder);
        }
        public String upload(NextcloudConfig cfg, byte[] bytes) throws Exception {
            String[] parts = remoteParts(cfg);
            return upload(cfg, parts[parts.length - 1], bytes);
        }

        // ----- entry-level transport (paths relative to base directory) -----
        public byte[] download(NextcloudConfig cfg, String relPath, String[] etagHolder) throws Exception {
            String url = buildRelUrl(cfg, relPath);
            Resp r = request(cfg, "GET", url, null);
            if (r.code == 404) return null;
            if (r.code < 200 || r.code >= 300) throw httpError("下载", r.code, url);
            etagHolder[0] = r.etag();
            return r.body;
        }
        public String upload(NextcloudConfig cfg, String relPath, byte[] bytes) throws Exception {
            String url = buildRelUrl(cfg, relPath);
            Resp r = request(cfg, "PUT", url, bytes);
            if (r.code == 404 || r.code == 409) {
                // Parent collection missing: create it once and retry.
                int slash = relPath.lastIndexOf('/');
                ensureDir(cfg, slash >= 0 ? relPath.substring(0, slash) : "", true);
                r = request(cfg, "PUT", url, bytes);
            }
            if (r.code < 200 || r.code >= 300) throw httpError("上传", r.code, url);
            return r.etag();
        }
        public void delete(NextcloudConfig cfg, String relPath) throws Exception {
            String url = buildRelUrl(cfg, relPath);
            Resp r = request(cfg, "DELETE", url, null);
            if (r.code == 404) return; // already gone
            if (r.code < 200 || r.code >= 300) throw httpError("删除", r.code, url);
        }
        public void move(NextcloudConfig cfg, String fromRel, String toRel) throws Exception {
            String url = buildRelUrl(cfg, fromRel);
            Map<String,String> headers = new LinkedHashMap<>();
            headers.put("Destination", buildRelUrl(cfg, toRel));
            headers.put("Overwrite", "F");
            Resp r = request(cfg, "MOVE", url, null, headers, null);
            if (r.code < 200 || r.code >= 300) throw httpError("改名", r.code, url);
        }
        /** Create base + relDir collections; 201 created / 405 exists are fine. */
        public void ensureDir(NextcloudConfig cfg, String relDir) throws Exception {
            ensureDir(cfg, relDir, false);
        }
        private void ensureDir(NextcloudConfig cfg, String relDir, boolean force) throws Exception {
            List<String> segments = new ArrayList<>(Arrays.asList(baseParts(cfg)));
            if (relDir != null)
                for (String part : relDir.split("/"))
                    if (!part.isEmpty() && !part.equals(".")) segments.add(part);
            String acc = buildDavRoot(cfg);
            for (String segment : segments) {
                acc += "/" + escape(segment);
                if (!force && ensuredDirs.contains(acc)) continue;
                Resp r = request(cfg, "MKCOL", acc, null);
                if (r.code == 201 || r.code == 405 || (r.code >= 200 && r.code < 300)) {
                    ensuredDirs.add(acc);
                    continue;
                }
                if (r.code == 404)
                    throw new IOException("Nextcloud 建目录失败（HTTP 404），路径 " + displayPath(acc)
                        + "：用户名须填 Nextcloud 登录名/用户ID（不是邮箱或显示名），并确认服务器地址正确");
                throw httpError("建目录", r.code, acc);
            }
        }
        public List<RemoteFile> list(NextcloudConfig cfg, String dir) throws Exception {
            String url = buildRelUrl(cfg, dir);
            Map<String,String> headers = new LinkedHashMap<>();
            headers.put("Depth", "1");
            byte[] body = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<d:propfind xmlns:d=\"DAV:\"><d:prop><d:getetag/><d:resourcetype/>"
                + "</d:prop></d:propfind>").getBytes(StandardCharsets.UTF_8);
            Resp r = request(cfg, "PROPFIND", url, body, headers, "application/xml; charset=utf-8");
            if (r.code == 404) return new ArrayList<>();
            if (r.code != 207 && (r.code < 200 || r.code >= 300)) throw httpError("列目录", r.code, url);
            return parsePropfind(new String(r.body, StandardCharsets.UTF_8));
        }
        /** Parse a PROPFIND 207 body: file name + etag per response, collections skipped.
         *  Visible for tests. Namespace prefixes vary by server (d:, D:, none). */
        public static List<RemoteFile> parsePropfind(String xml) throws Exception {
            List<RemoteFile> out = new ArrayList<>();
            String low = xml.toLowerCase(Locale.ROOT);
            int pos = 0;
            while (true) {
                int start = indexOfTag(low, "response", pos, false);
                if (start < 0) break;
                int end = indexOfTag(low, "response", start, true);
                if (end < 0) break;
                String block = xml.substring(start, end);
                String blockLow = low.substring(start, end);
                pos = end;
                if (blockLow.contains("collection")) continue; // directory itself / subdirs
                String href = tagText(block, blockLow, "href");
                if (href.isEmpty()) continue;
                while (href.endsWith("/")) href = href.substring(0, href.length() - 1);
                int slash = href.lastIndexOf('/');
                String name = slash >= 0 ? href.substring(slash + 1) : href;
                name = URLDecoder.decode(name.replace("+", "%2B"), "UTF-8"); // literal + in href is not a space
                if (name.isEmpty()) continue;
                out.add(new RemoteFile(name, normalizeEtag(xmlUnescape(tagText(block, blockLow, "getetag")))));
            }
            return out;
        }
        private static int indexOfTag(String lowXml, String tag, int from, boolean closing) {
            // matches <d:response, <response, </d:response etc.
            String needle = (closing ? "</" : "<");
            int i = from;
            while (true) {
                i = lowXml.indexOf(needle, i);
                if (i < 0) return -1;
                int j = i + needle.length();
                int colon = lowXml.indexOf(':', j);
                int gt = lowXml.indexOf('>', j);
                if (gt < 0) return -1;
                int nameStart = (colon >= 0 && colon < gt) ? colon + 1 : j;
                if (lowXml.startsWith(tag, nameStart)) {
                    int after = nameStart + tag.length();
                    if (after >= lowXml.length() || "> /".indexOf(lowXml.charAt(after)) >= 0)
                        return closing ? gt + 1 : i;
                }
                i = j;
            }
        }
        private static String tagText(String block, String blockLow, String tag) {
            int open = indexOfTag(blockLow, tag, 0, false);
            if (open < 0) return "";
            int gt = blockLow.indexOf('>', open);
            if (gt < 0 || blockLow.charAt(gt - 1) == '/') return ""; // self-closing
            // Find the matching closing tag start directly (</prefix:tag>).
            int from = gt + 1;
            while (true) {
                int closeStart = blockLow.indexOf("</", from);
                if (closeStart < 0) return "";
                int nameStart = closeStart + 2;
                int colon = blockLow.indexOf(':', nameStart);
                int closeGt = blockLow.indexOf('>', nameStart);
                if (closeGt < 0) return "";
                if (colon >= 0 && colon < closeGt) nameStart = colon + 1;
                if (blockLow.startsWith(tag, nameStart)
                        && (nameStart + tag.length() >= blockLow.length()
                            || "> /".indexOf(blockLow.charAt(nameStart + tag.length())) >= 0)) {
                    return block.substring(gt + 1, closeStart).trim();
                }
                from = closeGt + 1;
            }
        }
        private static String xmlUnescape(String s) {
            return s.replace("&quot;", "\"").replace("&apos;", "'")
                    .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
        }
    }

    // ---------- minimal JSON ----------
    public static final class Json {
        public static Object parse(String s) {
            int[] pos = {0};
            Object v = readValue(s, pos);
            skipWs(s, pos);
            if (pos[0] != s.length()) throw new IllegalArgumentException("trailing data");
            return v;
        }
        private static void skipWs(String s, int[] p) {
            while (p[0] < s.length() && Character.isWhitespace(s.charAt(p[0]))) p[0]++;
        }
        private static Object readValue(String s, int[] p) {
            skipWs(s, p);
            if (p[0] >= s.length()) throw new IllegalArgumentException("eof");
            char c = s.charAt(p[0]);
            if (c == '{') {
                p[0]++; Map<String,Object> m = new LinkedHashMap<>();
                skipWs(s, p);
                if (p[0] < s.length() && s.charAt(p[0]) == '}') { p[0]++; return m; }
                while (true) {
                    skipWs(s, p);
                    String key = readString(s, p);
                    skipWs(s, p);
                    expect(s, p, ':');
                    m.put(key, readValue(s, p));
                    skipWs(s, p);
                    if (p[0] < s.length() && s.charAt(p[0]) == ',') { p[0]++; continue; }
                    expect(s, p, '}');
                    return m;
                }
            }
            if (c == '[') {
                p[0]++; List<Object> list = new ArrayList<>();
                skipWs(s, p);
                if (p[0] < s.length() && s.charAt(p[0]) == ']') { p[0]++; return list; }
                while (true) {
                    list.add(readValue(s, p));
                    skipWs(s, p);
                    if (p[0] < s.length() && s.charAt(p[0]) == ',') { p[0]++; continue; }
                    expect(s, p, ']');
                    return list;
                }
            }
            if (c == '"') return readString(s, p);
            if (s.startsWith("true", p[0])) { p[0] += 4; return Boolean.TRUE; }
            if (s.startsWith("false", p[0])) { p[0] += 5; return Boolean.FALSE; }
            if (s.startsWith("null", p[0])) { p[0] += 4; return null; }
            int start = p[0];
            while (p[0] < s.length() && "-+0123456789.eE".indexOf(s.charAt(p[0])) >= 0) p[0]++;
            if (start == p[0]) throw new IllegalArgumentException("bad value at " + p[0]);
            return Double.parseDouble(s.substring(start, p[0]));
        }
        private static void expect(String s, int[] p, char c) {
            if (p[0] >= s.length() || s.charAt(p[0]) != c) throw new IllegalArgumentException("expected " + c);
            p[0]++;
        }
        private static String readString(String s, int[] p) {
            expect(s, p, '"');
            StringBuilder sb = new StringBuilder();
            while (p[0] < s.length()) {
                char c = s.charAt(p[0]++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (p[0] >= s.length()) break;
                    char e = s.charAt(p[0]++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u': sb.append((char) Integer.parseInt(s.substring(p[0], p[0] + 4), 16)); p[0] += 4; break;
                        default: throw new IllegalArgumentException("bad escape");
                    }
                } else sb.append(c);
            }
            throw new IllegalArgumentException("unterminated string");
        }
        public static String write(Object v) { StringBuilder sb = new StringBuilder(); writeVal(v, sb, false, 0); return sb.toString(); }
        public static String writePretty(Object v) { StringBuilder sb = new StringBuilder(); writeVal(v, sb, true, 0); return sb.toString(); }
        private static void writeVal(Object v, StringBuilder sb, boolean pretty, int indent) {
            if (v == null) sb.append("null");
            else if (v instanceof String) writeString((String) v, sb);
            else if (v instanceof Boolean) sb.append(v);
            else if (v instanceof Number) {
                double d = ((Number) v).doubleValue();
                if (d == Math.rint(d) && !Double.isInfinite(d)) sb.append(Long.toString((long) d));
                else sb.append(v);
            } else if (v instanceof Map) {
                Map<?,?> m = (Map<?,?>) v;
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?,?> e : m.entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    if (pretty) { sb.append('\n'); indent(sb, indent + 1); }
                    writeString(String.valueOf(e.getKey()), sb);
                    sb.append(':');
                    if (pretty) sb.append(' ');
                    writeVal(e.getValue(), sb, pretty, indent + 1);
                }
                if (pretty && !m.isEmpty()) { sb.append('\n'); indent(sb, indent); }
                sb.append('}');
            } else if (v instanceof List) {
                List<?> list = (List<?>) v;
                sb.append('[');
                boolean first = true;
                for (Object o : list) {
                    if (!first) sb.append(',');
                    first = false;
                    if (pretty) { sb.append('\n'); indent(sb, indent + 1); }
                    writeVal(o, sb, pretty, indent + 1);
                }
                if (pretty && !list.isEmpty()) { sb.append('\n'); indent(sb, indent); }
                sb.append(']');
            } else writeString(String.valueOf(v), sb);
        }
        private static void indent(StringBuilder sb, int n) { for (int i = 0; i < n; i++) sb.append("  "); }
        private static void writeString(String s, StringBuilder sb) {
            sb.append('"');
            for (char c : s.toCharArray()) {
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                        else sb.append(c);
                }
            }
            sb.append('"');
        }
    }
}
