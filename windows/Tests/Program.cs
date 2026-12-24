using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using MalanVault;
if (args.Length > 0 && args[0] == "seed")
{
    var d = new VaultData();
    d.Entries.Add(new VaultEntry { Title = "示例邮箱", Username = "demo@example.com", Password = "FakeDemo123!", Url = "https://example.com", Notes = "演示条目", Category = "常用", Tags = new() { "重要" }, Favorite = true });
    d.Entries.Add(new VaultEntry { Title = "示例银行", Username = "demo-bank", Password = "FakeBank456!", Category = "金融" });
    d.Entries.Add(new VaultEntry { Title = "示例论坛", Username = "demo-user", Password = "FakeForum789!", Category = "社交" });
    Directory.CreateDirectory(args[1]);
    File.WriteAllBytes(Path.Combine(args[1], "vault.mvlt"), VaultCrypto.EncryptVault(d, "test-master-123"));
    Console.WriteLine("seeded");
    return 0;
}

int passed = 0, failed = 0;
void Check(string name, bool cond)
{
    if (cond) { passed++; Console.WriteLine($"PASS {name}"); }
    else { failed++; Console.WriteLine($"FAIL {name}"); }
}

// 1. crypto roundtrip + no plaintext
var data = new VaultData();
data.Entries.Add(new VaultEntry { Title = "测试银行", Username = "fakeuser", Password = "FakePass123!", Category = "金融", Tags = new() { "重要" } });
data.Nextcloud = new NextcloudConfig { Enabled = true, ServerUrl = "https://cloud.example.com", Username = "malan", AppPassword = "fake-app-pass" };
var bytes = VaultCrypto.EncryptVault(data, "master-pass-123");
var text = Encoding.UTF8.GetString(bytes);
Check("密文不含明文密码", !text.Contains("FakePass123"));
Check("密文不含 Nextcloud 密码", !text.Contains("fake-app-pass"));
Check("密文不含标题明文", !text.Contains("测试银行"));
var back = VaultCrypto.DecryptVault(bytes, "master-pass-123");
Check("加密往返条目", back.Entries.Count == 1 && back.Entries[0].Password == "FakePass123!");
Check("加密往返同步配置", back.Nextcloud.AppPassword == "fake-app-pass");

// 2. wrong password rejected
bool rejected = false;
try { VaultCrypto.DecryptVault(bytes, "wrong-password"); } catch (WrongPasswordException) { rejected = true; }
Check("错误主密码拒绝", rejected);

// 3. tamper detection
var env = System.Text.Json.JsonSerializer.Deserialize<VaultEnvelope>(bytes)!;
var ct = Convert.FromBase64String(env.Ciphertext); ct[0] ^= 0xFF;
env.Ciphertext = Convert.ToBase64String(ct);
bool tamperRejected = false;
try { VaultCrypto.DecryptVault(System.Text.Json.JsonSerializer.SerializeToUtf8Bytes(env), "master-pass-123"); }
catch (WrongPasswordException) { tamperRejected = true; }
Check("篡改密文被拒绝", tamperRejected);

// 4. random salt/nonce: same data encrypts differently
var bytes2 = VaultCrypto.EncryptVault(data, "master-pass-123");
Check("每次加密结果不同(随机盐/nonce)", !bytes.SequenceEqual(bytes2));

// 5. CRUD logic
var d2 = new VaultData();
var e1 = new VaultEntry { Title = "邮箱", Username = "a@b.c", Password = "p1" };
d2.Entries.Add(e1);
e1.Title = "邮箱改名"; e1.UpdatedAt = DateTimeOffset.UtcNow;
Check("条目修改", d2.Entries[0].Title == "邮箱改名");
d2.Entries.RemoveAll(x => x.Id == e1.Id);
Check("条目删除", d2.Entries.Count == 0);

// 6. generator
for (int i = 0; i < 50; i++)
{
    var pw = PasswordGenerator.Generate(20, true, true, true, true);
    if (pw.Length != 20 || !pw.Any(char.IsUpper) || !pw.Any(char.IsLower) || !pw.Any(char.IsDigit) || !pw.Any(c => !char.IsLetterOrDigit(c)))
    { Check("生成器字符集", false); break; }
    if (i == 49) Check("生成器字符集(50次)", true);
}
Check("生成器长度下限", PasswordGenerator.Generate(1, true, false, false, false).Length == 4);
var (label, bits) = PasswordGenerator.Strength("correcthorsebatterystaple123!@#");
Check("强度评估", bits > 65);

// 7. merge conflict
var local = new VaultData();
local.Entries.Add(new VaultEntry { Id = "a", Title = "本地新", UpdatedAt = DateTimeOffset.UtcNow });
local.Entries.Add(new VaultEntry { Id = "b", Title = "仅本地", UpdatedAt = DateTimeOffset.UtcNow });
var remote = new VaultData();
remote.Entries.Add(new VaultEntry { Id = "a", Title = "远程旧", UpdatedAt = DateTimeOffset.UtcNow.AddHours(-1) });
remote.Entries.Add(new VaultEntry { Id = "c", Title = "仅远程", UpdatedAt = DateTimeOffset.UtcNow });
var merged = WebDavSync.Merge(local, remote);
Check("合并保留三条", merged.Entries.Count == 3);
Check("合并新者胜", merged.Entries.First(e => e.Id == "a").Title == "本地新");

// 8. WebDAV in-memory mock (sandbox blocks TCP)
var store = new Dictionary<string, byte[]>();
var handler = new MockDavHandler(store);
var cfg = new NextcloudConfig
{
    Enabled = true, ServerUrl = $"https://cloud.example.com", Username = "malan",
    AppPassword = " fake-app-pass ", RemotePath = "MalanVault/vault.mvlt"
};
var sync = new WebDavSync(new HttpClient(handler));
var state = new SyncState();
var r1 = await sync.SyncAsync(cfg, bytes, state);
Check("首次同步上传(远程不存在)", r1.Outcome == SyncOutcome.RemoteMissingUploaded);
var r2 = await sync.SyncAsync(cfg, bytes, state);
Check("无变化已是最新", r2.Outcome == SyncOutcome.UpToDate);
// local change -> upload
data.Entries.Add(new VaultEntry { Title = "新条目", Password = "x" });
var bytes3 = VaultCrypto.EncryptVault(data, "master-pass-123");
var r3 = await sync.SyncAsync(cfg, bytes3, state);
Check("本地变更上传", r3.Outcome == SyncOutcome.Uploaded);
// remote change only -> download
var remoteData = VaultCrypto.DecryptVault(bytes3, "master-pass-123");
remoteData.Entries.Add(new VaultEntry { Title = "远程条目", Password = "y" });
var remoteBytes = VaultCrypto.EncryptVault(remoteData, "master-pass-123");
store[store.Keys.First()] = remoteBytes;
var r4 = await sync.SyncAsync(cfg, bytes3, state);
Check("远程变更下载", r4.Outcome == SyncOutcome.Downloaded && r4.RemoteBytes!.SequenceEqual(remoteBytes));
// both changed -> conflict
data.Entries.Add(new VaultEntry { Title = "本地又改", Password = "z" });
var localBytes4 = VaultCrypto.EncryptVault(data, "master-pass-123");
remoteData.Entries.Add(new VaultEntry { Title = "远程又改", Password = "w" });
store[store.Keys.First()] = VaultCrypto.EncryptVault(remoteData, "master-pass-123");
var r5 = await sync.SyncAsync(cfg, localBytes4, state);
Check("双边变更冲突", r5.Outcome == SyncOutcome.Conflict && r5.RemoteBytes != null);
// wrong app password -> auth error
cfg.AppPassword = "wrong";
bool authErr = false;
try { await sync.SyncAsync(cfg, bytes, new SyncState()); } catch (InvalidOperationException) { authErr = true; }
Check("错误应用密码报错", authErr);
// URL normalization variants users actually paste (404 regression)
foreach (var (server, expect) in new[]
{
    ("https://cloud.example.com/", "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/vault.mvlt"),
    ("https://cloud.example.com/index.php", "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/vault.mvlt"),
    ("https://cloud.example.com/remote.php/dav", "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/vault.mvlt"),
    ("https://cloud.example.com/remote.php/dav/files", "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/vault.mvlt"),
    ("https://cloud.example.com/remote.php/dav/files/malan/", "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/vault.mvlt"),
    ("https://cloud.example.com/remote.php/webdav", "https://cloud.example.com/remote.php/webdav/SevenfVault/vault.mvlt"),
    ("https://cloud.example.com/nextcloud", "https://cloud.example.com/nextcloud/remote.php/dav/files/malan/SevenfVault/vault.mvlt"),
})
{
    var c = new NextcloudConfig { ServerUrl = server, Username = " malan ", RemotePath = " /SevenfVault/vault.mvlt " };
    Check($"WebDAV URL 归一化 {server}", WebDavSync.BuildFileUrl(c) == expect);
}
Check("首次同步先 GET 404 再 MKCOL 建目录再 PUT",
    handler.Log.Count >= 3 && handler.Log[0].StartsWith("GET") && handler.Log[1].StartsWith("MKCOL")
    && handler.Log[2].StartsWith("PUT"));

// 8. quick add (floating window)
var qa = QuickAddEntry.CreateEntry("  新账户 ", " user1 ", "FakeQa123!", " https://example.com ");
Check("快速添加条目字段", qa != null && qa.Title == "新账户" && qa.Username == "user1" && qa.Password == "FakeQa123!" && qa.Url == "https://example.com" && qa.Category == "");
// Search title-only parity (2.4.9)
{
    var apple = new VaultEntry { Title = "Apple", Username = "someone", Password = "secretpw", Url = "https://example.com", Tags = new() { "fruit" } };
    Check("搜索标题精确", VaultSearch.MatchesTitle(apple, "Apple"));
    Check("搜索标题小写", VaultSearch.MatchesTitle(apple, "apple"));
    Check("搜索标题部分", VaultSearch.MatchesTitle(apple, "app"));
    Check("搜索全角归一化", VaultSearch.MatchesTitle(apple, "Ａｐｐｌｅ"));
    Check("搜索零宽归一化", VaultSearch.MatchesTitle(apple, "App\u200Ble"));
    Check("搜索不匹配用户名", !VaultSearch.MatchesTitle(apple, "someone"));
    Check("搜索不匹配密码", !VaultSearch.MatchesTitle(apple, "secretpw"));
    Check("搜索不匹配标签网址", !VaultSearch.MatchesTitle(apple, "fruit") && !VaultSearch.MatchesTitle(apple, "example"));
    Check("分类默认归一化未分类", VaultSearch.NormalizeCategory("默认") == "" && VaultSearch.NormalizeCategory(" 常用 ") == "常用");
    var vd = new VaultData { Categories = new() { "空分类", "默认" } };
    vd.Entries.Add(new VaultEntry { Title = "x", Category = "金融" });
    vd.Entries.Add(new VaultEntry { Title = "y", Category = "默认" });
    Check("分类列表无默认含空分类", VaultSearch.AllCategories(vd).SequenceEqual(new[] { "空分类", "金融" }));
    // TOTP same-name index: normalization parity with Android
    var cfVault = new VaultData();
    var cf = new VaultEntry { Title = "Cloudflare" };
    cf.Accounts.Add(new VaultAccount("cf1@example.com", "FakeCf1!"));
    cf.Accounts.Add(new VaultAccount("cf2@example.com", "FakeCf2!"));
    cfVault.Entries.Add(cf);
    cfVault.Entries.Add(new VaultEntry { Title = "Cloudflare小号" });
    Check("TOTP同名大小写空格", VaultSearch.MatchingEntries(cfVault, "cloudflare").Count == 1
        && VaultSearch.MatchingEntries(cfVault, " Cloudflare ").Count == 1
        && VaultSearch.MatchingEntries(cfVault, "CLOUDFLARE").Count == 1);
    Check("TOTP同名全角零宽NBSP", VaultSearch.MatchingEntries(cfVault, "Ｃｌｏｕｄｆｌａｒｅ").Count == 1
        && VaultSearch.MatchingEntries(cfVault, "Cloud\u200Bflare").Count == 1
        && VaultSearch.MatchingEntries(cfVault, "\uFEFFCloudflare").Count == 1
        && VaultSearch.MatchingEntries(cfVault, "\u00A0Cloudflare\u3000").Count == 1);
    Check("TOTP同名多账号不误匹配", VaultSearch.MatchingEntries(cfVault, "Ｃｌｏｕｄｆｌａｒｅ")[0].Accounts.Count == 2
        && VaultSearch.MatchingEntries(cfVault, "Cloudfare").Count == 0
        && VaultSearch.MatchingEntries(cfVault, "Cloud").Count == 0
        && VaultSearch.MatchingEntries(null, "Cloudflare").Count == 0);
}
Check("快速添加空标题拒绝", QuickAddEntry.CreateEntry("   ", "u", "p", "") == null);
var qaVault = new VaultData();
qaVault.Entries.Add(qa!);
var qaBytes = VaultCrypto.EncryptVault(qaVault, "master-pass-123");
Check("快速添加加密落盘无明文", !Encoding.UTF8.GetString(qaBytes).Contains("FakeQa123"));
Check("快速添加往返", VaultCrypto.DecryptVault(qaBytes, "master-pass-123").Entries[0].Title == "新账户");

// 9. entry-level sync (2.2.0) with in-memory mock transport
const string MP = "master-pass-123";
VaultEntry Mk(string title, string pw, DateTimeOffset? updated = null) => new()
{
    Title = title, Username = "fake-" + title, Password = pw,
    CreatedAt = DateTimeOffset.UtcNow.AddDays(-1),
    UpdatedAt = updated ?? DateTimeOffset.UtcNow
};
var cfg2 = new NextcloudConfig
{
    Enabled = true, ServerUrl = "https://cloud.example.com", Username = "malan",
    AppPassword = "fake-app-pass", RemotePath = "SevenfVault/vault.mvlt"
};
var syncE = new WebDavSync();

// 9a. new entries upload as single files named by title
var t1 = new MockTransport();
var stateA = new SyncState();
var eA1 = Mk("秘密银行标题", "FakeA1!");
var eA2 = Mk("邮箱标题", "FakeA2!");
var localA = new VaultData { Entries = new() { eA1, eA2 }, Nextcloud = cfg2 };
var ra = await syncE.SyncEntriesAsync(cfg2, localA, MP, stateA, t1);
Check("条目级: 新增上传两个单文件", ra.Uploaded == 2
    && t1.Files.Keys.Count(k => k.StartsWith("entries/")) == 2
    && t1.Files.Keys.Count(k => k.StartsWith("backup/vault-backup-")) == 1
    && t1.Files.ContainsKey("entries/秘密银行标题.mvlt")
    && t1.Files.ContainsKey("entries/邮箱标题.mvlt")
    && !t1.Files.ContainsKey("vault.mvlt"));
Check("条目级: 文件名含标题不含账号", t1.Files.Keys.Any(k => k.Contains("秘密银行标题"))
    && t1.Files.Keys.All(k => !k.Contains("fake-") && !k.Contains("FakeA")));
var entryFile = VaultCrypto.DecryptVault(t1.Files["entries/秘密银行标题.mvlt"], MP);
Check("条目级: 单条目文件可 DecryptVault 解码", entryFile.Kind == "entry"
    && entryFile.Entries.Count == 1 && entryFile.Entries[0].Password == "FakeA1!");
Check("条目级: 同步配置不上传", entryFile.Nextcloud.AppPassword == ""
    && !Encoding.UTF8.GetString(t1.Files["entries/秘密银行标题.mvlt"]).Contains("fake-app-pass"));
Check("条目级: state 记录哈希", stateA.EntryHashes.Count == 2 && stateA.Migrated);

// 9b. no change -> nothing transferred (etag skip)
int putsBefore = t1.Log.Count(l => l.StartsWith("PUT"));
var ra2 = await syncE.SyncEntriesAsync(cfg2, ra.Data, MP, stateA, t1);
Check("条目级: 无变化不传输", ra2.Uploaded == 0 && ra2.Downloaded == 0
    && t1.Log.Count(l => l.StartsWith("PUT")) == putsBefore);

// 9c. modify one entry -> only that file uploads
var otherBytesBefore = t1.Files["entries/邮箱标题.mvlt"];
var localA2 = ra2.Data;
localA2.Entries.First(e => e.Id == eA1.Id).Accounts[0].Password = "FakeA1-new!";
localA2.Entries.First(e => e.Id == eA1.Id).NormalizeAccounts();
localA2.Entries.First(e => e.Id == eA1.Id).UpdatedAt = DateTimeOffset.UtcNow;
var ra3 = await syncE.SyncEntriesAsync(cfg2, localA2, MP, stateA, t1);
Check("条目级: 修改只传该条", ra3.Uploaded == 1 && ra3.Downloaded == 0
    && t1.Files["entries/邮箱标题.mvlt"].SequenceEqual(otherBytesBefore)
    && VaultCrypto.DecryptVault(t1.Files["entries/秘密银行标题.mvlt"], MP)
        .Entries[0].Password == "FakeA1-new!");

// 9d. remote new entry downloads
var eRemote = Mk("远程新增", "FakeRemote!");
t1.Files["entries/远程新增.mvlt"] = WebDavSync.EncryptEntryFile(eRemote, MP);
var ra4 = await syncE.SyncEntriesAsync(cfg2, ra3.Data, MP, stateA, t1);
Check("条目级: 远程新增下载", ra4.Downloaded == 1
    && ra4.Data.Entries.Any(e => e.Id == eRemote.Id && e.Password == "FakeRemote!"));

// 9e. local deletion -> tombstone + remote entry moved to trash (kept)
var localA3 = ra4.Data;
localA3.Entries.RemoveAll(e => e.Id == eA2.Id);
var ra5 = await syncE.SyncEntriesAsync(cfg2, localA3, MP, stateA, t1);
var tomb = VaultCrypto.DecryptVault(t1.Files["tombstones/邮箱标题.mvlt"], MP);
Check("条目级: 删除产生墓碑并移入trash", ra5.Deleted == 1
    && !t1.Files.ContainsKey("entries/邮箱标题.mvlt")
    && t1.Files.ContainsKey("trash/邮箱标题.mvlt")
    && VaultCrypto.DecryptVault(t1.Files["trash/邮箱标题.mvlt"], MP).Entries[0].Id == eA2.Id
    && tomb.Kind == "tombstone" && tomb.DeletedId == eA2.Id && tomb.Entries.Count == 0
    && stateA.PendingDeletions.Count == 0 && !stateA.EntryHashes.ContainsKey(eA2.Id));

// 9f. remote deletion (tombstone) deletes local
t1.Files.Remove("entries/远程新增.mvlt");
t1.Files["tombstones/远程新增.mvlt"] =
    WebDavSync.EncryptTombstoneFile(eRemote.Id, DateTimeOffset.UtcNow, MP, eRemote.Title);
var ra6 = await syncE.SyncEntriesAsync(cfg2, ra5.Data, MP, stateA, t1);
Check("条目级: 远程删除同步删本地", ra6.Deleted == 1
    && ra6.Data.Entries.All(e => e.Id != eRemote.Id));

// 9g. offline deletion is queued in PendingDeletions and retried
var localA4 = ra6.Data;
localA4.Entries.RemoveAll(e => e.Id == eA1.Id);
t1.FailUploads = true;
bool offlineThrew = false;
try { await syncE.SyncEntriesAsync(cfg2, localA4, MP, stateA, t1); }
catch (IOException) { offlineThrew = true; }
Check("条目级: 离线删除进待删队列", offlineThrew
    && stateA.PendingDeletions.ContainsKey(eA1.Id));
t1.FailUploads = false;
var ra7 = await syncE.SyncEntriesAsync(cfg2, localA4, MP, stateA, t1);
Check("条目级: 联网后待删补传墓碑", ra7.Deleted == 1
    && t1.Files.ContainsKey("tombstones/秘密银行标题.mvlt")
    && t1.Files.ContainsKey("trash/秘密银行标题.mvlt")
    && !t1.Files.ContainsKey("entries/秘密银行标题.mvlt")
    && stateA.PendingDeletions.Count == 0);

// 9h. both sides changed: newer wins, loser kept as conflict copy
var t2 = new MockTransport();
var stateC = new SyncState();
var eC = Mk("冲突条目", "FakeC0!", DateTimeOffset.UtcNow.AddHours(-3));
var rc0 = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { eC }, Nextcloud = cfg2 }, MP, stateC, t2);
var remoteC = Mk("冲突条目", "FakeC-remote!", DateTimeOffset.UtcNow.AddHours(-1));
remoteC.Id = eC.Id;
t2.Files["entries/冲突条目.mvlt"] = WebDavSync.EncryptEntryFile(remoteC, MP);
var localC = rc0.Data;
localC.Entries[0].Accounts[0].Password = "FakeC-local!";
localC.Entries[0].NormalizeAccounts();
localC.Entries[0].UpdatedAt = DateTimeOffset.UtcNow; // local is newer
var rc = await syncE.SyncEntriesAsync(cfg2, localC, MP, stateC, t2);
var copyC = rc.Data.Entries.FirstOrDefault(e => e.Title == "冲突条目（冲突副本）");
Check("条目级: 双边冲突新者胜+冲突副本", rc.Conflicts == 1
    && rc.Data.Entries.First(e => e.Id == eC.Id).Password == "FakeC-local!"
    && copyC != null && copyC.Password == "FakeC-remote!"
    && t2.Files.ContainsKey("entries/冲突条目（冲突副本）.mvlt"));

// 9i. migration: legacy single file split, renamed to backup, merge conflict
var t3 = new MockTransport();
var leg1 = Mk("旧保险库条目一", "FakeLeg1!", DateTimeOffset.UtcNow.AddHours(-1));
var leg2 = Mk("旧保险库条目二", "FakeLeg2!");
var legacyData = new VaultData
{
    Entries = new() { leg1, leg2 },
    Nextcloud = new NextcloudConfig { Enabled = true, AppPassword = "fake-app-pass" }
};
t3.Files["vault.mvlt"] = VaultCrypto.EncryptVault(legacyData, MP);
var localOld = Mk("本地旧版本", "FakeLeg1-old!", DateTimeOffset.UtcNow.AddHours(-2));
localOld.Id = leg1.Id;
var stateM = new SyncState();
var rm = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { localOld }, Nextcloud = cfg2 }, MP, stateM, t3);
Check("迁移: 旧单文件拆分上传", rm.Migrated && stateM.Migrated
    && t3.Files.ContainsKey("entries/旧保险库条目一.mvlt")
    && t3.Files.ContainsKey("entries/旧保险库条目二.mvlt"));
Check("迁移: 旧文件改名备份", !t3.Files.ContainsKey("vault.mvlt")
    && t3.Files.Keys.Any(k => k.StartsWith("vault-legacy-backup-") && k.EndsWith(".mvlt")));
Check("迁移: 同Id冲突新者胜+副本", rm.Conflicts == 1
    && rm.Data.Entries.First(e => e.Id == leg1.Id).Password == "FakeLeg1!"
    && rm.Data.Entries.Any(e => e.Password == "FakeLeg1-old!"
        && e.Title.EndsWith("（冲突副本）"))
    && rm.Data.Entries.Count == 3);
Check("迁移: 条目文件不带同步配置",
    VaultCrypto.DecryptVault(t3.Files["entries/旧保险库条目二.mvlt"], MP)
        .Nextcloud.AppPassword == "");

// 9j. migration failure mid-upload: state not committed, retry loses nothing
var t4 = new MockTransport();
var migEntries = new[] { Mk("迁移甲", "FakeM1!"), Mk("迁移乙", "FakeM2!"), Mk("迁移丙", "FakeM3!") };
t4.Files["vault.mvlt"] = VaultCrypto.EncryptVault(
    new VaultData { Entries = migEntries.ToList() }, MP);
var stateF = new SyncState();
t4.FailUploadsAfter = 1; // first entry upload ok, second throws
bool migThrew = false;
try
{
    await syncE.SyncEntriesAsync(cfg2,
        new VaultData { Nextcloud = cfg2 }, MP, stateF, t4);
}
catch (IOException) { migThrew = true; }
Check("迁移: 中途失败抛错且未标记完成", migThrew && !stateF.Migrated
    && stateF.MigrationInProgress && t4.Files.ContainsKey("vault.mvlt"));
t4.FailUploadsAfter = -1;
var rf = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Nextcloud = cfg2 }, MP, stateF, t4);
Check("迁移: 失败后重试不丢数据", rf.Migrated && stateF.Migrated
    && rf.Data.Entries.Count == 3
    && migEntries.All(e => t4.Files.ContainsKey($"entries/{e.Title}.mvlt"))
    && !t4.Files.ContainsKey("vault.mvlt")
    && t4.Files.Keys.Any(k => k.StartsWith("vault-legacy-backup-")));

// 9k. old-format compatibility: no Kind fields / old syncstate JSON
var oldJson = "{\"Version\":1,\"Entries\":[],\"Nextcloud\":{},\"UpdatedAt\":\"2026-01-01T00:00:00+00:00\"}";
var oldData = System.Text.Json.JsonSerializer.Deserialize<VaultData>(oldJson)!;
Check("兼容: 旧保险库无Kind字段", oldData.Kind == "" && oldData.DeletedId == "");
var oldState = System.Text.Json.JsonSerializer.Deserialize<SyncState>(
    "{\"LastSyncedHash\":\"abc\",\"LastEtag\":\"e\",\"LastStatus\":\"已上传\"}")!;
Check("兼容: 旧syncstate无新字段", oldState.EntryHashes.Count == 0
    && oldState.PendingDeletions.Count == 0 && !oldState.Migrated);

// 9l. real WebDAV transport over HTTP mock: PROPFIND/MKCOL/PUT/DELETE paths
var store2 = new Dictionary<string, byte[]>();
var handler2 = new MockDavHandler(store2);
var syncW = new WebDavSync(new HttpClient(handler2));
var stateW = new SyncState();
var eW = Mk("WebDAV条目", "FakeW!");
var rw = await syncW.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { eW }, Nextcloud = cfg2 }, MP, stateW);
var entryPath = "/remote.php/dav/files/malan/SevenfVault/entries/WebDAV条目.mvlt";
Check("WebDAV传输: 条目PUT到entries目录", rw.Uploaded == 1
    && store2.ContainsKey(entryPath)
    && handler2.Log.Any(l => l.StartsWith("PROPFIND"))
    && handler2.Log.Any(l => l == "MKCOL /remote.php/dav/files/malan/SevenfVault/entries"));
var rw2 = await syncW.SyncEntriesAsync(cfg2, rw.Data, MP, stateW);
Check("WebDAV传输: PROPFIND etag跳过下载", rw2.Uploaded == 0 && rw2.Downloaded == 0);
var localW = rw2.Data;
localW.Entries.Clear();
var rw3 = await syncW.SyncEntriesAsync(cfg2, localW, MP, stateW);
Check("WebDAV传输: 删除走MOVE到trash+墓碑PUT", rw3.Deleted == 1
    && !store2.ContainsKey(entryPath)
    && store2.ContainsKey("/remote.php/dav/files/malan/SevenfVault/trash/WebDAV条目.mvlt")
    && store2.ContainsKey("/remote.php/dav/files/malan/SevenfVault/tombstones/WebDAV条目.mvlt")
    && store2.Keys.Any(k => k.Contains("/SevenfVault/backup/vault-backup-"))
    && handler2.Log.Any(l => l == $"MOVE {entryPath}")
    && !handler2.Log.Any(l => l == $"DELETE {entryPath}"));

// 9m. title file names: sanitize, duplicates, retitle, UUID migration
Check("文件名: 非法字符替换", WebDavSync.SanitizeFileTitle("a/b\\c:d*e?f\"g<h>i|j") == "a_b_c_d_e_f_g_h_i_j");
Check("文件名: 空/保留名/尾点", WebDavSync.SanitizeFileTitle("  ") == "未命名"
    && WebDavSync.SanitizeFileTitle("CON") == "CON_"
    && WebDavSync.SanitizeFileTitle("name... ") == "name"
    && WebDavSync.SanitizeFileTitle(".hidden") == "_hidden");
var t5 = new MockTransport();
var stateN = new SyncState();
var dup1 = Mk("同名条目", "FakeDup1!"); var dup2 = Mk("同名条目", "FakeDup2!");
var badName = Mk("非法/字符:条目", "FakeBad!");
var rn = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { dup1, dup2, badName }, Nextcloud = cfg2 }, MP, stateN, t5);
Check("文件名: 重名加短ID后缀", t5.Files.ContainsKey($"entries/同名条目 ({dup1.Id[..8]}).mvlt")
    && t5.Files.ContainsKey($"entries/同名条目 ({dup2.Id[..8]}).mvlt"));
Check("文件名: 非法字符文件", t5.Files.ContainsKey("entries/非法_字符_条目.mvlt"));
var localN = rn.Data;
localN.Entries.First(e => e.Id == badName.Id).Title = "改名后的条目";
localN.Entries.First(e => e.Id == badName.Id).UpdatedAt = DateTimeOffset.UtcNow;
var rn2 = await syncE.SyncEntriesAsync(cfg2, localN, MP, stateN, t5);
Check("文件名: 改标题远程改名旧文件消失", t5.Files.ContainsKey("entries/改名后的条目.mvlt")
    && !t5.Files.ContainsKey("entries/非法_字符_条目.mvlt"));
var localN2 = rn2.Data;
localN2.Entries.RemoveAll(e => e.Id == dup2.Id);
await syncE.SyncEntriesAsync(cfg2, localN2, MP, stateN, t5);
Check("文件名: 重名消除后恢复纯标题+墓碑标题名", t5.Files.ContainsKey("entries/同名条目.mvlt")
    && !t5.Files.ContainsKey($"entries/同名条目 ({dup1.Id[..8]}).mvlt")
    && t5.Files.ContainsKey("tombstones/同名条目.mvlt"));
// UUID-named remote file migrates to title name via MOVE, no re-upload
var t6 = new MockTransport();
var uuidEntry = Mk("旧命名条目", "FakeUuid!");
t6.Files[$"entries/{uuidEntry.Id}.mvlt"] = WebDavSync.EncryptEntryFile(uuidEntry, MP);
var stateU = new SyncState();
var ru = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { uuidEntry }, Nextcloud = cfg2 }, MP, stateU, t6);
Check("文件名: UUID文件迁移为标题名", t6.Files.ContainsKey("entries/旧命名条目.mvlt")
    && !t6.Files.ContainsKey($"entries/{uuidEntry.Id}.mvlt")
    && t6.Log.Any(l => l.StartsWith("MOVE entries/") && l.Contains("旧命名条目"))
    && ru.Uploaded == 0
    && stateU.EntryFiles[uuidEntry.Id] == "旧命名条目.mvlt");

// 9n. local new entry + cloud-side other update merge; foreign file isolated;
//     offline new entry queues and retries
var t7 = new MockTransport();
var stateP = new SyncState();
var peer1 = Mk("云端条目", "FakePeer1!", DateTimeOffset.UtcNow.AddHours(-3));
var rp1 = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { peer1 }, Nextcloud = cfg2 }, MP, stateP, t7);
var peer1New = Mk("云端条目", "FakePeer2!", DateTimeOffset.UtcNow.AddHours(-1));
peer1New.Id = peer1.Id;
var peer2 = Mk("云端新增", "FakePeer3!", DateTimeOffset.UtcNow.AddHours(-1));
await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { peer1New, peer2 }, Nextcloud = cfg2 }, MP, new SyncState(), t7);
var foreignEntry = Mk("外来文件", "FakeForeign9!");
t7.Files["entries/外来文件.mvlt"] = WebDavSync.EncryptEntryFile(foreignEntry, "other-pass-123");
var localNew = Mk("本地新建", "FakeLocalNew!");
var localP = rp1.Data;
localP.Entries.Add(localNew);
var rp2 = await syncE.SyncEntriesAsync(cfg2, localP, MP, stateP, t7);
Check("新建上传+云端更新合并无不匹配报错", t7.Files.ContainsKey("entries/本地新建.mvlt")
    && rp2.Data.Entries.First(e => e.Id == peer1.Id).Password == "FakePeer2!"
    && rp2.Data.Entries.Any(e => e.Id == peer2.Id)
    && rp2.Message.Contains("跳过")
    && t7.Files.ContainsKey("entries/外来文件.mvlt")
    && stateP.PendingUploads.Count == 0);
var offlineNew = Mk("离线新建", "FakeOfflineNew!");
var localP2 = rp2.Data;
localP2.Entries.Add(offlineNew);
t7.FailUploads = true;
bool offlineNewThrew = false;
try { await syncE.SyncEntriesAsync(cfg2, localP2, MP, stateP, t7); }
catch (IOException) { offlineNewThrew = true; }
Check("离线新建进待上传队列", offlineNewThrew && stateP.PendingUploads.ContainsKey(offlineNew.Id));
t7.FailUploads = false;
await syncE.SyncEntriesAsync(cfg2, localP2, MP, stateP, t7);
Check("待上传联网补传", t7.Files.ContainsKey("entries/离线新建.mvlt")
    && stateP.PendingUploads.Count == 0);


// 10. multi-account entries (2.4.0, Android-compatible Accounts model)
// 10a. old data without Accounts migrates to group 1 on decrypt.
// Craft a genuine old-format envelope: plaintext JSON has no Accounts field.
var oldPlain = "{\"Version\":1,\"Entries\":[{\"Id\":\"old1\",\"Title\":\"旧条目\","
    + "\"Username\":\"old-user\",\"Password\":\"FakeOld1!\",\"Url\":\"\",\"Notes\":\"\","
    + "\"Category\":\"默认\",\"Tags\":[],\"Favorite\":false,"
    + "\"CreatedAt\":\"2026-01-01T00:00:00+00:00\",\"UpdatedAt\":\"2026-01-01T00:00:00+00:00\"}],"
    + "\"Nextcloud\":{},\"UpdatedAt\":\"2026-01-01T00:00:00+00:00\"}";
var oldSalt = RandomNumberGenerator.GetBytes(16);
var oldNonce = RandomNumberGenerator.GetBytes(12);
var oldKey = VaultCrypto.DeriveKey(MP, oldSalt, VaultCrypto.Iterations);
var oldPlainBytes = Encoding.UTF8.GetBytes(oldPlain);
var oldCipher = new byte[oldPlainBytes.Length];
var oldTag = new byte[16];
using (var aes = new AesGcm(oldKey, 16)) aes.Encrypt(oldNonce, oldPlainBytes, oldCipher, oldTag);
var oldEnv = new VaultEnvelope
{
    Salt = Convert.ToBase64String(oldSalt),
    Nonce = Convert.ToBase64String(oldNonce),
    Ciphertext = Convert.ToBase64String(oldCipher.Concat(oldTag).ToArray()),
    UpdatedAt = DateTimeOffset.UtcNow
};
var migratedOld = VaultCrypto.DecryptVault(JsonSerializer.SerializeToUtf8Bytes(oldEnv), MP);
Check("多账号: 旧数据无Accounts迁移为第一组", migratedOld.Entries[0].Accounts.Count == 1
    && migratedOld.Entries[0].Accounts[0].Username == "old-user"
    && migratedOld.Entries[0].Accounts[0].Password == "FakeOld1!"
    && migratedOld.Entries[0].Username == "old-user");

// 10b. normalize rules: mirror sync, empty stays empty, nulls cleaned
var norm1 = new VaultEntry
{
    Title = "镜像", Username = "stale", Password = "stale-pw",
    Accounts = new() { new VaultAccount("first", "FakeFirst!"), new VaultAccount("second", "FakeSecond!") }
};
norm1.NormalizeAccounts();
Check("多账号: 旧字段镜像第一组", norm1.Username == "first" && norm1.Password == "FakeFirst!"
    && norm1.Accounts.Count == 2);
var norm2 = new VaultEntry { Title = "空账号" };
norm2.NormalizeAccounts();
Check("多账号: 全空不生成幻影组", norm2.Accounts.Count == 0);
var norm3 = new VaultEntry { Title = "仅密码", Password = "FakeOnlyPw!" };
norm3.NormalizeAccounts();
Check("多账号: 仅旧密码也迁移", norm3.Accounts.Count == 1
    && norm3.Accounts[0].Username == "" && norm3.Accounts[0].Password == "FakeOnlyPw!");

// 10c. add/remove groups; removing group 1 re-mirrors to the new first group
var grp = new VaultEntry { Title = "增删组", Accounts = new() { new VaultAccount("g1", "FakeG1!") } };
grp.Accounts.Add(new VaultAccount("g2", "FakeG2!"));
grp.Accounts.Add(new VaultAccount("g3", "FakeG3!"));
grp.NormalizeAccounts();
Check("多账号: 添加组后镜像仍为第一组", grp.Accounts.Count == 3 && grp.Username == "g1");
grp.Accounts.RemoveAt(0);
grp.NormalizeAccounts();
Check("多账号: 删除第一组后镜像跟随", grp.Accounts.Count == 2
    && grp.Username == "g2" && grp.Password == "FakeG2!");

// 10d. serialization roundtrip: 3 groups preserved in order, no plaintext
var multi = new VaultEntry
{
    Title = "多账号站点", Category = "常用",
    Accounts = new()
    {
        new VaultAccount("alice", "FakeAlice1!"),
        new VaultAccount("alice-work", "FakeAlice2!"),
        new VaultAccount("alice-alt", "FakeAlice3!")
    }
};
var multiVault = new VaultData { Entries = new() { multi } };
var multiBytes = VaultCrypto.EncryptVault(multiVault, MP);
Check("多账号: 密文不含任一组密码", !Encoding.UTF8.GetString(multiBytes).Contains("FakeAlice"));
Check("多账号: 加密前镜像第一组", multi.Username == "alice" && multi.Password == "FakeAlice1!");
var multiBack = VaultCrypto.DecryptVault(multiBytes, MP).Entries[0];
Check("多账号: 往返保留全部组及顺序", multiBack.Accounts.Count == 3
    && multiBack.Accounts[0].Username == "alice"
    && multiBack.Accounts[1].Password == "FakeAlice2!"
    && multiBack.Accounts[2].Username == "alice-alt"
    && multiBack.Username == "alice");

// 10e. quick-add generates group 1
Check("多账号: 快速添加生成第一组", qa!.Accounts.Count == 1
    && qa.Accounts[0].Username == "user1" && qa.Accounts[0].Password == "FakeQa123!");

// 10f. clone / merge deep-copy Accounts
var cloneMulti = WebDavSync.CloneEntry(multi);
cloneMulti.Accounts[1].Password = "Changed!";
cloneMulti.Accounts.Add(new VaultAccount("extra", "FakeExtra!"));
Check("多账号: 克隆深拷贝互不影响", multi.Accounts.Count == 3
    && multi.Accounts[1].Password == "FakeAlice2!");
var mergeLocal = new VaultData { Entries = new() { WebDavSync.CloneEntry(multi) } };
var mergeRemote = new VaultData();
var mergedMulti = WebDavSync.Merge(mergeLocal, mergeRemote);
mergedMulti.Entries[0].Accounts[0].Username = "mutated";
Check("多账号: 合并保留多组且深拷贝", mergedMulti.Entries[0].Accounts.Count == 3
    && mergeLocal.Entries[0].Accounts[0].Username == "alice");

// 10g. entry hash: legacy form and normalized form agree
var hashLegacy = new VaultEntry { Id = "h1", Title = "哈希", Username = "hu", Password = "FakeHash!" };
var hashNorm = WebDavSync.CloneEntry(hashLegacy);
Check("多账号: 旧形态与规范形态哈希一致",
    WebDavSync.EntryHash(hashLegacy) == WebDavSync.EntryHash(hashNorm));

// 10h. sync roundtrip: multi-account entry uploads, other device downloads intact
var t8 = new MockTransport();
var stateM1 = new SyncState();
var syncMulti = Mk("同步多账号", "FakeSync1!");
syncMulti.Accounts = new()
{
    new VaultAccount("sync-a", "FakeSync1!"),
    new VaultAccount("sync-b", "FakeSync2!")
};
var rm1 = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { syncMulti }, Nextcloud = cfg2 }, MP, stateM1, t8);
var cloudMulti = VaultCrypto.DecryptVault(t8.Files["entries/同步多账号.mvlt"], MP).Entries[0];
Check("多账号: 同步上传文件含全部组", cloudMulti.Accounts.Count == 2
    && cloudMulti.Accounts[1].Username == "sync-b"
    && cloudMulti.Username == "sync-a");
var stateM2 = new SyncState(); // second device, empty local vault
var rm2 = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Nextcloud = cfg2 }, MP, stateM2, t8);
Check("多账号: 另一设备下载保留全部组", rm2.Downloaded == 1
    && rm2.Data.Entries[0].Accounts.Count == 2
    && rm2.Data.Entries[0].Accounts[1].Password == "FakeSync2!");
// edit second group on device 2, sync back to device 1
var dev2 = rm2.Data;
dev2.Entries[0].Accounts[1].Password = "FakeSync2-new!";
dev2.Entries[0].UpdatedAt = DateTimeOffset.UtcNow.AddMinutes(1);
dev2.Entries[0].NormalizeAccounts();
await syncE.SyncEntriesAsync(cfg2, dev2, MP, stateM2, t8);
var rm3 = await syncE.SyncEntriesAsync(cfg2, rm1.Data, MP, stateM1, t8);
Check("多账号: 第二组改动同步回第一设备", rm3.Downloaded == 1
    && rm3.Data.Entries[0].Accounts[1].Password == "FakeSync2-new!"
    && rm3.Data.Entries[0].Accounts[0].Password == "FakeSync1!");

// 10i. sync conflict: loser conflict copy keeps all its account groups
var t9 = new MockTransport();
var stateK = new SyncState();
var eK = Mk("多账号冲突", "FakeK0!", DateTimeOffset.UtcNow.AddHours(-3));
eK.Accounts = new() { new VaultAccount("k-a", "FakeK0!"), new VaultAccount("k-b", "FakeKb0!") };
var rk0 = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { eK }, Nextcloud = cfg2 }, MP, stateK, t9);
var remoteK = Mk("多账号冲突", "FakeK-remote!", DateTimeOffset.UtcNow.AddHours(-1));
remoteK.Id = eK.Id;
remoteK.Accounts = new()
{
    new VaultAccount("k-a", "FakeK-remote!"),
    new VaultAccount("k-b", "FakeKb-remote!"),
    new VaultAccount("k-c", "FakeKc-remote!")
};
t9.Files["entries/多账号冲突.mvlt"] = WebDavSync.EncryptEntryFile(remoteK, MP);
var localK = rk0.Data;
localK.Entries[0].Accounts[0].Password = "FakeK-local!";
localK.Entries[0].NormalizeAccounts();
localK.Entries[0].UpdatedAt = DateTimeOffset.UtcNow; // local newer
var rk = await syncE.SyncEntriesAsync(cfg2, localK, MP, stateK, t9);
var copyK = rk.Data.Entries.FirstOrDefault(e => e.Title == "多账号冲突（冲突副本）");
Check("多账号: 冲突副本保留全部组", rk.Conflicts == 1 && copyK != null
    && copyK.Accounts.Count == 3
    && copyK.Accounts[2].Username == "k-c"
    && rk.Data.Entries.First(e => e.Id == eK.Id).Accounts.Count == 2
    && rk.Data.Entries.First(e => e.Id == eK.Id).Password == "FakeK-local!");

// 10j. trash policy + cloud backup retention/restore
var t10 = new MockTransport();
var stateT = new SyncState(); var stateT2 = new SyncState();
var eT = Mk("待删条目", "FakeTrash!");
var rt0 = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { eT }, Nextcloud = cfg2 }, MP, stateT, t10);
var firstBackupKey = t10.Files.Keys.First(k => k.StartsWith("backup/vault-backup-"));
var firstBackupBytes = t10.Files[firstBackupKey];
for (int i = 1; i <= 12; i++)
    t10.Files[$"backup/vault-backup-20260101-{i:D6}.mvlt"] = firstBackupBytes;
var localT = rt0.Data; localT.Entries.Clear();
stateT.LastCloudBackupAt = DateTimeOffset.Now.AddDays(-2); // daily backup due
var rt1 = await syncE.SyncEntriesAsync(cfg2, localT, MP, stateT, t10);
Check("trash: 删除移入trash保留", rt1.Deleted == 1
    && t10.Files.ContainsKey("trash/待删条目.mvlt")
    && !t10.Files.ContainsKey("entries/待删条目.mvlt")
    && t10.Files.ContainsKey("tombstones/待删条目.mvlt"));
Check("backup: 保留最近10份清理旧的",
    t10.Files.Keys.Count(k => k.StartsWith("backup/vault-backup-")) == WebDavSync.CloudBackupKeep
    && !t10.Files.ContainsKey("backup/vault-backup-20260101-000001.mvlt")
    && t10.Files.ContainsKey("backup/vault-backup-20260101-000012.mvlt"));
var peerT = new VaultData { Entries = new() { Mk("待删条目", "FakeTrash!") }, Nextcloud = cfg2 };
peerT.Entries[0].Id = eT.Id; peerT.Entries[0].UpdatedAt = eT.UpdatedAt;
var rt2 = await syncE.SyncEntriesAsync(cfg2, peerT, MP, stateT2, t10);
Check("trash: 另一端同步删本地", rt2.Data.Entries.All(e => e.Id != eT.Id));
var rt3 = await syncE.SyncEntriesAsync(cfg2, rt2.Data, MP, stateT2, t10);
Check("trash: 不复活", rt3.Data.Entries.All(e => e.Id != eT.Id)
    && t10.Files.ContainsKey("trash/待删条目.mvlt")
    && !t10.Files.ContainsKey("entries/待删条目.mvlt"));
var restoredBackup = VaultCrypto.DecryptVault(firstBackupBytes, MP);
Check("backup: 整库备份可恢复", restoredBackup.Kind == ""
    && restoredBackup.Entries.Count == 1
    && restoredBackup.Entries[0].Title == "待删条目"
    && restoredBackup.Nextcloud.AppPassword == "");
// same-title delete again: trash clash keeps both
var eT2 = Mk("待删条目", "FakeTrash2!");
var stateT3 = new SyncState();
var rt4 = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { eT2 }, Nextcloud = cfg2 }, MP, stateT3, t10);
var localT2 = rt4.Data; localT2.Entries.Clear();
await syncE.SyncEntriesAsync(cfg2, localT2, MP, stateT3, t10);
Check("trash: 重名保留两份",
    t10.Files.Keys.Count(k => k.StartsWith("trash/")) == 2
    && t10.Files.ContainsKey("trash/待删条目.mvlt"));


// resurrect deleted entry by importing its trash file
var trashDecoded = VaultCrypto.DecryptVault(t10.Files["trash/待删条目.mvlt"], MP);
var impT = WebDavSync.ImportDecodedEntry(rt3.Data, trashDecoded);
Check("复活: 导入已删除条目", impT.Outcome == "added"
    && rt3.Data.Entries.Any(e => e.Id == eT.Id));
stateT2.KnownTombstones.Remove(eT.Id);
stateT2.PendingDeletions.Remove(eT.Id);
stateT2.PendingUploads[eT.Id] = DateTimeOffset.UtcNow.ToString("o");
var rt5 = await syncE.SyncEntriesAsync(cfg2, rt3.Data, MP, stateT2, t10);
Check("复活: 上传成功墓碑清除", rt5.Data.Entries.Any(e => e.Id == eT.Id)
    && t10.Files.ContainsKey("entries/待删条目.mvlt")
    && t10.Files.Keys.Count(k => k.StartsWith("tombstones/")) == 1
    && t10.Files.ContainsKey("trash/待删条目.mvlt"));
var rt6 = await syncE.SyncEntriesAsync(cfg2, rt1.Data, MP, stateT, t10);
Check("复活: 另一端同步回条目", rt6.Data.Entries.Any(e => e.Id == eT.Id
    && e.Password == "FakeTrash!"));
var rt7 = await syncE.SyncEntriesAsync(cfg2, rt5.Data, MP, stateT2, t10);
Check("复活: 不再被墓碑删除", rt7.Data.Entries.Any(e => e.Id == eT.Id)
    && t10.Files.ContainsKey("entries/待删条目.mvlt"));

// 10k. import decoded single entry: merge, never replace whole vault
var curImp = new VaultData { Entries = new() { Mk("已有条目", "FakeKeep!") }, Nextcloud = cfg2 };
var incImp = Mk("导入条目", "FakeIn1!"); incImp.Category = "导入分类";
incImp.UpdatedAt = DateTimeOffset.UtcNow.AddMinutes(-10);
var entryFileImp = VaultCrypto.DecryptVault(WebDavSync.EncryptEntryFile(incImp, MP), MP);
var rImp1 = WebDavSync.ImportDecodedEntry(curImp, entryFileImp);
Check("import entry: added, vault kept", rImp1.Outcome == "added"
    && curImp.Entries.Count == 2
    && curImp.Entries.Any(e => e.Title == "已有条目")
    && curImp.Categories.Contains("导入分类"));
var newerImp = Mk("导入条目", "FakeIn2!"); newerImp.Id = incImp.Id;
newerImp.UpdatedAt = DateTimeOffset.UtcNow.AddMinutes(60);
var rImp2 = WebDavSync.ImportDecodedEntry(curImp,
    VaultCrypto.DecryptVault(WebDavSync.EncryptEntryFile(newerImp, MP), MP));
Check("import entry: newer wins", rImp2.Outcome == "updated"
    && curImp.Entries.Count == 2
    && curImp.Entries.First(e => e.Id == incImp.Id).Password == "FakeIn2!");
var rImp3 = WebDavSync.ImportDecodedEntry(curImp, entryFileImp);
Check("import entry: older kept local", rImp3.Outcome == "kept-local"
    && curImp.Entries.First(e => e.Id == incImp.Id).Password == "FakeIn2!");
var tombImp = VaultCrypto.DecryptVault(
    WebDavSync.EncryptTombstoneFile(incImp.Id, DateTimeOffset.UtcNow, MP, "导入条目"), MP);
Check("import entry: tombstone rejected",
    WebDavSync.ImportDecodedEntry(curImp, tombImp).Outcome == "rejected"
    && curImp.Entries.Count == 2);
Check("import entry: whole vault rejected as single",
    WebDavSync.ImportDecodedEntry(curImp, new VaultData()).Outcome == "rejected");

// 11. TOTP (2.4.5): RFC 6238 Appendix B vectors, 8 digits.
// Seeds are the RFC ASCII strings, Base32-encoded. (SHA1 at
// t=20000000000 uses the errata-corrected value 65353130.)
var rfcTimes = new long[] { 59, 1111111109, 1111111111, 1234567890, 2000000000, 20000000000 };
var rfcVectors = new (string Algo, string Secret, string[] Codes)[]
{
    ("SHA1", "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
        new[] { "94287082", "07081804", "14050471", "89005924", "69279037", "65353130" }),
    ("SHA256", "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZA",
        new[] { "46119246", "68084774", "67062674", "91819424", "90698825", "77737706" }),
    ("SHA512", "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNA",
        new[] { "90693936", "25091201", "99943326", "93441116", "38618901", "47863826" }),
};
foreach (var (algo, secret, codes) in rfcVectors)
{
    var uri = Totp.ParseTotpInput(
        $"otpauth://totp/RFC:test?secret={secret}&issuer=RFC&algorithm={algo}&digits=8&period=30");
    Check($"totp rfc6238 {algo} uri parses", uri != null);
    for (int i = 0; i < rfcTimes.Length; i++)
        Check($"totp rfc6238 {algo} t={rfcTimes[i]}",
            Totp.TotpCode(uri, rfcTimes[i]) == codes[i]);
}
Check("totp 6-digit is low 6 of 8-digit",
    Totp.TotpCode("otpauth://totp/x?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&algorithm=SHA1&digits=6&period=30", 59) == "287082");
Check("totp remaining seconds",
    Totp.RemainingSeconds(rfcVectors[0].Secret, 59) == 1
    && Totp.RemainingSeconds(rfcVectors[0].Secret, 60) == 30
    && Totp.RemainingSeconds("otpauth://totp/x?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&period=60", 59) == 1);
Check("totp format code", Totp.FormatCode("123456") == "123 456" && Totp.FormatCode("12345678") == "1234 5678");

// parsing / canonicalization
Check("totp plain secret canonical",
    Totp.ParseTotpInput("jbsw y3dp-ehpk 3pxp", "demo@example.com", "Example")
    == "otpauth://totp/demo%40example.com?secret=JBSWY3DPEHPK3PXP&issuer=Example&algorithm=SHA1&digits=6&period=30");
Check("totp plain secret padded + defaults",
    Totp.ParseTotpInput("JBSWY3DPEHPK3PXP====", "GitHub")
    == "otpauth://totp/GitHub?secret=JBSWY3DPEHPK3PXP&issuer=GitHub&algorithm=SHA1&digits=6&period=30");
Check("totp uri issuer from label prefix, SHA-256 alias, period kept",
    Totp.ParseTotpInput("otpauth://totp/Issuer%20Co:alice?secret=jbswy3dpehpk3pxp&algorithm=SHA-256&digits=8&period=60")
    == "otpauth://totp/alice?secret=JBSWY3DPEHPK3PXP&issuer=Issuer%20Co&algorithm=SHA256&digits=8&period=60");
Check("totp canonical is idempotent",
    Totp.ParseTotpInput(Totp.ParseTotpInput("JBSWY3DPEHPK3PXP", "A B", "C&D")) ==
    Totp.ParseTotpInput("JBSWY3DPEHPK3PXP", "A B", "C&D"));

// invalid inputs rejected
foreach (var bad in new[]
{
    "", "   ", "not a secret!!", "JBSWY3DPEHPK3PX1", "MY======", "JBSWY3D",
    "otpauth://hotp/x?secret=JBSWY3DPEHPK3PXP&counter=1",
    "otpauth://totp/x?issuer=NoSecret",
    "otpauth://totp/x?secret=JBSWY3DPEHPK3PXP&algorithm=MD5",
    "otpauth://totp/x?secret=JBSWY3DPEHPK3PXP&digits=7",
    "otpauth://totp/x?secret=JBSWY3DPEHPK3PXP&period=5",
    "otpauth://totp/x?secret=!!!!!!!!",
    "https://example.com/?secret=JBSWY3DPEHPK3PXP",
})
    Check($"totp rejects [{bad}]", Totp.ParseTotpInput(bad) == null);
Check("totp code of invalid uri is null",
    Totp.TotpCode("garbage", 59) == null && Totp.TotpCode("", 59) == null && Totp.TotpCode(null, 59) == null);

// serialization: round-trip, clone, merge, import, entry file, hash
var totpUri = Totp.ParseTotpInput("JBSWY3DPEHPK3PXP", "alice", "Example")!;
var totpEntry = new VaultEntry
{
    Title = "带TOTP", Username = "alice", Password = "FakeTotp123!",
    Accounts = new() { new VaultAccount("alice", "FakeTotp123!") }, Totp = totpUri
};
var totpVault = new VaultData { Entries = new() { totpEntry } };
var totpBack = VaultCrypto.DecryptVault(VaultCrypto.EncryptVault(totpVault, MP), MP);
Check("totp survives encrypt/decrypt", totpBack.Entries[0].Totp == totpUri);
Check("totp json key is Totp",
    JsonSerializer.Serialize(totpEntry).Contains("\"Totp\":\"otpauth://totp/"));
Check("totp clone keeps value", WebDavSync.CloneEntry(totpEntry).Totp == totpUri);
var mergedTotp = WebDavSync.Merge(new VaultData(),
    new VaultData { Entries = new() { WebDavSync.CloneEntry(totpEntry) } });
Check("totp merge migrates to record (2.4.6)", mergedTotp.Entries[0].Totp == ""
    && mergedTotp.Totps.Count == 1 && mergedTotp.Totps[0].Totp == totpUri
    && mergedTotp.Totps[0].Id == Totp.MigratedRecordId(totpEntry.Id));
var entryFileTotp = VaultCrypto.DecryptVault(WebDavSync.EncryptEntryFile(totpEntry, MP), MP);
Check("totp entry file keeps value", entryFileTotp.Entries[0].Totp == totpUri);
var importTotpVault = new VaultData();
var importTotp = WebDavSync.ImportDecodedEntry(importTotpVault, entryFileTotp);
Check("totp import migrates to record (2.4.6)",
    importTotp.Outcome == "added" && importTotpVault.Entries[0].Totp == ""
    && importTotpVault.Totps.Count == 1 && importTotpVault.Totps[0].Totp == totpUri
    && importTotp.Record != null && importTotp.TotpRecordIds!.Count == 1);
var hashNoTotp = WebDavSync.CloneEntry(totpEntry); hashNoTotp.Totp = "";
Check("totp changes entry hash (sync notices)",
    WebDavSync.EntryHash(totpEntry) != WebDavSync.EntryHash(hashNoTotp));

// old data without Totp (and explicit null) stays compatible
var oldEntry = JsonSerializer.Deserialize<VaultEntry>(
    """{"Id":"old1","Title":"旧条目","Username":"u","Password":"p"}""")!;
oldEntry.NormalizeAccounts();
Check("old json without Totp -> empty", oldEntry.Totp == "" && oldEntry.Accounts.Count == 1);
var nullEntry = JsonSerializer.Deserialize<VaultEntry>(
    """{"Id":"old2","Title":"旧条目2","Totp":null}""")!;
nullEntry.NormalizeAccounts();
Check("json Totp null -> empty", nullEntry.Totp == "");
var oldPathVault = JsonSerializer.Deserialize<VaultData>(
    """{"Version":1,"Entries":[{"Id":"old3","Title":"旧库","Username":"u","Password":"p"}]}""")!;
foreach (var e in oldPathVault.Entries) e.NormalizeAccounts();
Check("old vault json without Totp", oldPathVault.Entries[0].Totp == "");

// TOTP page logic: create record, list sort (2.4.6 independent records)
var created = Totp.CreateTotpRecord(" GitHub ", "jbsw y3dp ehpk 3pxp");
Check("totp page create record",
    created != null && created.Name == "GitHub" && created.Account == ""
    && created.Totp == "otpauth://totp/GitHub?secret=JBSWY3DPEHPK3PXP&issuer=GitHub&algorithm=SHA1&digits=6&period=30"
    && Totp.TotpCode(created.Totp, 59) != null);
var createdUri = Totp.CreateTotpRecord("GitHub",
    "otpauth://totp/GitHub:alice?secret=JBSWY3DPEHPK3PXP&issuer=GitHub");
Check("totp page create record account from label",
    createdUri != null && createdUri.Account == "alice");
Check("totp page create rejects empty name / bad secret",
    Totp.CreateTotpRecord("", "JBSWY3DPEHPK3PXP") == null
    && Totp.CreateTotpRecord("X", "garbage!!") == null);
var totpSorted = Totp.SortedRecords(new[]
{
    new TotpRecord { Name = "zeta", Totp = totpUri },
    new TotpRecord { Name = "Alpha", Totp = totpUri },
});
Check("totp page list sorts by name",
    totpSorted.Count == 2 && totpSorted[0].Name == "Alpha" && totpSorted[1].Name == "zeta");

// 12. TOTP independent records (2.4.6): model, migration, sync, import, QR
// 12a. JSON PascalCase + encrypt roundtrip + old data compatibility
var rec1 = new TotpRecord
{
    Name = "GitHub", Account = "alice", Totp = totpUri,
    CreatedAt = DateTimeOffset.UtcNow.AddDays(-2), UpdatedAt = DateTimeOffset.UtcNow.AddDays(-1)
};
var recJson = JsonSerializer.Serialize(rec1);
Check("totp record json PascalCase", recJson.Contains("\"Id\":") && recJson.Contains("\"Name\":\"GitHub\"")
    && recJson.Contains("\"Account\":\"alice\"") && recJson.Contains("\"Totp\":\"otpauth://totp/")
    && recJson.Contains("\"CreatedAt\":") && recJson.Contains("\"UpdatedAt\":"));
var recVault = new VaultData { Totps = new() { rec1 } };
var recVaultBytes = VaultCrypto.EncryptVault(recVault, MP);
Check("totp record密文不含密钥", !Encoding.UTF8.GetString(recVaultBytes).Contains("JBSWY3DPEHPK3PXP"));
var recBack = VaultCrypto.DecryptVault(recVaultBytes, MP);
Check("totp record加密往返", recBack.Totps.Count == 1 && recBack.Totps[0].Id == rec1.Id
    && recBack.Totps[0].Name == "GitHub" && recBack.Totps[0].Account == "alice"
    && recBack.Totps[0].Totp == totpUri);
Check("vault json含Totps键", JsonSerializer.Serialize(recVault).Contains("\"Totps\":["));
var oldPathVaultNoTotps = JsonSerializer.Deserialize<VaultData>(
    """{"Version":1,"Entries":[{"Id":"o1","Title":"旧","Username":"u","Password":"p"}]}""")!;
Check("旧数据无Totps字段->空列表", oldPathVaultNoTotps.Totps != null && oldPathVaultNoTotps.Totps.Count == 0);
var oldStateNoTotp = JsonSerializer.Deserialize<SyncState>(
    """{"LastSyncedHash":"abc","EntryHashes":{}}""")!;
Check("旧syncstate无TOTP字段", oldStateNoTotp.TotpHashes.Count == 0
    && oldStateNoTotp.PendingTotpDeletions.Count == 0
    && oldStateNoTotp.PendingTotpUploads.Count == 0);

// 12b. migration: TOTP-only removed (id kept), mixed retained+cleared+bumped
var migCreated = DateTimeOffset.UtcNow.AddDays(-5);
var migUpdated = DateTimeOffset.UtcNow.AddDays(-3);
var onlyEntry = new VaultEntry
{
    Title = "纯TOTP", Category = "金融", // Category ignored
    Accounts = new() { new VaultAccount("only-user", "") },
    Totp = totpUri, CreatedAt = migCreated, UpdatedAt = migUpdated
};
var mixedEntry = new VaultEntry
{
    Title = "混合条目", Url = "https://example.com",
    Accounts = new() { new VaultAccount("mix-user", "FakeMix123!") },
    Totp = Totp.ParseTotpInput("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "mix-user", "Mixed")!,
    CreatedAt = migCreated, UpdatedAt = migUpdated
};
var labelEntry = new VaultEntry
{
    Title = "标签账号", Accounts = new() { new VaultAccount("", "") },
    Totp = "otpauth://totp/IssuerCo:label-acct?secret=JBSWY3DPEHPK3PXP&issuer=IssuerCo&algorithm=SHA1&digits=6&period=30",
    CreatedAt = migCreated, UpdatedAt = migUpdated
};
var favEntry = new VaultEntry
{
    Title = "收藏纯TOTP", Favorite = true,
    Accounts = new() { new VaultAccount("", "") }, Totp = totpUri,
    CreatedAt = migCreated, UpdatedAt = migUpdated
};
var migData = new VaultData { Entries = new() { onlyEntry, mixedEntry, labelEntry, favEntry } };
var mig = Totp.MigrateTotpRecords(migData);
var onlyRec = migData.Totps.FirstOrDefault(r => r.Name == "纯TOTP");
Check("迁移: TOTP-only移出保险库", mig.Changed
    && migData.Entries.All(e => e.Id != onlyEntry.Id)
    && mig.RemovedEntries.Any(e => e.Id == onlyEntry.Id));
Check("迁移: TOTP-only记录Id=原条目Id", onlyRec != null && onlyRec.Id == onlyEntry.Id
    && onlyRec.Account == "only-user" && onlyRec.Totp == totpUri
    && onlyRec.CreatedAt == migCreated && onlyRec.UpdatedAt == migUpdated);
var expectMixedId = VaultCrypto.Sha256Hex(Encoding.UTF8.GetBytes("totp:" + mixedEntry.Id))[..32];
var mixedRec = migData.Totps.FirstOrDefault(r => r.Name == "混合条目");
Check("迁移: 混合条目保留清Totp并bump", migData.Entries.Any(e => e.Id == mixedEntry.Id)
    && mixedEntry.Totp == "" && mixedEntry.UpdatedAt > migUpdated
    && mig.ModifiedEntryIds.Contains(mixedEntry.Id));
Check("迁移: 混合记录Id=sha256前32位", mixedRec != null && mixedRec.Id == expectMixedId
    && mixedRec.Account == "mix-user" && mixedRec.CreatedAt == migCreated);
var labelRec = migData.Totps.FirstOrDefault(r => r.Name == "标签账号");
Check("迁移: Account回退otpauth label", labelRec != null && labelRec.Account == "label-acct"
    && migData.Entries.All(e => e.Id != labelEntry.Id));
Check("迁移: 收藏条目不算TOTP-only", migData.Entries.Any(e => e.Id == favEntry.Id)
    && favEntry.Totp == "" && migData.Totps.Any(r => r.Name == "收藏纯TOTP"));
Check("迁移: 迁移后条目Totp恒空", migData.Entries.All(e => e.Totp == ""));
var mig2 = Totp.MigrateTotpRecords(migData);
Check("迁移: 幂等第二次无变化", !mig2.Changed && migData.Totps.Count == 4);
// dedup: same Id / same Name+Totp already present
var dupData = new VaultData
{
    Entries = new()
    {
        new VaultEntry { Id = "dup1", Title = "重名", Accounts = new() { new VaultAccount("", "") }, Totp = totpUri },
        new VaultEntry { Id = "dup2", Title = "同名同密钥", Accounts = new() { new VaultAccount("u", "FakeDup!") }, Totp = totpUri },
    },
    Totps = new()
    {
        new TotpRecord { Id = "dup1", Name = "已有", Totp = totpUri },
        new TotpRecord { Id = "other", Name = "同名同密钥", Totp = totpUri },
    }
};
Totp.MigrateTotpRecords(dupData);
Check("迁移: 同Id/同Name+Totp不重复建", dupData.Totps.Count == 2
    && dupData.Entries.Count == 1 && dupData.Entries[0].Totp == "");
// invalid stored Totp is preserved, not dropped
var badMigData = new VaultData
{
    Entries = new() { new VaultEntry { Title = "坏密钥", Accounts = new() { new VaultAccount("", "") }, Totp = "otpauth://totp/x?secret=BAD!" } }
};
Totp.MigrateTotpRecords(badMigData);
Check("迁移: 无效Totp也保留不丢", badMigData.Totps.Count == 1
    && badMigData.Totps[0].Totp == "otpauth://totp/x?secret=BAD!"
    && badMigData.Entries.Count == 0);

// 12c. master password re-confirmation logic (delete gate)
Check("主密码校验: 正确通过", VaultCrypto.VerifyMasterPassword("master-pass-123", "master-pass-123"));
Check("主密码校验: 错误/空/大小写拒绝",
    !VaultCrypto.VerifyMasterPassword("master-pass-124", "master-pass-123")
    && !VaultCrypto.VerifyMasterPassword("", "master-pass-123")
    && !VaultCrypto.VerifyMasterPassword(null, "master-pass-123")
    && !VaultCrypto.VerifyMasterPassword("MASTER-PASS-123", "master-pass-123")
    && !VaultCrypto.VerifyMasterPassword("master-pass-123", ""));

// 12d. TOTP sync: upload, other device download, backup contains records
var tt1 = new MockTransport();
var tStateA = new SyncState();
var syncRec = Totp.CreateTotpRecord("同步GitHub", "JBSWY3DPEHPK3PXP", "alice")!;
var tr1 = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Totps = new() { syncRec }, Nextcloud = cfg2 }, MP, tStateA, tt1);
Check("TOTP同步: 上传单文件", tr1.TotpUploaded == 1
    && tt1.Files.ContainsKey("totp/同步GitHub.mvlt")
    && tr1.Message.Contains("TOTP 上传 1"));
var totpFile = VaultCrypto.DecryptVault(tt1.Files["totp/同步GitHub.mvlt"], MP);
Check("TOTP同步: 文件Kind=totp单记录无条目无配置", totpFile.Kind == "totp"
    && totpFile.Totps.Count == 1 && totpFile.Totps[0].Id == syncRec.Id
    && totpFile.Entries.Count == 0 && totpFile.Nextcloud.AppPassword == "");
Check("TOTP同步: state记录", tStateA.TotpHashes.ContainsKey(syncRec.Id)
    && tStateA.TotpFiles[syncRec.Id] == "同步GitHub.mvlt"
    && tStateA.PendingTotpUploads.Count == 0);
var backupKey1 = tt1.Files.Keys.First(k => k.StartsWith("backup/vault-backup-"));
var backupData1 = VaultCrypto.DecryptVault(tt1.Files[backupKey1], MP);
Check("TOTP同步: 云端备份含Totps", backupData1.Totps.Count == 1
    && backupData1.Totps[0].Id == syncRec.Id);
var tr1b = await syncE.SyncEntriesAsync(cfg2, tr1.Data, MP, tStateA, tt1);
Check("TOTP同步: 无变化不传", tr1b.TotpUploaded == 0 && tr1b.TotpDownloaded == 0
    && !tr1b.Message.Contains("TOTP 上传"));
var tStateB = new SyncState(); // second device
var tr2 = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Nextcloud = cfg2 }, MP, tStateB, tt1);
Check("TOTP同步: 另一端下载", tr2.TotpDownloaded == 1 && tr2.Data.Totps.Count == 1
    && tr2.Data.Totps[0].Account == "alice"
    && Totp.TotpCode(tr2.Data.Totps[0].Totp, 59) != null);

// 12e. rename -> remote MOVE, old name gone
var renameData = tr1.Data;
renameData.Totps[0].Name = "改名GitHub";
renameData.Totps[0].UpdatedAt = DateTimeOffset.UtcNow;
var tr3 = await syncE.SyncEntriesAsync(cfg2, renameData, MP, tStateA, tt1);
Check("TOTP同步: 改名远程改名", tt1.Files.ContainsKey("totp/改名GitHub.mvlt")
    && !tt1.Files.ContainsKey("totp/同步GitHub.mvlt")
    && tt1.Files.Keys.Count(k => k.StartsWith("totp/")) == 1);
var tr3b = await syncE.SyncEntriesAsync(cfg2, tr2.Data, MP, tStateB, tt1);
Check("TOTP同步: 改名同步到另一端", tr3b.Data.Totps[0].Name == "改名GitHub");

// 12f. delete -> trash/totp-{Name} + totp-tombstone, other end deletes, no resurrect
var delData = tr3.Data;
delData.Totps.Clear();
tStateA.PendingTotpDeletions[syncRec.Id] = DateTimeOffset.UtcNow.ToString("o");
var tr4 = await syncE.SyncEntriesAsync(cfg2, delData, MP, tStateA, tt1);
Check("TOTP删除: 云端移trash+墓碑", tr4.TotpDeleted == 1
    && !tt1.Files.ContainsKey("totp/改名GitHub.mvlt")
    && tt1.Files.ContainsKey("trash/totp-改名GitHub.mvlt")
    && tt1.Files.ContainsKey("totp-tombstones/改名GitHub.mvlt")
    && tStateA.PendingTotpDeletions.Count == 0);
var totpTomb = VaultCrypto.DecryptVault(tt1.Files["totp-tombstones/改名GitHub.mvlt"], MP);
Check("TOTP删除: 墓碑Kind/DeletedId/Title", totpTomb.Kind == "totp-tombstone"
    && totpTomb.DeletedId == syncRec.Id && totpTomb.DeletedTitle == "改名GitHub"
    && totpTomb.Totps.Count == 0 && totpTomb.Entries.Count == 0);
Check("TOTP删除: trash文件可解码", VaultCrypto.DecryptVault(
    tt1.Files["trash/totp-改名GitHub.mvlt"], MP).Totps[0].Id == syncRec.Id);
var tr5 = await syncE.SyncEntriesAsync(cfg2, tr3b.Data, MP, tStateB, tt1);
Check("TOTP删除: 另一端同步删本地", tr5.TotpDeleted == 1 && tr5.Data.Totps.Count == 0);
var tr6 = await syncE.SyncEntriesAsync(cfg2, tr5.Data, MP, tStateB, tt1);
Check("TOTP删除: 不复活", tr6.Data.Totps.Count == 0
    && !tt1.Files.Keys.Any(k => k.StartsWith("totp/"))
    && tt1.Files.ContainsKey("trash/totp-改名GitHub.mvlt"));

// 12g. resurrect by importing the trash file (explicit queue beats tombstone)
var trashTotpDecoded = VaultCrypto.DecryptVault(tt1.Files["trash/totp-改名GitHub.mvlt"], MP);
var impTrash = WebDavSync.ImportDecodedEntry(tr6.Data, trashTotpDecoded);
Check("TOTP复活: 导入trash记录", impTrash.Outcome == "added"
    && tr6.Data.Totps.Any(r => r.Id == syncRec.Id));
tStateB.KnownTotpTombstones.Remove(syncRec.Id);
tStateB.PendingTotpDeletions.Remove(syncRec.Id);
tStateB.PendingTotpUploads[syncRec.Id] = DateTimeOffset.UtcNow.ToString("o");
var tr7 = await syncE.SyncEntriesAsync(cfg2, tr6.Data, MP, tStateB, tt1);
Check("TOTP复活: 上传成功墓碑清除trash保留", tr7.Data.Totps.Any(r => r.Id == syncRec.Id)
    && tt1.Files.ContainsKey("totp/改名GitHub.mvlt")
    && !tt1.Files.Keys.Any(k => k.StartsWith("totp-tombstones/"))
    && tt1.Files.ContainsKey("trash/totp-改名GitHub.mvlt"));
var tr8 = await syncE.SyncEntriesAsync(cfg2, tr4.Data, MP, tStateA, tt1);
Check("TOTP复活: 另一端同步回记录", tr8.Data.Totps.Any(r => r.Id == syncRec.Id));

// 12h. bad totp file isolated; new record + entry still upload
var foreignRec = Totp.CreateTotpRecord("外来TOTP", "JBSWY3DPEHPK3PXP")!;
tt1.Files["totp/外来TOTP.mvlt"] = WebDavSync.EncryptTotpFile(foreignRec, "other-pass-123");
var localNewRec = Totp.CreateTotpRecord("本地新TOTP", "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ")!;
var badIsoData = tr8.Data;
badIsoData.Totps.Add(localNewRec);
badIsoData.Entries.Add(Mk("隔离测试条目", "FakeIso!"));
var tr9 = await syncE.SyncEntriesAsync(cfg2, badIsoData, MP, tStateA, tt1);
Check("TOTP坏文件隔离: 其余正常上传", tt1.Files.ContainsKey("totp/本地新TOTP.mvlt")
    && tt1.Files.ContainsKey("entries/隔离测试条目.mvlt")
    && tt1.Files.ContainsKey("totp/外来TOTP.mvlt")
    && tr9.Message.Contains("跳过") && tr9.Message.Contains("totp/外来TOTP.mvlt")
    && tr9.Data.Totps.All(r => r.Id != foreignRec.Id));

// 12i. duplicate names + sanitize
var tt2 = new MockTransport();
var dupRec1 = Totp.CreateTotpRecord("同名TOTP", "JBSWY3DPEHPK3PXP")!;
var dupRec2 = Totp.CreateTotpRecord("同名TOTP", "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ")!;
var badNameRec = Totp.CreateTotpRecord("非法/字符:TOTP", "JBSWY3DPEHPK3PXP")!;
await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Totps = new() { dupRec1, dupRec2, badNameRec }, Nextcloud = cfg2 },
    MP, new SyncState(), tt2);
Check("TOTP文件名: 重名短ID+非法字符", tt2.Files.ContainsKey($"totp/同名TOTP ({dupRec1.Id[..8]}).mvlt")
    && tt2.Files.ContainsKey($"totp/同名TOTP ({dupRec2.Id[..8]}).mvlt")
    && tt2.Files.ContainsKey("totp/非法_字符_TOTP.mvlt"));

// 12j. offline pending totp upload/deletion queue and retry
var tt3 = new MockTransport();
var tStateOff = new SyncState();
var offRec = Totp.CreateTotpRecord("离线TOTP", "JBSWY3DPEHPK3PXP")!;
var offData = new VaultData { Totps = new() { offRec }, Nextcloud = cfg2 };
tt3.FailUploads = true;
bool offThrew = false;
try { await syncE.SyncEntriesAsync(cfg2, offData, MP, tStateOff, tt3); }
catch (IOException) { offThrew = true; }
Check("TOTP离线新建进待上传队列", offThrew && tStateOff.PendingTotpUploads.ContainsKey(offRec.Id));
tt3.FailUploads = false;
var trOff = await syncE.SyncEntriesAsync(cfg2, offData, MP, tStateOff, tt3);
Check("TOTP待上传联网补传", tt3.Files.ContainsKey("totp/离线TOTP.mvlt")
    && tStateOff.PendingTotpUploads.Count == 0);
var offDelData = trOff.Data;
offDelData.Totps.Clear();
tt3.FailUploads = true;
bool offDelThrew = false;
try { await syncE.SyncEntriesAsync(cfg2, offDelData, MP, tStateOff, tt3); }
catch (IOException) { offDelThrew = true; }
Check("TOTP离线删除进待删队列", offDelThrew && tStateOff.PendingTotpDeletions.ContainsKey(offRec.Id));
tt3.FailUploads = false;
await syncE.SyncEntriesAsync(cfg2, offDelData, MP, tStateOff, tt3);
Check("TOTP待删联网补传墓碑+trash", tt3.Files.ContainsKey("totp-tombstones/离线TOTP.mvlt")
    && tt3.Files.ContainsKey("trash/totp-离线TOTP.mvlt")
    && tStateOff.PendingTotpDeletions.Count == 0);

// 12k. migration inside sync: already-synced TOTP-only entry -> trash+tombstone+record upload
var tt4 = new MockTransport();
var tStateMig = new SyncState();
var syncedOnly = new VaultEntry
{
    Title = "已同步纯TOTP", Accounts = new() { new VaultAccount("synced-user", "") },
    Totp = totpUri, UpdatedAt = DateTimeOffset.UtcNow.AddHours(-2)
};
tt4.Files["entries/已同步纯TOTP.mvlt"] = WebDavSync.EncryptEntryFile(syncedOnly, MP);
tStateMig.EntryHashes[syncedOnly.Id] = WebDavSync.EntryHash(syncedOnly);
tStateMig.EntryFiles[syncedOnly.Id] = "已同步纯TOTP.mvlt";
var trMig = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { WebDavSync.CloneEntry(syncedOnly) }, Nextcloud = cfg2 },
    MP, tStateMig, tt4);
Check("同步迁移: 已同步TOTP-only条目移trash+墓碑", trMig.Data.Entries.Count == 0
    && !tt4.Files.ContainsKey("entries/已同步纯TOTP.mvlt")
    && tt4.Files.ContainsKey("trash/已同步纯TOTP.mvlt")
    && tt4.Files.ContainsKey("tombstones/已同步纯TOTP.mvlt"));
Check("同步迁移: 记录上传totp目录", trMig.Data.Totps.Count == 1
    && trMig.Data.Totps[0].Id == syncedOnly.Id
    && tt4.Files.ContainsKey("totp/已同步纯TOTP.mvlt"));
// remote old entry with Totp downloads -> migrated same round, cloud cleared
var tt5 = new MockTransport();
var remoteMixed = new VaultEntry
{
    Title = "远程混合", Accounts = new() { new VaultAccount("rm-user", "FakeRm!") },
    Totp = totpUri, UpdatedAt = DateTimeOffset.UtcNow.AddHours(-1)
};
tt5.Files["entries/远程混合.mvlt"] = WebDavSync.EncryptEntryFile(remoteMixed, MP);
var trRm = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Nextcloud = cfg2 }, MP, new SyncState(), tt5);
Check("同步迁移: 远程旧条目下载后迁移", trRm.Data.Entries.Count == 1
    && trRm.Data.Entries[0].Totp == "" && trRm.Data.Totps.Count == 1
    && trRm.Data.Totps[0].Id == Totp.MigratedRecordId(remoteMixed.Id)
    && tt5.Files.ContainsKey("totp/远程混合.mvlt")
    && VaultCrypto.DecryptVault(tt5.Files["entries/远程混合.mvlt"], MP).Entries[0].Totp == "");

// 12l. import Kind=totp / totp-tombstone / TOTP-only old entry; plaintext export
var impVault2 = new VaultData();
var impRecFile = VaultCrypto.DecryptVault(WebDavSync.EncryptTotpFile(rec1, MP), MP);
var impRec = WebDavSync.ImportDecodedEntry(impVault2, impRecFile);
Check("导入Kind=totp合并记录", impRec.Outcome == "added" && impVault2.Totps.Count == 1
    && impVault2.Entries.Count == 0 && impRec.Record!.Id == rec1.Id);
var impRecAgain = WebDavSync.ImportDecodedEntry(impVault2, impRecFile);
Check("导入Kind=totp旧版不覆盖", impRecAgain.Outcome == "kept-local" && impVault2.Totps.Count == 1);
var impTotpTomb = VaultCrypto.DecryptVault(
    WebDavSync.EncryptTotpTombstoneFile(rec1.Id, DateTimeOffset.UtcNow, MP, rec1.Name), MP);
Check("导入totp墓碑拒绝",
    WebDavSync.ImportDecodedEntry(impVault2, impTotpTomb).Outcome == "rejected");
var onlyImport = new VaultEntry
{
    Title = "导入纯TOTP", Accounts = new() { new VaultAccount("imp-user", "") }, Totp = totpUri
};
var impOnlyVault = new VaultData();
var impOnly = WebDavSync.ImportDecodedEntry(impOnlyVault,
    VaultCrypto.DecryptVault(WebDavSync.EncryptEntryFile(onlyImport, MP), MP));
Check("导入旧TOTP-only条目只建记录", impOnly.Outcome == "added"
    && impOnlyVault.Entries.Count == 0 && impOnlyVault.Totps.Count == 1
    && impOnlyVault.Totps[0].Id == onlyImport.Id
    && impOnlyVault.Totps[0].Account == "imp-user");
var plainWithTotp = PlaintextExport.Build(new VaultData
{
    Entries = new() { Mk("明文条目", "FakePlain!") },
    Totps = new() { rec1 }
});
Check("明文导出含TOTP段", plainWithTotp.Contains("== TOTP 验证 ==")
    && plainWithTotp.Contains("[GitHub]") && plainWithTotp.Contains(totpUri)
    && plainWithTotp.Contains("FakePlain!"));
Check("明文导出无记录无TOTP段",
    !PlaintextExport.Build(new VaultData { Entries = new() { Mk("x", "y") } })
        .Contains("== TOTP 验证 =="));

// 12m. QR decode sample: encode an otpauth QR with ZXing, render pixels,
// decode through Core (grayscale + BGRA + inverted + scaled/noisy variants)
string qrText = "otpauth://totp/GitHub:alice?secret=JBSWY3DPEHPK3PXP&issuer=GitHub";
var qrMatrix = new ZXing.QrCode.QRCodeWriter().encode(
    qrText, ZXing.BarcodeFormat.QR_CODE, 0, 0);
(byte[] Gray, int W, int H) RenderQr(int scale, int quiet, bool invert = false, int noise = 0)
{
    int w = (qrMatrix.Width + quiet * 2) * scale;
    int h = (qrMatrix.Height + quiet * 2) * scale;
    var gray = new byte[w * h];
    var rng = new Random(42);
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++)
        {
            int mx = x / scale - quiet, my = y / scale - quiet;
            bool black = mx >= 0 && my >= 0 && mx < qrMatrix.Width && my < qrMatrix.Height
                && qrMatrix[mx, my];
            if (invert) black = !black;
            int v = black ? 0 : 255;
            if (noise > 0) v = Math.Clamp(v + rng.Next(-noise, noise + 1), 0, 255);
            gray[y * w + x] = (byte)v;
        }
    return (gray, w, h);
}
var qr1 = RenderQr(6, 4);
Check("二维码样本解码(灰度)", QrCode.DecodeGrayscale(qr1.Gray, qr1.W, qr1.H) == qrText);
var qrBgra = new byte[qr1.W * 4 * qr1.H];
for (int i = 0; i < qr1.W * qr1.H; i++)
{
    qrBgra[i * 4] = qrBgra[i * 4 + 1] = qrBgra[i * 4 + 2] = qr1.Gray[i];
    qrBgra[i * 4 + 3] = 255;
}
Check("二维码样本解码(BGRA)", QrCode.DecodeBgra(qrBgra, qr1.W, qr1.H, qr1.W * 4) == qrText);
var qrInv = RenderQr(5, 4, invert: true);
Check("二维码样本解码(反色)", QrCode.DecodeGrayscale(qrInv.Gray, qrInv.W, qrInv.H) == qrText);
var qrNoisy = RenderQr(4, 3, noise: 40);
Check("二维码样本解码(噪声)", QrCode.DecodeGrayscale(qrNoisy.Gray, qrNoisy.W, qrNoisy.H) == qrText);
Check("二维码解码结果可建记录", Totp.CreateTotpRecord("GitHub",
    QrCode.DecodeGrayscale(qr1.Gray, qr1.W, qr1.H))?.Account == "alice");
Check("二维码无码图片返回null",
    QrCode.DecodeGrayscale(new byte[100 * 100], 100, 100) == null
    && QrCode.DecodeGrayscale(null, 0, 0) == null
    && QrCode.DecodeBgra(null, 10, 10, 40) == null);


// 13. 2.4.7: password update logic (edit pending manual sync,
// same-title upsert, old cloud version to trash, newest wins)
var t13 = new MockTransport();
var state13 = new SyncState(); var state13Peer = new SyncState();
var e13 = Mk("改密条目", "FakeOld13!");
e13.Username = "user13"; e13.Accounts = new() { new VaultAccount("user13", "FakeOld13!") };
var r13 = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { e13 }, Nextcloud = cfg2 }, MP, state13, t13);
var peer13 = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Nextcloud = cfg2 }, MP, state13Peer, t13);
Check("2.4.7 另一端先下载旧密码", peer13.Data.Entries.Count == 1
    && peer13.Data.Entries[0].Password == "FakeOld13!");
var local13 = r13.Data;
local13.Entries[0].Accounts[0].Password = "FakeNew13!";
local13.Entries[0].NormalizeAccounts();
local13.Entries[0].UpdatedAt = DateTimeOffset.UtcNow;
var auto13 = await syncE.SyncEntriesAsync(cfg2, local13, MP, state13, t13,
    uploadEdits: false);
Check("2.4.7 修改后自动轮不上传", auto13.Uploaded == 0
    && VaultCrypto.DecryptVault(t13.Files["entries/改密条目.mvlt"], MP)
        .Entries[0].Password == "FakeOld13!"
    && auto13.Data.Entries[0].Password == "FakeNew13!"
    && state13.EntryHashes[e13.Id] != WebDavSync.EntryHash(auto13.Data.Entries[0])
    && auto13.Message.Contains("待手动同步")
    && !t13.Files.ContainsKey("trash/改密条目.mvlt"));
var man13 = await syncE.SyncEntriesAsync(cfg2, auto13.Data, MP, state13, t13);
Check("2.4.7 手动同步上传新密码旧版进trash", man13.Uploaded == 1
    && VaultCrypto.DecryptVault(t13.Files["entries/改密条目.mvlt"], MP)
        .Entries[0].Password == "FakeNew13!"
    && VaultCrypto.DecryptVault(t13.Files["trash/改密条目.mvlt"], MP)
        .Entries[0].Password == "FakeOld13!"
    && t13.Log.Contains("MOVE entries/改密条目.mvlt -> trash/改密条目.mvlt"));
var peer13b = await syncE.SyncEntriesAsync(cfg2, peer13.Data, MP, state13Peer, t13);
Check("2.4.7 另一端下载新密码不重复", peer13b.Downloaded == 1
    && peer13b.Data.Entries.Count == 1
    && peer13b.Data.Entries[0].Password == "FakeNew13!");
// second password update: trash clash keeps both old versions
var local13b = man13.Data;
local13b.Entries[0].Accounts[0].Password = "FakeNewer13!";
local13b.Entries[0].NormalizeAccounts();
local13b.Entries[0].UpdatedAt = DateTimeOffset.UtcNow;
await syncE.SyncEntriesAsync(cfg2, local13b, MP, state13, t13);
Check("2.4.7 再次改密trash保留两份旧版最新为准",
    VaultCrypto.DecryptVault(t13.Files["entries/改密条目.mvlt"], MP)
        .Entries[0].Password == "FakeNewer13!"
    && t13.Files.Keys.Count(k => k.StartsWith("trash/改密条目")) == 2
    && VaultCrypto.DecryptVault(t13.Files["trash/改密条目.mvlt"], MP)
        .Entries[0].Password == "FakeOld13!");
// new entry still uploads in an automatic round
var brandNew13 = Mk("全新条目13", "FakeBrand13!");
var autoNew13 = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { man13.Data.Entries[0], brandNew13 }, Nextcloud = cfg2 },
    MP, state13, t13, uploadEdits: false);
Check("2.4.7 新建条目自动轮仍上传", autoNew13.Uploaded == 1
    && t13.Files.ContainsKey("entries/全新条目13.mvlt"));

// upsert: same title + same username overwrites, no duplicate
var upVault = new VaultData { Nextcloud = cfg2 };
var origUp = Mk("同名站", "FakeUpOld!");
origUp.Username = "alice"; origUp.Accounts = new() { new VaultAccount("alice", "FakeUpOld!") };
origUp.Url = "https://example.com"; origUp.Notes = "保留备注";
upVault.Entries.Add(origUp);
var incUp = Mk("同名站", "FakeUpNew!");
incUp.Username = "alice"; incUp.Accounts = new() { new VaultAccount("alice", "FakeUpNew!") };
var up1 = EntryUpsert.AddOrMerge(upVault, incUp);
Check("2.4.7 新建同名同账号覆盖原条目", up1.Merged
    && upVault.Entries.Count == 1
    && up1.Entry.Id == origUp.Id
    && up1.Entry.Password == "FakeUpNew!"
    && up1.Entry.Url == "https://example.com"
    && up1.Entry.Notes == "保留备注");
// same title + different username: multi-account in one entry
var incUp2 = Mk("同名站", "FakeUpBob!");
incUp2.Username = "bob"; incUp2.Accounts = new() { new VaultAccount("bob", "FakeUpBob!") };
var up2 = EntryUpsert.AddOrMerge(upVault, incUp2);
Check("2.4.7 新建同名不同账号保留多账号", up2.Merged
    && upVault.Entries.Count == 1
    && up2.Entry.Accounts.Count == 2
    && up2.Entry.Accounts.Any(a => a.Username == "alice" && a.Password == "FakeUpNew!")
    && up2.Entry.Accounts.Any(a => a.Username == "bob" && a.Password == "FakeUpBob!"));
// empty incoming password never wipes; new title is a real new entry
var incUp3 = Mk("同名站", "");
incUp3.Username = "alice"; incUp3.Accounts = new() { new VaultAccount("alice", "") };
EntryUpsert.AddOrMerge(upVault, incUp3);
var upNew = EntryUpsert.AddOrMerge(upVault, Mk("另一个站", "FakeOther13!"));
Check("2.4.7 空密码不覆盖+新标题真新建",
    upVault.Entries.First(e => e.Title == "同名站").Password == "FakeUpNew!"
    && !upNew.Merged && upVault.Entries.Count == 2);
// pre-existing duplicates consolidate into one, removed reported
var dupVault = new VaultData { Nextcloud = cfg2 };
var dupA = Mk("重复站", "FakeDupA!", DateTimeOffset.UtcNow.AddHours(-2));
dupA.Username = "carol"; dupA.Accounts = new() { new VaultAccount("carol", "FakeDupA!") };
var dupB = Mk("重复站", "FakeDupB!", DateTimeOffset.UtcNow.AddHours(-1));
dupB.Username = "carol";
dupB.Accounts = new() { new VaultAccount("carol", "FakeDupB!"), new VaultAccount("dave", "FakeDave!") };
dupVault.Entries.AddRange(new[] { dupA, dupB });
var incDup = Mk("重复站", "FakeDupNew!");
incDup.Username = "carol"; incDup.Accounts = new() { new VaultAccount("carol", "FakeDupNew!") };
var upDup = EntryUpsert.AddOrMerge(dupVault, incDup);
Check("2.4.7 已有重复条目合并清理", upDup.Merged
    && dupVault.Entries.Count == 1
    && upDup.Entry.Password == "FakeDupNew!"
    && upDup.Entry.Accounts.Any(a => a.Username == "dave" && a.Password == "FakeDave!")
    && upDup.Removed.Count == 1);

// merged overwrite end-to-end: auto round holds, manual uploads,
// peer ends with one entry and the new password
var t13b = new MockTransport();
var state13c = new SyncState(); var state13d = new SyncState();
var e13c = Mk("覆盖站", "FakeCovOld!");
e13c.Username = "erin"; e13c.Accounts = new() { new VaultAccount("erin", "FakeCovOld!") };
var r13c = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = new() { e13c }, Nextcloud = cfg2 }, MP, state13c, t13b);
var peer13c = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Nextcloud = cfg2 }, MP, state13d, t13b);
var recreate = Mk("覆盖站", "FakeCovNew!");
recreate.Username = "erin"; recreate.Accounts = new() { new VaultAccount("erin", "FakeCovNew!") };
var upCov = EntryUpsert.AddOrMerge(r13c.Data, recreate);
var autoCov = await syncE.SyncEntriesAsync(cfg2, r13c.Data, MP, state13c, t13b,
    uploadEdits: false);
Check("2.4.7 同名覆盖合并后自动轮不上传", upCov.Merged && autoCov.Uploaded == 0
    && VaultCrypto.DecryptVault(t13b.Files["entries/覆盖站.mvlt"], MP)
        .Entries[0].Password == "FakeCovOld!");
await syncE.SyncEntriesAsync(cfg2, autoCov.Data, MP, state13c, t13b);
var peer13d = await syncE.SyncEntriesAsync(cfg2, peer13c.Data, MP, state13d, t13b);
Check("2.4.7 同名覆盖手动同步后另一端新密码单条目",
    peer13d.Data.Entries.Count == 1
    && peer13d.Data.Entries[0].Password == "FakeCovNew!"
    && VaultCrypto.DecryptVault(t13b.Files["trash/覆盖站.mvlt"], MP)
        .Entries[0].Password == "FakeCovOld!");

// edits made while a sync round runs survive its result
var snap13 = new VaultData { Entries = new() { Mk("期间条目", "FakeSnapOld!") }, Nextcloud = cfg2 };
var snapId = snap13.Entries[0].Id;
var cur13 = WebDavSync.CloneVaultData(snap13);
cur13.Entries[0].Accounts[0].Password = "FakeSnapNew!";
cur13.Entries[0].NormalizeAccounts();
cur13.Entries[0].UpdatedAt = DateTimeOffset.UtcNow;
var addedDuring = Mk("期间新建", "FakeDuring!");
cur13.Entries.Add(addedDuring);
var result13 = WebDavSync.CloneVaultData(snap13);
var preserved13 = WebDavSync.PreserveLocalChangesDuringSync(snap13, cur13, result13);
Check("2.4.7 同步期间修改不被结果覆盖", preserved13.HasPendingEdits
    && preserved13.Data.Entries.First(e => e.Id == snapId).Password == "FakeSnapNew!"
    && preserved13.Data.Entries.Any(e => e.Id == addedDuring.Id));

// TOTP edit: automatic round holds, manual uploads
var t13c = new MockTransport();
var state13e = new SyncState();
var rec13 = Totp.CreateTotpRecord("改密TOTP", "JBSWY3DPEHPK3PXP")!;
var r13e = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Totps = new() { rec13 }, Nextcloud = cfg2 }, MP, state13e, t13c);
var localTotp13 = r13e.Data;
localTotp13.Totps[0].Account = "new-account";
localTotp13.Totps[0].UpdatedAt = DateTimeOffset.UtcNow;
var autoTotp13 = await syncE.SyncEntriesAsync(cfg2, localTotp13, MP, state13e, t13c,
    uploadEdits: false);
var cloudTotpAuto = VaultCrypto.DecryptVault(t13c.Files["totp/改密TOTP.mvlt"], MP);
var manTotp13 = await syncE.SyncEntriesAsync(cfg2, autoTotp13.Data, MP, state13e, t13c);
var cloudTotpMan = VaultCrypto.DecryptVault(t13c.Files["totp/改密TOTP.mvlt"], MP);
Check("2.4.7 TOTP修改自动轮不上传手动才传", autoTotp13.TotpUploaded == 0
    && cloudTotpAuto.Totps[0].Account != "new-account"
    && manTotp13.TotpUploaded == 1
    && cloudTotpMan.Totps[0].Account == "new-account");

// 14. 2.4.8 sync speed: etag skip, daily backup, parallel uploads
Check("2.4.8 整库备份到期判断",
    WebDavSync.CloudBackupDue(null, DateTimeOffset.Now)
    && !WebDavSync.CloudBackupDue(DateTimeOffset.Now.AddHours(-23), DateTimeOffset.Now)
    && WebDavSync.CloudBackupDue(DateTimeOffset.Now.AddHours(-25), DateTimeOffset.Now)
    && WebDavSync.CloudBackupDue(DateTimeOffset.Now.AddDays(3), DateTimeOffset.Now));
var t14 = new MockTransport();
var state14 = new SyncState();
var entries14 = Enumerable.Range(0, 8).Select(i => Mk($"加速条目{i}", $"FakeFast{i}!")).ToList();
var rec14 = Totp.CreateTotpRecord("加速TOTP", "JBSWY3DPEHPK3PXP")!;
var r14 = await syncE.SyncEntriesAsync(cfg2,
    new VaultData { Entries = entries14, Totps = new() { rec14 }, Nextcloud = cfg2 },
    MP, state14, t14);
Check("2.4.8 并行上传全部落地", r14.Uploaded == 8 && r14.TotpUploaded == 1
    && t14.Files.Keys.Count(k => k.StartsWith("entries/")) == 8
    && t14.Files.ContainsKey("totp/加速TOTP.mvlt")
    && t14.Files.Keys.Count(k => k.StartsWith("backup/vault-backup-")) == 1
    && state14.LastCloudBackupAt != null);
// delete one entry + the TOTP record: tombstones created, but the
// whole-vault backup is NOT refreshed again the same day.
var local14 = r14.Data;
local14.Entries.RemoveAll(e => e.Title == "加速条目0");
local14.Totps.Clear();
t14.Log.Clear();
var r14b = await syncE.SyncEntriesAsync(cfg2, local14, MP, state14, t14);
Check("2.4.8 单条删除照常同步+整库备份一天一次",
    r14b.Deleted == 1 && r14b.TotpDeleted == 1
    && t14.Files.ContainsKey("tombstones/加速条目0.mvlt")
    && t14.Files.ContainsKey("totp-tombstones/加速TOTP.mvlt")
    && t14.Files.Keys.Count(k => k.StartsWith("backup/vault-backup-")) == 1
    && !t14.Log.Any(l => l == "LIST backup")
    && r14b.Message.Contains("整库备份一天一次"));
// steady state: entries, tombstones and TOTP tombstones all etag-skip,
// so an unchanged round downloads nothing at all.
t14.Log.Clear();
var r14c = await syncE.SyncEntriesAsync(cfg2, r14b.Data, MP, state14, t14);
Check("2.4.8 稳态无变更零下载",
    r14c.Uploaded == 0 && r14c.Downloaded == 0 && r14c.Deleted == 0
    && !t14.Log.Any(l => l.StartsWith("GET "))
    && !t14.Log.Any(l => l.StartsWith("PUT ")));
// next day: a changed round refreshes the whole-vault backup again.
state14.LastCloudBackupAt = DateTimeOffset.Now.AddDays(-1).AddMinutes(-1);
var local14d = r14c.Data;
local14d.Entries[0].Password = "FakeFastNew!";
local14d.Entries[0].Accounts[0].Password = "FakeFastNew!";
local14d.Entries[0].UpdatedAt = DateTimeOffset.UtcNow;
var backupsBefore14 = t14.Files.Keys.Count(k => k.StartsWith("backup/vault-backup-"));
var r14d = await syncE.SyncEntriesAsync(cfg2, local14d, MP, state14, t14);
Check("2.4.8 满一天后整库备份刷新+旧版进trash",
    r14d.Uploaded == 1
    && t14.Files.Keys.Any(k => k.StartsWith("trash/加速条目"))
    && t14.Files.Keys.Count(k => k.StartsWith("backup/vault-backup-")) >= backupsBefore14
    && state14.LastCloudBackupAt > DateTimeOffset.Now.AddMinutes(-5));
// real transport: repeated uploads do not re-MKCOL ensured dirs
var store14 = new Dictionary<string, byte[]>();
var handler14 = new MockDavHandler(store14);
var sync14 = new WebDavSync(new HttpClient(handler14));
var state14w = new SyncState();
var entries14w = Enumerable.Range(0, 5).Select(i => Mk($"传输条目{i}", $"FakeW{i}!")).ToList();
var r14w = await sync14.SyncEntriesAsync(cfg2,
    new VaultData { Entries = entries14w, Nextcloud = cfg2 }, MP, state14w);
var mkcol14 = handler14.Log.Count(l => l.StartsWith("MKCOL "));
Check("2.4.8 WebDAV建目录只做一次", r14w.Uploaded == 5 && mkcol14 <= 7);
var r14w2 = await sync14.SyncEntriesAsync(cfg2, r14w.Data, MP, state14w);
Check("2.4.8 WebDAV稳态轮零MKCOL零下载",
    r14w2.Uploaded == 0
    && handler14.Log.Count(l => l.StartsWith("MKCOL ")) == mkcol14);


// 15. legacy MalanVault path correction + gateway retry (2.4.10)
Check("2.4.10 旧路径 MalanVault/vault.mvlt 纠正",
    NextcloudConfig.NormalizeRemotePath("MalanVault/vault.mvlt") == "SevenfVault/vault.mvlt");
Check("2.4.10 旧路径保留文件名/子目录/大小写/前导斜杠",
    NextcloudConfig.NormalizeRemotePath("/malanvault/custom.mvlt") == "SevenfVault/custom.mvlt"
    && NextcloudConfig.NormalizeRemotePath("MalanVault/sub/x.mvlt") == "SevenfVault/sub/x.mvlt"
    && NextcloudConfig.NormalizeRemotePath(@"MalanVault\vault.mvlt") == "SevenfVault/vault.mvlt"
    && NextcloudConfig.NormalizeRemotePath("MalanVault") == "SevenfVault/vault.mvlt");
Check("2.4.10 自定义/新路径不改,空走默认",
    NextcloudConfig.NormalizeRemotePath("MyVault/vault.mvlt") == "MyVault/vault.mvlt"
    && NextcloudConfig.NormalizeRemotePath("SevenfVault/vault.mvlt") == "SevenfVault/vault.mvlt"
    && NextcloudConfig.NormalizeRemotePath("") == "SevenfVault/vault.mvlt"
    && NextcloudConfig.NormalizeRemotePath(null) == "SevenfVault/vault.mvlt");
{
    var oldCfg = new NextcloudConfig { ServerUrl = "https://cloud.example.com", Username = "malan",
        AppPassword = "fake-app-pass", RemotePath = "MalanVault/vault.mvlt" };
    var url = WebDavSync.BuildFileUrl(oldCfg);
    Check("2.4.10 BuildFileUrl 纠正旧路径并写回配置",
        url == "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/vault.mvlt"
        && oldCfg.RemotePath == "SevenfVault/vault.mvlt");
    var legacyPathVault2410 = new VaultData { Nextcloud = new NextcloudConfig { RemotePath = "MalanVault/keep.mvlt" } };
    var roundTrip = VaultCrypto.DecryptVault(
        VaultCrypto.EncryptVault(legacyPathVault2410, "master-pass-123"), "master-pass-123");
    Check("2.4.10 解密旧保险库自动纠正路径保留文件名",
        roundTrip.Nextcloud.RemotePath == "SevenfVault/keep.mvlt");
    // entry sync with an old-path config lands under SevenfVault/, never MalanVault/
    var storeOld = new Dictionary<string, byte[]>();
    var handlerOld = new MockDavHandler(storeOld);
    var syncOld = new WebDavSync(new HttpClient(handlerOld));
    var cfgOldSync = new NextcloudConfig { Enabled = true, ServerUrl = "https://cloud.example.com",
        Username = "malan", AppPassword = "fake-app-pass", RemotePath = "MalanVault/vault.mvlt" };
    var rOld = await syncOld.SyncEntriesAsync(cfgOldSync,
        new VaultData { Entries = new() { Mk("旧路径条目", "FakeOld!") }, Nextcloud = cfgOldSync },
        MP, new SyncState());
    Check("2.4.10 条目同步旧配置落 SevenfVault 目录",
        rOld.Uploaded == 1 && cfgOldSync.RemotePath == "SevenfVault/vault.mvlt"
        && storeOld.Keys.Any(k => k.Contains("/SevenfVault/entries/"))
        && !storeOld.Keys.Any(k => k.Contains("MalanVault"))
        && !handlerOld.Log.Any(l => l.Contains("MalanVault")));
}

Check("2.4.10 目录式路径 SevenfVault/ 补文件名",
    NextcloudConfig.NormalizeRemotePath("SevenfVault/") == "SevenfVault/vault.mvlt"
    && NextcloudConfig.NormalizeRemotePath("SevenfVault") == "SevenfVault/vault.mvlt"
    && NextcloudConfig.NormalizeRemotePath("SevenfVault//") == "SevenfVault/vault.mvlt"
    && NextcloudConfig.NormalizeRemotePath("MalanVault/") == "SevenfVault/vault.mvlt"
    && NextcloudConfig.NormalizeRemotePath("vault.mvlt") == "SevenfVault/vault.mvlt"
    && NextcloudConfig.NormalizeRemotePath("MyDir/") == "MyDir/vault.mvlt");
{
    // Regression (screenshot): RemotePath "SevenfVault/" made
    // MKCOL .../files/admin/backup (base prefix lost). Every
    // sub-directory must be created under SevenfVault/.
    var dirCfg = new NextcloudConfig { Enabled = true, ServerUrl = "https://cloud.example.com",
        Username = "admin", AppPassword = "fake-app-pass", RemotePath = "SevenfVault/" };
    Check("2.4.10 SevenfVault/ 文件URL完整路径",
        WebDavSync.BuildFileUrl(dirCfg)
            == "https://cloud.example.com/remote.php/dav/files/admin/SevenfVault/vault.mvlt"
        && dirCfg.RemotePath == "SevenfVault/vault.mvlt");
    var hDir = new GatewayHandler(Enumerable.Repeat(0, 20));
    var syncDir = new WebDavSync(new HttpClient(hDir));
    var transportDir = syncDir.CreateTransport(dirCfg);
    foreach (var sub in new[] { "entries", "tombstones", "trash", "backup", "totp", "totp-tombstones" })
        await transportDir.EnsureDirAsync(sub);
    var expectMkcol = new[] { "SevenfVault", "SevenfVault/entries", "SevenfVault/tombstones",
            "SevenfVault/trash", "SevenfVault/backup", "SevenfVault/totp", "SevenfVault/totp-tombstones" }
        .Select(d => $"MKCOL /remote.php/dav/files/admin/{d}").ToArray();
    Check("2.4.10 子目录MKCOL完整路径全在SevenfVault下",
        hDir.Log.SequenceEqual(expectMkcol));
    // Full entry sync from the screenshot config: nothing at DAV root.
    var storeDir = new Dictionary<string, byte[]>();
    var handlerDir = new MockDavHandler(storeDir);
    var syncDir2 = new WebDavSync(new HttpClient(handlerDir));
    var cfgDirSync = new NextcloudConfig { Enabled = true, ServerUrl = "https://cloud.example.com",
        Username = "malan", AppPassword = "fake-app-pass", RemotePath = "SevenfVault/" };
    var rDir = await syncDir2.SyncEntriesAsync(cfgDirSync,
        new VaultData { Entries = new() { Mk("目录回归条目", "FakeDir!") }, Nextcloud = cfgDirSync },
        MP, new SyncState());
    Check("2.4.10 SevenfVault/ 条目同步无根目录backup/entries",
        rDir.Uploaded == 1 && cfgDirSync.RemotePath == "SevenfVault/vault.mvlt"
        && storeDir.Keys.All(k => k.StartsWith("/remote.php/dav/files/malan/SevenfVault/"))
        && handlerDir.Log.Contains("MKCOL /remote.php/dav/files/malan/SevenfVault/backup")
        && handlerDir.Log.Contains("MKCOL /remote.php/dav/files/malan/SevenfVault/entries")
        && !handlerDir.Log.Any(l => l == "MKCOL /remote.php/dav/files/malan/backup"
            || l == "MKCOL /remote.php/dav/files/malan/entries"
            || l == "MKCOL /remote.php/dav/files/malan/trash"
            || l == "MKCOL /remote.php/dav/files/malan/totp"));
}

{
    // Settings sub-pages: one row of tab cards (source regression;
    // Program.cs is not compiled into Tests).
    var uiSrc = File.ReadAllText("MalanVault/Program.cs");
    Check("TOTP删除两步:主密码验证后确认弹窗",
        uiSrc.Contains("确认删除 TOTP「{record.Name}」")
        && uiSrc.Contains("Btn(\"确认删除\", Danger)")
        && uiSrc.Contains("if (!verified) return false;")
        && uiSrc.IndexOf("TryVerify") < uiSrc.IndexOf("确认删除 TOTP「{record.Name}」"));
    Check("2.4.10 设置三子页顶部一行标签卡",
        uiSrc.Contains("(\"sync\", \"同步设置\", ncPanel)")
        && uiSrc.Contains("(\"app\", \"应用设置\", settingsPanel)")
        && uiSrc.Contains("(\"backup\", \"备份与解码\", backupPanel)")
        && uiSrc.Contains("ColumnDefinitions(\"*,*,*\")")
        && uiSrc.Contains("SelectSettingsTab(tab.Key)")
        && uiSrc.Contains("Children = { settingsHead, tabRow, tabHost }")
        && !uiSrc.Contains("ncExpander") && !uiSrc.Contains("settingsExpander")
        && !uiSrc.Contains("backupExpander"));
    Check("2.4.10 悬浮窗收缩一行+应用icon代锁",
        uiSrc.Contains("SetCollapsed(!_collapsed)")
        && uiSrc.Contains("_body.IsVisible = !collapsed")
        && uiSrc.Contains("SizeToContent = SizeToContent.Height")
        && uiSrc.Contains("avares://SevenfVault/app-icon.png")
        && !uiSrc.Contains("🔒") && !uiSrc.Contains("🔓")
        && !uiSrc.Contains("⠿ 拖动")
        && uiSrc.Contains("ChromeCaptionButton(")
        && uiSrc.Contains("b.Background = Brushes.Transparent")
        && uiSrc.Contains("SetPinned(!_pinned)")
        && uiSrc.Contains("Topmost = pinned")
        && uiSrc.Contains("CaptionPin"));
}
{
    var origDelay = WebDavSync.GatewayRetryDelay;
    WebDavSync.GatewayRetryDelay = _ => TimeSpan.Zero; // no real backoff in tests
    try
    {
        var gwCfg = new NextcloudConfig { Enabled = true, ServerUrl = "https://cloud.example.com",
            Username = "malan", AppPassword = "fake-app-pass", RemotePath = "MalanVault/vault.mvlt" };
        // MKCOL: 502, 503 then success (x2 dirs) -> no throw, 4 requests, corrected path
        var h1 = new GatewayHandler(new[] { 502, 503, 0, 0 });
        var syncGw1 = new WebDavSync(new HttpClient(h1));
        await syncGw1.CreateTransport(gwCfg).EnsureDirAsync("entries");
        Check("2.4.10 建目录 502/503 退避重试后成功",
            h1.Log.Count == 4 && h1.Log.All(l => l.Contains("/SevenfVault"))
            && !h1.Log.Any(l => l.Contains("MalanVault")));
        // persistent 502: exactly 3 attempts, clear gateway message
        var h2 = new GatewayHandler(new[] { 502, 502, 502, 502 });
        var syncGw2 = new WebDavSync(new HttpClient(h2));
        string gwMsg = "";
        try { await syncGw2.CreateTransport(gwCfg).EnsureDirAsync("entries"); }
        catch (InvalidOperationException ex) { gwMsg = ex.Message; }
        Check("2.4.10 建目录持续502重试3次后明确报错",
            h2.Log.Count == 3
            && gwMsg.Contains("建目录失败") && gwMsg.Contains("服务器网关错误（HTTP 502）")
            && gwMsg.Contains("不是账号密码问题") && gwMsg.Contains("稍后重试")
            && gwMsg.Contains("检查 Nextcloud 服务/反向代理")
            && gwMsg.Contains("/SevenfVault") && !gwMsg.Contains("MalanVault"));
        // GET download: 504 twice then 404 (first sync) -> null, not an error
        var h3 = new GatewayHandler(new[] { 504, 504, 0 });
        var syncGw3 = new WebDavSync(new HttpClient(h3));
        var (dlBytes, _) = await syncGw3.DownloadAsync(gwCfg);
        Check("2.4.10 下载 504 重试后 404 按首次同步处理",
            dlBytes == null && h3.Log.Count == 3);
        // PUT upload: MKCOL ok, PUT 502 then 201; body resent intact
        var h4 = new GatewayHandler(new[] { 0, 502, 0 });
        var syncGw4 = new WebDavSync(new HttpClient(h4));
        var putBytes = Encoding.UTF8.GetBytes("fake-vault-bytes");
        var etag = await syncGw4.UploadAsync(gwCfg, putBytes);
        Check("2.4.10 上传 PUT 502 重试且内容完整重发",
            etag.Length > 0 && h4.Log.Count == 3
            && h4.Bodies.Count == 2 && h4.Bodies.All(b => b.SequenceEqual(putBytes)));
        // 401 is not a gateway error: no retry, auth message kept
        var h5 = new GatewayHandler(new[] { 401, 0 });
        var syncGw5 = new WebDavSync(new HttpClient(h5));
        string authMsg = "";
        try { await syncGw5.DownloadAsync(gwCfg); }
        catch (InvalidOperationException ex) { authMsg = ex.Message; }
        Check("2.4.10 401 不重试且仍报认证失败",
            h5.Log.Count == 1 && authMsg.Contains("认证失败（HTTP 401）"));
    }
    finally { WebDavSync.GatewayRetryDelay = origDelay; }
}

// 16. floating-window switch + full-width account card (2.4.11)
{
    var st = new FloatingModeState();
    Check("2.4.11 悬浮开关初始:关/主显示/任务栏在/托盘在",
        !st.FloatingOn && st.MainVisible && st.MainInTaskbar && st.TrayVisible);
    st.TurnOn();
    Check("2.4.11 开悬浮:主隐藏/任务栏不显示/托盘在",
        st.FloatingOn && !st.MainVisible && !st.MainInTaskbar && st.TrayVisible);
    st.TurnOn();
    Check("2.4.11 重复开幂等", st.FloatingOn && !st.MainVisible && !st.MainInTaskbar);
    st.TurnOff();
    Check("2.4.11 关悬浮:主恢复/任务栏恢复/托盘在",
        !st.FloatingOn && st.MainVisible && st.MainInTaskbar && st.TrayVisible);
    st.Toggle();
    bool toggledOn = st.FloatingOn && !st.MainVisible;
    st.Toggle();
    Check("2.4.11 Toggle 开关往返", toggledOn && !st.FloatingOn && st.MainVisible && st.MainInTaskbar);

    var ui = File.ReadAllText("MalanVault/Program.cs");
    Check("2.4.12 箭头开关在标题栏最小化左边,内容区无第二个",
        ui.Contains("CaptionArrow")
        && ui.Contains("M1.5 10.5 L10.5 1.5 M4 1.5 H10.5 V8")
        && ui.Contains("Grid.SetColumn(_titleFloatBtn, 1)")
        && ui.Contains("Grid.SetColumn(minBtn, 2)")
        && ui.Contains("Grid.SetColumn(_titleMaxBtn, 3)")
        && ui.Contains("Grid.SetColumn(closeBtn, 4)")
        && !ui.Contains("FloatingToggleButton()")
        && ui.Contains("ExtendClientAreaToDecorationsHint = true")
        && ui.Contains("ExtendClientAreaChromeHints.NoChrome")
        && ui.Contains("BeginMoveDrag(e)")
        && ui.Contains("e.ClickCount == 2"));
    Check("2.4.11 开悬浮隐藏主界面+任务栏,关恢复",
        ui.Contains("ShowInTaskbar = false")
        && ui.Contains("Hide();")
        && ui.Contains("public void EnterFloatingMode()")
        && ui.Contains("public void ExitFloatingMode()")
        && ui.Contains("ShowInTaskbar = true"));
    Check("2.4.11 托盘菜单显示主界面/开关悬浮/锁定/退出",
        ui.Contains("\"显示主界面\"")
        && ui.Contains("\"关闭悬浮窗\"")
        && ui.Contains("\"开启悬浮窗\"")
        && ui.Contains("LockFromFloating()"));
    Check("2.4.11 设置开关与箭头按钮同步,解锁不常驻悬浮",
        ui.Contains("悬浮窗模式（开启后主界面隐藏到托盘）")
        && ui.Contains("if (_settings.ShowFloating && !_floatingMode.FloatingOn) EnterFloatingMode()")
        && !ui.Contains("if (_settings.ShowFloating) ShowFloating();"));
    Check("2.4.13 悬浮条无文字三键Chrome标准居中等距透明",
        ui.Contains("CaptionChevronDown")
        && ui.Contains("M1 4 L6 8 L11 4")
        && ui.Contains("RefreshCollapseButton()") && ui.Contains("MainWindow.CaptionChevronDown")
        && !ui.Contains("_status")
        && !ui.Contains("FloatText(\"SevenfVault\", 14, true)")
        && ui.Contains("MainWindow.ChromeCaptionButton(")
        && ui.Contains("MainWindow.CaptionClose, \"关闭悬浮窗，恢复主界面\"")
        && ui.Contains("SizeToContent = SizeToContent.Height"));
    Check("2.4.11 界面可见文字全SevenfVault无MalanVault",
        ui.Contains("Title = \"SevenfVault 密码管理器\"")
        && ui.Contains("Title = \"SevenfVault 悬浮窗\"")
        && ui.Contains("ToolTipText = \"SevenfVault 密码管理器\"")
        && ui.Contains("SevenfVault（悬浮窗模式）")
        && !ui.Contains("\"MalanVault 密码管理器\"")
        && !ui.Contains("\"MalanVault 悬浮窗\""));
    Check("2.4.11 新建/编辑账号卡全宽对齐",
        ui.Contains("var accCard = new Border")
        && !ui.Contains("accExpander")
        && ui.Contains("editHead, title, accCard,")
        && ui.Contains("HorizontalAlignment = HorizontalAlignment.Stretch"));
}

// 17. add-account crash fix + pin position lock (2.4.12)
{
    var ui = File.ReadAllText("MalanVault/Program.cs");
    Check("2.4.12 添加账号重建前摘下旧父级防闪退",
        ui.Contains("DetachFromParent(oldUser)")
        && ui.Contains("DetachFromParent(oldPw)")
        && ui.Contains("case Panel panel: panel.Children.Remove(c)")
        && ui.Contains("accRows.Add((Input(\"用户名 / 邮箱\"), Input(\"密码\")))")
        && ui.Contains("ADD_ACCOUNT_TEST=PASS"));
    Check("2.4.12 图钉锁位置+置顶,解锁可拖,状态记住",
        ui.Contains("public bool FloatingPinned { get; set; } = true")
        && ui.Contains("if (_pinned) return; // 锁定位置: drag does nothing")
        && ui.Contains("Topmost = pinned")
        && ui.Contains("CanResize = false; // fixed width, height auto; pin locks position")
        && ui.Contains("_onPinChanged?.Invoke(pinned)")
        && ui.Contains("_settings.FloatingPinned = pinned; SaveSettings()")
        && ui.Contains("MainWindow.CaptionPin, Brushes.Black, solid: true")
        && ui.Contains("CaptionPinOff"));
    Check("2.4.12 未解锁标题栏箭头禁用不闪退",
        ui.Contains("_titleFloatBtn.IsEnabled = enabled")
        && ui.Contains("SetTitleFloatEnabled(false)")
        && ui.Contains("if (_data == null) return; // locked: unlock first"));
    // 18. Chrome-standard caption bar (2.4.13): white bar, 46x32
    // buttons, 10px 1px glyphs, gray hover, red close hover,
    // dialogs share the same bar, floating header untouched.
    Check("2.4.13 标题栏Chrome标准:白底46x32小细图标",
        ui.Contains("CaptionBg") && ui.Contains("#FFFFFF")
        && !ui.Contains("#1F2A2E\"));\n    private static readonly IBrush CaptionHover")
        && ui.Contains("Width = 46, Height = 32")
        && ui.Contains("Width = 12, Height = 12, Stretch = Stretch.None")
        && ui.Contains("StrokeThickness = 1.2")
        && ui.Contains("CaptionMinus = \"M1 6.5 H11\"")
        && ui.Contains("CaptionSquare = \"M1.5 1.5 H10.5 V10.5 H1.5 Z\"")
        && ui.Contains("CaptionClose = \"M1 1 L11 11 M11 1 L1 11\"")
        && ui.Contains("CaptionRestore")
        && ui.Contains("max ? CaptionRestore : CaptionSquare")
        && ui.Contains("new RowDefinitions(\"32,*\")")
        && ui.Contains("ExtendClientAreaTitleBarHeightHint = 32"));
    Check("2.4.13 悬停浅灰/关闭红底白叉/未解锁灰",
        ui.Contains("#E5E5E5") && ui.Contains("#E81123")
        && ui.Contains("close ? CaptionCloseHover : CaptionHover")
        && ui.Contains("if (close) glyph.Stroke = Brushes.White")
        && ui.Contains("#A8A8A8")
        && ui.Contains("CaptionGlyphDisabled"));
    Check("2.4.13 弹窗统一Chrome标题栏只留关闭键",
        ui.Contains("private void ChromeDialog(Window dlg, Control content,")
        && ui.Contains("ChromeDialog(dlg, editGrid, scrollContent: false)")
        && ui.Contains("ChromeDialog(dlg, panel)")
        && ui.Split("ChromeDialog(dlg,").Length - 1 >= 7
        && !ui.Contains("dlg.Content = new")
        && !ui.Contains("dlg.Content = panel")
        && !ui.Contains("dlg.Content = editGrid"));
    Check("2.4.13 悬浮窗无系统标题栏只一排",
        ui.Contains("SystemDecorations = SystemDecorations.None")
        && ui.Contains("ExtendClientAreaChromeHints.NoChrome")
        && ui.Split("ChromeCaptionButton(").Length - 1 >= 4);
    Check("2.4.13 Chrome竖直图钉:锁定实心/未锁斜杠",
        ui.Contains("CaptionPin =")
        && ui.Contains("M3.2 1.2 H8.8 V3.4 L7.4 5.2 V6.4 H8.6 V7.8 H6.6 L6 10.8")
        && ui.Contains("CaptionPinOff = CaptionPin + \" M2 10 L10 2\"")
        && ui.Contains("solid: true"));
    Check("2.4.13 全部图标统一12框1.2线宽",
        ui.Contains("Width = 12, Height = 12")
        && ui.Contains("StrokeThickness = 1.2")
        && !ui.Contains("MainWindow.LineIcon(\n            MainWindow.IconChevronFlatUp")
        && ui.Contains("CaptionChevronUp = \"M1 8 L6 4 L11 8\""));
}

// 19. Floating window rework (2.4.14): empty search shows no
// entries, name-only search, tap-to-expand copy rows, plain
// quick-add password + copy, "+" beside search, no open/lock
// buttons, drag clamped to the monitor working area.
{
    var entries = new List<VaultEntry>
    {
        new() { Title = "示例邮箱", Username = "demo@example.com", Password = "Fake1!",
                Favorite = true,
                Accounts = new() { new VaultAccount("demo@example.com", "Fake1!"),
                                   new VaultAccount("work@example.com", "Fake2!") } },
        new() { Title = "示例银行", Username = "demo-bank", Password = "Fake3!" },
        new() { Title = "Apple", Username = "apple-user", Password = "Fake4!" },
    };
    Check("2.4.14 悬浮搜索框为空不显示任何条目",
        FloatingSearch.Search(entries, "").Count == 0
        && FloatingSearch.Search(entries, "   ").Count == 0
        && FloatingSearch.Search(entries, null).Count == 0);
    Check("2.4.14 悬浮搜索只按名称,账号不匹配",
        FloatingSearch.Search(entries, "示例").Count == 2
        && FloatingSearch.Search(entries, "demo@example").Count == 0
        && FloatingSearch.Search(entries, "demo-bank").Count == 0);
    Check("2.4.14 悬浮搜索大小写/全角归一,收藏优先",
        FloatingSearch.Search(entries, "apple").Count == 1
        && FloatingSearch.Search(entries, "ＡＰＰＬＥ").Count == 1
        && FloatingSearch.Search(entries, "示例")[0].Title == "示例邮箱");
    // Edge clamp: work area 0,0 1920x1040, window 310x200.
    Check("2.4.14 边缘限制:四边拖出都被拉回",
        FloatingBounds.Clamp(-50, 100, 310, 200, 0, 0, 1920, 1040) == (0, 100)
        && FloatingBounds.Clamp(1800, 100, 310, 200, 0, 0, 1920, 1040) == (1610, 100)
        && FloatingBounds.Clamp(100, -20, 310, 200, 0, 0, 1920, 1040) == (100, 0)
        && FloatingBounds.Clamp(100, 950, 310, 200, 0, 0, 1920, 1040) == (100, 840));
    Check("2.4.14 边缘限制:区内不动,副屏偏移,超大窗钉左上",
        FloatingBounds.Clamp(500, 400, 310, 200, 0, 0, 1920, 1040) == (500, 400)
        && FloatingBounds.Clamp(1900, 100, 310, 200, 1920, 0, 1920, 1040) == (1920, 100)
        && FloatingBounds.Clamp(100, 100, 2500, 200, 0, 0, 1920, 1040) == (0, 100));
    var ui = File.ReadAllText("MalanVault/Program.cs");
    Check("2.4.14 快速添加密码明文+右侧复制键",
        ui.Contains("_qaPass = FloatInput(\"密码\"); // plain text, never masked")
        && !ui.Contains("FloatInput(\"密码\", true)")
        && ui.Contains("FloatCopyBtn(\"复制密码\", () => _qaPass.Text")
        && ui.Contains("Grid.SetColumn(qaCopy, 1)"));
    Check("2.4.14 快速添加入口是搜索框旁+符号无文字",
        ui.Contains("MainWindow.IconBtn(MainWindow.IconPlus, \"快速添加\")")
        && ui.Contains("Grid.SetColumn(_search, 0); Grid.SetColumn(_plusBtn, 1)")
        && !ui.Contains("FloatBtn(\"快速添加\""));
    Check("2.4.14 无打开主窗口/锁定按钮",
        !ui.Contains("FloatBtn(\"打开主窗口\")")
        && !ui.Contains("FloatBtn(\"锁定\")")
        && !ui.Contains("_main.BringToFront();\n        var lockBtn"));
    Check("2.4.14 空搜索列表隐藏+高度自适应收缩",
        ui.Contains("SizeToContent = SizeToContent.Height")
        && ui.Contains("_listScroll.IsVisible = false")
        && ui.Contains("FloatingSearch.Search(_main.Data.Entries, q)"));
    Check("2.4.14 条目点击展开账号密码明文各带复制",
        ui.Contains("_expandedId = expanded ? null : e.Id")
        && ui.Contains("ValueRow(\"账号\", acc.Username, \"已复制账号\")")
        && ui.Contains("ValueRow(\"密码\", acc.Password, \"已复制密码\")")
        && ui.Contains("await _main.CopyFromFloating(text)"));
    Check("2.4.14 拖动边缘限制接线:PositionChanged+工作区clamp",
        ui.Contains("UpdateBottomAnchor()") && ui.Contains("ClampToWorkArea();")
        && ui.Contains("Screens.ScreenFromWindow(this)")
        && ui.Contains("screen.WorkingArea")
        && ui.Contains("FloatingBounds.Clamp(")
        && ui.Contains("if (_pinned) return; // 锁定位置: drag does nothing"));
}

// 20. Scrolling fix (2.4.15): vault list was inside a
// StackPanel, measured with infinite height, so it never
// scrolled and entries below the window were unreachable.
// Left column is now a Grid star row; every page/dialog uses
// the standard MakeScroll container.
{
    var ui = File.ReadAllText("MalanVault/Program.cs");
    Check("2.4.15 保险库左栏Grid星行承载列表(非StackPanel)",
        ui.Contains("RowDefinitions = new RowDefinitions(\"Auto,Auto,Auto,*\")")
        && ui.Contains("Grid.SetRow(scroll, 3)")
        && !ui.Contains("var left = new StackPanel"));
    Check("2.4.15 搜索分类固定不随列表滚动",
        ui.Contains("Grid.SetRow(head, 0)")
        && ui.Contains("Grid.SetRow(searchRow, 1)")
        && ui.Contains("Grid.SetRow(_catPanel, 2)"));
    Check("2.4.15 标准滚动容器:纵向Auto横向关滚动条常显",
        ui.Contains("internal static ScrollViewer MakeScroll")
        && ui.Contains("VerticalScrollBarVisibility = ScrollBarVisibility.Auto")
        && ui.Contains("HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled")
        && ui.Contains("AllowAutoHide = false"));
    Check("2.4.15 详情/TOTP/设置/侧栏/编辑弹窗全走MakeScroll",
        ui.Contains("_detailPanel.Children.Add(MakeScroll(panel))")
        && ui.Contains("return MakeScroll(panel);")
        && ui.Contains("return MakeScroll(new StackPanel")
        && ui.Contains("Child = MakeScroll(stack)")
        && ui.Contains("var editScroll = MakeScroll("));
    Check("2.4.15 弹窗限高+内容滚动,编辑弹窗固定按钮区",
        ui.Contains("dlg.MaxHeight = 720")
        && ui.Contains("content = MakeScroll(content)")
        && ui.Contains("ChromeDialog(dlg, editGrid, scrollContent: false)"));
    Check("2.4.15 悬浮结果列表滚动+快速添加同开不截断",
        ui.Contains("_listScroll = MainWindow.MakeScroll(_list)")
        && ui.Contains("_listScroll.MaxHeight = visible ? 200 : 420"));
    Check("2.4.15 细浅灰滚动条悬停加深",
        ui.Contains("x.OfType<ScrollBar>().Class(\":vertical\")")
        && ui.Contains("#C4D8D3") && ui.Contains("#93B8B0")
        && ui.Contains("OfType<Thumb>().Class(\":pressed\")"));
    Check("2.4.15 列表底部留白最后一行不截断",
        ui.Contains("Margin = new Thickness(0, 0, 6, 12)"));
}

// ---- 2.4.17 文件生成位置 ----
{
    var tmpRoot = Path.Combine(Path.GetTempPath(), "sv-export-test-" + Guid.NewGuid().ToString("N"));
    var custom = Path.Combine(tmpRoot, "custom");
    var desktop = Path.Combine(tmpRoot, "Desktop");
    Directory.CreateDirectory(custom);
    Directory.CreateDirectory(desktop);
    Check("2.4.17 未设置时生成位置=桌面",
        ExportFiles.ResolveDirectory("", desktop) == desktop
        && ExportFiles.ResolveDirectory(null, desktop) == desktop
        && ExportFiles.ResolveDirectory("  ", desktop) == desktop);
    Check("2.4.17 设置后生成位置=所选目录",
        ExportFiles.ResolveDirectory(custom, desktop) == custom);
    Check("2.4.17 目录存在可写校验通过",
        ExportFiles.ValidateDirectory(custom) == null
        && !File.Exists(Path.Combine(custom, ".sevenfvault-write-test")));
    Check("2.4.17 目录不存在报错不回退",
        ExportFiles.ValidateDirectory(Path.Combine(tmpRoot, "gone"))?.Contains("不存在") == true);
    var p1 = ExportFiles.UniquePath(custom, "vault-backup-x.mvlt");
    File.WriteAllText(p1, "1");
    var p2 = ExportFiles.UniquePath(custom, "vault-backup-x.mvlt");
    Check("2.4.17 同名导出不覆盖加序号",
        p1 == Path.Combine(custom, "vault-backup-x.mvlt")
        && p2 == Path.Combine(custom, "vault-backup-x (2).mvlt"));
    var ui = File.ReadAllText(Path.Combine(
        AppContext.BaseDirectory, "../../../../MalanVault/Program.cs"));
    Check("2.4.17 设置页文件生成位置项+选择+恢复默认",
        ui.Contains("文件生成位置") && ui.Contains("选择文件夹")
        && ui.Contains("恢复默认（桌面）") && ui.Contains("OpenFolderDialog"));
    Check("2.4.17 导出统一走生成位置无保存对话框",
        !ui.Contains("SaveFileDialog") && ui.Contains("ExportTargetPath"));
    Directory.Delete(tmpRoot, true);
}

// ---- 2.4.17 单实例 ----
{
    int activations = 0;
    var name = "SevenfVault.Test." + Guid.NewGuid().ToString("N");
    bool first = SingleInstanceGuard.TryAcquire(
        () => activations++, out var guard, name);
    Check("2.4.17 单实例首个启动取得守卫", first && guard != null);
    bool second = SingleInstanceGuard.TryAcquire(
        () => { }, out var guard2, name);
    Check("2.4.17 二次启动被拒不产生第二实例",
        !second && guard2 == null);
    Check("2.4.17 二次启动激活已有实例", activations == 1);
    bool third = SingleInstanceGuard.TryAcquire(
        () => { }, out _, name);
    Check("2.4.17 三次启动仍被拒并再次激活",
        !third && activations == 2);
    guard!.Dispose();
    bool afterExit = SingleInstanceGuard.TryAcquire(
        () => { }, out var guard3, name);
    Check("2.4.17 首实例退出后可重新启动", afterExit && guard3 != null);
    guard3!.Dispose();
    var ui = File.ReadAllText(Path.Combine(
        AppContext.BaseDirectory, "../../../../MalanVault/Program.cs"));
    Check("2.4.17 启动接线:单实例守卫+激活已有窗口",
        ui.Contains("SingleInstanceGuard.TryAcquire")
        && ui.Contains("App.ActivateExisting")
        && ui.Contains("BringToFront"));
    var core = File.ReadAllText(Path.Combine(
        AppContext.BaseDirectory, "../../../../MalanVault/Core.cs"));
    Check("2.4.17 命名Mutex+激活事件限本会话",
        core.Contains(@"Local\") && core.Contains(".Activate")
        && core.Contains("new Mutex"));
}

// 2.4.18: floating window docks bottom-right on open, expands
// upward while bottom-anchored (bottom edge fixed), downward
// when dragged away; auto-lock removed entirely.
{
    // work area 0,0 1920x1040, bar 310x32, margin 12
    Check("2.4.18 右下角停靠位置(任务栏上方留边距)",
        FloatingBounds.BottomRight(310, 32, 0, 0, 1920, 1040) == (1598, 996)
        && FloatingBounds.BottomRight(310, 32, 1920, 0, 1920, 1040) == (3518, 996));
    Check("2.4.18 贴底判定:右下角锚定,拖到中间不锚定",
        FloatingBounds.IsBottomAnchored(996, 32, 0, 1040)
        && FloatingBounds.IsBottomAnchored(950, 32, 0, 1040)
        && !FloatingBounds.IsBottomAnchored(400, 32, 0, 1040)
        && !FloatingBounds.IsBottomAnchored(900, 32, 0, 1040));
    Check("2.4.18 向上展开底边不变,收起回原条",
        FloatingBounds.AnchoredY(996, 32, 320, true) == 708
        && FloatingBounds.AnchoredY(708, 320, 32, true) == 996);
    // 2.4.20 (Malan recording): dragged to the middle, the
    // system move-drag never delivered PointerReleased, the
    // bottom anchor stayed stale and expanding jumped back to
    // the bottom. Stale edge must resolve to no anchor, and the
    // expand Y in the middle stays put (downward, lock row top).
    Check("2.4.20 非贴底展开位置不变:旧锚定失效,顶边不动向下展开",
        FloatingBounds.ResolveAnchoredEdge(400, 32, 1028) == null
        && FloatingBounds.AnchoredY(400, 32, 320, false) == 400);
    Check("2.4.20 贴底锚定仍有效:底边在锚点上不失效",
        FloatingBounds.ResolveAnchoredEdge(996, 32, 1028) == 1028
        && FloatingBounds.ResolveAnchoredEdge(708, 320, 1028) == 1028
        && FloatingBounds.ResolveAnchoredEdge(400, 32, null) == null);
    var ui20 = File.ReadAllText("MalanVault/Program.cs");
    Check("2.4.20 拖动结束不依赖松手事件:静默定时器+点击收尾+失效锚定清除",
        ui20.Contains("_dragEndTimer")
        && ui20.Contains("FinishDrag(); // a click proves")
        && ui20.Contains("FloatingBounds.ResolveAnchoredEdge(")
        && ui20.Contains("ApplyStackOrder(bottom: false)"));
    Check("2.4.20 右下角展开收起锁定行坐标一致不跳行",
        FloatingBounds.AnchoredY(996, 32, 98, true) + 98 == 1028
        && FloatingBounds.AnchoredY(930, 98, 32, true) == 996
        && FloatingBounds.AnchoredY(930, 98, 32, true) + 32 == 1028);
    var ui20b = File.ReadAllText("MalanVault/Program.cs");
    Check("2.4.20 开启悬浮窗默认收起只显示锁定行",
        ui20b.Contains("ResetForOpen()")
        && ui20b.Contains("_collapsed = true;")
        && ui20b.Split("ResetForOpen();").Length >= 3);
    Check("2.4.20 按钮点击不误触发拖动收尾,位置变化不重判锚定",
        ui20b.Contains("if (e.Source is Button) return;")
        && !ui20b.Contains("else if (!_adjustingPosition && !_clamping)"));
    Check("2.4.18 中间向下展开顶边不变",
        FloatingBounds.AnchoredY(400, 32, 320, false) == 400
        && FloatingBounds.AnchoredY(400, 320, 32, false) == 400);
    var ui = File.ReadAllText("MalanVault/Program.cs");
    Check("2.4.18 开悬浮窗自动挪右下角接线",
        ui.Contains("_floating.MoveToBottomRight()")
        && ui.Contains("FloatingBounds.BottomRight(")
        && ui.Contains("_anchoredBottomEdge = y + h"));
    Check("2.4.18 高度变化底边锚定接线",
        ui.Contains("OnFloatingSizeChanged()")
        && ui.Contains("FloatingBounds.AnchoredY(")
        && ui.Contains("UpdateBottomAnchor()"));
    Check("2.4.18 取消自锁:无空闲定时器无最小化锁定",
        !ui.Contains("_autoLockTimer")
        && !ui.Contains("AutoLockMinutes")
        && !ui.Contains("LockOnMinimize")
        && !ui.Contains("自动锁定（分钟")
        && !ui.Contains("最小化时锁定"));
    Check("2.4.18 手动锁定保留+设置说明",
        ui.Contains("lockBtn.Click += (_, _) => Lock()")
        && ui.Contains("不自动锁定：只有退出程序或关机重启后才需要输入主密码"));
    // 2.4.18 fix (Malan): bottom-docked stack reverses — lock
    // row stays at the very bottom, search above it, entries
    // above search, account/password above the entry row.
    int bBody = ui.IndexOf("Grid.SetRow(_body, 0)");
    int bLock = ui.IndexOf("Grid.SetRow(_dragStrip, 1)");
    int bList = ui.IndexOf("_body.Children.Add(_listScroll);", bBody);
    int bQuick = ui.IndexOf("_body.Children.Add(_quickAddPanel);", bBody);
    int bSearch = ui.IndexOf("_body.Children.Add(_searchRow);", bBody);
    Check("2.4.18修正 贴底顺序:锁定行最底,搜索在其上,条目在搜索上",
        bBody >= 0 && bLock > bBody
        && bList >= 0 && bQuick > bList && bSearch > bQuick
        && ui.Contains("ApplyStackOrder(bottom: true)")
        && ui.Contains("ApplyStackOrder(bottom: anchored)"));
    int nLock = ui.IndexOf("Grid.SetRow(_dragStrip, 0)");
    int nSearch = ui.IndexOf("_body.Children.Add(_searchRow);", nLock);
    int nQuick = ui.IndexOf("_body.Children.Add(_quickAddPanel);", nLock);
    int nList = ui.IndexOf("_body.Children.Add(_listScroll);", nLock);
    Check("2.4.18修正 非贴底恢复自上而下:锁定行顶,搜索,快速添加,条目",
        nLock >= 0 && nSearch > nLock && nQuick > nSearch && nList > nQuick);
    Check("2.4.18修正 贴底条目详情在条目行上方,条目反序贴搜索",
        ui.Contains("if (_stackReversed)\n        {\n            foreach (var c in detail) panel.Children.Add(c);\n            panel.Children.Add(headBtn);")
        && ui.Contains("if (_stackReversed) items.Reverse();"));
    Check("2.4.18修正 拖动中不翻转堆叠,松手才判定贴底",
        ui.Contains("if (_dragging) return; // decided on PointerReleased")
        && ui.Contains("_dragging = false;"));
}

// ---- 2.4.19 同步不落桌面 ----
// Malan: 文件生成位置已设 E:\SevenfVaultData,只要一同步还是把
// 文件下载到桌面。根源:同步前后 SaveVault/SaveSettings 写
// vault.mvlt/settings.json/syncstate.json 到 exe 旁
// SevenfVaultData,exe 在桌面就落桌面。修:exe 在桌面(含子
// 文件夹)时数据目录走 AppData 并迁移旧数据,导出仍走所选目录。
{
    var root = Path.Combine(Path.GetTempPath(),
        "sv-desktop-test-" + Guid.NewGuid().ToString("N"));
    var desktop = Path.Combine(root, "Desktop");
    var appData = Path.Combine(root, "AppData");
    var exportDir = Path.Combine(root, "E-SevenfVaultData");
    Directory.CreateDirectory(desktop);
    Directory.CreateDirectory(exportDir);
    Check("2.4.19 exe在桌面时数据目录走AppData不落桌面",
        DataDirectory.Resolve(desktop, desktop, appData, true)
            == Path.Combine(appData, "SevenfVault")
        && DataDirectory.Resolve(Path.Combine(desktop, "SevenfVault"),
                desktop, appData, true)
            == Path.Combine(appData, "SevenfVault")
        && DataDirectory.IsOnDesktop(desktop + "/", desktop)
        && !DataDirectory.IsOnDesktop(
            Path.Combine(root, "Desktop2"), desktop));
    Check("2.4.19 exe不在桌面保持便携数据目录,不可写走AppData",
        DataDirectory.Resolve(Path.Combine(root, "Apps"), desktop,
                appData, true)
            == Path.Combine(root, "Apps", "SevenfVaultData")
        && DataDirectory.Resolve(Path.Combine(root, "Apps"), desktop,
                appData, false)
            == Path.Combine(appData, "SevenfVault"));

    // Old desktop data migrates to AppData (verified copy), then
    // the desktop folder is removed like Paths.ResolveDir does.
    var deskOldData = Path.Combine(desktop, "SevenfVaultData");
    Directory.CreateDirectory(deskOldData);
    File.WriteAllBytes(Path.Combine(deskOldData, "vault.mvlt"),
        VaultCrypto.EncryptVault(
            new VaultData { Entries = new() { Mk("桌面旧条目", "FakeOld!") } },
            MP));
    File.WriteAllText(Path.Combine(deskOldData, "settings.json"),
        "{\"ExportDirectory\":\"E:\\\\SevenfVaultData\"}");
    File.WriteAllText(Path.Combine(deskOldData, "syncstate.json"), "{}");
    var dataDir = DataDirectory.Resolve(desktop, desktop, appData, true);
    bool migrated = DataDirectory.MigrateIfNeeded(deskOldData, dataDir);
    if (migrated) Directory.Delete(deskOldData, true);
    Check("2.4.19 桌面旧数据迁移AppData且桌面文件夹清除",
        migrated
        && File.Exists(Path.Combine(dataDir, "vault.mvlt"))
        && File.ReadAllText(Path.Combine(dataDir, "settings.json"))
            .Contains("SevenfVaultData")
        && !Directory.Exists(deskOldData)
        && !DataDirectory.MigrateIfNeeded(deskOldData, dataDir));

    // Simulated sync round exactly like SyncNow: SaveVault +
    // SaveSettings around SyncEntriesAsync, export to chosen dir.
    var localDesk = VaultCrypto.DecryptVault(
        File.ReadAllBytes(Path.Combine(dataDir, "vault.mvlt")), MP);
    localDesk.Nextcloud = cfg2;
    var transport = new MockTransport();
    var stateDesk = new SyncState();
    void SaveLocal()
    {
        Directory.CreateDirectory(dataDir);
        var tmp = Path.Combine(dataDir, "vault.mvlt.tmp");
        File.WriteAllBytes(tmp, VaultCrypto.EncryptVault(localDesk, MP));
        File.Move(tmp, Path.Combine(dataDir, "vault.mvlt"), true);
        File.WriteAllText(Path.Combine(dataDir, "settings.json"), "{}");
        File.WriteAllText(Path.Combine(dataDir, "syncstate.json"),
            JsonSerializer.Serialize(stateDesk));
    }
    SaveLocal();
    var syncResult = await syncE.SyncEntriesAsync(
        cfg2, localDesk, MP, stateDesk, transport);
    localDesk = syncResult.Data;
    SaveLocal();
    var exportPath = ExportFiles.UniquePath(
        ExportFiles.ResolveDirectory(exportDir, desktop),
        "vault-backup-test.mvlt");
    File.Copy(Path.Combine(dataDir, "vault.mvlt"), exportPath);
    Check("2.4.19 模拟同步后桌面无新文件,数据在AppData导出在所选目录",
        Directory.GetFileSystemEntries(desktop).Length == 0
        && File.Exists(Path.Combine(dataDir, "vault.mvlt"))
        && File.Exists(Path.Combine(dataDir, "syncstate.json"))
        && File.Exists(exportPath)
        && transport.Files.ContainsKey("entries/桌面旧条目.mvlt"));
    var ui = File.ReadAllText("MalanVault/Program.cs");
    Check("2.4.19 Paths接线:桌面走AppData+迁移+只算一次",
        ui.Contains("DataDirectory.Resolve(exeDir, desktop, appData, writable)")
        && ui.Contains("DataDirectory.MigrateIfNeeded(exeData, dir)")
        && ui.Contains("private static readonly string _dir = ResolveDir();"));
    Directory.Delete(root, true);
}

Console.WriteLine($"\n结果: {passed} 通过, {failed} 失败");
return failed == 0 ? 0 : 1;

sealed class MockDavHandler : HttpMessageHandler
{
    private readonly Dictionary<string, byte[]> _store;
    private readonly HashSet<string> _dirs = new();
    public List<string> Log { get; } = new();
    public MockDavHandler(Dictionary<string, byte[]> store) => _store = store;
    // Sync calls in parallel (2.4.8): serialize handler state.
    private readonly SemaphoreSlim _gate = new(1, 1);
    protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage req, CancellationToken ct)
    {
        await _gate.WaitAsync(ct);
        try { return await SendLocked(req, ct); }
        finally { _gate.Release(); }
    }
    private async Task<HttpResponseMessage> SendLocked(HttpRequestMessage req, CancellationToken ct)
    {
        var path = Uri.UnescapeDataString(req.RequestUri!.AbsolutePath);
        var auth = req.Headers.Authorization?.ToString() ?? "";
        var expect = "Basic " + Convert.ToBase64String(Encoding.UTF8.GetBytes("malan:fake-app-pass"));
        if (auth != expect) return new HttpResponseMessage(HttpStatusCode.Unauthorized);
        Log.Add($"{req.Method.Method} {path}");
        if (req.Method.Method == "MKCOL")
            return new HttpResponseMessage(_dirs.Add(path) ? HttpStatusCode.Created : HttpStatusCode.MethodNotAllowed);
        if (req.Method.Method == "PROPFIND")
        {
            if (!_dirs.Contains(path)) return new HttpResponseMessage(HttpStatusCode.NotFound);
            var sb = new StringBuilder("<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\">");
            sb.Append($"<d:response><d:href>{path}/</d:href><d:propstat><d:prop>" +
                      "<d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>");
            foreach (var (key, val) in _store)
            {
                if (!key.StartsWith(path + "/")) continue;
                var name = key[(path.Length + 1)..];
                if (name.Contains('/')) continue;
                sb.Append($"<d:response><d:href>{key}</d:href><d:propstat><d:prop>" +
                          $"<d:getetag>\"{VaultCrypto.Sha256Hex(val)[..16]}\"</d:getetag>" +
                          "<d:resourcetype/></d:prop></d:propstat></d:response>");
            }
            sb.Append("</d:multistatus>");
            return new HttpResponseMessage((HttpStatusCode)207)
            { Content = new StringContent(sb.ToString(), Encoding.UTF8, "application/xml") };
        }
        if (req.Method == HttpMethod.Delete)
            return new HttpResponseMessage(
                _store.Remove(path) ? HttpStatusCode.NoContent : HttpStatusCode.NotFound);
        if (req.Method.Method == "MOVE")
        {
            var dest = Uri.UnescapeDataString(new Uri(req.Headers.GetValues("Destination").First()).AbsolutePath);
            if (!_store.TryGetValue(path, out var mv)) return new HttpResponseMessage(HttpStatusCode.NotFound);
            if (_store.ContainsKey(dest)) return new HttpResponseMessage((HttpStatusCode)412);
            _store[dest] = mv; _store.Remove(path);
            return new HttpResponseMessage(HttpStatusCode.Created);
        }
        if (req.Method == HttpMethod.Get)
        {
            if (_store.TryGetValue(path, out var b))
            {
                var r = new HttpResponseMessage(HttpStatusCode.OK) { Content = new ByteArrayContent(b) };
                r.Headers.ETag = new System.Net.Http.Headers.EntityTagHeaderValue(
                    $"\"{VaultCrypto.Sha256Hex(b)[..16]}\"");
                return r;
            }
            return new HttpResponseMessage(HttpStatusCode.NotFound);
        }
        if (req.Method == HttpMethod.Put)
        {
            // Nextcloud returns 404 when the parent collection does not exist.
            var parent = path[..path.LastIndexOf('/')];
            if (!_dirs.Contains(parent)) return new HttpResponseMessage(HttpStatusCode.NotFound);
            _store[path] = await req.Content!.ReadAsByteArrayAsync(ct);
            var r = new HttpResponseMessage(HttpStatusCode.Created);
            r.Headers.ETag = new System.Net.Http.Headers.EntityTagHeaderValue(
                $"\"{VaultCrypto.Sha256Hex(_store[path])[..16]}\"");
            return r;
        }
        return new HttpResponseMessage(HttpStatusCode.MethodNotAllowed);
    }
}

sealed class MockTransport : IEntryTransport
{
    public Dictionary<string, byte[]> Files { get; } = new();
    public List<string> Log { get; } = new();
    public bool FailUploads;
    public int FailUploadsAfter = -1;
    private int _uploads;
    // Sync calls the transport in parallel (2.4.8): serialize mock state.
    private readonly object _lock = new();

    private static string Etag(byte[] b) => VaultCrypto.Sha256Hex(b)[..16];

    public Task<List<RemoteFile>> ListAsync(string dir, CancellationToken ct = default)
    {
      lock (_lock) {
        Log.Add($"LIST {dir}");
        var prefix = dir + "/";
        var list = Files.Where(kv => kv.Key.StartsWith(prefix)
                && !kv.Key[prefix.Length..].Contains('/'))
            .Select(kv => new RemoteFile(kv.Key[prefix.Length..], Etag(kv.Value)))
            .ToList();
        return Task.FromResult(list);
      }
    }

    public Task<byte[]?> DownloadAsync(string relPath, CancellationToken ct = default)
    {
        lock (_lock)
        {
            Log.Add($"GET {relPath}");
            return Task.FromResult(Files.TryGetValue(relPath, out var b) ? b : null);
        }
    }

    public Task<string> UploadAsync(string relPath, byte[] bytes, CancellationToken ct = default)
    {
        lock (_lock)
        {
            Log.Add($"PUT {relPath}");
            _uploads++;
            if (FailUploads || (FailUploadsAfter >= 0 && _uploads > FailUploadsAfter))
                throw new IOException("模拟断网");
            Files[relPath] = bytes;
            return Task.FromResult(Etag(bytes));
        }
    }

    public Task DeleteAsync(string relPath, CancellationToken ct = default)
    {
        lock (_lock)
        {
            Log.Add($"DELETE {relPath}");
            Files.Remove(relPath);
            return Task.CompletedTask;
        }
    }

    public Task MoveAsync(string fromRelPath, string toRelPath, CancellationToken ct = default)
    {
        lock (_lock)
        {
            Log.Add($"MOVE {fromRelPath} -> {toRelPath}");
            if (!Files.TryGetValue(fromRelPath, out var b))
                throw new FileNotFoundException(fromRelPath);
            if (Files.ContainsKey(toRelPath)) throw new IOException("目标已存在");
            Files[toRelPath] = b;
            Files.Remove(fromRelPath);
            return Task.CompletedTask;
        }
    }

    public Task EnsureDirAsync(string dir, CancellationToken ct = default)
    {
        lock (_lock) Log.Add($"MKCOL {dir}");
        return Task.CompletedTask;
    }
}

/// Scripted responses for gateway-retry tests: queued status codes,
/// 0 = succeed (MKCOL/PUT 201 with etag, GET 404). Records PUT bodies.
sealed class GatewayHandler : HttpMessageHandler
{
    private readonly Queue<int> _codes;
    public List<string> Log { get; } = new();
    public List<byte[]> Bodies { get; } = new();
    public GatewayHandler(IEnumerable<int> codes) => _codes = new Queue<int>(codes);
    protected override async Task<HttpResponseMessage> SendAsync(
        HttpRequestMessage req, CancellationToken ct)
    {
        Log.Add($"{req.Method.Method} {Uri.UnescapeDataString(req.RequestUri!.AbsolutePath)}");
        if (req.Method == HttpMethod.Put && req.Content != null)
            Bodies.Add(await req.Content.ReadAsByteArrayAsync(ct));
        var code = _codes.Count > 0 ? _codes.Dequeue() : 0;
        if (code != 0) return new HttpResponseMessage((HttpStatusCode)code);
        if (req.Method == HttpMethod.Get)
            return new HttpResponseMessage(HttpStatusCode.NotFound);
        var r = new HttpResponseMessage(HttpStatusCode.Created);
        r.Headers.ETag = new System.Net.Http.Headers.EntityTagHeaderValue("\"gw-etag\"");
        return r;
    }
}
