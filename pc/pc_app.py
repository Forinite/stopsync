"""Stopwatch Sync (Windows PC). Standard library only (tkinter + socket): no pip packages needed to run.

Finds phones and other PCs on the same Wi-Fi/LAN automatically (UDP beacons on port 47879, then TCP),
shows an in-app stopwatch and can act as the controller that synchronizes every connected device to 2 dp.
Protocol: text lines. HELLO id name | START | PING id t0 -> PONG id t0 tf | ADJUST delta | RESET
"""
import queue
import socket
import threading
import time
import tkinter as tk
import uuid
from tkinter import scrolledtext

BEACON_PORT = 47879
TOLERANCE = 0.005   # seconds
SAMPLES = 10
MY_ID = uuid.uuid4().hex[:8]
MY_NAME = socket.gethostname().replace("|", " ").replace(" ", "-")


class Clock:
    def __init__(self):
        self.lock = threading.Lock()
        self.running = False
        self.start_t = 0.0
        self.base = 0.0

    def now(self):
        with self.lock:
            return self.base + (time.perf_counter() - self.start_t) if self.running else self.base

    def start(self):
        with self.lock:
            if not self.running:
                self.start_t = time.perf_counter()
                self.running = True

    def reset(self):
        with self.lock:
            self.running = False
            self.base = 0.0

    def adjust(self, d):
        with self.lock:
            self.base += d


class Peer:
    def __init__(self, sock):
        self.sock = sock
        self.pid = None
        self.name = "?"
        self.alive = True
        self.pongs = queue.Queue()
        self.wlock = threading.Lock()

    def send(self, line):
        try:
            with self.wlock:
                self.sock.sendall((line + "\n").encode("utf-8"))
        except OSError:
            pass


def ms(x, fmt="{:+.1f}"):
    return fmt.format(x * 1000)


class Engine:
    def __init__(self, logq):
        self.logq = logq
        self.clock = Clock()
        self.peers = []
        self.lock = threading.Lock()
        self.connecting = set()
        self.syncing = False
        self.seq = 0

    def log(self, m):
        self.logq.put("[%s.%03d] %s" % (time.strftime("%H:%M:%S"), int(time.time() * 1000) % 1000, m))

    # ---------- networking ----------
    def start(self):
        srv = socket.socket()
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("", 0))
        srv.listen(8)
        self.port = srv.getsockname()[1]
        threading.Thread(target=self._accept, args=(srv,), daemon=True).start()
        threading.Thread(target=self._beacon_tx, daemon=True).start()
        threading.Thread(target=self._beacon_rx, daemon=True).start()
        self.log("Searching the local network for phones and PCs (listening on TCP %d, beacons on UDP %d)" % (self.port, BEACON_PORT))

    def _accept(self, srv):
        while True:
            try:
                s, _ = srv.accept()
                self._open(s)
            except OSError:
                break

    def _local_ips(self):
        try:
            return [ip for ip in socket.gethostbyname_ex(socket.gethostname())[2] if not ip.startswith("127.")]
        except OSError:
            return []

    def _beacon_tx(self):
        msg = ("SSY1|%s|%s|%d|pc" % (MY_ID, MY_NAME, self.port)).encode()
        while True:
            for ip in self._local_ips() or [""]:
                try:
                    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                    s.bind((ip, 0))
                    s.sendto(msg, ("255.255.255.255", BEACON_PORT))
                    s.close()
                except OSError:
                    pass
            time.sleep(2)

    def _beacon_rx(self):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind(("", BEACON_PORT))
        except OSError as e:
            self.log("Cannot listen for beacons: %s" % e)
            return
        while True:
            try:
                data, addr = s.recvfrom(512)
                p = data.decode("utf-8", "replace").split("|")
                if len(p) < 5 or p[0] != "SSY1":
                    continue
                pid, name, port, kind = p[1], p[2], int(p[3]), p[4]
                if pid == MY_ID:
                    continue
                # phones always wait for the PC to connect; between two PCs the smaller id connects
                if kind == "phone" or MY_ID < pid:
                    with self.lock:
                        if pid in self.connecting or any(x.pid == pid for x in self.peers):
                            continue
                        self.connecting.add(pid)
                    threading.Thread(target=self._connect, args=(pid, name, addr[0], port), daemon=True).start()
            except (OSError, ValueError):
                continue

    def _connect(self, pid, name, host, port):
        try:
            self.log("Found %s at %s, connecting..." % (name, host))
            s = socket.create_connection((host, port), timeout=5)
            s.settimeout(None)
            self._open(s)
        except OSError as e:
            self.log("Could not connect to %s: %s (will retry)" % (name, e))
        finally:
            time.sleep(3)
            with self.lock:
                self.connecting.discard(pid)

    def _open(self, sock):
        try:
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass
        p = Peer(sock)
        p.send("HELLO %s %s" % (MY_ID, MY_NAME))
        threading.Thread(target=self._reader, args=(p,), daemon=True).start()

    def _reader(self, p):
        try:
            f = p.sock.makefile("rb")
            for raw in iter(f.readline, b""):
                t = self.clock.now()      # read the stopwatch the instant the line arrives
                self._on_line(p, raw.decode("utf-8", "replace").strip(), t)
        except OSError:
            pass
        p.alive = False
        try:
            p.sock.close()
        except OSError:
            pass
        with self.lock:
            if p in self.peers:
                self.peers.remove(p)
                self.log("Disconnected: %s" % p.name)

    def _on_line(self, p, line, t):
        a = line.split(" ")
        try:
            if a[0] == "HELLO":
                with self.lock:
                    if any(x.pid == a[1] for x in self.peers):
                        p.alive = False
                        p.sock.close()          # duplicate link to the same device
                        return
                    p.pid, p.name = a[1], " ".join(a[2:])
                    self.peers.append(p)
                self.log("Connected: %s" % p.name)
            elif a[0] == "PING":
                p.send("PONG %s %s %.6f" % (a[1], a[2], t))
            elif a[0] == "PONG":
                p.pongs.put((int(a[1]), float(a[2]), float(a[3]), t))
            elif a[0] == "START":
                self.clock.reset()
                self.clock.start()
                self.log("START command from %s: my stopwatch started" % p.name)
            elif a[0] == "ADJUST":
                d = float(a[1])
                self.clock.adjust(d)
                self.log("%s told me to adjust by %s ms" % (p.name, ms(d)))
            elif a[0] == "RESET":
                self.clock.reset()
                self.log("RESET command from %s" % p.name)
        except (ValueError, IndexError) as e:
            self.log("Bad message %r: %s" % (line, e))

    # ---------- synchronization (controller side) ----------
    def alive_peers(self):
        with self.lock:
            return [p for p in self.peers if p.alive]

    def reset_all(self):
        self.syncing = False
        self.clock.reset()
        for p in self.alive_peers():
            p.send("RESET")
        self.log("Reset sent to all devices")

    def stop_sync(self):
        if self.syncing:
            self.syncing = False
            self.log("Synchronization stopped by user")

    def measure(self, p):
        """(offset, rtt) seconds, offset = peer stopwatch - mine, from the lowest-RTT sample."""
        best = None
        while not p.pongs.empty():
            p.pongs.get_nowait()
        for _ in range(SAMPLES):
            self.seq += 1
            i = self.seq
            t0 = self.clock.now()
            p.send("PING %d %.6f" % (i, t0))
            end = time.perf_counter() + 1.0
            while True:
                rem = end - time.perf_counter()
                if rem <= 0:
                    break
                try:
                    r = p.pongs.get(timeout=rem)
                except queue.Empty:
                    break
                if r[0] != i:
                    continue
                rtt = r[3] - t0
                off = r[2] - (t0 + rtt / 2.0)    # the trip there is assumed to be half the round trip
                if best is None or rtt < best[1]:
                    best = (off, rtt)
                break
        return best

    def start_sync(self):
        if self.syncing:
            self.log("Already running")
            return
        targets = self.alive_peers()
        if not targets:
            self.log("No connected devices yet. Wait for them to appear.")
            return
        self.syncing = True
        self.clock.reset()
        self.clock.start()
        for p in targets:
            p.send("START")
        self.log("START sent to %d device(s); my stopwatch started (I am the reference clock)" % len(targets))
        threading.Thread(target=self._loop, daemon=True).start()

    def _loop(self):
        was, rnd = False, 0
        while self.syncing:
            rnd += 1
            ps = self.alive_peers()
            all_ok, worst = bool(ps), 0.0
            self.log("--- round %d: measuring %d device(s) ---" % (rnd, len(ps)))
            for p in ps:
                m = self.measure(p)
                if m is None:
                    self.log("%s: no reply (timeout)" % p.name)
                    all_ok = False
                    continue
                off, rtt = m
                worst = max(worst, abs(off))
                line = "%s: offset %s ms, round trip %s ms (est. one-way delay %s ms)" % (
                    p.name, ms(off), ms(rtt, "{:.1f}"), ms(rtt / 2, "{:.1f}"))
                if abs(off) >= TOLERANCE:
                    all_ok = False
                    self.log("%s -> instructing ADJUST %s ms" % (line, ms(-off)))
                    p.send("ADJUST %.6f" % (-off))
                else:
                    self.log(line + " -> OK")
            if all_ok:
                self.log("SYNCHRONIZED: all %d device(s) match to 2 dp (worst difference %s ms). Still checking..." % (len(ps), ms(worst, "{:.1f}")))
            elif was:
                self.log("Sync was lost, resynchronizing...")
            was = all_ok
            time.sleep(1.0 if all_ok else 0.3)


class App:
    def __init__(self):
        self.root = tk.Tk()
        self.root.title("Stopwatch Sync (PC)")
        self.root.geometry("820x620")
        self.q = queue.Queue()
        self.eng = Engine(self.q)
        self.timer = tk.Label(self.root, text="0.00", font=("Consolas", 48, "bold"))
        self.timer.pack(pady=4)
        self.status = tk.Label(self.root, text="Devices connected: 0")
        self.status.pack()
        bar = tk.Frame(self.root)
        bar.pack(pady=4)
        for text, cmd in (("Start sync", self.eng.start_sync), ("Stop sync", self.eng.stop_sync), ("Reset all", self.eng.reset_all)):
            tk.Button(bar, text=text, width=14, command=cmd).pack(side="left", padx=4)
        self.logbox = scrolledtext.ScrolledText(self.root, font=("Consolas", 9), state="disabled")
        self.logbox.pack(fill="both", expand=True, padx=6, pady=6)
        self.eng.start()
        self.tick()

    def tick(self):
        self.timer.config(text="%.2f" % self.eng.clock.now())
        self.status.config(text="Devices connected: %d" % len(self.eng.alive_peers()))
        lines = []
        try:
            while len(lines) < 200:
                lines.append(self.q.get_nowait())
        except queue.Empty:
            pass
        if lines:
            self.logbox.config(state="normal")
            self.logbox.insert("end", "\n".join(lines) + "\n")
            if int(self.logbox.index("end-1c").split(".")[0]) > 1500:
                self.logbox.delete("1.0", "500.0")
            self.logbox.see("end")
            self.logbox.config(state="disabled")
        self.root.after(10, self.tick)


if __name__ == "__main__":
    App().root.mainloop()
