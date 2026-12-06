# Stopwatch Sync

Android app + Windows app that connect over Bluetooth (RFCOMM) and synchronize their in-app stopwatches to 2 dp.

Upload this whole folder to a GitHub repo (the `.github/workflows/build.yml` must sit at the repo root).
Push to `main` (or run the workflow manually) and download the artifacts:
- `StopwatchSync-Android-APK` -> `app-debug.apk`
- `StopwatchSync-Windows` -> `StopwatchSync.exe`

## Use
1. Pair all devices in the system Bluetooth settings (phones <-> PC, phone <-> phone).
2. Open the app on every device (each one listens automatically).
3. On the device you want as controller: **Connect** to each paired device (one connection per device, controller initiates).
4. **Start sync**: controller starts every timer, then repeatedly pings each device, estimates offset and one-way delay, and sends ADJUST instructions.
5. When all devices are within 5 ms (equal at 2 dp) the log says `SYNCHRONIZED ...` every second until you press **Stop sync**.
   If a device drifts out, the log says so and it resynchronizes.

## How the delay is handled
Controller sends `PING id t0` (its stopwatch). Device replies with its own stopwatch `tf` the instant it receives it.
Controller notes arrival time `t3`. rtt = t3 - t0, offset = tf - (t0 + rtt/2). The sample with the lowest rtt of 10 is used,
and the device is told `ADJUST -offset`. Then it re-measures to verify.
"# stopsync" 
"# stopsync" 
