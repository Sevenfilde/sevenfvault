using System.Globalization;
using System.Net;
using System.Net.Http.Headers;
using System.Xml.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace MalanVault;

/// One account group of an entry (a site may have several accounts).
/// JSON field names match the Android model: Accounts: [{Username, Password}].
public sealed class VaultAccount
{
    public string Username { get; set; } = "";
    public string Password { get; set; } = "";
    public VaultAccount() { }
    public VaultAccount(string username, string password)
    {
        Username = username ?? "";
        Password = password ?? "";
    }
}

public sealed class VaultEntry
{
    public string Id { get; set; } = Guid.NewGuid().ToString("N");
    public string Title { get; set; } = "";
    /// Legacy single-account fields, kept as a mirror of Accounts[0] so
    /// old-version readers still see the first account.
    public string Username { get; set; } = "";
    public string Password { get; set; } = "";
    /// All account groups. Old data without Accounts migrates to group 1
    /// via NormalizeAccounts().
    public List<VaultAccount> Accounts { get; set; } = new();
    /// Legacy TOTP field (2.4.5): canonical otpauth URI, "" = none.
    /// Since 2.4.6 TOTP lives in independent TotpRecords; this field is
    /// kept only so old data/files still decode, and migration
    /// (Totp.MigrateTotpRecords) extracts it and leaves it "".
    public string Totp { get; set; } = "";

    /// Ensure Accounts and the legacy Username/Password mirror agree:
    /// no groups but legacy fields set -> they become group 1;
    /// groups present -> legacy fields sync to group 1.
    public void NormalizeAccounts()
    {
        Accounts ??= new List<VaultAccount>();
        Accounts.RemoveAll(a => a == null);
        Username ??= "";
        Password ??= "";
        Totp ??= "";
        foreach (var a in Accounts)
        {
            a.Username ??= "";
            a.Password ??= "";
        }
        if (Accounts.Count == 0)
        {
            if (Username.Length > 0 || Password.Length > 0)
                Accounts.Add(new VaultAccount(Username, Password));
        }
        else
        {
            Username = Accounts[0].Username;
            Password = Accounts[0].Password;
        }
    }
    public string Url { get; set; } = "";
    public string Notes { get; set; } = "";
    public string Category { get; set; } = "默认";
    public List<string> Tags { get; set; } = new();
    public bool Favorite { get; set; }
    public DateTimeOffset CreatedAt { get; set; } = DateTimeOffset.UtcNow;
    public DateTimeOffset UpdatedAt { get; set; } = DateTimeOffset.UtcNow;
}

/// Independent TOTP record (2.4.6, same model as Android). Totp holds
/// the canonical otpauth URI built by Totp.ParseTotpInput:
/// otpauth://totp/{label}?secret={BASE32}&issuer={issuer}
/// &algorithm=SHA1|SHA256|SHA512&digits=6|8&period=30
/// JSON field names are PascalCase (System.Text.Json defaults).
public sealed class TotpRecord
{
    public string Id { get; set; } = Guid.NewGuid().ToString("N");
    public string Name { get; set; } = "";
    public string Account { get; set; } = "";
    public string Totp { get; set; } = "";
    public DateTimeOffset CreatedAt { get; set; } = DateTimeOffset.UtcNow;
    public DateTimeOffset UpdatedAt { get; set; } = DateTimeOffset.UtcNow;

    public void Normalize()
    {
        Id = string.IsNullOrEmpty(Id) ? Guid.NewGuid().ToString("N") : Id;
        Name ??= "";
        Account ??= "";
        Totp ??= "";
    }
}

public sealed class NextcloudConfig
{
    public bool Enabled { get; set; }
    public string ServerUrl { get; set; } = "";
    public string Username { get; set; } = "";
    public string AppPassword { get; set; } = "";
    public string RemotePath { get; set; } = "SevenfVault/vault.mvlt";
    public bool AutoSync { get; set; } = true;
    public int IntervalMinutes { get; set; } = 5;

    /// Legacy installs saved the pre-rename folder "MalanVault/...".
    /// That folder is not where Android / current builds sync, so an
    /// old config would create/sync a separate empty vault. Rewrite
    /// only that leading segment to "SevenfVault", keeping the rest
    /// of the path (file name included); custom paths are untouched.
    public static string NormalizeRemotePath(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return "SevenfVault/vault.mvlt";
        var trimmed = path.Trim();
        bool directoryOnly = trimmed.EndsWith('/') || trimmed.EndsWith('\\');
        var parts = trimmed.Replace('\\', '/').Split('/')
            .Select(x => x.Trim()).Where(x => x.Length > 0 && x != ".").ToArray();
        if (parts.Length == 0) return "SevenfVault/vault.mvlt";
        if (string.Equals(parts[0], "MalanVault", StringComparison.OrdinalIgnoreCase))
            parts[0] = "SevenfVault";
        // Directory-only path ("SevenfVault/" or bare "SevenfVault"):
        // RemotePath must name the vault FILE, because sync derives
        // the base directory by dropping the last segment. Without
        // a file name the base became empty and entries/backup/...
        // were created at the DAV root (.../files/admin/backup).
        // Append the default file name so every sub-directory stays
        // under SevenfVault/ (or the custom base directory).
        if (parts.Length == 1)
            return parts[0].EndsWith(".mvlt", StringComparison.OrdinalIgnoreCase)
                ? "SevenfVault/" + parts[0]   // bare file name -> default folder
                : parts[0] + "/vault.mvlt";   // bare folder name
        var joined = string.Join("/", parts);
        return directoryOnly ? joined + "/vault.mvlt" : joined;
    }

    public void Normalize()
    {
        ServerUrl ??= ""; Username ??= ""; AppPassword ??= "";
        RemotePath = NormalizeRemotePath(RemotePath);
    }
}

public sealed class VaultData
{
    public int Version { get; set; } = 1;
    public List<VaultEntry> Entries { get; set; } = new();
    /// Independent TOTP records (2.4.6). In a Kind="totp" sync file this
    /// holds exactly one record and Entries is empty. Absent in old
    /// data -> empty list.
    public List<TotpRecord> Totps { get; set; } = new();
    public NextcloudConfig Nextcloud { get; set; } = new();
    public DateTimeOffset UpdatedAt { get; set; } = DateTimeOffset.UtcNow;
    /// "" = whole vault (legacy/local), "entry" = single-entry sync file,
    /// "tombstone" = entry deletion marker, "totp" = single TOTP record
    /// sync file, "totp-tombstone" = TOTP deletion marker (DeletedId /
    /// DeletedAt / DeletedTitle carry the record id / time / name).
    /// Absent in old files -> "".
    public string Kind { get; set; } = "";
    public string DeletedId { get; set; } = "";
    public string DeletedAt { get; set; } = ""; // ISO 8601, tombstones only
    public string DeletedTitle { get; set; } = ""; // tombstones only, identifiable file name
    /// User-managed categories (folders), incl. empty ones; preserved
    /// across Android/Windows whole-vault saves.
    public List<string> Categories { get; set; } = new();
}

public sealed class VaultEnvelope
{
    public string Magic { get; set; } = "MALANVAULT1";
    public int Version { get; set; } = 1;
    public string Kdf { get; set; } = "PBKDF2-HMAC-SHA256";
    public int Iterations { get; set; } = VaultCrypto.Iterations;
    public string Salt { get; set; } = "";
    public string Nonce { get; set; } = "";
    public string Ciphertext { get; set; } = ""; // ciphertext || tag
    public DateTimeOffset UpdatedAt { get; set; }
}

public sealed class WrongPasswordException : Exception
{
    public WrongPasswordException() : base("主密码不正确") { }
    public WrongPasswordException(string message) : base(message) { }
}

public static class VaultCrypto
{
    public const int Iterations = 600_000;
    private static readonly JsonSerializerOptions Json = new() { WriteIndented = false };

    public static byte[] DeriveKey(string password, byte[] salt, int iterations)
        => Rfc2898DeriveBytes.Pbkdf2(Encoding.UTF8.GetBytes(password), salt, iterations, HashAlgorithmName.SHA256, 32);

    public static byte[] EncryptVault(VaultData data, string password)
    {
        foreach (var e in data.Entries ?? new List<VaultEntry>()) e.NormalizeAccounts();
        data.Totps ??= new List<TotpRecord>();
        foreach (var r in data.Totps) r.Normalize();
        var salt = RandomNumberGenerator.GetBytes(16);
        var nonce = RandomNumberGenerator.GetBytes(12);
        var key = DeriveKey(password, salt, Iterations);
        try
        {
            var plain = JsonSerializer.SerializeToUtf8Bytes(data, Json);
            var cipher = new byte[plain.Length];
            var tag = new byte[16];
            using var aes = new AesGcm(key, 16);
            aes.Encrypt(nonce, plain, cipher, tag);
            var combined = cipher.Concat(tag).ToArray();
            var env = new VaultEnvelope
            {
                Salt = Convert.ToBase64String(salt),
                Nonce = Convert.ToBase64String(nonce),
                Ciphertext = Convert.ToBase64String(combined),
                UpdatedAt = data.UpdatedAt
            };
            return JsonSerializer.SerializeToUtf8Bytes(env, new JsonSerializerOptions { WriteIndented = true });
        }
        finally { CryptographicOperations.ZeroMemory(key); }
    }

    public static VaultData DecryptVault(byte[] bytes, string password)
    {
        VaultEnvelope env;
        try { env = JsonSerializer.Deserialize<VaultEnvelope>(bytes) ?? throw new InvalidDataException("保险库文件损坏"); }
        catch (JsonException) { throw new InvalidDataException("保险库文件损坏或格式不对"); }
        if (env.Magic != "MALANVAULT1") throw new InvalidDataException("不是 SevenfVault 保险库文件");
        var salt = Convert.FromBase64String(env.Salt);
        var nonce = Convert.FromBase64String(env.Nonce);
        var combined = Convert.FromBase64String(env.Ciphertext);
        if (combined.Length < 16) throw new InvalidDataException("保险库文件损坏");
        var cipher = combined[..^16];
        var tag = combined[^16..];
        var key = DeriveKey(password, salt, env.Iterations);
        try
        {
            var plain = new byte[cipher.Length];
            using var aes = new AesGcm(key, 16);
            try { aes.Decrypt(nonce, cipher, tag, plain); }
            catch (CryptographicException) { throw new WrongPasswordException(); }
            var data = JsonSerializer.Deserialize<VaultData>(plain)
                ?? throw new InvalidDataException("保险库内容损坏");
            data.Entries ??= new List<VaultEntry>();
            foreach (var e in data.Entries) e.NormalizeAccounts(); // old data -> group 1
            data.Totps ??= new List<TotpRecord>(); // absent in pre-2.4.6 data
            data.Totps.RemoveAll(r => r == null);
            foreach (var r in data.Totps) r.Normalize();
            data.Categories ??= new List<string>();
            data.Nextcloud ??= new NextcloudConfig();
            data.Nextcloud.Normalize(); // legacy MalanVault/ path -> SevenfVault/
            return data;
        }
        finally { CryptographicOperations.ZeroMemory(key); }
    }

    public static string Sha256Hex(byte[] bytes) => Convert.ToHexString(SHA256.HashData(bytes)).ToLowerInvariant();

    /// Re-confirmation check for destructive actions (e.g. deleting a
    /// TOTP record): the typed password must equal the current master
    /// password exactly. Constant-time for equal-length inputs.
    public static bool VerifyMasterPassword(string? input, string? current)
    {
        if (string.IsNullOrEmpty(current) || input == null) return false;
        var a = Encoding.UTF8.GetBytes(input);
        var b = Encoding.UTF8.GetBytes(current);
        return a.Length == b.Length && CryptographicOperations.FixedTimeEquals(a, b);
    }
}

/// Search (Android parity, Malan's rule): entry title only, never
/// username/password/url/tags. NFKC fullwidth->halfwidth, zero-width
/// stripped, whitespace collapsed, case-insensitive partial match.
public static class VaultSearch
{
    public static string Normalize(string? s)
    {
        if (string.IsNullOrEmpty(s)) return "";
        var n = s.Normalize(NormalizationForm.FormKC);
        n = new string(n.Where(c => c is not ('\u200B' or '\u200C' or '\u200D' or '\uFEFF' or '\u00AD')).ToArray());
        return string.Join(" ", n.Split((char[]?)null,
            StringSplitOptions.RemoveEmptyEntries)).ToLowerInvariant();
    }
    public static bool MatchesTitle(VaultEntry e, string? query)
    {
        var q = Normalize(query);
        return q.Length == 0 || Normalize(e.Title).Contains(q);
    }
    /// Vault entries whose title matches a TOTP record name under the
    /// same normalization as search (NFKC, zero-width stripped,
    /// whitespace collapsed, case-insensitive), exact after
    /// normalization — never partial, so different names never
    /// mis-match. Android parity: Core.matchingVaultEntries.
    public static List<VaultEntry> MatchingEntries(VaultData? data, string? totpName)
    {
        var name = Normalize(totpName);
        if (data == null || name.Length == 0) return new();
        return data.Entries.Where(e => Normalize(e.Title) == name).ToList();
    }
    /// "" means uncategorized; legacy 默认 folder migrates to "".
    public static string NormalizeCategory(string? name)
    {
        var c = (name ?? "").Trim();
        return c == "默认" ? "" : c;
    }
    public static List<string> AllCategories(VaultData data)
    {
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var outList = new List<string>();
        foreach (var c in (data.Categories ?? new())
                     .Concat(data.Entries.Select(e => e.Category)))
        {
            var n = NormalizeCategory(c);
            if (n.Length > 0 && seen.Add(n)) outList.Add(n);
        }
        return outList;
    }
}

public static class QuickAddEntry
{
    /// Build an entry from floating-window quick-add fields. Null if title empty.
    public static VaultEntry? CreateEntry(string title, string username, string password, string url)
    {
        if (string.IsNullOrWhiteSpace(title)) return null;
        var entry = new VaultEntry
        {
            Title = title.Trim(),
            Username = username.Trim(),
            Password = password,
            Url = url.Trim(),
            Category = "", // uncategorized; no default folder (Android parity)
            UpdatedAt = DateTimeOffset.UtcNow
        };
        entry.Accounts.Add(new VaultAccount(entry.Username, entry.Password));
        return entry;
    }
}

/// Create-entry upsert (2.4.7, same semantics as Android): a "new"
/// entry whose title already exists is not a duplicate entry.
/// Same title + same username overwrites that account's password in
    /// the original entry (equivalent to modifying the password);
/// same title + a different username is kept as another account
/// group of the original entry (multi-account). Pre-existing
/// same-title duplicates are consolidated into the target (their
/// account groups merged, newest password per username wins) and
/// returned in Removed so the caller can queue their cloud
/// deletions. Merged=true means this was a modification of an
/// existing entry: it must NOT auto-upload, it waits for manual
/// sync. Only a genuinely new title is a new entry (auto-upload).
public static class EntryUpsert
{
    public sealed record Result(VaultEntry Entry, bool Merged, List<VaultEntry> Removed);

    private static bool SameText(string? a, string? b)
        => string.Equals((a ?? "").Trim(), (b ?? "").Trim(),
            StringComparison.OrdinalIgnoreCase);

    public static Result AddOrMerge(VaultData data, VaultEntry incoming)
    {
        data.Entries ??= new();
        incoming.NormalizeAccounts();
        if (incoming.Accounts.Count == 0)
            incoming.Accounts.Add(new VaultAccount(incoming.Username, incoming.Password));
        var sameTitle = data.Entries
            .Where(e => SameText(e.Title, incoming.Title)).ToList();
        if (sameTitle.Count == 0)
        {
            incoming.UpdatedAt = DateTimeOffset.UtcNow;
            data.Entries.Add(incoming);
            data.UpdatedAt = DateTimeOffset.UtcNow;
            return new Result(incoming, false, new List<VaultEntry>());
        }
        foreach (var e in sameTitle) e.NormalizeAccounts();
        // Target: newest entry already holding one of the incoming
        // usernames, else the newest same-title entry.
        var target = sameTitle
            .Where(e => e.Accounts.Any(a => incoming.Accounts.Any(
                ia => ia.Username.Trim().Length > 0 && SameText(a.Username, ia.Username))))
            .OrderByDescending(e => e.UpdatedAt).FirstOrDefault()
            ?? sameTitle.OrderByDescending(e => e.UpdatedAt).First();
        var removed = sameTitle.Where(e => e.Id != target.Id).ToList();
        // Consolidate duplicates first (oldest to newest so the newest
        // password per username wins), then apply the incoming entry.
        foreach (var dup in removed.OrderBy(e => e.UpdatedAt))
            MergeAccountsInto(target, dup.Accounts, overwriteEmptyPassword: false);
        MergeAccountsInto(target, incoming.Accounts, overwriteEmptyPassword: false);
        // Non-empty incoming fields update; empty/default ones never
        // wipe what the original entry already has.
        if (!string.IsNullOrWhiteSpace(incoming.Url)) target.Url = incoming.Url.Trim();
        if (!string.IsNullOrWhiteSpace(incoming.Notes)) target.Notes = incoming.Notes;
        if (!string.IsNullOrWhiteSpace(incoming.Category)
            && incoming.Category.Trim() != "默认")
            target.Category = incoming.Category.Trim();
        if (incoming.Tags is { Count: > 0 }) target.Tags = new List<string>(incoming.Tags);
        if (incoming.Favorite) target.Favorite = true;
        target.Title = incoming.Title.Trim();
        target.UpdatedAt = DateTimeOffset.UtcNow;
        target.NormalizeAccounts();
        foreach (var dup in removed) data.Entries.Remove(dup);
        data.UpdatedAt = DateTimeOffset.UtcNow;
        return new Result(target, true, removed);
    }

    private static void MergeAccountsInto(VaultEntry target,
        IEnumerable<VaultAccount> accounts, bool overwriteEmptyPassword)
    {
        foreach (var acc in accounts)
        {
            var username = (acc.Username ?? "").Trim();
            VaultAccount? existing;
            if (username.Length == 0)
            {
                // No account name given: update the first group's
                // password instead of adding an unnamed group, unless
                // the entry has no groups yet.
                existing = target.Accounts.FirstOrDefault(
                    a => a.Username.Trim().Length == 0)
                    ?? target.Accounts.FirstOrDefault();
                if (existing != null && existing.Username.Trim().Length > 0
                    && target.Accounts.Count > 1
                    && accounts.Count() > 1)
                    existing = null; // multi-group incoming: keep unnamed separate
            }
            else
                existing = target.Accounts.FirstOrDefault(
                    a => SameText(a.Username, username));
            if (existing == null)
            {
                target.Accounts.Add(new VaultAccount(username, acc.Password ?? ""));
            }
            else if ((acc.Password ?? "").Length > 0 || overwriteEmptyPassword)
            {
                existing.Password = acc.Password ?? "";
            }
            // Empty incoming password never wipes the stored one.
        }
        target.NormalizeAccounts();
    }
}

public static class PasswordGenerator
{
    public static string Generate(int length, bool upper, bool lower, bool digits, bool symbols)
    {
        length = Math.Clamp(length, 4, 128);
        var sets = new List<string>();
        if (upper) sets.Add("ABCDEFGHJKLMNPQRSTUVWXYZ");
        if (lower) sets.Add("abcdefghijkmnpqrstuvwxyz");
        if (digits) sets.Add("23456789");
        if (symbols) sets.Add("!@#$%^&*()-_=+[]{};:,.<>?");
        if (sets.Count == 0) sets.Add("abcdefghijkmnpqrstuvwxyz23456789");
        var all = string.Concat(sets);
        var chars = new char[length];
        // guarantee one from each selected set
        for (int i = 0; i < sets.Count && i < length; i++)
            chars[i] = sets[i][RandomNumberGenerator.GetInt32(sets[i].Length)];
        for (int i = sets.Count; i < length; i++)
            chars[i] = all[RandomNumberGenerator.GetInt32(all.Length)];
        // Fisher-Yates with crypto RNG
        for (int i = length - 1; i > 0; i--)
        {
            int j = RandomNumberGenerator.GetInt32(i + 1);
            (chars[i], chars[j]) = (chars[j], chars[i]);
        }
        return new string(chars);
    }

    public static (string Label, double Score) Strength(string pw)
    {
        if (string.IsNullOrEmpty(pw)) return ("空", 0);
        int pool = 0;
        if (pw.Any(char.IsLower)) pool += 26;
        if (pw.Any(char.IsUpper)) pool += 26;
        if (pw.Any(char.IsDigit)) pool += 10;
        if (pw.Any(c => !char.IsLetterOrDigit(c))) pool += 32;
        double bits = pw.Length * Math.Log2(Math.Max(pool, 2));
        return bits switch
        {
            < 40 => ("弱", bits),
            < 65 => ("一般", bits),
            < 90 => ("强", bits),
            _ => ("很强", bits)
        };
    }
}

/// TOTP two-factor codes (RFC 6238), zero dependencies: Base32 is
/// decoded here. Stored form is the canonical otpauth URI shared with
/// Android, held by independent TotpRecords since 2.4.6 (VaultEntry.Totp
/// is the legacy pre-2.4.6 location, migrated on load/sync/import).
public static class Totp
{
    public sealed record Info(string Secret, string Issuer, string Label,
        string Algorithm, int Digits, int Period);

    /// Accept an otpauth://totp link or a bare Base32 secret (spaces,
    /// hyphens and lower case tolerated) and return the canonical URI,
    /// or null when the input is empty/invalid. For a bare secret the
    /// label/issuer default to the supplied values (entry title).
    public static string? ParseTotpInput(string? input, string? label = null, string? issuer = null)
    {
        var info = TryParse(input, label, issuer);
        return info == null ? null : Canonical(info);
    }

    public static Info? TryParse(string? input, string? label = null, string? issuer = null)
    {
        var s = (input ?? "").Trim();
        if (s.Length == 0) return null;
        if (s.StartsWith("otpauth://", StringComparison.OrdinalIgnoreCase))
            return ParseUri(s);
        // Bare Base32 secret.
        var secret = NormalizeSecret(s);
        if (secret == null) return null;
        var lbl = (label ?? "").Trim();
        var iss = (issuer ?? "").Trim();
        if (iss.Length == 0) iss = lbl;
        return new Info(secret, iss, lbl, "SHA1", 6, 30);
    }

    private static Info? ParseUri(string s)
    {
        var rest = s["otpauth://".Length..];
        var slash = rest.IndexOf('/');
        if (slash < 0) return null;
        var type = rest[..slash];
        if (!type.Equals("totp", StringComparison.OrdinalIgnoreCase)) return null; // hotp etc.
        rest = rest[(slash + 1)..];
        var q = rest.IndexOf('?');
        var rawLabel = q >= 0 ? rest[..q] : rest;
        var query = q >= 0 ? rest[(q + 1)..] : "";
        var label = Uri.UnescapeDataString(rawLabel).Trim();
        string? secret = null, issuer = null, algorithm = null;
        int digits = 6, period = 30;
        foreach (var pair in query.Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            var eq = pair.IndexOf('=');
            if (eq < 0) continue;
            var key = Uri.UnescapeDataString(pair[..eq]).Trim().ToLowerInvariant();
            var val = Uri.UnescapeDataString(pair[(eq + 1)..]).Trim();
            switch (key)
            {
                case "secret": secret = val; break;
                case "issuer": issuer = val; break;
                case "algorithm": algorithm = val; break;
                case "digits":
                    if (!int.TryParse(val, out digits) || digits is not (6 or 8)) return null;
                    break;
                case "period":
                    if (!int.TryParse(val, out period) || period < 10 || period > 300) return null;
                    break;
            }
        }
        var normSecret = secret == null ? null : NormalizeSecret(secret);
        if (normSecret == null) return null;
        var algo = (algorithm ?? "SHA1").Replace("-", "").ToUpperInvariant();
        if (algo is not ("SHA1" or "SHA256" or "SHA512")) return null;
        // Label is often "Issuer:account"; the prefix is the issuer when
        // no issuer parameter is present.
        var iss = (issuer ?? "").Trim();
        var colon = label.IndexOf(':');
        if (colon > 0)
        {
            if (iss.Length == 0) iss = label[..colon].Trim();
            label = label[(colon + 1)..].Trim();
        }
        if (label.Length == 0) label = iss;
        return new Info(normSecret, iss, label, algo, digits, period);
    }

    public static string Canonical(Info i)
        => $"otpauth://totp/{Uri.EscapeDataString(i.Label)}?secret={i.Secret}" +
           $"&issuer={Uri.EscapeDataString(i.Issuer)}&algorithm={i.Algorithm}" +
           $"&digits={i.Digits}&period={i.Period}";

    /// Uppercase, no spaces/hyphens/padding; null when not valid Base32
    /// or too short to be a real secret (< 10 decoded bytes).
    public static string? NormalizeSecret(string? secret)
    {
        if (secret == null) return null;
        var sb = new StringBuilder();
        foreach (var c in secret.Trim())
        {
            if (c is ' ' or '-' or '\t') continue;
            if (c == '=') break; // padding: the rest must be padding only
            sb.Append(char.ToUpperInvariant(c));
        }
        var s = sb.ToString();
        // Trailing padding after the break is not checked char by char,
        // but anything non-'=' after it makes the decode below fail via
        // length/character rules only if it was included; verify here:
        var tail = secret.Trim();
        var padAt = tail.IndexOf('=');
        if (padAt >= 0 && tail[padAt..].Any(c => c != '=' && c != ' ')) return null;
        if (s.Length == 0 || s.Any(c => !(c is >= 'A' and <= 'Z' or >= '2' and <= '7'))) return null;
        // Valid unpadded Base32 lengths mod 8: 0,2,4,5,7.
        if (s.Length % 8 is 1 or 3 or 6) return null;
        var bytes = DecodeBase32(s);
        return bytes is { Length: >= 10 } ? s : null;
    }

    /// RFC 4648 Base32 decode (no padding required). Null on bad input.
    public static byte[]? DecodeBase32(string s)
    {
        var bytes = new List<byte>(s.Length * 5 / 8);
        int buffer = 0, bits = 0;
        foreach (var c in s)
        {
            int v = c switch
            {
                >= 'A' and <= 'Z' => c - 'A',
                >= '2' and <= '7' => c - '2' + 26,
                _ => -1
            };
            if (v < 0) return null;
            buffer = (buffer << 5) | v;
            bits += 5;
            if (bits >= 8)
            {
                bits -= 8;
                bytes.Add((byte)(buffer >> bits));
            }
        }
        return bytes.ToArray();
    }

    /// Current code for a stored otpauth URI (a bare secret also works)
    /// at the given Unix time; null when the URI is invalid.
    public static string? TotpCode(string? uri, long epochSeconds)
    {
        var info = TryParse(uri);
        if (info == null) return null;
        var key = DecodeBase32(info.Secret);
        if (key == null) return null;
        long counter = epochSeconds / info.Period;
        var msg = new byte[8];
        for (int i = 7; i >= 0; i--) { msg[i] = (byte)(counter & 0xFF); counter >>= 8; }
        using HMAC hmac = info.Algorithm switch
        {
            "SHA256" => new HMACSHA256(key),
            "SHA512" => new HMACSHA512(key),
            _ => new HMACSHA1(key)
        };
        var hash = hmac.ComputeHash(msg);
        int offset = hash[^1] & 0x0F;
        int binary = ((hash[offset] & 0x7F) << 24) | (hash[offset + 1] << 16)
                   | (hash[offset + 2] << 8) | hash[offset + 3];
        int mod = info.Digits == 8 ? 100_000_000 : 1_000_000;
        return (binary % mod).ToString("D" + info.Digits, CultureInfo.InvariantCulture);
    }

    /// Seconds until the current code rolls over (period at a boundary).
    public static int RemainingSeconds(string? uri, long epochSeconds)
    {
        var info = TryParse(uri);
        int period = info?.Period ?? 30;
        long rem = epochSeconds % period;
        if (rem < 0) rem += period;
        return (int)(period - rem);
    }

    /// "123456" -> "123 456", "12345678" -> "1234 5678" for display.
    public static string FormatCode(string code)
        => code.Length == 6 ? code[..3] + " " + code[3..]
         : code.Length == 8 ? code[..4] + " " + code[4..] : code;

    /// Records in name order (TOTP page list).
    public static List<TotpRecord> SortedRecords(IEnumerable<TotpRecord> records)
        => records.OrderBy(r => r.Name, StringComparer.OrdinalIgnoreCase).ToList();

    /// New independent TOTP record from the TOTP page (name + secret/link,
    /// optional account). Account defaults to the otpauth label's account
    /// part when it differs from the name. Null when the name is empty or
    /// the secret/link is invalid.
    public static TotpRecord? CreateTotpRecord(string? name, string? input, string? account = null)
    {
        var title = (name ?? "").Trim();
        if (title.Length == 0) return null;
        var uri = ParseTotpInput(input, title, title);
        if (uri == null) return null;
        var acc = (account ?? "").Trim();
        if (acc.Length == 0)
        {
            var label = TryParse(uri)?.Label ?? "";
            if (label.Length > 0 && label != title) acc = label;
        }
        var now = DateTimeOffset.UtcNow;
        return new TotpRecord
        {
            Name = title,
            Account = acc,
            Totp = uri,
            CreatedAt = now,
            UpdatedAt = now
        };
    }

    /// Deterministic record id for a TOTP extracted from an entry that
    /// stays in the vault: first 32 hex chars of sha256("totp:"+entryId).
    /// Same on Android, so both ends migrating the same entry converge
    /// on one record instead of duplicating it.
    public static string MigratedRecordId(string entryId)
        => VaultCrypto.Sha256Hex(Encoding.UTF8.GetBytes("totp:" + entryId))[..32];

    public sealed record MigrationResult(
        bool Changed,
        IReadOnlyList<VaultEntry> RemovedEntries,
        IReadOnlyList<string> ModifiedEntryIds,
        IReadOnlyList<string> CreatedRecordIds);

    /// Extract every entry's legacy Totp into an independent TotpRecord
    /// (2.4.6). Idempotent and lossless:
    /// - TOTP-only entries (every account password empty, Url/Notes/Tags
    ///   empty, not favorite; Category ignored) leave the vault whole;
    ///   the record keeps the entry's Id.
    /// - Entries with real content stay, Totp is cleared and UpdatedAt
    ///   bumped so the cleared version wins sync; the record id is
    ///   MigratedRecordId(entryId).
    /// - Name = entry title, Account = first account username, else the
    ///   otpauth label's account part; Totp = the original URI verbatim
    ///   (even if unparseable); Created/Updated = the entry's times.
    /// - An existing record with the same Id, or same Name+Totp, is not
    ///   duplicated. After migration every entry's Totp is "".
    /// Callers persist the data and route RemovedEntries that were
    /// already synced through PendingDeletions (cloud entry file moves
    /// to trash + tombstone), exactly like a manual deletion.
    public static MigrationResult MigrateTotpRecords(VaultData data)
    {
        data.Entries ??= new List<VaultEntry>();
        data.Totps ??= new List<TotpRecord>();
        foreach (var r in data.Totps) r.Normalize();
        var removed = new List<VaultEntry>();
        var modified = new List<string>();
        var created = new List<string>();
        foreach (var entry in data.Entries.ToList())
        {
            entry.NormalizeAccounts();
            if (string.IsNullOrWhiteSpace(entry.Totp)) { entry.Totp = ""; continue; }
            bool totpOnly = entry.Accounts.All(a => a.Password.Length == 0)
                && entry.Password.Length == 0
                && string.IsNullOrWhiteSpace(entry.Url)
                && string.IsNullOrWhiteSpace(entry.Notes)
                && (entry.Tags == null || entry.Tags.All(t => string.IsNullOrWhiteSpace(t)))
                && !entry.Favorite;
            var recordId = totpOnly ? entry.Id : MigratedRecordId(entry.Id);
            bool exists = data.Totps.Any(r => r.Id == recordId
                || (r.Name == entry.Title && r.Totp == entry.Totp));
            if (!exists)
            {
                var account = entry.Accounts.FirstOrDefault()?.Username ?? "";
                if (account.Length == 0) account = TryParse(entry.Totp)?.Label ?? "";
                data.Totps.Add(new TotpRecord
                {
                    Id = recordId,
                    Name = entry.Title,
                    Account = account,
                    Totp = entry.Totp,
                    CreatedAt = entry.CreatedAt,
                    UpdatedAt = entry.UpdatedAt
                });
                created.Add(recordId);
            }
            if (totpOnly)
            {
                data.Entries.Remove(entry);
                removed.Add(entry);
            }
            else
            {
                entry.Totp = "";
                var now = DateTimeOffset.UtcNow;
                entry.UpdatedAt = now > entry.UpdatedAt ? now : entry.UpdatedAt.AddSeconds(1);
                modified.Add(entry.Id);
            }
        }
        bool changed = removed.Count > 0 || modified.Count > 0 || created.Count > 0;
        if (changed) data.UpdatedAt = DateTimeOffset.UtcNow;
        return new MigrationResult(changed, removed, modified, created);
    }
}

/// Where generated export files land (2.4.17): the user picks a
/// folder in 应用设置; empty setting = Desktop (old behavior).
/// A configured folder that vanished or is not writable is an
/// error the caller surfaces — never a silent fallback to Desktop.
public static class ExportFiles
{
    public static string ResolveDirectory(string? configured, string desktop) =>
        string.IsNullOrWhiteSpace(configured) ? desktop : configured.Trim();

    /// Null when the folder exists and is writable, else a
    /// user-facing reason.
    public static string? ValidateDirectory(string dir)
    {
        if (string.IsNullOrWhiteSpace(dir)) return "生成位置为空。";
        if (!Directory.Exists(dir)) return $"生成位置不存在：{dir}";
        try
        {
            var probe = Path.Combine(dir, ".sevenfvault-write-test");
            File.WriteAllText(probe, "1");
            File.Delete(probe);
            return null;
        }
        catch (Exception ex)
        {
            return $"生成位置不可写：{dir}（{ex.Message}）";
        }
    }

    /// Full path for a generated file; same-name files get a
    /// " (2)", " (3)" suffix instead of being overwritten.
    public static string UniquePath(string dir, string fileName)
    {
        var path = Path.Combine(dir, fileName);
        if (!File.Exists(path)) return path;
        var stem = Path.GetFileNameWithoutExtension(fileName);
        var ext = Path.GetExtension(fileName);
        for (int i = 2; ; i++)
        {
            path = Path.Combine(dir, $"{stem} ({i}){ext}");
            if (!File.Exists(path)) return path;
        }
    }
}

/// Local data folder (vault.mvlt / settings.json / syncstate.json).
/// 2.4.19 fix (Malan): sync saves those files before/after every
/// round, and the folder used to sit next to the exe — with the
/// exe on the Desktop, every sync (re)created SevenfVaultData on
/// the Desktop, ignoring the 文件生成位置 setting (that setting
/// only governs user-visible exports). Now: exe on the Desktop
/// (or in a folder under it) -> data lives in AppData\SevenfVault,
/// never on the Desktop; exe elsewhere keeps the portable
/// exe-adjacent SevenfVaultData. The export folder is NOT used
/// for data files, so exports stay clean.
public static class DataDirectory
{
    private static string Norm(string p) =>
        Path.GetFullPath(p).TrimEnd(Path.DirectorySeparatorChar,
            Path.AltDirectorySeparatorChar);

    /// True when dir is the Desktop itself or a folder under it.
    public static bool IsOnDesktop(string dir, string desktop)
    {
        if (string.IsNullOrWhiteSpace(dir)
            || string.IsNullOrWhiteSpace(desktop)) return false;
        var d = Norm(dir);
        var desk = Norm(desktop);
        return d.Equals(desk, StringComparison.OrdinalIgnoreCase)
            || d.StartsWith(desk + Path.DirectorySeparatorChar,
                StringComparison.OrdinalIgnoreCase)
            || d.StartsWith(desk + Path.AltDirectorySeparatorChar,
                StringComparison.OrdinalIgnoreCase);
    }

    public static string Resolve(string exeDir, string desktop,
        string appData, bool exeDirWritable)
    {
        if (!exeDirWritable || IsOnDesktop(exeDir, desktop))
            return Path.Combine(appData, "SevenfVault");
        return Path.Combine(exeDir, "SevenfVaultData");
    }

    /// Copy a legacy data folder into the new location when the
    /// new one has no vault yet. Returns true when a migration
    /// happened and every copied file verified (same length);
    /// only then may the caller remove the old folder.
    public static bool MigrateIfNeeded(string oldDir, string newDir)
    {
        try
        {
            if (Norm(oldDir).Equals(Norm(newDir),
                    StringComparison.OrdinalIgnoreCase)) return false;
            if (!File.Exists(Path.Combine(oldDir, "vault.mvlt")))
                return false;
            if (File.Exists(Path.Combine(newDir, "vault.mvlt")))
                return false;
            Directory.CreateDirectory(newDir);
            foreach (var f in Directory.GetFiles(oldDir))
            {
                var dest = Path.Combine(newDir, Path.GetFileName(f));
                if (!File.Exists(dest)) File.Copy(f, dest, false);
                if (new FileInfo(dest).Length != new FileInfo(f).Length)
                    return false;
            }
            return File.Exists(Path.Combine(newDir, "vault.mvlt"));
        }
        catch { return false; }
    }
}

/// Single instance (2.4.17): only one SevenfVault process per
/// user session. A second launch signals the running instance to
/// bring its window to the front and then exits without opening a
/// window of its own. Windows uses a named Mutex (Local\ = this
/// logon session only) plus a named auto-reset event as the
/// activation signal. Other platforms (tests/dev) fall back to an
/// in-process registry with the same semantics.
public sealed class SingleInstanceGuard : IDisposable
{
    public const string DefaultName = "SevenfVault.SingleInstance";

    private readonly string _name;
    private readonly Action _onActivate;
    private Mutex? _mutex;
    private EventWaitHandle? _activateEvent;
    private Thread? _listener;
    private volatile bool _disposed;

    private SingleInstanceGuard(string name, Action onActivate)
    {
        _name = name;
        _onActivate = onActivate;
    }

    /// True when this process is the first instance (guard must be
    /// kept alive for the process lifetime). False when another
    /// instance already runs: it has been signaled to activate and
    /// this process should exit immediately.
    public static bool TryAcquire(Action onActivate,
        out SingleInstanceGuard? guard, string name = DefaultName)
    {
        guard = null;
        if (OperatingSystem.IsWindows())
        {
            var mutex = new Mutex(true, @"Local\" + name, out bool createdNew);
            if (!createdNew)
            {
                mutex.Dispose();
                try
                {
                    using var signal = EventWaitHandle.OpenExisting(
                        @"Local\" + name + ".Activate");
                    signal.Set();
                }
                catch { /* first instance may still be starting */ }
                return false;
            }
            var g = new SingleInstanceGuard(name, onActivate) { _mutex = mutex };
            g._activateEvent = new EventWaitHandle(false,
                EventResetMode.AutoReset, @"Local\" + name + ".Activate");
            g._listener = new Thread(g.ListenLoop)
                { IsBackground = true, Name = "SevenfVault.ActivateListener" };
            g._listener.Start();
            guard = g;
            return true;
        }
        lock (RegistryLock)
        {
            if (Registry.TryGetValue(name, out var existing))
            {
                existing._onActivate();
                return false;
            }
            var g = new SingleInstanceGuard(name, onActivate);
            Registry[name] = g;
            guard = g;
            return true;
        }
    }

    private void ListenLoop()
    {
        while (!_disposed)
        {
            try { _activateEvent!.WaitOne(); }
            catch { return; }
            if (_disposed) return;
            try { _onActivate(); } catch { }
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        if (OperatingSystem.IsWindows())
        {
            try { _activateEvent?.Set(); } catch { }
            _activateEvent?.Dispose();
            try { _mutex?.ReleaseMutex(); } catch { }
            _mutex?.Dispose();
        }
        else
        {
            lock (RegistryLock)
            {
                if (Registry.TryGetValue(_name, out var g) && g == this)
                    Registry.Remove(_name);
            }
        }
    }

    private static readonly object RegistryLock = new();
    private static readonly Dictionary<string, SingleInstanceGuard> Registry = new();
}

/// Plaintext export (explicit user action only; the file is NOT
/// encrypted). Includes a TOTP section when records exist.
public static class PlaintextExport
{
    public static string Build(VaultData data)
    {
        var sb = new StringBuilder();
        sb.AppendLine("SevenfVault 明文导出（未加密，请妥善保管，用后删除）");
        sb.AppendLine($"导出时间：{DateTime.Now:yyyy-MM-dd HH:mm:ss}");
        sb.AppendLine();
        sb.AppendLine("== 保险库 ==");
        foreach (var e in (data.Entries ?? new()).OrderBy(e => e.Title, StringComparer.OrdinalIgnoreCase))
        {
            e.NormalizeAccounts();
            sb.AppendLine();
            sb.AppendLine($"[{e.Title}]");
            foreach (var a in e.Accounts)
            {
                sb.AppendLine($"账号：{a.Username}");
                sb.AppendLine($"密码：{a.Password}");
            }
            if (!string.IsNullOrWhiteSpace(e.Url)) sb.AppendLine($"网址：{e.Url}");
            if (!string.IsNullOrWhiteSpace(e.Category)) sb.AppendLine($"分类：{e.Category}");
            if (e.Tags is { Count: > 0 }) sb.AppendLine($"标签：{string.Join("、", e.Tags)}");
            if (!string.IsNullOrWhiteSpace(e.Notes)) sb.AppendLine($"备注：{e.Notes}");
        }
        var totps = Totp.SortedRecords(data.Totps ?? new());
        if (totps.Count > 0)
        {
            sb.AppendLine();
            sb.AppendLine("== TOTP 验证 ==");
            foreach (var r in totps)
            {
                sb.AppendLine();
                sb.AppendLine($"[{r.Name}]");
                if (r.Account.Length > 0) sb.AppendLine($"账号：{r.Account}");
                sb.AppendLine($"TOTP：{r.Totp}");
            }
        }
        return sb.ToString();
    }
}

/// QR code decoding for TOTP setup images (2.4.6). ZXing.Net is the
/// only added dependency: a single pure-managed package (no native
/// assets), fed with pixels the UI extracts from the chosen image, so
/// Core stays UI-free and the decoder is unit-testable on raw pixels.
/// Returns the decoded text (expected otpauth://...) or null.
public static class QrCode
{
    private sealed class GraySource : ZXing.LuminanceSource
    {
        private readonly byte[] _gray;
        public GraySource(byte[] gray, int width, int height) : base(width, height)
            => _gray = gray;
        public override byte[] Matrix => _gray;
        public override byte[] getRow(int y, byte[] row)
        {
            row ??= new byte[Width];
            Array.Copy(_gray, y * Width, row, 0, Width);
            return row;
        }
    }

    /// Decode from 8-bit grayscale pixels (row-major, no padding).
    public static string? DecodeGrayscale(byte[]? gray, int width, int height)
    {
        if (gray == null || width <= 0 || height <= 0 || gray.Length < width * height)
            return null;
        foreach (var invert in new[] { false, true })
        {
            var pixels = gray;
            if (invert)
            {
                pixels = new byte[width * height];
                for (int i = 0; i < pixels.Length; i++) pixels[i] = (byte)(255 - gray[i]);
            }
            var source = new GraySource(pixels, width, height);
            foreach (var binarizer in new ZXing.Binarizer[]
            {
                new ZXing.Common.HybridBinarizer(source),
                new ZXing.Common.GlobalHistogramBinarizer(source),
            })
            {
                try
                {
                    var result = new ZXing.QrCode.QRCodeReader()
                        .decode(new ZXing.BinaryBitmap(binarizer));
                    if (!string.IsNullOrWhiteSpace(result?.Text)) return result.Text.Trim();
                }
                catch { /* try next binarizer / inversion */ }
            }
        }
        return null;
    }

    /// Decode from BGRA8888 pixels (Avalonia WriteableBitmap layout).
    public static string? DecodeBgra(byte[]? bgra, int width, int height, int stride)
    {
        if (bgra == null || width <= 0 || height <= 0 || stride < width * 4
            || bgra.Length < stride * height)
            return null;
        var gray = new byte[width * height];
        for (int y = 0; y < height; y++)
        {
            int src = y * stride, dst = y * width;
            for (int x = 0; x < width; x++)
            {
                int i = src + x * 4;
                // ITU-R BT.601 luma; alpha ignored (QR images are opaque,
                // transparent pixels read as black like most decoders).
                gray[dst + x] = (byte)((bgra[i + 2] * 299 + bgra[i + 1] * 587
                    + bgra[i] * 114) / 1000);
            }
        }
        return DecodeGrayscale(gray, width, height);
    }
}

public sealed class SyncState
{
    public string LastSyncedHash { get; set; } = "";
    public string LastEtag { get; set; } = "";
    public DateTimeOffset? LastSyncAt { get; set; }
    public string LastStatus { get; set; } = "从未同步";
    // ---- entry-level sync (2.2.0); local only, never uploaded ----
    /// id -> plaintext hash of the entry as of last successful sync.
    public Dictionary<string, string> EntryHashes { get; set; } = new();
    /// id -> remote etag as of last successful sync (download skip).
    public Dictionary<string, string> EntryEtags { get; set; } = new();
    /// id -> deletedAt (ISO) of tombstones already known.
    public Dictionary<string, string> KnownTombstones { get; set; } = new();
    /// id -> deletedAt (ISO) of local deletions not yet propagated.
    /// Recorded as soon as a deletion is noticed and persisted even if the
    /// sync then fails, so offline deletions are retried, never lost.
    public Dictionary<string, string> PendingDeletions { get; set; } = new();
    /// id -> remote entry file name (title-based) at last successful sync.
    public Dictionary<string, string> EntryFiles { get; set; } = new();
    /// id -> remote tombstone file name at last successful sync.
    public Dictionary<string, string> TombstoneFiles { get; set; } = new();
    /// id -> queuedAt of new entries awaiting upload (offline queue).
    public Dictionary<string, string> PendingUploads { get; set; } = new();
    // ---- TOTP record sync (2.4.6); local only, never uploaded ----
    /// record id -> plaintext hash of the record as of last successful sync.
    public Dictionary<string, string> TotpHashes { get; set; } = new();
    /// record id -> remote totp file name (name-based) at last sync.
    public Dictionary<string, string> TotpFiles { get; set; } = new();
    /// record id -> remote totp-tombstone file name at last sync.
    public Dictionary<string, string> TotpTombstoneFiles { get; set; } = new();
    /// record id -> deletedAt (ISO) of TOTP tombstones already known.
    public Dictionary<string, string> KnownTotpTombstones { get; set; } = new();
    /// record id -> deletedAt (ISO) of local TOTP deletions not yet
    /// propagated; persisted even when sync fails (offline queue).
    public Dictionary<string, string> PendingTotpDeletions { get; set; } = new();
    /// record id -> queuedAt of new/imported records awaiting upload;
    /// an explicit queue entry resurrects over a tombstone.
    public Dictionary<string, string> PendingTotpUploads { get; set; } = new();
    // ---- etag skip caches (2.4.8); local only, never uploaded ----
    /// tombstone id -> remote etag at last sync. With KnownTombstones +
    /// TombstoneFiles this lets an unchanged tombstone skip the
    /// download + PBKDF2 decrypt every round (entries already did).
    public Dictionary<string, string> TombstoneEtags { get; set; } = new();
    /// tombstone id -> deleted entry title (rename pass without download).
    public Dictionary<string, string> TombstoneTitles { get; set; } = new();
    /// TOTP record id -> remote etag at last sync (download skip).
    public Dictionary<string, string> TotpEtags { get; set; } = new();
    /// TOTP tombstone id -> remote etag at last sync (download skip).
    public Dictionary<string, string> TotpTombstoneEtags { get; set; } = new();
    /// TOTP tombstone id -> deleted record name (rename pass).
    public Dictionary<string, string> TotpTombstoneTitles { get; set; } = new();
    /// A cloud backup was seen/created, so a round that does not owe
    /// a daily backup can skip listing backup/ entirely.
    public bool CloudBackupKnown { get; set; }
    /// When the last whole-vault cloud backup was made (2.4.8 policy:
    /// at most once a day; per-entry files still update every sync).
    /// Null on upgrade from older versions: inferred once from the
    /// newest vault-backup-{timestamp} file name.
    public DateTimeOffset? LastCloudBackupAt { get; set; }
    /// Legacy single-file vault has been split into per-entry files.
    public bool Migrated { get; set; }
    /// A migration was started but not finished (some entry files may
    /// already be uploaded); persisted before uploading so a retry still
    /// merges the legacy file instead of skipping it.
    public bool MigrationInProgress { get; set; }
}

/// Floating-window mode state machine (2.4.11, Malan): the floating
/// window is a switch, not a second resident window. On: floating
/// window shown, main window hidden and out of the taskbar, tray icon
/// stays as the way back. Off: floating closed, main window and its
/// taskbar button restored, tray stays. Pure logic so Tests can drive
/// every transition without a UI.
public sealed class FloatingModeState
{
    public bool FloatingOn { get; private set; }
    public bool MainVisible { get; private set; } = true;
    public bool MainInTaskbar { get; private set; } = true;
    public bool TrayVisible { get; private set; } = true;

    public void TurnOn()
    {
        FloatingOn = true;
        MainVisible = false;
        MainInTaskbar = false;
        TrayVisible = true;
    }
    public void TurnOff()
    {
        FloatingOn = false;
        MainVisible = true;
        MainInTaskbar = true;
        TrayVisible = true;
    }
    public void Toggle() { if (FloatingOn) TurnOff(); else TurnOn(); }
}

/// Floating-window search (2.4.14, Malan): an empty search box
/// shows NO entries at all (the list stays hidden and the window
/// shrinks to header + search row). With a query, matching is by
/// entry name only — same normalization as the main vault search
/// (case-insensitive, full-width folded, zero-width stripped) —
/// favorites first, capped for the small floating list.
public static class FloatingSearch
{
    public static List<VaultEntry> Search(
        IEnumerable<VaultEntry> entries, string? query, int take = 12)
    {
        if (VaultSearch.Normalize(query).Length == 0)
            return new List<VaultEntry>();
        return entries
            .Where(e => VaultSearch.MatchesTitle(e, query))
            .OrderByDescending(e => e.Favorite)
            .ThenBy(e => e.Title, StringComparer.OrdinalIgnoreCase)
            .Take(take)
            .ToList();
    }
}

/// Floating-window edge limit (2.4.14, Malan): dragging stops at
/// the monitor edge — the whole window stays inside the current
/// screen's working area on all four sides. Pure math in device
/// pixels so Tests can drive every edge without a UI. A window
/// larger than the working area pins to its top-left origin.
public static class FloatingBounds
{
    public static (int X, int Y) Clamp(
        int x, int y, int width, int height,
        int workX, int workY, int workWidth, int workHeight)
    {
        int maxX = workX + Math.Max(0, workWidth - width);
        int maxY = workY + Math.Max(0, workHeight - height);
        return (Math.Clamp(x, workX, maxX),
                Math.Clamp(y, workY, maxY));
    }

    /// Bottom-right resting place (2.4.18): opening the floating
    /// window docks it at the work area's bottom-right corner
    /// (above the taskbar) with a small margin.
    public static (int X, int Y) BottomRight(
        int width, int height,
        int workX, int workY, int workWidth, int workHeight,
        int margin = 12)
        => Clamp(workX + workWidth - width - margin,
                 workY + workHeight - height - margin,
                 width, height, workX, workY, workWidth, workHeight);

    /// Near the work-area bottom = bottom-anchored (2.4.18):
    /// expanding grows upward, the bottom edge stays put.
    /// Dragged away from the bottom it expands downward normally.
    public static bool IsBottomAnchored(
        int y, int height, int workY, int workHeight, int threshold = 64)
        => workY + workHeight - (y + height) <= threshold;

    /// Y after a height change: bottom-anchored keeps the
    /// bottom edge fixed (grows/shrinks upward); otherwise the
    /// top edge is fixed (grows/shrinks downward).
    public static int AnchoredY(int y, int oldHeight, int newHeight, bool bottomAnchored)
        => bottomAnchored ? y + oldHeight - newHeight : y;

    /// Stale-anchor guard (2.4.20): the anchored bottom edge is
    /// only valid while the window's current bottom still sits on
    /// it. A system move-drag (BeginMoveDrag) may never deliver
    /// PointerReleased on Windows, so a drag away from the bottom
    /// can leave a stale edge behind; expanding then yanked the
    /// window back to the old bottom instead of growing downward
    /// in place (Malan's screen recording). Mismatch = no anchor.
    public static int? ResolveAnchoredEdge(
        int y, int height, int? anchoredEdge, int tolerance = 64)
        => anchoredEdge is int edge
           && Math.Abs(y + height - edge) <= tolerance
            ? edge : null;
}

public enum SyncOutcome { Uploaded, Downloaded, UpToDate, Conflict, RemoteMissingUploaded }

public sealed record SyncResult(SyncOutcome Outcome, byte[]? RemoteBytes, string Message);

/// One remote file in a directory listing: bare file name + etag.
public sealed record RemoteFile(string Name, string Etag);

/// Transport for entry-level sync. All paths are relative to the remote
/// base directory (the parent directory of RemotePath, default
/// "SevenfVault"), e.g. "entries/{标题}.mvlt", "tombstones/{标题}.mvlt",
/// "trash/{标题}.mvlt" (deleted entries are moved there and kept,
/// never synced back),
/// or the legacy file name itself ("vault.mvlt").
public interface IEntryTransport
{
    Task<List<RemoteFile>> ListAsync(string dir, CancellationToken ct = default);
    /// Null when the file does not exist.
    Task<byte[]?> DownloadAsync(string relPath, CancellationToken ct = default);
    /// Returns the new etag ("" if the server did not send one).
    Task<string> UploadAsync(string relPath, byte[] bytes, CancellationToken ct = default);
    /// Deleting a missing file is not an error.
    Task DeleteAsync(string relPath, CancellationToken ct = default);
    Task MoveAsync(string fromRelPath, string toRelPath, CancellationToken ct = default);
    Task EnsureDirAsync(string dir, CancellationToken ct = default);
}

/// Result of one entry-level sync round (TOTP records sync in the same
/// round; their counts are separate).
public sealed record EntrySyncResult(
    VaultData Data, int Uploaded, int Downloaded, int Deleted, int Conflicts,
    bool Migrated, string Message,
    int TotpUploaded = 0, int TotpDownloaded = 0, int TotpDeleted = 0);

public sealed class WebDavSync
{
    /// One shared client: connections (TLS sessions) are reused across
    /// sync rounds and the parallel requests below instead of paying a
    /// fresh handshake per round. Capped at 8 connections per server.
    private static readonly HttpClient SharedHttp = new(new SocketsHttpHandler
    {
        MaxConnectionsPerServer = 8,
        PooledConnectionLifetime = TimeSpan.FromMinutes(5),
        EnableMultipleHttp2Connections = true,
    }) { Timeout = TimeSpan.FromSeconds(30) };

    /// Bounded parallelism for sync network + PBKDF2 work (2.4.8).
    /// Each file still derives its own key from its own random salt at
    /// the full 600k iterations; parallelism only overlaps the work.
    public const int MaxParallelRequests = 8;

    /// Run <paramref name="fn"/> over items with bounded parallelism,
    /// preserving input order in the results. First failure is thrown
    /// after in-flight items settle (callers that must not lose
    /// per-item errors capture them inside fn).
    internal static async Task<List<TOut>> MapParallel<TIn, TOut>(
        IReadOnlyList<TIn> items, Func<TIn, Task<TOut>> fn,
        CancellationToken ct = default)
    {
        var results = new TOut[items.Count];
        using var gate = new SemaphoreSlim(MaxParallelRequests);
        var tasks = items.Select(async (item, i) =>
        {
            await gate.WaitAsync(ct);
            try { results[i] = await fn(item); }
            finally { gate.Release(); }
        }).ToList();
        await Task.WhenAll(tasks);
        return results.ToList();
    }

    /// Sentinel Kind marking a downloaded-but-undecryptable file in
    /// prefetch results (null = etag-skip or vanished).
    internal const string UndecryptableKind = "\0undecryptable";

    /// Download + decrypt the listed files in parallel, skipping the
    /// ones <paramref name="skip"/> proves unchanged by etag. Each
    /// file is a full PBKDF2-600k derivation, so decryption runs on
    /// pool threads. Results align with <paramref name="files"/>;
    /// merging them stays serial in the caller.
    private static Task<List<VaultData?>> PrefetchDecryptAsync(
        IEntryTransport transport, string dir, IReadOnlyList<RemoteFile> files,
        Func<RemoteFile, bool> skip, string password,
        Func<VaultData, bool> valid, CancellationToken ct)
        => MapParallel(files, async f =>
        {
            if (skip(f)) return (VaultData?)null;
            var bytes = await transport.DownloadAsync($"{dir}/{f.Name}", ct);
            if (bytes == null) return (VaultData?)null;
            return await Task.Run(() =>
            {
                try
                {
                    var d = VaultCrypto.DecryptVault(bytes, password);
                    return (VaultData?)(valid(d)
                        ? d : new VaultData { Kind = UndecryptableKind });
                }
                catch (Exception)
                { return (VaultData?)new VaultData { Kind = UndecryptableKind }; }
            }, ct);
        }, ct);

    /// Collections already created/seen (2.4.8), keyed by full URL so
    /// a config change cannot reuse another server's entries. Lives on
    /// the sync object, not the per-round transport, so steady rounds
    /// pay zero MKCOL. Evicted when a PUT finds its parent gone.
    internal readonly System.Collections.Concurrent.ConcurrentDictionary<string, Lazy<Task>>
        EnsuredDirs = new();

    private readonly HttpClient _http;
    public WebDavSync(HttpClient? http = null)
        => _http = http ?? SharedHttp;

    /// Cloud backups kept in backup/ (newest first); older are pruned.
    public const int CloudBackupKeep = 10;

    /// Whole-vault backup interval (Malan's policy, 2.4.8): at most
    /// once a day. Per-entry sync files are unaffected and update on
    /// every sync; only the extra whole-vault snapshot is throttled.
    public static readonly TimeSpan CloudBackupInterval = TimeSpan.FromDays(1);

    /// Is a whole-vault backup due? Never backed up -> due. A last
    /// backup implausibly far in the future (clock moved) -> due, so
    /// a wrong clock cannot stall backups indefinitely.
    public static bool CloudBackupDue(DateTimeOffset? last, DateTimeOffset now)
        => last == null
           || now - last.Value >= CloudBackupInterval
           || last.Value - now > CloudBackupInterval;

    /// Parse vault-backup-yyyyMMdd-HHmmss.mvlt (local time as written).
    internal static DateTimeOffset? BackupTimeFromName(string name)
    {
        const string prefix = "vault-backup-";
        if (!name.StartsWith(prefix) || !name.EndsWith(".mvlt", StringComparison.OrdinalIgnoreCase))
            return null;
        var stamp = name[prefix.Length..^5];
        return DateTime.TryParseExact(stamp, "yyyyMMdd-HHmmss",
                CultureInfo.InvariantCulture, DateTimeStyles.AssumeLocal, out var t)
            ? new DateTimeOffset(t) : null;
    }

    /// Newest whole-vault backup in SevenfVault/backup/ (2.4.21,
    /// for the weekly email): list, pick latest by name timestamp,
    /// download its exact encrypted bytes. Null when none exists.
    public async Task<(string Name, byte[] Bytes)?> DownloadLatestBackupAsync(
        NextcloudConfig cfg, IEntryTransport? transport = null,
        CancellationToken ct = default)
    {
        transport ??= CreateTransport(cfg);
        var names = (await transport.ListAsync("backup", ct))
            .Select(f => f.Name).ToList();
        var latest = EmailBackup.SelectLatestBackupName(names);
        if (latest == null) return null;
        var bytes = await transport.DownloadAsync($"backup/{latest}", ct);
        return bytes == null ? null : (latest, bytes);
    }

    private static string CleanAppPassword(string pw)
        => new(pw.Where(c => !char.IsWhiteSpace(c)).ToArray());

    private static string[] RemoteParts(NextcloudConfig cfg)
    {
        cfg.Normalize(); // auto-correct legacy MalanVault/ -> SevenfVault/
        var parts = cfg.RemotePath.Split('/').Select(x => x.Trim())
            .Where(x => x.Length > 0 && x != ".").ToArray();
        return parts.Length == 0 ? new[] { "vault.mvlt" } : parts;
    }

    /// Normalize whatever the user pasted into the DAV root for their files:
    /// bare host, trailing slash, /index.php, .../remote.php/dav,
    /// .../remote.php/dav/files, .../remote.php/dav/files/{user}, .../remote.php/webdav.
    public static string BuildDavRoot(NextcloudConfig cfg)
    {
        var server = cfg.ServerUrl.Trim().TrimEnd('/');
        if (!server.StartsWith("http", StringComparison.OrdinalIgnoreCase)) server = "https://" + server;
        var q = server.IndexOfAny(new[] { '?', '#' });
        if (q >= 0) server = server[..q].TrimEnd('/');
        if (server.EndsWith("/index.php", StringComparison.OrdinalIgnoreCase))
            server = server[..^"/index.php".Length];
        var user = Uri.EscapeDataString(cfg.Username.Trim());
        if (server.EndsWith("/remote.php/webdav", StringComparison.OrdinalIgnoreCase)) return server;
        var dav = server.IndexOf("/remote.php/dav", StringComparison.OrdinalIgnoreCase);
        if (dav >= 0)
        {
            var tail = server[(dav + "/remote.php/dav".Length)..];
            if (tail.Length == 0) return server + "/files/" + user;
            if (tail.Equals("/files", StringComparison.OrdinalIgnoreCase)) return server + "/" + user;
            return server; // already .../dav/files/{user} (or deeper)
        }
        return $"{server}/remote.php/dav/files/{user}";
    }

    public static string BuildFileUrl(NextcloudConfig cfg)
        => BuildDavRoot(cfg) + "/" + string.Join("/", RemoteParts(cfg).Select(Uri.EscapeDataString));

    private static string DisplayPath(string url)
    {
        var u = new Uri(url);
        return $"{u.Scheme}://{u.Host}{(u.IsDefaultPort ? "" : ":" + u.Port)}{u.AbsolutePath}";
    }

    private HttpRequestMessage Req(NextcloudConfig cfg, HttpMethod method, string url)
    {
        var r = new HttpRequestMessage(method, url);
        var token = Convert.ToBase64String(Encoding.UTF8.GetBytes(
            $"{cfg.Username.Trim()}:{CleanAppPassword(cfg.AppPassword)}"));
        r.Headers.Authorization = new AuthenticationHeaderValue("Basic", token);
        r.Headers.UserAgent.ParseAdd("SevenfVault/2.4.11");
        return r;
    }

    internal static bool IsGatewayError(HttpStatusCode code)
        => (int)code is 502 or 503 or 504;

    private static InvalidOperationException HttpError(string what, HttpStatusCode code, string url)
        => code is HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden
            ? new InvalidOperationException(
                $"Nextcloud 认证失败（HTTP {(int)code}）：检查用户名和应用密码，路径 {DisplayPath(url)}")
            : IsGatewayError(code)
            ? new InvalidOperationException(
                $"Nextcloud {what}失败：服务器网关错误（HTTP {(int)code}），不是账号密码问题。" +
                $"已自动重试仍失败，请稍后重试，并检查 Nextcloud 服务/反向代理是否正常。路径 {DisplayPath(url)}")
            : new InvalidOperationException(
                $"Nextcloud {what}失败（HTTP {(int)code}），路径 {DisplayPath(url)}");

    /// Gateway retry (2.4.10): a 502/503/504 comes from the reverse
    /// proxy in front of Nextcloud (backend down/restarting), not
    /// from credentials. Retry the same request up to 3 attempts
    /// total with short backoff (honouring a capped Retry-After),
    /// then surface the last response so HttpError can explain it.
    /// The request is rebuilt per attempt (content cannot be resent).
    internal static Func<int, TimeSpan> GatewayRetryDelay =
        attempt => TimeSpan.FromMilliseconds(attempt == 0 ? 600 : 1500);

    private async Task<HttpResponseMessage> SendWithGatewayRetryAsync(
        Func<HttpRequestMessage> makeRequest, CancellationToken ct)
    {
        for (var attempt = 0; ; attempt++)
        {
            using var req = makeRequest();
            var resp = await _http.SendAsync(req, ct);
            if (!IsGatewayError(resp.StatusCode) || attempt >= 2)
                return resp;
            var delay = GatewayRetryDelay(attempt);
            var retryAfter = resp.Headers.RetryAfter;
            if (retryAfter?.Delta is { } delta && delta > delay)
                delay = delta > TimeSpan.FromSeconds(5) ? TimeSpan.FromSeconds(5) : delta;
            resp.Dispose();
            if (delay > TimeSpan.Zero) await Task.Delay(delay, ct);
        }
    }

    public async Task<(byte[]? Bytes, string Etag)> DownloadAsync(NextcloudConfig cfg, CancellationToken ct = default)
    {
        var url = BuildFileUrl(cfg);
        using var resp = await SendWithGatewayRetryAsync(
            () => Req(cfg, HttpMethod.Get, url), ct);
        if (resp.StatusCode == HttpStatusCode.NotFound) return (null, ""); // first sync: upload instead
        if (!resp.IsSuccessStatusCode) throw HttpError("下载", resp.StatusCode, url);
        var bytes = await resp.Content.ReadAsByteArrayAsync(ct);
        return (bytes, resp.Headers.ETag?.Tag ?? "");
    }

    /// Create parent collections; 201 created / 405 already exists are both fine.
    private async Task EnsureParentsAsync(NextcloudConfig cfg, CancellationToken ct)
    {
        var parts = RemoteParts(cfg);
        if (parts.Length <= 1) return;
        var acc = BuildDavRoot(cfg);
        foreach (var dir in parts[..^1])
        {
            acc += "/" + Uri.EscapeDataString(dir);
            var dirUrl = acc;
            using var mk = await SendWithGatewayRetryAsync(
                () => Req(cfg, new HttpMethod("MKCOL"), dirUrl), ct);
            if (mk.IsSuccessStatusCode || mk.StatusCode == HttpStatusCode.MethodNotAllowed) continue;
            if (mk.StatusCode == HttpStatusCode.NotFound)
                throw new InvalidOperationException(
                    $"Nextcloud 建目录失败（HTTP 404），路径 {DisplayPath(acc)}：" +
                    "用户名须填 Nextcloud 登录名/用户ID（不是邮箱或显示名），并确认服务器地址正确");
            throw HttpError("建目录", mk.StatusCode, acc);
        }
    }

    public async Task<string> UploadAsync(NextcloudConfig cfg, byte[] bytes, CancellationToken ct = default)
    {
        var url = BuildFileUrl(cfg);
        await EnsureParentsAsync(cfg, ct);
        for (var attempt = 0; ; attempt++)
        {
            using var resp = await SendWithGatewayRetryAsync(() =>
            {
                var req = Req(cfg, HttpMethod.Put, url);
                req.Content = new ByteArrayContent(bytes);
                req.Content.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
                return req;
            }, ct);
            if ((resp.StatusCode is HttpStatusCode.NotFound or HttpStatusCode.Conflict) && attempt == 0)
            {
                // Parent may have been removed between MKCOL and PUT: recreate once and retry.
                await EnsureParentsAsync(cfg, ct);
                continue;
            }
            if (!resp.IsSuccessStatusCode) throw HttpError("上传", resp.StatusCode, url);
            return resp.Headers.ETag?.Tag ?? "";
        }
    }

    /// Two-way sync decision. localBytes = current encrypted vault file bytes.
    public async Task<SyncResult> SyncAsync(NextcloudConfig cfg, byte[] localBytes, SyncState state, CancellationToken ct = default)
    {
        var localHash = VaultCrypto.Sha256Hex(localBytes);
        var (remote, etag) = await DownloadAsync(cfg, ct);
        if (remote == null)
        {
            var newEtag = await UploadAsync(cfg, localBytes, ct);
            state.LastSyncedHash = localHash; state.LastEtag = newEtag;
            state.LastSyncAt = DateTimeOffset.UtcNow; state.LastStatus = "已上传（远程新建）";
            return new SyncResult(SyncOutcome.RemoteMissingUploaded, null, state.LastStatus);
        }
        var remoteHash = VaultCrypto.Sha256Hex(remote);
        bool localChanged = state.LastSyncedHash != "" && localHash != state.LastSyncedHash;
        bool remoteChanged = state.LastSyncedHash != "" && remoteHash != state.LastSyncedHash;
        if (localHash == remoteHash)
        {
            state.LastSyncedHash = localHash; state.LastEtag = etag;
            state.LastSyncAt = DateTimeOffset.UtcNow; state.LastStatus = "已是最新";
            return new SyncResult(SyncOutcome.UpToDate, null, state.LastStatus);
        }
        if (state.LastSyncedHash == "")
        {
            // first sync with existing remote that differs -> conflict, let user decide/merge
            return new SyncResult(SyncOutcome.Conflict, remote, "首次同步发现远程已有不同保险库，需要合并");
        }
        if (localChanged && remoteChanged)
            return new SyncResult(SyncOutcome.Conflict, remote, "本地和远程都改过，需要合并");
        if (remoteChanged)
        {
            state.LastSyncedHash = remoteHash; state.LastEtag = etag;
            state.LastSyncAt = DateTimeOffset.UtcNow; state.LastStatus = "已下载远程更新";
            return new SyncResult(SyncOutcome.Downloaded, remote, state.LastStatus);
        }
        // local changed only (or neither tracked but differ -> upload local)
        var upEtag = await UploadAsync(cfg, localBytes, ct);
        state.LastSyncedHash = localHash; state.LastEtag = upEtag;
        state.LastSyncAt = DateTimeOffset.UtcNow; state.LastStatus = "已上传本地更新";
        return new SyncResult(SyncOutcome.Uploaded, null, state.LastStatus);
    }

    /// Deep copy of a whole vault via JSON round-trip.
    public static VaultData CloneVaultData(VaultData data)
    {
        var copy = JsonSerializer.Deserialize<VaultData>(
            JsonSerializer.SerializeToUtf8Bytes(data, EntryJson), EntryJson)!;
        copy.Entries ??= new();
        foreach (var e in copy.Entries) e.NormalizeAccounts();
        copy.Totps ??= new();
        foreach (var r in copy.Totps) r.Normalize();
        copy.Categories ??= new();
        return copy;
    }

    public sealed record PreserveResult(
        VaultData Data, List<string> DeletedEntryIds,
        List<string> DeletedTotpIds, bool HasPendingEdits);

    /// A sync round works on a snapshot; the user may edit while it
    /// runs (auto-sync timer, new-entry immediate upload). Replacing
    /// the live vault with the sync result would silently discard
    /// those edits — the saved vault and the next upload then still
    /// carry the OLD password. This reapplies every local change
    /// made after the snapshot on top of the sync result: entries /
    /// records added or edited during the round are kept (as
    /// 待同步, uploaded by the next manual sync), deletions during
    /// the round are removed again and reported so the caller can
    /// queue their cloud deletions.
    public static PreserveResult PreserveLocalChangesDuringSync(
        VaultData snapshot, VaultData current, VaultData result)
    {
        var data = CloneVaultData(result);
        var deletedEntries = new List<string>();
        var deletedTotps = new List<string>();
        bool pending = false;
        var snapEntries = (snapshot.Entries ?? new())
            .ToDictionary(e => e.Id, e => EntryHash(e));
        var curEntries = (current.Entries ?? new())
            .ToDictionary(e => e.Id, e => e);
        foreach (var (id, cur) in curEntries)
        {
            if (!snapEntries.TryGetValue(id, out var snapHash))
            {
                if (data.Entries.All(e => e.Id != id))
                { data.Entries.Add(CloneEntry(cur)); pending = true; }
            }
            else if (EntryHash(cur) != snapHash)
            {
                var idx = data.Entries.FindIndex(e => e.Id == id);
                if (idx >= 0) data.Entries[idx] = CloneEntry(cur);
                else data.Entries.Add(CloneEntry(cur));
                pending = true;
            }
        }
        foreach (var id in snapEntries.Keys)
            if (!curEntries.ContainsKey(id)
                && data.Entries.RemoveAll(e => e.Id == id) > 0)
                deletedEntries.Add(id);
        var snapTotps = (snapshot.Totps ?? new())
            .ToDictionary(r => r.Id, r => TotpHash(r));
        var curTotps = (current.Totps ?? new())
            .ToDictionary(r => r.Id, r => r);
        foreach (var (id, cur) in curTotps)
        {
            if (!snapTotps.TryGetValue(id, out var snapHash))
            {
                if (data.Totps.All(r => r.Id != id))
                { data.Totps.Add(CloneTotpRecord(cur)); pending = true; }
            }
            else if (TotpHash(cur) != snapHash)
            {
                var idx = data.Totps.FindIndex(r => r.Id == id);
                if (idx >= 0) data.Totps[idx] = CloneTotpRecord(cur);
                else data.Totps.Add(CloneTotpRecord(cur));
                pending = true;
            }
        }
        foreach (var id in snapTotps.Keys)
            if (!curTotps.ContainsKey(id)
                && data.Totps.RemoveAll(r => r.Id == id) > 0)
                deletedTotps.Add(id);
        // Config / categories changed during the round stay local.
        if (JsonSerializer.Serialize(current.Nextcloud, EntryJson)
            != JsonSerializer.Serialize(snapshot.Nextcloud, EntryJson))
            data.Nextcloud = CloneConfig(current.Nextcloud);
        if (!(current.Categories ?? new()).SequenceEqual(snapshot.Categories ?? new()))
            data.Categories = new List<string>(current.Categories ?? new());
        if (pending || deletedEntries.Count > 0 || deletedTotps.Count > 0)
            data.UpdatedAt = DateTimeOffset.UtcNow;
        return new PreserveResult(data, deletedEntries, deletedTotps, pending);
    }

    /// Merge two vaults by entry/record Id, newer UpdatedAt wins, then
    /// migrate any legacy entry TOTP into records. Returns merged data.
    public static VaultData Merge(VaultData local, VaultData remote)
    {
        var map = new Dictionary<string, VaultEntry>();
        foreach (var e in remote.Entries ?? new()) map[e.Id] = CloneEntry(e);
        foreach (var e in local.Entries ?? new())
        {
            if (!map.TryGetValue(e.Id, out var existing) || e.UpdatedAt >= existing.UpdatedAt)
                map[e.Id] = CloneEntry(e);
        }
        var totpMap = new Dictionary<string, TotpRecord>();
        foreach (var r in remote.Totps ?? new()) totpMap[r.Id] = CloneTotpRecord(r);
        foreach (var r in local.Totps ?? new())
        {
            if (!totpMap.TryGetValue(r.Id, out var existing) || r.UpdatedAt >= existing.UpdatedAt)
                totpMap[r.Id] = CloneTotpRecord(r);
        }
        var merged = new VaultData
        {
            Entries = map.Values.OrderBy(e => e.Title, StringComparer.OrdinalIgnoreCase).ToList(),
            Totps = totpMap.Values.OrderBy(r => r.Name, StringComparer.OrdinalIgnoreCase).ToList(),
            Categories = (local.Categories ?? new()).Union(remote.Categories ?? new()).ToList(),
            Nextcloud = local.Nextcloud.Enabled ? local.Nextcloud : remote.Nextcloud,
            UpdatedAt = DateTimeOffset.UtcNow
        };
        Totp.MigrateTotpRecords(merged);
        return merged;
    }

    /// Outcome: "added" / "updated" / "kept-local" / "rejected".
    /// Entry/Record: what was merged (either may be null, e.g. a
    /// TOTP-only old entry imports as a record only). TotpRecordIds:
    /// records created/updated by the import, for the caller to queue
    /// for upload (explicit import resurrects over a TOTP tombstone).
    public sealed record ImportEntryResult(
        string Outcome, VaultEntry? Entry, string Message,
        TotpRecord? Record = null, IReadOnlyList<string>? TotpRecordIds = null);

    /// Merge a decoded single file into the current vault (never
    /// replaces the whole vault): Kind="entry" merges the entry,
    /// Kind="totp" merges the TOTP record. Same Id: newer UpdatedAt
    /// wins; local newer/equal is kept and reported. An old entry file
    /// carrying a legacy Totp has it migrated out into a record (a
    /// TOTP-only entry imports as a record only, no vault entry).
    /// Tombstone / whole-vault / empty files are rejected with a
    /// reason. Caller persists + syncs.
    public static ImportEntryResult ImportDecodedEntry(VaultData data, VaultData decoded)
    {
        data.Entries ??= new();
        data.Totps ??= new();
        if (decoded.Kind == "totp")
        {
            if ((decoded.Totps?.Count ?? 0) == 0)
                return new("rejected", null, "TOTP 文件里没有记录，不能导入。");
            var rec = CloneTotpRecord(decoded.Totps![0]);
            var (outcome, merged) = MergeImportedRecord(data, rec);
            return outcome == "kept-local"
                ? new(outcome, null, $"本地 TOTP「{merged.Name}」版本较新或相同，未覆盖。", merged)
                : new(outcome, null,
                    outcome == "added" ? $"已导入 TOTP「{merged.Name}」。" : $"已更新 TOTP「{merged.Name}」（导入的版本较新）。",
                    merged, new[] { merged.Id });
        }
        if (decoded.Kind != "entry")
            return new("rejected", null, decoded.Kind is "tombstone" or "totp-tombstone"
                ? "这是删除标记（墓碑）文件，不含账号密码，只能查看，不能导入。"
                : "这不是单个条目文件，不能按单条导入。");
        if (decoded.Entries.Count == 0)
            return new("rejected", null, "条目文件里没有条目，不能导入。");
        var incoming = CloneEntry(decoded.Entries[0]);
        // Extract a legacy Totp into a record candidate first (same
        // migration rules/id derivation as a whole-vault migration), so
        // it is never lost even when the entry itself is kept-local.
        TotpRecord? candidate = null;
        bool totpOnly = false;
        if (!string.IsNullOrWhiteSpace(incoming.Totp))
        {
            var probe = new VaultData { Entries = new() { CloneEntry(incoming) } };
            Totp.MigrateTotpRecords(probe);
            candidate = probe.Totps.FirstOrDefault();
            totpOnly = probe.Entries.Count == 0;
            incoming.Totp = "";
        }
        TotpRecord? mergedRecord = null;
        List<string>? recordIds = null;
        if (candidate != null)
        {
            var (_, merged) = MergeImportedRecord(data, candidate);
            mergedRecord = merged;
            recordIds = new List<string> { merged.Id };
        }
        if (totpOnly)
        {
            data.UpdatedAt = DateTimeOffset.UtcNow;
            return new("added", null,
                $"已导入 TOTP「{mergedRecord!.Name}」（旧条目只有 TOTP，已转为独立记录）。",
                mergedRecord, recordIds);
        }
        var totpNote = mergedRecord != null ? $"TOTP 已转为独立记录「{mergedRecord.Name}」。" : "";
        var idx = data.Entries.FindIndex(e => e.Id == incoming.Id);
        if (idx >= 0)
        {
            if (incoming.UpdatedAt > data.Entries[idx].UpdatedAt)
            {
                // Explicit import = resurrection: stamp now so an earlier
                // deletion's tombstone cannot delete it again on upload.
                incoming.UpdatedAt = DateTimeOffset.UtcNow;
                data.Entries[idx] = incoming;
                EnsureCategory(data, incoming.Category);
                data.UpdatedAt = DateTimeOffset.UtcNow;
                return new("updated", incoming,
                    $"已更新「{incoming.Title}」（导入的版本较新）。{totpNote}",
                    mergedRecord, recordIds);
            }
            return new("kept-local", data.Entries[idx],
                $"本地「{data.Entries[idx].Title}」版本较新或相同，未覆盖。{totpNote}",
                mergedRecord, recordIds);
        }
        // Same resurrection stamp for a re-imported deleted entry.
        incoming.UpdatedAt = DateTimeOffset.UtcNow;
        data.Entries.Add(incoming);
        EnsureCategory(data, incoming.Category);
        data.UpdatedAt = DateTimeOffset.UtcNow;
        return new("added", incoming, $"已导入「{incoming.Title}」到当前保险库。{totpNote}",
            mergedRecord, recordIds);
    }

    /// Merge one imported record by Id (newer wins; explicit import is
    /// stamped now so it resurrects over an earlier tombstone). A
    /// same Name+Totp record under another Id counts as already present.
    private static (string Outcome, TotpRecord Record) MergeImportedRecord(
        VaultData data, TotpRecord incoming)
    {
        var idx = data.Totps.FindIndex(r => r.Id == incoming.Id);
        if (idx >= 0)
        {
            if (incoming.UpdatedAt > data.Totps[idx].UpdatedAt)
            {
                incoming.UpdatedAt = DateTimeOffset.UtcNow;
                data.Totps[idx] = incoming;
                data.UpdatedAt = DateTimeOffset.UtcNow;
                return ("updated", incoming);
            }
            return ("kept-local", data.Totps[idx]);
        }
        var dup = data.Totps.FirstOrDefault(r => r.Name == incoming.Name && r.Totp == incoming.Totp);
        if (dup != null) return ("kept-local", dup);
        incoming.UpdatedAt = DateTimeOffset.UtcNow;
        data.Totps.Add(incoming);
        data.UpdatedAt = DateTimeOffset.UtcNow;
        return ("added", incoming);
    }

    private static void EnsureCategory(VaultData data, string category)
    {
        var c = (category ?? "").Trim();
        if (c.Length == 0 || c == "默认") return;
        data.Categories ??= new();
        if (!data.Categories.Contains(c)) data.Categories.Add(c);
    }

    // ================= entry-level sync (2.2.0) =================
    // Remote layout under the base directory (parent of RemotePath):
    //   entries/{标题}.mvlt     one encrypted file per entry
    //   tombstones/{标题}.mvlt  encrypted deletion markers
    // Per Malan's explicit request the entry title appears in plaintext in
    // the Nextcloud file name; content stays encrypted. Duplicate titles
    // get a short-id suffix; illegal characters are replaced. Old
    // UUID-named files migrate to title names on sync.
    // Sync config (app password etc.) stays in the local vault only and
    // is never uploaded: entry/tombstone files carry an empty config.

    public IEntryTransport CreateTransport(NextcloudConfig cfg)
        => new WebDavEntryTransport(this, cfg);

    private static readonly JsonSerializerOptions EntryJson = new();

    /// Plaintext hash of one entry; local bookkeeping only, never uploaded.
    public static string EntryHash(VaultEntry entry)
    {
        entry.NormalizeAccounts(); // legacy vs normalized form hash alike
        return VaultCrypto.Sha256Hex(JsonSerializer.SerializeToUtf8Bytes(entry, EntryJson));
    }

    /// Title -> safe file-name base (same rules as Android): illegal/control
    /// chars become '_', trailing dots/spaces stripped, leading dots
    /// replaced, length capped, Windows reserved names suffixed.
    public static string SanitizeFileTitle(string? title)
    {
        var t = (title ?? "").Trim();
        var sb = new StringBuilder();
        foreach (var c in t)
            sb.Append(c < 0x20 || c == 0x7F || "\\/:*?\"<>|".Contains(c) ? '_' : c);
        var outName = sb.ToString().Trim();
        while (outName.StartsWith(".")) outName = "_" + outName[1..];
        outName = outName.TrimEnd('.', ' ');
        if (outName.Length > 60)
        {
            outName = outName[..60];
            if (char.IsHighSurrogate(outName[^1])) outName = outName[..^1];
            outName = outName.TrimEnd('.', ' ');
        }
        if (outName.Length == 0) outName = "未命名";
        var upper = outName.ToUpperInvariant();
        if (upper is "CON" or "PRN" or "AUX" or "NUL"
            || (upper.Length == 4 && (upper.StartsWith("COM") || upper.StartsWith("LPT"))
                && upper[3] >= '1' && upper[3] <= '9'))
            outName += "_";
        return outName;
    }
    private static string ShortId(string id) => id[..Math.Min(8, id.Length)];
    /// {标题}.mvlt, or {标题} ({短ID}).mvlt on duplicate sanitized titles.
    public static string EntryFileName(VaultEntry entry, IEnumerable<VaultEntry> all)
    {
        var baseName = SanitizeFileTitle(entry.Title);
        bool dup = all.Any(o => o.Id != entry.Id
            && string.Equals(SanitizeFileTitle(o.Title), baseName, StringComparison.OrdinalIgnoreCase));
        return dup ? $"{baseName} ({ShortId(entry.Id)}).mvlt" : $"{baseName}.mvlt";
    }
    public static string TombstoneFileName(string id, string? title,
        IReadOnlyDictionary<string, string> existingById)
    {
        var baseName = SanitizeFileTitle(string.IsNullOrEmpty(title) ? id : title);
        var plain = $"{baseName}.mvlt";
        bool clash = existingById.Any(kv => kv.Key != id
            && string.Equals(kv.Value, plain, StringComparison.OrdinalIgnoreCase));
        return clash ? $"{baseName} ({ShortId(id)}).mvlt" : plain;
    }

    /// Deep copy (Accounts included) via JSON round-trip; normalizes first
    /// so a legacy entry clones with its migrated first group.
    public static VaultEntry CloneEntry(VaultEntry entry)
    {
        entry.NormalizeAccounts();
        var copy = JsonSerializer.Deserialize<VaultEntry>(
            JsonSerializer.SerializeToUtf8Bytes(entry, EntryJson), EntryJson)!;
        copy.NormalizeAccounts();
        return copy;
    }

    private static NextcloudConfig CloneConfig(NextcloudConfig cfg)
    {
        var copy = JsonSerializer.Deserialize<NextcloudConfig>(
            JsonSerializer.SerializeToUtf8Bytes(cfg, EntryJson), EntryJson)!;
        copy.Normalize();
        return copy;
    }

    /// Encrypt a single entry as its own vault file (empty sync config).
    public static byte[] EncryptEntryFile(VaultEntry entry, string password)
        => VaultCrypto.EncryptVault(new VaultData
        {
            Kind = "entry",
            Entries = new List<VaultEntry> { CloneEntry(entry) },
            Nextcloud = new NextcloudConfig(),
            UpdatedAt = entry.UpdatedAt
        }, password);

    /// Encrypt a deletion marker for one entry id.
    public static byte[] EncryptTombstoneFile(string id, DateTimeOffset deletedAt, string password,
        string title = "")
        => VaultCrypto.EncryptVault(new VaultData
        {
            Kind = "tombstone",
            Entries = new List<VaultEntry>(),
            Nextcloud = new NextcloudConfig(),
            DeletedId = id,
            DeletedAt = Iso(deletedAt),
            DeletedTitle = title ?? "",
            UpdatedAt = deletedAt
        }, password);

    /// Deep copy of a TOTP record via JSON round-trip.
    public static TotpRecord CloneTotpRecord(TotpRecord record)
    {
        record.Normalize();
        var copy = JsonSerializer.Deserialize<TotpRecord>(
            JsonSerializer.SerializeToUtf8Bytes(record, EntryJson), EntryJson)!;
        copy.Normalize();
        return copy;
    }

    /// Plaintext hash of one TOTP record; local bookkeeping only.
    public static string TotpHash(TotpRecord record)
    {
        record.Normalize();
        return VaultCrypto.Sha256Hex(JsonSerializer.SerializeToUtf8Bytes(record, EntryJson));
    }

    /// {名称}.mvlt, or {名称} ({短ID}).mvlt on duplicate sanitized names
    /// (same rule as entry file names).
    public static string TotpFileName(TotpRecord record, IEnumerable<TotpRecord> all)
    {
        var baseName = SanitizeFileTitle(record.Name);
        bool dup = all.Any(o => o.Id != record.Id
            && string.Equals(SanitizeFileTitle(o.Name), baseName, StringComparison.OrdinalIgnoreCase));
        return dup ? $"{baseName} ({ShortId(record.Id)}).mvlt" : $"{baseName}.mvlt";
    }

    /// Encrypt a single TOTP record as its own vault file (Kind="totp",
    /// Totps=[record], Entries empty, empty sync config).
    public static byte[] EncryptTotpFile(TotpRecord record, string password)
        => VaultCrypto.EncryptVault(new VaultData
        {
            Kind = "totp",
            Entries = new List<VaultEntry>(),
            Totps = new List<TotpRecord> { CloneTotpRecord(record) },
            Nextcloud = new NextcloudConfig(),
            UpdatedAt = record.UpdatedAt
        }, password);

    /// Encrypt a deletion marker for one TOTP record id
    /// (Kind="totp-tombstone", DeletedTitle = record name).
    public static byte[] EncryptTotpTombstoneFile(string id, DateTimeOffset deletedAt,
        string password, string name = "")
        => VaultCrypto.EncryptVault(new VaultData
        {
            Kind = "totp-tombstone",
            Entries = new List<VaultEntry>(),
            Totps = new List<TotpRecord>(),
            Nextcloud = new NextcloudConfig(),
            DeletedId = id,
            DeletedAt = Iso(deletedAt),
            DeletedTitle = name ?? "",
            UpdatedAt = deletedAt
        }, password);

    private static string Iso(DateTimeOffset t)
        => t.ToUniversalTime().ToString("o", CultureInfo.InvariantCulture);

    private static DateTimeOffset ParseIso(string? s, DateTimeOffset fallback)
        => DateTimeOffset.TryParse(s, CultureInfo.InvariantCulture,
            DateTimeStyles.AssumeUniversal | DateTimeStyles.AdjustToUniversal, out var t)
            ? t : fallback;

    private static VaultEntry MakeConflictCopy(VaultEntry loser)
    {
        var copy = CloneEntry(loser);
        copy.Id = Guid.NewGuid().ToString("N");
        copy.Title = loser.Title + "（冲突副本）";
        copy.UpdatedAt = DateTimeOffset.UtcNow;
        return copy;
    }

    private static string? IdFromFileName(string name)
        => name.EndsWith(".mvlt", StringComparison.OrdinalIgnoreCase) && name.Length > 5
            ? name[..^5] : null;

    /// Entry-level two-way sync; TOTP records sync in the same round
    /// (totp/ + totp-tombstones/, after entries, before the cloud
    /// backup, which includes the records). Remote layout adds:
    ///   totp/{名称}.mvlt             one encrypted file per TOTP record
    ///   totp-tombstones/{名称}.mvlt  encrypted TOTP deletion markers
    ///   trash/totp-{名称}.mvlt       deleted TOTP files, kept
    /// Throws on failure without committing the new state
    /// (already-uploaded files are idempotent on retry), except the
    /// Pending* queues / MigrationInProgress, which are recorded in
    /// <paramref name="state"/> as soon as they are noticed so the caller
    /// can persist them even when the sync then fails (offline queue).
    /// <paramref name="uploadEdits"/>: false for automatic rounds
    /// (timer / unlock / new-entry immediate upload). A modification
    /// of an already-synced entry/record then stays local as
    /// 待同步 and is only uploaded by a manual sync
    /// (uploadEdits=true); new entries/records, explicit imports,
    /// deletions and downloads still happen in automatic rounds.
    public async Task<EntrySyncResult> SyncEntriesAsync(
        NextcloudConfig cfg, VaultData localData, string password, SyncState state,
        IEntryTransport? transport = null, CancellationToken ct = default,
        bool uploadEdits = true)
    {
        transport ??= CreateTransport(cfg);
        state.EntryHashes ??= new();
        state.EntryEtags ??= new();
        state.KnownTombstones ??= new();
        state.PendingDeletions ??= new();
        state.EntryFiles ??= new();
        state.TombstoneFiles ??= new();
        state.PendingUploads ??= new();
        state.TotpHashes ??= new();
        state.TotpFiles ??= new();
        state.TotpTombstoneFiles ??= new();
        state.KnownTotpTombstones ??= new();
        state.PendingTotpDeletions ??= new();
        state.PendingTotpUploads ??= new();
        state.TombstoneEtags ??= new();
        state.TombstoneTitles ??= new();
        state.TotpEtags ??= new();
        state.TotpTombstoneEtags ??= new();
        state.TotpTombstoneTitles ??= new();
        var legacyName = RemoteParts(cfg)[^1];

        var entries = (localData.Entries ?? new()).Select(CloneEntry).ToList();
        var totps = (localData.Totps ?? new()).Select(CloneTotpRecord).ToList();
        // Migrate legacy entry TOTP before the entry phase: TOTP-only
        // entries leave the vault (already-synced ones go through
        // PendingDeletions so the cloud file moves to trash + tombstone
        // in this round), mixed entries upload cleared, and the new
        // records upload in the TOTP phase below.
        var working = new VaultData { Entries = entries, Totps = totps };
        var preMigration = Totp.MigrateTotpRecords(working);
        foreach (var removedEntry in preMigration.RemovedEntries)
            if (state.EntryHashes.ContainsKey(removedEntry.Id)
                && !state.PendingDeletions.ContainsKey(removedEntry.Id))
                state.PendingDeletions[removedEntry.Id] = Iso(DateTimeOffset.UtcNow);
        var byId = new Dictionary<string, VaultEntry>();
        foreach (var e in entries) byId[e.Id] = e;
        int uploaded = 0, downloaded = 0, deleted = 0, conflicts = 0, renamed = 0;
        int totpUploaded = 0, totpDownloaded = 0, totpDeleted = 0, totpRenamed = 0;

        // Directory creation + listings overlap (2.4.8): 6 MKCOL and
        // 4 PROPFIND used to run strictly one after another. The TOTP
        // listings are fetched now too; the entry phase never touches
        // totp/ or totp-tombstones/, so they stay valid.
        await Task.WhenAll(new[]
            { "entries", "tombstones", "totp", "totp-tombstones", "trash", "backup" }
            .Select(d => transport.EnsureDirAsync(d, ct)));
        var listTasks = new[] { "entries", "tombstones", "totp", "totp-tombstones" }
            .Select(d => transport.ListAsync(d, ct)).ToArray();
        var lists = await Task.WhenAll(listTasks);
        var entryList = lists[0];
        var tombList = lists[1];
        var totpList = lists[2];
        var totpTombList = lists[3];
        // Identify remote entry files: title names no longer encode the id,
        // so use the state id->file map when the etag proves it unchanged,
        // recognize legacy UUID names, otherwise download+decrypt to learn
        // the id (cached for the decision loop).
        var remoteEtags = new Dictionary<string, string>(); // id -> etag
        var skippedFiles = new List<string>();
        var skippedIds = new HashSet<string>();
        var skippedEntryFileNames = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var remoteEntryFiles = new Dictionary<string, string>(); // id -> file name
        var remoteCache = new Dictionary<string, VaultEntry?>();
        var stateIdByFile = new Dictionary<string, string>();
        foreach (var (id, file) in state.EntryFiles) stateIdByFile[file] = id;
        // Prefetch (2.4.8): files whose etag does not prove them
        // unchanged are downloaded + decrypted in parallel (each file
        // is a full PBKDF2-600k derivation; serially that dominated a
        // new-device sync). Merging below stays serial, in list order,
        // so duplicate/rename-race handling is unchanged.
        var entryFiles = entryList
            .Where(f => f.Name.EndsWith(".mvlt", StringComparison.OrdinalIgnoreCase))
            .ToList();
        string? KnownEntryId(RemoteFile f) =>
            stateIdByFile.TryGetValue(f.Name, out var sid) ? sid
            : IdFromFileName(f.Name) is { } baseId && state.EntryHashes.ContainsKey(baseId)
                ? baseId : null; // legacy UUID name
        bool EntryEtagSkip(RemoteFile f, string? knownId) =>
            knownId != null && f.Etag.Length > 0
            && state.EntryEtags.TryGetValue(knownId, out var stateEtag)
            && stateEtag == f.Etag;
        var entryPrefetch = await PrefetchDecryptAsync(
            transport, "entries", entryFiles,
            f => EntryEtagSkip(f, KnownEntryId(f)), password,
            d => d.Entries.Count > 0, ct);
        for (int fi = 0; fi < entryFiles.Count; fi++)
        {
            var f = entryFiles[fi];
            string? knownId = KnownEntryId(f);
            if (EntryEtagSkip(f, knownId) && !remoteEntryFiles.ContainsKey(knownId!))
            {
                remoteEntryFiles[knownId!] = f.Name;
                remoteEtags[knownId!] = f.Etag;
                continue;
            }
            var data = entryPrefetch[fi];
            if (data == null) continue; // vanished between list and GET
            if (data.Kind == UndecryptableKind)
            {
                // Isolate: one foreign/corrupt cloud file must not block
                // uploading new entries or merging other updates.
                skippedFiles.Add($"entries/{f.Name}");
                skippedEntryFileNames.Add(f.Name);
                if (knownId != null) skippedIds.Add(knownId);
                continue;
            }
            var remoteEntry = data.Entries.First();
            var id = remoteEntry.Id;
            if (remoteEntryFiles.TryGetValue(id, out var existingFile))
            {
                // Two files for one id (rename race): keep newer, trash stale.
                var existing = remoteCache.TryGetValue(id, out var cached) ? cached : null;
                if (existing == null || remoteEntry.UpdatedAt > existing.UpdatedAt)
                {
                    await TrashEntryFile(existingFile, id);
                    remoteEntryFiles[id] = f.Name;
                    remoteEtags[id] = f.Etag;
                    remoteCache[id] = CloneEntry(remoteEntry);
                }
                else await TrashEntryFile(f.Name, id);
                continue;
            }
            remoteEntryFiles[id] = f.Name;
            remoteEtags[id] = f.Etag;
            remoteCache[id] = CloneEntry(remoteEntry);
        }
        if (skippedFiles.Count > 0 && remoteEntryFiles.Count == 0
            && state.EntryHashes.Count == 0)
        {
            // Nothing at all decrypts: real master-password mismatch.
            throw new WrongPasswordException(
                $"云端 {skippedFiles.Count} 个条目文件都用当前主密码解不开（如 {skippedFiles[0]}），" +
                "主密码可能与云端保险库不一致，或文件已损坏。本地条目未上传，避免覆盖云端数据。");
        }
        var remoteTombFiles = new Dictionary<string, string>(); // id -> file name
        var remoteTombEtags = new Dictionary<string, string>(); // id -> etag
        var tombstoneTitles = new Dictionary<string, string>(state.TombstoneTitles);
        var tombstones = new Dictionary<string, DateTimeOffset>();
        foreach (var (id, iso) in state.KnownTombstones)
            tombstones[id] = ParseIso(iso, DateTimeOffset.MinValue);
        // Unchanged tombstones (etag + known id/deletedAt) skip the
        // download + decrypt entirely (2.4.8); the rest prefetch in
        // parallel and merge serially in list order.
        var tombFiles = tombList
            .Where(f => f.Name.EndsWith(".mvlt", StringComparison.OrdinalIgnoreCase))
            .ToList();
        var stateTombIdByFile = new Dictionary<string, string>();
        foreach (var (id, file) in state.TombstoneFiles) stateTombIdByFile[file] = id;
        string? KnownTombId(RemoteFile f) =>
            stateTombIdByFile.TryGetValue(f.Name, out var sid)
            && state.KnownTombstones.ContainsKey(sid) ? sid : null;
        bool TombEtagSkip(RemoteFile f) =>
            KnownTombId(f) is { } kid && f.Etag.Length > 0
            && state.TombstoneEtags.TryGetValue(kid, out var et) && et == f.Etag;
        var tombPrefetch = await PrefetchDecryptAsync(
            transport, "tombstones", tombFiles, TombEtagSkip, password,
            _ => true, ct);
        for (int fi = 0; fi < tombFiles.Count; fi++)
        {
            var f = tombFiles[fi];
            if (TombEtagSkip(f))
            {
                var kid = KnownTombId(f)!;
                if (!remoteTombFiles.ContainsKey(kid))
                {
                    remoteTombFiles[kid] = f.Name;
                    remoteTombEtags[kid] = f.Etag;
                }
                continue;
            }
            var data = tombPrefetch[fi];
            if (data == null) continue;
            if (data.Kind == UndecryptableKind)
            { skippedFiles.Add($"tombstones/{f.Name}"); continue; }
            var id = data.DeletedId.Length > 0 ? data.DeletedId : IdFromFileName(f.Name) ?? "";
            if (id.Length == 0) continue;
            var at = ParseIso(data.DeletedAt, data.UpdatedAt);
            if (remoteTombFiles.TryGetValue(id, out var existingFile))
            {
                if (tombstones.TryGetValue(id, out var knownAt) && knownAt >= at)
                {
                    await transport.DeleteAsync($"tombstones/{f.Name}", ct); // stale duplicate
                    continue;
                }
                await transport.DeleteAsync($"tombstones/{existingFile}", ct);
            }
            remoteTombFiles[id] = f.Name;
            if (f.Etag.Length > 0) remoteTombEtags[id] = f.Etag;
            if (data.DeletedTitle.Length > 0) tombstoneTitles[id] = data.DeletedTitle;
            if (!tombstones.TryGetValue(id, out var known) || at > known)
                tombstones[id] = at;
        }
        var remoteTombIds = new HashSet<string>(remoteTombFiles.Keys);

        // Migration: split the legacy single-file vault into entry files.
        bool migrationPending = false;
        if (!state.Migrated && (remoteEtags.Count == 0 || state.MigrationInProgress))
        {
            var legacyBytes = await transport.DownloadAsync(legacyName, ct);
            if (legacyBytes != null)
            {
                var legacy = VaultCrypto.DecryptVault(legacyBytes, password);
                // Persisted by the caller even if an upload below fails,
                // so the retry merges the legacy file again (no data loss
                // when some entry files were already uploaded).
                state.MigrationInProgress = true;
                migrationPending = true;
                foreach (var le in legacy.Entries)
                {
                    if (tombstones.TryGetValue(le.Id, out var td) && td >= le.UpdatedAt)
                        continue; // deleted since: do not resurrect
                    if (!byId.TryGetValue(le.Id, out var local))
                    {
                        var added = CloneEntry(le);
                        entries.Add(added); byId[added.Id] = added;
                        downloaded++;
                    }
                    else if (EntryHash(local) != EntryHash(le))
                    {
                        conflicts++;
                        VaultEntry loser;
                        if (le.UpdatedAt > local.UpdatedAt)
                        {
                            var winner = CloneEntry(le);
                            entries[entries.FindIndex(e => e.Id == le.Id)] = winner;
                            byId[le.Id] = winner;
                            loser = local;
                            downloaded++;
                        }
                        else loser = le;
                        var copy = MakeConflictCopy(loser);
                        entries.Add(copy); byId[copy.Id] = copy;
                    }
                }
                // Legacy whole file may already carry independent records.
                foreach (var lr in legacy.Totps ?? new())
                {
                    var idx = totps.FindIndex(r => r.Id == lr.Id);
                    if (idx < 0) { totps.Add(CloneTotpRecord(lr)); totpDownloaded++; }
                    else if (lr.UpdatedAt > totps[idx].UpdatedAt)
                    { totps[idx] = CloneTotpRecord(lr); totpDownloaded++; }
                }
            }
        }

        // Explicitly queued uploads (new/imported auto-upload) resurrect
        // over a tombstone; snapshot before auto-queueing below.
        var explicitUploads = new HashSet<string>(state.PendingUploads.Keys);
        // New entries queue for upload immediately; persisted by caller
        // even on failure so offline creations retry next sync/unlock.
        foreach (var e in entries)
            if (!state.EntryHashes.ContainsKey(e.Id) && !state.PendingUploads.ContainsKey(e.Id))
                state.PendingUploads[e.Id] = Iso(DateTimeOffset.UtcNow);
        foreach (var id in state.PendingUploads.Keys.ToList())
            if (!byId.ContainsKey(id)) state.PendingUploads.Remove(id);

        // Notice local deletions up front and record them before any
        // network write, so an offline failure keeps them queued.
        foreach (var id in state.EntryHashes.Keys.Concat(state.PendingDeletions.Keys).ToList())
            if (!byId.ContainsKey(id) && !state.PendingDeletions.ContainsKey(id))
                state.PendingDeletions[id] = Iso(DateTimeOffset.UtcNow);

        var finalHashes = new Dictionary<string, string>();
        var finalEtags = new Dictionary<string, string>();
        var finalFiles = new Dictionary<string, string>();
        var finalTombstones = new Dictionary<string, DateTimeOffset>(tombstones);

        string TitleHintFor(string id, VaultEntry? remote)
        {
            if (remote != null && remote.Title.Length > 0) return remote.Title;
            if (tombstoneTitles.TryGetValue(id, out var t) && t.Length > 0) return t;
            if (state.EntryFiles.TryGetValue(id, out var file)
                && file.EndsWith(".mvlt", StringComparison.OrdinalIgnoreCase))
            {
                var baseName = file[..^5];
                if (baseName != id) return baseName;
            }
            return "";
        }

        async Task<VaultEntry?> DownloadRemote(string id)
        {
            if (remoteCache.TryGetValue(id, out var cached)) return cached;
            VaultEntry? entry = null;
            var file = remoteEntryFiles.TryGetValue(id, out var fn) ? fn : $"{id}.mvlt";
            var bytes = await transport.DownloadAsync($"entries/{file}", ct);
            if (bytes != null)
            {
                var data = VaultCrypto.DecryptVault(bytes, password);
                entry = data.Entries.FirstOrDefault(e => e.Id == id)
                        ?? data.Entries.FirstOrDefault();
                if (entry != null) { entry = CloneEntry(entry); entry.Id = id; }
            }
            remoteCache[id] = entry;
            return entry;
        }

        string DesiredEntryFileName(VaultEntry entry)
        {
            var desired = EntryFileName(entry, entries);
            bool clash = remoteEntryFiles.Any(kv => kv.Key != entry.Id
                    && string.Equals(kv.Value, desired, StringComparison.OrdinalIgnoreCase))
                || skippedEntryFileNames.Contains(desired);
            return clash ? $"{SanitizeFileTitle(entry.Title)} ({ShortId(entry.Id)}).mvlt" : desired;
        }

        // Deferred parallel uploads (2.4.8): the merge decisions stay
        // serial and deterministic, but each upload's PBKDF2 encrypt +
        // PUT (and the preceding trash MOVE) runs in parallel at flush
        // points (before rename passes / post-migration / backup).
        // Bookkeeping maps are updated optimistically at queue time;
        // etags land via OnDone after a successful PUT. A flush
        // failure throws before state commit, exactly as a serial
        // upload failure did; already-uploaded files are idempotent
        // on retry. Deleting a not-yet-flushed upload cancels it.
        var uploadQueue = new List<(string Key, Func<Task<string>> Work,
            Action<string> OnDone)>();
        void QueueUpload(string key, Func<Task<string>> work, Action<string> onDone)
            => uploadQueue.Add((key, work, onDone));
        void CancelQueuedUpload(string key)
            => uploadQueue.RemoveAll(q => q.Key == key);
        // State-queue clears that must only happen once the queued
        // upload they depend on has actually landed (offline deletion
        // queues survive a failed flush, as with serial uploads).
        var deferredClears = new List<(string Key, Action Clear)>();
        void ClearAfterUpload(string key, Action clear)
        {
            if (uploadQueue.Any(q => q.Key == key))
                deferredClears.Add((key, clear));
            else clear();
        }
        async Task FlushUploads()
        {
            if (uploadQueue.Count == 0) return;
            var batch = uploadQueue.ToList();
            uploadQueue.Clear();
            var outcomes = await MapParallel(batch, async q =>
            {
                try { return (Etag: await Task.Run(q.Work, ct), Error: (Exception?)null); }
                catch (Exception ex) { return (Etag: "", Error: (Exception?)ex); }
            }, ct);
            Exception? firstError = null;
            var succeeded = new HashSet<string>();
            for (int i = 0; i < batch.Count; i++)
            {
                if (outcomes[i].Error == null)
                { batch[i].OnDone(outcomes[i].Etag); succeeded.Add(batch[i].Key); }
                else firstError ??= outcomes[i].Error;
            }
            foreach (var (key, clear) in deferredClears.ToList())
                if (succeeded.Contains(key))
                { clear(); deferredClears.RemoveAll(d => d.Key == key && d.Clear == clear); }
            if (firstError != null) throw firstError;
        }

        Task UploadEntry(VaultEntry entry)
        {
            var desired = DesiredEntryFileName(entry);
            // Updating an entry that already exists on the cloud
            // (e.g. password changed): MOVE the old cloud file into
            // trash/ and keep it there, then upload the newest
            // version to entries/ — newest wins, old is preserved,
            // never silently overwritten. If the upload then fails,
            // the local entry is still newest and the next sync
            // re-uploads it; the old version stays in trash.
            remoteEntryFiles.TryGetValue(entry.Id, out var oldFile);
            var snapshot = CloneEntry(entry);
            var id = entry.Id;
            uploaded++;
            remoteEntryFiles[id] = desired;
            remoteEtags.Remove(id);
            remoteCache[id] = CloneEntry(entry);
            finalHashes[id] = EntryHash(entry);
            finalFiles[id] = desired;
            QueueUpload($"entry:{id}", async () =>
            {
                if (oldFile != null) await TrashEntryFile(oldFile, id);
                return await transport.UploadAsync(
                    $"entries/{desired}", EncryptEntryFile(snapshot, password), ct);
            }, etag =>
            {
                remoteEtags[id] = etag;
                if (etag.Length > 0) finalEtags[id] = etag;
            });
            return Task.CompletedTask;
        }

        // Deletion policy: local entry removed, cloud file MOVED into
        // trash/ and kept there (never hard-deleted, never listed or
        // downloaded by sync); the tombstone stops other devices
        // resurrecting it. Trash name clashes get a short-id / counter
        // suffix (MOVE is Overwrite: F). Missing source = already gone.
        async Task TrashEntryFile(string fileName, string id)
        {
            var baseName = fileName.EndsWith(".mvlt", StringComparison.OrdinalIgnoreCase)
                ? fileName[..^5] : fileName;
            string[] candidates =
            {
                fileName,
                $"{baseName} ({ShortId(id)}).mvlt",
                $"{baseName} ({ShortId(id)}-2).mvlt",
                $"{baseName} ({ShortId(id)}-3).mvlt",
            };
            Exception? last = null;
            foreach (var cand in candidates)
            {
                try
                {
                    await transport.MoveAsync($"entries/{fileName}", $"trash/{cand}", ct);
                    return;
                }
                catch (Exception moveFailed)
                {
                    last = moveFailed;
                    if (await transport.DownloadAsync($"entries/{fileName}", ct) == null)
                        return; // source already gone (peer trashed it)
                }
            }
            throw last!;
        }

        async Task DeleteRemoteEntry(string id)
        {
            CancelQueuedUpload($"entry:{id}");
            var file = remoteEntryFiles.TryGetValue(id, out var fn) ? fn : $"{id}.mvlt";
            await TrashEntryFile(file, id);
            remoteEntryFiles.Remove(id);
            remoteEtags.Remove(id);
            remoteCache.Remove(id);
        }

        Task UploadTombstone(string id, DateTimeOffset at, string title)
        {
            var desired = TombstoneFileName(id, title, remoteTombFiles);
            remoteTombFiles.TryGetValue(id, out var old);
            remoteTombFiles[id] = desired;
            remoteTombEtags.Remove(id);
            remoteTombIds.Add(id);
            if (title.Length > 0) tombstoneTitles[id] = title;
            finalTombstones[id] = at;
            QueueUpload($"tomb:{id}", async () =>
            {
                var etag = await transport.UploadAsync($"tombstones/{desired}",
                    EncryptTombstoneFile(id, at, password, title), ct);
                if (old != null && old != desired)
                    await transport.DeleteAsync($"tombstones/{old}", ct);
                return etag;
            }, etag => { if (etag.Length > 0) remoteTombEtags[id] = etag; });
            return Task.CompletedTask;
        }

        async Task DeleteRemoteTombstone(string id)
        {
            CancelQueuedUpload($"tomb:{id}");
            if (remoteTombFiles.TryGetValue(id, out var file))
                await transport.DeleteAsync($"tombstones/{file}", ct);
            remoteTombFiles.Remove(id);
            remoteTombEtags.Remove(id);
            remoteTombIds.Remove(id);
            tombstoneTitles.Remove(id);
            finalTombstones.Remove(id);
        }

        void KeepRemote(string id, VaultEntry entry)
        {
            // Entry stays as-is remotely: record hash/etag/file for state.
            finalHashes[id] = EntryHash(entry);
            if (remoteEtags.TryGetValue(id, out var et) && et.Length > 0) finalEtags[id] = et;
            if (remoteEntryFiles.TryGetValue(id, out var fn)) finalFiles[id] = fn;
        }

        void ReplaceLocal(VaultEntry winner)
        {
            var idx = entries.FindIndex(e => e.Id == winner.Id);
            if (idx >= 0) entries[idx] = winner; else entries.Add(winner);
            byId[winner.Id] = winner;
        }

        var pendingEditIds = new HashSet<string>();
        var ids = byId.Keys.Concat(remoteEtags.Keys).Concat(tombstones.Keys)
            .Concat(state.EntryHashes.Keys).Concat(state.PendingDeletions.Keys)
            .Distinct().ToList();

        foreach (var id in ids)
        {
            if (skippedIds.Contains(id))
            {
                // Foreign/corrupt remote copy: leave both sides alone.
                // Keep the OLD synced hash (not the local entry's):
                // marking the local edit as synced here would make
                // every later sync think the cloud already has it.
                if (byId.TryGetValue(id, out var kept))
                {
                    if (state.EntryHashes.TryGetValue(id, out var oldHash))
                        finalHashes[id] = oldHash;
                    if (state.EntryEtags.TryGetValue(id, out var oldEt)
                        && oldEt.Length > 0)
                        finalEtags[id] = oldEt;
                    if (state.EntryFiles.TryGetValue(id, out var oldFile))
                        finalFiles[id] = oldFile;
                    _ = kept;
                }
                continue;
            }
            byId.TryGetValue(id, out var local);
            bool hasRemote = remoteEtags.ContainsKey(id);

            // Locally deleted (was synced before, now gone locally).
            if (local == null && state.PendingDeletions.TryGetValue(id, out var pendingIso))
            {
                var deletedAt = ParseIso(pendingIso, DateTimeOffset.UtcNow);
                var remote = hasRemote ? await DownloadRemote(id) : null;
                if (remote != null && remote.UpdatedAt > deletedAt)
                {
                    // Remote edit is newer than the deletion: restore it.
                    entries.Add(remote); byId[id] = remote;
                    downloaded++;
                    KeepRemote(id, remote);
                    await DeleteRemoteTombstone(id);
                }
                else
                {
                    bool alreadyPropagated = !hasRemote && remoteTombIds.Contains(id)
                        && tombstones.TryGetValue(id, out var td0) && td0 >= deletedAt;
                    if (!alreadyPropagated)
                    {
                        var tombAt = tombstones.TryGetValue(id, out var td1) && td1 > deletedAt
                            ? td1 : deletedAt;
                        await UploadTombstone(id, tombAt, TitleHintFor(id, remote));
                        if (hasRemote)
                            await DeleteRemoteEntry(id);
                        deleted++;
                    }
                }
                ClearAfterUpload($"tomb:{id}",
                    () => state.PendingDeletions.Remove(id));
                continue;
            }

            if (local != null)
            {
                // Modification of an already-synced entry in an
                // automatic round: keep it local as 待同步. Do not
                // upload it, do not let the remote version overwrite
                // it, and keep the old synced hash/etag so the manual
                // sync still sees both sides honestly (incl. a remote
                // change in the meantime -> conflict handling there).
                // A remote deletion newer than the edit still wins.
                if (!uploadEdits && !explicitUploads.Contains(id)
                    && state.EntryHashes.TryGetValue(id, out var syncedHash)
                    && EntryHash(local) != syncedHash
                    && !(tombstones.TryGetValue(id, out var tdPending)
                         && tdPending >= local.UpdatedAt))
                {
                    pendingEditIds.Add(id);
                    finalHashes[id] = syncedHash;
                    if (state.EntryEtags.TryGetValue(id, out var oldEtag)
                        && oldEtag.Length > 0)
                        finalEtags[id] = oldEtag;
                    if (remoteEntryFiles.TryGetValue(id, out var rf))
                        finalFiles[id] = rf;
                    else if (state.EntryFiles.TryGetValue(id, out var sf))
                        finalFiles[id] = sf;
                    continue;
                }
                VaultEntry? remote = null;
                bool etagSkip = hasRemote
                    && state.EntryHashes.ContainsKey(id)
                    && remoteEtags[id].Length > 0
                    && state.EntryEtags.TryGetValue(id, out var stateEtag)
                    && stateEtag == remoteEtags[id];
                if (hasRemote && !etagSkip)
                {
                    remote = await DownloadRemote(id);
                    if (remote == null) hasRemote = false;
                }

                if (tombstones.TryGetValue(id, out var td))
                {
                    bool remoteBeatsTomb = remote != null && remote.UpdatedAt > td;
                    if (explicitUploads.Contains(id))
                    {
                        await DeleteRemoteTombstone(id); // explicit re-import resurrects
                        finalTombstones.Remove(id);
                    }
                    else if (td >= local.UpdatedAt && !remoteBeatsTomb)
                    {
                        entries.Remove(local); byId.Remove(id);
                        if (hasRemote)
                            await DeleteRemoteEntry(id);
                        finalTombstones[id] = td;
                        deleted++;
                        continue;
                    }
                    await DeleteRemoteTombstone(id); // local/remote edit wins
                }

                if (!hasRemote)
                {
                    await UploadEntry(local);
                    continue;
                }
                var localHash = EntryHash(local);
                if (etagSkip)
                {
                    // Remote unchanged since last sync.
                    if (localHash == state.EntryHashes[id])
                    {
                        KeepRemote(id, local);
                    }
                    else await UploadEntry(local);
                    continue;
                }
                var remoteHash = EntryHash(remote!);
                if (localHash == remoteHash)
                {
                    KeepRemote(id, local);
                    continue;
                }
                bool localChanged = !state.EntryHashes.TryGetValue(id, out var stateHash)
                                    || localHash != stateHash;
                bool remoteChanged = !state.EntryHashes.TryGetValue(id, out stateHash)
                                     || remoteHash != stateHash;
                if (localChanged && !remoteChanged)
                {
                    await UploadEntry(local);
                }
                else if (remoteChanged && !localChanged)
                {
                    ReplaceLocal(remote!);
                    downloaded++;
                    KeepRemote(id, remote!);
                }
                else
                {
                    // Both changed: newer wins, loser kept as conflict copy.
                    conflicts++;
                    VaultEntry loser;
                    if (local.UpdatedAt >= remote!.UpdatedAt)
                    {
                        await UploadEntry(local);
                        loser = remote;
                    }
                    else
                    {
                        ReplaceLocal(remote);
                        downloaded++;
                        KeepRemote(id, remote);
                        loser = local;
                    }
                    var copy = MakeConflictCopy(loser);
                    entries.Add(copy); byId[copy.Id] = copy;
                    await UploadEntry(copy);
                }
                continue;
            }

            // Only remote (or only a tombstone).
            if (hasRemote)
            {
                var remote = await DownloadRemote(id);
                if (remote == null) continue;
                if (tombstones.TryGetValue(id, out var td) && td >= remote.UpdatedAt)
                {
                    await DeleteRemoteEntry(id);
                    finalTombstones[id] = td;
                    deleted++;
                    continue;
                }
                if (tombstones.ContainsKey(id))
                    await DeleteRemoteTombstone(id);
                entries.Add(remote); byId[id] = remote;
                downloaded++;
                KeepRemote(id, remote);
            }
        }

        await FlushUploads(); // entry files must exist before renames

        // Rename pass: UUID-named files migrate to title names, retitled
        // entries rename remotely, duplicate-title suffixes settle.
        foreach (var entry in entries.ToList())
        {
            if (pendingEditIds.Contains(entry.Id)) continue; // 待同步: no cloud rename yet
            if (!remoteEntryFiles.TryGetValue(entry.Id, out var cur)) continue;
            var desired = DesiredEntryFileName(entry);
            if (cur == desired) { finalFiles[entry.Id] = cur; continue; }
            try
            {
                await transport.MoveAsync($"entries/{cur}", $"entries/{desired}", ct);
                remoteEntryFiles[entry.Id] = desired;
                finalFiles[entry.Id] = desired;
                renamed++;
            }
            catch
            {
                await UploadEntry(entry); // uploads to desired, deletes old
                renamed++;
            }
        }
        foreach (var (tid, cur) in remoteTombFiles.ToList())
        {
            if (byId.ContainsKey(tid)) continue;
            if (!tombstoneTitles.TryGetValue(tid, out var title) || title.Length == 0) continue;
            var desired = TombstoneFileName(tid, title, remoteTombFiles);
            if (desired == cur) continue;
            try
            {
                await transport.MoveAsync($"tombstones/{cur}", $"tombstones/{desired}", ct);
                remoteTombFiles[tid] = desired;
                renamed++;
            }
            catch { /* next sync retries */ }
        }

        await FlushUploads(); // renames may have queued fallback uploads

        // Post-merge migration: entries just downloaded/merged from an
        // old-version device may still carry a legacy Totp. Extract it
        // now so the records upload in the TOTP phase of this same round;
        // removed TOTP-only entries are trashed + tombstoned here, mixed
        // entries re-upload cleared.
        var postWorking = new VaultData { Entries = entries, Totps = totps };
        var postMigration = Totp.MigrateTotpRecords(postWorking);
        foreach (var removedEntry in postMigration.RemovedEntries)
        {
            byId.Remove(removedEntry.Id);
            finalHashes.Remove(removedEntry.Id);
            finalEtags.Remove(removedEntry.Id);
            finalFiles.Remove(removedEntry.Id);
            bool wasSynced = remoteEntryFiles.ContainsKey(removedEntry.Id)
                || state.EntryHashes.ContainsKey(removedEntry.Id);
            if (!wasSynced) continue;
            if (!state.PendingDeletions.ContainsKey(removedEntry.Id))
                state.PendingDeletions[removedEntry.Id] = Iso(DateTimeOffset.UtcNow);
            var deletedAt = ParseIso(state.PendingDeletions[removedEntry.Id],
                DateTimeOffset.UtcNow);
            await UploadTombstone(removedEntry.Id, deletedAt, removedEntry.Title);
            if (remoteEntryFiles.ContainsKey(removedEntry.Id))
                await DeleteRemoteEntry(removedEntry.Id);
            ClearAfterUpload($"tomb:{removedEntry.Id}",
                () => state.PendingDeletions.Remove(removedEntry.Id));
            deleted++;
        }
        foreach (var modifiedId in postMigration.ModifiedEntryIds)
            if (!pendingEditIds.Contains(modifiedId)
                && byId.TryGetValue(modifiedId, out var modifiedEntry))
                await UploadEntry(modifiedEntry);

        // ================= TOTP record sync (2.4.6) =================
        // Same shape as entry sync, simpler merge: by record Id, the
        // newer of record UpdatedAt vs tombstone DeletedAt wins; an
        // explicitly queued upload (new/imported) resurrects over a
        // tombstone. Deleting moves totp/{名称}.mvlt to
        // trash/totp-{名称}.mvlt (kept) and leaves a totp-tombstone.
        // One undecryptable file is isolated and skipped, never blocking
        // the round. Unchanged records/tombstones skip download +
        // decrypt by etag (2.4.8); changed ones prefetch in parallel.
        var totpById = new Dictionary<string, TotpRecord>();
        foreach (var r in totps) totpById[r.Id] = r;
        var remoteTotpFiles = new Dictionary<string, string>(); // id -> file name
        var remoteTotpEtags = new Dictionary<string, string>(); // id -> etag
        var remoteTotpCache = new Dictionary<string, TotpRecord>();
        var skippedTotpIds = new HashSet<string>();
        var skippedTotpFileNames = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var stateTotpIdByFile = new Dictionary<string, string>();
        foreach (var (id, file) in state.TotpFiles) stateTotpIdByFile[file] = id;

        async Task TrashTotpFile(string fileName, string id)
        {
            var baseName = fileName.EndsWith(".mvlt", StringComparison.OrdinalIgnoreCase)
                ? fileName[..^5] : fileName;
            string[] candidates =
            {
                $"totp-{fileName}",
                $"totp-{baseName} ({ShortId(id)}).mvlt",
                $"totp-{baseName} ({ShortId(id)}-2).mvlt",
                $"totp-{baseName} ({ShortId(id)}-3).mvlt",
            };
            Exception? last = null;
            foreach (var cand in candidates)
            {
                try
                {
                    await transport.MoveAsync($"totp/{fileName}", $"trash/{cand}", ct);
                    return;
                }
                catch (Exception moveFailed)
                {
                    last = moveFailed;
                    if (await transport.DownloadAsync($"totp/{fileName}", ct) == null)
                        return; // source already gone (peer trashed it)
                }
            }
            throw last!;
        }

        var totpFiles = totpList
            .Where(f => f.Name.EndsWith(".mvlt", StringComparison.OrdinalIgnoreCase))
            .ToList();
        string? KnownTotpId(RemoteFile f) =>
            stateTotpIdByFile.TryGetValue(f.Name, out var sid)
            && state.TotpHashes.ContainsKey(sid) ? sid : null;
        bool TotpEtagSkip(RemoteFile f) =>
            KnownTotpId(f) is { } kid && f.Etag.Length > 0
            && state.TotpEtags.TryGetValue(kid, out var et) && et == f.Etag;
        var totpPrefetch = await PrefetchDecryptAsync(
            transport, "totp", totpFiles, TotpEtagSkip, password,
            d => d.Kind == "totp" && d.Totps.Count > 0, ct);
        for (int fi = 0; fi < totpFiles.Count; fi++)
        {
            var f = totpFiles[fi];
            if (TotpEtagSkip(f))
            {
                var kid = KnownTotpId(f)!;
                if (!remoteTotpFiles.ContainsKey(kid))
                {
                    remoteTotpFiles[kid] = f.Name;
                    remoteTotpEtags[kid] = f.Etag;
                    // No cache entry: content is proven unchanged by
                    // etag; the decision loop lazy-downloads only if
                    // it actually needs the record body.
                }
                continue;
            }
            var data = totpPrefetch[fi];
            if (data == null) continue;
            if (data.Kind == UndecryptableKind)
            {
                skippedFiles.Add($"totp/{f.Name}");
                skippedTotpFileNames.Add(f.Name);
                if (stateTotpIdByFile.TryGetValue(f.Name, out var sid))
                    skippedTotpIds.Add(sid);
                continue;
            }
            var remoteRecord = CloneTotpRecord(data.Totps[0]);
            var id = remoteRecord.Id;
            if (remoteTotpFiles.TryGetValue(id, out var existingFile))
            {
                // Two files for one id (rename race): keep newer, trash
                // stale. An etag-skipped existing file has no cached
                // body, so a downloaded duplicate wins by default.
                var existing = remoteTotpCache.TryGetValue(id, out var ec) ? ec : null;
                if (existing == null || remoteRecord.UpdatedAt > existing.UpdatedAt)
                {
                    await TrashTotpFile(existingFile, id);
                    remoteTotpFiles[id] = f.Name;
                    if (f.Etag.Length > 0) remoteTotpEtags[id] = f.Etag;
                    remoteTotpCache[id] = remoteRecord;
                }
                else await TrashTotpFile(f.Name, id);
                continue;
            }
            remoteTotpFiles[id] = f.Name;
            if (f.Etag.Length > 0) remoteTotpEtags[id] = f.Etag;
            remoteTotpCache[id] = remoteRecord;
        }
        var remoteTotpTombFiles = new Dictionary<string, string>(); // id -> file name
        var remoteTotpTombEtags = new Dictionary<string, string>(); // id -> etag
        var totpTombstoneTitles = new Dictionary<string, string>(state.TotpTombstoneTitles);
        var totpTombstones = new Dictionary<string, DateTimeOffset>();
        foreach (var (id, iso) in state.KnownTotpTombstones)
            totpTombstones[id] = ParseIso(iso, DateTimeOffset.MinValue);
        var totpTombFiles = totpTombList
            .Where(f => f.Name.EndsWith(".mvlt", StringComparison.OrdinalIgnoreCase))
            .ToList();
        var stateTotpTombIdByFile = new Dictionary<string, string>();
        foreach (var (id, file) in state.TotpTombstoneFiles)
            stateTotpTombIdByFile[file] = id;
        string? KnownTotpTombId(RemoteFile f) =>
            stateTotpTombIdByFile.TryGetValue(f.Name, out var sid)
            && state.KnownTotpTombstones.ContainsKey(sid) ? sid : null;
        bool TotpTombEtagSkip(RemoteFile f) =>
            KnownTotpTombId(f) is { } kid && f.Etag.Length > 0
            && state.TotpTombstoneEtags.TryGetValue(kid, out var et) && et == f.Etag;
        var totpTombPrefetch = await PrefetchDecryptAsync(
            transport, "totp-tombstones", totpTombFiles, TotpTombEtagSkip,
            password, d => d.Kind == "totp-tombstone" || d.DeletedId.Length > 0, ct);
        for (int fi = 0; fi < totpTombFiles.Count; fi++)
        {
            var f = totpTombFiles[fi];
            if (TotpTombEtagSkip(f))
            {
                var kid = KnownTotpTombId(f)!;
                if (!remoteTotpTombFiles.ContainsKey(kid))
                {
                    remoteTotpTombFiles[kid] = f.Name;
                    remoteTotpTombEtags[kid] = f.Etag;
                }
                continue;
            }
            var data = totpTombPrefetch[fi];
            if (data == null) continue;
            if (data.Kind == UndecryptableKind)
            { skippedFiles.Add($"totp-tombstones/{f.Name}"); continue; }
            var id = data.DeletedId.Length > 0 ? data.DeletedId : IdFromFileName(f.Name) ?? "";
            if (id.Length == 0) continue;
            var at = ParseIso(data.DeletedAt, data.UpdatedAt);
            if (remoteTotpTombFiles.TryGetValue(id, out var existingFile))
            {
                if (totpTombstones.TryGetValue(id, out var knownAt) && knownAt >= at)
                {
                    await transport.DeleteAsync($"totp-tombstones/{f.Name}", ct);
                    continue;
                }
                await transport.DeleteAsync($"totp-tombstones/{existingFile}", ct);
            }
            remoteTotpTombFiles[id] = f.Name;
            if (f.Etag.Length > 0) remoteTotpTombEtags[id] = f.Etag;
            if (data.DeletedTitle.Length > 0) totpTombstoneTitles[id] = data.DeletedTitle;
            if (!totpTombstones.TryGetValue(id, out var known) || at > known)
                totpTombstones[id] = at;
        }
        var remoteTotpTombIds = new HashSet<string>(remoteTotpTombFiles.Keys);

        var explicitTotpUploads = new HashSet<string>(state.PendingTotpUploads.Keys);
        foreach (var r in totps)
            if (!state.TotpHashes.ContainsKey(r.Id) && !state.PendingTotpUploads.ContainsKey(r.Id))
                state.PendingTotpUploads[r.Id] = Iso(DateTimeOffset.UtcNow);
        foreach (var id in state.PendingTotpUploads.Keys.ToList())
            if (!totpById.ContainsKey(id)) state.PendingTotpUploads.Remove(id);
        // Notice local TOTP deletions up front (offline queue).
        foreach (var id in state.TotpHashes.Keys.Concat(state.PendingTotpDeletions.Keys).ToList())
            if (!totpById.ContainsKey(id) && !state.PendingTotpDeletions.ContainsKey(id))
                state.PendingTotpDeletions[id] = Iso(DateTimeOffset.UtcNow);

        var finalTotpHashes = new Dictionary<string, string>();
        var finalTotpEtags = new Dictionary<string, string>();
        var finalTotpFiles = new Dictionary<string, string>();
        var finalTotpTombstones = new Dictionary<string, DateTimeOffset>(totpTombstones);

        string DesiredTotpFileName(TotpRecord record)
        {
            var desired = TotpFileName(record, totps);
            bool clash = remoteTotpFiles.Any(kv => kv.Key != record.Id
                    && string.Equals(kv.Value, desired, StringComparison.OrdinalIgnoreCase))
                || skippedTotpFileNames.Contains(desired);
            return clash ? $"{SanitizeFileTitle(record.Name)} ({ShortId(record.Id)}).mvlt" : desired;
        }

        Task UploadTotpRecord(TotpRecord record)
        {
            var desired = DesiredTotpFileName(record);
            remoteTotpFiles.TryGetValue(record.Id, out var old);
            var snapshot = CloneTotpRecord(record);
            var id = record.Id;
            totpUploaded++;
            remoteTotpFiles[id] = desired;
            remoteTotpEtags.Remove(id);
            remoteTotpCache[id] = CloneTotpRecord(record);
            finalTotpHashes[id] = TotpHash(record);
            finalTotpFiles[id] = desired;
            QueueUpload($"totp:{id}", async () =>
            {
                var etag = await transport.UploadAsync($"totp/{desired}",
                    EncryptTotpFile(snapshot, password), ct);
                if (old != null && old != desired)
                    await transport.DeleteAsync($"totp/{old}", ct);
                return etag;
            }, etag =>
            {
                if (etag.Length > 0)
                { remoteTotpEtags[id] = etag; finalTotpEtags[id] = etag; }
            });
            return Task.CompletedTask;
        }

        async Task DeleteRemoteTotpRecord(string id)
        {
            CancelQueuedUpload($"totp:{id}");
            if (remoteTotpFiles.TryGetValue(id, out var file))
                await TrashTotpFile(file, id);
            remoteTotpFiles.Remove(id);
            remoteTotpEtags.Remove(id);
            remoteTotpCache.Remove(id);
        }

        Task UploadTotpTombstone(string id, DateTimeOffset at, string name)
        {
            var desired = TombstoneFileName(id, name, remoteTotpTombFiles);
            remoteTotpTombFiles.TryGetValue(id, out var old);
            remoteTotpTombFiles[id] = desired;
            remoteTotpTombEtags.Remove(id);
            remoteTotpTombIds.Add(id);
            if (name.Length > 0) totpTombstoneTitles[id] = name;
            finalTotpTombstones[id] = at;
            QueueUpload($"totptomb:{id}", async () =>
            {
                var etag = await transport.UploadAsync($"totp-tombstones/{desired}",
                    EncryptTotpTombstoneFile(id, at, password, name), ct);
                if (old != null && old != desired)
                    await transport.DeleteAsync($"totp-tombstones/{old}", ct);
                return etag;
            }, etag => { if (etag.Length > 0) remoteTotpTombEtags[id] = etag; });
            return Task.CompletedTask;
        }

        async Task DeleteRemoteTotpTombstone(string id)
        {
            CancelQueuedUpload($"totptomb:{id}");
            if (remoteTotpTombFiles.TryGetValue(id, out var file))
                await transport.DeleteAsync($"totp-tombstones/{file}", ct);
            remoteTotpTombFiles.Remove(id);
            remoteTotpTombEtags.Remove(id);
            remoteTotpTombIds.Remove(id);
            totpTombstoneTitles.Remove(id);
            finalTotpTombstones.Remove(id);
        }

        void KeepRemoteTotp(TotpRecord record)
        {
            finalTotpHashes[record.Id] = TotpHash(record);
            if (remoteTotpEtags.TryGetValue(record.Id, out var et) && et.Length > 0)
                finalTotpEtags[record.Id] = et;
            if (remoteTotpFiles.TryGetValue(record.Id, out var fn))
                finalTotpFiles[record.Id] = fn;
        }

        // Lazy body fetch for an etag-skipped TOTP record, only when a
        // decision truly needs it (pending deletion vs remote edit,
        // tombstone race, or no local copy).
        async Task<TotpRecord?> DownloadRemoteTotp(string id)
        {
            if (remoteTotpCache.TryGetValue(id, out var cached)) return cached;
            if (!remoteTotpFiles.TryGetValue(id, out var file)) return null;
            var bytes = await transport.DownloadAsync($"totp/{file}", ct);
            if (bytes == null) return null;
            var data = VaultCrypto.DecryptVault(bytes, password);
            if (data.Totps.Count == 0) return null;
            var record = CloneTotpRecord(data.Totps[0]);
            remoteTotpCache[id] = record;
            return record;
        }

        string TotpNameHintFor(string id, TotpRecord? remote)
        {
            if (remote != null && remote.Name.Length > 0) return remote.Name;
            if (totpTombstoneTitles.TryGetValue(id, out var t) && t.Length > 0) return t;
            if (state.TotpFiles.TryGetValue(id, out var file)
                && file.EndsWith(".mvlt", StringComparison.OrdinalIgnoreCase))
            {
                var baseName = file[..^5];
                if (baseName != id) return baseName;
            }
            return "";
        }

        var pendingTotpEditIds = new HashSet<string>();
        var totpIds = totpById.Keys.Concat(remoteTotpFiles.Keys)
            .Concat(totpTombstones.Keys).Concat(state.TotpHashes.Keys)
            .Concat(state.PendingTotpDeletions.Keys).Distinct().ToList();
        foreach (var id in totpIds)
        {
            if (skippedTotpIds.Contains(id))
            {
                // Foreign/corrupt remote copy: leave both sides alone,
                // keeping the old synced hash (see entry branch).
                if (totpById.ContainsKey(id))
                {
                    if (state.TotpHashes.TryGetValue(id, out var oldHash))
                        finalTotpHashes[id] = oldHash;
                    if (state.TotpEtags.TryGetValue(id, out var oldEt)
                        && oldEt.Length > 0)
                        finalTotpEtags[id] = oldEt;
                    if (state.TotpFiles.TryGetValue(id, out var oldFile))
                        finalTotpFiles[id] = oldFile;
                }
                continue;
            }
            totpById.TryGetValue(id, out var local);
            remoteTotpCache.TryGetValue(id, out var remote);
            bool hasRemote = remoteTotpFiles.ContainsKey(id);
            bool etagSkipped = hasRemote && remote == null;

            if (local == null && state.PendingTotpDeletions.TryGetValue(id, out var pendingIso))
            {
                if (etagSkipped) remote = await DownloadRemoteTotp(id);
                var deletedAt = ParseIso(pendingIso, DateTimeOffset.UtcNow);
                if (remote != null && remote.UpdatedAt > deletedAt)
                {
                    // Remote edit is newer than the deletion: restore it.
                    totps.Add(remote); totpById[id] = remote;
                    totpDownloaded++;
                    KeepRemoteTotp(remote);
                    await DeleteRemoteTotpTombstone(id);
                }
                else
                {
                    bool alreadyPropagated = !hasRemote && remoteTotpTombIds.Contains(id)
                        && totpTombstones.TryGetValue(id, out var td0) && td0 >= deletedAt;
                    if (!alreadyPropagated)
                    {
                        var tombAt = totpTombstones.TryGetValue(id, out var td1) && td1 > deletedAt
                            ? td1 : deletedAt;
                        await UploadTotpTombstone(id, tombAt, TotpNameHintFor(id, remote));
                        if (hasRemote)
                            await DeleteRemoteTotpRecord(id);
                        totpDeleted++;
                    }
                }
                ClearAfterUpload($"totptomb:{id}",
                    () => state.PendingTotpDeletions.Remove(id));
                continue;
            }

            if (local != null)
            {
                // Edited record in an automatic round: 待同步, manual
                // sync uploads it (same rule as entries).
                if (!uploadEdits && !explicitTotpUploads.Contains(id)
                    && state.TotpHashes.TryGetValue(id, out var syncedTotpHash)
                    && TotpHash(local) != syncedTotpHash
                    && !(totpTombstones.TryGetValue(id, out var tdPend)
                         && tdPend >= local.UpdatedAt))
                {
                    pendingTotpEditIds.Add(id);
                    finalTotpHashes[id] = syncedTotpHash;
                    if (remoteTotpEtags.TryGetValue(id, out var ret) && ret.Length > 0)
                        finalTotpEtags[id] = ret;
                    else if (state.TotpEtags.TryGetValue(id, out var set2)
                             && set2.Length > 0)
                        finalTotpEtags[id] = set2;
                    if (remoteTotpFiles.TryGetValue(id, out var rf))
                        finalTotpFiles[id] = rf;
                    else if (state.TotpFiles.TryGetValue(id, out var sf))
                        finalTotpFiles[id] = sf;
                    continue;
                }
                if (totpTombstones.TryGetValue(id, out var td))
                {
                    if (etagSkipped && !explicitTotpUploads.Contains(id)
                        && td >= local.UpdatedAt)
                        remote = await DownloadRemoteTotp(id);
                    bool remoteBeatsTomb = remote != null && remote.UpdatedAt > td;
                    if (explicitTotpUploads.Contains(id))
                    {
                        await DeleteRemoteTotpTombstone(id); // explicit re-import resurrects
                    }
                    else if (td >= local.UpdatedAt && !remoteBeatsTomb)
                    {
                        totps.Remove(local); totpById.Remove(id);
                        if (hasRemote)
                            await DeleteRemoteTotpRecord(id);
                        finalTotpTombstones[id] = td;
                        totpDeleted++;
                        continue;
                    }
                    else await DeleteRemoteTotpTombstone(id); // local/remote edit wins
                }

                if (!hasRemote)
                {
                    await UploadTotpRecord(local);
                    continue;
                }
                if (remote == null)
                {
                    // Etag proves the remote record is exactly the last
                    // synced version: unchanged local keeps it, edited
                    // local uploads over it. No download/decrypt needed.
                    if (state.TotpHashes.TryGetValue(id, out var syncedHash)
                        && TotpHash(local) == syncedHash)
                        KeepRemoteTotp(local);
                    else await UploadTotpRecord(local);
                    continue;
                }
                var localHash = TotpHash(local);
                var remoteHash = TotpHash(remote!);
                if (localHash == remoteHash)
                {
                    KeepRemoteTotp(local);
                    continue;
                }
                bool localChanged = !state.TotpHashes.TryGetValue(id, out var stateHash)
                                    || localHash != stateHash;
                bool remoteChanged = !state.TotpHashes.TryGetValue(id, out stateHash)
                                     || remoteHash != stateHash;
                if (localChanged && !remoteChanged)
                {
                    await UploadTotpRecord(local);
                }
                else if (remoteChanged && !localChanged)
                {
                    totps[totps.FindIndex(r => r.Id == id)] = remote!;
                    totpById[id] = remote!;
                    totpDownloaded++;
                    KeepRemoteTotp(remote!);
                }
                else if (local.UpdatedAt >= remote!.UpdatedAt)
                {
                    await UploadTotpRecord(local); // both changed: newer wins
                }
                else
                {
                    totps[totps.FindIndex(r => r.Id == id)] = remote;
                    totpById[id] = remote;
                    totpDownloaded++;
                    KeepRemoteTotp(remote);
                }
                continue;
            }

            // Only remote (or only a tombstone).
            if (hasRemote)
            {
                remote ??= await DownloadRemoteTotp(id);
                if (remote == null) continue;
                if (totpTombstones.TryGetValue(id, out var td) && td >= remote!.UpdatedAt)
                {
                    await DeleteRemoteTotpRecord(id);
                    finalTotpTombstones[id] = td;
                    totpDeleted++;
                    continue;
                }
                if (totpTombstones.ContainsKey(id))
                    await DeleteRemoteTotpTombstone(id);
                totps.Add(remote!); totpById[id] = remote!;
                totpDownloaded++;
                KeepRemoteTotp(remote!);
            }
        }

        await FlushUploads(); // TOTP files must exist before renames

        // TOTP rename pass: renamed records rename remotely, duplicate
        // name suffixes settle (same as entries).
        foreach (var record in totps.ToList())
        {
            if (pendingTotpEditIds.Contains(record.Id)) continue;
            if (!remoteTotpFiles.TryGetValue(record.Id, out var cur)) continue;
            var desired = DesiredTotpFileName(record);
            if (cur == desired) { finalTotpFiles[record.Id] = cur; continue; }
            try
            {
                await transport.MoveAsync($"totp/{cur}", $"totp/{desired}", ct);
                remoteTotpFiles[record.Id] = desired;
                finalTotpFiles[record.Id] = desired;
                totpRenamed++;
            }
            catch
            {
                await UploadTotpRecord(record); // uploads to desired, deletes old
                totpRenamed++;
            }
        }
        foreach (var (tid, cur) in remoteTotpTombFiles.ToList())
        {
            if (totpById.ContainsKey(tid)) continue;
            if (!totpTombstoneTitles.TryGetValue(tid, out var title) || title.Length == 0) continue;
            var desired = TombstoneFileName(tid, title, remoteTotpTombFiles);
            if (desired == cur) continue;
            try
            {
                await transport.MoveAsync($"totp-tombstones/{cur}", $"totp-tombstones/{desired}", ct);
                remoteTotpTombFiles[tid] = desired;
                totpRenamed++;
            }
            catch { /* next sync retries */ }
        }

        await FlushUploads(); // rename fallbacks + post-migration uploads

        bool migratedNow = false;
        if (migrationPending)
        {
            // All entry files are up: retire the legacy file as a backup.
            // A failed rename keeps the legacy file and is not an error.
            try
            {
                await transport.MoveAsync(legacyName,
                    $"vault-legacy-backup-{DateTime.Now:yyyyMMdd-HHmmss}.mvlt", ct);
            }
            catch { /* legacy file kept */ }
            migratedNow = true;
        }

        // Whole-vault cloud backup, at most once a day (Malan's
        // policy, 2.4.8): per-entry files above already updated with
        // this sync (old versions in trash/); the extra whole-vault
        // snapshot in backup/ is only refreshed when the last one is
        // at least a day old (or none exists yet), keeping the newest
        // CloudBackupKeep. It is a plain whole-vault file (no sync
        // config), restorable via decode/import. A round that does
        // not owe a backup skips listing backup/ entirely. Backup
        // failure never fails the sync itself, and does not advance
        // LastCloudBackupAt, so the next round retries it.
        var backupNote = "";
        try
        {
            bool changed = uploaded > 0 || downloaded > 0 || deleted > 0
                || conflicts > 0 || renamed > 0 || migratedNow
                || totpUploaded > 0 || totpDownloaded > 0 || totpDeleted > 0
                || totpRenamed > 0 || preMigration.Changed || postMigration.Changed;
            var backupNow = DateTimeOffset.Now;
            bool backupDue = CloudBackupDue(state.LastCloudBackupAt, backupNow);
            if (!backupDue && state.CloudBackupKnown)
            {
                if (changed) backupNote = "、整库备份一天一次，未到时间跳过";
            }
            else
            {
                var existingBackups = (await transport.ListAsync("backup", ct))
                    .Where(f => f.Name.StartsWith("vault-backup-")
                        && f.Name.EndsWith(".mvlt", StringComparison.OrdinalIgnoreCase))
                    .Select(f => f.Name).ToList();
                if (state.LastCloudBackupAt == null && existingBackups.Count > 0)
                {
                    // Upgrade from a version without the timestamp:
                    // infer it once from the newest backup file name.
                    state.LastCloudBackupAt = existingBackups
                        .Select(BackupTimeFromName)
                        .Where(t => t != null).Max();
                    backupDue = CloudBackupDue(state.LastCloudBackupAt, backupNow);
                }
                if (existingBackups.Count > 0) state.CloudBackupKnown = true;
                if (backupDue || existingBackups.Count == 0)
                {
                    if (entries.Count > 0 || totps.Count > 0)
                    {
                        var snapshot = new VaultData
                        {
                            Kind = "",
                            Entries = entries.Select(CloneEntry).ToList(),
                            Totps = totps.Select(CloneTotpRecord).ToList(),
                            Categories = new List<string>(localData.Categories ?? new()),
                            Nextcloud = new NextcloudConfig(),
                            UpdatedAt = DateTimeOffset.UtcNow
                        };
                        var name = $"vault-backup-{backupNow:yyyyMMdd-HHmmss}.mvlt";
                        var snapshotBytes = await Task.Run(
                            () => VaultCrypto.EncryptVault(snapshot, password), ct);
                        await transport.UploadAsync($"backup/{name}", snapshotBytes, ct);
                        if (!existingBackups.Contains(name)) existingBackups.Add(name);
                        backupNote = $"、云端备份已更新（保留最近 {CloudBackupKeep} 份）";
                    }
                    existingBackups.Sort((x, y) => string.CompareOrdinal(y, x));
                    var prune = existingBackups.Skip(CloudBackupKeep).ToList();
                    if (prune.Count > 0)
                        await MapParallel(prune, async old =>
                        {
                            await transport.DeleteAsync($"backup/{old}", ct);
                            return true;
                        }, ct);
                    state.CloudBackupKnown = true;
                    state.LastCloudBackupAt = backupNow;
                }
                else if (changed)
                    backupNote = "、整库备份一天一次，未到时间跳过";
            }
        }
        catch (Exception backupFailed)
        {
            backupNote = $"、云端备份失败：{backupFailed.Message}";
        }

        // Success: commit the new state.
        state.EntryHashes = finalHashes;
        state.EntryEtags = finalEtags;
        // Everything local is now on the cloud, except entries whose
        // remote copy was skipped as undecodable: keep those queued.
        foreach (var id in state.PendingUploads.Keys.ToList())
            if (!skippedIds.Contains(id)) state.PendingUploads.Remove(id);
        state.EntryFiles = finalFiles;
        state.TombstoneFiles = remoteTombFiles
            .Where(kv => !byId.ContainsKey(kv.Key))
            .ToDictionary(kv => kv.Key, kv => kv.Value);
        state.TombstoneEtags = remoteTombEtags
            .Where(kv => state.TombstoneFiles.ContainsKey(kv.Key))
            .ToDictionary(kv => kv.Key, kv => kv.Value);
        state.TombstoneTitles = tombstoneTitles
            .Where(kv => state.TombstoneFiles.ContainsKey(kv.Key))
            .ToDictionary(kv => kv.Key, kv => kv.Value);
        state.KnownTombstones = finalTombstones.ToDictionary(
            kv => kv.Key, kv => Iso(kv.Value));
        state.TotpHashes = finalTotpHashes;
        state.TotpEtags = finalTotpEtags;
        state.TotpFiles = finalTotpFiles;
        state.TotpTombstoneFiles = remoteTotpTombFiles
            .Where(kv => !totpById.ContainsKey(kv.Key))
            .ToDictionary(kv => kv.Key, kv => kv.Value);
        state.TotpTombstoneEtags = remoteTotpTombEtags
            .Where(kv => state.TotpTombstoneFiles.ContainsKey(kv.Key))
            .ToDictionary(kv => kv.Key, kv => kv.Value);
        state.TotpTombstoneTitles = totpTombstoneTitles
            .Where(kv => state.TotpTombstoneFiles.ContainsKey(kv.Key))
            .ToDictionary(kv => kv.Key, kv => kv.Value);
        state.KnownTotpTombstones = finalTotpTombstones.ToDictionary(
            kv => kv.Key, kv => Iso(kv.Value));
        // Everything local is on the cloud now, except records whose
        // remote copy was skipped as undecodable: keep those queued.
        foreach (var id in state.PendingTotpUploads.Keys.ToList())
            if (!skippedTotpIds.Contains(id)) state.PendingTotpUploads.Remove(id);
        state.Migrated = true;
        state.MigrationInProgress = false;
        bool totpChanged = totpUploaded > 0 || totpDownloaded > 0
            || totpDeleted > 0 || totpRenamed > 0;
        var message = $"已同步：上传 {uploaded}、下载 {downloaded}、删除 {deleted}、冲突 {conflicts}"
            + (renamed > 0 ? $"、改名 {renamed}" : "")
            + (totpChanged
                ? $"、TOTP 上传 {totpUploaded}、下载 {totpDownloaded}、删除 {totpDeleted}"
                  + (totpRenamed > 0 ? $"、改名 {totpRenamed}" : "")
                : "")
            + (deleted > 0 || totpDeleted > 0 ? "（云端文件已移入 trash 保留）" : "")
            + backupNote
            + (pendingEditIds.Count + pendingTotpEditIds.Count > 0
                ? $"、{pendingEditIds.Count + pendingTotpEditIds.Count} 条修改待手动同步"
                : "")
            + (skippedFiles.Count > 0
                ? $"、跳过 {skippedFiles.Count} 个无法解码的云端文件（{skippedFiles[0]}，主密码可能不同或文件损坏，未覆盖它）"
                : "")
            + (migratedNow ? "（已迁移为条目级同步，旧保险库文件已改名备份）" : "");
        state.LastSyncAt = DateTimeOffset.UtcNow;
        state.LastStatus = message;

        var resultData = new VaultData
        {
            Version = localData.Version,
            Entries = entries,
            Totps = totps,
            Categories = new List<string>(localData.Categories ?? new()),
            Nextcloud = CloneConfig(localData.Nextcloud),
            UpdatedAt = DateTimeOffset.UtcNow,
            Kind = "",
            DeletedId = "",
            DeletedAt = ""
        };
        return new EntrySyncResult(resultData, uploaded, downloaded, deleted, conflicts,
            migratedNow, message, totpUploaded, totpDownloaded, totpDeleted);
    }

    private static string NormalizeEtag(string etag)
    {
        var e = etag.Trim();
        if (e.StartsWith("W/", StringComparison.OrdinalIgnoreCase)) e = e[2..].Trim();
        return e.Trim('"');
    }

    private sealed class WebDavEntryTransport : IEntryTransport
    {
        private readonly WebDavSync _owner;
        private readonly NextcloudConfig _cfg;
        // EnsureDir used to MKCOL every path segment on every call,
        // and UploadAsync ensured its parent again, so one sync paid
        // 2 extra MKCOL per uploaded file. Segments are now created
        // once (see WebDavSync.EnsuredDirs); concurrent callers share
        // the same in-flight MKCOL, failures are evicted for retry.
        public WebDavEntryTransport(WebDavSync owner, NextcloudConfig cfg)
        { _owner = owner; _cfg = cfg; }

        // Base directory = RemotePath minus its file name. Never
        // empty: an empty base would put entries/backup/... at the
        // DAV root. NormalizeRemotePath already guarantees a file
        // name; this guards the splice itself regardless.
        private string[] BaseParts()
        {
            var parts = RemoteParts(_cfg);
            return parts.Length > 1 ? parts[..^1] : new[] { "SevenfVault" };
        }

        private string Url(string relPath)
        {
            var parts = BaseParts().Concat(
                relPath.Split('/').Select(x => x.Trim()).Where(x => x.Length > 0)).ToArray();
            var root = BuildDavRoot(_cfg);
            return parts.Length == 0 ? root
                : root + "/" + string.Join("/", parts.Select(Uri.EscapeDataString));
        }

        public async Task EnsureDirAsync(string dir, CancellationToken ct = default)
        {
            var parts = BaseParts().Concat(
                dir.Split('/').Select(x => x.Trim()).Where(x => x.Length > 0)).ToArray();
            var acc = BuildDavRoot(_cfg);
            foreach (var part in parts)
            {
                acc += "/" + Uri.EscapeDataString(part);
                var url = acc;
                var lazy = _owner.EnsuredDirs.GetOrAdd(url, _ => new Lazy<Task>(
                    () => MkcolAsync(url, ct)));
                try { await lazy.Value; }
                catch
                {
                    _owner.EnsuredDirs.TryRemove(
                        new KeyValuePair<string, Lazy<Task>>(url, lazy));
                    throw;
                }
            }
        }

        private async Task MkcolAsync(string url, CancellationToken ct)
        {
            using var resp = await _owner.SendWithGatewayRetryAsync(
                () => _owner.Req(_cfg, new HttpMethod("MKCOL"), url), ct);
            if (resp.IsSuccessStatusCode || resp.StatusCode == HttpStatusCode.MethodNotAllowed)
                return; // created, or already exists
            if (resp.StatusCode == HttpStatusCode.NotFound)
                throw new InvalidOperationException(
                    $"Nextcloud 建目录失败（HTTP 404），路径 {DisplayPath(url)}：" +
                    "用户名须填 Nextcloud 登录名/用户ID（不是邮箱或显示名），并确认服务器地址正确");
            throw HttpError("建目录", resp.StatusCode, url);
        }

        public async Task<List<RemoteFile>> ListAsync(string dir, CancellationToken ct = default)
        {
            var url = Url(dir);
            using var resp = await _owner.SendWithGatewayRetryAsync(() =>
            {
                var req = _owner.Req(_cfg, new HttpMethod("PROPFIND"), url);
                req.Headers.Add("Depth", "1");
                req.Content = new StringContent(
                    "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                    "<d:propfind xmlns:d=\"DAV:\"><d:prop><d:getetag/><d:resourcetype/></d:prop></d:propfind>",
                    Encoding.UTF8, "application/xml");
                return req;
            }, ct);
            if (resp.StatusCode == HttpStatusCode.NotFound) return new List<RemoteFile>();
            if (!resp.IsSuccessStatusCode) throw HttpError("列目录", resp.StatusCode, url);
            var xml = await resp.Content.ReadAsStringAsync(ct);
            var files = new List<RemoteFile>();
            XDocument doc;
            try { doc = XDocument.Parse(xml); }
            catch { throw new InvalidOperationException("Nextcloud 目录列表解析失败"); }
            XNamespace dav = "DAV:";
            foreach (var r in doc.Descendants(dav + "response"))
            {
                if (r.Descendants(dav + "collection").Any()) continue; // the dir itself / subdirs
                var href = r.Element(dav + "href")?.Value ?? "";
                var name = Uri.UnescapeDataString(href.TrimEnd('/').Split('/').LastOrDefault() ?? "");
                if (name.Length == 0) continue;
                var etag = r.Descendants(dav + "getetag").FirstOrDefault()?.Value ?? "";
                files.Add(new RemoteFile(name, NormalizeEtag(etag)));
            }
            return files;
        }

        public async Task<byte[]?> DownloadAsync(string relPath, CancellationToken ct = default)
        {
            var url = Url(relPath);
            using var resp = await _owner.SendWithGatewayRetryAsync(
                () => _owner.Req(_cfg, HttpMethod.Get, url), ct);
            if (resp.StatusCode == HttpStatusCode.NotFound) return null;
            if (!resp.IsSuccessStatusCode) throw HttpError("下载", resp.StatusCode, url);
            return await resp.Content.ReadAsByteArrayAsync(ct);
        }

        public async Task<string> UploadAsync(string relPath, byte[] bytes, CancellationToken ct = default)
        {
            var url = Url(relPath);
            var dir = relPath.Contains('/') ? relPath[..relPath.LastIndexOf('/')] : "";
            await EnsureDirAsync(dir, ct);
            for (var attempt = 0; ; attempt++)
            {
                using var resp = await _owner.SendWithGatewayRetryAsync(() =>
                {
                    var req = _owner.Req(_cfg, HttpMethod.Put, url);
                    req.Content = new ByteArrayContent(bytes);
                    req.Content.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
                    return req;
                }, ct);
                if ((resp.StatusCode is HttpStatusCode.NotFound or HttpStatusCode.Conflict) && attempt == 0)
                {
                    // Parent removed meanwhile: evict the ensured-dir
                    // cache for this chain, recreate once, retry.
                    var acc = BuildDavRoot(_cfg);
                    foreach (var part in BaseParts().Concat(
                        dir.Split('/').Select(x => x.Trim()).Where(x => x.Length > 0)))
                    {
                        acc += "/" + Uri.EscapeDataString(part);
                        _owner.EnsuredDirs.TryRemove(acc, out _);
                    }
                    await EnsureDirAsync(dir, ct);
                    continue;
                }
                if (!resp.IsSuccessStatusCode) throw HttpError("上传", resp.StatusCode, url);
                return NormalizeEtag(resp.Headers.ETag?.Tag ?? "");
            }
        }

        public async Task DeleteAsync(string relPath, CancellationToken ct = default)
        {
            var url = Url(relPath);
            using var resp = await _owner.SendWithGatewayRetryAsync(
                () => _owner.Req(_cfg, HttpMethod.Delete, url), ct);
            if (resp.IsSuccessStatusCode || resp.StatusCode == HttpStatusCode.NotFound) return;
            throw HttpError("删除", resp.StatusCode, url);
        }

        public async Task MoveAsync(string fromRelPath, string toRelPath, CancellationToken ct = default)
        {
            var url = Url(fromRelPath);
            using var resp = await _owner.SendWithGatewayRetryAsync(() =>
            {
                var req = _owner.Req(_cfg, new HttpMethod("MOVE"), url);
                req.Headers.Add("Destination", Url(toRelPath));
                req.Headers.Add("Overwrite", "F");
                return req;
            }, ct);
            if (!resp.IsSuccessStatusCode) throw HttpError("改名", resp.StatusCode, url);
        }
    }
}

// ================= Weekly email backup (2.4.21) =================
//
// Literate specification. The problem: once a week, mail the newest
// encrypted whole-vault backup from SevenfVault/backup/ to one or
// more addresses the user specified, so a copy exists outside both
// the PC and the Nextcloud server.
//
// Invariants (each is tested in windows/Tests):
//  I1. Nothing is sent unless the feature is enabled, the config is
//      valid, at least one valid recipient exists, and a backup
//      file exists. Any doubt -> send nothing.
//  I2. LastSentAt advances if and only if the SMTP send succeeded.
//      A failure therefore retries on the next check, never loses
//      a week silently, and never double-sends after success.
//  I3. "Latest" means the greatest vault-backup-yyyyMMdd-HHmmss
//      timestamp in the file name (the name is the clock the backup
//      itself wrote; server mtimes can be rewritten by moves).
//  I4. The attachment is the encrypted .mvlt exactly as stored;
//      no password, plaintext, or master password ever enters the
//      mail. The body says so, so a recipient is not alarmed.
//  I5. SMTP credentials live only on this PC (settings.json), the
//      password DPAPI-protected for the current Windows user; they
//      are never synced to Nextcloud or Android.

/// Local-only SMTP settings for the weekly backup mail (2.4.21).
public sealed class EmailBackupConfig
{
    public bool Enabled { get; set; }
    public string SmtpHost { get; set; } = "";
    public int SmtpPort { get; set; } = 587;
    public bool UseTls { get; set; } = true;
    public string Username { get; set; } = "";
    /// DPAPI-protected (base64), never plaintext; "" = none set.
    public string PasswordProtected { get; set; } = "";
    public string From { get; set; } = "";
    /// One or more recipients, separated by comma/semicolon/space.
    public string Recipients { get; set; } = "";

    public void Normalize()
    {
        SmtpHost = (SmtpHost ?? "").Trim();
        Username = (Username ?? "").Trim();
        PasswordProtected ??= "";
        From = (From ?? "").Trim();
        Recipients ??= "";
        if (SmtpPort < 1 || SmtpPort > 65535) SmtpPort = 587;
    }
}

/// Windows DPAPI (CryptProtectData, current user) for the SMTP
/// password at rest. On non-Windows there is no DPAPI, so we refuse
/// rather than fall back to plaintext (invariant I5).
public static class SecretProtector
{
    [System.Runtime.InteropServices.StructLayout(
        System.Runtime.InteropServices.LayoutKind.Sequential)]
    private struct DataBlob
    {
        public int cbData;
        public IntPtr pbData;
    }

    [System.Runtime.InteropServices.DllImport("crypt32.dll", SetLastError = true)]
    private static extern bool CryptProtectData(ref DataBlob pDataIn,
        string? szDataDescr, IntPtr pOptionalEntropy, IntPtr pvReserved,
        IntPtr pPromptStruct, int dwFlags, ref DataBlob pDataOut);

    [System.Runtime.InteropServices.DllImport("crypt32.dll", SetLastError = true)]
    private static extern bool CryptUnprotectData(ref DataBlob pDataIn,
        IntPtr ppszDataDescr, IntPtr pOptionalEntropy, IntPtr pvReserved,
        IntPtr pPromptStruct, int dwFlags, ref DataBlob pDataOut);

    [System.Runtime.InteropServices.DllImport("kernel32.dll")]
    private static extern IntPtr LocalFree(IntPtr hMem);

    private const int CryptProtectUiForbidden = 0x1;

    public static string Protect(string plain)
    {
        if (string.IsNullOrEmpty(plain)) return "";
        if (!OperatingSystem.IsWindows())
            throw new PlatformNotSupportedException("DPAPI 仅 Windows 可用");
        return Convert.ToBase64String(Transform(
            Encoding.UTF8.GetBytes(plain), protect: true));
    }

    public static string Unprotect(string protectedBase64)
    {
        if (string.IsNullOrEmpty(protectedBase64)) return "";
        if (!OperatingSystem.IsWindows())
            throw new PlatformNotSupportedException("DPAPI 仅 Windows 可用");
        return Encoding.UTF8.GetString(Transform(
            Convert.FromBase64String(protectedBase64), protect: false));
    }

    private static byte[] Transform(byte[] input, bool protect)
    {
        var inBlob = new DataBlob { cbData = input.Length };
        inBlob.pbData = System.Runtime.InteropServices.Marshal.AllocHGlobal(input.Length);
        var outBlob = new DataBlob();
        try
        {
            System.Runtime.InteropServices.Marshal.Copy(input, 0, inBlob.pbData, input.Length);
            bool ok = protect
                ? CryptProtectData(ref inBlob, "SevenfVault SMTP", IntPtr.Zero,
                    IntPtr.Zero, IntPtr.Zero, CryptProtectUiForbidden, ref outBlob)
                : CryptUnprotectData(ref inBlob, IntPtr.Zero, IntPtr.Zero,
                    IntPtr.Zero, IntPtr.Zero, CryptProtectUiForbidden, ref outBlob);
            if (!ok) throw new InvalidOperationException(
                $"DPAPI {(protect ? "加密" : "解密")}失败");
            var output = new byte[outBlob.cbData];
            System.Runtime.InteropServices.Marshal.Copy(outBlob.pbData, output, 0, output.Length);
            return output;
        }
        finally
        {
            System.Runtime.InteropServices.Marshal.FreeHGlobal(inBlob.pbData);
            if (outBlob.pbData != IntPtr.Zero) LocalFree(outBlob.pbData);
        }
    }
}

public sealed record EmailBackupResult(
    string Outcome, string Message, DateTimeOffset? LastSentAt);

public static class EmailBackup
{
    public static readonly TimeSpan Interval = TimeSpan.FromDays(7);

    /// Due iff never sent, or a full week has passed, or the clock
    /// moved implausibly backwards (same policy as CloudBackupDue).
    public static bool IsDue(DateTimeOffset? lastSent, DateTimeOffset now)
        => lastSent == null
           || now - lastSent.Value >= Interval
           || lastSent.Value - now > Interval;

    /// Parse and validate recipients: split on , ; and whitespace,
    /// deduplicate case-insensitively, keep first-seen order.
    /// Returns null (and sets error) if any token is not a bare
    /// email address -- a typo must stop the send (I1), not
    /// silently mail a subset.
    public static List<string>? ParseRecipients(string? text, out string error)
    {
        error = "";
        var result = new List<string>();
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var token in (text ?? "").Split(
                     new[] { ',', ';', ' ', '\t', '\r', '\n' },
                     StringSplitOptions.RemoveEmptyEntries))
        {
            if (!IsValidEmail(token))
            { error = $"收件人邮箱无效：{token}"; return null; }
            if (seen.Add(token)) result.Add(token);
        }
        if (result.Count == 0) error = "未填写收件人邮箱";
        return result.Count == 0 ? null : result;
    }

    public static bool IsValidEmail(string? s)
    {
        if (string.IsNullOrWhiteSpace(s)) return false;
        var t = s.Trim();
        try
        {
            var addr = new System.Net.Mail.MailAddress(t);
            // Bare address only: no display name, exactly one '@'
            // with non-empty sides and a dot in the domain.
            return addr.Address == t
                   && t.Count(c => c == '@') == 1
                   && t.Split('@')[1].Contains('.');
        }
        catch { return false; }
    }

    /// Whole-config validation; "" means valid.
    public static string Validate(EmailBackupConfig cfg)
    {
        cfg.Normalize();
        if (cfg.SmtpHost.Length == 0 || cfg.SmtpHost.Any(char.IsWhiteSpace))
            return "SMTP 服务器地址无效";
        if (!IsValidEmail(cfg.From)) return "发件人邮箱无效";
        ParseRecipients(cfg.Recipients, out var err);
        return err;
    }

    /// Latest backup by the timestamp in its name (I3); names that
    /// are not vault-backup-*.mvlt with a parseable stamp are ignored.
    public static string? SelectLatestBackupName(IEnumerable<string> names)
    {
        string? best = null;
        DateTimeOffset bestTime = DateTimeOffset.MinValue;
        foreach (var name in names)
        {
            var t = WebDavSync.BackupTimeFromName(name);
            if (t == null) continue;
            if (best == null || t.Value > bestTime
                || (t.Value == bestTime
                    && string.CompareOrdinal(name, best) > 0))
            { best = name; bestTime = t.Value; }
        }
        return best;
    }

    /// Latest by modification time (local-folder variant of I3).
    public static string? SelectLatestByMtime(
        IEnumerable<(string Name, DateTimeOffset Modified)> files)
    {
        string? best = null;
        var bestTime = DateTimeOffset.MinValue;
        foreach (var (name, modified) in files)
            if (best == null || modified > bestTime
                || (modified == bestTime
                    && string.CompareOrdinal(name, best) > 0))
            { best = name; bestTime = modified; }
        return best;
    }

    public static System.Net.Mail.MailMessage BuildMessage(
        EmailBackupConfig cfg, IReadOnlyList<string> recipients,
        string fileName, byte[] bytes)
    {
        var msg = new System.Net.Mail.MailMessage
        {
            From = new System.Net.Mail.MailAddress(cfg.From),
            Subject = $"SevenfVault 加密备份 {fileName}",
            Body = "附件是 SevenfVault 的整库加密备份文件（.mvlt），"
                 + "内容已加密，没有主密码无法打开。\n"
                 + "本邮件由 SevenfVault 每周自动发送，邮件中不含任何密码。\n"
                 + $"文件：{fileName}（{bytes.Length} 字节）",
            BodyEncoding = Encoding.UTF8,
            SubjectEncoding = Encoding.UTF8,
        };
        foreach (var r in recipients) msg.To.Add(r);
        msg.Attachments.Add(new System.Net.Mail.Attachment(
            new MemoryStream(bytes), fileName, "application/octet-stream"));
        return msg;
    }

    public static async Task SendSmtpAsync(
        EmailBackupConfig cfg, string passwordPlain,
        IReadOnlyList<string> recipients, string fileName, byte[] bytes,
        CancellationToken ct = default)
    {
        using var msg = BuildMessage(cfg, recipients, fileName, bytes);
        using var smtp = new System.Net.Mail.SmtpClient(cfg.SmtpHost, cfg.SmtpPort)
        {
            EnableSsl = cfg.UseTls,
            DeliveryMethod = System.Net.Mail.SmtpDeliveryMethod.Network,
            Timeout = 60_000,
        };
        if (cfg.Username.Length > 0)
            smtp.Credentials = new NetworkCredential(cfg.Username, passwordPlain);
        await smtp.SendMailAsync(msg, ct);
    }

    /// The weekly check. fetchLatest returns (name, bytes) of the
    /// newest backup or null; send defaults to real SMTP. The
    /// result's LastSentAt is the value to persist (I2).
    public static async Task<EmailBackupResult> TrySendWeeklyAsync(
        EmailBackupConfig cfg, string passwordPlain,
        DateTimeOffset? lastSent, DateTimeOffset now,
        Func<CancellationToken, Task<(string Name, byte[] Bytes)?>> fetchLatest,
        Func<EmailBackupConfig, string, IReadOnlyList<string>, string, byte[],
            CancellationToken, Task>? send = null,
        CancellationToken ct = default)
    {
        if (!cfg.Enabled)
            return new("disabled", "每周邮件备份未启用", lastSent);
        if (!IsDue(lastSent, now))
            return new("not-due", "未到每周发送时间", lastSent);
        var invalid = Validate(cfg);
        if (invalid.Length > 0)
            return new("invalid", invalid, lastSent);
        var recipients = ParseRecipients(cfg.Recipients, out _)!;
        try
        {
            var latest = await fetchLatest(ct);
            if (latest == null || latest.Value.Bytes.Length == 0)
                return new("no-backup", "backup/ 里没有备份文件，未发送", lastSent);
            await (send ?? SendSmtpAsync)(cfg, passwordPlain, recipients,
                latest.Value.Name, latest.Value.Bytes, ct);
            return new("sent",
                $"已发送 {latest.Value.Name} 到 {string.Join(", ", recipients)}", now);
        }
        catch (Exception ex)
        {
            return new("failed", $"邮件备份发送失败：{ex.Message}", lastSent);
        }
    }
}
