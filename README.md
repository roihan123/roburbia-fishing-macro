<p align="left">
  <img src="assets/logo.png" alt="roihan123 logo" width="64" align="left" style="margin-right: 14px;" />
</p>

# Roburbia Fishing Macro
**by [roihan123](https://github.com/roihan123)**

<br clear="left"/>

[![Downloads](https://img.shields.io/github/downloads/roihan123/roburbia-fishing-macro/total)](https://github.com/roihan123/roburbia-fishing-macro/releases)

External screen-reading AFK fishing macro for **Roburbia** (Roblox) to automate AFK money grinding via fishing.  
Built with Python + OpenCV + native Win32 APIs — no memory reading, no DLL injection. It simply reads the on-screen HUD regions you select and sends standard keyboard/mouse inputs.

## Features
- **Full AFK Money Grind Loop**: Automatically casts at max orange power, waits for `HOOK!`, hooks on bite, reels the fish, logs the catch, waits out the `Landed it!` cooldown, and repeats.
- **4-State Button Detection**: Distinguishes `CAST`, `REEL IN`, `HOOK!`, `REEL`, and `...` (`Landed it!`) regardless of tight or loose box calibration.
- **Max-Power Cast Bar Tracking (`F5`)**: Reads the green → yellow → orange power bar in real time and releases right at peak power (with automatic `Space → Mouse` fallback).
- **100 Hz Fast-Fish Reeling (`F6`)**: Uses 1ms Windows timer precision, blur-resistant fish tracking, both lime-green & amber-orange catch bar detection, and a predictive PD controller to prevent overshoot and bottom-bounce.
- **Phone Monitoring via Discord Webhook**: Sends cropped catch card photos (fish, rarity, size, shift pay coins) + hourly recap embeds (with catch rate `/hr`, rarity breakdown, and an 8-fish collage) + optional disconnect alerts.
- **Storage-Safe for Multi-Day AFK**: Local photo saving is **OFF by default** (hourly Discord collages are built in RAM using ~360 KB) so grinding AFK for days will never fill your drive. If enabled, it automatically prunes old photos to keep only the latest 100.
- **Minimalist Borderless UI**: Dark & Light themes, selectable single accent color, live vision previews, and automatic **Roblox focus guard** (immediately releases Space/Mouse if you Alt-Tab).

---

## Download & Install

### Option 1: Standalone `.exe` (Easiest — No Python Needed)
1. Go to [**Releases**](https://github.com/roihan123/roburbia-fishing-macro/releases/latest).
2. Download **`RoburbiaFishingMacro.exe`**.
3. Put it in its own folder (e.g., `Desktop\RoburbiaMacro\`) and double-click to run.  
   *(Your `config.json` and `logs/` folder will be created automatically right next to the `.exe`.)*

> **Note about Windows SmartScreen:** Because the `.exe` is unsigned and built with PyInstaller, Windows may show *"Windows protected your PC"*. Click **More info → Run anyway**, or inspect the source code and run Option 2 directly with Python.

### Option 2: Run from Python Source (Windows 10/11, Python 3.10+)
```powershell
git clone https://github.com/roihan123/roburbia-fishing-macro.git
cd roburbia-fishing-macro
pip install -r requirements.txt
python app.py
```
Or double-click `run_macro.bat`.

### Option 3: Standalone Android App (No Root, No PC)
See [`android/README.md`](android/README.md) for the native Kotlin Android edition (with floating freeze-frame calibration, AccessibilityService + optional Shizuku 60 Hz Pro reeling, hardware 1% AFK Ultra-Dim, and Discord catch/collage alerts). Download the latest auto-built `.apk` from the [**Actions**](https://github.com/roihan123/roburbia-fishing-macro/actions/workflows/build-android.yml) tab (or Releases).

---

## How to Use (2-Minute Setup)

### Step 1 — Calibrate Your Screen Regions (Once)
Start a fishing shift on the pier in **Roburbia** with your rod equipped.  
Every calibration hotkey **freezes your screen** immediately so you can draw a box calmly even for fast-disappearing UI popups. All coordinates save automatically to `config.json`.

| Hotkey | Region | What to Box | Required? |
| :---: | :--- | :--- | :---: |
| **`F7`** | **Action Button** | The circular `CAST` / `REEL IN` / `HOOK!` button (bottom-right) | Yes |
| **`F6`** | **Fish Water Bar** | Hook 1 fish manually; when `FISH ON!` appears, press `F6` and box the blue water bar | Yes |
| **`F5`** | **Cast Power Bar** | Hold cast until the green→orange meter appears, press `F5`, and box it for max-power throws | Recommended |
| **`F4`** | **Catch Card** | Catch 1 fish; when the catch popup card appears, press `F4` to lock a tight box | Optional (`Auto` works too) |

> **Tip:** Keep Roblox in the same window size (Fullscreen or Windowed) that you calibrated in. If you resize or move Roblox, just re-box those regions.

### Step 2 — Connect Discord for Phone Alerts (Optional, 30s)
1. Open Discord on PC or phone and pick a private server/channel.
2. Go to **Edit Channel (⚙️) → Integrations → Webhooks → New Webhook → Copy Webhook URL**.
3. Paste the URL into **LOGS & DISCORD → Webhook** inside the macro and click **Test Webhook**.
4. You'll receive catch card photos + hourly recap collages directly on your phone anywhere (Wi-Fi or 4G/5G).

### Step 3 — Start AFK Grinding
1. Stand at the pier in **Roburbia** (`LIVE VISION` button preview should show **`CAST`**).
2. Click inside the **Roblox** window to focus it.
3. Press **`F8`** to Start / Pause (**`F9`** = Emergency Stop).

---

## Tuning Tips
- **Cast Input (`Auto` / `Mouse` / `Space`)**: Leave on **`Auto`** — tries `Space` first and automatically falls back to holding Left Mouse on `CAST` if needed.
- **Target Cast Power (`95%`)**: Releases right at max orange power (and auto-releases if an oscillating bar peaks early).
- **Reel Damping (`kd`, default `0.14`)**: Raise slightly (`0.16–0.20`) if the bar overshoots/bounces; lower (`0.10–0.12`) if it feels sluggish.
- **Fast Fish Lead (`kf`, default `0.07`)**: Helps anticipate fast darting fish.
- **Save photos locally**: Keep unchecked for multi-day AFK (text logs in `logs/catches.csv` and Discord photos/collages still work). Check it only if you want the latest 100 catch card JPEGs saved locally.

---

## Build the `.exe` Yourself
```powershell
pip install -r requirements.txt pyinstaller
python -m PyInstaller --noconfirm --onefile --windowed --name RoburbiaFishingMacro --icon assets/logo.ico --add-data "assets;assets" --hidden-import PIL._tkinter_finder app.py
```
The compiled executable will be in `dist\RoburbiaFishingMacro.exe`.

---

## Credits
Created by **[roihan123](https://github.com/roihan123)** — feel free to star the repo if it helped your Roburbia grind!

---

## Disclaimer
This tool only reads screen pixels and sends local OS keyboard/mouse input. Always check and respect the rules of any Roblox experience before using AFK automation.
