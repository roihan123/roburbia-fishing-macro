"""Freeze-frame multi-monitor drag-to-select screen region overlay.

Captures the virtual desktop BEFORE opening the overlay so the user can calmly
select fast-disappearing UI elements (like the FISH ON! minigame bar or HOOK!
button) even after they vanish in-game.
"""

from __future__ import annotations

import tkinter as tk
from typing import Callable, Optional, Tuple

import numpy as np
from PIL import Image, ImageTk

from win_io import get_primary_screen_size, get_virtual_screen_rect, grab_virtual_desktop_rgb


Rect = Tuple[int, int, int, int]  # (x, y, w, h) in virtual desktop coordinates


class RegionSelectorOverlay:
    """Opens a topmost fullscreen overlay across all monitors to select a rectangle."""

    def __init__(
        self,
        parent: tk.Misc,
        prompt: str,
        accent_color: str,
        on_selected: Callable[[Optional[Rect]], None],
    ) -> None:
        self._parent = parent
        self._on_selected = on_selected
        self._start_xy: Optional[Tuple[int, int]] = None
        self._rect_id: Optional[int] = None
        self._dim_text_id: Optional[int] = None
        self._photo: Optional[ImageTk.PhotoImage] = None

        # Grab frozen screenshot across all monitors BEFORE showing overlay
        snap = grab_virtual_desktop_rgb()
        if snap is not None:
            (vx, vy, vw, vh), rgb = snap
            # Darken slightly so the bright selection box stands out clearly
            dimmed = (rgb.astype(np.uint16) * 165 // 255).astype(np.uint8)
            pil_img = Image.fromarray(dimmed, mode="RGB")
            use_frozen = True
        else:
            vx, vy, vw, vh = get_virtual_screen_rect()
            pil_img = None
            use_frozen = False

        self._vx = vx
        self._vy = vy

        win = tk.Toplevel(parent)
        self._win = win
        win.overrideredirect(True)
        win.attributes("-topmost", True)
        win.geometry(f"{vw}x{vh}{vx:+d}{vy:+d}")
        win.configure(cursor="crosshair", bg="#0b0d12")
        if not use_frozen:
            win.attributes("-alpha", 0.35)

        canvas = tk.Canvas(
            win,
            width=vw,
            height=vh,
            highlightthickness=0,
            bd=0,
            bg="#0b0d12",
        )
        canvas.pack(fill="both", expand=True)
        self._canvas = canvas
        self._accent = accent_color

        if pil_img is not None:
            self._photo = ImageTk.PhotoImage(pil_img)
            canvas.create_image(0, 0, anchor="nw", image=self._photo)

        # Instruction banner centered near top of primary monitor (scales to any resolution)
        pw, _ph = get_primary_screen_size()
        half_w = min(360, max(160, (pw // 2) - 24))
        banner_x = max(half_w + 12, min(vw - half_w - 12, abs(vx) + (pw // 2)))
        banner_y = max(46, abs(vy) + 46)
        canvas.create_rectangle(
            banner_x - half_w,
            banner_y - 26,
            banner_x + half_w,
            banner_y + 26,
            fill="#121622",
            outline=accent_color,
            width=2,
        )
        canvas.create_text(
            banner_x,
            banner_y,
            text=f"{prompt}   |   Drag to select  •  ESC / Right-Click to cancel",
            fill="#f1f5f9",
            font=("Segoe UI", 11, "bold"),
            width=max(240, half_w * 2 - 24),
        )

        canvas.bind("<ButtonPress-1>", self._on_press)
        canvas.bind("<B1-Motion>", self._on_drag)
        canvas.bind("<ButtonRelease-1>", self._on_release)
        canvas.bind("<ButtonPress-3>", self._cancel)
        win.bind("<Escape>", self._cancel)

        win.lift()
        win.focus_force()

    def _on_press(self, event: tk.Event) -> None:
        self._start_xy = (event.x, event.y)
        if self._rect_id is not None:
            self._canvas.delete(self._rect_id)
        if self._dim_text_id is not None:
            self._canvas.delete(self._dim_text_id)
        self._rect_id = self._canvas.create_rectangle(
            event.x,
            event.y,
            event.x,
            event.y,
            outline=self._accent,
            width=2,
        )
        self._dim_text_id = self._canvas.create_text(
            event.x + 8,
            max(16, event.y - 12),
            text="",
            fill=self._accent,
            anchor="w",
            font=("Consolas", 10, "bold"),
        )

    def _on_drag(self, event: tk.Event) -> None:
        if self._start_xy is None or self._rect_id is None:
            return
        x0, y0 = self._start_xy
        x1, y1 = event.x, event.y
        self._canvas.coords(self._rect_id, x0, y0, x1, y1)
        if self._dim_text_id is not None:
            w, h = abs(x1 - x0), abs(y1 - y0)
            self._canvas.coords(self._dim_text_id, min(x0, x1) + 4, max(16, min(y0, y1) - 12))
            self._canvas.itemconfig(self._dim_text_id, text=f"{w} x {h} px")

    def _on_release(self, event: tk.Event) -> None:
        if self._start_xy is None:
            return
        x0, y0 = self._start_xy
        x1, y1 = event.x, event.y
        left = min(x0, x1)
        top = min(y0, y1)
        w = abs(x1 - x0)
        h = abs(y1 - y0)

        self._close()
        if w < 10 or h < 10:
            self._on_selected(None)
            return
        self._on_selected((self._vx + left, self._vy + top, w, h))

    def _cancel(self, _event: Optional[tk.Event] = None) -> None:
        self._close()
        self._on_selected(None)

    def _close(self) -> None:
        try:
            self._win.destroy()
        except Exception:
            pass
