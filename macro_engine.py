"""AFK Fishing Macro state machine driven by exact 4-state button detection
(CAST / REEL_IN / HOOK / REEL), Cast Power Bar vision, 100 Hz reeling,
Catch Card photo verification, local logging, and async Discord phone alerts.
"""

from __future__ import annotations

from dataclasses import asdict, dataclass
import json
from pathlib import Path
import threading
import time
from typing import Optional, Tuple

import numpy as np

from telemetry import TelemetryManager, get_app_dir
from vision import (
    BarReading,
    BarTrackerState,
    ButtonReading,
    ButtonTemplateTracker,
    CastBarReading,
    ReelController,
    analyze_action_button,
    analyze_cast_bar,
    analyze_catch_card,
    analyze_fishing_bar,
    render_debug_bar,
    render_debug_button,
    render_debug_cast_bar,
    signature_similarity,
)
from win_io import (
    MouseButtonController,
    RegionCapturer,
    SpaceKeyController,
    enable_high_res_timer,
    get_foreground_window_rect,
    is_roblox_focused,
)

Rect = Tuple[int, int, int, int]  # (x, y, w, h)

CONFIG_PATH = get_app_dir() / "config.json"


@dataclass
class MacroConfig:
    button_rect: Optional[list[int]] = None      # [x, y, w, h] circular CAST / REEL IN / HOOK! button
    bar_rect: Optional[list[int]] = None         # [x, y, w, h] FISH ON! water bar
    cast_bar_rect: Optional[list[int]] = None    # [x, y, w, h] horizontal cast power bar (F5)
    catch_card_rect: Optional[list[int]] = None  # [x, y, w, h] catch result card (optional, F4)
    cast_hold_sec: float = 1.10
    cast_target_pct: float = 0.95
    cast_input_mode: str = "auto"                # "auto" | "mouse" | "space"
    post_catch_delay_sec: float = 1.6
    bite_timeout_sec: float = 35.0
    kd_bar: float = 0.14
    kd_fish: float = 0.07
    gravity_bias: float = 0.012
    require_roblox_focus: bool = True
    theme: str = "dark"                          # "dark" | "light"
    accent: str = "#3b82f6"                      # Single UI accent hex
    discord_webhook_url: str = ""
    discord_send_catches: bool = True
    discord_hourly_summary: bool = True
    discord_disconnect_alert: bool = True
    save_local_photos: bool = False              # Off by default so multi-day AFK won't fill disk
    max_local_photos: int = 100                  # Rolling cap if save_local_photos is enabled

    def save(self, path: Path = CONFIG_PATH) -> None:
        path.write_text(json.dumps(asdict(self), indent=2), encoding="utf-8")

    @classmethod
    def load(cls, path: Path = CONFIG_PATH) -> "MacroConfig":
        if not path.exists():
            return cls()
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            valid = {k: v for k, v in data.items() if k in cls.__dataclass_fields__}
            return cls(**valid)
        except Exception:
            return cls()


@dataclass
class MacroSnapshot:
    state: str = "PAUSED"
    detail: str = "Calibrate regions, then press F8 to start."
    button_label: str = "NONE"
    running: bool = False
    holding_space: bool = False
    holding_mouse: bool = False
    casts: int = 0
    hooks: int = 0
    catches: int = 0
    misses: int = 0
    hourly_rate: float = 0.0
    fps: float = 0.0
    telemetry_status: str = "Logs ready"
    button_preview: Optional[np.ndarray] = None
    bar_preview: Optional[np.ndarray] = None
    cast_preview: Optional[np.ndarray] = None


class FishingMacroEngine:
    """Background worker managing screen capture, vision, state machine, inputs, and telemetry."""

    def __init__(self, config: MacroConfig) -> None:
        enable_high_res_timer()
        self.config = config
        self._cfg_lock = threading.Lock()
        self._snap_lock = threading.Lock()

        self._space = SpaceKeyController()
        self._mouse = MouseButtonController()
        self._btn_cap = RegionCapturer()
        self._bar_cap = RegionCapturer()
        self._cast_cap = RegionCapturer()
        self._card_cap = RegionCapturer()
        self._tracker = BarTrackerState()
        self._btn_tracker = ButtonTemplateTracker()
        self._controller = ReelController(
            kd_bar=config.kd_bar,
            kd_fish=config.kd_fish,
            gravity_bias=config.gravity_bias,
        )
        self.telemetry = TelemetryManager(
            webhook_url=config.discord_webhook_url,
            send_catches=config.discord_send_catches,
            send_hourly=config.discord_hourly_summary,
            send_disconnect=config.discord_disconnect_alert,
            save_local_photos=config.save_local_photos,
            max_local_photos=config.max_local_photos,
            accent_hex=config.accent,
        )

        self._running = threading.Event()
        self._shutdown = threading.Event()
        self._preview_enabled = True

        self._state = "PAUSED"
        self._detail = "Press F8 to start AFK fishing."
        self._button_label = "NONE"
        self._casts = 0
        self._hooks = 0
        self._catches = 0
        self._misses = 0
        self._fps = 0.0
        self._btn_preview: Optional[np.ndarray] = None
        self._bar_preview: Optional[np.ndarray] = None
        self._cast_preview: Optional[np.ndarray] = None
        self._last_preview_t = 0.0

        self._auto_prefer_mouse = False

        self._thread = threading.Thread(target=self._loop, daemon=True, name="MacroEngine")
        self._thread.start()

    # ------------------------------------------------------------------
    # Public Controls
    # ------------------------------------------------------------------

    def is_calibrated(self) -> bool:
        with self._cfg_lock:
            return bool(self.config.button_rect and self.config.bar_rect)

    def start(self) -> Tuple[bool, str]:
        if not self.is_calibrated():
            return False, "Select both the Action Button (F7) and Fish Bar (F6) first."
        self._auto_prefer_mouse = False
        self._running.set()
        self.telemetry.mark_session_running(True)
        return True, "Macro started."

    def stop(self) -> None:
        self._running.clear()
        self.telemetry.mark_session_running(False)
        self._release_all_inputs()

    def toggle(self) -> Tuple[bool, str]:
        if self._running.is_set():
            self.stop()
            return False, "Macro paused."
        return self.start()

    def reset_stats(self) -> None:
        with self._snap_lock:
            self._casts = 0
            self._hooks = 0
            self._catches = 0
            self._misses = 0
        self.telemetry.reset_session()

    def set_preview_enabled(self, enabled: bool) -> None:
        self._preview_enabled = enabled

    def update_config(self, save: bool = True, **kwargs) -> None:
        with self._cfg_lock:
            for k, v in kwargs.items():
                if hasattr(self.config, k):
                    setattr(self.config, k, v)
            if "cast_input_mode" in kwargs:
                self._auto_prefer_mouse = False
            if "button_rect" in kwargs:
                self._btn_tracker.reset()
            self._controller.kd_bar = self.config.kd_bar
            self._controller.kd_fish = self.config.kd_fish
            self._controller.gravity_bias = self.config.gravity_bias
            self.telemetry.configure(
                webhook_url=self.config.discord_webhook_url,
                send_catches=self.config.discord_send_catches,
                send_hourly=self.config.discord_hourly_summary,
                send_disconnect=self.config.discord_disconnect_alert,
                save_local_photos=self.config.save_local_photos,
                max_local_photos=self.config.max_local_photos,
                accent_hex=self.config.accent,
            )
            if save:
                self.config.save()

    def save_config(self) -> None:
        with self._cfg_lock:
            self.config.save()

    def test_discord_webhook(self) -> Tuple[bool, str]:
        return self.telemetry.send_test_message()

    def send_recap_now(self) -> None:
        self.telemetry.send_summary_now(rotate_bucket=False)

    def get_snapshot(self) -> MacroSnapshot:
        with self._snap_lock:
            return MacroSnapshot(
                state=self._state,
                detail=self._detail,
                button_label=self._button_label,
                running=self._running.is_set(),
                holding_space=self._space.is_down,
                holding_mouse=self._mouse.is_down,
                casts=self._casts,
                hooks=self._hooks,
                catches=self._catches,
                misses=self._misses,
                hourly_rate=self.telemetry.get_hourly_rate(),
                fps=self._fps,
                telemetry_status=self.telemetry.last_status,
                button_preview=self._btn_preview,
                bar_preview=self._bar_preview,
                cast_preview=self._cast_preview,
            )

    def shutdown(self) -> None:
        self._running.clear()
        self.telemetry.mark_session_running(False)
        self._shutdown.set()
        self._release_all_inputs()
        self._thread.join(timeout=1.5)
        self.telemetry.shutdown()
        self._btn_cap.close()
        self._bar_cap.close()
        self._cast_cap.close()
        self._card_cap.close()

    # ------------------------------------------------------------------
    # Internal Helpers
    # ------------------------------------------------------------------

    def _release_all_inputs(self) -> None:
        self._space.force_release()
        self._mouse.force_release()

    def _get_rects(self) -> Tuple[Optional[Rect], Optional[Rect], Optional[Rect], Optional[Rect]]:
        with self._cfg_lock:
            b = tuple(self.config.button_rect) if self.config.button_rect else None
            r = tuple(self.config.bar_rect) if self.config.bar_rect else None
            c = tuple(self.config.cast_bar_rect) if self.config.cast_bar_rect else None
            k = tuple(self.config.catch_card_rect) if self.config.catch_card_rect else None
            return b, r, c, k

    def _get_params(self) -> Tuple[float, float, str, float, float, bool, str]:
        with self._cfg_lock:
            return (
                float(self.config.cast_hold_sec),
                float(self.config.cast_target_pct),
                str(self.config.cast_input_mode),
                float(self.config.post_catch_delay_sec),
                float(self.config.bite_timeout_sec),
                bool(self.config.require_roblox_focus),
                str(self.config.accent),
            )

    def _set_status(self, state: str, detail: str, btn_label: Optional[str] = None) -> None:
        with self._snap_lock:
            self._state = state
            self._detail = detail
            if btn_label is not None:
                self._button_label = btn_label

    def _resolve_catch_card_rect(self, card_rect: Optional[Rect]) -> Optional[Rect]:
        """Use calibrated F4 catch_card_rect if set; otherwise auto-scan upper-center of Roblox."""
        if card_rect is not None:
            return card_rect
        win_rect = get_foreground_window_rect()
        if win_rect is None:
            return None
        wx, wy, ww, wh = win_rect
        if ww < 320 or wh < 240:
            return None
        return (
            wx + int(ww * 0.16),
            wy + int(wh * 0.06),
            int(ww * 0.68),
            int(wh * 0.54),
        )

    def _refresh_all_previews(
        self,
        btn_rect: Optional[Rect],
        bar_rect: Optional[Rect],
        cast_rect: Optional[Rect],
        cast_target: float,
        accent: str,
        btn_pair: Optional[Tuple[Optional[np.ndarray], ButtonReading]] = None,
        bar_pair: Optional[Tuple[Optional[np.ndarray], BarReading]] = None,
        cast_pair: Optional[Tuple[Optional[np.ndarray], CastBarReading]] = None,
        force: bool = False,
        min_interval: float = 0.065,
    ) -> None:
        if not self._preview_enabled:
            return
        now = time.monotonic()
        if not force and (now - self._last_preview_t) < min_interval:
            return
        self._last_preview_t = now

        if bar_pair is not None:
            bar_bgr, bar_r = bar_pair
        else:
            bar_bgr = self._bar_cap.grab(bar_rect) if bar_rect else None
            bar_r = (
                analyze_fishing_bar(bar_bgr, self._tracker)
                if bar_bgr is not None
                else BarReading(False, 0.0, False, False)
            )

        if btn_pair is not None:
            btn_bgr, btn_r = btn_pair
        else:
            btn_bgr = self._btn_cap.grab(btn_rect) if btn_rect else None
            btn_r = (
                analyze_action_button(
                    btn_bgr, bar_active=bar_r.panel_active, tracker=self._btn_tracker
                )
                if btn_bgr is not None
                else ButtonReading("NONE", False, False, False, False, 0.0, 0.0, 0, 0.0)
            )

        if cast_pair is not None:
            cast_bgr, cast_r = cast_pair
        else:
            cast_bgr = self._cast_cap.grab(cast_rect) if cast_rect else None
            cast_r = (
                analyze_cast_bar(cast_bgr)
                if cast_bgr is not None
                else CastBarReading(False, 0.0, None)
            )

        btn_vis = render_debug_button(btn_bgr, btn_r, accent_hex=accent)
        bar_vis = render_debug_bar(bar_bgr, bar_r, self._space.is_down, accent_hex=accent)
        cast_vis = render_debug_cast_bar(cast_bgr, cast_r, cast_target, accent_hex=accent)

        with self._snap_lock:
            self._btn_preview = btn_vis
            self._bar_preview = bar_vis
            self._cast_preview = cast_vis
            self._button_label = btn_r.label

    def _can_act(self, require_focus: bool) -> bool:
        if self._shutdown.is_set() or not self._running.is_set():
            return False
        if require_focus and not is_roblox_focused():
            return False
        return True

    def _sleep_with_preview(
        self,
        duration: float,
        require_focus: bool,
        btn_rect: Optional[Rect],
        bar_rect: Optional[Rect],
        cast_rect: Optional[Rect],
        cast_target: float,
        accent: str,
    ) -> bool:
        end = time.monotonic() + max(0.0, duration)
        while time.monotonic() < end:
            if not self._can_act(require_focus):
                return False
            self._refresh_all_previews(btn_rect, bar_rect, cast_rect, cast_target, accent)
            time.sleep(min(0.015, max(0.001, end - time.monotonic())))
        return True

    def _button_center_and_park(self, btn_rect: Rect) -> Tuple[int, int, Tuple[int, int]]:
        x, y, w, h = btn_rect
        cx, cy = x + w // 2, y + h // 2
        park_xy = (max(0, x - 24), y + h + 16)
        return cx, cy, park_xy

    def _perform_cast(
        self,
        btn_rect: Rect,
        bar_rect: Rect,
        cast_rect: Optional[Rect],
        cast_hold: float,
        cast_target: float,
        cast_mode: str,
        require_focus: bool,
        accent: str,
    ) -> str:
        use_mouse = (cast_mode == "mouse") or (cast_mode == "auto" and self._auto_prefer_mouse)
        cx, cy, park_xy = self._button_center_and_park(btn_rect)
        label = "Mouse" if use_mouse else "Space"

        def _hold_start() -> None:
            if use_mouse:
                self._mouse.press_at(cx, cy)
            else:
                # Guarantee a crisp rising key-down edge so Roblox always begins charging cast
                self._space.force_release()
                time.sleep(0.025)
                self._space.force_press()

        def _hold_stop() -> None:
            self._space.release()
            self._mouse.release(park_xy=park_xy if use_mouse else None)

        bar_seen = False
        pre_btn_bgr = self._btn_cap.grab(btn_rect)
        pre_btn_r = (
            analyze_action_button(pre_btn_bgr, bar_active=False, tracker=self._btn_tracker)
            if pre_btn_bgr is not None
            else None
        )
        pre_cast_sig = (
            pre_btn_r.text_sig
            if (pre_btn_r is not None and pre_btn_r.is_green and pre_btn_r.label != "BUSY")
            else None
        )

        if cast_rect is not None:
            self._set_status("CASTING", f"{label}: charging to {int(cast_target * 100)}%...")
            _hold_start()
            t_start = time.monotonic()
            max_hold = max(2.8, cast_hold + 1.2)
            peak_fill = 0.0
            last_rise_t = t_start

            try:
                while True:
                    if not self._can_act(require_focus):
                        return "interrupted"

                    t_now = time.monotonic()
                    elapsed = t_now - t_start
                    cast_bgr = self._cast_cap.grab(cast_rect)
                    cast_r = analyze_cast_bar(cast_bgr)

                    self._refresh_all_previews(
                        btn_rect,
                        bar_rect,
                        cast_rect,
                        cast_target,
                        accent,
                        cast_pair=(cast_bgr, cast_r),
                    )

                    if cast_r.is_visible:
                        if not bar_seen and pre_cast_sig is not None and self._btn_tracker.cast_sig is None:
                            self._btn_tracker.learn_cast(pre_cast_sig)
                        bar_seen = True
                        if cast_r.fill_ratio > peak_fill + 0.008:
                            peak_fill = cast_r.fill_ratio
                            last_rise_t = t_now

                        self._set_status(
                            "CASTING",
                            f"{label}: Power {int(cast_r.fill_ratio * 100)}% / {int(cast_target * 100)}%",
                        )

                        if cast_r.fill_ratio >= cast_target:
                            _hold_stop()
                            self._set_status("CASTING", f"Thrown at {int(cast_r.fill_ratio * 100)}% power")
                            break

                        if peak_fill >= 0.45 and cast_r.fill_ratio <= (peak_fill - 0.04):
                            _hold_stop()
                            self._set_status("CASTING", f"Thrown at peak {int(peak_fill * 100)}% power")
                            break

                        if peak_fill >= 0.84 and (t_now - last_rise_t) >= 0.14:
                            _hold_stop()
                            self._set_status("CASTING", f"Thrown at max {int(peak_fill * 100)}% power")
                            break
                    else:
                        if not bar_seen and elapsed >= 0.65:
                            _hold_stop()
                            if cast_mode == "auto" and not self._auto_prefer_mouse:
                                self._auto_prefer_mouse = True
                                self._set_status("CASTING", "Space didn't charge — switching cast to Mouse")
                            else:
                                self._set_status("CASTING", "Cast bar didn't appear — retrying")
                            return "retry"

                        if bar_seen and elapsed >= 0.30:
                            _hold_stop()
                            break

                    if elapsed >= max_hold:
                        _hold_stop()
                        if not bar_seen:
                            return "retry"
                        break

                    time.sleep(0.010)
            finally:
                _hold_stop()
        else:
            self._set_status("CASTING", f"{label} hold ({cast_hold:.2f}s)...")
            _hold_start()
            try:
                ok = self._sleep_with_preview(
                    cast_hold, require_focus, btn_rect, bar_rect, cast_rect, cast_target, accent
                )
                if not ok:
                    return "interrupted"
            finally:
                _hold_stop()

        verify_end = time.monotonic() + 0.95
        reel_in_streak = 0
        still_cast_streak = 0
        while time.monotonic() < verify_end:
            if not self._can_act(require_focus):
                return "interrupted"
            btn_bgr = self._btn_cap.grab(btn_rect)
            btn_r = analyze_action_button(btn_bgr, bar_active=False, tracker=self._btn_tracker)
            self._refresh_all_previews(
                btn_rect,
                bar_rect,
                cast_rect,
                cast_target,
                accent,
                btn_pair=(btn_bgr, btn_r),
            )

            text_changed = False
            text_same = False
            if (
                pre_cast_sig is not None
                and btn_r.text_sig is not None
                and btn_r.is_green
                and btn_r.label != "BUSY"
            ):
                sim_pre = signature_similarity(btn_r.text_sig, pre_cast_sig)
                if sim_pre <= 0.68:
                    text_changed = True
                elif sim_pre >= 0.76:
                    text_same = True

            if btn_r.is_hook or text_changed or (pre_cast_sig is None and btn_r.is_reel_in):
                reel_in_streak += 1
                still_cast_streak = 0
                if reel_in_streak >= 2:
                    if text_changed and pre_cast_sig is not None and btn_r.text_sig is not None:
                        self._btn_tracker.learn_cast(pre_cast_sig)
                        self._btn_tracker.learn_reel_in(btn_r.text_sig)
                    return "thrown"
            elif text_same or (pre_cast_sig is None and btn_r.is_cast):
                still_cast_streak += 1
                reel_in_streak = 0
            time.sleep(0.025)

        # If button is still unmistakably CAST after releasing, the throw never landed -> retry!
        if still_cast_streak >= 8:
            if cast_mode == "auto" and not self._auto_prefer_mouse:
                self._auto_prefer_mouse = True
                self._set_status("CASTING", "Button still CAST — switching cast to Mouse")
            else:
                self._set_status("CASTING", "Button still CAST — retrying throw")
            return "retry"

        return "thrown"

    # ------------------------------------------------------------------
    # Main State Machine Loop
    # ------------------------------------------------------------------

    def _loop(self) -> None:
        phase = "CASTING"
        phase_start = time.monotonic()
        last_frame_t = time.monotonic()
        hook_streak = 0
        cast_in_wait_streak = 0
        missing_water_frames = 0
        missing_active_frames = 0
        retry_hook_sent = False
        wait_tick = 0
        was_unfocused = False
        consecutive_cast_retries = 0
        consecutive_bite_timeouts = 0

        # Post-catch & disconnect monitoring state
        expect_catch_card = False
        last_reel_duration = 0.0
        hud_missing_since: Optional[float] = None
        disconnect_alert_sent = False

        try:
            while not self._shutdown.is_set():
                btn_rect, bar_rect, cast_rect, card_rect = self._get_rects()
                (
                    cast_hold,
                    cast_target,
                    cast_mode,
                    post_catch_delay,
                    bite_timeout,
                    require_focus,
                    accent,
                ) = self._get_params()

                # --- PAUSED MODE ---
                if not self._running.is_set():
                    if self._space.is_down or self._mouse.is_down:
                        self._release_all_inputs()
                    self._set_status("PAUSED", "Press F8 (or Start) to run AFK fishing.")
                    phase = "CASTING"
                    hook_streak = 0
                    cast_in_wait_streak = 0
                    missing_water_frames = 0
                    missing_active_frames = 0
                    was_unfocused = False
                    consecutive_cast_retries = 0
                    consecutive_bite_timeouts = 0
                    expect_catch_card = False
                    hud_missing_since = None
                    disconnect_alert_sent = False

                    self._refresh_all_previews(
                        btn_rect, bar_rect, cast_rect, cast_target, accent, min_interval=0.075
                    )
                    time.sleep(0.025)
                    continue

                if not btn_rect or not bar_rect:
                    self.stop()
                    self._set_status("PAUSED", "Regions missing. Re-calibrate first.")
                    continue

                # Check hourly summary timer whenever active
                self.telemetry.tick_hourly_check()

                # --- ROBLOX FOCUS SAFETY GUARD ---
                if require_focus and not is_roblox_focused():
                    if self._space.is_down or self._mouse.is_down:
                        self._release_all_inputs()
                    was_unfocused = True
                    hud_missing_since = None
                    self._set_status("WAIT_FOCUS", "Paused safely — click back into Roblox.")
                    self._refresh_all_previews(
                        btn_rect, bar_rect, cast_rect, cast_target, accent, min_interval=0.10
                    )
                    time.sleep(0.06)
                    continue

                if was_unfocused:
                    was_unfocused = False
                    self._set_status("WAIT_FOCUS", "Roblox focused — resuming...")
                    if not self._sleep_with_preview(
                        0.32, require_focus, btn_rect, bar_rect, cast_rect, cast_target, accent
                    ):
                        continue

                # --- ACTIVE STATE MACHINE ---
                if phase == "CASTING":
                    bar_bgr = self._bar_cap.grab(bar_rect)
                    bar_r = analyze_fishing_bar(bar_bgr, self._tracker)
                    btn_bgr = self._btn_cap.grab(btn_rect)
                    btn_r = analyze_action_button(
                        btn_bgr, bar_active=bar_r.panel_active, tracker=self._btn_tracker
                    )
                    self._refresh_all_previews(
                        btn_rect,
                        bar_rect,
                        cast_rect,
                        cast_target,
                        accent,
                        btn_pair=(btn_bgr, btn_r),
                        bar_pair=(bar_bgr, bar_r),
                        force=True,
                    )

                    # Disconnect / missing-HUD monitor
                    if btn_r.label == "NONE" and not bar_r.panel_active:
                        now = time.monotonic()
                        if hud_missing_since is None:
                            hud_missing_since = now
                        elif not disconnect_alert_sent and (now - hud_missing_since) >= 90.0:
                            disconnect_alert_sent = True
                            win_r = get_foreground_window_rect()
                            shot = self._card_cap.grab(win_r) if win_r else None
                            self.telemetry.record_disconnect_alert(shot, now - hud_missing_since)
                    else:
                        hud_missing_since = None
                        disconnect_alert_sent = False

                    if bar_r.can_enter_reeling:
                        self._tracker.reset()
                        self._controller.reset()
                        missing_water_frames = 0
                        missing_active_frames = 0
                        last_frame_t = time.monotonic()
                        phase = "REELING"
                        phase_start = time.monotonic()
                        continue

                    if btn_r.is_hook:
                        phase = "HOOKING"
                        phase_start = time.monotonic()
                        continue

                    if btn_r.is_reel_in:
                        # Confirm REEL_IN across 2 frames before skipping cast
                        time.sleep(0.03)
                        btn_r2 = analyze_action_button(
                            self._btn_cap.grab(btn_rect),
                            bar_active=False,
                            tracker=self._btn_tracker,
                        )
                        if btn_r2.is_reel_in:
                            hook_streak = 0
                            cast_in_wait_streak = 0
                            wait_tick = 0
                            phase = "WAITING_BITE"
                            phase_start = time.monotonic()
                            continue

                    if not btn_r.is_cast:
                        self._set_status("CASTING", f"Waiting for CAST button (saw {btn_r.label})...")
                        if not self._sleep_with_preview(
                            0.10, require_focus, btn_rect, bar_rect, cast_rect, cast_target, accent
                        ):
                            continue
                        continue

                    result = self._perform_cast(
                        btn_rect=btn_rect,
                        bar_rect=bar_rect,
                        cast_rect=cast_rect,
                        cast_hold=cast_hold,
                        cast_target=cast_target,
                        cast_mode=cast_mode,
                        require_focus=require_focus,
                        accent=accent,
                    )
                    if result == "interrupted":
                        continue
                    if result == "retry":
                        consecutive_cast_retries += 1
                        wait_s = 0.40 if consecutive_cast_retries <= 2 else 0.85
                        if not self._sleep_with_preview(
                            wait_s, require_focus, btn_rect, bar_rect, cast_rect, cast_target, accent
                        ):
                            continue
                        phase_start = time.monotonic()
                        continue

                    consecutive_cast_retries = 0
                    with self._snap_lock:
                        self._casts += 1
                    self.telemetry.record_cast()

                    hook_streak = 0
                    cast_in_wait_streak = 0
                    wait_tick = 0
                    phase = "WAITING_BITE"
                    phase_start = time.monotonic()

                elif phase == "WAITING_BITE":
                    t0 = time.monotonic()
                    btn_bgr = self._btn_cap.grab(btn_rect)
                    btn_r = analyze_action_button(btn_bgr, bar_active=False, tracker=self._btn_tracker)

                    bar_bgr = None
                    bar_r = None
                    wait_tick += 1
                    if wait_tick % 4 == 0:
                        bar_bgr = self._bar_cap.grab(bar_rect)
                        bar_r = analyze_fishing_bar(bar_bgr, self._tracker)

                    self._refresh_all_previews(
                        btn_rect,
                        bar_rect,
                        cast_rect,
                        cast_target,
                        accent,
                        btn_pair=(btn_bgr, btn_r),
                        bar_pair=(bar_bgr, bar_r) if bar_r is not None else None,
                    )

                    if btn_r.label != "NONE":
                        hud_missing_since = None
                        disconnect_alert_sent = False

                    if bar_r is not None and bar_r.can_enter_reeling:
                        self._tracker.reset()
                        self._controller.reset()
                        missing_water_frames = 0
                        missing_active_frames = 0
                        last_frame_t = time.monotonic()
                        phase = "REELING"
                        phase_start = time.monotonic()
                        continue

                    if btn_r.is_hook:
                        hook_streak += 1
                        cast_in_wait_streak = 0
                        if hook_streak >= 2:
                            phase = "HOOKING"
                            phase_start = time.monotonic()
                            continue
                    else:
                        hook_streak = 0

                    elapsed = time.monotonic() - phase_start
                    if btn_r.is_cast and elapsed >= 0.70:
                        cast_in_wait_streak += 1
                        if cast_in_wait_streak >= 10:
                            self._set_status("CASTING", "Button shows CAST — casting again")
                            phase = "CASTING"
                            phase_start = time.monotonic()
                            continue
                    else:
                        cast_in_wait_streak = 0

                    self._set_status(
                        "WAITING_BITE",
                        f"Waiting for HOOK! ({elapsed:.1f}s / {bite_timeout:.0f}s) • btn={btn_r.label}",
                    )

                    if elapsed >= bite_timeout:
                        consecutive_bite_timeouts += 1
                        if consecutive_bite_timeouts >= 2:
                            # Self-heal if Roblox language or button scaling changed mid-session
                            self._btn_tracker.reset()
                            consecutive_bite_timeouts = 0
                        self._set_status("CASTING", "Bite timeout — resetting line...")
                        if btn_r.is_reel_in:
                            cx, cy, park_xy = self._button_center_and_park(btn_rect)
                            if (cast_mode == "mouse") or (cast_mode == "auto" and self._auto_prefer_mouse):
                                self._mouse.click_at(cx, cy, hold_sec=0.07, park_xy=park_xy)
                            else:
                                self._space.tap(0.08)
                            self._sleep_with_preview(
                                0.85, require_focus, btn_rect, bar_rect, cast_rect, cast_target, accent
                            )
                        phase = "CASTING"
                        phase_start = time.monotonic()
                        continue

                    sleep_s = 0.016 - (time.monotonic() - t0)
                    if sleep_s > 0:
                        time.sleep(sleep_s)

                elif phase == "HOOKING":
                    consecutive_bite_timeouts = 0
                    self._set_status("HOOKING", "HOOK! Pressing to hook fish")
                    use_mouse_hook = (cast_mode == "mouse") or (cast_mode == "auto" and self._auto_prefer_mouse)
                    if use_mouse_hook:
                        cx, cy, park_xy = self._button_center_and_park(btn_rect)
                        self._mouse.click_at(cx, cy, hold_sec=0.07, park_xy=park_xy)
                    else:
                        self._space.press()
                        ok = self._sleep_with_preview(
                            0.07, require_focus, btn_rect, bar_rect, cast_rect, cast_target, accent
                        )
                        self._space.release()
                        if not ok:
                            continue
                    with self._snap_lock:
                        self._hooks += 1
                    self.telemetry.record_hook()
                    retry_hook_sent = False
                    cast_in_wait_streak = 0
                    phase = "WAIT_MINIGAME"
                    phase_start = time.monotonic()

                elif phase == "WAIT_MINIGAME":
                    t0 = time.monotonic()
                    bar_bgr = self._bar_cap.grab(bar_rect)
                    bar_r = analyze_fishing_bar(bar_bgr, self._tracker)
                    btn_bgr = self._btn_cap.grab(btn_rect)
                    btn_r = analyze_action_button(
                        btn_bgr, bar_active=bar_r.panel_active, tracker=self._btn_tracker
                    )

                    self._refresh_all_previews(
                        btn_rect,
                        bar_rect,
                        cast_rect,
                        cast_target,
                        accent,
                        btn_pair=(btn_bgr, btn_r),
                        bar_pair=(bar_bgr, bar_r),
                    )

                    if bar_r.can_enter_reeling:
                        self._tracker.reset()
                        self._controller.reset()
                        missing_water_frames = 0
                        missing_active_frames = 0
                        last_frame_t = time.monotonic()
                        phase = "REELING"
                        phase_start = time.monotonic()
                        continue

                    elapsed = time.monotonic() - phase_start
                    self._set_status("WAIT_MINIGAME", f"Hooked — waiting for FISH ON! ({elapsed:.2f}s)")

                    if not retry_hook_sent and elapsed >= 0.30 and btn_r.is_hook:
                        retry_hook_sent = True
                        if cast_mode == "space":
                            self._space.tap(0.07)
                        else:
                            cx, cy, park_xy = self._button_center_and_park(btn_rect)
                            self._mouse.click_at(cx, cy, hold_sec=0.07, park_xy=park_xy)

                    if elapsed >= 0.65 and btn_r.is_cast:
                        cast_in_wait_streak += 1
                        if cast_in_wait_streak >= 6:
                            phase = "CASTING"
                            phase_start = time.monotonic()
                            continue
                    else:
                        cast_in_wait_streak = 0

                    if elapsed >= 2.5:
                        expect_catch_card = False
                        phase = "POST_CATCH"
                        phase_start = time.monotonic()
                        continue

                    sleep_s = 0.014 - (time.monotonic() - t0)
                    if sleep_s > 0:
                        time.sleep(sleep_s)

                elif phase == "REELING":
                    consecutive_bite_timeouts = 0
                    t0 = time.monotonic()
                    dt = max(0.003, t0 - last_frame_t)
                    last_frame_t = t0

                    bar_bgr = self._bar_cap.grab(bar_rect)
                    bar_r = analyze_fishing_bar(bar_bgr, self._tracker)

                    if not bar_r.is_visible:
                        missing_water_frames += 1
                        missing_active_frames += 1
                        self._space.release()
                    elif not bar_r.panel_active:
                        missing_water_frames = 0
                        missing_active_frames += 1
                        self._space.release()
                    else:
                        missing_water_frames = 0
                        missing_active_frames = 0
                        hud_missing_since = None
                        disconnect_alert_sent = False
                        should_hold = self._controller.update(bar_r.bar_center, bar_r.fish_y, dt)
                        self._space.set_pressed(should_hold)

                        inst_fps = 1.0 / dt
                        with self._snap_lock:
                            self._fps = 0.85 * self._fps + 0.15 * inst_fps if self._fps > 0 else inst_fps

                        action = "HOLD ▲" if should_hold else "DROP ▼"
                        f_str = f"{bar_r.fish_y:.2f}" if bar_r.fish_y is not None else "--"
                        b_str = f"{bar_r.bar_center:.2f}" if bar_r.bar_center is not None else "--"
                        self._set_status("REELING", f"{action}  |  fish {f_str}  bar {b_str}")

                    self._refresh_all_previews(
                        btn_rect,
                        bar_rect,
                        cast_rect,
                        cast_target,
                        accent,
                        bar_pair=(bar_bgr, bar_r),
                        min_interval=0.085,
                    )

                    if missing_water_frames >= 10 or missing_active_frames >= 24:
                        self._release_all_inputs()
                        last_reel_duration = max(0.2, time.monotonic() - phase_start)
                        expect_catch_card = True
                        phase = "POST_CATCH"
                        phase_start = time.monotonic()
                        continue

                    if (time.monotonic() - phase_start) >= 90.0:
                        self._release_all_inputs()
                        expect_catch_card = False
                        phase = "POST_CATCH"
                        phase_start = time.monotonic()
                        continue

                    sleep_s = 0.010 - (time.monotonic() - t0)
                    if sleep_s > 0:
                        time.sleep(sleep_s)

                elif phase == "POST_CATCH":
                    self._release_all_inputs()
                    wait_total = max(post_catch_delay, 1.8 if expect_catch_card else post_catch_delay)
                    end_t = phase_start + wait_total
                    card_captured = False
                    card_streak = 0
                    interrupted = False

                    while time.monotonic() < end_t:
                        if not self._can_act(require_focus):
                            interrupted = True
                            break

                        self._refresh_all_previews(btn_rect, bar_rect, cast_rect, cast_target, accent)

                        if expect_catch_card and not card_captured:
                            scan_rect = self._resolve_catch_card_rect(card_rect)
                            if scan_rect is not None:
                                raw_card = self._card_cap.grab(scan_rect)
                                card_r = analyze_catch_card(raw_card)
                                if card_r.is_visible:
                                    card_streak += 1
                                    if card_streak >= 2:
                                        # Let pop-in scale animation finish so card & rarity pill are full-size
                                        if not self._sleep_with_preview(
                                            0.35, require_focus, btn_rect, bar_rect, cast_rect, cast_target, accent
                                        ):
                                            interrupted = True
                                            break
                                        sharp_raw = self._card_cap.grab(scan_rect)
                                        sharp_r = analyze_catch_card(sharp_raw)
                                        final = sharp_r if sharp_r.is_visible else card_r
                                        with self._snap_lock:
                                            self._catches += 1
                                        self.telemetry.record_catch(
                                            card_bgr=final.cropped_bgr,
                                            rarity=final.rarity,
                                            embed_color=final.embed_color,
                                            reel_sec=last_reel_duration,
                                        )
                                        card_captured = True
                                        self._set_status(
                                            "POST_CATCH",
                                            f"Caught ({final.rarity})! Logging & preparing next cast...",
                                        )
                                else:
                                    card_streak = 0

                        if not card_captured:
                            rem = max(0.0, end_t - time.monotonic())
                            self._set_status("POST_CATCH", f"Checking catch card... ({rem:.1f}s)")

                        time.sleep(0.055)

                    if interrupted:
                        continue

                    if expect_catch_card and not card_captured:
                        with self._snap_lock:
                            self._misses += 1
                        self.telemetry.record_miss(last_reel_duration)

                    expect_catch_card = False
                    phase = "CASTING"
                    phase_start = time.monotonic()
        finally:
            self._release_all_inputs()
