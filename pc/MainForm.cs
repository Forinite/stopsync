using System.Globalization;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Devices.Enumeration;
using Windows.Networking.Sockets;

namespace StopwatchSync;

class MainForm : Form
{
    readonly SyncEngine engine;
    readonly Label timer = new() { Text = "0.00", Font = new Font("Consolas", 48, FontStyle.Bold), Dock = DockStyle.Top, Height = 100, TextAlign = ContentAlignment.MiddleCenter };
    readonly ComboBox devices = new() { Width = 320, DropDownStyle = ComboBoxStyle.DropDownList };
    readonly TextBox logBox = new() { Multiline = true, ReadOnly = true, ScrollBars = ScrollBars.Vertical, Dock = DockStyle.Fill, Font = new Font("Consolas", 9), BackColor = Color.White };
    readonly System.Windows.Forms.Timer tick = new() { Interval = 10 };
    readonly Dictionary<string, string> ids = new();

    public MainForm()
    {
        Text = "Stopwatch Sync (PC)"; Width = 820; Height = 640;
        engine = new SyncEngine(Log);
        var bar = new FlowLayoutPanel { Dock = DockStyle.Top, Height = 44, Padding = new Padding(6) };
        Button B(string t, Action a) { var b = new Button { Text = t, AutoSize = true }; b.Click += (_, _) => a(); return b; }
        bar.Controls.AddRange(new Control[] { devices, B("Refresh", async () => await RefreshDevices()), B("Connect", async () => await ConnectSelected()),
            B("Start sync", engine.StartSync), B("Stop sync", engine.StopSync), B("Reset all", engine.ResetAll) });
        Controls.Add(logBox); Controls.Add(bar); Controls.Add(timer);
        tick.Tick += (_, _) => timer.Text = engine.Clock.Now().ToString("F2", CultureInfo.InvariantCulture);
        tick.Start();
        Shown += async (_, _) => { await StartListening(); await RefreshDevices(); };
    }

    void Log(string m)
    {
        string line = $"[{DateTime.Now:HH:mm:ss.fff}] {m}{Environment.NewLine}";
        if (IsHandleCreated) BeginInvoke(() =>
        {
            logBox.AppendText(line);
            if (logBox.TextLength > 60000) logBox.Text = logBox.Text[^40000..];
        });
    }

    async Task StartListening()
    {
        try
        {
            var provider = await RfcommServiceProvider.CreateAsync(RfcommServiceId.FromUuid(Proto.Uuid));
            var listener = new StreamSocketListener();
            listener.ConnectionReceived += async (_, a) =>
            {
                string name = "device";
                try { var d = await BluetoothDevice.FromHostNameAsync(a.Socket.Information.RemoteHostName); name = d?.Name ?? name; } catch { }
                engine.AddPeer(a.Socket, name);
            };
            await listener.BindServiceNameAsync(provider.ServiceId.AsString(), SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication);
            provider.StartAdvertising(listener, true);
            Log("Listening for incoming connections (pair devices in Windows Bluetooth settings first)");
        }
        catch (Exception e) { Log("Could not start listener: " + e.Message + " (is Bluetooth on?)"); }
    }

    async Task RefreshDevices()
    {
        try
        {
            devices.Items.Clear(); ids.Clear();
            var found = await DeviceInformation.FindAllAsync(BluetoothDevice.GetDeviceSelectorFromPairingState(true));
            foreach (var d in found) { ids[d.Name] = d.Id; devices.Items.Add(d.Name); }
            if (devices.Items.Count > 0) devices.SelectedIndex = 0;
            Log($"Found {found.Count} paired device(s)");
        }
        catch (Exception e) { Log("Device list failed: " + e.Message); }
    }

    async Task ConnectSelected()
    {
        if (devices.SelectedItem is not string name) { Log("Pick a paired device first"); return; }
        Log($"Connecting to {name}...");
        try
        {
            var dev = await BluetoothDevice.FromIdAsync(ids[name]);
            var res = await dev.GetRfcommServicesForIdAsync(RfcommServiceId.FromUuid(Proto.Uuid), BluetoothCacheMode.Uncached);
            if (res.Services.Count == 0) { Log($"{name} is not running the app / not listening"); return; }
            var svc = res.Services[0];
            var sock = new StreamSocket();
            await sock.ConnectAsync(svc.ConnectionHostName, svc.ConnectionServiceName, SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication);
            engine.AddPeer(sock, name);
        }
        catch (Exception e) { Log("Connect failed: " + e.Message); }
    }
}
