<p align="left">
  <img src="assets/logo.png" alt="roihan123 logo" width="64" align="left" style="margin-right: 14px;" />
</p>

# Roburbia Fishing Macro
**by [roihan123](https://github.com/roihan123)**

<br clear="left"/>

[![Downloads](https://img.shields.io/github/downloads/roihan123/roburbia-fishing-macro/total)](https://github.com/roihan123/roburbia-fishing-macro/releases)

AFK fishing macro for **Roburbia** (Roblox) on Windows. Reads the screen regions you select and sends normal keyboard/mouse input — no memory reading, no injection.

<p align="center">
  <img src="assets/preview.png" alt="Roburbia Fishing Macro UI" width="760" />
</p>

## Features
- **Full AFK loop**: max-power cast, auto-hook on bite, 100 Hz reeling, catch logging, repeat.
- **Works in any Roblox language**: auto-learns your button text on the first cast (English, Bahasa Indonesia, Spanish, Japanese, etc.).
- **Responsive UI**: resizable & scrollable on any monitor size or Windows DPI scaling, with Dark/Light themes and accent colors.
- **Discord phone alerts**: sends catch card photos, hourly recaps (with 8-fish collage), and disconnect alerts via Webhook.
- **Safe for long AFK**: local photo saving is off by default (collages are built in RAM) so it won't fill your drive; pauses automatically if you Alt-Tab out of Roblox.

---

## Download

### Windows `.exe` (No Python needed)
1. Download **`RoburbiaFishingMacro.exe`** from [**Releases**](https://github.com/roihan123/roburbia-fishing-macro/releases/latest).
2. Put it in its own folder and double-click to run (`config.json` and `logs/` are created next to it).

> Windows SmartScreen may pop up because the `.exe` isn't code-signed. Click **More info → Run anyway**, or run from source below.

### Run from source (Windows 10/11, Python 3.10+)
```powershell
git clone https://github.com/roihan123/roburbia-fishing-macro.git
cd roburbia-fishing-macro
pip install -r requirements.txt
python app.py
```
Or double-click `run_macro.bat`.

---

## Quick Setup

Stand at the pier in **Roburbia** with your rod equipped. Hotkeys freeze your screen so you can draw each box calmly:

| Key | Box | Required? |
| :---: | :--- | :---: |
| **`F7`** | Circular `CAST` / `HOOK!` button (bottom-right) | Yes |
| **`F6`** | Blue water bar inside `FISH ON!` (hook 1 fish first) | Yes |
| **`F5`** | Cast power bar (green → orange meter) | Recommended |
| **`F4`** | Catch card popup | Optional (`Auto` works) |

Then click into Roblox and press **`F8`** to Start / Pause (**`F9`** = Stop).

### Discord alerts (optional)
1. In Discord: **Edit Channel → Integrations → Webhooks → New Webhook → Copy URL**.
2. Paste it into **DISCORD → Webhook** in the app and click **Test**.

---

## Build `.exe` Yourself
```powershell
pip install -r requirements.txt pyinstaller
python -m PyInstaller --noconfirm --onefile --windowed --name RoburbiaFishingMacro --icon assets/logo.ico --add-data "assets;assets" --hidden-import PIL._tkinter_finder app.py
```
Output: `dist\RoburbiaFishingMacro.exe`.

---

## Credits & License
Made by **[roihan123](https://github.com/roihan123)** — star the repo if it helped your grind!  
Free to use, edit, and fork for personal use — **no selling or commercial use** (see [`LICENSE`](LICENSE)).
