# Roburbia Fishing Macro — Android Edition
**by [roihan123](https://github.com/roihan123)**

Standalone Android AFK fishing macro for **Roburbia** (Roblox Mobile) — no root and no PC required.

## Highlights
- **100% On-Device Pure Kotlin Vision**: Zero OpenCV bloat (~5–8 MB APK), 1–3 ms per ROI frame, verified against real Roblox Mobile landscape screenshots (`2400×1080`).
- **Two No-Root Touch Backends**:
  - **AccessibilityService (Default, Zero Setup)**: Seamless chained `willContinue` hold strokes + automatic `com.roblox.client` foreground focus guard.
  - **Shizuku 60 Hz Pro (Optional, No Root)**: True instantaneous `MotionEvent.ACTION_DOWN` / `ACTION_UP` injection across Android 8–16 for near-PC fast-fish precision.
- **In-Game Freeze-Frame Calibration**: Tap `BOX` on the floating pill right inside Roblox to freeze fast-disappearing UI (`CAST`, `FISH ON!`, `Cast Power Bar`, `Catch Card`) and drag-select each region cleanly.
- **AFK Ultra-Dim (Screen Saver)**: Drops hardware OLED backlight to 1% while `MediaProjection` continues capturing 100% full-brightness Roblox frames.
- **Discord Phone Monitoring**: Cropped catch card photos (with rarity badge colors), hourly recap + 8-fish collage built in RAM, and 90s disconnect alerts.

## First-Time Android Setup (2 Minutes)
1. Install `RoburbiaFishingMacro-android.apk` (built automatically by GitHub Actions).
2. Open the app and complete the **Setup Checklist**:
   - Grant **Display Over Other Apps**.
   - Enable **Accessibility Touch Engine** *(Android 13+: open App Info → top-right `⋮` → **Allow restricted settings** first, then toggle it on in Accessibility)*.
   - Allow **Battery Saver Exemption** *(Xiaomi / MIUI / HyperOS: also enable **Autostart** and **Display pop-up windows while running in the background**)*.
   - *(Optional)* Start **Shizuku** via Wireless Debugging and tap **Connect** for 60 Hz Pro reeling.
3. Tap **Launch Floating Macro** and accept **"Entire screen"** capture.
4. Open **Roblox → Roburbia**, start a fishing shift at the pier, tap **`BOX`** on the floating pill to calibrate **Button**, **FishBar**, and **CastBar**, then tap **`▶`** to start AFK fishing!
