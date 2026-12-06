# Stopwatch Sync

Android app + Windows app. Devices find and connect to each other automatically, then one device
starts every stopwatch and synchronizes them all to 2 decimal places. Everything is logged on screen.

## Build
Push this whole folder to one GitHub repo. Two workflows run:
- **Build APK** -> artifact `StopwatchSync-apk` (`app-debug.apk`)
- **Build PC exe** -> artifact `StopwatchSync-exe` (`StopwatchSync.exe`, Python + tkinter, no install, no .NET)

## Use
1. Phones: open the app, allow the permissions, switch Bluetooth and Location on.
2. PC: double-click the exe (allow the Windows firewall prompt once, on Private networks).
3. Devices connect by themselves. PC <-> phone needs the same Wi-Fi network or a phone hotspot (no internet needed).
   Phone <-> phone uses Nearby Connections (Bluetooth only by default, same as SyncPlay).
4. On any device press **Start sync**. It starts all timers, measures each device's difference, instructs adjustments
   (allowing for message delay), and when all match logs `SYNCHRONIZED ...` every second until **Stop sync**.

## Notes
- Every device links directly to every other device it finds (no relaying), so keep groups small (about 4-5 on Bluetooth).
- Each device is measured only by the device you press Start sync on, which acts as the reference clock.
