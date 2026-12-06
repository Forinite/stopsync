using System.Collections.Concurrent;
using System.Diagnostics;
using System.Globalization;
using System.Text;
using Windows.Networking.Sockets;

namespace StopwatchSync;

static class Proto
{
    // Same UUID as the Android app. Do not change one without the other.
    public static readonly Guid Uuid = Guid.Parse("8a3c1f52-5e7b-4d0a-9c11-2b6f0d4e7a90");
    public const double Tolerance = 0.005; // seconds: below this the 2 dp readouts match
    public const int Samples = 10;
}

/// <summary>The in-app stopwatch: accumulated adjustments + monotonic time since start.</summary>
class Clock
{
    readonly object l = new();
    bool running; long startTicks; double baseS;
    public double Now() { lock (l) return running ? baseS + (Stopwatch.GetTimestamp() - startTicks) / (double)Stopwatch.Frequency : baseS; }
    public void Start() { lock (l) { if (!running) { startTicks = Stopwatch.GetTimestamp(); running = true; } } }
    public void Reset() { lock (l) { running = false; baseS = 0; } }
    public void Adjust(double d) { lock (l) baseS += d; }
}

class Peer
{
    public string Name; public StreamSocket Sock;
    readonly StreamReader r; readonly StreamWriter w;
    public BlockingCollection<double[]> Pongs = new();
    public volatile bool Alive = true;
    public Peer(StreamSocket s, string name)
    {
        Sock = s; Name = name;
        var enc = new UTF8Encoding(false);
        r = new StreamReader(s.InputStream.AsStreamForRead(), enc);
        w = new StreamWriter(s.OutputStream.AsStreamForWrite(), enc) { NewLine = "\n", AutoFlush = true };
    }
    public void Send(string line) { lock (w) w.WriteLine(line); }
    public string ReadLine() => r.ReadLine();
}

/// Protocol (text lines over RFCOMM, any side can be the controller):
///   START -> reset+start | PING id t0 -> PONG id t0 tf | ADJUST delta -> stopwatch += delta | RESET
class SyncEngine
{
    public readonly Clock Clock = new();
    public readonly List<Peer> Peers = new();
    readonly Action<string> log;
    volatile bool syncing;
    int seq;
    static readonly CultureInfo Inv = CultureInfo.InvariantCulture;
    public SyncEngine(Action<string> logger) { log = logger; }
    static string F(double x) => x.ToString("F6", Inv);
    static string Ms(double s, string fmt = "+0.0;-0.0") => (s * 1000).ToString(fmt, Inv);

    public void AddPeer(StreamSocket s, string name)
    {
        var p = new Peer(s, name);
        int n; lock (Peers) { Peers.Add(p); n = Peers.Count; }
        log($"Connected: {name} ({n} device(s) connected)");
        new Thread(() =>
        {
            try { string line; while ((line = p.ReadLine()) != null) OnLine(p, line); } catch { }
            p.Alive = false; lock (Peers) Peers.Remove(p);
            log($"Disconnected: {name}");
        }) { IsBackground = true }.Start();
    }

    void OnLine(Peer p, string line)
    {
        double t = Clock.Now(); // read the stopwatch the instant the line arrives
        var a = line.Trim().Split(' ');
        try
        {
            switch (a[0])
            {
                case "PING": p.Send($"PONG {a[1]} {a[2]} {F(t)}"); break;
                case "PONG": p.Pongs.Add(new[] { double.Parse(a[1], Inv), double.Parse(a[2], Inv), double.Parse(a[3], Inv), t }); break;
                case "START": Clock.Reset(); Clock.Start(); log($"START command from {p.Name}: my stopwatch started"); break;
                case "ADJUST": { double d = double.Parse(a[1], Inv); Clock.Adjust(d); log($"{p.Name} told me to adjust by {Ms(d)} ms"); break; }
                case "RESET": Clock.Reset(); log($"RESET command from {p.Name}"); break;
            }
        }
        catch (Exception e) { log($"Bad message '{line}': {e.Message}"); }
    }

    List<Peer> Alive() { lock (Peers) return Peers.Where(p => p.Alive).ToList(); }

    public void ResetAll()
    {
        syncing = false; Clock.Reset();
        foreach (var p in Alive()) try { p.Send("RESET"); } catch { }
        log("Reset sent to all devices");
    }

    public void StopSync() { if (syncing) { syncing = false; log("Synchronization stopped by user"); } }

    (double off, double rtt)? Measure(Peer p)
    {
        double bestRtt = double.MaxValue, bestOff = 0; int got = 0;
        while (p.Pongs.TryTake(out _)) { }
        for (int i = 0; i < Proto.Samples; i++)
        {
            int id = ++seq; double t0 = Clock.Now();
            try { p.Send($"PING {id} {F(t0)}"); } catch { return null; }
            var sw = Stopwatch.StartNew();
            while (sw.ElapsedMilliseconds < 1000)
            {
                if (!p.Pongs.TryTake(out var r, (int)Math.Max(1, 1000 - sw.ElapsedMilliseconds))) break;
                if ((int)r[0] != id) continue;
                double rtt = r[3] - t0;
                double off = r[2] - (t0 + rtt / 2); // assume the trip there is half the round trip
                got++;
                if (rtt < bestRtt) { bestRtt = rtt; bestOff = off; }
                break;
            }
        }
        return got == 0 ? null : (bestOff, bestRtt);
    }

    public void StartSync()
    {
        if (syncing) { log("Already running"); return; }
        var targets = Alive();
        if (targets.Count == 0) { log("No connected devices. Connect first."); return; }
        syncing = true;
        Clock.Reset(); Clock.Start();
        foreach (var p in targets) try { p.Send("START"); } catch { }
        log($"START sent to {targets.Count} device(s); my stopwatch started (I am the reference clock)");
        new Thread(() =>
        {
            bool was = false; int round = 0;
            while (syncing)
            {
                round++;
                var ps = Alive(); bool allOk = ps.Count > 0; double worst = 0;
                log($"--- round {round}: measuring {ps.Count} device(s) ---");
                foreach (var p in ps)
                {
                    var m = Measure(p);
                    if (m == null) { log($"{p.Name}: no reply (timeout)"); allOk = false; continue; }
                    var (off, rtt) = m.Value;
                    worst = Math.Max(worst, Math.Abs(off));
                    string line = $"{p.Name}: offset {Ms(off)} ms, round trip {Ms(rtt, "0.0")} ms (est. one-way delay {Ms(rtt / 2, "0.0")} ms)";
                    if (Math.Abs(off) >= Proto.Tolerance)
                    {
                        allOk = false;
                        log($"{line} -> instructing ADJUST {Ms(-off)} ms");
                        try { p.Send($"ADJUST {F(-off)}"); } catch { }
                    }
                    else log($"{line} -> OK");
                }
                if (allOk) log($"SYNCHRONIZED: all {ps.Count} device(s) match to 2 dp (worst difference {Ms(worst, "0.0")} ms). Still checking...");
                else if (was) log("Sync was lost, resynchronizing...");
                was = allOk;
                Thread.Sleep(allOk ? 1000 : 300);
            }
        }) { IsBackground = true }.Start();
    }
}
