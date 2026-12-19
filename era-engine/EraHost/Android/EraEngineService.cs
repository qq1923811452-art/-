using Android.App;
using Android.Content;
using Android.OS;
using Android.Util;
using System;
using System.Threading;
using System.Threading.Tasks;

namespace Mistbell.Era.Host;

[Service(Name = "com.mistbell.era.EraEngineService", Exported = true)]
public sealed class EraEngineService : Service
{
    private const string Tag = "EraEngine";
    public const int MsgStatus = 1;
    public const int MsgStop = 2;

    private readonly object gate = new();
    private readonly SemaphoreSlim sessionMutex = new(1, 1);

    private Messenger? replyTo;
    private Messenger? inbound;
    private EraSessionHost? activeHost;
    private CancellationTokenSource? serviceCts;
    private Task? runningTask;


    /// <summary>
    /// 记录本进程可用的 ART 堆上限：OOM 判断必须以此为准，
    /// 不能假设 fixed 512MB（厂商 largeHeap 档位不同）。
    /// </summary>
    private void LogMemoryClass()
    {
        try
        {
            var am = (ActivityManager?)GetSystemService(ActivityService);
            if (am == null)
                return;
            EraBootstrap.Trace(
                $"heap limit: class={am.MemoryClass}MB large={am.LargeMemoryClass}MB " +
                $"pageSize={System.Environment.SystemPageSize} " +
                $"gcParams={System.Environment.GetEnvironmentVariable("MONO_GC_PARAMS") ?? "(null)"}");
        }
        catch (Exception ex)
        {
            EraBootstrap.Trace("memory class query failed: " + ex.Message);
        }
    }

    /// <summary>
    /// 读取系统记录的上次进程退出原因（Android 11+）。这是区分
    /// 「HyperOS/LMK 杀进程」与「Mono AOT / 原生库崩溃」的唯一硬证据：
    ///   reason=LowMemory/ExcessiveResourceUsage + status=9  → SIGKILL（系统回收）
    ///   reason=CrashNative + status=11/6                   → SIGSEGV/SIGABRT（原生崩溃）
    ///   reason=Crash(Java) / Crash(ANR)、UserRequested 等 → 另作判断
    /// 注意：必须在 OnCreate 尽早调用，读的是「上一次」进本函数的那个进程。
    /// </summary>
    private void LogLastExitReasons()
    {
        if (Build.VERSION.SdkInt < BuildVersionCodes.R)
        {
            EraBootstrap.Trace("lastExit: unsupported (API < 30)");
            return;
        }
        try
        {
            var am = (ActivityManager?)GetSystemService(ActivityService);
            var list = am?.GetHistoricalProcessExitReasons(PackageName, 0, 5);
            if (list == null)
            {
                EraBootstrap.Trace("lastExit: no records");
                return;
            }
            var dumpedTombstone = false;
            foreach (var info in list)
            {
                EraBootstrap.Trace(
                    $"lastExit proc={info.ProcessName} reason={info.Reason} status={info.Status} " +
                    $"rss={info.Rss / 1024}MB pss={info.Pss / 1024}MB desc={info.Description}");

                // REASON_CRASH_NATIVE == 5：把系统 tombstone 提要落盘，用于定位死在哪个 .so/符号
                if (!dumpedTombstone
                    && (int)info.Reason == 5
                    && (info.ProcessName?.EndsWith(":era", StringComparison.Ordinal) ?? false))
                {
                    dumpedTombstone = true;
                    DumpNativeTraceHints(info);
                }
            }
        }
        catch (Java.Lang.Throwable ex)
        {
            EraBootstrap.Trace("exit reasons query failed: " + ex.Message);
        }
        catch (Exception ex)
        {
            EraBootstrap.Trace("exit reasons query failed: " + ex.Message);
        }
    }

    /// <summary>
    /// Android 12+ 的 ApplicationExitInfo 带原生崩溃 trace（AOSP tombstone.proto）。
    /// 旧实现是「全文件关键字盲扫」，会把 20+ 条线程里任意匹配的串都当成崩溃点；
    /// 这里改成零依赖的 protobuf 精确解析：
    ///   Tombstone.crash_tid(6) / uptime(20) / abort_message(14) / signal(10) / thread(16 map)
    ///   Thread.name(2) / Thread.current_backtrace.frame(4)
    ///   Frame.rel_pc(1) / func(4) / func_offset(5) / file(6) / map_offset(7)
    ///   Signal.name(2) / code(4) / fault_address(9)
    /// 只输出真正触发崩溃那条线程的 fault_address、abort_message、线程名与前 24 层栈帧。
    /// </summary>
    private void DumpNativeTraceHints(ApplicationExitInfo info)
    {
        try
        {
            using var stream = info.TraceInputStream;
            if (stream == null)
            {
                EraBootstrap.Trace("tombstone: TraceInputStream is null");
                return;
            }
            using var ms = new System.IO.MemoryStream();
            var buf = new byte[16384];
            int n;
            while ((n = stream.Read(buf, 0, buf.Length)) > 0 && ms.Length < 2 * 1024 * 1024)
                ms.Write(buf, 0, n);
            var bytes = ms.ToArray();

            var dir = GetExternalFilesDir(null)?.AbsolutePath ?? FilesDir?.AbsolutePath;
            if (!string.IsNullOrEmpty(dir))
            {
                var pbPath = System.IO.Path.Combine(dir, "era-last-tombstone.pb");
                System.IO.File.WriteAllBytes(pbPath, bytes);
                EraBootstrap.Trace($"tombstone saved: {pbPath} ({bytes.Length} bytes)");
            }

            uint crashTid = 0;
            uint uptimeSec = 0;
            string sigName = "";
            string codeName = "";
            ulong faultAddr = 0;
            string abortMsg = "";
            var threadSlices = new System.Collections.Generic.Dictionary<uint, (int Start, int End)>();

            int pos = 0;
            int end = bytes.Length;
            while (pos < end && TryReadVarint(bytes, ref pos, end, out ulong tag))
            {
                int field = (int)(tag >> 3);
                int wire = (int)(tag & 7);
                if (field == 6 && wire == 0 && TryReadVarint(bytes, ref pos, end, out ulong tidVal))
                {
                    crashTid = (uint)tidVal;
                }
                else if (field == 20 && wire == 0 && TryReadVarint(bytes, ref pos, end, out ulong upVal))
                {
                    uptimeSec = (uint)upVal;
                }
                else if (field == 14 && wire == 2 && TryReadBytesSlice(bytes, ref pos, end, out int as0, out int ae0))
                {
                    abortMsg = System.Text.Encoding.UTF8.GetString(bytes, as0, ae0 - as0);
                }
                else if (field == 10 && wire == 2 && TryReadBytesSlice(bytes, ref pos, end, out int ss, out int se))
                {
                    ParseSignal(bytes, ss, se, out sigName, out codeName, out faultAddr);
                }
                else if (field == 16 && wire == 2 && TryReadBytesSlice(bytes, ref pos, end, out int ms0, out int me0))
                {
                    ReadThreadSlice(bytes, ms0, me0, threadSlices);
                }
                else if (!SkipPbField(bytes, ref pos, end, wire))
                {
                    break;
                }
            }

            EraBootstrap.Trace(
                $"tombstone: tid={crashTid} uptime={uptimeSec}s sig={sigName}({codeName}) " +
                $"fault=0x{faultAddr:x} abort={(string.IsNullOrEmpty(abortMsg) ? "(none)" : abortMsg)}");

            if (threadSlices.TryGetValue(crashTid, out var slice))
            {
                DumpCrashThread(bytes, crashTid, slice);
            }
            else
            {
                EraBootstrap.Trace($"tombstone: crashTid={crashTid} not found (threads={threadSlices.Count})");
            }
        }
        catch (Exception ex)
        {
            EraBootstrap.Trace("tombstone dump failed: " + ex.Message);
        }
    }

    private static void ReadThreadSlice(
        byte[] bytes,
        int start,
        int end,
        System.Collections.Generic.Dictionary<uint, (int Start, int End)> target)
    {
        uint key = 0;
        int ts = -1;
        int te = -1;
        int mp = start;
        while (mp < end && TryReadVarint(bytes, ref mp, end, out ulong mtag))
        {
            int mf = (int)(mtag >> 3);
            int mw = (int)(mtag & 7);
            if (mf == 1 && mw == 0 && TryReadVarint(bytes, ref mp, end, out ulong kv))
            {
                key = (uint)kv;
            }
            else if (mf == 2 && mw == 2 && TryReadBytesSlice(bytes, ref mp, end, out int vs, out int ve))
            {
                ts = vs;
                te = ve;
            }
            else if (!SkipPbField(bytes, ref mp, end, mw))
            {
                break;
            }
        }
        if (ts >= 0)
            target[key] = (ts, te);
    }

    private static void DumpCrashThread(byte[] bytes, uint crashTid, (int Start, int End) slice)
    {
        string tName = "";
        var frames = new System.Collections.Generic.List<string>();
        int tp = slice.Start;
        while (tp < slice.End && TryReadVarint(bytes, ref tp, slice.End, out ulong ttag))
        {
            int tf = (int)(ttag >> 3);
            int tw = (int)(ttag & 7);
            if (tf == 2 && tw == 2 && TryReadBytesSlice(bytes, ref tp, slice.End, out int ns, out int ne))
            {
                tName = System.Text.Encoding.UTF8.GetString(bytes, ns, ne - ns);
            }
            else if (tf == 4 && tw == 2 && TryReadBytesSlice(bytes, ref tp, slice.End, out int fs, out int fe))
            {
                if (frames.Count < 24)
                    frames.Add(FormatFrame(bytes, fs, fe));
            }
            else if (!SkipPbField(bytes, ref tp, slice.End, tw))
            {
                break;
            }
        }
        EraBootstrap.Trace($"tombstone: crashThread=\"{tName}\" tid={crashTid} frames={frames.Count}");
        for (int i = 0; i < frames.Count; i++)
            EraBootstrap.Trace($"tombstone:   #{i:00} {frames[i]}");
    }

    private static void ParseSignal(
        byte[] buf,
        int start,
        int end,
        out string sigName,
        out string codeName,
        out ulong faultAddr)
    {
        sigName = "";
        codeName = "";
        faultAddr = 0;
        int p = start;
        while (p < end && TryReadVarint(buf, ref p, end, out ulong tag))
        {
            int f = (int)(tag >> 3);
            int w = (int)(tag & 7);
            if (f == 2 && w == 2 && TryReadBytesSlice(buf, ref p, end, out int s0, out int e0))
            {
                sigName = System.Text.Encoding.UTF8.GetString(buf, s0, e0 - s0);
            }
            else if (f == 4 && w == 2 && TryReadBytesSlice(buf, ref p, end, out int s1, out int e1))
            {
                codeName = System.Text.Encoding.UTF8.GetString(buf, s1, e1 - s1);
            }
            else if (f == 9 && w == 0 && TryReadVarint(buf, ref p, end, out ulong fa))
            {
                faultAddr = fa;
            }
            else if (!SkipPbField(buf, ref p, end, w))
            {
                break;
            }
        }
    }

    private static string FormatFrame(byte[] buf, int start, int end)
    {
        ulong relPc = 0;
        ulong funcOff = 0;
        ulong mapOff = 0;
        string func = "";
        string file = "";
        int p = start;
        while (p < end && TryReadVarint(buf, ref p, end, out ulong tag))
        {
            int f = (int)(tag >> 3);
            int w = (int)(tag & 7);
            if (f == 1 && w == 0 && TryReadVarint(buf, ref p, end, out ulong v1))
            {
                relPc = v1;
            }
            else if (f == 4 && w == 2 && TryReadBytesSlice(buf, ref p, end, out int s4, out int e4))
            {
                func = System.Text.Encoding.UTF8.GetString(buf, s4, e4 - s4);
            }
            else if (f == 5 && w == 0 && TryReadVarint(buf, ref p, end, out ulong v5))
            {
                funcOff = v5;
            }
            else if (f == 6 && w == 2 && TryReadBytesSlice(buf, ref p, end, out int s6, out int e6))
            {
                file = System.Text.Encoding.UTF8.GetString(buf, s6, e6 - s6);
            }
            else if (f == 7 && w == 0 && TryReadVarint(buf, ref p, end, out ulong v7))
            {
                mapOff = v7;
            }
            else if (!SkipPbField(buf, ref p, end, w))
            {
                break;
            }
        }
        int bang = file.IndexOf('!');
        string shortFile = bang >= 0 ? file[(bang + 1)..] : System.IO.Path.GetFileName(file);
        string loc = string.IsNullOrEmpty(shortFile) ? "<anon>" : shortFile;
        string sym = string.IsNullOrEmpty(func) ? "" : $" ({func}+0x{funcOff:x})";
        string off = mapOff > 0 ? $" [off=0x{mapOff:x}]" : "";
        return $"pc 0x{relPc:x} {loc}{off}{sym}";
    }

    private static bool TryReadVarint(byte[] buf, ref int pos, int end, out ulong val)
    {
        val = 0;
        int shift = 0;
        while (pos < end && shift < 64)
        {
            byte b = buf[pos++];
            val |= (ulong)(b & 0x7F) << shift;
            if ((b & 0x80) == 0)
                return true;
            shift += 7;
        }
        return false;
    }

    private static bool TryReadBytesSlice(byte[] buf, ref int pos, int end, out int start, out int sliceEnd)
    {
        start = 0;
        sliceEnd = 0;
        if (!TryReadVarint(buf, ref pos, end, out ulong len) || len > (ulong)(end - pos))
            return false;
        start = pos;
        sliceEnd = pos + (int)len;
        pos = sliceEnd;
        return true;
    }

    private static bool SkipPbField(byte[] buf, ref int pos, int end, int wire)
    {
        switch (wire)
        {
            case 0:
                return TryReadVarint(buf, ref pos, end, out _);
            case 1:
                if (pos + 8 > end)
                    return false;
                pos += 8;
                return true;
            case 2:
                return TryReadBytesSlice(buf, ref pos, end, out _, out _);
            case 5:
                if (pos + 4 > end)
                    return false;
                pos += 4;
                return true;
            default:
                return false;
        }
    }

    public override void OnCreate()
    {
        base.OnCreate();
        EraBootstrap.InitLog(this);
        InstallCrashHooks();
        LogMemoryClass();
        LogLastExitReasons();
        EraBootstrap.Trace("EraEngineService.OnCreate");
    }

    /// <summary>
    /// :era 是独立进程，主进程的 UncaughtExceptionHandler 覆盖不到它。
    /// 这里装上托管异常与 Java 异常的钩子，把栈写进同一份日志，
    /// 否则进程静默消失时我们什么都拿不到。
    /// </summary>
    private static bool crashHooksInstalled;

    private static void InstallCrashHooks()
    {
        if (crashHooksInstalled)
            return;
        crashHooksInstalled = true;
        try
        {
            AppDomain.CurrentDomain.UnhandledException += (_, e) =>
            {
                var ex = e.ExceptionObject as Exception;
                EraBootstrap.Trace("AppDomain.UnhandledException: " + (ex?.ToString() ?? e.ExceptionObject?.ToString() ?? "unknown"));
            };
            Android.Runtime.AndroidEnvironment.UnhandledExceptionRaiser += (_, e) =>
            {
                EraBootstrap.Trace("Android UnhandledException: " + e.Exception);
            };
            TaskScheduler.UnobservedTaskException += (_, e) =>
            {
                EraBootstrap.Trace("UnobservedTaskException: " + e.Exception);
            };
        }
        catch (Exception ex)
        {
            EraBootstrap.Trace("InstallCrashHooks failed: " + ex.Message);
        }
    }

    public override IBinder? OnBind(Intent? intent)
    {
        return HandleIntent(intent);
    }

    public override void OnRebind(Intent? intent)
    {
        base.OnRebind(intent);
        HandleIntent(intent);
    }

    public override bool OnUnbind(Intent? intent)
    {
        // 返回 true 允许进程存活期间后续触发 OnRebind
        return true;
    }

    private IBinder? HandleIntent(Intent? intent)
    {
        lock (gate)
        {
            replyTo = intent?.GetParcelableExtra("replyTo") as Messenger ?? replyTo;
            inbound ??= new Messenger(new Handler(Looper.MainLooper!, new StopCallback(this)));
        }

        var port = intent?.GetIntExtra("port", 0) ?? 0;
        var gameName = intent?.GetStringExtra("gameName") ?? "era";
        var packVersion = intent?.GetStringExtra("packVersion") ?? string.Empty;
        var zipPath = intent?.GetStringExtra("zipPath");
        var zipFd = intent?.GetParcelableExtra("zipFd") as ParcelFileDescriptor;
        var forceRestart = intent?.GetBooleanExtra("forceRestart", false) ?? false;

        var packKey = $"{gameName}::{packVersion}";

        lock (gate)
        {
            var host = activeHost;
            if (!forceRestart && host != null && runningTask != null && !runningTask.IsCompleted && host.PackKey == packKey)
            {
                if (port > 0)
                    host.RebindPort(port);
                else
                    SendStatus("running", $"port={host.Port}");
                zipFd?.Close();
                return inbound?.Binder;
            }
        }

        _ = Task.Run(() => StartSessionAsync(gameName, packVersion, packKey, port, zipFd, zipPath));
        return inbound?.Binder;
    }

    private async Task StartSessionAsync(
        string gameName,
        string packVersion,
        string packKey,
        int port,
        ParcelFileDescriptor? zipFd,
        string? zipPath)
    {
        await sessionMutex.WaitAsync().ConfigureAwait(false);
        try
        {
            EraBootstrap.InitLog(this);

            // 若已有旧会话（换包或强制重启），先干净销毁
            await DisposeCurrentHostLockedAsync().ConfigureAwait(false);

            if (port <= 0)
                port = 5177;

            SendStatus("preparing", null);

            string? gameDir;
            try
            {
                if (zipFd != null)
                {
                    using (zipFd)
                    {
                        SendStatus("importing", null);
                        gameDir = EraGameStore.Install(this, zipFd, gameName, packVersion);
                    }
                }
                else if (!string.IsNullOrEmpty(zipPath))
                {
                    SendStatus("importing", null);
                    gameDir = EraGameStore.InstallFromPath(this, zipPath, gameName, packVersion);
                }
                else
                {
                    gameDir = EraGameStore.LastGameDir(this);
                }

                // 无论新装还是复用，都要把最终游戏目录回报给前端：
                // 立绘用 file(gameDir)/<src> 取图，拿不到路径就永远不显示。
                if (!string.IsNullOrEmpty(gameDir))
                    SendStatus("imported", gameDir);
            }
            catch (Exception ex)
            {
                EraBootstrap.Trace($"Import failed: {ex}");
                SendStatus("error", $"import_failed: {ex.Message}");
                return;
            }

            if (string.IsNullOrEmpty(gameDir) || !System.IO.Directory.Exists(gameDir))
            {
                SendStatus("error", "no_game_installed");
                return;
            }

            var cts = new CancellationTokenSource();
            var host = new EraSessionHost(gameDir, packKey, SendStatus);
            lock (gate)
            {
                serviceCts = cts;
                activeHost = host;
                runningTask = RunHostAsync(host, port, cts.Token);
            }
        }
        finally
        {
            sessionMutex.Release();
        }
    }

    private async Task RunHostAsync(EraSessionHost host, int port, CancellationToken ct)
    {
        try
        {
            await host.StartAsync(port, ct).ConfigureAwait(false);
            SendStatus("stopped", host.WasExplicitStopRequested ? "exit=0 user_stop" : "exit=0");
        }
        catch (System.OperationCanceledException)
        {
            SendStatus("stopped", "exit=0 cancelled");
        }
        catch (Exception ex)
        {
            var detail = $"exit=1 FATAL {ex.GetType().Name}: {ex.Message}";
            EraBootstrap.Trace(detail);
            EraBootstrap.Trace(ex.StackTrace ?? string.Empty);
            // 立即销毁崩溃的旧会话：否则 14735 个 ERB AST 会常驻到下一次重试，
            // 重试时同进程直接从 managed≈706MB 起步飙到 ≈971MB / rss≈1263MB。
            try { await host.DisposeAsync().ConfigureAwait(false); } catch { }
            SendStatus("stopped", detail);
        }
    }

    private async Task DisposeCurrentHostLockedAsync()
    {
        EraSessionHost? oldHost;
        CancellationTokenSource? oldCts;
        Task? oldTask;
        lock (gate)
        {
            oldHost = activeHost;
            oldCts = serviceCts;
            oldTask = runningTask;
            activeHost = null;
            serviceCts = null;
            runningTask = null;
        }

        if (oldCts != null)
        {
            try { await oldCts.CancelAsync().ConfigureAwait(false); } catch { }
        }
        if (oldHost != null)
        {
            await oldHost.DisposeAsync().ConfigureAwait(false);
        }
        if (oldTask != null)
        {
            try { await oldTask.WaitAsync(TimeSpan.FromSeconds(3)).ConfigureAwait(false); } catch { }
        }
        oldCts?.Dispose();
        if (oldHost != null)
        {
            // 销毁旧会话后立即紧缩一次：把上一局的 AST/快照堆还给系统，
            // 避免重试时「两套 14735 个 ERB AST 同时驻留」把 RSS 顶到 1.2GB+。
            GC.Collect(GC.MaxGeneration, GCCollectionMode.Aggressive, blocking: true, compacting: true);
            GC.WaitForPendingFinalizers();
            GC.Collect(GC.MaxGeneration, GCCollectionMode.Aggressive, blocking: true, compacting: true);
        }
    }

    private sealed class StopCallback : Java.Lang.Object, Handler.ICallback
    {
        private readonly EraEngineService owner;
        public StopCallback(EraEngineService owner) => this.owner = owner;

        public bool HandleMessage(Message msg)
        {
            if (msg.What == MsgStop)
            {
                _ = Task.Run(async () =>
                {
                    await owner.sessionMutex.WaitAsync().ConfigureAwait(false);
                    try { await owner.DisposeCurrentHostLockedAsync().ConfigureAwait(false); }
                    finally { owner.sessionMutex.Release(); }
                });
                return true;
            }
            return false;
        }
    }

    private void SendStatus(string state, string? detail)
    {
        Messenger? messenger;
        lock (gate) { messenger = replyTo; }
        if (messenger == null)
            return;
        try
        {
            var bundle = new Bundle();
            bundle.PutString("state", state);
            if (detail != null)
                bundle.PutString("detail", detail);
            var msg = Message.Obtain(null, MsgStatus);
            msg.Data = bundle;
            messenger.Send(msg);
        }
        catch (Exception ex)
        {
            Log.Warn(Tag, "status send failed: " + ex.Message);
        }
    }

    public override void OnDestroy()
    {
        EraBootstrap.Trace("EraEngineService.OnDestroy");
        try
        {
            Task.Run(async () =>
            {
                await sessionMutex.WaitAsync().ConfigureAwait(false);
                try { await DisposeCurrentHostLockedAsync().ConfigureAwait(false); }
                finally { sessionMutex.Release(); }
            }).Wait(TimeSpan.FromSeconds(4));
        }
        catch (Exception ex)
        {
            EraBootstrap.Trace("OnDestroy cleanup exception: " + ex.Message);
        }
        base.OnDestroy();
    }
}
