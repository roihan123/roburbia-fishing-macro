"""Computer-vision detectors for the Roblox fishing minigame and a
high-speed (100 Hz) PD predictive controller for fast-moving fish.

Detects all 4 circular Action Button states:
  - CAST    : teal-green circle, short centered text ("CAST")
  - REEL_IN : teal-green circle, wide text ("REEL IN" fills left outer strip)
  - HOOK    : bright coral-orange circle ("HOOK!")
  - REEL    : teal-green circle while FISH ON! bar is active
  - NONE    : button absent / covered by popup

Also detects:
  - Horizontal Cast Power Bar (green -> yellow -> orange fill 0..1)
  - Vertical FISH ON! water bar, lime-green catch bar (immune to seaweed & wooden
    frame), and fast/motion-blurred dark fish silhouette + white bubble fallback.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Optional, Tuple

import cv2
import numpy as np


# ---------------------------------------------------------------------------
# Action Button Detector (CAST / REEL_IN / HOOK / REEL / NONE)
# ---------------------------------------------------------------------------

@dataclass
class ButtonReading:
    label: str           # "CAST" | "REEL_IN" | "HOOK" | "REEL" | "NONE"
    is_hook: bool
    is_green: bool
    is_cast: bool
    is_reel_in: bool
    orange_ratio: float
    green_ratio: float
    letter_count: int = 0
    word_aspect: float = 0.0


def analyze_action_button(bgr: np.ndarray, bar_active: bool = False) -> ButtonReading:
    """Classify the circular action button into HOOK, REEL, REEL_IN, CAST, or NONE.

    Uses crop-invariant connected-component letter count & word aspect ratio so
    CAST (4 letters, aspect ~3.5) vs REEL IN (6 letters, aspect ~4.9) stays exact
    whether the user boxed the button loosely or tightly inside the green circle.
    """
    if bgr is None or bgr.size == 0 or bgr.shape[0] < 16 or bgr.shape[1] < 16:
        return ButtonReading("NONE", False, False, False, False, 0.0, 0.0, 0, 0.0)

    hsv = cv2.cvtColor(bgr, cv2.COLOR_BGR2HSV)
    H, S, V = hsv[:, :, 0], hsv[:, :, 1], hsv[:, :, 2]

    # Bright coral-orange HOOK! button (tolerant of hover brightness shift)
    orange_mask = (S >= 95) & (V >= 130) & ((H <= 20) | (H >= 163))
    # Teal-green CAST / REEL IN / REEL button (tolerant of hover/press darkening)
    green_mask = (H >= 60) & (H <= 96) & (S >= 75) & (V >= 70)

    orange_ratio = float(np.mean(orange_mask))
    green_ratio = float(np.mean(green_mask))

    is_hook = orange_ratio >= 0.11 and orange_ratio > (green_ratio * 1.4)
    if is_hook:
        return ButtonReading("HOOK", True, False, False, False, orange_ratio, green_ratio, 0, 0.0)

    is_green = green_ratio >= 0.11
    if not is_green:
        return ButtonReading("NONE", False, False, False, False, orange_ratio, green_ratio, 0, 0.0)

    if bar_active:
        return ButtonReading("REEL", False, True, False, False, orange_ratio, green_ratio, 0, 0.0)

    # Crop-invariant letter analysis in the upper ~74% of the button
    rh, rw = bgr.shape[:2]
    upper = hsv[: max(14, int(rh * 0.74)), :]
    white = ((upper[:, :, 1] < 58) & (upper[:, :, 2] > 200)).astype(np.uint8) * 255
    num, _labels, stats, _centroids = cv2.connectedComponentsWithStats(white)

    letters: list[Tuple[int, int, int, int, int]] = []
    min_h = max(7, int(rh * 0.11))
    max_h = max(min_h + 6, int(rh * 0.44))
    max_w = max(8, int(rw * 0.30))
    for idx in range(1, num):
        lx, ly, lw, lh, area = (int(stats[idx, c]) for c in range(5))
        if area < 14:
            continue
        # Ignore outer white circular rim touching the top/bottom crop border
        if ly <= 1 or (ly + lh) >= upper.shape[0] - 1:
            continue
        if lh < min_h or lh > max_h or lw > max_w:
            continue
        letters.append((lx, ly, lw, lh, area))

    n_letters = 0
    word_aspect = 0.0
    if letters:
        # Pick the horizontal word line with the tallest letters (ignores small "Space" pill text!)
        tallest_h = max(b[3] for b in letters)
        main_candidates = [b for b in letters if b[3] >= tallest_h * 0.72]
        ys_c = [b[1] + b[3] * 0.5 for b in main_candidates]
        med_y = float(np.median(ys_c))
        line = [b for b in main_candidates if abs((b[1] + b[3] * 0.5) - med_y) <= max(6.0, tallest_h * 0.65)]
        if line:
            lx1 = min(b[0] for b in line)
            lx2 = max(b[0] + b[2] for b in line)
            ly1 = min(b[1] for b in line)
            ly2 = max(b[1] + b[3] for b in line)
            n_letters = len(line)
            word_aspect = (lx2 - lx1) / float(max(1, ly2 - ly1))

    # CAST: 4 letters, aspect ~3.50 | REEL IN: 6 letters, aspect ~4.88 | BUSY: "..." (0-1 letters)
    if n_letters >= 5 or word_aspect >= 4.15:
        return ButtonReading("REEL_IN", False, True, False, True, orange_ratio, green_ratio, n_letters, word_aspect)
    if n_letters >= 2 and word_aspect >= 1.60:
        return ButtonReading("CAST", False, True, True, False, orange_ratio, green_ratio, n_letters, word_aspect)
    return ButtonReading("BUSY", False, True, False, False, orange_ratio, green_ratio, n_letters, word_aspect)


# ---------------------------------------------------------------------------
# Cast Power Bar Detector (horizontal green -> yellow -> orange meter)
# ---------------------------------------------------------------------------

@dataclass
class CastBarReading:
    is_visible: bool
    fill_ratio: float  # 0.0 (empty) .. 1.0 (max orange power)
    slot_box: Optional[Tuple[int, int, int, int]] = None


def analyze_cast_bar(bgr: np.ndarray) -> CastBarReading:
    """Detect the horizontal green->yellow->orange Cast Power Bar and measure its fill (0..1)."""
    if bgr is None or bgr.size == 0 or bgr.shape[0] < 8 or bgr.shape[1] < 24:
        return CastBarReading(False, 0.0, None)

    hsv = cv2.cvtColor(bgr, cv2.COLOR_BGR2HSV)
    H, S, V = hsv[:, :, 0], hsv[:, :, 1], hsv[:, :, 2]

    filled_gy = (H >= 25) & (H <= 72) & (S >= 100) & (V >= 170)
    filled_or = (H >= 7) & (H < 25) & (S >= 155) & (V >= 175)
    filled = filled_gy | filled_or

    trough = (H >= 8) & (H <= 22) & (S >= 130) & (V >= 100) & (V <= 168)
    green_start = (H >= 32) & (H <= 72) & (S >= 100) & (V >= 165)

    slot = filled | trough
    row_cov = slot.mean(axis=1)
    rows = np.where(row_cov >= 0.38)[0]
    if rows.size < 4:
        return CastBarReading(False, 0.0, None)

    best_r = (0, -1)
    s = int(rows[0])
    e = s
    for r in rows[1:]:
        ri = int(r)
        if ri <= e + 2:
            e = ri
        else:
            if (e - s) > (best_r[1] - best_r[0]):
                best_r = (s, e)
            s = e = ri
    if (e - s) > (best_r[1] - best_r[0]):
        best_r = (s, e)
    y1, y2 = best_r[0], best_r[1] + 1
    if (y2 - y1) < 4:
        return CastBarReading(False, 0.0, None)

    col_cov = slot[y1:y2, :].mean(axis=0)
    cols = np.where(col_cov >= 0.42)[0]
    if cols.size < 18:
        return CastBarReading(False, 0.0, None)
    best_c = (0, -1)
    s = int(cols[0])
    e = s
    for c in cols[1:]:
        ci = int(c)
        if ci <= e + 3:
            e = ci
        else:
            if (e - s) > (best_c[1] - best_c[0]):
                best_c = (s, e)
            s = e = ci
    if (e - s) > (best_c[1] - best_c[0]):
        best_c = (s, e)
    x1, x2 = best_c[0], best_c[1] + 1
    slot_w = x2 - x1
    if slot_w < 20:
        return CastBarReading(False, 0.0, None)

    left_w = max(6, int(slot_w * 0.22))
    left_green = float(green_start[y1:y2, x1 : x1 + left_w].mean())
    if left_green < 0.15:
        return CastBarReading(False, 0.0, None)

    col_filled = filled[y1:y2, x1:x2].mean(axis=0) >= 0.38
    first_idx: Optional[int] = None
    for i in range(min(slot_w, max(6, int(slot_w * 0.18)))):
        if col_filled[i]:
            first_idx = i
            break
    if first_idx is None:
        return CastBarReading(False, 0.0, None)

    last_filled = first_idx
    gap = 0
    for i in range(first_idx, slot_w):
        if col_filled[i]:
            last_filled = i
            gap = 0
        else:
            gap += 1
            if gap > 3:
                break

    fill_ratio = float(np.clip((last_filled + 1) / float(slot_w), 0.0, 1.0))
    return CastBarReading(True, fill_ratio, (x1, y1, x2, y2))


# ---------------------------------------------------------------------------
# Reeling Bar Detector (FISH ON! water column, catch bar, and fast fish)
# ---------------------------------------------------------------------------

@dataclass
class BarReading:
    is_visible: bool
    water_ratio: float
    fish_detected: bool
    bar_detected: bool
    fish_y_px: Optional[float] = None
    bar_top_px: Optional[float] = None
    bar_bottom_px: Optional[float] = None
    bar_center_px: Optional[float] = None
    fish_y: Optional[float] = None
    bar_center: Optional[float] = None
    bar_height: Optional[float] = None

    @property
    def panel_active(self) -> bool:
        """True only when the water column AND a catch bar (green or amber) are present.

        Prevents daytime blue ocean + dark pier railing shadows from falsely keeping
        REELING active or overriding CAST to REEL.
        """
        return self.is_visible and self.bar_detected

    @property
    def can_enter_reeling(self) -> bool:
        """Strict check for entering REELING: requires the water column AND catch bar."""
        return self.is_visible and self.bar_detected


class BarTrackerState:
    """Tracks catch-bar geometry and fish continuity across frames."""

    def __init__(self) -> None:
        self.reset()

    def reset(self) -> None:
        self.est_bar_height_px: Optional[float] = None
        self.prev_bar_top_px: Optional[float] = None
        self.prev_bar_bottom_px: Optional[float] = None
        self.prev_bar_center_px: Optional[float] = None
        self.prev_fish_y_px: Optional[float] = None


def _best_1d_blob(
    counts: np.ndarray,
    min_row_count: int,
    max_gap: int = 2,
    prefer_y: Optional[float] = None,
) -> Optional[Tuple[int, int, float, float]]:
    """Find the strongest contiguous 1D vertical segment where counts >= min_row_count.

    Returns (start_row, end_row, weighted_center, total_mass) or None.
    Uses mild continuity preference near `prefer_y` only to break close ties.
    """
    rows = np.where(counts >= min_row_count)[0]
    if rows.size == 0:
        return None

    segments: list[Tuple[int, int, float, float]] = []
    seg_start = int(rows[0])
    seg_end = int(rows[0])
    for r in rows[1:]:
        ri = int(r)
        if ri - seg_end <= max_gap + 1:
            seg_end = ri
        else:
            seg_rows = np.arange(seg_start, seg_end + 1)
            seg_w = counts[seg_rows].astype(np.float64)
            mass = float(seg_w.sum())
            center = float(np.average(seg_rows, weights=seg_w))
            segments.append((seg_start, seg_end, center, mass))
            seg_start = seg_end = ri

    seg_rows = np.arange(seg_start, seg_end + 1)
    seg_w = counts[seg_rows].astype(np.float64)
    mass = float(seg_w.sum())
    center = float(np.average(seg_rows, weights=seg_w))
    segments.append((seg_start, seg_end, center, mass))

    if len(segments) == 1 or prefer_y is None:
        return max(segments, key=lambda s: s[3])

    h_scale = float(max(1, counts.size))
    # Prefer large mass; break near-ties toward the previous fish position
    return max(
        segments,
        key=lambda s: s[3] * (1.0 + 0.25 * max(0.0, 1.0 - abs(s[2] - prefer_y) / (0.35 * h_scale))),
    )


def _extract_water_interior(hsv: np.ndarray) -> Optional[Tuple[int, int, int, int, float]]:
    """Auto-trim surrounding wooden frame pixels to lock tightly onto the blue water track."""
    h, w = hsv.shape[:2]
    H, S, V = hsv[:, :, 0], hsv[:, :, 1], hsv[:, :, 2]

    # Vibrant cyan-blue FISH ON! water column (rejects muted gray-blue daytime ocean/fog)
    water_mask = (H >= 84) & (H <= 116) & (
        ((S >= 72) & (V >= 130)) | ((S >= 48) & (V >= 200))
    )
    lime_mask = (H >= 42) & (H <= 75) & (S >= 80) & (V >= 165)
    track_mask = water_mask | lime_mask

    col_water = water_mask.mean(axis=0)
    water_cols = np.where(col_water >= 0.30)[0]
    if water_cols.size < max(10, int(w * 0.16)):
        return None

    best_x1, best_x2 = int(water_cols[0]), int(water_cols[0])
    cur_x1, cur_x2 = best_x1, best_x1
    for c in water_cols[1:]:
        ci = int(c)
        if ci <= cur_x2 + 2:
            cur_x2 = ci
        else:
            if (cur_x2 - cur_x1) > (best_x2 - best_x1):
                best_x1, best_x2 = cur_x1, cur_x2
            cur_x1 = cur_x2 = ci
    if (cur_x2 - cur_x1) > (best_x2 - best_x1):
        best_x1, best_x2 = cur_x1, cur_x2

    if (best_x2 - best_x1 + 1) < 12:
        return None

    sub_track = track_mask[:, best_x1 : best_x2 + 1]
    row_cov = sub_track.mean(axis=1)
    track_rows = np.where(row_cov >= 0.30)[0]
    if track_rows.size < max(30, int(h * 0.30)):
        return None

    y1 = int(track_rows[0])
    y2 = int(track_rows[-1]) + 1
    x1 = best_x1
    x2 = best_x2 + 1

    # Inner water interior must be vertically tall (real water track aspect h/w >= 2.2)
    inner_w = x2 - x1
    inner_h = y2 - y1
    if inner_h < max(36, int(inner_w * 1.8)):
        return None

    inner_water_ratio = float(water_mask[y1:y2, x1:x2].mean())
    if inner_water_ratio < 0.32:
        return None
    return x1, y1, x2, y2, inner_water_ratio


def analyze_fishing_bar(
    bgr: np.ndarray,
    tracker: Optional[BarTrackerState] = None,
) -> BarReading:
    """Analyze the FISH ON! water column for visibility, catch bar, and fast fish."""
    if bgr is None or bgr.size == 0 or bgr.shape[0] < 20 or bgr.shape[1] < 10:
        return BarReading(False, 0.0, False, False)

    full_hsv = cv2.cvtColor(bgr, cv2.COLOR_BGR2HSV)
    interior = _extract_water_interior(full_hsv)
    if interior is None:
        return BarReading(False, 0.0, False, False)

    x1, y1, x2, y2, water_ratio = interior
    hsv = full_hsv[y1:y2, x1:x2]
    h, w = hsv.shape[:2]
    H, S, V = hsv[:, :, 0], hsv[:, :, 1], hsv[:, :, 2]

    prev_fy = tracker.prev_fish_y_px if tracker is not None else None

    # 1. Detect Fish silhouette — multi-tier so fast/motion-blurred fish stay locked!
    # Center 68% width excludes the catch bar's dark outer vertical rails.
    pad = max(3, int(w * 0.16))
    inner_v = V[:, pad : max(pad + 1, w - pad)]
    inner_s = S[:, pad : max(pad + 1, w - pad)]

    fish_y_rel: Optional[float] = None

    # Tier 1: Crisp dark fish silhouette (V < 88)
    dark_counts = (inner_v < 88).sum(axis=1)
    blob = _best_1d_blob(dark_counts, min_row_count=2, max_gap=2, prefer_y=prev_fy)
    if blob is not None:
        f_start, f_end, f_center, mass = blob
        if (f_end - f_start + 1) >= 3 or mass >= 7.0:
            fish_y_rel = f_center

    # Tier 2: Motion-blurred / bright-background fast fish (local brightness drop >= 55)
    if fish_y_rel is None:
        row_p80 = np.percentile(inner_v, 80, axis=1, keepdims=True)
        blur_dark = (inner_v < 118) & ((row_p80 - inner_v) >= 52)
        blur_counts = blur_dark.sum(axis=1)
        b_blob = _best_1d_blob(blur_counts, min_row_count=2, max_gap=3, prefer_y=prev_fy)
        if b_blob is not None and ((b_blob[1] - b_blob[0] + 1) >= 3 or b_blob[3] >= 8.0):
            fish_y_rel = b_blob[2]

    # Tier 3: Bright white circular bubble ring around fish (fallback if silhouette is occluded/colored)
    if fish_y_rel is None:
        white_mask = (inner_s < 40) & (inner_v > 232)
        white_counts = white_mask.sum(axis=1)
        white_counts[: max(1, int(h * 0.05))] = 0
        w_blob = _best_1d_blob(
            white_counts,
            min_row_count=max(3, int(inner_v.shape[1] * 0.14)),
            max_gap=4,
            prefer_y=prev_fy,
        )
        if w_blob is not None and (w_blob[1] - w_blob[0]) >= 5:
            fish_y_rel = w_blob[2]

    # 2. Detect Catch Bar caps inside the water interior:
    #    - Lime-green when fish is inside the bar (H 42..75, S>=80, V>=168)
    #    - Amber-orange when fish leaves the bar (real in-game HSV: H 15..20, S 100..165, V 165..235)
    min_cap_width = max(4, int(w * 0.22))
    lime_bar_mask = (H >= 42) & (H <= 75) & (S >= 80) & (V >= 168)
    bar_row_counts = lime_bar_mask.sum(axis=1)
    cap_rows = np.where(bar_row_counts >= min_cap_width)[0]

    # Secondary: amber-orange catch bar when fish jumps outside the bar
    if cap_rows.size < 2:
        amber_bar_mask = (S >= 120) & (V >= 175) & (((H >= 10) & (H <= 32)) | (H >= 148))
        # Ignore outer 4px top/bottom rows so any residual wooden bezel pixel cannot trigger
        amber_bar_mask[:4, :] = False
        amber_bar_mask[-4:, :] = False
        bar_row_counts = amber_bar_mask.sum(axis=1)
        cap_rows = np.where(bar_row_counts >= min_cap_width)[0]

    if cap_rows.size >= 2:
        keep = []
        for idx in range(cap_rows.size):
            r = cap_rows[idx]
            has_prev = idx > 0 and (r - cap_rows[idx - 1]) <= 3
            has_next = idx + 1 < cap_rows.size and (cap_rows[idx + 1] - r) <= 3
            if has_prev or has_next:
                keep.append(r)
        if keep:
            cap_rows = np.array(keep, dtype=np.int32)

    bar_top_rel: Optional[float] = None
    bar_bottom_rel: Optional[float] = None
    bar_center_rel: Optional[float] = None

    if cap_rows.size >= 2:
        raw_top = float(cap_rows[0])
        raw_bottom = float(cap_rows[-1])
        span = raw_bottom - raw_top
        est_h = tracker.est_bar_height_px if tracker is not None else None

        if est_h is not None and span < est_h * 0.55:
            mid_cap = 0.5 * (raw_top + raw_bottom)
            prev_top = tracker.prev_bar_top_px if tracker is not None else None
            prev_bot = tracker.prev_bar_bottom_px if tracker is not None else None
            if prev_top is not None and prev_bot is not None:
                if abs(raw_top - prev_top) <= abs(raw_bottom - prev_bot):
                    bar_top_rel = raw_top
                    bar_bottom_rel = min(float(h - 1), raw_top + est_h)
                else:
                    bar_bottom_rel = raw_bottom
                    bar_top_rel = max(0.0, raw_bottom - est_h)
            else:
                bar_top_rel = max(0.0, mid_cap - est_h * 0.5)
                bar_bottom_rel = min(float(h - 1), mid_cap + est_h * 0.5)
        elif span >= max(16.0, h * 0.10) and span <= h * 0.72:
            bar_top_rel = raw_top
            bar_bottom_rel = raw_bottom
            if tracker is not None:
                if tracker.est_bar_height_px is None:
                    tracker.est_bar_height_px = span
                else:
                    tracker.est_bar_height_px = 0.85 * tracker.est_bar_height_px + 0.15 * span
        else:
            bar_top_rel = raw_top
            bar_bottom_rel = raw_bottom

        bar_center_rel = 0.5 * (bar_top_rel + bar_bottom_rel)

    if tracker is not None:
        if bar_center_rel is not None:
            tracker.prev_bar_top_px = bar_top_rel
            tracker.prev_bar_bottom_px = bar_bottom_rel
            tracker.prev_bar_center_px = bar_center_rel
        if fish_y_rel is not None:
            tracker.prev_fish_y_px = fish_y_rel

    bar_height_norm: Optional[float] = None
    if bar_top_rel is not None and bar_bottom_rel is not None:
        bar_height_norm = (bar_bottom_rel - bar_top_rel) / float(h)

    return BarReading(
        is_visible=True,
        water_ratio=water_ratio,
        fish_detected=fish_y_rel is not None,
        bar_detected=bar_center_rel is not None,
        fish_y_px=(y1 + fish_y_rel) if fish_y_rel is not None else None,
        bar_top_px=(y1 + bar_top_rel) if bar_top_rel is not None else None,
        bar_bottom_px=(y1 + bar_bottom_rel) if bar_bottom_rel is not None else None,
        bar_center_px=(y1 + bar_center_rel) if bar_center_rel is not None else None,
        fish_y=(fish_y_rel / float(h)) if fish_y_rel is not None else None,
        bar_center=(bar_center_rel / float(h)) if bar_center_rel is not None else None,
        bar_height=bar_height_norm,
    )


# ---------------------------------------------------------------------------
# Fast-Response Predictive PD Controller (100 Hz tuned)
# ---------------------------------------------------------------------------

class ReelController:
    """Computes binary Spacebar hold/release decisions using fast velocity
    estimation + adaptive chase damping to track both calm and fast darting fish.
    """

    def __init__(
        self,
        kd_bar: float = 0.14,
        kd_fish: float = 0.07,
        gravity_bias: float = 0.012,
        hysteresis: float = 0.003,
    ) -> None:
        self.kd_bar = kd_bar
        self.kd_fish = kd_fish
        self.gravity_bias = gravity_bias
        self.hysteresis = hysteresis
        self.reset()

    def reset(self) -> None:
        self.bar_y: Optional[float] = None
        self.fish_y: Optional[float] = None
        self.bar_vy: float = 0.0
        self.fish_vy: float = 0.0
        self.last_hold: bool = False
        self.last_score: float = 0.0
        self._fish_miss_sec: float = 0.0
        self._bar_miss_sec: float = 0.0

    def update(
        self,
        bar_y: Optional[float],
        fish_y: Optional[float],
        dt: float,
    ) -> bool:
        dt = max(0.003, min(0.12, dt))
        # Snappy EMA time constants (18ms bar, 22ms fish) for fast-darting fish
        alpha_bar = 1.0 - float(np.exp(-dt / 0.018))
        alpha_fish = 1.0 - float(np.exp(-dt / 0.022))

        if bar_y is not None:
            if self.bar_y is not None:
                inst_vy = (bar_y - self.bar_y) / dt
                inst_vy = max(-6.5, min(6.5, inst_vy))
                self.bar_vy = (1.0 - alpha_bar) * self.bar_vy + alpha_bar * inst_vy
            self.bar_y = bar_y
            self._bar_miss_sec = 0.0
        else:
            self._bar_miss_sec += dt
            self.bar_vy *= 0.85

        if fish_y is not None:
            if self.fish_y is not None:
                inst_fvy = (fish_y - self.fish_y) / dt
                inst_fvy = max(-6.5, min(6.5, inst_fvy))
                self.fish_vy = (1.0 - alpha_fish) * self.fish_vy + alpha_fish * inst_fvy
            self.fish_y = fish_y
            self._fish_miss_sec = 0.0
        else:
            self._fish_miss_sec += dt
            self.fish_vy *= 0.80

        if self.bar_y is None or self.fish_y is None:
            self.last_score = 0.0
            return self.last_hold

        if self._bar_miss_sec > 0.30 or self._fish_miss_sec > 0.30:
            self.last_hold = False
            self.last_score = 0.0
            return False

        # Adaptive damping: slightly looser damping when chasing a far-away fast fish,
        # full damping when inside the target zone to avoid overshoot.
        err = abs(self.bar_y - self.fish_y)
        eff_kd = self.kd_bar * (0.80 if err > 0.14 else 1.0)

        pred_bar = self.bar_y + eff_kd * self.bar_vy
        pred_fish = self.fish_y + self.kd_fish * self.fish_vy
        score = (pred_bar - pred_fish) + self.gravity_bias

        # Clean top-pinning when fish camps near top
        if self.fish_y < 0.08 and self.bar_y < 0.16 and self.bar_vy > -0.25:
            score = max(score, 0.05)

        # Clean bottom-resting when fish camps near bottom (still brakes fast falls)
        if self.fish_y > 0.92 and self.bar_y > 0.86 and self.bar_vy < 0.25:
            score = min(score, -0.05)

        self.last_score = score
        if self.last_hold:
            if score < -self.hysteresis:
                self.last_hold = False
        else:
            if score > self.hysteresis:
                self.last_hold = True

        return self.last_hold


# ---------------------------------------------------------------------------
# Annotated Debug Preview Renderers (clean borderless monochrome + accent)
# ---------------------------------------------------------------------------

def _hex_to_bgr(hex_color: str) -> Tuple[int, int, int]:
    h = hex_color.lstrip("#")
    if len(h) != 6:
        return (246, 130, 59)  # default blue BGR
    r, g, b = int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16)
    return (b, g, r)


def render_debug_button(
    bgr: Optional[np.ndarray],
    reading: ButtonReading,
    accent_hex: str = "#3b82f6",
) -> np.ndarray:
    """Compact annotated RGB preview showing exact live button state (CAST/REEL IN/HOOK/REEL)."""
    if bgr is None or bgr.size == 0:
        canvas = np.full((96, 96, 3), 24, dtype=np.uint8)
        cv2.putText(canvas, "No ROI", (18, 52), cv2.FONT_HERSHEY_SIMPLEX, 0.45, (140, 140, 150), 1, cv2.LINE_AA)
        return canvas

    vis = cv2.resize(bgr, (96, 96), interpolation=cv2.INTER_AREA)
    accent_bgr = _hex_to_bgr(accent_hex)
    active = reading.label != "NONE"
    pill_col = accent_bgr if active else (140, 140, 150)

    display_map = {
        "HOOK": "HOOK!",
        "REEL_IN": "REEL IN",
        "CAST": "CAST",
        "REEL": "REEL",
        "BUSY": "...",
        "NONE": "NONE",
    }
    txt = display_map.get(reading.label, reading.label)
    cv2.rectangle(vis, (0, 74), (96, 96), (12, 12, 14), -1)
    cv2.putText(vis, txt, (8, 89), cv2.FONT_HERSHEY_SIMPLEX, 0.44, pill_col, 1, cv2.LINE_AA)
    return cv2.cvtColor(vis, cv2.COLOR_BGR2RGB)


def render_debug_bar(
    bgr: Optional[np.ndarray],
    reading: BarReading,
    holding_space: bool,
    accent_hex: str = "#3b82f6",
) -> np.ndarray:
    """Compact annotated RGB preview for the FISH ON! water bar ROI."""
    target_w, target_h = 84, 210
    if bgr is None or bgr.size == 0:
        canvas = np.full((target_h, target_w, 3), 24, dtype=np.uint8)
        cv2.putText(canvas, "No ROI", (14, target_h // 2), cv2.FONT_HERSHEY_SIMPLEX, 0.45, (140, 140, 150), 1, cv2.LINE_AA)
        return canvas

    orig_h = bgr.shape[0]
    vis = cv2.resize(bgr, (target_w, target_h), interpolation=cv2.INTER_AREA)
    scale_y = target_h / float(max(1, orig_h))
    accent_bgr = _hex_to_bgr(accent_hex)

    if reading.panel_active:
        if reading.bar_top_px is not None and reading.bar_bottom_px is not None:
            y1 = int(np.clip(reading.bar_top_px * scale_y, 0, target_h - 1))
            y2 = int(np.clip(reading.bar_bottom_px * scale_y, 0, target_h - 1))
            yc = int(np.clip((reading.bar_center_px or 0) * scale_y, 0, target_h - 1))
            cv2.rectangle(vis, (3, y1), (target_w - 4, y2), (245, 245, 245), 2)
            cv2.line(vis, (3, yc), (target_w - 4, yc), (245, 245, 245), 1)

        if reading.fish_y_px is not None:
            fy = int(np.clip(reading.fish_y_px * scale_y, 0, target_h - 1))
            cv2.line(vis, (0, fy), (target_w - 1, fy), accent_bgr, 2)
            cv2.circle(vis, (target_w // 2, fy), 4, accent_bgr, -1)
    else:
        cv2.rectangle(vis, (0, target_h // 2 - 12), (target_w, target_h // 2 + 12), (12, 12, 14), -1)
        cv2.putText(vis, "IDLE", (23, target_h // 2 + 4), cv2.FONT_HERSHEY_SIMPLEX, 0.42, (150, 150, 160), 1, cv2.LINE_AA)

    return cv2.cvtColor(vis, cv2.COLOR_BGR2RGB)


def render_debug_cast_bar(
    bgr: Optional[np.ndarray],
    reading: CastBarReading,
    target_pct: float = 0.95,
    accent_hex: str = "#3b82f6",
) -> np.ndarray:
    """Compact annotated RGB preview for the Cast Power Bar ROI."""
    tw, th = 220, 36
    if bgr is None or bgr.size == 0:
        canvas = np.full((th, tw, 3), 24, dtype=np.uint8)
        cv2.putText(canvas, "Press F5 while casting", (24, 22), cv2.FONT_HERSHEY_SIMPLEX, 0.40, (140, 140, 150), 1, cv2.LINE_AA)
        return canvas

    vis = cv2.resize(bgr, (tw, th), interpolation=cv2.INTER_AREA)
    orig_w = bgr.shape[1]
    accent_bgr = _hex_to_bgr(accent_hex)
    if reading.is_visible and reading.slot_box is not None:
        sx1, _sy1, sx2, _sy2 = reading.slot_box
        scale_x = tw / float(max(1, orig_w))
        tx = int(np.clip((sx1 + (sx2 - sx1) * target_pct) * scale_x, 0, tw - 1))
        fx = int(np.clip((sx1 + (sx2 - sx1) * reading.fill_ratio) * scale_x, 0, tw - 1))
        cv2.line(vis, (tx, 0), (tx, th - 1), accent_bgr, 2)
        cv2.line(vis, (fx, 0), (fx, th - 1), (255, 255, 255), 2)
        cv2.rectangle(vis, (4, 6), (92, 24), (12, 12, 14), -1)
        cv2.putText(
            vis,
            f"PWR {int(reading.fill_ratio * 100)}%",
            (8, 19),
            cv2.FONT_HERSHEY_SIMPLEX,
            0.40,
            (250, 250, 250),
            1,
            cv2.LINE_AA,
        )
    else:
        cv2.rectangle(vis, (4, 8), (110, 26), (12, 12, 14), -1)
        cv2.putText(vis, "CAST BAR IDLE", (8, 21), cv2.FONT_HERSHEY_SIMPLEX, 0.36, (150, 150, 160), 1, cv2.LINE_AA)
    return cv2.cvtColor(vis, cv2.COLOR_BGR2RGB)


# ---------------------------------------------------------------------------
# Catch Result Card Detector, Auto-Cropper, Rarity Classifier & Collage Builder
# ---------------------------------------------------------------------------

RARITY_COLORS: dict[str, int] = {
    "Common": 0x94A3B8,
    "Uncommon": 0x22C55E,
    "Rare": 0x3B82F6,
    "Epic": 0xA855F7,
    "Legendary": 0xF59E0B,
    "Mythic": 0xEF4444,
    "Caught": 0x3B82F6,
}


@dataclass
class CatchCardReading:
    is_visible: bool
    cropped_bgr: Optional[np.ndarray] = None
    rarity: str = "Caught"
    embed_color: int = 0x3B82F6
    tan_ratio: float = 0.0
    white_ratio: float = 0.0


def _classify_rarity_pill(card_bgr: np.ndarray) -> Tuple[str, int]:
    """Infer catch rarity from the colored badge pill on the top-left of the Polaroid."""
    ch, cw = card_bgr.shape[:2]
    if ch < 60 or cw < 120:
        return "Caught", RARITY_COLORS["Caught"]

    pill = card_bgr[int(ch * 0.24) : int(ch * 0.46), int(cw * 0.06) : int(cw * 0.31)]
    if pill.size == 0:
        return "Caught", RARITY_COLORS["Caught"]

    phsv = cv2.cvtColor(pill, cv2.COLOR_BGR2HSV)
    H, S, V = phsv[:, :, 0], phsv[:, :, 1], phsv[:, :, 2]

    # Exclude warm tan parchment and crisp white Polaroid/text pixels
    is_tan = (H >= 14) & (H <= 26) & (S <= 148) & (V >= 185)
    is_white = (S <= 35) & (V >= 210)
    colored = (S >= 70) & (V >= 65) & (~is_tan) & (~is_white)

    if int(colored.sum()) >= 80:
        pts = phsv[colored]
        med_h = int(np.median(pts[:, 0]))
        med_s = int(np.median(pts[:, 1]))
        if 48 <= med_h <= 90:
            rarity = "Uncommon"
        elif 91 <= med_h <= 128:
            rarity = "Rare"
        elif 129 <= med_h <= 158:
            rarity = "Epic"
        elif med_h >= 159 or med_h <= 8:
            rarity = "Mythic"
        elif 9 <= med_h <= 36 and med_s >= 145:
            rarity = "Legendary"
        else:
            rarity = "Caught"
        return rarity, RARITY_COLORS[rarity]

    # Slate blue-gray Common pill (real in-game HSV: H~98-104, S~36-55, V~135-160)
    gray_pill = (S <= 64) & (V >= 75) & (V <= 180) & (~is_tan) & (~is_white)
    if int(gray_pill.sum()) >= 120:
        return "Common", RARITY_COLORS["Common"]

    return "Caught", RARITY_COLORS["Caught"]


def analyze_catch_card(bgr: np.ndarray) -> CatchCardReading:
    """Detect the warm tan parchment Catch Result Card, auto-crop tightly around it,
    and classify its rarity pill color.

    Works on both a tight F4 selection and a loose/auto upper-center Roblox crop.
    """
    if bgr is None or bgr.size == 0 or bgr.shape[0] < 70 or bgr.shape[1] < 140:
        return CatchCardReading(False)

    h, w = bgr.shape[:2]
    hsv = cv2.cvtColor(bgr, cv2.COLOR_BGR2HSV)
    H, S, V = hsv[:, :, 0], hsv[:, :, 1], hsv[:, :, 2]

    # Warm tan parchment background of the catch popup card
    tan_mask = ((H >= 14) & (H <= 26) & (S >= 52) & (S <= 148) & (V >= 190)).astype(np.uint8) * 255
    white_mask = (S <= 28) & (V >= 232)

    # Bridge Polaroid photo & text cutouts so the whole parchment card becomes one contour
    k_size = max(7, min(25, int(min(h, w) * 0.06) | 1))
    kernel = cv2.getStructuringElement(cv2.MORPH_RECT, (k_size, k_size))
    closed = cv2.morphologyEx(tan_mask, cv2.MORPH_CLOSE, kernel)

    contours, _ = cv2.findContours(closed, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    if not contours:
        return CatchCardReading(False)

    largest = max(contours, key=cv2.contourArea)
    x, y, cw, ch = cv2.boundingRect(largest)

    # Card must be a substantial horizontal rectangle (rejects thin planks / stray tan pixels)
    if cw < 130 or ch < 65:
        return CatchCardReading(False)
    aspect = cw / float(max(1, ch))
    if aspect < 1.15 or aspect > 3.40:
        return CatchCardReading(False)

    box_tan = float((tan_mask[y : y + ch, x : x + cw] > 0).mean())
    box_white = float(white_mask[y : y + ch, x : x + cw].mean())
    if box_tan < 0.25 or box_white < 0.03:
        return CatchCardReading(False)

    # Pad slightly so the top "PERFECT CATCH!" plaque & wooden drop shadow aren't clipped
    pad_x = max(6, int(cw * 0.03))
    pad_top = max(8, int(ch * 0.09))
    pad_bot = max(6, int(ch * 0.04))
    cx1 = max(0, x - pad_x)
    cy1 = max(0, y - pad_top)
    cx2 = min(w, x + cw + pad_x)
    cy2 = min(h, y + ch + pad_bot)

    cropped = bgr[cy1:cy2, cx1:cx2].copy()
    rarity, color = _classify_rarity_pill(cropped)
    return CatchCardReading(
        is_visible=True,
        cropped_bgr=cropped,
        rarity=rarity,
        embed_color=color,
        tan_ratio=box_tan,
        white_ratio=box_white,
    )


def build_hourly_collage(photo_items: list, max_images: int = 8) -> Optional[bytes]:
    """Stitch up to `max_images` recent catch cards (JPEG bytes or file paths)
    into a neat 2-column JPEG grid."""
    tiles: list[np.ndarray] = []
    tile_w, tile_h = 320, 165

    for item in list(photo_items)[-max_images:]:
        im = None
        if isinstance(item, (bytes, bytearray)):
            buf = np.frombuffer(item, dtype=np.uint8)
            im = cv2.imdecode(buf, cv2.IMREAD_COLOR)
        else:
            im = cv2.imread(str(item))
        if im is None or im.size == 0:
            continue
        ih, iw = im.shape[:2]
        scale = min(tile_w / float(iw), tile_h / float(ih))
        nw, nh = max(1, int(iw * scale)), max(1, int(ih * scale))
        resized = cv2.resize(im, (nw, nh), interpolation=cv2.INTER_AREA)
        slot = np.full((tile_h, tile_w, 3), 14, dtype=np.uint8)
        ox = (tile_w - nw) // 2
        oy = (tile_h - nh) // 2
        slot[oy : oy + nh, ox : ox + nw] = resized
        tiles.append(slot)

    if not tiles:
        return None

    cols = 1 if len(tiles) == 1 else 2
    rows = (len(tiles) + cols - 1) // cols
    gap = 8
    canvas_w = cols * tile_w + (cols + 1) * gap
    canvas_h = rows * tile_h + (rows + 1) * gap
    canvas = np.full((canvas_h, canvas_w, 3), 10, dtype=np.uint8)

    for idx, tile in enumerate(tiles):
        r = idx // cols
        c = idx % cols
        x0 = gap + c * (tile_w + gap)
        y0 = gap + r * (tile_h + gap)
        canvas[y0 : y0 + tile_h, x0 : x0 + tile_w] = tile

    ok, enc = cv2.imencode(".jpg", canvas, [int(cv2.IMWRITE_JPEG_QUALITY), 86])
    if not ok:
        return None
    return bytes(enc)
