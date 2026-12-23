"""Self-contained offline verification suite for vision, storage-safe telemetry,
hourly Discord collages, 100 Hz fast-fish physics, and module imports.

Optionally runs extra tests against local game screenshots if the
`MACRO_SCREENSHOT_DIR` environment variable is set.
"""

from __future__ import annotations

import csv
import json
import math
import os
from pathlib import Path
import tempfile

import cv2
import numpy as np

from telemetry import TelemetryManager
from vision import (
    BarTrackerState,
    ButtonTemplateTracker,
    ReelController,
    analyze_action_button,
    analyze_cast_bar,
    analyze_catch_card,
    analyze_fishing_bar,
    signature_similarity,
)


def _make_synthetic_catch_card() -> np.ndarray:
    """Create a realistic synthetic parchment catch card + white Polaroid + green Uncommon pill."""
    card = np.full((240, 480, 3), (150, 210, 240), dtype=np.uint8)  # warm tan BGR (HSV ~20, 96, 240)
    # White Polaroid frame on left
    cv2.rectangle(card, (35, 55), (195, 210), (248, 248, 248), -1)
    # Light blue fish photo interior
    cv2.rectangle(card, (48, 75), (182, 165), (235, 200, 140), -1)
    # Green Uncommon pill on top-left of Polaroid (HSV ~75, 155, 150)
    cv2.rectangle(card, (32, 65), (138, 102), (95, 150, 58), -1)
    return card


def test_daytime_sky_and_synthetic_card() -> None:
    print("=== 1. Testing Daytime Sky Guard & Catch Card Auto-Crop ===")
    # Bright daytime cyan ocean/sky MUST NOT trigger panel_active or can_enter_reeling
    fake_sky = np.full((350, 80, 3), (210, 175, 90), dtype=np.uint8)
    sky_r = analyze_fishing_bar(fake_sky, BarTrackerState())
    assert not sky_r.panel_active and not sky_r.can_enter_reeling

    # Synthetic catch card inside padded viewport
    card = _make_synthetic_catch_card()
    padded = np.full((card.shape[0] + 180, card.shape[1] + 220, 3), (185, 145, 95), dtype=np.uint8)
    padded[90 : 90 + card.shape[0], 110 : 110 + card.shape[1]] = card
    r = analyze_catch_card(padded)
    print(f"  Synthetic catch card: vis={r.is_visible}, rarity={r.rarity}, crop={r.cropped_bgr.shape}")
    assert r.is_visible and r.rarity == "Uncommon" and r.cropped_bgr is not None
    assert r.cropped_bgr.shape[1] < padded.shape[1] - 120
    print("  PASS: Daytime sky guard & catch card auto-crop verified!\n")


def test_telemetry_zero_disk_and_rolling_cap() -> None:
    print("=== 2. Testing Zero-Disk Photo Mode, Rolling Cap & Mock Discord Webhook ===")
    card = _make_synthetic_catch_card()

    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)

        # Part A: Default mode (save_local_photos=False) -> 0 photos on disk, Discord + collage STILL work!
        posted: list[dict] = []
        calls = {"n": 0}

        class FakeResp:
            def __init__(self, code: int, body: dict | None = None):
                self.status_code = code
                self._body = body or {}

            def json(self):
                return self._body

        def fake_post(url, data=None, json=None, files=None, timeout=10):
            calls["n"] += 1
            if calls["n"] == 1:
                return FakeResp(429, {"retry_after": 0.05})
            posted.append({"url": url, "data": data, "json": json, "files": files})
            return FakeResp(204)

        logs_a = tmp_path / "logs_no_photos"
        tm = TelemetryManager(
            logs_dir=logs_a,
            webhook_url="https://discord.com/api/webhooks/123456/fake-token",
            send_catches=True,
            send_hourly=True,
            send_disconnect=True,
            save_local_photos=False,
            http_post=fake_post,
        )
        try:
            tm.mark_session_running(True)
            for idx in range(3):
                tm.record_cast()
                tm.record_hook()
                tm.record_catch(card, "Uncommon", 0x22C55E, reel_sec=5.5 + idx)
            tm.record_miss(reel_sec=3.8)
            tm.flush(timeout=5.0)
            tm.send_summary_now(rotate_bucket=True)
            tm.record_disconnect_alert(card, stalled_sec=92)
            tm.flush(timeout=5.0)
        finally:
            tm.shutdown()

        # Verify ZERO photos saved on disk when save_local_photos=False
        saved_a = list(tm.photos_dir.rglob("*.jpg")) if tm.photos_dir.exists() else []
        assert len(saved_a) == 0, f"Expected 0 local photos, got {len(saved_a)}"

        # Verify CSV/JSONL still recorded cleanly
        with tm.csv_path.open("r", encoding="utf-8") as fh:
            rows = list(csv.DictReader(fh))
        assert len(rows) == 6  # 3 catches + 1 miss + 1 summary + 1 disconnect

        # Verify Discord STILL received all 3 catch photos + hourly collage from RAM + disconnect alert!
        assert len(posted) == 5 and calls["n"] == 6
        collage_name, collage_bytes, _ = posted[3]["files"]["file"]
        assert collage_name == "hourly_collage.jpg" and len(collage_bytes) > 4000
        print("  Part A (save_local_photos=False): 0 disk photos, 5/5 Discord embeds + RAM collage OK!")

        # Part B: save_local_photos=True with max_local_photos=2 -> automatically prunes oldest photos!
        logs_b = tmp_path / "logs_capped"
        tm2 = TelemetryManager(
            logs_dir=logs_b,
            webhook_url="",
            save_local_photos=True,
            max_local_photos=2,
        )
        try:
            for idx in range(5):
                tm2.record_catch(card, "Common", 0x94A3B8, reel_sec=4.2)
            tm2.flush(timeout=5.0)
        finally:
            tm2.shutdown()

        saved_b = list(tm2.photos_dir.rglob("*.jpg"))
        assert len(saved_b) == 2, f"Expected rolling cap of 2 photos, got {len(saved_b)}"
        print(f"  Part B (save_local_photos=True, max=2): wrote 5 catches -> cleanly pruned to {len(saved_b)} files!")

    print("  PASS: Storage-safe logging & Discord webhook worker verified!\n")


def _simulate_reel(fish_fn, duration: float = 15.0, hz: int = 100, bar_h: float = 0.24) -> float:
    ctrl = ReelController(kd_bar=0.14, kd_fish=0.07, gravity_bias=0.012)
    dt = 1.0 / hz
    bar_y = 0.75
    bar_v = 0.0
    gravity = 2.4
    thrust = -5.0
    drag = 0.8
    half_h = bar_h * 0.5

    inside = 0
    total = int(duration * hz)
    for step in range(total):
        t = step * dt
        fish_y = float(np.clip(fish_fn(t), 0.05, 0.95))
        hold = ctrl.update(bar_y, fish_y, dt)

        accel = gravity + (thrust if hold else 0.0) - drag * bar_v
        bar_v += accel * dt
        bar_y += bar_v * dt

        if bar_y < half_h:
            bar_y = half_h
            bar_v = max(0.0, -bar_v * 0.15)
        elif bar_y > 1.0 - half_h:
            bar_y = 1.0 - half_h
            bar_v = -abs(bar_v) * 0.35

        if abs(bar_y - fish_y) <= half_h:
            inside += 1

    return 100.0 * inside / total


def test_reel_physics_100hz() -> None:
    print("=== 3. Closed-Loop 100 Hz Fast-Fish Physics Simulation ===")
    scenarios = [
        ("Calm slow fish", lambda t: 0.5 + 0.32 * math.sin(0.9 * t), 96.0),
        ("Fast sine fish", lambda t: 0.5 + 0.38 * math.sin(2.4 * t), 94.0),
        ("Darting step fish", lambda t: 0.18 if int(t / 2.2) % 2 == 0 else 0.82, 66.0),
        ("Top/bottom camper", lambda t: 0.07 if (t % 6.0) < 3.0 else 0.93, 72.0),
        ("Fast erratic fish", lambda t: 0.5 + 0.28 * math.sin(1.7 * t) + 0.16 * math.cos(4.1 * t), 95.0),
    ]
    for name, fn, min_pct in scenarios:
        pct = _simulate_reel(fn)
        print(f"  {name:22s}: {pct:5.1f}% time on target (min {min_pct:.0f}%)")
        assert pct >= min_pct, f"Low tracking accuracy on {name}: {pct:.1f}% < {min_pct:.0f}%"
    print("  PASS: 100 Hz fast-fish tracking verified!\n")


def test_optional_real_screenshots() -> None:
    env_dir = os.environ.get("MACRO_SCREENSHOT_DIR", "").strip()
    if not env_dir or not Path(env_dir).exists():
        return
    print(f"=== Optional: Running Real Screenshot Checks in {env_dir} ===")
    sdir = Path(env_dir)
    files = sorted(sdir.glob("uploaded_media_*_1796828483513.jpg"))
    if len(files) == 5:
        expected = ["CAST", "REEL_IN", "HOOK", "CAST", "REEL"]
        for i, p in enumerate(files):
            img = cv2.imread(str(p))
            h, w = img.shape[:2]
            btn_roi = img[int(h * 0.77) : int(h * 0.96), int(w * 0.75) : int(w * 0.95)]
            bar_roi = img[98:435, 97:155] if i == 4 else img[int(h * 0.15) : int(h * 0.66), int(w * 0.14) : int(w * 0.22)]
            bar_r = analyze_fishing_bar(bar_roi, BarTrackerState())
            btn_r = analyze_action_button(btn_roi, bar_active=bar_r.panel_active)
            assert btn_r.label == expected[i], f"Img {i}: expected {expected[i]}, got {btn_r.label}"
        print("  PASS: Real 4-state screenshot suite verified!\n")


def _make_synthetic_action_button(
    text: str,
    orange: bool = False,
    dark: bool = False,
    subtitle: str = "Space",
    dots_only: bool = False,
) -> np.ndarray:
    """Render a realistic circular Roburbia action button for offline tests."""
    img = np.full((160, 160, 3), (45, 70, 95), dtype=np.uint8)
    if orange:
        col = (60, 105, 225)
    elif dark:
        col = (98, 128, 42)
    else:
        col = (120, 155, 52)
    cv2.circle(img, (80, 80), 68, col, -1)
    cv2.circle(img, (80, 80), 60, (190, 210, 185), 2)
    if dots_only:
        for dx in (-12, 0, 12):
            cv2.circle(img, (80 + dx, 76), 2, (245, 250, 250), -1)
        return img
    if text:
        scale = 0.85 if len(text) <= 5 else (0.72 if len(text) <= 7 else 0.56)
        (tw, th), _ = cv2.getTextSize(text, cv2.FONT_HERSHEY_DUPLEX, scale, 2)
        cv2.putText(
            img,
            text,
            (80 - tw // 2, 68 + th // 2),
            cv2.FONT_HERSHEY_DUPLEX,
            scale,
            (245, 250, 250),
            2,
            cv2.LINE_AA,
        )
    if subtitle:
        (sw, _sh), _ = cv2.getTextSize(subtitle, cv2.FONT_HERSHEY_SIMPLEX, 0.38, 1)
        cv2.putText(
            img,
            subtitle,
            (80 - sw // 2, 122),
            cv2.FONT_HERSHEY_SIMPLEX,
            0.38,
            (220, 230, 225),
            1,
            cv2.LINE_AA,
        )
    return img


def test_multilanguage_action_button() -> None:
    print("=== 4. Testing Multi-Language Action Button Detection & Auto-Learning ===")
    # 1. Cold-start English & BUSY & HOOK & REEL
    en_cast = _make_synthetic_action_button("CAST", subtitle="Space")
    en_reel_in = _make_synthetic_action_button("REEL IN", subtitle="Space")
    en_hook = _make_synthetic_action_button("HOOK!", orange=True, subtitle="Space")
    en_busy = _make_synthetic_action_button("", dots_only=True)

    assert analyze_action_button(en_cast).label == "CAST"
    assert analyze_action_button(en_reel_in).label == "REEL_IN"
    assert analyze_action_button(en_hook).label == "HOOK"
    assert analyze_action_button(en_cast, bar_active=True).label == "REEL"
    assert analyze_action_button(en_busy).label == "BUSY"

    # 2. Bahasa Indonesia ("Pemeran" + "Luar Angkasa") and other non-English languages
    for lang, cast_txt, reel_txt, sub_txt in [
        ("Indonesian (Gulung)", "Pemeran", "Gulung", "Luar Angkasa"),
        ("Indonesian (Tarik)", "Pemeran", "Tarik", "Luar Angkasa"),
        ("Indonesian (2-word)", "Pemeran", "Tarik Tali", "Luar Angkasa"),
        ("Spanish", "Lanzar", "Recoger", "Espacio"),
        ("French", "Lancer", "Mouliner", "Espace"),
    ]:
        tracker = ButtonTemplateTracker()
        b_cast = _make_synthetic_action_button(cast_txt, subtitle=sub_txt)
        b_cast_hover = _make_synthetic_action_button(cast_txt, dark=True, subtitle=sub_txt)
        b_reel = _make_synthetic_action_button(reel_txt, subtitle=sub_txt)
        b_hook = _make_synthetic_action_button("Kait!", orange=True, subtitle=sub_txt)

        # Cold-start: translated CAST must classify as CAST (never BUSY or REEL_IN)
        r_cold = analyze_action_button(b_cast, tracker=tracker)
        assert r_cold.label == "CAST", f"{lang} cold-start expected CAST, got {r_cold.label}"
        assert r_cold.text_sig is not None

        # Simulate first throw verification: text changes from CAST -> REEL_IN
        r_post = analyze_action_button(b_reel, tracker=tracker)
        assert r_post.text_sig is not None
        sim_same = signature_similarity(
            analyze_action_button(b_cast_hover, tracker=tracker).text_sig, r_cold.text_sig
        )
        sim_diff = signature_similarity(r_post.text_sig, r_cold.text_sig)
        assert sim_same >= 0.76, f"{lang} hover sim too low: {sim_same:.3f}"
        assert sim_diff <= 0.68, f"{lang} diff sim too high: {sim_diff:.3f}"

        tracker.learn_cast(r_cold.text_sig)
        tracker.learn_reel_in(r_post.text_sig)

        assert analyze_action_button(b_cast, tracker=tracker).label == "CAST"
        assert analyze_action_button(b_cast_hover, tracker=tracker).label == "CAST"
        assert analyze_action_button(b_reel, tracker=tracker).label == "REEL_IN"
        assert analyze_action_button(b_hook, tracker=tracker).label == "HOOK"
        assert analyze_action_button(en_busy, tracker=tracker).label == "BUSY"
        print(f"  {lang:22s}: cold=CAST, same={sim_same:.2f}, diff={sim_diff:.2f} -> learned CAST/REEL_IN OK")

    print("  PASS: Multi-language action button detection verified!\n")


def test_imports() -> None:
    print("=== 5. Verifying All Modules & 64-bit Win32 Structs ===")
    import win_io
    import overlay
    import macro_engine
    import app

    assert win_io.ctypes.sizeof(win_io.INPUT) == 40
    print(f"  sizeof(win_io.INPUT) = {win_io.ctypes.sizeof(win_io.INPUT)} (x64 OK)")
    print("  PASS: All modules imported cleanly!")


if __name__ == "__main__":
    test_daytime_sky_and_synthetic_card()
    test_telemetry_zero_disk_and_rolling_cap()
    test_reel_physics_100hz()
    test_multilanguage_action_button()
    test_optional_real_screenshots()
    test_imports()
