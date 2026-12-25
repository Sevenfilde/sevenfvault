using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text.Json;
using Avalonia;
using Avalonia.Controls;
using Avalonia.Controls.Primitives;
using Avalonia.Controls.ApplicationLifetimes;
using Avalonia.Input;
using Avalonia.Layout;
using Avalonia.Media;
using Avalonia.Media.Imaging;
using Avalonia.Platform;
using Avalonia.Styling;
using Avalonia.Themes.Fluent;
using Avalonia.Threading;
using Avalonia.VisualTree;
using ShapePath = Avalonia.Controls.Shapes.Path;

namespace MalanVault;

public static class Program
{
    private static SingleInstanceGuard? _singleInstance;

    [STAThread]
    public static void Main(string[] args)
    {
        // Single instance (2.4.17): a second launch wakes the
        // running window (from tray / floating mode / minimized)
        // and exits instead of opening another copy.
        if (!SingleInstanceGuard.TryAcquire(App.ActivateExisting,
                out _singleInstance))
            return;
        try
        {
            AppBuilder.Configure<App>().UsePlatformDetect().WithInterFont()
                .LogToTrace().StartWithClassicDesktopLifetime(args);
        }
        finally { _singleInstance?.Dispose(); }
    }
}

public sealed class App : Application
{
    public override void Initialize()
    {
        Styles.Add(new FluentTheme());
        // Fluent scrollbar resource overrides (2.4.15): soft
        // thumb on white, darker on hover, accent pressed.
        Resources["ScrollBarThumbBackground"] =
            new SolidColorBrush(Color.Parse("#C4D8D3"));
        Resources["ScrollBarThumbBackgroundPointerOver"] =
            new SolidColorBrush(Color.Parse("#93B8B0"));
        Resources["ScrollBarThumbBackgroundPressed"] =
            new SolidColorBrush(Color.Parse("#0E9F8A"));
        Resources["ScrollBarTrackBackground"] = Brushes.Transparent;
        Resources["ScrollBarTrackBackgroundPointerOver"] = Brushes.Transparent;
        Resources["ScrollBarTrackBackgroundPressed"] = Brushes.Transparent;
        RequestedThemeVariant = ThemeVariant.Light;
        // Thin light-gray scrollbars that match the white UI
        // (2.4.15): 8px bar, soft thumb, darker on hover, accent
        // while dragging. Applies to every ScrollViewer (vault
        // list, detail, TOTP, settings, dialogs, floating list).
        Styles.Add(new Style(x => x.OfType<ScrollBar>().Class(":vertical"))
        {
            Setters = { new Setter(Layoutable.WidthProperty, 8.0),
                        new Setter(Visual.OpacityProperty, 1.0) }
        });
        Styles.Add(new Style(x => x.OfType<ScrollBar>().Class(":horizontal"))
        {
            Setters = { new Setter(Layoutable.HeightProperty, 8.0) }
        });
        Styles.Add(new Style(x => x.OfType<ScrollBar>().Template().OfType<Thumb>())
        {
            Setters = { new Setter(TemplatedControl.BackgroundProperty,
                new SolidColorBrush(Color.Parse("#C4D8D3"))) }
        });
        Styles.Add(new Style(x => x.OfType<ScrollBar>().Template().OfType<Thumb>().Class(":pointerover"))
        {
            Setters = { new Setter(TemplatedControl.BackgroundProperty,
                new SolidColorBrush(Color.Parse("#93B8B0"))) }
        });
        Styles.Add(new Style(x => x.OfType<ScrollBar>().Template().OfType<Thumb>().Class(":pressed"))
        {
            Setters = { new Setter(TemplatedControl.BackgroundProperty,
                new SolidColorBrush(Color.Parse("#0E9F8A"))) }
        });
    }
    private static MainWindow? _mainWindow;
    private static bool _activatePending;

    /// Called (any thread) when a second launch asks this instance
    /// to come to the front. BringToFront exits floating mode,
    /// restores from tray/minimized; a locked vault just shows the
    /// unlock screen, never bypasses it.
    public static void ActivateExisting()
    {
        Dispatcher.UIThread.Post(() =>
        {
            if (_mainWindow == null) { _activatePending = true; return; }
            _mainWindow.BringToFront();
        });
    }

    public override void OnFrameworkInitializationCompleted()
    {
        if (ApplicationLifetime is IClassicDesktopStyleApplicationLifetime desktop)
        {
            desktop.ShutdownMode = ShutdownMode.OnExplicitShutdown;
            var main = new MainWindow();
            _mainWindow = main;
            desktop.MainWindow = main;
            main.Show();
            if (_activatePending) { _activatePending = false; main.BringToFront(); }
        }
        base.OnFrameworkInitializationCompleted();
    }
}

public sealed class UiSettings
{
    // 2.4.18: no auto-lock at all (Malan) — no idle timeout, no
    // lock on minimize/close-to-tray. The master password is only
    // asked when the process (re)starts, i.e. after shutdown /
    // reboot / exit. Manual lock stays. Old settings.json fields
    // Old auto-lock settings fields are ignored on load.
    public bool ShowFloating { get; set; } // 2.4.11: floating-mode switch state, off by default
    // 2.4.12: floating pin = position lock + topmost; remembered.
    public bool FloatingPinned { get; set; } = true;
    public double FloatingOpacity { get; set; } = 1.0;
    public bool MinimizeToTray { get; set; } = true;
    public bool AutoStart { get; set; }
    // 2.4.17: folder generated export files land in; empty = Desktop.
    public string ExportDirectory { get; set; } = "";
    // 2.4.21: weekly email of the newest SevenfVault/backup file.
    // Local only (never synced); SMTP password DPAPI-protected.
    public EmailBackupConfig EmailBackup { get; set; } = new();
    public DateTimeOffset? LastEmailBackupAt { get; set; }
}

public static class Paths
{
    // Computed once: the old getter probed writability (creating
    // .sv-write-test next to the exe) on every access.
    private static readonly string _dir = ResolveDir();
    public static string Dir => _dir;

    private static string ResolveDir()
    {
        var exeDir = AppContext.BaseDirectory;
        var desktop = Environment.GetFolderPath(
            Environment.SpecialFolder.DesktopDirectory);
        var appData = Environment.GetFolderPath(
            Environment.SpecialFolder.ApplicationData);
        // 2.4.19: exe on the Desktop -> data in AppData, so sync
        // never (re)creates SevenfVaultData on the Desktop. No
        // write probe on the Desktop at all in that case.
        bool writable = true;
        if (!DataDirectory.IsOnDesktop(exeDir, desktop))
        {
            try
            {
                var probe = Path.Combine(exeDir, ".sv-write-test");
                File.WriteAllText(probe, "1"); File.Delete(probe);
            }
            catch { writable = false; }
        }
        var dir = DataDirectory.Resolve(exeDir, desktop, appData, writable);
        // Migrate legacy locations into the resolved folder. The
        // old exe-adjacent folder (on the Desktop for Malan) is
        // removed only after a verified copy, so the Desktop
        // copy does not linger or get recreated.
        var exeData = Path.Combine(exeDir, "SevenfVaultData");
        if (DataDirectory.MigrateIfNeeded(exeData, dir)
            && DataDirectory.IsOnDesktop(exeDir, desktop))
        {
            try { Directory.Delete(exeData, true); } catch { }
        }
        DataDirectory.MigrateIfNeeded(
            Path.Combine(exeDir, "MalanVaultData"), dir);
        DataDirectory.MigrateIfNeeded(
            Path.Combine(appData, "MalanVault"), dir);
        return dir;
    }
    public static string VaultFile => Path.Combine(Dir, "vault.mvlt");
    public static string SyncStateFile => Path.Combine(Dir, "syncstate.json");
    public static string SettingsFile => Path.Combine(Dir, "settings.json");
}

public sealed class MainWindow : Window
{
    private VaultData? _data;
    private string _masterPassword = "";
    private UiSettings _settings = new();
    private SyncState _syncState = new();
    private readonly WebDavSync _sync = new();
    private DispatcherTimer? _syncTimer;
    private DispatcherTimer? _emailTimer;
    private bool _emailChecking;
    private DispatcherTimer? _totpTimer;
    private readonly List<Action> _totpUpdaters = new();
    private DateTime _lastActivity = DateTime.Now;
    private FloatingWindow? _floating;
    private readonly FloatingModeState _floatingMode = new();
    private bool _closingFloating; // programmatic close: no auto-restore
    private TrayIcon? _tray;
    private bool _reallyExit;
    // Custom title bar (2.4.12): the floating-window switch sits in
    // the caption row, left of minimize, so the window draws its own
    // title bar (icon + title + ↗ + — + □ + X) over the content.
    private readonly Grid _root = new() { RowDefinitions = new RowDefinitions("32,*") };
    private readonly Panel _contentRoot = new Grid();
    private Button? _titleFloatBtn;
    private Button? _titleMaxBtn;

    // fresh light palette
    internal static readonly IBrush Bg = new SolidColorBrush(Color.Parse("#FFFFFF"));
    internal static readonly IBrush SidebarBg = new SolidColorBrush(Color.Parse("#F7FAF9"));
    internal static readonly IBrush Card = new SolidColorBrush(Color.Parse("#FFFFFF"));
    internal static readonly IBrush BorderSoft = new SolidColorBrush(Color.Parse("#E3ECEA"));
    internal static readonly IBrush Accent = new SolidColorBrush(Color.Parse("#0E9F8A"));
    internal static readonly IBrush AccentSoft = new SolidColorBrush(Color.Parse("#EAF5F2"));
    internal static readonly IBrush Accent2 = new SolidColorBrush(Color.Parse("#0B7E6D"));
    internal static readonly IBrush TextMain = new SolidColorBrush(Color.Parse("#1F2A2E"));
    internal static readonly IBrush TextSub = new SolidColorBrush(Color.Parse("#6B7B80"));
    internal static readonly IBrush Danger = new SolidColorBrush(Color.Parse("#D64545"));

    internal static WindowIcon? LoadIcon()
    {
        try
        {
            using var s = AssetLoader.Open(new Uri("avares://SevenfVault/app-icon.png"));
            return new WindowIcon(s);
        }
        catch { return null; }
    }

    /// Standard scroll container (2.4.15): vertical Auto,
    /// horizontal off, scrollbar stays visible while content
    /// overflows (no auto-hide, so it is discoverable).
    /// IMPORTANT: the parent must give it a finite height (a
    /// Grid star row / window cell). Inside a StackPanel it is
    /// measured with infinite height and never scrolls — that
    /// was the vault-list bug: entries past the window bottom
    /// were clipped and unreachable.
    internal static ScrollViewer MakeScroll(Control content) => new()
    {
        Content = content,
        VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
        HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
        AllowAutoHide = false
    };

    public MainWindow()
    {
        Title = "SevenfVault 密码管理器";
        Width = 1080; Height = 700; MinWidth = 820; MinHeight = 540;
        Background = Bg;
        Icon = LoadIcon();
        // Own caption row so ↗ lives left of — □ X (2.4.12,
        // Chrome-standard light caption 2.4.13); resize
        // borders/shadow stay with the OS frame.
        ExtendClientAreaToDecorationsHint = true;
        ExtendClientAreaTitleBarHeightHint = 32;
        ExtendClientAreaChromeHints = ExtendClientAreaChromeHints.NoChrome;
        var titleBar = BuildTitleBar();
        Grid.SetRow(titleBar, 0);
        Grid.SetRow(_contentRoot, 1);
        _root.Children.Add(titleBar);
        _root.Children.Add(_contentRoot);
        Content = _root;
        LoadSettings();
        SetupTray();
        RegisterHotkey();
        PointerPressed += (_, _) => Touch();
        KeyDown += (_, _) => Touch();
        PropertyChanged += (_, e) =>
        {
            if (e.Property == WindowStateProperty)
            {
                RefreshTitleMaxButton();
                if (WindowState == WindowState.Minimized
                    && _settings.MinimizeToTray) Hide();
            }
        };
        Closing += (_, e) =>
        {
            if (!_reallyExit && _settings.MinimizeToTray)
            {
                e.Cancel = true; Hide();
            }
        };
        ShowUnlock();
#if DEBUG
        if (Environment.GetEnvironmentVariable("SEVENFVAULT_QR_IMAGE") is { Length: > 0 } qrPath)
        {
            Console.WriteLine("QR_DECODED=" + (DecodeQrImageFile(qrPath) ?? "NULL"));
            Environment.Exit(0);
        }
        if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT") == "1")
        {
            _data = new VaultData();
            _data.Entries.Add(new VaultEntry { Title = "示例邮箱", Username = "demo@example.com", Password = "FakeDemo123!", Url = "https://example.com", Category = "常用", Tags = new() { "重要" }, Favorite = true, Accounts = new() { new VaultAccount("demo@example.com", "FakeDemo123!"), new VaultAccount("demo-work@example.com", "FakeWork456!") } });
            _data.Entries.Add(new VaultEntry { Title = "示例银行", Username = "demo-bank", Password = "FakeBank456!", Category = "金融" });
            _data.Totps.Add(new TotpRecord { Name = "示例邮箱", Account = "demo@example.com", Totp = Totp.ParseTotpInput("JBSWY3DPEHPK3PXP", "demo@example.com", "Example")! });
            _data.Totps.Add(new TotpRecord { Name = "示例银行", Account = "demo-bank", Totp = Totp.ParseTotpInput("otpauth://totp/DemoBank:demo-bank?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&issuer=DemoBank&algorithm=SHA256&digits=8&period=30")! });
            _data.Entries.Add(new VaultEntry { Title = "示例论坛", Username = "demo-user", Password = "FakeForum789!", Category = "社交" });
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_MANY") == "1")
            {
                // 64 fake entries: prove the vault list scrolls
                // to the very last row (2.4.15).
                for (int i = 1; i <= 64; i++)
                    _data.Entries.Add(new VaultEntry
                    {
                        Title = $"条目{i:00}",
                        Username = $"demo{i}@example.com",
                        Password = $"Fake{i}Demo!",
                        Category = i % 3 == 0 ? "常用" : ""
                    });
            }
            _masterPassword = "screenshot-only";
            OnUnlocked();
            _selected = _data.Entries[0];
            RefreshEntryList(); ShowDetail(_selected);
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_TOTP") == "1")
            {
                _section = "totp";
                ShowMain();
            }
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_SETTINGS") == "1")
            {
                _section = "settings";
                _settingsTab = "app";
                ShowMain();
            }
            ShowFloating(); // screenshot only: main stays visible
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_FLOAT_COLLAPSED") != "1")
                _floating?.SetCollapsed(false);
            // Floating states (2.4.14): idle = empty search, no
            // entries; search = query + first entry expanded;
            // default = quick-add form with a plain demo password.
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_FLOAT_SEARCH") == "1")
                _floating?.ShowSearchDemo("示例",
                    expandFirst: Environment.GetEnvironmentVariable(
                        "SEVENFVAULT_SCREENSHOT_FLOAT_NOEXPAND") != "1");
            else if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_FLOAT_IDLE") == "1")
            { /* empty search: header + search row only */ }
            else
            {
                _floating?.ShowQuickAdd();
                _floating?.FillQuickAddDemo();
            }
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_FLOAT_COLLAPSED") == "1")
                _floating?.SetCollapsed(true);
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_FLOAT_UNPINNED") == "1")
                _floating?.SetPinned(false);
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_FLOAT_MIDDLE") == "1")
                _floating?.SimulateDraggedToMiddle();
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_TEST_ADD_ACCOUNT") == "1")
                _ = Task.Run(async () =>
                {
                    try
                    {
                        await Dispatcher.UIThread.InvokeAsync(
                            async () => await RunAddAccountUiTest());
                        Environment.Exit(0);
                    }
                    catch (Exception ex)
                    {
                        Console.WriteLine("ADD_ACCOUNT_TEST=FAIL " + ex);
                        Environment.Exit(1);
                    }
                });
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_NEW") == "1")
                _ = Task.Run(async () =>
                {
                    try { await Dispatcher.UIThread.InvokeAsync(async () => await EditEntry(null)); }
                    catch (Exception ex) { Console.WriteLine("new dialog failed: " + ex); }
                });
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_TOTP_EDIT") == "1")
                _ = Task.Run(async () =>
                {
                    try { await Dispatcher.UIThread.InvokeAsync(async () => await EditTotpRecord(_data.Totps[0])); }
                    catch (Exception ex) { Console.WriteLine("totp edit dialog failed: " + ex); }
                });
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_EDIT") is "1" or "2")
                _ = Task.Run(async () =>
                {
                    var target = Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_EDIT") == "2"
                        ? _data.Entries[1] : _selected;
                    try { await Dispatcher.UIThread.InvokeAsync(async () => await EditEntry(target)); }
                    catch (Exception ex) { Console.WriteLine("edit dialog failed: " + ex); }
                });
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_MANY") == "1")
                _ = Task.Run(async () =>
                {
                    await Task.Delay(900);
                    await Dispatcher.UIThread.InvokeAsync(() =>
                    {
                        // Scroll the vault list to the bottom and
                        // select the last entry for the screenshot.
                        var sv = _entryListPanel?.GetVisualAncestors()
                            .OfType<ScrollViewer>().FirstOrDefault();
                        if (sv != null)
                            sv.Offset = new Vector(0, sv.Extent.Height);
                        _selected = _data!.Entries[^1];
                        RefreshEntryList(); ShowDetail(_selected);
                        if (sv != null)
                            sv.Offset = new Vector(0, sv.Extent.Height);
                        Console.WriteLine(
                            $"SCROLL_TEST extent={sv?.Extent.Height} viewport={sv?.Viewport.Height} offset={sv?.Offset.Y}");
                    });
                });
            var shotTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(2) };
            shotTimer.Tick += (_, _) =>
            {
                shotTimer.Stop();
                try
                {
                    var dir = Environment.GetEnvironmentVariable("SEVENFVAULT_SHOT_DIR") ?? "/tmp";
                    var bmp = new RenderTargetBitmap(new PixelSize((int)Width, (int)Height), new Vector(96, 96));
                    bmp.Render(this);
                    bmp.Save(Path.Combine(dir, "sevenfvault-main.png"));
                    if (Application.Current?.ApplicationLifetime is IClassicDesktopStyleApplicationLifetime desk)
                        foreach (var w in desk.Windows)
                            if (w != this && w != _floating)
                            {
                                var db = new RenderTargetBitmap(new PixelSize((int)w.Width, (int)w.Height), new Vector(96, 96));
                                db.Render(w);
                                db.Save(Path.Combine(dir, "sevenfvault-dialog.png"));
                            }
                    if (_floating != null)
                    {
                        // SizeToContent height (2.4.14): render the
                        // laid-out bounds, not the Height property.
                        var fb = new RenderTargetBitmap(new PixelSize(
                            Math.Max(1, (int)Math.Ceiling(_floating.Bounds.Width)),
                            Math.Max(1, (int)Math.Ceiling(_floating.Bounds.Height))),
                            new Vector(96, 96));
                        fb.Render(_floating);
                        fb.Save(Path.Combine(dir, "sevenfvault-floating.png"));
                    }
                }
                catch (Exception ex) { Console.WriteLine("screenshot failed: " + ex.Message); }
                _reallyExit = true;
                Close();
                Environment.Exit(0);
            };
            if (Environment.GetEnvironmentVariable("SEVENFVAULT_TEST_ADD_ACCOUNT") != "1")
                shotTimer.Start();
        }
#endif
    }

    // ---------- custom title bar (Chrome standard, 2.4.13) ----------
    // Caption row like Chrome on Windows: white bar, small dark
    // title left (drag / double-click maximize), then ↗ floating
    // switch, —, □, X right. Caption buttons are the standard
    // 46x32 with tiny 10px, 1px-stroke glyphs centered; hover is
    // light gray, close hover is red with a white glyph. The old
    // 2.4.12 dark strip with huge bold glyphs is gone.
    private static readonly IBrush CaptionBg =
        new SolidColorBrush(Color.Parse("#FFFFFF"));
    private static readonly IBrush CaptionHover =
        new SolidColorBrush(Color.Parse("#E5E5E5"));
    private static readonly IBrush CaptionCloseHover =
        new SolidColorBrush(Color.Parse("#E81123"));
    private static readonly IBrush CaptionGlyphBrush =
        new SolidColorBrush(Color.Parse("#1F1F1F"));
    private static readonly IBrush CaptionGlyphDisabled =
        new SolidColorBrush(Color.Parse("#A8A8A8"));
    private static readonly IBrush CaptionTitleBrush =
        new SolidColorBrush(Color.Parse("#3C4043"));
    private static readonly IBrush CaptionBorder =
        new SolidColorBrush(Color.Parse("#E3E3E3"));

    // Unified glyph system (2.4.13): every caption / floating
    // icon — ↗ — □ X, pin, flat v/^ — is drawn in the same
    // 12x12 box with the same 1.2px stroke, glyph extent ~10px,
    // centered in a standard 46x32 button. One size, one weight.
    internal const string CaptionArrow = "M1.5 10.5 L10.5 1.5 M4 1.5 H10.5 V8";
    internal const string CaptionMinus = "M1 6.5 H11";
    internal const string CaptionSquare = "M1.5 1.5 H10.5 V10.5 H1.5 Z";
    internal const string CaptionRestore =
        "M3.5 3.5 V1.5 H10.5 V8.5 H8.5 M1.5 3.5 H8.5 V10.5 H1.5 Z";
    internal const string CaptionClose = "M1 1 L11 11 M11 1 L1 11";
    internal const string CaptionChevronDown = "M1 4 L6 8 L11 4";
    internal const string CaptionChevronUp = "M1 8 L6 4 L11 8";
    // Chrome extension-menu pin: vertical outline pin — flat top
    // head, tapered waist, collar, pointed needle. Locked =
    // solid, unlocked = same outline with a diagonal slash.
    internal const string CaptionPin =
        "M3.2 1.2 H8.8 V3.4 L7.4 5.2 V6.4 H8.6 V7.8 H6.6 L6 10.8 " +
        "L5.4 7.8 H3.4 V6.4 H4.6 V5.2 L3.2 3.4 Z";
    internal const string CaptionPinOff = CaptionPin + " M2 10 L10 2";

    internal static ShapePath CaptionGlyph(string data, IBrush stroke,
        bool solid = false)
        => new()
        {
            Data = Geometry.Parse(data), Stroke = stroke,
            StrokeThickness = 1.2, StrokeLineCap = PenLineCap.Flat,
            StrokeJoin = PenLineJoin.Miter,
            Fill = solid ? stroke : Brushes.Transparent,
            Width = 12, Height = 12, Stretch = Stretch.None,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center
        };

    /// Standard Chrome caption button: 46x32, transparent, hover
    /// light gray; close hover red with white glyph.
    internal static Button ChromeCaptionButton(string glyphData,
        string tip, bool close = false)
    {
        var glyph = CaptionGlyph(glyphData, CaptionGlyphBrush);
        var b = new Button
        {
            Content = glyph,
            Width = 46, Height = 32,
            Padding = new Thickness(0),
            Background = Brushes.Transparent,
            BorderThickness = new Thickness(0),
            CornerRadius = new CornerRadius(0),
            HorizontalContentAlignment = HorizontalAlignment.Center,
            VerticalContentAlignment = VerticalAlignment.Center,
            Focusable = false
        };
        ToolTip.SetTip(b, tip);
        b.PointerEntered += (_, _) =>
        {
            if (!b.IsEnabled) return;
            b.Background = close ? CaptionCloseHover : CaptionHover;
            if (close) glyph.Stroke = Brushes.White;
        };
        b.PointerExited += (_, _) =>
        {
            b.Background = Brushes.Transparent;
            glyph.Stroke = b.IsEnabled
                ? CaptionGlyphBrush : CaptionGlyphDisabled;
        };
        return b;
    }

    private Button CaptionButton(string glyphData, string tip,
        bool close = false)
        => ChromeCaptionButton(glyphData, tip, close);

    /// Floating switch enable state: locked vault = gray glyph,
    /// no hover, click does nothing (unlock first).
    private void SetTitleFloatEnabled(bool enabled)
    {
        if (_titleFloatBtn == null) return;
        _titleFloatBtn.IsEnabled = enabled;
        _titleFloatBtn.Background = Brushes.Transparent;
        if (_titleFloatBtn.Content is ShapePath glyph)
            glyph.Stroke = enabled
                ? CaptionGlyphBrush : CaptionGlyphDisabled;
    }

    private void RefreshTitleMaxButton()
    {
        if (_titleMaxBtn == null) return;
        bool max = WindowState == WindowState.Maximized;
        _titleMaxBtn.Content = CaptionGlyph(
            max ? CaptionRestore : CaptionSquare, CaptionGlyphBrush);
        ToolTip.SetTip(_titleMaxBtn, max ? "还原" : "最大化");
    }

    /// Left side of a caption bar: 16px app icon + 12px dark-gray
    /// title, Chrome style.
    private StackPanel CaptionTitleGroup(string title)
    {
        var group = new StackPanel
        {
            Orientation = Orientation.Horizontal, Spacing = 8,
            Margin = new Thickness(10, 0, 0, 0),
            VerticalAlignment = VerticalAlignment.Center
        };
        try
        {
            using var stream = AssetLoader.Open(
                new Uri("avares://SevenfVault/app-icon.png"));
            group.Children.Add(new Image
            {
                Source = new Bitmap(stream), Width = 16, Height = 16,
                Stretch = Stretch.Uniform,
                VerticalAlignment = VerticalAlignment.Center
            });
        }
        catch { }
        var titleText = T(title, 12, CaptionTitleBrush);
        titleText.VerticalAlignment = VerticalAlignment.Center;
        group.Children.Add(titleText);
        return group;
    }

    private Control BuildTitleBar()
    {
        var grid = new Grid
        { ColumnDefinitions = new ColumnDefinitions("*,Auto,Auto,Auto,Auto") };
        var titleGroup = CaptionTitleGroup("SevenfVault 密码管理器");
        Grid.SetColumn(titleGroup, 0);
        grid.Children.Add(titleGroup);

        // Floating switch: left of minimize, same caption style.
        // Locked vault: disabled gray (unlock first), never crashes.
        _titleFloatBtn = CaptionButton(CaptionArrow,
            "开启悬浮窗（主界面隐藏到托盘）");
        SetTitleFloatEnabled(false);
        _titleFloatBtn.Click += (_, _) =>
        {
            if (_data == null) return; // locked: unlock first
            EnterFloatingMode();
        };
        var minBtn = CaptionButton(CaptionMinus, "最小化");
        minBtn.Click += (_, _) => WindowState = WindowState.Minimized;
        _titleMaxBtn = CaptionButton(CaptionSquare, "最大化");
        _titleMaxBtn.Click += (_, _) => WindowState =
            WindowState == WindowState.Maximized
                ? WindowState.Normal : WindowState.Maximized;
        var closeBtn = CaptionButton(CaptionClose, "关闭", close: true);
        closeBtn.Click += (_, _) => Close();
        Grid.SetColumn(_titleFloatBtn, 1);
        Grid.SetColumn(minBtn, 2);
        Grid.SetColumn(_titleMaxBtn, 3);
        Grid.SetColumn(closeBtn, 4);
        grid.Children.Add(_titleFloatBtn);
        grid.Children.Add(minBtn);
        grid.Children.Add(_titleMaxBtn);
        grid.Children.Add(closeBtn);

        var bar = new Border
        {
            Background = CaptionBg, Child = grid,
            BorderBrush = CaptionBorder,
            BorderThickness = new Thickness(0, 0, 0, 1)
        };
        // Drag anywhere on the strip except the buttons;
        // double-click toggles maximize like a system caption.
        bar.PointerPressed += (_, e) =>
        {
            if (e.Source is Button) return;
            if (!e.GetCurrentPoint(this).Properties.IsLeftButtonPressed)
                return;
            if (e.ClickCount == 2)
                WindowState = WindowState == WindowState.Maximized
                    ? WindowState.Normal : WindowState.Maximized;
            else
                BeginMoveDrag(e);
        };
        return bar;
    }

    /// Give a dialog the same Chrome-standard caption bar (white,
    /// icon + title left, only a 46x32 X right, red hover) instead
    /// of the OS title bar, which rendered dark on Malan's Win10
    /// and clashed with the white UI (2.4.13). Wraps the dialog
    /// content under the 32px bar; bar drags the dialog.
    private void ChromeDialog(Window dlg, Control content,
        bool scrollContent = true)
    {
        // Dialogs cap their height and scroll their content
        // (2.4.15) so long forms (many accounts/categories)
        // never run off the screen. EditEntry opts out: it has
        // its own scroll area with fixed save/cancel below.
        if (double.IsNaN(dlg.MaxHeight) || dlg.MaxHeight <= 0)
            dlg.MaxHeight = 720;
        if (scrollContent && content is not ScrollViewer)
            content = MakeScroll(content);
        dlg.ExtendClientAreaToDecorationsHint = true;
        dlg.ExtendClientAreaTitleBarHeightHint = 32;
        dlg.ExtendClientAreaChromeHints =
            ExtendClientAreaChromeHints.NoChrome;
        var grid = new Grid
        { ColumnDefinitions = new ColumnDefinitions("*,Auto") };
        var titleGroup = CaptionTitleGroup(dlg.Title ?? "");
        Grid.SetColumn(titleGroup, 0);
        grid.Children.Add(titleGroup);
        var closeBtn = CaptionButton(CaptionClose, "关闭", close: true);
        closeBtn.Click += (_, _) => dlg.Close();
        Grid.SetColumn(closeBtn, 1);
        grid.Children.Add(closeBtn);
        var bar = new Border
        {
            Background = CaptionBg, Child = grid,
            BorderBrush = CaptionBorder,
            BorderThickness = new Thickness(0, 0, 0, 1)
        };
        bar.PointerPressed += (_, e) =>
        {
            if (e.Source is Button) return;
            if (e.GetCurrentPoint(dlg).Properties.IsLeftButtonPressed)
                dlg.BeginMoveDrag(e);
        };
        var root = new Grid
        { RowDefinitions = new RowDefinitions("32,*") };
        Grid.SetRow(bar, 0);
        Grid.SetRow(content, 1);
        root.Children.Add(bar);
        root.Children.Add(content);
        dlg.Content = root;
    }

    private void Touch() => _lastActivity = DateTime.Now;

    private void LoadSettings()
    {
        try
        {
            Directory.CreateDirectory(Paths.Dir);
            if (File.Exists(Paths.SettingsFile))
                _settings = JsonSerializer.Deserialize<UiSettings>(File.ReadAllText(Paths.SettingsFile)) ?? new();
            if (File.Exists(Paths.SyncStateFile))
                _syncState = JsonSerializer.Deserialize<SyncState>(File.ReadAllText(Paths.SyncStateFile)) ?? new();
        }
        catch { }
    }
    private void SaveSettings()
    {
        try
        {
            Directory.CreateDirectory(Paths.Dir);
            File.WriteAllText(Paths.SettingsFile, JsonSerializer.Serialize(_settings));
            File.WriteAllText(Paths.SyncStateFile, JsonSerializer.Serialize(_syncState));
        }
        catch { }
    }
    private string EffectiveExportDirectory() => ExportFiles.ResolveDirectory(
        _settings.ExportDirectory,
        Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory));

    /// Validated export target path, or null after showing why the
    /// configured folder cannot be used (no silent Desktop fallback).
    private async Task<string?> ExportTargetPath(string fileName)
    {
        var dir = EffectiveExportDirectory();
        var error = ExportFiles.ValidateDirectory(dir);
        if (error != null)
        {
            await Msg("导出失败", error + "\n请到「同步与设置 → 应用设置 → 文件生成位置」重新选择文件夹。");
            return null;
        }
        return ExportFiles.UniquePath(dir, fileName);
    }

    private void SaveVault()
    {
        if (_data == null) return;
        _data.UpdatedAt = DateTimeOffset.UtcNow;
        Directory.CreateDirectory(Paths.Dir);
        var bytes = VaultCrypto.EncryptVault(_data, _masterPassword);
        var tmp = Paths.VaultFile + ".tmp";
        File.WriteAllBytes(tmp, bytes);
        File.Move(tmp, Paths.VaultFile, true);
    }

    // ---------- shared controls ----------
    internal static TextBlock T(string text, double size = 14, IBrush? color = null, bool bold = false)
        => new() { Text = text, FontSize = size, Foreground = color ?? TextMain, FontWeight = bold ? FontWeight.Bold : FontWeight.Normal, TextWrapping = TextWrapping.Wrap };
    internal static Button Btn(string text, IBrush? bg = null, bool primary = false)
        => new()
        {
            Content = text,
            Background = bg ?? (primary ? Accent : Card),
            Foreground = primary || bg == Accent || bg == Accent2 || bg == Danger ? Brushes.White : TextMain,
            Padding = new Thickness(14, 8),
            CornerRadius = new CornerRadius(10),
            BorderBrush = BorderSoft,
            BorderThickness = new Thickness(primary || bg != null ? 0 : 1)
        };
    internal static TextBox Input(string watermark, bool password = false)
        => new()
        {
            Watermark = watermark, PasswordChar = password ? '●' : '\0',
            Background = Card, Foreground = TextMain, CornerRadius = new CornerRadius(10),
            BorderBrush = BorderSoft, BorderThickness = new Thickness(1),
            Padding = new Thickness(12, 9)
        };
    internal static Border CardBox(Control child)
        => new()
        {
            Background = Card, CornerRadius = new CornerRadius(14),
            BorderBrush = BorderSoft, BorderThickness = new Thickness(1),
            Padding = new Thickness(16), Child = child
        };
    internal static CheckBox Check(string text, bool isChecked)
        => new() { Content = text, IsChecked = isChecked, Foreground = TextMain };

    // Line icons (stroke only, no emoji), 24x24 geometry.
    internal const string IconShield = "M12 3 L19 5.6 V11 C19 16.2 15.9 19.6 12 21 C8.1 19.6 5 16.2 5 11 V5.6 Z M9.2 11.6 L11.3 13.7 L15 9.9";
    internal const string IconClock = "M12 3.5 A8.5 8.5 0 1 1 11.99 3.5 M12 7.5 V12 L15.2 14";
    internal const string IconSliders = "M4 7 H20 M4 12 H20 M4 17 H20 M9 5 A2 2 0 1 1 8.99 5 M15 10 A2 2 0 1 1 14.99 10 M7 15 A2 2 0 1 1 6.99 15";
    internal const string IconChevronDown = "M6 9 L12 15 L18 9";
    // Refresh: open arc + arrowhead (spins while syncing, 2.4.8).
    internal const string IconRefresh = "M20 12 A8 8 0 1 1 17.7 6.3 M20.2 3.2 V8 H15.4";
    internal const string IconChevronUp = "M6 15 L12 9 L18 15";
    // Flat chevrons for the floating header: wide, shallow v / ^.
    internal const string IconChevronFlatDown = "M4 9.5 L12 14.5 L20 9.5";
    internal const string IconChevronFlatUp = "M4 14.5 L12 9.5 L20 14.5";
    internal const string IconPlus = "M12 5 V19 M5 12 H19";
    internal const string IconStar = "M12 3.5 L14.7 9.2 L21 10 L16.4 14.3 L17.6 20.5 L12 17.4 L6.4 20.5 L7.6 14.3 L3 10 L9.3 9.2 Z";
    internal const string IconEdit = "M4 20 L5 15.5 L16.5 4 L20 7.5 L8.5 19 Z M14.5 6 L18 9.5";
    internal const string IconEye = "M2.5 12 C5 6.5 8.5 4.5 12 4.5 C15.5 4.5 19 6.5 21.5 12 C19 17.5 15.5 19.5 12 19.5 C8.5 19.5 5 17.5 2.5 12 Z M12 9 A3 3 0 1 1 11.99 9";
    internal const string IconEyeOff = "M4 4 L20 20 M9.9 5.2 A9.5 9.5 0 0 1 12 5 C15.5 5 19 7 21.5 12 A17 17 0 0 1 17.8 16.6 M6.2 7.4 A16.5 16.5 0 0 0 2.5 12 C5 17 8.5 19 12 19 C13.4 19 14.8 18.7 16.1 18.1";
    internal const string IconClear = "M6 6 L18 18 M18 6 L6 18";
    internal const string IconPin = "M12 3 L15.5 6.5 L14 10.5 L17.5 14 L16.5 15 L12.8 13.2 L12.8 20.5 L11.2 20.5 L11.2 13.2 L7.5 15 L6.5 14 L10 10.5 L8.5 6.5 Z";
    internal const string IconLock = "M6 11 V8 A6 6 0 0 1 18 8 V11 M5 11 H19 V20 H5 Z M12 15 V17.5";
    // Caption glyphs live in the title-bar section (10x10, 2.4.13).
    // Pin off: outline pin with a diagonal slash (position free).
    internal const string IconPinOff = IconPin + " M4 4 L20 20";
    /// Symbol-only line-icon button (Android parity), tooltip carries text.
    internal static Button IconBtn(string icon, string tip, IBrush? bg = null, IBrush? fg = null)
    {
        var b = Btn("", bg);
        b.Content = LineIcon(icon, fg ?? (bg == Accent || bg == Accent2 ? Brushes.White : Accent), 19);
        b.Padding = new Thickness(10, 8);
        b.Width = 44; b.Height = 40;
        b.HorizontalContentAlignment = HorizontalAlignment.Center;
        b.VerticalContentAlignment = VerticalAlignment.Center;
        ToolTip.SetTip(b, tip);
        return b;
    }
    /// Remove a control from its current parent so it can be
    /// re-parented into a rebuilt container (2.4.12 crash fix).
    internal static void DetachFromParent(Control c)
    {
        switch (c.Parent)
        {
            case Panel panel: panel.Children.Remove(c); break;
            case Border border: border.Child = null; break;
            case ContentControl content: content.Content = null; break;
            case Decorator decorator: decorator.Child = null; break;
        }
    }
    internal static ShapePath LineIcon(string data, IBrush stroke, double size = 18)
        => new()
        {
            Data = Geometry.Parse(data), Stroke = stroke, StrokeThickness = 1.7,
            StrokeLineCap = PenLineCap.Round, StrokeJoin = PenLineJoin.Round,
            Fill = Brushes.Transparent, Width = size, Height = size, Stretch = Stretch.Uniform,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center
        };

    private async Task Msg(string title, string text)
    {
        var dlg = new Window
        {
            Title = title, Width = 420, SizeToContent = SizeToContent.Height, Background = Bg, Icon = LoadIcon(),
            WindowStartupLocation = WindowStartupLocation.CenterOwner, CanResize = false
        };
        var ok = Btn("知道了", Accent);
        ok.Click += (_, _) => dlg.Close();
        ChromeDialog(dlg, new StackPanel { Margin = new Thickness(22), Spacing = 14, Children = { T(title, 16, null, true), T(text, 14, TextSub), ok } });
        await dlg.ShowDialog(this);
    }
    private async Task<bool> Confirm(string title, string text)
    {
        var dlg = new Window
        {
            Title = title, Width = 420, SizeToContent = SizeToContent.Height, Background = Bg, Icon = LoadIcon(),
            WindowStartupLocation = WindowStartupLocation.CenterOwner, CanResize = false
        };
        bool result = false;
        var yes = Btn("确定", Danger);
        var no = Btn("取消");
        yes.Click += (_, _) => { result = true; dlg.Close(); };
        no.Click += (_, _) => dlg.Close();
        ChromeDialog(dlg, new StackPanel
        {
            Margin = new Thickness(22), Spacing = 14,
            Children = { T(title, 16, null, true), T(text, 14, TextSub),
                new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10, Children = { yes, no } } }
        });
        await dlg.ShowDialog(this);
        return result;
    }

    // ---------- unlock ----------
    private void ShowUnlock()
    {
        SetTitleFloatEnabled(false);
        _contentRoot.Children.Clear();
        bool exists = File.Exists(Paths.VaultFile);
        var pw = Input(exists ? "输入主密码" : "设置主密码（至少 8 位）", true);
        var pw2 = Input("再次输入主密码", true);
        var status = T("", 13, Danger);
        var btn = Btn(exists ? "解锁" : "创建保险库", Accent);
        btn.HorizontalAlignment = HorizontalAlignment.Stretch;
        btn.HorizontalContentAlignment = HorizontalAlignment.Center;
        btn.Padding = new Thickness(14, 11);

        async Task DoUnlock()
        {
            try
            {
                if (exists)
                {
                    var bytes = await File.ReadAllBytesAsync(Paths.VaultFile);
                    _data = VaultCrypto.DecryptVault(bytes, pw.Text ?? "");
                    _masterPassword = pw.Text ?? "";
                    MigrateTotpAfterLoad();
                }
                else
                {
                    if ((pw.Text ?? "").Length < 8) { status.Text = "主密码至少 8 位"; return; }
                    if (pw.Text != pw2.Text) { status.Text = "两次输入不一致"; return; }
                    _data = new VaultData();
                    _masterPassword = pw.Text!;
                    SaveVault();
                }
                OnUnlocked();
            }
            catch (WrongPasswordException) { status.Text = "主密码不正确"; }
            catch (Exception ex) { status.Text = ex.Message; }
        }
        btn.Click += async (_, _) => await DoUnlock();
        pw.KeyDown += async (_, e) => { if (e.Key == Key.Enter && exists) await DoUnlock(); };
        pw2.KeyDown += async (_, e) => { if (e.Key == Key.Enter) await DoUnlock(); };

        var panel = new StackPanel { Spacing = 13, Width = 400, HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
        try
        {
            using var s = AssetLoader.Open(new Uri("avares://SevenfVault/app-icon.png"));
            panel.Children.Add(new Image { Source = new Bitmap(s), Width = 96, Height = 96, HorizontalAlignment = HorizontalAlignment.Center });
        }
        catch { }
        var title = T("SevenfVault", 30, null, true);
        title.HorizontalAlignment = HorizontalAlignment.Center;
        panel.Children.Add(title);
        var sub = T(exists ? "输入主密码解锁你的保险库" : "第一次使用：设置主密码创建保险库", 14, TextSub);
        sub.HorizontalAlignment = HorizontalAlignment.Center;
        panel.Children.Add(sub);
        panel.Children.Add(pw);
        if (!exists) panel.Children.Add(pw2);
        panel.Children.Add(btn);
        panel.Children.Add(status);
        panel.Children.Add(T("主密码忘记将无法恢复，保险库无法找回。请务必记牢，并做好加密备份。", 12, TextSub));
        _contentRoot.Children.Add(new Border { Background = SidebarBg, Child = panel });
        pw.Focus();
    }

    /// 2.4.6 migration after unlock load / import: legacy entry TOTP
    /// becomes independent records; TOTP-only entries that were already
    /// synced go through PendingDeletions (cloud file -> trash +
    /// tombstone on next sync). Persists when anything changed.
    private void MigrateTotpAfterLoad()
    {
        if (_data == null) return;
        var result = Totp.MigrateTotpRecords(_data);
        if (!result.Changed) return;
        foreach (var removed in result.RemovedEntries)
            if (_syncState.EntryHashes.ContainsKey(removed.Id)
                && !_syncState.PendingDeletions.ContainsKey(removed.Id))
                _syncState.PendingDeletions[removed.Id] = DateTimeOffset.UtcNow.ToString("o");
        SaveVault();
        SaveSettings();
    }

    private void OnUnlocked()
    {
        Touch();
        StartTimers();
        ShowMain();
        // 2.4.11: floating window is a switch (top-right arrow), not a
        // resident window next to the main window; unlock always lands
        // on the main window with the switch off.
        _floatingMode.TurnOff();
        if (_settings.ShowFloating) { _settings.ShowFloating = false; SaveSettings(); }
        // Pending uploads/deletions retry on unlock even if auto-sync off.
        if (_data!.Nextcloud.Enabled
            && (_data.Nextcloud.AutoSync || _syncState.PendingUploads.Count > 0
                || _syncState.PendingTotpUploads.Count > 0
                || _syncState.PendingDeletions.Count > 0
                || _syncState.PendingTotpDeletions.Count > 0))
            _ = SyncNow(silent: true);
    }

    public void Lock() => Lock(bringToFront: false);
    /// Lock from the floating window / tray: main window is hidden in
    /// floating mode, so the unlock screen must come to the front.
    public void LockFromFloating() => Lock(bringToFront: true);
    private void Lock(bool bringToFront)
    {
        if (_data == null) return;
        bool wasFloating = _floatingMode.FloatingOn;
        _data = null; _masterPassword = "";
        _syncTimer?.Stop(); _emailTimer?.Stop(); StopTotpRefresh();
        _floatingMode.TurnOff();
        _settings.ShowFloating = false; SaveSettings();
        CloseFloatingWindow();
        ShowInTaskbar = true;
        ShowUnlock();
        if (bringToFront || wasFloating)
        { Show(); WindowState = WindowState.Normal; Activate(); }
        UpdateTray();
    }

    private void StartTimers()
    {
        // 2.4.18: no auto-lock timer — only sync runs on a timer.
        RestartSyncTimer();
        // 2.4.21: weekly email backup; check on unlock, then hourly.
        // The 7-day gate lives in EmailBackup.IsDue, so an hourly
        // tick is cheap and a missed week sends at next unlock.
        _emailTimer?.Stop();
        _emailTimer = new DispatcherTimer { Interval = TimeSpan.FromHours(1) };
        _emailTimer.Tick += async (_, _) => await CheckEmailBackup();
        _emailTimer.Start();
        _ = CheckEmailBackup();
    }

    private async Task CheckEmailBackup(bool force = false)
    {
        if (_emailChecking || _data == null) return;
        var cfg = _settings.EmailBackup ??= new EmailBackupConfig();
        if (!force && !cfg.Enabled) return;
        if (!_data.Nextcloud.Enabled)
        {
            if (force) await Msg("邮件备份", "需先启用 Nextcloud 同步，才能取 SevenfVault/backup 里的备份。");
            return;
        }
        _emailChecking = true;
        try
        {
            var effective = force
                ? new EmailBackupConfig
                {
                    Enabled = true, SmtpHost = cfg.SmtpHost, SmtpPort = cfg.SmtpPort,
                    UseTls = cfg.UseTls, Username = cfg.Username,
                    PasswordProtected = cfg.PasswordProtected,
                    From = cfg.From, Recipients = cfg.Recipients,
                }
                : cfg;
            string password = "";
            try { password = SecretProtector.Unprotect(cfg.PasswordProtected); }
            catch { if (force) await Msg("邮件备份", "SMTP 密码解密失败，请重新填写并保存。"); return; }
            var nc = _data.Nextcloud;
            var result = await EmailBackup.TrySendWeeklyAsync(
                effective, password,
                force ? null : _settings.LastEmailBackupAt,
                DateTimeOffset.Now,
                ct => _sync.DownloadLatestBackupAsync(nc, ct: ct));
            if (result.Outcome == "sent")
            {
                _settings.LastEmailBackupAt = result.LastSentAt;
                SaveSettings();
            }
            if (force) await Msg("邮件备份", result.Message);
        }
        finally { _emailChecking = false; }
    }
    private void RestartSyncTimer()
    {
        _syncTimer?.Stop();
        if (_data?.Nextcloud is { Enabled: true, AutoSync: true } cfg)
        {
            _syncTimer = new DispatcherTimer { Interval = TimeSpan.FromMinutes(Math.Max(1, cfg.IntervalMinutes)) };
            _syncTimer.Tick += async (_, _) => await SyncNow(silent: true);
            _syncTimer.Start();
        }
    }

    // ---------- main: left sidebar (options + generator) / right content ----------
    private string _search = "";
    private string _categoryFilter = "全部";
    private string _section = "vault";
    private string _settingsTab = "sync"; // 同步设置/应用设置/备份与解码 标签卡
    private VaultEntry? _selected;
    private StackPanel? _entryListPanel;
    private Panel? _detailPanel;
    private Panel? _contentPanel;

    // generator state (sidebar)
    private int _genLength = 20;
    private bool _genUpper = true, _genLower = true, _genDigits = true, _genSymbols = true;
    private string _genOutput = "";

    private void ShowMain()
    {
        SetTitleFloatEnabled(true);
        _contentRoot.Children.Clear();
        var grid = new Grid { ColumnDefinitions = new ColumnDefinitions("292,*") };
        var sidebar = BuildSidebar();
        Grid.SetColumn(sidebar, 0);
        _contentPanel = new Panel { Background = Bg };
        Grid.SetColumn(_contentPanel, 1);
        grid.Children.Add(sidebar);
        grid.Children.Add(_contentPanel);
        _contentRoot.Children.Add(grid);
        ShowSection(_section);
        UpdateTray();
    }

    private Control BuildSidebar()
    {
        var stack = new StackPanel { Margin = new Thickness(18, 16), Spacing = 12 };

        var brand = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
        try
        {
            using var s = AssetLoader.Open(new Uri("avares://SevenfVault/app-icon.png"));
            brand.Children.Add(new Image { Source = new Bitmap(s), Width = 40, Height = 40 });
        }
        catch { }
        var ver = typeof(MainWindow).Assembly.GetName().Version;
        brand.Children.Add(new StackPanel
        {
            Spacing = 1, VerticalAlignment = VerticalAlignment.Center,
            Children = { T("SevenfVault", 18, null, true), T($"密码管理器 · {ver?.Major}.{ver?.Minor}.{ver?.Build}", 12, TextSub) }
        });
        stack.Children.Add(brand);

        // No sync-status sentence under the vault/brand (Malan,
        // 2.4.8); status lives in 同步与设置 only.

        Button NavBtn(string text, string section, string icon)
        {
            var selected = _section == section;
            var b = Btn(text, selected ? AccentSoft : null);
            if (selected) b.Foreground = Accent;
            b.Content = new StackPanel
            {
                Orientation = Orientation.Horizontal, Spacing = 9,
                Children = { LineIcon(icon, selected ? Accent : TextSub), T(text, 14, selected ? Accent : TextMain) }
            };
            b.HorizontalAlignment = HorizontalAlignment.Stretch;
            b.HorizontalContentAlignment = HorizontalAlignment.Left;
            b.Click += (_, _) => { _section = section; ShowMain(); };
            return b;
        }
        stack.Children.Add(T("选项", 12, TextSub, true));
        stack.Children.Add(NavBtn("保险库", "vault", IconShield));
        stack.Children.Add(NavBtn("TOTP 验证", "totp", IconClock));
        stack.Children.Add(NavBtn("同步与设置", "settings", IconSliders));

        var syncBtn = MakeSyncButton(Accent2);
        syncBtn.HorizontalAlignment = HorizontalAlignment.Stretch;
        syncBtn.HorizontalContentAlignment = HorizontalAlignment.Center;
        syncBtn.Click += async (_, _) => await SyncNow();
        var lockBtn = Btn("锁定");
        lockBtn.Content = new StackPanel
        {
            Orientation = Orientation.Horizontal, Spacing = 7,
            HorizontalAlignment = HorizontalAlignment.Center,
            Children = { LineIcon(IconLock, TextSub, 16), T("锁定", 14) }
        };
        lockBtn.HorizontalAlignment = HorizontalAlignment.Stretch;
        lockBtn.HorizontalContentAlignment = HorizontalAlignment.Center;
        lockBtn.Click += (_, _) => Lock();
        stack.Children.Add(new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Children = { syncBtn, lockBtn } });

        // 新增条目 above generator config (Android parity): generated
        // password fills this box, save directly with site/username.
        stack.Children.Add(new Border { Height = 1, Background = BorderSoft, Margin = new Thickness(0, 6) });
        stack.Children.Add(T("新增条目", 15, null, true));
        var addTitle = Input("网站 / 标题");
        var addUser = Input("用户名 / 邮箱");
        var addPw = Input("密码");
        addPw.Text = _genOutput;
        var addCopy = CopyIconButton();
        addCopy.Margin = new Thickness(8, 0, 0, 0);
        addCopy.Click += async (_, _) => await CopyWithClear(addPw.Text ?? "");
        var addPwRow = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto") };
        Grid.SetColumn(addPw, 0); Grid.SetColumn(addCopy, 1);
        addPwRow.Children.Add(addPw); addPwRow.Children.Add(addCopy);
        var addSave = Btn("保存条目", Accent);
        addSave.HorizontalAlignment = HorizontalAlignment.Stretch;
        addSave.HorizontalContentAlignment = HorizontalAlignment.Center;
        var addMsg = T("", 12, TextSub);
        addSave.Click += (_, _) =>
        {
            if (_data == null) return;
            var created = QuickAddEntry.CreateEntry(addTitle.Text ?? "",
                addUser.Text ?? "", addPw.Text ?? "", "");
            if (created == null) { addMsg.Text = "标题必填"; return; }
            var upsert = EntryUpsert.AddOrMerge(_data, created);
            QueueRemovedDuplicates(upsert.Removed);
            SaveVault();
            _selected = upsert.Entry;
            addMsg.Text = upsert.Merged ? "已合并到同名条目，待手动同步" : "已保存，正在上传";
            addTitle.Text = ""; addUser.Text = "";
            if (_section == "vault") { RefreshEntryList(); ShowDetail(upsert.Entry); }
            _floating?.RefreshList();
            if (upsert.Merged) MarkEditPending();
            else QueueNewEntryUpload(upsert.Entry);
        };
        stack.Children.Add(addTitle);
        stack.Children.Add(addUser);
        stack.Children.Add(addPwRow);
        stack.Children.Add(addSave);
        stack.Children.Add(addMsg);
        // password generator config (left sidebar)
        stack.Children.Add(new Border { Height = 1, Background = BorderSoft, Margin = new Thickness(0, 6) });
        stack.Children.Add(T("生成器配置", 15, null, true));
        var lenLabel = T($"长度：{_genLength}", 13);
        var len = new Slider { Minimum = 8, Maximum = 64, Value = _genLength };
        len.PropertyChanged += (_, e) =>
        {
            if (e.Property == Slider.ValueProperty) { _genLength = (int)len.Value; lenLabel.Text = $"长度：{_genLength}"; }
        };
        stack.Children.Add(lenLabel);
        stack.Children.Add(len);
        var upper = Check("大写字母", _genUpper);
        var lower = Check("小写字母", _genLower);
        var digits = Check("数字", _genDigits);
        var symbols = Check("符号", _genSymbols);
        upper.IsCheckedChanged += (_, _) => _genUpper = upper.IsChecked == true;
        lower.IsCheckedChanged += (_, _) => _genLower = lower.IsChecked == true;
        digits.IsCheckedChanged += (_, _) => _genDigits = digits.IsChecked == true;
        symbols.IsCheckedChanged += (_, _) => _genSymbols = symbols.IsChecked == true;
        stack.Children.Add(new Grid
        {
            ColumnDefinitions = new ColumnDefinitions("*,*"),
            RowDefinitions = new RowDefinitions("Auto,Auto"),
            Children = { upper, lower, digits, symbols }
        });
        Grid.SetColumn(lower, 1);
        Grid.SetRow(digits, 1);
        Grid.SetColumn(symbols, 1); Grid.SetRow(symbols, 1);

        var output = addPw; // generated password lands in 新增条目 box
        var strength = T("", 12, TextSub);
        void Gen()
        {
            _genOutput = PasswordGenerator.Generate(_genLength, _genUpper, _genLower, _genDigits, _genSymbols);
            output.Text = _genOutput;
            var (label, bits) = PasswordGenerator.Strength(_genOutput);
            strength.Text = $"强度：{label}（约 {bits:F0} bits）";
        }
        var genBtn = Btn("重新生成", Accent);
        genBtn.HorizontalAlignment = HorizontalAlignment.Stretch;
        genBtn.HorizontalContentAlignment = HorizontalAlignment.Center;
        genBtn.Click += (_, _) => Gen();
        stack.Children.Add(strength);
        stack.Children.Add(genBtn);
        if (_genOutput == "") Gen();
        else
        {
            var (label, bits) = PasswordGenerator.Strength(_genOutput);
            strength.Text = $"强度：{label}（约 {bits:F0} bits）";
        }
        stack.Children.Add(T("复制后 20 秒自动清除剪贴板。", 11, TextSub));

        return new Border
        {
            Background = SidebarBg,
            BorderBrush = BorderSoft, BorderThickness = new Thickness(0, 0, 1, 0),
            Child = MakeScroll(stack)
        };
    }

    private void ShowSection(string section)
    {
        if (_contentPanel == null) return;
        StopTotpRefresh(); // leaving the page: codes stop refreshing
        _contentPanel.Children.Clear();
        _contentPanel.Children.Add(section switch
        {
            "settings" => BuildSettings(),
            "totp" => BuildTotp(),
            _ => BuildVault()
        });
        if (section == "vault") RefreshEntryList();
    }

    private string SyncStatusText()
    {
        if (_data?.Nextcloud.Enabled != true) return "Nextcloud 同步未启用";
        var last = _syncState.LastSyncAt?.ToLocalTime().ToString("MM-dd HH:mm") ?? "从未";
        // 待上传 = new entries/records queued for immediate upload;
        // 待同步 = modifications of already-synced items, uploaded
        // only by manual 立即同步 (hash differs from last sync).
        var pendingIds = new HashSet<string>(_syncState.PendingUploads.Keys);
        var pendingTotpIds = new HashSet<string>(_syncState.PendingTotpUploads.Keys);
        int editCount = 0;
        if (_data != null)
        {
            foreach (var e in _data.Entries)
                if (!pendingIds.Contains(e.Id)
                    && _syncState.EntryHashes.TryGetValue(e.Id, out var h)
                    && WebDavSync.EntryHash(e) != h)
                    editCount++;
            foreach (var r in _data.Totps)
                if (!pendingTotpIds.Contains(r.Id)
                    && _syncState.TotpHashes.TryGetValue(r.Id, out var h)
                    && WebDavSync.TotpHash(r) != h)
                    editCount++;
        }
        int pendingCount = pendingIds.Count + pendingTotpIds.Count;
        var pending = (pendingCount > 0 ? $" · 待上传 {pendingCount} 条" : "")
            + (editCount > 0 ? $" · 待同步 {editCount} 条修改（点立即同步上传）" : "");
        return $"同步：{_syncState.LastStatus} · 上次 {last}{pending}";
    }
    // Sidebar sync sentence removed (2.4.8); settings page updates its
    // own status line explicitly after sync/config actions.
    private void RefreshSyncLabel() { }

    private Control BuildVault()
    {
        var grid = new Grid { ColumnDefinitions = new ColumnDefinitions("400,*"), Margin = new Thickness(18) };
        // Left column is a Grid with a star row for the entry
        // list (2.4.15): header/search/categories stay fixed,
        // the list ScrollViewer gets the remaining finite
        // height and actually scrolls. (A StackPanel parent
        // measures it infinitely -> no scrolling, entries
        // clipped below the window: Malan's fatal bug.)
        var left = new Grid
        {
            RowDefinitions = new RowDefinitions("Auto,Auto,Auto,*"),
            Margin = new Thickness(0, 0, 16, 0)
        };
        // Header: title left, 新建 + / 同步刷新 right. The floating
        // switch moved to the caption row (2.4.12).
        var head = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto,Auto") };
        var headTitle = T("保险库", 20, null, true);
        headTitle.VerticalAlignment = VerticalAlignment.Center;
        var addBtn = IconBtn(IconPlus, "新建条目", Accent);
        addBtn.Margin = new Thickness(0, 0, 8, 0);
        addBtn.Click += async (_, _) => await EditEntry(null);
        var syncBtn = MakeSyncButton(AccentSoft, symbolOnly: true);
        Grid.SetColumn(headTitle, 0);
        Grid.SetColumn(addBtn, 1); Grid.SetColumn(syncBtn, 2);
        head.Children.Add(headTitle);
        head.Children.Add(addBtn); head.Children.Add(syncBtn);
        head.Margin = new Thickness(0, 0, 0, 12);
        Grid.SetRow(head, 0);
        left.Children.Add(head);
        // Search title only + clear button at far right
        var search = Input("搜索条目名称");
        search.Text = _search;
        var clearBtn = IconBtn(IconClear, "清除搜索");
        clearBtn.Margin = new Thickness(8, 0, 0, 0);
        clearBtn.IsVisible = _search.Length > 0;
        search.TextChanged += (_, _) =>
        {
            _search = search.Text ?? "";
            clearBtn.IsVisible = _search.Length > 0;
            RefreshEntryList();
        };
        clearBtn.Click += (_, _) => { search.Text = ""; _search = ""; RefreshEntryList(); };
        var searchRow = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto") };
        Grid.SetColumn(search, 0); Grid.SetColumn(clearBtn, 1);
        searchRow.Children.Add(search); searchRow.Children.Add(clearBtn);
        searchRow.Margin = new Thickness(0, 0, 0, 12);
        Grid.SetRow(searchRow, 1);
        left.Children.Add(searchRow);
        // Category chips: 全部 / 收藏(star) / categories / + add
        _catPanel = new WrapPanel { Orientation = Orientation.Horizontal };
        Grid.SetRow(_catPanel, 2);
        left.Children.Add(_catPanel);
        RefreshCategories();
        // Right/bottom breathing room so the last row and the
        // scrollbar never crowd the cards.
        _entryListPanel = new StackPanel
        { Spacing = 10, Margin = new Thickness(0, 0, 6, 12) };
        var scroll = MakeScroll(_entryListPanel);
        Grid.SetRow(scroll, 3);
        left.Children.Add(scroll);
        Grid.SetColumn(left, 0);
        _detailPanel = new Panel();
        Grid.SetColumn(_detailPanel, 1);
        grid.Children.Add(left);
        grid.Children.Add(_detailPanel);
        ShowDetail(_selected);
        return grid;
    }

    private WrapPanel? _catPanel;
    private void RefreshCategories()
    {
        if (_catPanel == null || _data == null) return;
        _catPanel.Children.Clear();
        var cats = new List<string> { "全部", "收藏" };
        cats.AddRange(VaultSearch.AllCategories(_data));
        if (_categoryFilter == "★ 收藏") _categoryFilter = "收藏";
        if (!cats.Contains(_categoryFilter)) _categoryFilter = "全部";
        foreach (var cat in cats)
        {
            var captured = cat;
            bool active = _categoryFilter == cat;
            var chip = Btn(cat, active ? Accent : AccentSoft);
            chip.Foreground = active ? Brushes.White : Accent2;
            chip.CornerRadius = new CornerRadius(16);
            chip.Padding = new Thickness(16, 7);
            chip.Margin = new Thickness(0, 0, 8, 8);
            if (cat == "收藏")
                chip.Content = new StackPanel
                {
                    Orientation = Orientation.Horizontal, Spacing = 6,
                    Children = { LineIcon(IconStar, active ? Brushes.White : Accent, 15),
                                 T("收藏", 14, active ? Brushes.White : Accent2) }
                };
            chip.Click += (_, _) => { _categoryFilter = captured; RefreshCategories(); RefreshEntryList(); };
            chip.DoubleTapped += async (_, _) =>
            {
                if (captured is "全部" or "收藏") return;
                await EditCategory(captured);
            };
            _catPanel.Children.Add(chip);
        }
        var addCat = IconBtn(IconPlus, "添加分类", Accent);
        addCat.Width = 40; addCat.Height = 36;
        addCat.CornerRadius = new CornerRadius(16);
        addCat.Margin = new Thickness(0, 0, 0, 8);
        addCat.Click += async (_, _) => await EditCategory(null);
        _catPanel.Children.Add(addCat);
    }

    /// Add / rename / delete a category (Android parity). Delete
    /// button reads 删除 (not 删除分类). Entries keep existing,
    /// renamed category follows them, deleted -> uncategorized.
    private async Task EditCategory(string? existing)
    {
        var dlg = new Window
        {
            Title = existing == null ? "添加分类" : $"编辑分类「{existing}」",
            Width = 420, SizeToContent = SizeToContent.Height, Background = Bg,
            Icon = LoadIcon(), WindowStartupLocation = WindowStartupLocation.CenterOwner,
            CanResize = false
        };
        var name = Input("分类名称"); name.Text = existing ?? "";
        var err = T("", 13, Danger);
        var save = Btn(existing == null ? "添加" : "改名", Accent);
        var cancel = Btn("取消");
        cancel.Click += (_, _) => dlg.Close();
        save.Click += (_, _) =>
        {
            var n = VaultSearch.NormalizeCategory(name.Text);
            if (n.Length == 0) { err.Text = "名称必填"; return; }
            _data!.Categories ??= new();
            if (existing == null)
            {
                if (!VaultSearch.AllCategories(_data).Contains(n, StringComparer.OrdinalIgnoreCase))
                    _data.Categories.Add(n);
            }
            else
            {
                _data.Categories.RemoveAll(c => string.Equals(c, existing, StringComparison.OrdinalIgnoreCase));
                if (!_data.Categories.Contains(n, StringComparer.OrdinalIgnoreCase))
                    _data.Categories.Add(n);
                foreach (var e in _data.Entries.Where(e =>
                    string.Equals(VaultSearch.NormalizeCategory(e.Category), existing, StringComparison.OrdinalIgnoreCase)))
                { e.Category = n; e.UpdatedAt = DateTimeOffset.UtcNow; }
                if (_categoryFilter == existing) _categoryFilter = n;
                MarkEditPending();
            }
            SaveVault(); dlg.Close(); RefreshCategories(); RefreshEntryList();
        };
        var buttons = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
        if (existing != null)
        {
            var del = Btn("删除", Danger);
            del.Click += (_, _) =>
            {
                int moved = 0;
                foreach (var e in _data!.Entries.Where(e =>
                    string.Equals(VaultSearch.NormalizeCategory(e.Category), existing, StringComparison.OrdinalIgnoreCase)))
                { e.Category = ""; e.UpdatedAt = DateTimeOffset.UtcNow; moved++; }
                _data.Categories?.RemoveAll(c => string.Equals(c, existing, StringComparison.OrdinalIgnoreCase));
                if (_categoryFilter == existing) _categoryFilter = "全部";
                SaveVault(); MarkEditPending();
                dlg.Close(); RefreshCategories(); RefreshEntryList();
            };
            buttons.Children.Add(del);
        }
        buttons.Children.Add(cancel); buttons.Children.Add(save);
        ChromeDialog(dlg, new StackPanel
        {
            Margin = new Thickness(22), Spacing = 14,
            Children = { T(dlg.Title, 16, null, true), name, err, buttons }
        });
        await dlg.ShowDialog(this);
    }

    private List<VaultEntry> Filtered()
    {
        return _data!.Entries
            .Where(e => _categoryFilter == "全部"
                || (_categoryFilter == "收藏" ? e.Favorite
                    : string.Equals(VaultSearch.NormalizeCategory(e.Category),
                        _categoryFilter, StringComparison.OrdinalIgnoreCase)))
            .Where(e => VaultSearch.MatchesTitle(e, _search))
            .OrderByDescending(e => e.Favorite)
            .ThenBy(e => e.Title, StringComparer.OrdinalIgnoreCase)
            .ToList();
    }

    private void RefreshEntryList()
    {
        if (_entryListPanel == null || _data == null) return;
        _entryListPanel.Children.Clear();
        var items = Filtered();
        if (items.Count == 0)
        {
            _entryListPanel.Children.Add(T(
                _search.Trim().Length > 0 ? "没有符合条件的条目" : "还没有条目，点右上角加号添加",
                13, TextSub));
            return;
        }
        // Two title-only cards per row (Android parity); odd last
        // card keeps half width via the empty second column.
        for (int i = 0; i < items.Count; i += 2)
        {
            var row = new Grid { ColumnDefinitions = new ColumnDefinitions("*,10,*") };
            for (int j = 0; j < 2 && i + j < items.Count; j++)
            {
                var captured = items[i + j];
                var title = T(captured.Title, 15, null, true);
                title.TextWrapping = TextWrapping.NoWrap;
                title.TextTrimming = TextTrimming.CharacterEllipsis;
                title.VerticalAlignment = VerticalAlignment.Center;
                Control content = title;
                if (captured.Favorite)
                    content = new StackPanel
                    {
                        Orientation = Orientation.Horizontal, Spacing = 7,
                        Children = { LineIcon(IconStar, Accent, 15), title }
                    };
                var card = CardBox(content);
                card.Padding = new Thickness(14, 14);
                card.Cursor = new Cursor(StandardCursorType.Hand);
                if (_selected?.Id == captured.Id)
                { card.BorderBrush = Accent; card.BorderThickness = new Thickness(1.5); card.Background = AccentSoft; }
                card.PointerPressed += (_, _) =>
                { _selected = captured; RefreshEntryList(); ShowDetail(captured); };
                Grid.SetColumn(card, j * 2);
                row.Children.Add(card);
            }
            _entryListPanel.Children.Add(row);
        }
    }

    /// Tap category capsule in detail: move entry to a folder.
    private async Task MoveToCategory(VaultEntry e)
    {
        var dlg = new Window
        {
            Title = "移动到分类", Width = 400, SizeToContent = SizeToContent.Height,
            Background = Bg, Icon = LoadIcon(),
            WindowStartupLocation = WindowStartupLocation.CenterOwner, CanResize = false
        };
        var panel = new StackPanel { Margin = new Thickness(22), Spacing = 10 };
        panel.Children.Add(T("移动到分类", 16, null, true));
        var current = VaultSearch.NormalizeCategory(e.Category);
        void AddChoice(string label, string value)
        {
            var b = Btn(label + (value == current ? "（当前）" : ""),
                value == current ? Accent : AccentSoft);
            b.Foreground = value == current ? Brushes.White : Accent2;
            b.HorizontalAlignment = HorizontalAlignment.Stretch;
            b.HorizontalContentAlignment = HorizontalAlignment.Center;
            b.Click += (_, _) =>
            {
                var live = _data!.Entries.FirstOrDefault(x => x.Id == e.Id) ?? e;
                live.Category = value;
                live.UpdatedAt = DateTimeOffset.UtcNow;
                SaveVault(); MarkEditPending();
                dlg.Close(); RefreshCategories(); RefreshEntryList(); ShowDetail(live);
            };
            panel.Children.Add(b);
        }
        AddChoice("未分类", "");
        foreach (var c in VaultSearch.AllCategories(_data!)) AddChoice(c, c);
        var cancel = Btn("取消");
        cancel.Click += (_, _) => dlg.Close();
        panel.Children.Add(cancel);
        ChromeDialog(dlg, panel);
        await dlg.ShowDialog(this);
    }

    private void ShowDetail(VaultEntry? e)
    {
        if (_detailPanel == null) return;
        StopTotpRefresh();
        _detailPanel.Children.Clear();
        if (e == null)
        {
            _detailPanel.Children.Add(CardBox(T("点左侧条目直接查看详情", 14, TextSub)));
            return;
        }
        e.NormalizeAccounts();
        var accounts = e.Accounts.Count > 0
            ? e.Accounts
            : new List<VaultAccount> { new(e.Username, e.Password) };
        var editBtn = IconBtn(IconEdit, "编辑");
        editBtn.Click += async (_, _) => await EditEntry(e);
        var delBtn = IconBtn(IconTrash, "删除", null, Danger);
        delBtn.Click += async (_, _) =>
        {
            if (await Confirm("删除条目", $"确定删除「{e.Title}」？此操作不可撤销。"))
            {
                _data!.Entries.RemoveAll(x => x.Id == e.Id);
                _selected = null;
                SaveVault(); RefreshEntryList(); ShowDetail(null);
                _floating?.RefreshList();
            }
        };
        var favBtn = IconBtn(IconStar, e.Favorite ? "取消收藏" : "收藏",
            e.Favorite ? Accent : null, e.Favorite ? Brushes.White : Accent);
        favBtn.Click += (_, _) => { e.Favorite = !e.Favorite; e.UpdatedAt = DateTimeOffset.UtcNow; SaveVault(); RefreshEntryList(); ShowDetail(e); MarkEditPending(); };
        var panel = new StackPanel
        { Spacing = 12, Margin = new Thickness(0, 0, 6, 12) };
        // Top row: category capsule left, edit/favorite/delete
        // symbol buttons right-aligned (Android parity).
        var catName = VaultSearch.NormalizeCategory(e.Category);
        var catChip = Btn(catName.Length > 0 ? catName : "未分类", AccentSoft);
        catChip.Foreground = Accent2;
        catChip.CornerRadius = new CornerRadius(16);
        catChip.Padding = new Thickness(16, 7);
        catChip.VerticalAlignment = VerticalAlignment.Center;
        ToolTip.SetTip(catChip, "点击移动到分类");
        catChip.Click += async (_, _) => await MoveToCategory(e);
        var topRow = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto,Auto,Auto") };
        Grid.SetColumn(catChip, 0);
        foreach (var (btn, col) in new[] { (editBtn, 1), (favBtn, 2), (delBtn, 3) })
        { btn.Margin = new Thickness(8, 0, 0, 0); Grid.SetColumn(btn, col); }
        topRow.Children.Add(catChip); topRow.Children.Add(editBtn);
        topRow.Children.Add(favBtn); topRow.Children.Add(delBtn);
        panel.Children.Add(topRow);
        panel.Children.Add(T(e.Title, 22, null, true));
        if (e.Tags.Count > 0)
            panel.Children.Add(T($"标签：{string.Join("、", e.Tags)}", 13, TextSub));
        // Website first, above the account sections.
        if (!string.IsNullOrWhiteSpace(e.Url))
        {
            var urlPanel = new StackPanel { Spacing = 6 };
            urlPanel.Children.Add(T("网址", 12, TextSub));
            var urlBtn = Btn(e.Url);
            urlBtn.Click += (_, _) =>
            {
                try { Process.Start(new ProcessStartInfo(e.Url) { UseShellExecute = true }); } catch { }
            };
            urlPanel.Children.Add(urlBtn);
            panel.Children.Add(CardBox(urlPanel));
        }
        // Each account group gets its own small section card. The vault
        // is accounts/passwords only; TOTP lives on its own page.
        var visibleAccounts = accounts
            .Where(a => a.Username.Length > 0 || a.Password.Length > 0).ToList();
        if (visibleAccounts.Count == 0) visibleAccounts = accounts;
        for (int i = 0; i < visibleAccounts.Count; i++)
        {
            var acc = visibleAccounts[i];
            var accPanel = new StackPanel { Spacing = 6 };
            if (visibleAccounts.Count > 1)
                accPanel.Children.Add(T($"账号 {i + 1}", 13, Accent, true));
            var copyUserBtn = CopyIconButton();
            ToolTip.SetTip(copyUserBtn, "复制用户名");
            copyUserBtn.Click += async (_, _) => await CopyWithClear(acc.Username);
            var userBox = Input("用户名"); userBox.Text = acc.Username; userBox.IsReadOnly = true;
            var userRow = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto") };
            copyUserBtn.Margin = new Thickness(8, 0, 0, 0);
            Grid.SetColumn(userBox, 0); Grid.SetColumn(copyUserBtn, 1);
            userRow.Children.Add(userBox); userRow.Children.Add(copyUserBtn);
            accPanel.Children.Add(userRow);
            bool shown = false;
            var pwBox = Input("密码", true); pwBox.Text = acc.Password; pwBox.IsReadOnly = true;
            var showBtn = IconBtn(IconEye, "显示密码");
            showBtn.Margin = new Thickness(8, 0, 0, 0);
            showBtn.Click += (_, _) =>
            {
                shown = !shown;
                pwBox.PasswordChar = shown ? '\0' : '●';
                showBtn.Content = LineIcon(shown ? IconEyeOff : IconEye, Accent, 19);
                ToolTip.SetTip(showBtn, shown ? "隐藏密码" : "显示密码");
            };
            var copyPwBtn = CopyIconButton();
            ToolTip.SetTip(copyPwBtn, "复制密码");
            copyPwBtn.Margin = new Thickness(8, 0, 0, 0);
            copyPwBtn.Click += async (_, _) => await CopyWithClear(acc.Password);
            var pwRow = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto,Auto") };
            Grid.SetColumn(pwBox, 0); Grid.SetColumn(showBtn, 1); Grid.SetColumn(copyPwBtn, 2);
            pwRow.Children.Add(pwBox); pwRow.Children.Add(showBtn); pwRow.Children.Add(copyPwBtn);
            accPanel.Children.Add(pwRow);
            panel.Children.Add(CardBox(accPanel));
        }
        if (!string.IsNullOrWhiteSpace(e.Notes))
        {
            var notesPanel = new StackPanel { Spacing = 6 };
            notesPanel.Children.Add(T("备注", 12, TextSub));
            notesPanel.Children.Add(T(e.Notes, 14));
            panel.Children.Add(CardBox(notesPanel));
        }
        panel.Children.Add(T($"更新于 {e.UpdatedAt.ToLocalTime():yyyy-MM-dd HH:mm}", 12, TextSub));
        _detailPanel.Children.Add(MakeScroll(panel));
    }

    private async Task CopyWithClear(string text)
    {
        if (string.IsNullOrEmpty(text)) return;
        var clip = TopLevel.GetTopLevel(this)?.Clipboard;
        if (clip == null) return;
        await clip.SetTextAsync(text);
        Touch();
        _ = Task.Run(async () =>
        {
            await Task.Delay(TimeSpan.FromSeconds(20));
            await Dispatcher.UIThread.InvokeAsync(async () =>
            {
                try
                {
                    var current = await clip.GetTextAsync();
                    if (current == text) await clip.ClearAsync();
                }
                catch { }
            });
        });
    }
    public Task CopyFromFloating(string text) => CopyWithClear(text);

    // ---------- TOTP ----------
    private void RegisterTotpUpdater(Action update)
    {
        _totpUpdaters.Add(update);
        update();
        if (_totpTimer == null)
        {
            _totpTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
            _totpTimer.Tick += (_, _) =>
            {
                if (_data == null) { StopTotpRefresh(); return; }
                foreach (var u in _totpUpdaters.ToArray()) u();
            };
        }
        _totpTimer.Start();
    }
    private void StopTotpRefresh()
    {
        _totpUpdaters.Clear();
        _totpTimer?.Stop();
    }

    /// Big current code + countdown bar + copy (20 s clipboard clear via
    /// CopyWithClear), refreshed every second while visible. When
    /// <paramref name="active"/> is given the refresh only runs while it
    /// returns true (expanded row on the TOTP page).
    private (Control Block, Action Update) TotpCodeBlock(TotpRecord e, Func<bool>? active = null)
    {
        var info = Totp.TryParse(e.Totp)!;
        var codeLabel = T("", 30, null, true);
        codeLabel.VerticalAlignment = VerticalAlignment.Center;
        var copyBtn = Btn("复制验证码", Accent);
        copyBtn.VerticalAlignment = VerticalAlignment.Center;
        var current = "";
        copyBtn.Click += async (_, _) => await CopyWithClear(current);
        var remainLabel = T("", 12, TextSub);
        var bar = new ProgressBar
        {
            Minimum = 0, Maximum = info.Period, Height = 6,
            Foreground = Accent, Background = AccentSoft
        };
        void Update()
        {
            if (active != null && !active()) return;
            long now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            current = Totp.TotpCode(e.Totp, now) ?? "";
            codeLabel.Text = Totp.FormatCode(current);
            int rem = Totp.RemainingSeconds(e.Totp, now);
            remainLabel.Text = $"剩余 {rem} 秒";
            bar.Value = rem;
            bar.Foreground = rem <= 5 ? Danger : Accent;
        }
        RegisterTotpUpdater(Update);
        var block = new StackPanel
        {
            Spacing = 8,
            Children =
            {
                new StackPanel
                {
                    Orientation = Orientation.Horizontal, Spacing = 14,
                    Children = { codeLabel, copyBtn }
                },
                bar, remainLabel
            }
        };
        return (block, Update);
    }

    /// TOTP page: independent TotpRecords only, name only by default;
    /// click a row to expand its live code + countdown + copy + delete,
    /// click again to collapse. New records can be added here by pasting
    /// a secret/link or picking a QR-code image (auto-syncs). Deleting
    /// requires re-entering the master password.
    private Control BuildTotp()
    {
        var panel = new StackPanel { Margin = new Thickness(22), Spacing = 16 };
        var totpHead = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto") };
        var totpTitle = T("TOTP 验证", 20, null, true);
        totpTitle.VerticalAlignment = VerticalAlignment.Center;
        var totpAddToggle = IconBtn(IconPlus, "新增 TOTP", Accent);
        Grid.SetColumn(totpTitle, 0);
        Grid.SetColumn(totpAddToggle, 1);
        totpHead.Children.Add(totpTitle);
        totpHead.Children.Add(totpAddToggle);
        panel.Children.Add(totpHead);

        var name = Input("名称（如 GitHub）");
        var account = Input("账号（可选）");
        var secret = Input("Base32 密钥或 otpauth:// 链接");
        var err = T("", 13, Danger);
        var addBtn = Btn("添加 TOTP", Accent);
        addBtn.Click += (_, _) =>
        {
            var record = Totp.CreateTotpRecord(name.Text, secret.Text, account.Text);
            if (record == null)
            {
                err.Foreground = Danger;
                err.Text = string.IsNullOrWhiteSpace(name.Text)
                    ? "名称必填"
                    : "密钥格式不对：需 Base32 密钥或 otpauth://totp 链接";
                return;
            }
            _data!.Totps.Add(record);
            SaveVault();
            QueueNewTotpUpload(record); // auto-sync like a new entry
            ShowSection("totp");
        };
        var scanBtn = Btn("选图识别二维码");
        scanBtn.Click += async (_, _) =>
        {
            var dlg = new OpenFileDialog
            {
                Title = "选择 TOTP 二维码图片",
                AllowMultiple = false,
                Filters = new List<FileDialogFilter>
                {
                    new() { Name = "图片", Extensions = new List<string> { "png", "jpg", "jpeg", "bmp", "gif", "webp" } },
                    new() { Name = "所有文件", Extensions = new List<string> { "*" } }
                }
            };
            var files = await dlg.ShowAsync(this);
            if (files is not { Length: > 0 }) return;
            string? decoded;
            try { decoded = DecodeQrImageFile(files[0]); }
            catch { decoded = null; }
            var info = decoded == null ? null : Totp.TryParse(decoded);
            if (decoded == null || info == null)
            {
                err.Foreground = Danger;
                err.Text = decoded == null
                    ? "没识别出二维码：换一张清晰、完整的图片，或手动粘贴密钥"
                    : "图片里的二维码不是 otpauth://totp 链接，无法添加";
                return;
            }
            secret.Text = decoded;
            if (string.IsNullOrWhiteSpace(name.Text))
                name.Text = info.Issuer.Length > 0 ? info.Issuer : info.Label;
            if (string.IsNullOrWhiteSpace(account.Text) && info.Label.Length > 0
                && info.Label != name.Text)
                account.Text = info.Label;
            err.Foreground = Accent2;
            long now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            err.Text = $"已识别二维码并填充，当前验证码 {Totp.FormatCode(Totp.TotpCode(decoded, now) ?? "")}，确认名称后点「添加 TOTP」";
        };
        var addCard = CardBox(new StackPanel
        {
            Spacing = 10,
            Children =
            {
                T("新增 TOTP", 15, null, true), name, account, secret,
                new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Children = { addBtn, scanBtn } },
                err
            }
        });
        addCard.IsVisible = _data!.Totps.Count == 0;
        totpAddToggle.Click += (_, _) => addCard.IsVisible = !addCard.IsVisible;
        panel.Children.Add(addCard);

        var items = Totp.SortedRecords(_data!.Totps);
        if (items.Count == 0)
            panel.Children.Add(T("还没有 TOTP 记录，在上方添加（粘贴密钥/链接，或选图识别二维码）。", 13, TextSub));
        foreach (var r in items)
        {
            var captured = r;
            bool expanded = false;
#if DEBUG
            expanded = Environment.GetEnvironmentVariable("SEVENFVAULT_SCREENSHOT_TOTP_EXPAND") == "1"
                       && captured == items[0];
#endif
            var chevron = LineIcon(expanded ? IconChevronUp : IconChevronDown, TextSub, 16);
            var headGrid = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto") };
            var titleLabel = T(captured.Name, 16, null, true);
            titleLabel.VerticalAlignment = VerticalAlignment.Center;
            Grid.SetColumn(titleLabel, 0);
            Grid.SetColumn(chevron, 1);
            headGrid.Children.Add(titleLabel);
            headGrid.Children.Add(chevron);

            var expandedPanel = new StackPanel { Spacing = 8, Margin = new Thickness(0, 10, 0, 2) };
            var info = Totp.TryParse(captured.Totp);
            var subParts = new[] { captured.Account, info?.Issuer ?? "", info?.Label ?? "" }
                .Where(p => p.Length > 0 && p != captured.Name).Distinct().ToList();
            if (subParts.Count > 0) expandedPanel.Children.Add(T(string.Join(" · ", subParts), 12, TextSub));
            if (info == null)
            {
                expandedPanel.Children.Add(T("TOTP 数据无效。", 13, Danger));
            }
            else
            {
                var (block, update) = TotpCodeBlock(captured, () => expanded);
                expandedPanel.Children.Add(block);
                // refresh immediately when expanded (wired below via tag)
                headGrid.Tag = update;
            }
            var sameName = SameNameVaultAccounts(captured.Name);
            if (sameName != null) expandedPanel.Children.Add(sameName);
            var editBtn = IconBtn(IconEdit, "编辑");
            editBtn.Click += async (_, _) => await EditTotpRecord(captured);
            var delBtn = IconBtn(IconTrash, "删除 TOTP", null, Danger);
            delBtn.Click += async (_, _) =>
            {
                if (!await ConfirmDeleteTotp(captured)) return;
                await DeleteTotpRecord(captured);
            };
            expandedPanel.Children.Add(new StackPanel
            {
                Orientation = Orientation.Horizontal, Spacing = 8,
                Children = { editBtn, delBtn }
            });
            expandedPanel.IsVisible = expanded;

            var card = CardBox(new StackPanel { Children = { headGrid, expandedPanel } });
            card.Cursor = new Cursor(StandardCursorType.Hand);
            card.PointerPressed += (_, ev) =>
            {
                if (ev.Source is Button) return; // copy/delete button, not a toggle
                expanded = !expanded;
                expandedPanel.IsVisible = expanded;
                chevron.Data = Geometry.Parse(expanded ? IconChevronUp : IconChevronDown);
                if (expanded && headGrid.Tag is Action update) update();
            };
            panel.Children.Add(card);
        }
        return MakeScroll(panel);
    }

    internal const string IconCopy = "M9 9 H20 V20 H9 Z M5 15 H4 V4 H15 V5";
    /// Line-drawn copy-icon button (right of a password box).
    internal static Button CopyIconButton()
    {
        var b = Btn("");
        b.Content = LineIcon(IconCopy, Accent, 18);
        b.Padding = new Thickness(9, 7);
        b.HorizontalAlignment = HorizontalAlignment.Right;
        b.VerticalAlignment = VerticalAlignment.Center;
        return b;
    }

    internal const string IconTrash = "M4 7 H20 M9.5 7 V4.5 H14.5 V7 M6.5 7 L7.5 20 H16.5 L17.5 7 M10 11 V16 M14 11 V16";
    /// Right-aligned trash-icon delete button (edit pages).
    internal static Button TrashButton()
    {
        var b = Btn("");
        b.Content = LineIcon(IconTrash, Danger, 18);
        b.Padding = new Thickness(9, 7);
        b.HorizontalAlignment = HorizontalAlignment.Right;
        return b;
    }

    /// Vault entries with the same name as a TOTP record: their accounts
    /// shown copyable inside the TOTP expanded area / edit dialog.
    /// Null when no same-name entry exists (nothing is shown then).
    private Control? SameNameVaultAccounts(string name)
    {
        if (_data == null) return null;
        var matches = VaultSearch.MatchingEntries(_data, name);
        if (matches.Count == 0) return null;
        var panel = new StackPanel { Spacing = 6 };
        panel.Children.Add(T("保险库同名条目", 13, Accent, true));
        foreach (var entry in matches)
        {
            entry.NormalizeAccounts();
            var accounts = entry.Accounts
                .Where(a => a.Username.Length > 0 || a.Password.Length > 0).ToList();
            if (accounts.Count == 0) continue;
            if (matches.Count > 1) panel.Children.Add(T(entry.Title, 13, null, true));
            for (int i = 0; i < accounts.Count; i++)
            {
                var acc = accounts[i];
                if (accounts.Count > 1)
                    panel.Children.Add(T($"账号 {i + 1}", 12, TextSub));
                var copyUser = CopyIconButton(); ToolTip.SetTip(copyUser, "复制用户名");
                copyUser.Click += async (_, _) => await CopyWithClear(acc.Username);
                var userLabel = T(acc.Username, 14);
                userLabel.VerticalAlignment = VerticalAlignment.Center;
                panel.Children.Add(new StackPanel
                {
                    Orientation = Orientation.Horizontal, Spacing = 8,
                    Children = { userLabel, copyUser }
                });
                bool shown = false;
                var pwLabel = T("••••••••", 14);
                pwLabel.VerticalAlignment = VerticalAlignment.Center;
                var showBtn = IconBtn(IconEye, "显示密码");
                showBtn.Click += (_, _) =>
                {
                    shown = !shown;
                    pwLabel.Text = shown ? acc.Password : "••••••••";
                    showBtn.Content = LineIcon(shown ? IconEyeOff : IconEye, Accent, 19);
                };
                var copyPw = CopyIconButton(); ToolTip.SetTip(copyPw, "复制密码");
                copyPw.Click += async (_, _) => await CopyWithClear(acc.Password);
                panel.Children.Add(new StackPanel
                {
                    Orientation = Orientation.Horizontal, Spacing = 8,
                    Children = { pwLabel, showBtn, copyPw }
                });
            }
        }
        return panel.Children.Count > 1 ? CardBox(panel) : null;
    }

    /// Edit a TOTP record (name / account / secret). Same-name vault
    /// accounts are shown copyable; the trash icon at the top right
    /// deletes the record after master-password confirmation.
    private async Task EditTotpRecord(TotpRecord record)
    {
        var dlg = new Window
        {
            Title = "编辑 TOTP", Width = 480, SizeToContent = SizeToContent.Height,
            Background = Bg, Icon = LoadIcon(),
            WindowStartupLocation = WindowStartupLocation.CenterOwner, CanResize = false
        };
        var name = Input("名称（如 GitHub）"); name.Text = record.Name;
        var account = Input("账号（可选）"); account.Text = record.Account;
        var secret = Input("Base32 密钥或 otpauth:// 链接"); secret.Text = record.Totp;
        var err = T("", 13, Danger);
        var save = Btn("保存", Accent);
        var cancel = Btn("取消");
        cancel.Click += (_, _) => dlg.Close();
        save.Click += (_, _) =>
        {
            var newName = (name.Text ?? "").Trim();
            if (newName.Length == 0) { err.Text = "名称必填"; return; }
            var uri = Totp.ParseTotpInput(secret.Text, newName, newName);
            if (uri == null)
            {
                err.Text = "密钥格式不对：需 Base32 密钥或 otpauth://totp 链接";
                return;
            }
            // Re-resolve the live record (a sync may have replaced
            // _data while the dialog was open).
            var live = _data!.Totps.FirstOrDefault(x => x.Id == record.Id)
                ?? record;
            if (!_data.Totps.Contains(live)) _data.Totps.Add(live);
            live.Name = newName;
            live.Account = (account.Text ?? "").Trim();
            live.Totp = uri;
            live.UpdatedAt = DateTimeOffset.UtcNow;
            SaveVault();
            dlg.Close();
            // Modification: no immediate upload, 待手动同步.
            MarkEditPending();
            ShowSection("totp");
        };
        var trash = TrashButton();
        trash.Click += async (_, _) =>
        {
            if (!await ConfirmDeleteTotp(record)) return;
            dlg.Close();
            await DeleteTotpRecord(record);
        };
        var head = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto") };
        var headLabel = T("编辑 TOTP", 17, null, true);
        headLabel.VerticalAlignment = VerticalAlignment.Center;
        Grid.SetColumn(headLabel, 0);
        Grid.SetColumn(trash, 1);
        head.Children.Add(headLabel);
        head.Children.Add(trash);
        var content = new StackPanel
        {
            Margin = new Thickness(22), Spacing = 10,
            Children = { head, name, account, secret }
        };
        var sameName = SameNameVaultAccounts(record.Name);
        if (sameName != null) content.Children.Add(sameName);
        content.Children.Add(err);
        content.Children.Add(new StackPanel
        {
            Orientation = Orientation.Horizontal, Spacing = 10,
            Children = { save, cancel }
        });
        ChromeDialog(dlg, MakeScroll(content));
        dlg.MaxHeight = 680;
        await ShowEditDialog(dlg);
    }

    /// Delete a TOTP record after master-password confirmation has
    /// passed: remove locally, queue the deletion, save and sync.
    private async Task DeleteTotpRecord(TotpRecord record)
    {
        _data!.Totps.RemoveAll(x => x.Id == record.Id);
        _syncState.PendingTotpDeletions[record.Id] = DateTimeOffset.UtcNow.ToString("o");
        _syncState.PendingTotpUploads.Remove(record.Id);
        SaveVault();
        SaveSettings();
        ShowSection("totp");
        if (_data.Nextcloud.Enabled) await SyncNow(silent: true);
    }

    /// Delete flow for a TOTP record, two steps (Android parity):
    /// first re-enter and verify the master password, then a final
    /// confirmation dialog naming the record. Wrong password or
    /// cancel at either step deletes nothing.
    private async Task<bool> ConfirmDeleteTotp(TotpRecord record)
    {
        var dlg = new Window
        {
            Title = "删除 TOTP", Width = 420, SizeToContent = SizeToContent.Height,
            Background = Bg, Icon = LoadIcon(),
            WindowStartupLocation = WindowStartupLocation.CenterOwner, CanResize = false
        };
        bool verified = false;
        var pw = Input("重新输入主密码验证", true);
        var err = T("", 13, Danger);
        var yes = Btn("验证", Accent);
        var no = Btn("取消");
        void TryVerify()
        {
            if (!VaultCrypto.VerifyMasterPassword(pw.Text, _masterPassword))
            {
                err.Text = "主密码不正确，未删除";
                return;
            }
            verified = true;
            dlg.Close();
        }
        yes.Click += (_, _) => TryVerify();
        pw.KeyDown += (_, e) => { if (e.Key == Key.Enter) TryVerify(); };
        no.Click += (_, _) => dlg.Close();
        ChromeDialog(dlg, new StackPanel
        {
            Margin = new Thickness(22), Spacing = 14,
            Children =
            {
                T($"删除 TOTP「{record.Name}」", 16, null, true),
                T("先输入主密码验证身份，验证通过后再确认删除。", 13, TextSub),
                pw, err,
                new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10, Children = { yes, no } }
            }
        });
        await dlg.ShowDialog(this);
        if (!verified) return false;
        // Step 2: final confirmation (app's own white rounded style).
        var confirm = new Window
        {
            Title = "确认删除 TOTP", Width = 420, SizeToContent = SizeToContent.Height,
            Background = Bg, Icon = LoadIcon(),
            WindowStartupLocation = WindowStartupLocation.CenterOwner, CanResize = false
        };
        bool result = false;
        var confirmYes = Btn("确认删除", Danger);
        var confirmNo = Btn("取消");
        confirmYes.Click += (_, _) => { result = true; confirm.Close(); };
        confirmNo.Click += (_, _) => confirm.Close();
        ChromeDialog(confirm, new StackPanel
        {
            Margin = new Thickness(22), Spacing = 14,
            Children =
            {
                T($"确认删除 TOTP「{record.Name}」", 16, null, true),
                T($"验证已通过。确认删除「{record.Name}」吗？删除后本机立即移除，同步后云端文件移入 trash 保留、其他设备跟着删除。", 13, TextSub),
                new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10, Children = { confirmYes, confirmNo } }
            }
        });
        await confirm.ShowDialog(this);
        return result;
    }

    /// Decode a QR code from a local image file (PNG/JPG/BMP/GIF/WebP via
    /// Avalonia's image loader, pixels fed to ZXing in Core). Null when
    /// no QR code is found. Oversized images are scaled down first.
    private static string? DecodeQrImageFile(string path)
    {
        using var bitmap = new Bitmap(path);
        var size = bitmap.PixelSize;
        int maxDim = Math.Max(size.Width, size.Height);
        Bitmap? scaled = null;
        try
        {
            var source = bitmap;
            if (maxDim > 1600)
            {
                double ratio = 1600.0 / maxDim;
                scaled = bitmap.CreateScaledBitmap(new PixelSize(
                    Math.Max(1, (int)(size.Width * ratio)),
                    Math.Max(1, (int)(size.Height * ratio))));
                source = scaled;
            }
            var px = source.PixelSize;
            using var wb = new WriteableBitmap(px, new Vector(96, 96),
                PixelFormat.Bgra8888, AlphaFormat.Unpremul);
            using (var locked = wb.Lock())
            {
                source.CopyPixels(locked, AlphaFormat.Unpremul);
                int stride = locked.RowBytes;
                var bytes = new byte[stride * px.Height];
                Marshal.Copy(locked.Address, bytes, 0, bytes.Length);
                return QrCode.DecodeBgra(bytes, px.Width, px.Height, stride);
            }
        }
        finally { scaled?.Dispose(); }
    }
    public VaultData? Data => _data;
    public bool IsUnlocked => _data != null;
    public void BringToFront()
    {
        if (_floatingMode.FloatingOn) { ExitFloatingMode(); return; }
        ShowInTaskbar = true;
        Show(); WindowState = WindowState.Normal; Activate();
    }

    /// Turn the floating window on: main window hides, leaves the
    /// taskbar, tray icon remains the way back (2.4.11).
    public void EnterFloatingMode()
    {
        if (_data == null || _floatingMode.FloatingOn) return;
        _floatingMode.TurnOn();
        _settings.ShowFloating = true; SaveSettings();
        ShowFloating();
        ShowInTaskbar = false;
        Hide();
        UpdateTray();
    }

    /// Turn it off (floating X / tray / open-main): floating closes,
    /// main window and taskbar button come back.
    public void ExitFloatingMode()
    {
        _floatingMode.TurnOff();
        _settings.ShowFloating = false; SaveSettings();
        CloseFloatingWindow();
        ShowInTaskbar = true;
        Show(); WindowState = WindowState.Normal; Activate();
        UpdateTray();
    }

    private void CloseFloatingWindow()
    {
        if (_floating == null) return;
        _closingFloating = true;
        try { _floating.Close(); } finally { _closingFloating = false; }
        _floating = null;
    }

    /// Quick-add from floating window: save into vault, refresh UI.
    /// Same title (+ same username) merges into the original entry
    /// instead of duplicating it; a merge is a modification, so it
    /// waits for manual sync. A genuinely new entry auto-uploads.
    public bool QuickAdd(string title, string username, string password, string url)
    {
        if (_data == null) return false;
        var created = QuickAddEntry.CreateEntry(title, username, password, url);
        if (created == null) return false;
        var upsert = EntryUpsert.AddOrMerge(_data, created);
        QueueRemovedDuplicates(upsert.Removed);
        SaveVault();
        _selected = upsert.Entry;
        if (_section == "vault") { RefreshEntryList(); ShowDetail(upsert.Entry); }
        _floating?.RefreshList();
        Touch();
        if (upsert.Merged) MarkEditPending();
        else QueueNewEntryUpload(upsert.Entry);
        return true;
    }

    /// Same-title duplicates consolidated by a merge: queue their
    /// cloud deletions (trash + tombstone on next sync) so the
    /// duplicate does not download back from the cloud.
    private void QueueRemovedDuplicates(List<VaultEntry> removed)
    {
        foreach (var dup in removed)
        {
            _syncState.PendingUploads.Remove(dup.Id);
            if (_syncState.EntryHashes.ContainsKey(dup.Id)
                && !_syncState.PendingDeletions.ContainsKey(dup.Id))
                _syncState.PendingDeletions[dup.Id] =
                    DateTimeOffset.UtcNow.ToString("o");
        }
        if (removed.Count > 0) SaveSettings();
    }

    /// A modification was saved locally: no immediate upload, it is
    /// 待同步 until the user clicks 立即同步.
    private void MarkEditPending()
    {
        _syncState.LastStatus = "修改已保存，待手动同步";
        SaveSettings();
        RefreshSyncLabel();
    }

    private async Task EditEntry(VaultEntry? existing)
    {
        var e = existing ?? new VaultEntry();
        var dlg = new Window
        {
            Title = existing == null ? "新建条目" : "编辑条目",
            Width = 480, SizeToContent = SizeToContent.Height, Background = Bg, Icon = LoadIcon(),
            WindowStartupLocation = WindowStartupLocation.CenterOwner, CanResize = false
        };
        var title = Input("标题（必填）"); title.Text = e.Title;
        title.HorizontalAlignment = HorizontalAlignment.Stretch;
        // Account groups editor: full-width card aligned with the
        // other fields (the old Expander rendered half-width, Malan
        // 2.4.11). Header row toggles the body; 添加账号 adds a
        // group, each group deletable but at least one remains.
        e.NormalizeAccounts();
        var accRows = new List<(TextBox User, TextBox Pw)>();
        var accPanel = new StackPanel
        { Spacing = 10, HorizontalAlignment = HorizontalAlignment.Stretch };
        var accHeaderLabel = T("账号", 14, Accent, true);
        accHeaderLabel.VerticalAlignment = VerticalAlignment.Center;
        var accChevron = IconBtn(IconChevronFlatUp, "收起账号");
        accChevron.Width = 40; accChevron.Height = 34;
        accChevron.Background = Brushes.Transparent;
        accChevron.BorderThickness = new Thickness(0);
        bool accExpanded = true;
        void SetAccExpanded(bool expanded)
        {
            accExpanded = expanded;
            accPanel.IsVisible = expanded;
            accChevron.Content = LineIcon(
                expanded ? IconChevronFlatUp : IconChevronFlatDown, Accent, 19);
            ToolTip.SetTip(accChevron, expanded ? "收起账号" : "展开账号");
        }
        accChevron.Click += (_, _) => SetAccExpanded(!accExpanded);
        var accHeader = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto") };
        Grid.SetColumn(accHeaderLabel, 0); Grid.SetColumn(accChevron, 1);
        accHeader.Children.Add(accHeaderLabel);
        accHeader.Children.Add(accChevron);
        accHeader.PointerPressed += (_, ev) =>
        {
            if (ev.Source is Button) return;
            SetAccExpanded(!accExpanded);
        };
        var accCard = new Border
        {
            Background = Card, CornerRadius = new CornerRadius(10),
            BorderBrush = BorderSoft, BorderThickness = new Thickness(1),
            Padding = new Thickness(12),
            HorizontalAlignment = HorizontalAlignment.Stretch,
            Child = new StackPanel
            {
                Spacing = 10, HorizontalAlignment = HorizontalAlignment.Stretch,
                Children = { accHeader, accPanel }
            }
        };
        void RebuildAccountRows()
        {
            // Crash fix (2.4.12): the row TextBoxes are reused across
            // rebuilds, but after the first build each one is parented
            // inside its old sub-card. Avalonia forbids a control
            // having two parents, so re-adding them into fresh cards
            // threw on 添加账号 and killed the app. Detach every
            // reused box from its old parent before rebuilding.
            foreach (var (oldUser, oldPw) in accRows)
            {
                DetachFromParent(oldUser);
                DetachFromParent(oldPw);
            }
            accPanel.Children.Clear();
            for (int i = 0; i < accRows.Count; i++)
            {
                int idx = i;
                var (u, pwBox) = accRows[i];
                // Edit page: password plaintext by default, eye toggle
                // same row, copy icon; no random generator here.
                var eyeBtn = IconBtn(IconEyeOff, "隐藏密码");
                eyeBtn.Margin = new Thickness(8, 0, 0, 0);
                eyeBtn.Click += (_, _) =>
                {
                    bool hide = pwBox.PasswordChar == '\0';
                    pwBox.PasswordChar = hide ? '●' : '\0';
                    eyeBtn.Content = LineIcon(hide ? IconEye : IconEyeOff, Accent, 19);
                    ToolTip.SetTip(eyeBtn, hide ? "显示密码" : "隐藏密码");
                };
                var copyPwBtn = CopyIconButton();
                copyPwBtn.Margin = new Thickness(8, 0, 0, 0);
                copyPwBtn.Click += async (_, _) => await CopyWithClear(pwBox.Text ?? "");
                var pwRow = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto,Auto") };
                Grid.SetColumn(pwBox, 0); Grid.SetColumn(eyeBtn, 1); Grid.SetColumn(copyPwBtn, 2);
                pwRow.Children.Add(pwBox); pwRow.Children.Add(eyeBtn); pwRow.Children.Add(copyPwBtn);
                var head = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto") };
                var headLabel = T(accRows.Count > 1 ? $"账号 {idx + 1}" : "账号", 13, Accent, true);
                headLabel.VerticalAlignment = VerticalAlignment.Center;
                Grid.SetColumn(headLabel, 0);
                head.Children.Add(headLabel);
                if (accRows.Count > 1)
                {
                    var delBtn = Btn("删除此组", Danger);
                    delBtn.Padding = new Thickness(10, 4);
                    delBtn.Click += (_, _) => { accRows.RemoveAt(idx); RebuildAccountRows(); };
                    Grid.SetColumn(delBtn, 1);
                    head.Children.Add(delBtn);
                }
                u.HorizontalAlignment = HorizontalAlignment.Stretch;
                pwBox.HorizontalAlignment = HorizontalAlignment.Stretch;
                pwRow.HorizontalAlignment = HorizontalAlignment.Stretch;
                // Each account group: own full-width sub-card.
                accPanel.Children.Add(new Border
                {
                    Background = SidebarBg, CornerRadius = new CornerRadius(10),
                    BorderBrush = BorderSoft, BorderThickness = new Thickness(1),
                    Padding = new Thickness(10),
                    HorizontalAlignment = HorizontalAlignment.Stretch,
                    Child = new StackPanel
                    {
                        Spacing = 8, HorizontalAlignment = HorizontalAlignment.Stretch,
                        Children = { head, u, pwRow }
                    }
                });
            }
            var addAccBtn = Btn("添加账号");
            addAccBtn.HorizontalAlignment = HorizontalAlignment.Stretch;
            addAccBtn.HorizontalContentAlignment = HorizontalAlignment.Center;
            addAccBtn.Click += (_, _) =>
            {
                accRows.Add((Input("用户名 / 邮箱"), Input("密码")));
                SetAccExpanded(true);
                RebuildAccountRows();
                accRows[^1].User.Focus();
            };
            accPanel.Children.Add(addAccBtn);
            accHeaderLabel.Text = accRows.Count > 1 ? $"账号（{accRows.Count} 组）" : "账号";
        }
        var initialAccounts = e.Accounts.Count > 0
            ? e.Accounts
            : new List<VaultAccount> { new(e.Username, e.Password) };
        foreach (var a in initialAccounts)
        {
            var u = Input("用户名 / 邮箱"); u.Text = a.Username;
            var pwBox = Input("密码"); pwBox.Text = a.Password; // plaintext default
            accRows.Add((u, pwBox));
        }
        RebuildAccountRows();
        // No TOTP field here: TOTP is managed on its own page (2.4.6).
        var url = Input("网址 https://…"); url.Text = e.Url;
        var cat = Input("分类（点按选择文件夹，可空）");
        cat.Text = VaultSearch.NormalizeCategory(e.Category);
        var tags = Input("标签（逗号分隔）"); tags.Text = string.Join(",", e.Tags);
        var notes = Input("备注"); notes.Text = e.Notes; notes.AcceptsReturn = true; notes.Height = 70;
        foreach (var field in new[] { url, cat, tags, notes })
            field.HorizontalAlignment = HorizontalAlignment.Stretch;
        var err = T("", 13, Danger);
        var save = Btn("保存", Accent);
        var cancel = Btn("取消");
        cancel.Click += (_, _) => dlg.Close();
        save.Click += (_, _) =>
        {
            if (string.IsNullOrWhiteSpace(title.Text)) { err.Text = "标题必填"; return; }
            var groups = accRows
                .Select(r => new VaultAccount(r.User.Text?.Trim() ?? "", r.Pw.Text ?? ""))
                .ToList();
            // Drop fully-empty extra groups; always keep at least one.
            groups = groups.Where((g, i) => i == 0 || g.Username.Length > 0 || g.Password.Length > 0).ToList();
            if (groups.Count == 0) groups.Add(new VaultAccount());
            // Build from the form instead of mutating the captured
            // object: a sync that ran while this dialog was open
            // replaced _data, so the captured entry may be detached
            // and saving into it would silently lose the edit (the
            // vault would keep uploading the old password).
            var form = new VaultEntry
            {
                Title = title.Text!.Trim(),
                Accounts = groups,
                Totp = "", // legacy field stays empty after migration
                Url = url.Text?.Trim() ?? "",
                Category = VaultSearch.NormalizeCategory(cat.Text),
                Tags = (tags.Text ?? "").Split(new[] { ',', '，' }, StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries).ToList(),
                Notes = notes.Text ?? "",
                Favorite = existing?.Favorite ?? false, // no favorite row in edit
                UpdatedAt = DateTimeOffset.UtcNow
            };
            form.NormalizeAccounts(); // legacy fields mirror group 1
            VaultEntry saved;
            bool autoUpload;
            if (existing == null)
            {
                // Same title + same username overwrites the original
                // entry's password; same title + different username
                // becomes another account group. A merge is a
                // modification: no immediate upload, 待手动同步.
                var upsert = EntryUpsert.AddOrMerge(_data!, form);
                QueueRemovedDuplicates(upsert.Removed);
                saved = upsert.Entry;
                autoUpload = !upsert.Merged;
            }
            else
            {
                // Re-resolve the live entry by Id in the current
                // vault; re-add it if a sync removed it meanwhile.
                saved = _data!.Entries.FirstOrDefault(x => x.Id == existing.Id)
                    ?? existing;
                if (!_data.Entries.Contains(saved)) _data.Entries.Add(saved);
                saved.Title = form.Title;
                saved.Accounts = form.Accounts;
                saved.Totp = "";
                saved.Url = form.Url;
                saved.Category = form.Category;
                saved.Tags = form.Tags;
                saved.Notes = form.Notes;
                saved.Favorite = form.Favorite;
                saved.UpdatedAt = DateTimeOffset.UtcNow;
                saved.NormalizeAccounts();
                autoUpload = false; // modification: manual sync only
            }
            SaveVault();
            _selected = saved;
            dlg.Close();
            RefreshEntryList(); ShowDetail(saved);
            _floating?.RefreshList();
            if (autoUpload) QueueNewEntryUpload(saved);
            else MarkEditPending();
        };
        dlg.MaxHeight = 680;
        // Header: title left, trash-icon delete right-aligned (existing
        // entries only; new entries have nothing to delete yet).
        var editHead = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto") };
        var editHeadLabel = T(dlg.Title, 17, null, true);
        editHeadLabel.VerticalAlignment = VerticalAlignment.Center;
        Grid.SetColumn(editHeadLabel, 0);
        editHead.Children.Add(editHeadLabel);
        if (existing != null)
        {
            var trash = TrashButton();
            trash.Click += async (_, _) =>
            {
                if (!await Confirm("删除条目", $"确定删除「{existing.Title}」？云端文件将移入 trash 保留。"))
                    return;
                _data!.Entries.RemoveAll(x => x.Id == existing.Id);
                if (_selected?.Id == existing.Id) _selected = null;
                SaveVault();
                dlg.Close();
                RefreshEntryList(); ShowDetail(_selected);
                _floating?.RefreshList();
                if (_data.Nextcloud.Enabled) _ = SyncNow(silent: true);
            };
            Grid.SetColumn(trash, 1);
            editHead.Children.Add(trash);
        }
        var editScroll = MakeScroll(new StackPanel
        {
            Margin = new Thickness(22, 22, 22, 10), Spacing = 10,
            Children =
            {
                editHead, title, accCard,
                url, cat, tags, notes
            }
        });
        var editButtons = new StackPanel
        {
            Margin = new Thickness(22, 0, 22, 18), Spacing = 8,
            Children =
            {
                err,
                new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10, Children = { save, cancel } }
            }
        };
        var editGrid = new Grid { RowDefinitions = new RowDefinitions("*,Auto") };
        Grid.SetRow(editScroll, 0);
        Grid.SetRow(editButtons, 1);
        editGrid.Children.Add(editScroll);
        editGrid.Children.Add(editButtons);
        ChromeDialog(dlg, editGrid, scrollContent: false);
        await ShowEditDialog(dlg);
    }

    private Control BuildSettings()
    {
        var cfg = _data!.Nextcloud;
        cfg.Normalize(); // legacy MalanVault/ path shown corrected as SevenfVault/
        var ncEnabled = Check("启用 Nextcloud 同步", cfg.Enabled);
        var ncServer = Input("服务器地址，如 https://cloud.example.com"); ncServer.Text = cfg.ServerUrl;
        var ncUser = Input("Nextcloud 用户名"); ncUser.Text = cfg.Username;
        var ncPass = Input("应用密码（在 Nextcloud 安全设置里创建）", true); ncPass.Text = cfg.AppPassword;
        var ncPath = Input("远程路径"); ncPath.Text = cfg.RemotePath;
        var ncAuto = Check("自动双向同步", cfg.AutoSync);
        var ncInterval = Input("自动同步间隔（分钟）"); ncInterval.Text = cfg.IntervalMinutes.ToString();
        var ncStatus = T(SyncStatusText(), 13, TextSub);
        var saveNc = Btn("保存同步配置", Accent);
        saveNc.Click += async (_, _) =>
        {
            cfg.Enabled = ncEnabled.IsChecked == true;
            cfg.ServerUrl = ncServer.Text?.Trim() ?? "";
            cfg.Username = ncUser.Text?.Trim() ?? "";
            cfg.AppPassword = ncPass.Text ?? "";
            cfg.RemotePath = NextcloudConfig.NormalizeRemotePath(ncPath.Text);
            ncPath.Text = cfg.RemotePath; // show the corrected path back
            cfg.AutoSync = ncAuto.IsChecked == true;
            cfg.IntervalMinutes = int.TryParse(ncInterval.Text, out var m) ? Math.Clamp(m, 1, 1440) : 5;
            SaveVault(); RestartSyncTimer(); RefreshSyncLabel();
            ncStatus.Text = "配置已保存（加密存储在保险库内）";
            if (cfg.Enabled) await SyncNow();
            ncStatus.Text = SyncStatusText();
        };
        var syncNowBtn = MakeSyncButton(null);
        syncNowBtn.Click += async (_, _) => { await SyncNow(); ncStatus.Text = SyncStatusText(); };
        var ncPanel = new StackPanel
        {
            Spacing = 10,
            Children =
            {
                T("Nextcloud 双向同步（WebDAV）", 16, null, true),
                T("只同步加密后的保险库文件，服务器上看不到明文。建议用应用密码，不要用登录密码。", 12, TextSub),
                ncEnabled, ncServer, ncUser, ncPass, ncPath, ncAuto, ncInterval, ncStatus,
                new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10, Children = { saveNc, syncNowBtn } }
            }
        };

        var lockNote = T("不自动锁定：只有退出程序或关机重启后才需要输入主密码，手动锁定在保险库页。", 12, TextSub);
        var showFloat = Check("悬浮窗模式（开启后主界面隐藏到托盘）", _floatingMode.FloatingOn);
        var opacityLabel = T($"悬浮窗不透明度：{_settings.FloatingOpacity:P0}", 13);
        var opacity = new Slider { Minimum = 0.3, Maximum = 1, Value = _settings.FloatingOpacity, Width = 280 };
        opacity.PropertyChanged += (_, e) =>
        {
            if (e.Property == Slider.ValueProperty)
            {
                _settings.FloatingOpacity = opacity.Value;
                opacityLabel.Text = $"悬浮窗不透明度：{opacity.Value:P0}";
                if (_floating != null) _floating.Opacity = opacity.Value;
            }
        };
        var trayCheck = Check("关闭时最小化到托盘", _settings.MinimizeToTray);
        var autoStart = Check("开机自启", _settings.AutoStart);
        // 文件生成位置 (2.4.17): exports land here; empty = Desktop.
        var exportDirLabel = T("", 13, TextSub);
        void RefreshExportDirLabel() =>
            exportDirLabel.Text = string.IsNullOrWhiteSpace(_settings.ExportDirectory)
                ? "当前：桌面（默认）" + (EffectiveExportDirectory().Length > 0
                    ? $"\n{EffectiveExportDirectory()}" : "")
                : $"当前：{_settings.ExportDirectory}";
        RefreshExportDirLabel();
        var pickExportDir = Btn("选择文件夹");
        pickExportDir.Click += async (_, _) =>
        {
            var dlg = new OpenFolderDialog
            {
                Title = "选择文件生成位置",
                Directory = Directory.Exists(EffectiveExportDirectory())
                    ? EffectiveExportDirectory() : null
            };
            var picked = await dlg.ShowAsync(this);
            if (!string.IsNullOrWhiteSpace(picked))
            {
                _settings.ExportDirectory = picked;
                SaveSettings();
                RefreshExportDirLabel();
            }
        };
        var resetExportDir = Btn("恢复默认（桌面）");
        resetExportDir.Click += (_, _) =>
        {
            _settings.ExportDirectory = "";
            SaveSettings();
            RefreshExportDirLabel();
        };
        var saveSettings = Btn("保存设置", Accent);
        saveSettings.Click += (_, _) =>
        {
            _settings.ShowFloating = showFloat.IsChecked == true;
            _settings.MinimizeToTray = trayCheck.IsChecked == true;
            _settings.AutoStart = autoStart.IsChecked == true;
            SaveSettings();
            SetAutoStart(_settings.AutoStart);
            // Same switch as the top-right arrow button: checking it
            // enters floating mode (main hides to tray), unchecking
            // restores the main window. No resident pair either way.
            if (_settings.ShowFloating && !_floatingMode.FloatingOn) EnterFloatingMode();
            else if (!_settings.ShowFloating && _floatingMode.FloatingOn) ExitFloatingMode();
        };
        var settingsPanel = new StackPanel
        {
            Spacing = 10,
            Children =
            {
                T("应用设置", 16, null, true), lockNote, showFloat, opacityLabel, opacity,
                trayCheck, autoStart,
                T("文件生成位置", 14, null, true),
                T("导出的加密备份、明文文件生成到这里。", 12, TextSub),
                exportDirLabel,
                new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10, Children = { pickExportDir, resetExportDir } },
                saveSettings,
                T("标题栏右上角箭头按钮开启悬浮窗：主界面隐藏、任务栏不显示，只留托盘图标；关闭悬浮窗或托盘菜单「显示主界面」恢复。全局快捷键 Ctrl+Alt+P 唤出主窗口。悬浮窗除输入框、文字、按键外全部透明，拖顶部一行移动。", 12, TextSub)
            }
        };

        var exportBtn = Btn("导出加密备份");
        exportBtn.Click += async (_, _) =>
        {
            var path = await ExportTargetPath($"vault-backup-{DateTime.Now:yyyyMMdd-HHmm}.mvlt");
            if (path == null) return;
            try
            {
                File.Copy(Paths.VaultFile, path, false);
                await Msg("导出完成", $"加密备份已导出到：\n{path}\n恢复时用「导入加密备份」，仍需主密码。");
            }
            catch (Exception ex) { await Msg("导出失败", ex.Message); }
        };
        var importBtn = Btn("导入加密备份");
        importBtn.Click += async (_, _) =>
        {
            var dlg = new OpenFileDialog { Title = "选择加密备份文件", AllowMultiple = false };
            var files = await dlg.ShowAsync(this);
            if (files is { Length: > 0 })
            {
                try
                {
                    var bytes = await File.ReadAllBytesAsync(files[0]);
                    var data = VaultCrypto.DecryptVault(bytes, _masterPassword);
                    if (data.Kind is "tombstone" or "totp-tombstone")
                    {
                        await Msg("不能导入", "这是删除标记（墓碑）文件，不含账号密码，只能查看，不能导入。");
                        return;
                    }
                    if (data.Kind is "entry" or "totp")
                    {
                        // Single entry / TOTP record file: merge just this
                        // one, never replace the whole vault. An old entry
                        // carrying a legacy Totp migrates it to a record.
                        string title, detail = "";
                        long now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
                        if (data.Kind == "totp")
                        {
                            var rec = data.Totps.FirstOrDefault();
                            title = rec?.Name ?? "";
                            if (rec != null)
                            {
                                if (rec.Account.Length > 0) detail += $"\n账号：{rec.Account}";
                                var code = Totp.TotpCode(rec.Totp, now);
                                if (code != null)
                                    detail += $"\nTOTP 验证码：{Totp.FormatCode(code)}（剩余 {Totp.RemainingSeconds(rec.Totp, now)} 秒）";
                                else detail += "\nTOTP 数据无效";
                            }
                        }
                        else
                        {
                            var imp = data.Entries.FirstOrDefault();
                            title = imp?.Title ?? "";
                            if (imp != null)
                            {
                                imp.NormalizeAccounts();
                                var users = imp.Accounts.Select(a => a.Username)
                                    .Where(u => u.Length > 0).ToList();
                                if (users.Count > 0) detail += $"\n账号：{string.Join("、", users)}";
                                var code = Totp.TotpCode(imp.Totp, now);
                                if (code != null)
                                    detail += $"\n含 TOTP（导入后转为独立记录），验证码：{Totp.FormatCode(code)}（剩余 {Totp.RemainingSeconds(imp.Totp, now)} 秒）";
                                else if (!string.IsNullOrWhiteSpace(imp.Totp))
                                    detail += "\n含 TOTP 数据（无效，导入后转为独立记录保留）";
                            }
                        }
                        if (!await Confirm("导入当前这条",
                            $"把「{title}」合并进当前保险库，不覆盖整库。同条目已存在时保留较新版本。{detail}\n确定继续？")) return;
                        var r = WebDavSync.ImportDecodedEntry(_data!, data);
                        if (r.Outcome == "rejected")
                        {
                            await Msg("不能导入", r.Message);
                            return;
                        }
                        if (r.Entry != null)
                        {
                            _syncState.KnownTombstones.Remove(r.Entry.Id);
                            _syncState.PendingDeletions.Remove(r.Entry.Id);
                            _selected = r.Entry;
                        }
                        foreach (var recordId in r.TotpRecordIds ?? Array.Empty<string>())
                        {
                            _syncState.KnownTotpTombstones.Remove(recordId);
                            _syncState.PendingTotpDeletions.Remove(recordId);
                            _syncState.PendingTotpUploads[recordId] =
                                DateTimeOffset.UtcNow.ToString("o");
                        }
                        SaveVault();
                        SaveSettings();
                        ShowMain();
                        if (r.Entry != null && _data!.Entries.Any(e => e.Id == r.Entry.Id))
                            QueueNewEntryUpload(r.Entry);
                        else if ((r.TotpRecordIds?.Count ?? 0) > 0 && _data!.Nextcloud.Enabled)
                            _ = SyncNow(silent: true, newUpload: true);
                        await Msg(r.Outcome == "kept-local" ? "未覆盖" : "导入完成", r.Message);
                        return;
                    }
                    // Whole vault: migrate legacy entry TOTP to records
                    // before counting / replacing.
                    var migration = Totp.MigrateTotpRecords(data);
                    if (!await Confirm("导入备份",
                        $"导入将覆盖当前保险库（条目 {data.Entries.Count} 条、TOTP 记录 {data.Totps.Count} 条），确定继续？")) return;
                    _data = data; _selected = null;
                    foreach (var removed in migration.RemovedEntries)
                        if (_syncState.EntryHashes.ContainsKey(removed.Id)
                            && !_syncState.PendingDeletions.ContainsKey(removed.Id))
                            _syncState.PendingDeletions[removed.Id] =
                                DateTimeOffset.UtcNow.ToString("o");
                    SaveVault(); // persists the migrated vault (same master password)
                    SaveSettings();
                    ShowMain();
                    await Msg("导入完成", "备份已导入并解锁。");
                }
                catch (WrongPasswordException) { await Msg("导入失败", "备份的主密码与当前主密码不同，无法导入。"); }
                catch (Exception ex) { await Msg("导入失败", ex.Message); }
            }
        };
        var plainExportBtn = Btn("导出明文（危险）", Danger);
        plainExportBtn.Click += async (_, _) =>
        {
            if (!await Confirm("导出明文",
                "明文文件包含全部账号密码和 TOTP 密钥，未加密。只在可信设备上保存，用后立即删除。确定继续？")) return;
            var path = await ExportTargetPath($"sevenfvault-plaintext-{DateTime.Now:yyyyMMdd-HHmm}.txt");
            if (path == null) return;
            try
            {
                await File.WriteAllTextAsync(path, PlaintextExport.Build(_data!));
                await Msg("导出完成", $"明文已导出到：\n{path}\n（含 TOTP 段，如有记录）请妥善保管，用后删除。");
            }
            catch (Exception ex) { await Msg("导出失败", ex.Message); }
        };
        // Weekly email backup (2.4.21): newest SevenfVault/backup
        // file mailed to the specified recipient(s) every 7 days.
        var em = _settings.EmailBackup ??= new EmailBackupConfig();
        var emEnabled = Check("每周自动发送最新备份到邮箱", em.Enabled);
        var emHost = Input("SMTP 服务器，如 smtp.qq.com"); emHost.Text = em.SmtpHost;
        var emPort = Input("SMTP 端口（587=STARTTLS，465=SSL）"); emPort.Text = em.SmtpPort.ToString();
        var emTls = Check("使用 TLS/SSL", em.UseTls);
        var emUser = Input("SMTP 用户名（通常是发件邮箱）"); emUser.Text = em.Username;
        var emPass = Input(em.PasswordProtected.Length > 0
            ? "SMTP 密码/授权码（已保存，留空不改）" : "SMTP 密码/授权码", true);
        var emFrom = Input("发件人邮箱"); emFrom.Text = em.From;
        var emTo = Input("收件人邮箱，多个用逗号分隔"); emTo.Text = em.Recipients;
        var emStatus = T(_settings.LastEmailBackupAt is { } lastEm
            ? $"上次发送：{lastEm.LocalDateTime:yyyy-MM-dd HH:mm}"
            : "尚未发送过", 12, TextSub);
        void SaveEmailConfig()
        {
            em.Enabled = emEnabled.IsChecked == true;
            em.SmtpHost = emHost.Text?.Trim() ?? "";
            em.SmtpPort = int.TryParse(emPort.Text, out var port) ? port : 587;
            em.UseTls = emTls.IsChecked == true;
            em.Username = emUser.Text?.Trim() ?? "";
            if (!string.IsNullOrEmpty(emPass.Text))
                em.PasswordProtected = SecretProtector.Protect(emPass.Text);
            em.From = emFrom.Text?.Trim() ?? "";
            em.Recipients = emTo.Text?.Trim() ?? "";
            em.Normalize();
            SaveSettings();
        }
        var emSave = Btn("保存邮件设置", Accent);
        emSave.Click += (_, _) =>
        {
            try
            {
                SaveEmailConfig();
                var invalid = em.Enabled ? EmailBackup.Validate(em) : "";
                emStatus.Text = invalid.Length > 0 ? invalid
                    : "已保存（SMTP 密码经 Windows DPAPI 加密，只存本机）";
                if (em.Enabled && invalid.Length == 0) _ = CheckEmailBackup();
            }
            catch (Exception ex) { emStatus.Text = ex.Message; }
        };
        var emSendNow = Btn("立即发送一次（测试）");
        emSendNow.Click += async (_, _) =>
        {
            try { SaveEmailConfig(); await CheckEmailBackup(force: true); }
            catch (Exception ex) { await Msg("邮件备份", ex.Message); }
        };
        var backupPanel = new StackPanel
        {
            Spacing = 10,
            Children =
            {
                T("加密备份", 16, null, true),
                T("备份文件本身加密，没有主密码打不开。明文导出未加密，含全部密码与 TOTP 密钥，慎用。", 12, TextSub),
                new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10, Children = { exportBtn, importBtn, plainExportBtn } },
                T("每周邮件备份", 16, null, true),
                T("每 7 天把云端 SevenfVault/backup 里最新的一份加密备份发到指定邮箱（可多个）。附件已加密，邮件不含密码；需启用 Nextcloud 同步，程序解锁运行期间检查。", 12, TextSub),
                emEnabled, emHost, emPort, emTls, emUser, emPass, emFrom, emTo, emStatus,
                new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10, Children = { emSave, emSendNow } }
            }
        };

        // Three sub-pages as one row of distinct tab cards at the
        // top (Malan, 2.4.10): 同步设置 / 应用设置 / 备份与解码.
        // Panels are built once, so typed input survives switching;
        // only the selected panel shows in the card below.
        var tabs = new (string Key, string Label, Control Panel)[]
        {
            ("sync", "同步设置", ncPanel),
            ("app", "应用设置", settingsPanel),
            ("backup", "备份与解码", backupPanel),
        };
        if (!tabs.Any(t => t.Key == _settingsTab)) _settingsTab = "sync";
        var tabRow = new Grid { ColumnDefinitions = new ColumnDefinitions("*,*,*") };
        var tabHost = CardBox(tabs.First(t => t.Key == _settingsTab).Panel);
        var tabButtons = new List<Button>();
        void SelectSettingsTab(string key)
        {
            _settingsTab = key;
            tabHost.Child = tabs.First(t => t.Key == key).Panel;
            for (int i = 0; i < tabs.Length; i++)
            {
                bool selected = tabs[i].Key == key;
                tabButtons[i].Background = selected ? Accent : Card;
                tabButtons[i].Foreground = selected ? Brushes.White : TextMain;
                tabButtons[i].BorderBrush = selected ? Accent : BorderSoft;
                tabButtons[i].BorderThickness = new Thickness(1);
                tabButtons[i].FontWeight = selected ? FontWeight.Bold : FontWeight.Normal;
            }
        }
        for (int i = 0; i < tabs.Length; i++)
        {
            var tab = tabs[i];
            var b = Btn(tab.Label);
            b.HorizontalAlignment = HorizontalAlignment.Stretch;
            b.HorizontalContentAlignment = HorizontalAlignment.Center;
            b.VerticalContentAlignment = VerticalAlignment.Center;
            b.Padding = new Thickness(8, 12);
            b.CornerRadius = new CornerRadius(12);
            b.Margin = new Thickness(i == 0 ? 0 : 5, 0, i == tabs.Length - 1 ? 0 : 5, 0);
            b.Click += (_, _) => SelectSettingsTab(tab.Key);
            Grid.SetColumn(b, i);
            tabRow.Children.Add(b);
            tabButtons.Add(b);
        }
        SelectSettingsTab(_settingsTab);

        var settingsHead = new Grid { ColumnDefinitions = new ColumnDefinitions("*") };
        var settingsTitle = T("同步与设置", 20, null, true);
        settingsTitle.VerticalAlignment = VerticalAlignment.Center;
        Grid.SetColumn(settingsTitle, 0);
        settingsHead.Children.Add(settingsTitle);
        return MakeScroll(new StackPanel
        {
            Margin = new Thickness(22), Spacing = 14,
            Children = { settingsHead, tabRow, tabHost }
        });
    }

    private bool _syncing;
    // 立即同步 buttons (sidebar + settings): refresh icon spins while
    // a sync round runs, buttons disabled against repeat clicks.
    private readonly List<(WeakReference<Button> Btn, WeakReference<ShapePath> Icon)>
        _syncButtons = new();
    private DispatcherTimer? _syncSpinTimer;
    private double _syncSpinAngle;

    private Button MakeSyncButton(IBrush? bg, bool symbolOnly = false)
    {
        var b = Btn(symbolOnly ? "" : "立即同步", bg);
        var icon = LineIcon(IconRefresh,
            bg == Accent2 || bg == Accent ? Brushes.White : Accent, symbolOnly ? 19 : 16);
        icon.RenderTransformOrigin = RelativePoint.Center;
        if (symbolOnly)
        {
            b.Content = icon;
            b.Width = 44; b.Height = 40;
            b.Padding = new Thickness(10, 8);
            b.HorizontalContentAlignment = HorizontalAlignment.Center;
            b.VerticalContentAlignment = VerticalAlignment.Center;
            ToolTip.SetTip(b, "立即同步");
            b.Click += async (_, _) => await SyncNow();
        }
        else
        b.Content = new StackPanel
        {
            Orientation = Orientation.Horizontal, Spacing = 7,
            HorizontalAlignment = HorizontalAlignment.Center,
            Children =
            {
                icon,
                T("立即同步", 14, bg == Accent2 || bg == Accent ? Brushes.White : TextMain)
            }
        };
        _syncButtons.Add((new WeakReference<Button>(b),
            new WeakReference<ShapePath>(icon)));
        b.IsEnabled = !_syncing;
        if (_syncing) icon.RenderTransform = new RotateTransform(_syncSpinAngle);
        return b;
    }

    private void SetSyncingUi(bool syncing)
    {
        _syncButtons.RemoveAll(x => !x.Btn.TryGetTarget(out _));
        foreach (var (btnRef, iconRef) in _syncButtons)
        {
            if (btnRef.TryGetTarget(out var btn)) btn.IsEnabled = !syncing;
            if (!syncing && iconRef.TryGetTarget(out var icon))
                icon.RenderTransform = null;
        }
        if (syncing)
        {
            _syncSpinTimer ??= new DispatcherTimer
            { Interval = TimeSpan.FromMilliseconds(50) };
            _syncSpinTimer.Tick -= SyncSpinTick;
            _syncSpinTimer.Tick += SyncSpinTick;
            _syncSpinTimer.Start();
        }
        else
        {
            _syncSpinTimer?.Stop();
            _syncSpinAngle = 0;
        }
    }

    private void SyncSpinTick(object? sender, EventArgs e)
    {
        _syncSpinAngle = (_syncSpinAngle + 24) % 360;
        foreach (var (_, iconRef) in _syncButtons)
            if (iconRef.TryGetTarget(out var icon))
                icon.RenderTransform = new RotateTransform(_syncSpinAngle);
    }
    private bool _syncAgainRequested;
    private bool _syncAgainUploadEdits;
    private int _editDialogsOpen;
    private bool _syncDeferredByEdit;

    /// Edit dialogs: automatic sync must not replace _data while one
    /// is open (the dialog's captured entry would detach and the
    /// save would be lost). Silent syncs defer until it closes;
    /// queued new-entry uploads / deletions then flush, while
    /// modifications stay 待手动同步.
#if DEBUG
    /// Real-UI regression (2.4.12): drive the actual new/edit
    /// dialogs — 添加账号 twice, delete a group, save multi-account,
    /// then edit-add-save. Prints ADD_ACCOUNT_TEST=PASS/FAIL.
    /// Run: SEVENFVAULT_SCREENSHOT=1 SEVENFVAULT_TEST_ADD_ACCOUNT=1
    private async Task RunAddAccountUiTest()
    {
        var desk = (IClassicDesktopStyleApplicationLifetime)
            Application.Current!.ApplicationLifetime!;
        Window Dialog() => desk.Windows.First(w =>
            w != this && w != _floating && w.IsVisible);
        Button BtnByText(Window w, string text) =>
            w.GetVisualDescendants().OfType<Button>()
             .First(b => b.Content as string == text);
        void Click(Button b) =>
            b.RaiseEvent(new Avalonia.Interactivity.RoutedEventArgs(
                Button.ClickEvent));
        async Task Settle() => await Task.Delay(250);

        // New entry: add group 2 and 3, delete one, save 2 groups.
        var newTask = EditEntry(null);
        await Settle();
        var dlg = Dialog();
        Click(BtnByText(dlg, "添加账号")); await Settle();
        Click(BtnByText(dlg, "添加账号")); await Settle();
        var boxes = dlg.GetVisualDescendants().OfType<TextBox>().ToList();
        // title, u1, p1, u2, p2, u3, p3, url, cat, tags, notes
        if (boxes.Count != 11)
            throw new Exception($"new dialog boxes={boxes.Count}, want 11");
        boxes[0].Text = "多账号测试";
        boxes[1].Text = "user1"; boxes[2].Text = "pw1";
        boxes[3].Text = "user2"; boxes[4].Text = "pw2";
        boxes[5].Text = "user3"; boxes[6].Text = "pw3";
        Click(dlg.GetVisualDescendants().OfType<Button>()
            .First(b => b.Content as string == "删除此组"));
        await Settle();
        Click(BtnByText(dlg, "保存"));
        await newTask; await Settle();
        var saved = _data!.Entries.First(e => e.Title == "多账号测试");
        saved.NormalizeAccounts();
        if (saved.Accounts.Count != 2
            || saved.Accounts[0].Username != "user2"
            || saved.Accounts[1].Username != "user3")
            throw new Exception("new save accounts wrong: "
                + string.Join(",", saved.Accounts.Select(a => a.Username)));

        // Edit existing: add another group, save 3 groups.
        var editTask = EditEntry(saved);
        await Settle();
        dlg = Dialog();
        Click(BtnByText(dlg, "添加账号")); await Settle();
        boxes = dlg.GetVisualDescendants().OfType<TextBox>().ToList();
        if (boxes.Count != 11)
            throw new Exception($"edit dialog boxes={boxes.Count}, want 11");
        boxes[5].Text = "user4"; boxes[6].Text = "pw4";
        Click(BtnByText(dlg, "保存"));
        await editTask; await Settle();
        saved.NormalizeAccounts();
        if (saved.Accounts.Count != 3
            || saved.Accounts[2].Username != "user4")
            throw new Exception("edit save accounts wrong: "
                + string.Join(",", saved.Accounts.Select(a => a.Username)));
        Console.WriteLine("ADD_ACCOUNT_TEST=PASS");
    }
#endif

    private async Task ShowEditDialog(Window dlg)
    {
        _editDialogsOpen++;
        try { await dlg.ShowDialog(this); }
        finally
        {
            _editDialogsOpen--;
            if (_editDialogsOpen == 0 && _syncDeferredByEdit)
            {
                _syncDeferredByEdit = false;
                if (_data?.Nextcloud.Enabled == true
                    && (_syncState.PendingUploads.Count > 0
                        || _syncState.PendingTotpUploads.Count > 0
                        || _syncState.PendingDeletions.Count > 0
                        || _syncState.PendingTotpDeletions.Count > 0))
                    _ = SyncNow(silent: true, newUpload: true);
                else RefreshSyncLabel();
            }
        }
    }

    /// New entry: queue it and upload immediately (no manual 立即同步,
    /// regardless of the auto-sync interval toggle). Offline failures stay
    /// in PendingUploads and retry on unlock / next sync.
    private void QueueNewEntryUpload(VaultEntry e)
    {
        _syncState.PendingUploads[e.Id] = DateTimeOffset.UtcNow.ToString("o");
        SaveSettings();
        if (_data?.Nextcloud.Enabled == true)
        {
            _syncState.LastStatus = "新条目正在上传到云端…";
            RefreshSyncLabel();
            _ = SyncNow(silent: true, newUpload: true);
        }
    }

    /// New TOTP record: same immediate-upload queue as a new entry.
    private void QueueNewTotpUpload(TotpRecord r)
    {
        _syncState.PendingTotpUploads[r.Id] = DateTimeOffset.UtcNow.ToString("o");
        SaveSettings();
        if (_data?.Nextcloud.Enabled == true)
        {
            _syncState.LastStatus = "新 TOTP 正在上传到云端…";
            RefreshSyncLabel();
            _ = SyncNow(silent: true, newUpload: true);
        }
    }

    /// Manual sync (silent=false, 立即同步 button) uploads
    /// modifications too. Automatic rounds (silent=true: timer,
    /// unlock, new-entry immediate upload, deletion propagation)
    /// upload new entries/records and download, but modifications
    /// of already-synced items stay 待同步 until manual sync.
    public async Task SyncNow(bool silent = false, bool newUpload = false)
    {
        if (_data == null) return;
        if (silent && _editDialogsOpen > 0)
        {
            // Never replace _data under an open edit dialog.
            _syncDeferredByEdit = true;
            return;
        }
        if (_syncing)
        {
            _syncAgainRequested = true;
            if (!silent) _syncAgainUploadEdits = true;
            return;
        }
        var cfg = _data.Nextcloud;
        cfg.Normalize(); // legacy MalanVault/ -> SevenfVault/ before save/sync
        if (!cfg.Enabled)
        {
            if (!silent) await Msg("同步未启用", "先在「同步与设置」里配置 Nextcloud 并启用。");
            return;
        }
        _syncing = true;
        SetSyncingUi(true);
        try
        {
            SaveVault();
            // Snapshot first: edits made while this round runs are
            // reapplied on top of the result instead of being
            // discarded by it (old password kept uploading).
            var snapshot = WebDavSync.CloneVaultData(_data);
            // Entry-level sync: each entry is its own encrypted remote
            // file; deletions propagate via tombstones. Local deletions
            // are detected against the sync state, so deleting an entry
            // only needs the SaveVault the delete path already does.
            var result = await _sync.SyncEntriesAsync(cfg, _data, _masterPassword,
                _syncState, uploadEdits: !silent);
            var selectedId = _selected?.Id;
            var preserved = WebDavSync.PreserveLocalChangesDuringSync(
                snapshot, _data, result.Data);
            _data = preserved.Data;
            foreach (var id in preserved.DeletedEntryIds)
                if (_syncState.EntryHashes.ContainsKey(id)
                    && !_syncState.PendingDeletions.ContainsKey(id))
                    _syncState.PendingDeletions[id] =
                        DateTimeOffset.UtcNow.ToString("o");
            foreach (var id in preserved.DeletedTotpIds)
                if (_syncState.TotpHashes.ContainsKey(id)
                    && !_syncState.PendingTotpDeletions.ContainsKey(id))
                    _syncState.PendingTotpDeletions[id] =
                        DateTimeOffset.UtcNow.ToString("o");
            if (preserved.HasPendingEdits)
                _syncState.LastStatus = result.Message
                    + "；同步期间的修改已保留，待手动同步";
            _selected = _data.Entries.FirstOrDefault(e => e.Id == selectedId);
            SaveVault();
            SaveSettings();
            RefreshEntryList();
            if (_section == "vault") ShowDetail(_selected);
            else if (_section == "totp"
                && (result.TotpUploaded + result.TotpDownloaded + result.TotpDeleted > 0))
                ShowSection("totp");
            _floating?.RefreshList();
            RefreshSyncLabel();
            if (result.Conflicts > 0)
                await Msg("同步冲突", result.Message +
                    "\n两边都改过的条目已按更新时间保留新者，旧版本另存为「（冲突副本）」条目，请检查后处理。");
            else if (newUpload)
            {
                _syncState.LastStatus = "已上传到云端";
                SaveSettings(); RefreshSyncLabel();
            }
            else if (!silent)
                await Msg("同步完成", result.Message);
        }
        catch (Exception ex)
        {
            // SaveSettings also persists queued deletions / an unfinished
            // migration recorded in the state, so they retry next time.
            _syncState.LastStatus = newUpload
                && (_syncState.PendingUploads.Count > 0 || _syncState.PendingTotpUploads.Count > 0)
                ? "待上传（已进队列，联网后自动补传）"
                : "同步失败：" + ex.Message;
            SaveSettings(); RefreshSyncLabel();
            if (!silent) await Msg("同步失败", ex.Message + "\n离线时可继续使用，下次自动重试。");
        }
        finally
        {
            _syncing = false;
            if (_syncAgainRequested && _data != null)
            {
                // Queued round starts right away: keep spinning.
                _syncAgainRequested = false;
                bool uploadEdits = _syncAgainUploadEdits;
                _syncAgainUploadEdits = false;
                _ = SyncNow(silent: !uploadEdits, newUpload: newUpload);
            }
            else SetSyncingUi(false); // done or failed: stop, re-enable
        }
    }

    private void ShowFloating()
    {
        if (_floating != null)
        {
            _floating.ResetForOpen();
            _floating.Show(); _floating.MoveToBottomRight(); _floating.Activate();
            return;
        }
        _floating = new FloatingWindow(this, _settings.FloatingPinned,
            pinned => { _settings.FloatingPinned = pinned; SaveSettings(); })
        { Opacity = _settings.FloatingOpacity };
        _floating.Closed += (_, _) =>
        {
            _floating = null;
            // User closed the floating window (X): switch off and
            // bring the main window + taskbar button back.
            if (!_closingFloating && _floatingMode.FloatingOn)
                ExitFloatingMode();
        };
        _floating.ResetForOpen();
        _floating.Show();
        // 2.4.18: opening the floating window docks it at the
        // work area's bottom-right (above the taskbar).
        _floating.MoveToBottomRight();
    }

    private void SetupTray()
    {
        try
        {
            _tray = new TrayIcon { ToolTipText = "SevenfVault 密码管理器" };
            var icon = LoadIcon();
            if (icon != null) _tray.Icon = icon;
            _tray.Clicked += (_, _) => BringToFront();
            TrayIcon.SetIcons(Application.Current!, new TrayIcons { _tray });
            UpdateTray();
        }
        catch { }
    }
    /// Tray menu rebuilt on every state change so the floating
    /// switch label always matches reality: 显示主界面 / 开启悬浮窗
    /// or 关闭悬浮窗 / 锁定 / 退出.
    private void UpdateTray()
    {
        if (_tray == null) return;
        _tray.ToolTipText = _floatingMode.FloatingOn
            ? "SevenfVault（悬浮窗模式）"
            : IsUnlocked ? "SevenfVault（已解锁）" : "SevenfVault（已锁定）";
        var menu = new NativeMenu();
        var open = new NativeMenuItem("显示主界面");
        open.Click += (_, _) => BringToFront();
        menu.Items.Add(open);
        if (IsUnlocked)
        {
            var floatItem = new NativeMenuItem(
                _floatingMode.FloatingOn ? "关闭悬浮窗" : "开启悬浮窗");
            floatItem.Click += (_, _) =>
            {
                if (_floatingMode.FloatingOn) ExitFloatingMode();
                else EnterFloatingMode();
            };
            menu.Items.Add(floatItem);
            var lockItem = new NativeMenuItem("锁定");
            lockItem.Click += (_, _) => LockFromFloating();
            menu.Items.Add(lockItem);
        }
        menu.Items.Add(new NativeMenuItemSeparator());
        var exit = new NativeMenuItem("退出");
        exit.Click += (_, _) =>
        {
            _reallyExit = true;
            CloseFloatingWindow();
            Close();
            if (Application.Current?.ApplicationLifetime
                is IClassicDesktopStyleApplicationLifetime desk)
                desk.Shutdown();
        };
        menu.Items.Add(exit);
        _tray.Menu = menu;
    }

    [DllImport("user32.dll")] private static extern bool RegisterHotKey(IntPtr hWnd, int id, uint fsModifiers, uint vk);
    private void RegisterHotkey()
    {
        if (!OperatingSystem.IsWindows()) return;
        try
        {
            Opened += (_, _) =>
            {
                try
                {
                    var handle = TryGetPlatformHandle()?.Handle ?? IntPtr.Zero;
                    if (handle != IntPtr.Zero) RegisterHotKey(handle, 0x5356, 0x0001 | 0x0002, 0x50);
                }
                catch { }
            };
        }
        catch { }
    }

    private static void SetAutoStart(bool enable)
    {
        if (!OperatingSystem.IsWindows()) return;
        try
        {
            using var key = Microsoft.Win32.Registry.CurrentUser.OpenSubKey(
                @"Software\Microsoft\Windows\CurrentVersion\Run", writable: true);
            if (key == null) return;
            key.DeleteValue("MalanVault", false);
            if (enable)
            {
                var exe = Environment.ProcessPath ?? Process.GetCurrentProcess().MainModule?.FileName ?? "";
                if (exe != "") key.SetValue("SevenfVault", $"\"{exe}\"");
            }
            else key.DeleteValue("SevenfVault", false);
        }
        catch { }
    }
}

/// Floating window: fully transparent except inputs / text / buttons.
/// Drag fix: the old header Grid had no Background, so on Windows the
/// transparent pixels were click-through and PointerPressed never fired
/// except on the glyphs themselves. Now the drag strip is a Border with a
/// near-transparent (alpha=1/255, visually invisible) background, which is
/// hit-testable and not click-through, and the handler sits on that strip.
///
/// Layout (2.4.14, Malan): header row (icon + pin/v/X), then a search
/// row with a "+" quick-add button beside the search box. Empty search
/// shows no entries at all and the window shrinks to header + search
/// row (SizeToContent height). Typing a name lists matches; tapping one
/// expands it to account + password (plain text), each with its own
/// copy button. Quick-add generated password is plain text with a copy
/// button on its right. No "打开主窗口"/"锁定" buttons — X or the tray
/// menu restores the main window, tray locks manually. Dragging is
/// clamped to the current monitor's working area on all four sides.
public sealed class FloatingWindow : Window
{
    private readonly MainWindow _main;
    private readonly StackPanel _list = new() { Spacing = 6 };
    private readonly ScrollViewer _listScroll;
    private readonly TextBox _search;
    private readonly Button _plusBtn;
    private readonly StackPanel _quickAddPanel;
    private readonly TextBox _qaTitle, _qaUser, _qaPass, _qaUrl;
    private readonly TextBlock _qaStatus;
    private readonly TextBlock _toast;
    private readonly DispatcherTimer _toastTimer = new()
    { Interval = TimeSpan.FromMilliseconds(1600) };
    private StackPanel _body = new();
    private Grid _root = new();
    private Border _dragStrip = new();
    private Grid _searchRow = new();
    // Bottom stack (2.4.18 fix, Malan): docked at the bottom,
    // the lock row stays put at the very bottom and everything
    // stacks UPWARD above it — search row first, then entries,
    // then the tapped entry's account/password on top. Dragged
    // away from the bottom the normal top-down order returns
    // (lock row on top, search, entries, account/password).
    private bool _stackReversed;
    private bool _dragging;
    // BeginMoveDrag runs a system move loop on Windows and may
    // never deliver PointerReleased (2.4.20, Malan recording:
    // dragged to the middle, expand still jumped back to the
    // bottom). A short quiet timer after the last PositionChanged
    // finalizes the drag instead of relying on the release event.
    private readonly DispatcherTimer _dragEndTimer = new()
    { Interval = TimeSpan.FromMilliseconds(600) };
    private Button _collapseBtn = new();
    private bool _collapsed;
    private string? _expandedId;
    private bool _clamping;
    // Bottom anchor (2.4.18): docked at / dragged near the work
    // area bottom, height changes keep the bottom edge fixed so
    // expanding grows upward and collapsing returns to the same
    // bar. Dragged away from the bottom, height changes keep the
    // top edge fixed (normal downward expansion).
    private int? _anchoredBottomEdge;
    private bool _adjustingPosition;
    private int _lastHeightPx;
    // Pin = position lock + topmost (2.4.12): locked cannot be
    // dragged; state remembered in settings via _onPinChanged.
    private bool _pinned;
    private readonly Action<bool>? _onPinChanged;
    private Button _pinBtn = new();

    private static TextBlock FloatText(string text, double size = 13, bool bold = false)
        => new()
        {
            Text = text, FontSize = size, FontWeight = bold ? FontWeight.Bold : FontWeight.Normal,
            Foreground = MainWindow.TextMain, TextWrapping = TextWrapping.Wrap,
            Effect = new DropShadowEffect { BlurRadius = 6, Color = Colors.White, Opacity = 0.95, OffsetX = 0, OffsetY = 0 }
        };
    private static Button FloatBtn(string text, bool primary = false)
    {
        var b = MainWindow.Btn(text, primary ? MainWindow.Accent : null);
        if (!primary) b.Background = new SolidColorBrush(Color.Parse("#F2FFFFFF"));
        return b;
    }
    private static TextBox FloatInput(string watermark)
    {
        var t = MainWindow.Input(watermark);
        t.Background = new SolidColorBrush(Color.Parse("#F2FFFFFF"));
        return t;
    }
    /// Small line-drawn copy button, floating-window white style.
    private Button FloatCopyBtn(string tip, Func<string> value, string toast)
    {
        var b = MainWindow.CopyIconButton();
        b.Background = new SolidColorBrush(Color.Parse("#F2FFFFFF"));
        b.Width = 40; b.Height = 40;
        b.Padding = new Thickness(0);
        b.HorizontalContentAlignment = HorizontalAlignment.Center;
        b.VerticalContentAlignment = VerticalAlignment.Center;
        ToolTip.SetTip(b, tip);
        b.Click += async (_, _) =>
        {
            var text = value();
            if (string.IsNullOrEmpty(text)) { ShowToast("内容为空"); return; }
            await _main.CopyFromFloating(text); // 20s auto-clear kept
            ShowToast(toast);
        };
        return b;
    }
    private void ShowToast(string text)
    {
        _toast.Text = text;
        _toast.IsVisible = true;
        _toastTimer.Stop();
        _toastTimer.Start();
    }

    public FloatingWindow(MainWindow main, bool pinned = true,
        Action<bool>? onPinChanged = null)
    {
        _main = main;
        _pinned = pinned;
        _onPinChanged = onPinChanged;
        Title = "SevenfVault 悬浮窗";
        Width = 310;
        // Height follows content (2.4.14): empty search = header +
        // search row only; results / quick-add grow it, capped.
        SizeToContent = SizeToContent.Height;
        MinHeight = 32;
        MaxHeight = 680;
        Topmost = _pinned;
        // Borderless (2.4.13): no system title bar at all — the
        // floating window has exactly one header row (ours).
        // SystemDecorations.None plus NoChrome so Win10 cannot
        // draw its own caption row above the pin/v/X row.
        SystemDecorations = SystemDecorations.None;
        ExtendClientAreaToDecorationsHint = true;
        ExtendClientAreaChromeHints = ExtendClientAreaChromeHints.NoChrome;
        TransparencyLevelHint = new[] { WindowTransparencyLevel.Transparent };
        Background = Brushes.Transparent;
        CanResize = false; // fixed width, height auto; pin locks position
        ShowInTaskbar = false;
        Icon = MainWindow.LoadIcon();
        _dragEndTimer.Tick += (_, _) => FinishDrag();
        _toastTimer.Tick += (_, _) =>
        { _toastTimer.Stop(); _toast!.IsVisible = false; };

        // Header (2.4.13): app icon only on the left, no text;
        // pin / flat chevron / X on the right as standard Chrome
        // caption buttons (46x32, unified 12px/1.2px glyphs,
        // black, centered, evenly spaced, transparent, hover
        // light gray, X hover red). Only one row — no system
        // title bar above it.
        var titleGroup = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            VerticalAlignment = VerticalAlignment.Center
        };
        try
        {
            using var iconStream = AssetLoader.Open(
                new Uri("avares://SevenfVault/app-icon.png"));
            titleGroup.Children.Add(new Image
            {
                Source = new Bitmap(iconStream), Width = 20, Height = 20,
                Stretch = Stretch.Uniform,
                VerticalAlignment = VerticalAlignment.Center
            });
        }
        catch { /* icon missing: header buttons still work */ }
        // Pin toggle: locked = topmost + position locked (no drag).
        _pinBtn = MainWindow.ChromeCaptionButton(
            MainWindow.CaptionPin, "锁定位置并置顶");
        _pinBtn.Click += (_, _) => SetPinned(!_pinned);
        RefreshPinButton();
        // Collapse/expand: flat chevron only, black, no text label.
        // Expanded shows flat ^ (collapse), collapsed flat v (expand).
        _collapseBtn = MainWindow.ChromeCaptionButton(
            MainWindow.CaptionChevronUp, "收缩悬浮窗，只显示一行");
        _collapseBtn.Click += (_, _) => SetCollapsed(!_collapsed);
        var closeBtn = MainWindow.ChromeCaptionButton(
            MainWindow.CaptionClose, "关闭悬浮窗，恢复主界面",
            close: true);
        closeBtn.Click += (_, _) => Close();

        var headerGrid = new Grid
        { ColumnDefinitions = new ColumnDefinitions("*,Auto,Auto,Auto") };
        Grid.SetColumn(titleGroup, 0); Grid.SetColumn(_pinBtn, 1);
        Grid.SetColumn(_collapseBtn, 2); Grid.SetColumn(closeBtn, 3);
        headerGrid.Children.Add(titleGroup);
        headerGrid.Children.Add(_pinBtn);
        headerGrid.Children.Add(_collapseBtn);
        headerGrid.Children.Add(closeBtn);
        // Drag strip: alpha=1 background -> invisible but hit-testable (not click-through).
        var dragStrip = _dragStrip = new Border
        {
            Background = new SolidColorBrush(Color.FromArgb(1, 255, 255, 255)),
            Padding = new Thickness(10, 0, 0, 0),
            Cursor = new Cursor(StandardCursorType.SizeAll),
            Child = headerGrid
        };
        // Whole header row drags (icon, empty space) unless the
        // position is locked by the pin; buttons are excluded.
        // Edge limit (2.4.14): PositionChanged clamps the window
        // inside the current monitor's working area while dragging,
        // and PointerReleased clamps the final resting place.
        dragStrip.PointerPressed += (_, e) =>
        {
            if (_pinned) return; // 锁定位置: drag does nothing
            if (e.Source is Button) return;
            if (e.GetCurrentPoint(this).Properties.IsLeftButtonPressed)
            { _dragging = true; BeginMoveDrag(e); }
        };
        dragStrip.PointerReleased += (_, e) =>
        {
            // Button clicks bubble here; finalizing a drag on a
            // collapse/expand click re-decided anchoring at the
            // wrong height and the lock row jumped a row (2.4.20).
            if (e.Source is Button) return;
            FinishDrag();
        };
        PositionChanged += (_, _) =>
        {
            if (_dragging && !_adjustingPosition && !_clamping)
            {
                // Still moving: wait for quiet, then FinishDrag
                // re-decides anchoring (release may never arrive).
                _dragEndTimer.Stop();
                _dragEndTimer.Start();
            }
            // Anchoring is re-decided only at drag end
            // (FinishDrag), never on raw position changes:
            // programmatic anchor/clamp moves may be delivered
            // after the guard flags reset, and re-deciding then
            // made the lock row jump a row on collapse (2.4.20).
            ClampToWorkArea();
        };
        // Height change: bottom-anchored keeps the bottom edge
        // fixed (expand upward / collapse back to the same bar);
        // otherwise top stays and it grows downward, clamped
        // into the working area.
        SizeChanged += (_, _) => OnFloatingSizeChanged();
        Opened += (_, _) => ClampToWorkArea();

        // Search row: search box + "+" quick-add toggle beside it,
        // symbol only, no text (2.4.14).
        _search = FloatInput("快速搜索…");
        _search.TextChanged += (_, _) => RefreshList();
        _plusBtn = MainWindow.IconBtn(MainWindow.IconPlus, "快速添加");
        _plusBtn.Background = new SolidColorBrush(Color.Parse("#F2FFFFFF"));
        _plusBtn.Width = 40; _plusBtn.Height = 40;
        _plusBtn.Margin = new Thickness(8, 0, 0, 0);
        _plusBtn.Click += (_, _) => SetQuickAddVisible(!_quickAddPanel!.IsVisible);
        var searchRow = _searchRow = new Grid
        { ColumnDefinitions = new ColumnDefinitions("*,Auto") };
        Grid.SetColumn(_search, 0); Grid.SetColumn(_plusBtn, 1);
        searchRow.Children.Add(_search);
        searchRow.Children.Add(_plusBtn);

        // Quick add: generated password is PLAIN text (2.4.14)
        // with a copy button on its right.
        _qaTitle = FloatInput("标题（必填）");
        _qaUser = FloatInput("账号 / 用户名");
        _qaPass = FloatInput("密码"); // plain text, never masked
        _qaUrl = FloatInput("网址（可选）");
        _qaStatus = FloatText("", 12);
        var qaCopy = FloatCopyBtn("复制密码", () => _qaPass.Text ?? "", "已复制密码");
        qaCopy.Margin = new Thickness(8, 0, 0, 0);
        var qaPassRow = new Grid
        { ColumnDefinitions = new ColumnDefinitions("*,Auto") };
        Grid.SetColumn(_qaPass, 0); Grid.SetColumn(qaCopy, 1);
        qaPassRow.Children.Add(_qaPass);
        qaPassRow.Children.Add(qaCopy);
        var qaGen = FloatBtn("生成密码");
        qaGen.Click += (_, _) => _qaPass.Text = PasswordGenerator.Generate(20, true, true, true, true);
        var qaSave = FloatBtn("保存", true);
        qaSave.Click += (_, _) =>
        {
            if (string.IsNullOrWhiteSpace(_qaTitle.Text)) { _qaStatus.Text = "标题必填"; return; }
            if (!_main.IsUnlocked) { _qaStatus.Text = "先解锁保险库"; return; }
            bool ok = _main.QuickAdd(_qaTitle.Text!, _qaUser.Text ?? "", _qaPass.Text ?? "", _qaUrl.Text ?? "");
            _qaStatus.Text = ok ? $"已添加「{_qaTitle.Text!.Trim()}」" : "添加失败";
            if (ok) { _qaTitle.Text = ""; _qaUser.Text = ""; _qaPass.Text = ""; _qaUrl.Text = ""; }
        };
        _quickAddPanel = new StackPanel
        {
            Spacing = 7, IsVisible = false,
            Children =
            {
                FloatText("快速添加新账户", 13, true),
                _qaTitle, _qaUser, qaPassRow, _qaUrl,
                new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Children = { qaGen, qaSave } },
                _qaStatus
            }
        };

        _toast = FloatText("", 12, true);
        _toast.IsVisible = false;
        _toast.HorizontalAlignment = HorizontalAlignment.Center;

        // Result list: hidden entirely while the search box is
        // empty (2.4.14) so nothing shows below the search row.
        _listScroll = MainWindow.MakeScroll(_list);
        _listScroll.MaxHeight = 420;
        _listScroll.IsVisible = false;
        _listScroll.Background = Brushes.Transparent;

        _body = new StackPanel
        {
            Spacing = 8,
            Background = Brushes.Transparent,
            Children = { searchRow, _quickAddPanel, _listScroll, _toast }
        };
        _body.Margin = new Thickness(10, 8, 10, 10);
        _root = new Grid
        { RowDefinitions = new RowDefinitions("Auto,Auto") };
        Grid.SetRow(dragStrip, 0);
        Grid.SetRow(_body, 1);
        _root.Children.Add(dragStrip);
        _root.Children.Add(_body);
        Content = _root;
        RefreshList();
    }

    private (Avalonia.Platform.Screen? Screen, double Scale, int W, int H) ScreenMetrics()
    {
        var screen = Screens.ScreenFromWindow(this) ?? Screens.Primary;
        double scale = screen == null || screen.Scaling <= 0 ? 1 : screen.Scaling;
        int w = (int)Math.Ceiling(Bounds.Width * scale);
        int h = (int)Math.Ceiling(Bounds.Height * scale);
        return (screen, scale, w, h);
    }

    /// Dock at the current monitor work area's bottom-right
    /// (2.4.18, above the taskbar, small margin) and anchor the
    /// bottom edge there. Called every time floating mode opens.
    public void MoveToBottomRight()
    {
        try
        {
            var (screen, _, w, h) = ScreenMetrics();
            if (screen == null || w <= 0 || h <= 0) return;
            var work = screen.WorkingArea;
            var (x, y) = FloatingBounds.BottomRight(
                w, h, work.X, work.Y, work.Width, work.Height);
            _adjustingPosition = true;
            try { Position = new PixelPoint(x, y); }
            finally { _adjustingPosition = false; }
            _anchoredBottomEdge = y + h;
            _lastHeightPx = h;
            ApplyStackOrder(bottom: true);
        }
        catch { /* no screen yet (headless) */ }
    }

    public bool IsBottomAnchored => _anchoredBottomEdge != null;

#if DEBUG
    /// Screenshot only: as if dragged away from the bottom.
    public void SimulateDraggedToMiddle()
    {
        _anchoredBottomEdge = null;
        // Actually move off the bottom too, or the next
        // PositionChanged would re-detect bottom anchoring
        // and flip the stack back.
        _adjustingPosition = true;
        try { Position = new PixelPoint(100, 100); }
        finally { _adjustingPosition = false; }
        ApplyStackOrder(bottom: false);
    }
#endif

    /// Rebuild the stack for the current dock state. Bottom:
    /// top-to-bottom = toast, entries, quick-add, search row,
    /// lock row (so bottom-to-top reads lock -> search ->
    /// entries -> account/password, Malan's order). Elsewhere:
    /// lock row, search, quick-add, entries, toast.
    private void ApplyStackOrder(bool bottom)
    {
        _stackReversed = bottom;
        _root.Children.Clear();
        _body.Children.Clear();
        if (bottom)
        {
            Grid.SetRow(_body, 0);
            Grid.SetRow(_dragStrip, 1);
            _root.Children.Add(_body);
            _root.Children.Add(_dragStrip);
            _body.Children.Add(_toast);
            _body.Children.Add(_listScroll);
            _body.Children.Add(_quickAddPanel);
            _body.Children.Add(_searchRow);
            _body.Margin = new Thickness(10, 10, 10, 8);
        }
        else
        {
            Grid.SetRow(_dragStrip, 0);
            Grid.SetRow(_body, 1);
            _root.Children.Add(_dragStrip);
            _root.Children.Add(_body);
            _body.Children.Add(_searchRow);
            _body.Children.Add(_quickAddPanel);
            _body.Children.Add(_listScroll);
            _body.Children.Add(_toast);
            _body.Margin = new Thickness(10, 8, 10, 10);
        }
        RefreshCollapseButton();
        RefreshList(); // entry order / detail side follow the stack
    }

    /// Drag ended (release event, quiet timer, or a click that
    /// proves the drag is over): re-decide bottom anchoring from
    /// where the window actually sits. Reorder only now — flipping
    /// mid-drag would move the lock row out from under the cursor.
    private void FinishDrag()
    {
        _dragEndTimer.Stop();
        if (!_dragging) return;
        _dragging = false;
        UpdateBottomAnchor();
        ClampToWorkArea();
    }

    private void UpdateBottomAnchor()
    {
        if (_dragging) return; // decided on PointerReleased
        try
        {
            var (screen, _, _, h) = ScreenMetrics();
            if (screen == null || h <= 0) return;
            var work = screen.WorkingArea;
            bool anchored = FloatingBounds.IsBottomAnchored(
                Position.Y, h, work.Y, work.Height);
            int? edge = anchored ? Position.Y + h : null;
            if (edge != _anchoredBottomEdge)
            {
                _anchoredBottomEdge = edge;
                ApplyStackOrder(bottom: anchored);
            }
        }
        catch { }
    }

    private void OnFloatingSizeChanged()
    {
        try
        {
            var (screen, _, _, h) = ScreenMetrics();
            if (h <= 0) return;
            // Stale anchor (dragged away, release never seen):
            // current bottom no longer on the anchored edge ->
            // drop the anchor and restore top-down order, so the
            // window grows downward in place instead of jumping.
            if (_anchoredBottomEdge != null && _lastHeightPx > 0
                && FloatingBounds.ResolveAnchoredEdge(
                    Position.Y, _lastHeightPx, _anchoredBottomEdge) == null)
            {
                _dragging = false;
                _dragEndTimer.Stop();
                _anchoredBottomEdge = null;
                ApplyStackOrder(bottom: false);
            }
            if (_anchoredBottomEdge is int edge && h != _lastHeightPx)
            {
                int y = FloatingBounds.AnchoredY(
                    edge - _lastHeightPx, _lastHeightPx, h, true);
                if (screen != null)
                    y = Math.Max(screen.WorkingArea.Y, y);
                if (y != Position.Y)
                {
                    _adjustingPosition = true;
                    try { Position = new PixelPoint(Position.X, y); }
                    finally { _adjustingPosition = false; }
                }
            }
            _lastHeightPx = h;
        }
        catch { }
        ClampToWorkArea();
    }

    /// Edge limit (2.4.14): keep the whole window inside the
    /// current monitor's working area — dragging stops at the
    /// screen edge on all four sides. Multi-monitor: the screen
    /// the window is currently on decides. Reentrancy-guarded;
    /// a no-op before the window has a screen / real size.
    public void ClampToWorkArea()
    {
        if (_clamping) return;
        try
        {
            var screen = Screens.ScreenFromWindow(this) ?? Screens.Primary;
            if (screen == null) return;
            double scale = screen.Scaling <= 0 ? 1 : screen.Scaling;
            int w = (int)Math.Ceiling(Bounds.Width * scale);
            int h = (int)Math.Ceiling(Bounds.Height * scale);
            if (w <= 0 || h <= 0) return;
            var work = screen.WorkingArea;
            var (x, y) = FloatingBounds.Clamp(
                Position.X, Position.Y, w, h,
                work.X, work.Y, work.Width, work.Height);
            if (x == Position.X && y == Position.Y) return;
            _clamping = true;
            try { Position = new PixelPoint(x, y); }
            finally { _clamping = false; }
        }
        catch { /* no screen yet (headless): nothing to clamp */ }
    }

    /// Pin toggle (2.4.12): pinned = topmost AND position locked
    /// (header drag disabled); unpinned = free to drag within the
    /// monitor edges, other windows may cover it. State is
    /// remembered through _onPinChanged. Icon: solid black pin
    /// when locked, outline pin with a slash when free.
    public bool IsPinned => _pinned;
    public void SetPinned(bool pinned)
    {
        _pinned = pinned;
        Topmost = pinned;
        RefreshPinButton();
        _onPinChanged?.Invoke(pinned);
    }
    private void RefreshPinButton()
    {
        if (_pinned)
        {
            // Solid Chrome pin = locked (position + topmost).
            _pinBtn.Content = MainWindow.CaptionGlyph(
                MainWindow.CaptionPin, Brushes.Black, solid: true);
            ToolTip.SetTip(_pinBtn, "已锁定位置并置顶，点按解锁");
        }
        else
        {
            // Same pin outline with a slash = unlocked / free.
            _pinBtn.Content = MainWindow.CaptionGlyph(
                MainWindow.CaptionPinOff, Brushes.Black);
            ToolTip.SetTip(_pinBtn, "锁定位置并置顶");
        }
    }

    /// Collapse to a single header row (icon + pin + expand +
    /// close) or restore the full floating window. Height is
    /// SizeToContent, so hiding the body shrinks to one 32px row.
    /// Every open starts as just the lock bar (Malan, 2.4.20):
    /// search row collapsed, quick-add closed, last expanded
    /// state not remembered. User taps expand to get search.
    public void ResetForOpen()
    {
        _dragging = false;
        _dragEndTimer.Stop();
        SetQuickAddVisible(false);
        _collapsed = true;
        _body.IsVisible = false;
        RefreshCollapseButton();
    }

    public void SetCollapsed(bool collapsed)
    {
        FinishDrag(); // a click proves any drag is over (2.4.20)
        _collapsed = collapsed;
        _body.IsVisible = !collapsed;
        RefreshCollapseButton();
    }

    /// Chevron points the way the window will grow/shrink
    /// (2.4.18): bottom-anchored expands upward (^) and
    /// collapses downward (v); elsewhere collapsed = v
    /// (expand down), expanded = ^ (collapse up).
    private void RefreshCollapseButton()
    {
        bool up = IsBottomAnchored ? _collapsed : !_collapsed;
        _collapseBtn.Content = MainWindow.CaptionGlyph(
            up ? MainWindow.CaptionChevronUp
               : MainWindow.CaptionChevronDown,
            Brushes.Black);
        ToolTip.SetTip(_collapseBtn,
            _collapsed ? "展开悬浮窗" : "收缩悬浮窗，只显示一行");
    }

    private void SetQuickAddVisible(bool visible)
    {
        _quickAddPanel.IsVisible = visible;
        // Quick-add + results together must fit the 680px cap
        // (2.4.15): shrink the result list while the form is
        // open so nothing is clipped off the bottom.
        _listScroll.MaxHeight = visible ? 200 : 420;
        // + becomes × while the form is open, same line style.
        _plusBtn.Content = MainWindow.LineIcon(
            visible ? MainWindow.IconClear : MainWindow.IconPlus,
            MainWindow.Accent, 19);
        ToolTip.SetTip(_plusBtn, visible ? "收起快速添加" : "快速添加");
    }

    public void ShowQuickAdd()
    {
        if (_collapsed) SetCollapsed(false);
        SetQuickAddVisible(true);
    }

    /// Screenshot demo only: plain demo password in quick-add.
    public void FillQuickAddDemo()
    {
        _qaTitle.Text = "示例新账户";
        _qaUser.Text = "demo-new@example.com";
        _qaPass.Text = "FakeDemo-Plain-123!";
    }

    /// Screenshot demo only: type a query and expand first match.
    public void ShowSearchDemo(string query, bool expandFirst = true)
    {
        if (_collapsed) SetCollapsed(false);
        _search.Text = query; // triggers RefreshList
        if (!expandFirst) return;
        var first = _main.Data == null ? null
            : FloatingSearch.Search(_main.Data.Entries, query)
                .FirstOrDefault();
        if (first != null) { _expandedId = first.Id; RefreshList(); }
    }

    public void RefreshList()
    {
        _list.Children.Clear();
        var q = _search.Text ?? "";
        // Empty search: no entries below, list hidden (2.4.14).
        if (VaultSearch.Normalize(q).Length == 0)
        {
            _listScroll.IsVisible = false;
            _expandedId = null;
            return;
        }
        _listScroll.IsVisible = true;
        if (!_main.IsUnlocked || _main.Data == null)
        {
            _list.Children.Add(FloatText("已锁定，解锁后可快速复制和添加", 12));
            return;
        }
        var items = FloatingSearch.Search(_main.Data.Entries, q);
        if (items.Count == 0)
            _list.Children.Add(FloatText("没有匹配条目", 12));
        // Bottom stack: first match sits nearest the search row
        // (bottom of the list), later matches stack above it.
        if (_stackReversed) items.Reverse();
        foreach (var e in items)
            _list.Children.Add(EntryCard(e));
        if (_stackReversed)
            Dispatcher.UIThread.Post(() =>
            {
                if (_stackReversed && _listScroll.IsVisible)
                    _listScroll.Offset = new Vector(0, _listScroll.Extent.Height);
            }, DispatcherPriority.Background);
    }

    /// One search result: title row, tap to expand/collapse.
    /// Expanded shows every account group — account and password
    /// in plain text, each with its own copy button (2.4.14).
    private Border EntryCard(VaultEntry e)
    {
        e.NormalizeAccounts();
        bool expanded = _expandedId == e.Id;
        var title = FloatText(e.Title
            + (e.Accounts.Count > 1 ? $"（{e.Accounts.Count} 个账号）" : ""), 13, expanded);
        title.VerticalAlignment = VerticalAlignment.Center;
        title.TextTrimming = TextTrimming.CharacterEllipsis;
        // Chevron points where the detail opens: bottom stack
        // opens upward, normal stack opens downward.
        bool chevronUp = _stackReversed ? !expanded : expanded;
        var chevron = MainWindow.LineIcon(
            chevronUp ? MainWindow.IconChevronUp : MainWindow.IconChevronDown,
            MainWindow.Accent, 16);
        chevron.VerticalAlignment = VerticalAlignment.Center;
        var head = new Grid
        { ColumnDefinitions = new ColumnDefinitions("*,Auto") };
        Grid.SetColumn(title, 0); Grid.SetColumn(chevron, 1);
        head.Children.Add(title);
        head.Children.Add(chevron);
        var headBtn = new Button
        {
            Content = head, Background = Brushes.Transparent,
            BorderThickness = new Thickness(0),
            Padding = new Thickness(2, 2),
            HorizontalAlignment = HorizontalAlignment.Stretch,
            HorizontalContentAlignment = HorizontalAlignment.Stretch
        };
        headBtn.Click += (_, _) =>
        {
            _expandedId = expanded ? null : e.Id;
            RefreshList();
        };

        var detail = new List<Control>();
        if (expanded)
        {
            if (e.Accounts.Count == 0)
                detail.Add(FloatText("没有账号", 12));
            for (int i = 0; i < e.Accounts.Count; i++)
            {
                var acc = e.Accounts[i];
                if (e.Accounts.Count > 1)
                    detail.Add(FloatText($"账号 {i + 1}", 11, true));
                detail.Add(ValueRow("账号", acc.Username, "已复制账号"));
                detail.Add(ValueRow("密码", acc.Password, "已复制密码"));
            }
        }
        // Bottom stack: account/password ABOVE the entry row
        // (Malan); normal stack: below it.
        var panel = new StackPanel { Spacing = 6 };
        if (_stackReversed)
        {
            foreach (var c in detail) panel.Children.Add(c);
            panel.Children.Add(headBtn);
        }
        else
        {
            panel.Children.Add(headBtn);
            foreach (var c in detail) panel.Children.Add(c);
        }
        return new Border
        {
            Background = new SolidColorBrush(Color.Parse("#F2FFFFFF")),
            CornerRadius = new CornerRadius(10),
            BorderBrush = MainWindow.BorderSoft,
            BorderThickness = new Thickness(1),
            Padding = new Thickness(12, 8),
            Child = panel
        };
    }

    /// Label + plain value + copy button on the right.
    private Grid ValueRow(string label, string value, string toast)
    {
        var labelText = FloatText(label, 11);
        labelText.Foreground = MainWindow.TextSub;
        labelText.VerticalAlignment = VerticalAlignment.Center;
        labelText.Width = 32;
        var valueText = FloatText(
            string.IsNullOrEmpty(value) ? "（空）" : value, 13);
        valueText.VerticalAlignment = VerticalAlignment.Center;
        valueText.TextTrimming = TextTrimming.CharacterEllipsis;
        valueText.TextWrapping = TextWrapping.NoWrap;
        var copy = FloatCopyBtn($"复制{label}", () => value, toast);
        copy.Width = 36; copy.Height = 36;
        copy.Margin = new Thickness(8, 0, 0, 0);
        var row = new Grid
        { ColumnDefinitions = new ColumnDefinitions("Auto,*,Auto") };
        Grid.SetColumn(labelText, 0);
        Grid.SetColumn(valueText, 1);
        Grid.SetColumn(copy, 2);
        row.Children.Add(labelText);
        row.Children.Add(valueText);
        row.Children.Add(copy);
        return row;
    }
}
