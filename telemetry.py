"""Local catch logging (JSONL, CSV, cropped JPEG catch cards) and a non-blocking
Discord Webhook worker for phone monitoring.

Runs all disk writes and HTTP posts on a dedicated background daemon thread
consuming a bounded queue so the 100 Hz fishing loop never blocks.
"""

from __future__ import annotations

from collections import Counter, deque
import csv
from dataclasses import dataclass, field
from datetime import datetime, timezone
import json
from pathlib import Path
import queue
import sys
import threading
import time
from typing import Any, Callable, Optional, Tuple

import cv2
import numpy as np
import requests

from vision import RARITY_COLORS, build_hourly_collage


def get_app_dir() -> Path:
    """Return directory next to the .exe (when frozen with PyInstaller) or script."""
    if getattr(sys, "frozen", False):
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parent


DEFAULT_LOGS_DIR = get_app_dir() / "logs"

DISCORD_AVATAR_URL = "https://raw.githubusercontent.com/roihan123/roburbia-fishing-macro/main/assets/logo.png"

CSV_HEADERS = [
    "timestamp",
    "event",
    "catch_num",
    "rarity",
    "reel_sec",
    "hour_catches",
    "session_catches",
    "casts",
    "hooks",
    "misses",
    "catch_rate_pct",
    "photo_path",
]


@dataclass
class HourBucket:
    label: str
    started_at: float
    catches: int = 0
    misses: int = 0
    casts: int = 0
    hooks: int = 0
    rarities: Counter = field(default_factory=Counter)
    # Kept in memory (~360 KB max for 8 cards) so hourly Discord collages work
    # even when local photo saving is disabled to protect disk space.
    recent_jpegs: deque = field(default_factory=lambda: deque(maxlen=8))


def _format_uptime(seconds: float) -> str:
    sec = max(0, int(seconds))
    h, rem = divmod(sec, 3600)
    m, s = divmod(rem, 60)
    if h > 0:
        return f"{h}h {m:02d}m"
    if m > 0:
        return f"{m}m {s:02d}s"
    return f"{s}s"


def _hex_to_int(hex_str: str, fallback: int = 0x3B82F6) -> int:
    try:
        return int(hex_str.lstrip("#"), 16)
    except Exception:
        return fallback


class TelemetryManager:
    """Manages local catch logs, hourly stats rollups, and async Discord Webhook delivery."""

    def __init__(
        self,
        logs_dir: Path = DEFAULT_LOGS_DIR,
        webhook_url: str = "",
        send_catches: bool = True,
        send_hourly: bool = True,
        send_disconnect: bool = True,
        save_local_photos: bool = False,
        max_local_photos: int = 100,
        accent_hex: str = "#3b82f6",
        hourly_interval_sec: float = 3600.0,
        http_post: Optional[Callable[..., Any]] = None,
    ) -> None:
        self.logs_dir = Path(logs_dir)
        self.photos_dir = self.logs_dir / "photos"
        self.jsonl_path = self.logs_dir / "catches.jsonl"
        self.csv_path = self.logs_dir / "catches.csv"
        self.error_log_path = self.logs_dir / "macro.log"

        self._lock = threading.Lock()
        self._webhook_url = webhook_url.strip()
        self._send_catches = bool(send_catches)
        self._send_hourly = bool(send_hourly)
        self._send_disconnect = bool(send_disconnect)
        self._save_local_photos = bool(save_local_photos)
        self._max_local_photos = max(1, int(max_local_photos))
        self._accent_color = _hex_to_int(accent_hex)
        self._hourly_interval = max(60.0, float(hourly_interval_sec))
        self._http_post = http_post or requests.post

        # Session & hourly counters
        self._session_active = False
        self._session_started_at = time.monotonic()
        self._last_hourly_sent_at = time.monotonic()
        self._session_catches = 0
        self._session_misses = 0
        self._session_casts = 0
        self._session_hooks = 0
        self._catch_timestamps: deque[float] = deque(maxlen=5000)
        self._current_hour = HourBucket(
            label=datetime.now().strftime("%H:00"),
            started_at=time.monotonic(),
        )
        self._past_hours: deque[Tuple[str, int]] = deque(maxlen=6)

        # Last Discord delivery feedback shown in GUI
        self._last_status = "Logs ready"

        self._queue: queue.Queue = queue.Queue(maxsize=128)
        self._shutdown = threading.Event()
        self._worker = threading.Thread(target=self._run_worker, daemon=True, name="TelemetryWorker")
        self._worker.start()

    # ------------------------------------------------------------------
    # Configuration & Status
    # ------------------------------------------------------------------

    def configure(
        self,
        webhook_url: Optional[str] = None,
        send_catches: Optional[bool] = None,
        send_hourly: Optional[bool] = None,
        send_disconnect: Optional[bool] = None,
        save_local_photos: Optional[bool] = None,
        max_local_photos: Optional[int] = None,
        accent_hex: Optional[str] = None,
    ) -> None:
        with self._lock:
            if webhook_url is not None:
                self._webhook_url = webhook_url.strip()
            if send_catches is not None:
                self._send_catches = bool(send_catches)
            if send_hourly is not None:
                self._send_hourly = bool(send_hourly)
            if send_disconnect is not None:
                self._send_disconnect = bool(send_disconnect)
            if save_local_photos is not None:
                self._save_local_photos = bool(save_local_photos)
            if max_local_photos is not None:
                self._max_local_photos = max(1, int(max_local_photos))
            if accent_hex is not None:
                self._accent_color = _hex_to_int(accent_hex)

    @property
    def last_status(self) -> str:
        with self._lock:
            return self._last_status

    def _set_status(self, msg: str) -> None:
        with self._lock:
            self._last_status = msg

    def get_hourly_rate(self) -> float:
        """Compute live catches/hour over the last 60 minutes (or extrapolated from uptime)."""
        now = time.monotonic()
        with self._lock:
            cutoff = now - 3600.0
            while self._catch_timestamps and self._catch_timestamps[0] < cutoff:
                self._catch_timestamps.popleft()
            count = len(self._catch_timestamps)
            elapsed = max(60.0, now - self._session_started_at)
            if elapsed < 3600.0 and count > 0:
                return count * (3600.0 / elapsed)
            return float(count)

    def reset_session(self) -> None:
        now = time.monotonic()
        with self._lock:
            self._session_started_at = now
            self._last_hourly_sent_at = now
            self._session_catches = 0
            self._session_misses = 0
            self._session_casts = 0
            self._session_hooks = 0
            self._catch_timestamps.clear()
            self._past_hours.clear()
            self._current_hour = HourBucket(label=datetime.now().strftime("%H:00"), started_at=now)

    # ------------------------------------------------------------------
    # Event Recording API (non-blocking — safe to call from engine loop)
    # ------------------------------------------------------------------

    def mark_session_running(self, running: bool) -> None:
        now = time.monotonic()
        with self._lock:
            if running and not self._session_active:
                self._session_active = True
                if self._session_catches == 0 and self._session_casts == 0:
                    self._session_started_at = now
                    self._last_hourly_sent_at = now
            elif not running:
                self._session_active = False

    def record_cast(self) -> None:
        with self._lock:
            self._session_casts += 1
            self._current_hour.casts += 1

    def record_hook(self) -> None:
        with self._lock:
            self._session_hooks += 1
            self._current_hour.hooks += 1

    def record_catch(
        self,
        card_bgr: Optional[np.ndarray],
        rarity: str,
        embed_color: int,
        reel_sec: float,
    ) -> None:
        now_mono = time.monotonic()
        now_dt = datetime.now()
        with self._lock:
            self._session_catches += 1
            self._current_hour.catches += 1
            self._current_hour.rarities[rarity] += 1
            self._catch_timestamps.append(now_mono)

            catch_num = self._session_catches
            hour_catches = self._current_hour.catches
            casts = self._session_casts
            hooks = self._session_hooks
            misses = self._session_misses
            uptime = now_mono - self._session_started_at

        hourly_rate = self.get_hourly_rate()
        payload = {
            "kind": "catch",
            "dt": now_dt,
            "card_bgr": card_bgr.copy() if card_bgr is not None else None,
            "rarity": rarity,
            "embed_color": embed_color,
            "reel_sec": round(float(reel_sec), 2),
            "catch_num": catch_num,
            "hour_catches": hour_catches,
            "session_catches": catch_num,
            "casts": casts,
            "hooks": hooks,
            "misses": misses,
            "hourly_rate": hourly_rate,
            "uptime_sec": uptime,
        }
        self._enqueue(payload)

    def record_miss(self, reel_sec: float) -> None:
        now_dt = datetime.now()
        with self._lock:
            self._session_misses += 1
            self._current_hour.misses += 1
            payload = {
                "kind": "miss",
                "dt": now_dt,
                "reel_sec": round(float(reel_sec), 2),
                "hour_catches": self._current_hour.catches,
                "session_catches": self._session_catches,
                "casts": self._session_casts,
                "hooks": self._session_hooks,
                "misses": self._session_misses,
            }
        self._enqueue(payload)

    def record_disconnect_alert(self, screenshot_bgr: Optional[np.ndarray], stalled_sec: float) -> None:
        with self._lock:
            if not self._send_disconnect:
                return
            uptime = time.monotonic() - self._session_started_at
            catches = self._session_catches
        self._enqueue(
            {
                "kind": "disconnect",
                "dt": datetime.now(),
                "screenshot_bgr": screenshot_bgr.copy() if screenshot_bgr is not None else None,
                "stalled_sec": int(stalled_sec),
                "session_catches": catches,
                "uptime_sec": uptime,
            }
        )

    def tick_hourly_check(self) -> None:
        """Called periodically by the engine while running to emit hourly summaries."""
        now = time.monotonic()
        with self._lock:
            if not self._session_active:
                return
            if (now - self._last_hourly_sent_at) < self._hourly_interval:
                return
            self._last_hourly_sent_at = now
        self.send_summary_now(rotate_bucket=True)

    def send_summary_now(self, rotate_bucket: bool = False) -> None:
        """Queue an hourly summary recap (optionally rotating the current hour bucket)."""
        now_mono = time.monotonic()
        now_dt = datetime.now()
        with self._lock:
            bucket = self._current_hour
            bucket_snapshot = HourBucket(
                label=bucket.label,
                started_at=bucket.started_at,
                catches=bucket.catches,
                misses=bucket.misses,
                casts=bucket.casts,
                hooks=bucket.hooks,
                rarities=Counter(bucket.rarities),
                recent_jpegs=deque(bucket.recent_jpegs, maxlen=8),
            )
            past = list(self._past_hours)
            if rotate_bucket:
                self._past_hours.append((bucket.label, bucket.catches))
                self._current_hour = HourBucket(label=now_dt.strftime("%H:00"), started_at=now_mono)
                self._last_hourly_sent_at = now_mono

            session_catches = self._session_catches
            session_misses = self._session_misses
            session_casts = self._session_casts
            session_hooks = self._session_hooks
            uptime = now_mono - self._session_started_at

        self._enqueue(
            {
                "kind": "hourly_summary",
                "dt": now_dt,
                "bucket": bucket_snapshot,
                "past_hours": past,
                "session_catches": session_catches,
                "session_misses": session_misses,
                "session_casts": session_casts,
                "session_hooks": session_hooks,
                "hourly_rate": self.get_hourly_rate(),
                "uptime_sec": uptime,
            }
        )

    def send_test_message(self) -> Tuple[bool, str]:
        """Synchronously test the configured Discord Webhook (call from a short UI thread)."""
        with self._lock:
            url = self._webhook_url
            accent = self._accent_color
        if not url:
            self._set_status("Paste a Discord Webhook URL first")
            return False, "Paste a Discord Webhook URL first"
        if not (url.startswith("https://discord.com/api/webhooks/") or url.startswith("https://discordapp.com/api/webhooks/")):
            self._set_status("Invalid Discord Webhook URL")
            return False, "URL should start with https://discord.com/api/webhooks/..."

        embed = {
            "title": "Roburbia Fishing Macro Connected",
            "description": "Catch card photos and hourly money/catch recaps will appear right here.",
            "color": accent,
            "timestamp": datetime.now(timezone.utc).isoformat(),
            "footer": {"text": "Roburbia Fishing Macro by roihan123", "icon_url": DISCORD_AVATAR_URL},
        }
        ok, err = self._post_discord(url, {"embeds": [embed]})
        if ok:
            self._set_status("Discord test sent OK")
            return True, "Discord test sent OK"
        self._set_status(f"Discord error: {err}")
        return False, err

    def flush(self, timeout: float = 5.0) -> None:
        """Wait until queued log/webhook items finish processing (useful in tests & shutdown)."""
        deadline = time.monotonic() + timeout
        while not self._queue.empty() and time.monotonic() < deadline:
            time.sleep(0.02)
        # Wait briefly for in-flight item to finish
        try:
            self._queue.join()
        except Exception:
            pass

    def shutdown(self) -> None:
        self._shutdown.set()
        try:
            self._queue.put_nowait(None)
        except queue.Full:
            pass
        self._worker.join(timeout=2.0)

    # ------------------------------------------------------------------
    # Background Worker Implementation
    # ------------------------------------------------------------------

    def _enqueue(self, item: dict[str, Any]) -> None:
        try:
            self._queue.put_nowait(item)
        except queue.Full:
            # Drop oldest if offline for hours so fishing loop never blocks
            try:
                self._queue.get_nowait()
                self._queue.task_done()
            except queue.Empty:
                pass
            try:
                self._queue.put_nowait(item)
            except queue.Full:
                pass

    def _run_worker(self) -> None:
        while not self._shutdown.is_set():
            try:
                item = self._queue.get(timeout=0.4)
            except queue.Empty:
                continue
            if item is None:
                self._queue.task_done()
                break
            try:
                kind = item.get("kind")
                if kind == "catch":
                    self._handle_catch(item)
                elif kind == "miss":
                    self._handle_miss(item)
                elif kind == "hourly_summary":
                    self._handle_hourly_summary(item)
                elif kind == "disconnect":
                    self._handle_disconnect(item)
            except Exception as exc:
                self._log_error(f"Worker error ({item.get('kind')}): {exc}")
            finally:
                self._queue.task_done()

    def _ensure_log_dirs(self, dt: datetime) -> Path:
        day_dir = self.photos_dir / dt.strftime("%Y-%m-%d")
        day_dir.mkdir(parents=True, exist_ok=True)
        return day_dir

    def _append_local_logs(self, row: dict[str, Any]) -> None:
        self.logs_dir.mkdir(parents=True, exist_ok=True)
        with self.jsonl_path.open("a", encoding="utf-8") as fh:
            fh.write(json.dumps(row, ensure_ascii=False) + "\n")

        write_header = not self.csv_path.exists() or self.csv_path.stat().st_size == 0
        with self.csv_path.open("a", encoding="utf-8", newline="") as fh:
            writer = csv.DictWriter(fh, fieldnames=CSV_HEADERS)
            if write_header:
                writer.writeheader()
            writer.writerow({k: row.get(k, "") for k in CSV_HEADERS})

    def _log_error(self, msg: str) -> None:
        try:
            self.logs_dir.mkdir(parents=True, exist_ok=True)
            ts = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
            with self.error_log_path.open("a", encoding="utf-8") as fh:
                fh.write(f"[{ts}] {msg}\n")
        except Exception:
            pass

    def _prune_old_photos(self, max_keep: int) -> None:
        """Delete oldest saved catch photos when count exceeds `max_keep` so long AFK
        sessions can never fill disk storage."""
        try:
            if not self.photos_dir.exists():
                return
            files = sorted(
                self.photos_dir.rglob("*.jpg"),
                key=lambda p: p.stat().st_mtime,
            )
            excess = len(files) - max_keep
            for old_file in files[: max(0, excess)]:
                try:
                    old_file.unlink(missing_ok=True)
                except Exception:
                    pass
            # Clean up any empty date folders
            for sub in self.photos_dir.iterdir():
                if sub.is_dir():
                    try:
                        if not any(sub.iterdir()):
                            sub.rmdir()
                    except Exception:
                        pass
        except Exception:
            pass

    def _handle_catch(self, item: dict[str, Any]) -> None:
        dt: datetime = item["dt"]
        card_bgr: Optional[np.ndarray] = item["card_bgr"]
        catch_num: int = item["catch_num"]
        rarity: str = item["rarity"]
        reel_sec: float = item["reel_sec"]
        hour_catches: int = item["hour_catches"]
        session_catches: int = item["session_catches"]
        casts: int = item["casts"]
        hooks: int = item["hooks"]
        misses: int = item["misses"]
        hourly_rate: float = item["hourly_rate"]

        attempts = max(1, session_catches + misses)
        catch_rate = round(100.0 * session_catches / attempts, 1)

        with self._lock:
            url = self._webhook_url
            send_catches = self._send_catches
            save_local = self._save_local_photos
            max_local = self._max_local_photos
            accent = self._accent_color

        # Encode catch card JPEG once in RAM (used for Discord + hourly collage;
        # only written to disk if user explicitly enabled `save_local_photos`).
        photo_path_str = ""
        jpeg_bytes: Optional[bytes] = None
        if card_bgr is not None and card_bgr.size > 0:
            ok, enc = cv2.imencode(".jpg", card_bgr, [int(cv2.IMWRITE_JPEG_QUALITY), 88])
            if ok:
                jpeg_bytes = bytes(enc)
                with self._lock:
                    self._current_hour.recent_jpegs.append(jpeg_bytes)
                if save_local:
                    day_dir = self._ensure_log_dirs(dt)
                    fname = f"catch_{catch_num:04d}_{dt.strftime('%H%M%S')}.jpg"
                    photo_file = day_dir / fname
                    photo_file.write_bytes(jpeg_bytes)
                    photo_path_str = str(photo_file)
                    self._prune_old_photos(max_local)

        row = {
            "timestamp": dt.isoformat(timespec="seconds"),
            "event": "catch",
            "catch_num": catch_num,
            "rarity": rarity,
            "reel_sec": reel_sec,
            "hour_catches": hour_catches,
            "session_catches": session_catches,
            "casts": casts,
            "hooks": hooks,
            "misses": misses,
            "catch_rate_pct": catch_rate,
            "photo_path": photo_path_str,
        }
        self._append_local_logs(row)

        if not url or not send_catches:
            self._set_status(f"Logged catch #{catch_num}")
            return

        color = item.get("embed_color") or RARITY_COLORS.get(rarity, accent)
        title = f"Catch #{catch_num}" if rarity == "Caught" else f"Catch #{catch_num} • {rarity}"
        embed: dict[str, Any] = {
            "title": title,
            "color": color,
            "fields": [
                {"name": "This Hour", "value": f"**{hour_catches}** ({hourly_rate:.0f}/hr)", "inline": True},
                {"name": "Session", "value": f"**{session_catches}** ({catch_rate:.0f}%)", "inline": True},
                {"name": "Reel Time", "value": f"{reel_sec:.1f}s", "inline": True},
            ],
            "timestamp": datetime.now(timezone.utc).isoformat(),
            "footer": {
                "text": f"by roihan123 • Casts {casts} • Hooks {hooks} • Uptime {_format_uptime(item['uptime_sec'])}",
                "icon_url": DISCORD_AVATAR_URL,
            },
        }
        files = None
        if jpeg_bytes is not None:
            embed["image"] = {"url": "attachment://catch.jpg"}
            files = {"file": ("catch.jpg", jpeg_bytes, "image/jpeg")}

        ok, err = self._post_discord(url, {"embeds": [embed]}, files=files)
        if ok:
            self._set_status(f"Sent catch #{catch_num} to Discord")
        else:
            self._set_status(f"Saved locally (Discord: {err})")

    def _handle_miss(self, item: dict[str, Any]) -> None:
        dt: datetime = item["dt"]
        session_catches = item["session_catches"]
        misses = item["misses"]
        attempts = max(1, session_catches + misses)
        row = {
            "timestamp": dt.isoformat(timespec="seconds"),
            "event": "miss",
            "catch_num": "",
            "rarity": "",
            "reel_sec": item["reel_sec"],
            "hour_catches": item["hour_catches"],
            "session_catches": session_catches,
            "casts": item["casts"],
            "hooks": item["hooks"],
            "misses": misses,
            "catch_rate_pct": round(100.0 * session_catches / attempts, 1),
            "photo_path": "",
        }
        self._append_local_logs(row)

    def _handle_hourly_summary(self, item: dict[str, Any]) -> None:
        dt: datetime = item["dt"]
        bucket: HourBucket = item["bucket"]
        past_hours: list[Tuple[str, int]] = item["past_hours"]
        session_catches: int = item["session_catches"]
        session_misses: int = item["session_misses"]
        session_casts: int = item["session_casts"]
        session_hooks: int = item["session_hooks"]
        hourly_rate: float = item["hourly_rate"]
        uptime_sec: float = item["uptime_sec"]

        attempts = max(1, session_catches + session_misses)
        catch_rate = round(100.0 * session_catches / attempts, 1)

        row = {
            "timestamp": dt.isoformat(timespec="seconds"),
            "event": "hourly_summary",
            "catch_num": session_catches,
            "rarity": json.dumps(dict(bucket.rarities)),
            "reel_sec": "",
            "hour_catches": bucket.catches,
            "session_catches": session_catches,
            "casts": session_casts,
            "hooks": session_hooks,
            "misses": session_misses,
            "catch_rate_pct": catch_rate,
            "photo_path": "",
        }
        self._append_local_logs(row)

        with self._lock:
            url = self._webhook_url
            send_hourly = self._send_hourly
            accent = self._accent_color

        if not url or not send_hourly:
            self._set_status(f"Hourly log saved ({bucket.catches} fish)")
            return

        fields = [
            {"name": "This Hour", "value": f"**{bucket.catches}** caught ({bucket.misses} missed)", "inline": True},
            {"name": "Session Total", "value": f"**{session_catches}** fish", "inline": True},
            {"name": "Rate / Accuracy", "value": f"**{hourly_rate:.0f}/hr** • {catch_rate:.0f}%", "inline": True},
        ]

        # Rarity breakdown if any specific rarities were classified
        named_rarities = {k: v for k, v in bucket.rarities.items() if k != "Caught" and v > 0}
        if named_rarities:
            r_line = "  •  ".join(f"{k}: **{v}**" for k, v in named_rarities.items())
            fields.append({"name": "Rarities This Hour", "value": r_line, "inline": False})

        # Recent hourly trend
        trend_items = past_hours[-5:] + [(bucket.label, bucket.catches)]
        trend_line = "  |  ".join(f"`{lbl}` **{cnt}**" for lbl, cnt in trend_items)
        fields.append({"name": "Hourly Trend", "value": trend_line, "inline": False})

        embed: dict[str, Any] = {
            "title": f"Hourly Fishing Recap ({dt.strftime('%H:%M')})",
            "color": accent,
            "fields": fields,
            "timestamp": datetime.now(timezone.utc).isoformat(),
            "footer": {
                "text": f"by roihan123 • Casts {session_casts} • Hooks {session_hooks} • Uptime {_format_uptime(uptime_sec)}",
                "icon_url": DISCORD_AVATAR_URL,
            },
        }

        files = None
        collage_bytes = build_hourly_collage(list(bucket.recent_jpegs), max_images=8)
        if collage_bytes is not None:
            embed["image"] = {"url": "attachment://hourly_collage.jpg"}
            files = {"file": ("hourly_collage.jpg", collage_bytes, "image/jpeg")}

        ok, err = self._post_discord(url, {"embeds": [embed]}, files=files)
        if ok:
            self._set_status(f"Sent hourly recap ({bucket.catches} fish)")
        else:
            self._set_status(f"Recap failed: {err}")

    def _handle_disconnect(self, item: dict[str, Any]) -> None:
        dt: datetime = item["dt"]
        stalled_sec: int = item["stalled_sec"]
        shot: Optional[np.ndarray] = item["screenshot_bgr"]

        self._append_local_logs(
            {
                "timestamp": dt.isoformat(timespec="seconds"),
                "event": "disconnect_alert",
                "catch_num": item["session_catches"],
                "rarity": "",
                "reel_sec": stalled_sec,
                "hour_catches": "",
                "session_catches": item["session_catches"],
                "casts": "",
                "hooks": "",
                "misses": "",
                "catch_rate_pct": "",
                "photo_path": "",
            }
        )

        with self._lock:
            url = self._webhook_url
            send_disc = self._send_disconnect
        if not url or not send_disc:
            return

        embed: dict[str, Any] = {
            "title": "AFK Alert — Fishing HUD Missing",
            "description": (
                f"Action button has been hidden for **{stalled_sec}s** while running.\n"
                "Roblox may have disconnected or a popup is blocking the screen."
            ),
            "color": 0xEF4444,
            "timestamp": datetime.now(timezone.utc).isoformat(),
            "footer": {
                "text": f"by roihan123 • Session catches: {item['session_catches']} • Uptime {_format_uptime(item['uptime_sec'])}",
                "icon_url": DISCORD_AVATAR_URL,
            },
        }
        files = None
        if shot is not None and shot.size > 0:
            # Downscale wide desktop screenshot cleanly for fast phone loading
            h, w = shot.shape[:2]
            if w > 960:
                scale = 960.0 / float(w)
                shot = cv2.resize(shot, (960, max(1, int(h * scale))), interpolation=cv2.INTER_AREA)
            ok, enc = cv2.imencode(".jpg", shot, [int(cv2.IMWRITE_JPEG_QUALITY), 80])
            if ok:
                embed["image"] = {"url": "attachment://status.jpg"}
                files = {"file": ("status.jpg", bytes(enc), "image/jpeg")}

        self._post_discord(url, {"embeds": [embed]}, files=files)

    def _post_discord(
        self,
        url: str,
        payload: dict[str, Any],
        files: Optional[dict[str, Any]] = None,
    ) -> Tuple[bool, str]:
        """POST JSON or multipart payload to Discord Webhook with HTTP 429 retry handling."""
        body = {
            "username": "Roburbia Macro",
            "avatar_url": DISCORD_AVATAR_URL,
            **payload,
        }
        for attempt in range(3):
            try:
                if files is not None:
                    resp = self._http_post(
                        url,
                        data={"payload_json": json.dumps(body)},
                        files=files,
                        timeout=12,
                    )
                else:
                    resp = self._http_post(url, json=body, timeout=12)

                status = int(getattr(resp, "status_code", 0))
                if 200 <= status < 300:
                    return True, ""
                if status == 429 and attempt < 2:
                    retry_after = 1.5
                    try:
                        retry_after = float(resp.json().get("retry_after", 1.5))
                    except Exception:
                        pass
                    time.sleep(min(8.0, max(0.5, retry_after)))
                    continue
                err = f"HTTP {status}"
                self._log_error(f"Discord webhook failed: {err}")
                return False, err
            except Exception as exc:
                if attempt < 2:
                    time.sleep(1.0)
                    continue
                err = type(exc).__name__
                self._log_error(f"Discord webhook exception: {exc}")
                return False, err
        return False, "Retry limit"
