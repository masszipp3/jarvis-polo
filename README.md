# J.A.R.V.I.S. for Polo GT TDI — Stage 1

An Android app that connects to a Vgate OBD adapter over Bluetooth, shows your Polo's live data,
reads fault codes and talks back to you.

## What Stage 1 does

- **Connects** to the iCar Pro **Bluetooth 3.0** (classic) *or* the iCar Pro **2S** (Bluetooth LE). It works out which one you have and remembers it.
- **Live dashboard:** RPM, speed, coolant temperature, turbo boost, battery / charging voltage, engine load, intake air temperature, fuel rail pressure, air flow.
- **Engine fault scan:** stored and pending engine codes, with plain-English meanings for common TDI faults (EGR, turbo, glow plugs, DPF, fuel rail...).
- **Full VW scan (all modules):** checks 12 control modules: 01 Engine, 02 Gearbox, 03 ABS/ESP, 08 Climate, 09 Central electronics, 15 Airbag, 16 Steering wheel, 17 Instruments, 19 Gateway, 44 Power steering, 46 Comfort and 56 Radio. For each one it shows the part number and the stored faults, and lists the modules your car doesn't have.
  It uses VW TP2.0 / KWP2000 (how the Polo 6R/6C talks) and falls back to UDS for newer modules.
- **Clear codes**, for the engine or for selected modules, with a safety confirmation.
- **Voice:** tap the glowing core and speak. Jarvis answers out loud.
- **Automatic warnings:** spoken alerts for overheating, low charging voltage, a low battery, and the check-engine light coming on.

Things to say: *"status report"*, *"engine temperature"*, *"battery"*, *"boost"*, *"speed"*, *"any faults?"*, *"full scan"* / *"check the airbag"*, *"what time is it"*.

About the full VW scan: TP2.0 is timing-sensitive and was designed for dealer tools, so on a phone and Bluetooth adapter it's best effort. If a module you know is fitted shows "not found" or "no answer", run the scan again. The module list and VW fault-code meanings are in `obd/VwModules.kt`.

Not in Stage 1 (coming next): the "Hey Jarvis" wake word, the AI explanations, and the ESP32 cloud link.

## First run in the car

1. Plug the adapter into the OBD port: under the dashboard on the driver's side, next to the fuse box.
2. Switch the ignition **ON** (the engine can be off or running).
3. Open Android Settings → Bluetooth and pair the adapter first. The **iCar Pro 2S** shows as **"Android-Vlink"**, PIN `1234`.
   (Ignore "IOS-Vlink": that's its iPhone mode.)
4. Open Jarvis and tap **CONNECT**. Allow the Bluetooth permission.
5. Choose **Android-Vlink** from the list (it appears at the top). Next time, CONNECT goes straight to it; long-press CONNECT to pick a different one.

If you see "The car isn't answering", check the ignition is ON and the adapter's light is on.
On Android 11 or older, Location must also be switched on for the app to find a Bluetooth LE adapter (the 2S).

## Building the APK

The project uses no third-party libraries, so it builds with a standard Android setup.

**Option A: Android Studio (laptop)**
1. Install Android Studio, then choose *Open* and select this folder.
2. Wait for the Gradle sync to finish, then choose *Build → Build App Bundle(s) / APK(s) → Build APK(s)*.
3. Copy `app/build/outputs/apk/debug/app-debug.apk` to your phone and install it.
   Android will ask you to allow "install unknown apps" for your file manager.

**Option B: GitHub (no laptop needed)**
1. Upload this folder to a new GitHub repository.
2. The included workflow (`.github/workflows/build-apk.yml`) builds the APK automatically.
3. Open the repository's **Actions** tab, choose the latest run, and download **Jarvis-APK**.

## Personalise

- Your name: change `OWNER` at the top of `MainActivity.kt`.
- Warning thresholds: see `checkAlerts()` in `MainActivity.kt`.
- Fault-code meanings: `obd/Dtc.kt`.

## Project layout

```
app/src/main/java/com/rishaan/jarvis/
  MainActivity.kt        screen, connection session, polling, alerts, fault scan
  Jarvis.kt              text-to-speech voice + voice command answers
  CarState.kt            latest readings
  obd/ObdTransport.kt    common interface for the Bluetooth link
  obd/ClassicTransport.kt  Bluetooth 3.0 (SPP), iCar Pro BT 3.0
  obd/BleTransport.kt    Bluetooth LE, iCar Pro 2S
  obd/Elm327.kt          ELM327 commands, OBD-II PIDs, fault codes
  obd/Pids.kt            live data formulas
  obd/Dtc.kt             fault-code decoding and meanings
  obd/VwModules.kt       full VW module scan: TP2.0 / KWP2000 + UDS, VW 5-digit codes
  ui/ArcReactorView.kt   the animated core
```
