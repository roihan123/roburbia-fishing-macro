"""Minimalist borderless tonal GUI for the Roburbia (Roblox) AFK Fishing Macro.

Design:
  - Pure monochrome tonal layers (Dark = near-black + white text; Light = soft gray + white cards)
  - Zero component borders — hierarchy comes purely from lighter/darker tonal surfaces
  - One selectable accent color + live Dark/Light theme switcher (saved to config.json)
  - Continuous live previews for Action Button (CAST / REEL IN / HOOK! / REEL),
    Cast Power Bar, and FISH ON! Water Bar

Global Hotkeys (work while Roblox is focused):
  F7 -> Freeze screen & select circular CAST / REEL IN / HOOK! button
  F6 -> Freeze screen & select FISH ON! blue water bar
  F5 -> Freeze screen & select horizontal Cast Power Bar
  F4 -> Freeze screen & select Catch Result Card (optional; auto-detects if unset)
  F8 -> Start / Pause AFK macro
  F9 -> Emergency Stop
"""

from __future__ import annotations

import os
from pathlib import Path
import sys
import threading
import tkinter as tk
from typing import Callable, Optional

from PIL import Image, ImageTk

from macro_engine import FishingMacroEngine, MacroConfig, Rect
from overlay import RegionSelectorOverlay
from win_io import (
    HotkeyWatcher,
    VK_F4,
    VK_F5,
    VK_F6,
    VK_F7,
    VK_F8,
    VK_F9,
    get_work_area_rect,
    init_dpi_awareness,
    set_app_user_model_id,
    set_window_dark_titlebar,
)


def _get_resource_path(rel_path: str) -> Path:
    """Resolve bundled asset paths cleanly in both Python source and PyInstaller .exe."""
    base = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))
    p = base / rel_path
    if p.exists():
        return p
    return Path(__file__).resolve().parent / rel_path


def _make_tinted_logo(path: Path, size: int, hex_color: str) -> Optional[ImageTk.PhotoImage]:
    """Tint the transparent 123 logo to match the current Dark/Light text color."""
    if not path.exists():
        return None
    try:
        im = Image.open(path).convert("RGBA").resize((size, size), Image.Resampling.LANCZOS)
        h = hex_color.lstrip("#")
        r, g, b = int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16)
        alpha = im.getchannel("A")
        tinted = Image.new("RGBA", (size, size), (r, g, b, 255))
        tinted.putalpha(alpha)
        return ImageTk.PhotoImage(tinted)
    except Exception:
        return None

THEMES = {
    "dark": {
        "bg": "#08080a",
        "surface": "#121216",
        "surface_alt": "#1b1b21",
        "surface_hover": "#25252d",
        "text": "#f8f8fa",
        "muted": "#83838e",
        "on_accent": "#ffffff",
    },
    "light": {
        "bg": "#ededf2",
        "surface": "#ffffff",
        "surface_alt": "#e4e4ec",
        "surface_hover": "#d7d7e2",
        "text": "#09090b",
        "muted": "#686874",
        "on_accent": "#ffffff",
    },
}

ACCENT_PRESETS = [
    "#3b82f6",  # Blue
    "#10b981",  # Emerald
    "#8b5cf6",  # Violet
    "#f59e0b",  # Amber
    "#ef4444",  # Crimson
]

CAST_MODES = [
    ("Auto", "auto"),
    ("Mouse", "mouse"),
    ("Space", "space"),
]


class FlatSlider(tk.Canvas):
    """Borderless flat tonal slider with single-accent active fill."""

    def __init__(
        self,
        parent: tk.Misc,
        lo: float,
        hi: float,
        step: float,
        value: float,
        on_change: Callable[[float], None],
        height: int = 18,
    ) -> None:
        super().__init__(parent, height=height, highlightthickness=0, bd=0, cursor="hand2")
        self._lo = lo
        self._hi = hi
        self._step = step
        self._value = max(lo, min(hi, value))
        self._on_change = on_change
        self._bg = "#121216"
        self._track = "#1b1b21"
        self._accent = "#3b82f6"
        self._thumb = "#f8f8fa"

        self.bind("<Configure>", lambda _e: self._redraw())
        self.bind("<Button-1>", self._on_pointer)
        self.bind("<B1-Motion>", self._on_pointer)

    def set_theme(self, bg: str, track: str, accent: str, thumb: str) -> None:
        self._bg = bg
        self._track = track
        self._accent = accent
        self._thumb = thumb
        self.configure(bg=bg)
        self._redraw()

    def _on_pointer(self, event: tk.Event) -> None:
        w = max(1, self.winfo_width() - 14)
        frac = max(0.0, min(1.0, (event.x - 7) / float(w)))
        raw = self._lo + frac * (self._hi - self._lo)
        snapped = round(raw / self._step) * self._step
        snapped = max(self._lo, min(self._hi, round(snapped, 4)))
        if snapped != self._value:
            self._value = snapped
            self._redraw()
            self._on_change(snapped)

    def _redraw(self) -> None:
        self.delete("all")
        w = self.winfo_width()
        h = self.winfo_height()
        if w <= 16:
            return
        cy = h // 2
        pad = 7
        span = w - pad * 2
        frac = (self._value - self._lo) / max(1e-9, self._hi - self._lo)
        kx = pad + int(frac * span)

        # Full track
        self.create_line(pad, cy, w - pad, cy, fill=self._track, width=4, capstyle=tk.ROUND)
        # Filled accent track
        if kx > pad:
            self.create_line(pad, cy, kx, cy, fill=self._accent, width=4, capstyle=tk.ROUND)
        # Clean circular knob (borderless)
        r = 6
        self.create_oval(kx - r, cy - r, kx + r, cy + r, fill=self._thumb, outline="")


class FlatScrollbar(tk.Canvas):
    """Borderless tonal vertical scrollbar that blends seamlessly with Dark/Light
    themes and disappears cleanly when all content fits inside the viewport."""

    def __init__(
        self,
        parent: tk.Misc,
        command: Callable[..., None],
        width: int = 10,
    ) -> None:
        super().__init__(parent, width=width, highlightthickness=0, bd=0, cursor="hand2")
        self._command = command
        self._first = 0.0
        self._last = 1.0
        self._dragging = False
        self._drag_offset = 0.0
        self._bg = "#08080a"
        self._thumb = "#25252d"
        self._accent = "#3b82f6"

        self.bind("<Configure>", lambda _e: self._redraw())
        self.bind("<ButtonPress-1>", self._on_press)
        self.bind("<B1-Motion>", self._on_drag)
        self.bind("<ButtonRelease-1>", self._on_release)

    def set_theme(self, bg: str, thumb: str, accent: str) -> None:
        self._bg = bg
        self._thumb = thumb
        self._accent = accent
        self.configure(bg=bg)
        self._redraw()

    def set(self, first: float, last: float) -> None:
        self._first = max(0.0, min(1.0, float(first)))
        self._last = max(self._first, min(1.0, float(last)))
        self._redraw()

    @property
    def needs_scroll(self) -> bool:
        return (self._last - self._first) < 0.998

    def _thumb_coords(self) -> tuple[float, float]:
        h = max(1, self.winfo_height())
        pad = 8.0
        usable = max(1.0, h - pad * 2.0)
        frac = max(0.08, self._last - self._first)
        thumb_h = max(26.0, min(usable, frac * usable))
        max_top = max(0.0, usable - thumb_h)
        denom = max(1e-6, 1.0 - (self._last - self._first))
        top = pad + (self._first / denom) * max_top
        return top, top + thumb_h

    def _on_press(self, event: tk.Event) -> None:
        if not self.needs_scroll:
            return
        y1, y2 = self._thumb_coords()
        if y1 <= event.y <= y2:
            self._dragging = True
            self._drag_offset = event.y - y1
        else:
            self._dragging = True
            self._drag_offset = (y2 - y1) * 0.5
            self._move_to_y(event.y - self._drag_offset)
        self._redraw()

    def _on_drag(self, event: tk.Event) -> None:
        if not self._dragging or not self.needs_scroll:
            return
        self._move_to_y(event.y - self._drag_offset)

    def _on_release(self, _event: tk.Event) -> None:
        if self._dragging:
            self._dragging = False
            self._redraw()

    def _move_to_y(self, target_top: float) -> None:
        h = max(1, self.winfo_height())
        pad = 8.0
        usable = max(1.0, h - pad * 2.0)
        y1, y2 = self._thumb_coords()
        thumb_h = y2 - y1
        max_top = max(1.0, usable - thumb_h)
        rel = max(0.0, min(1.0, (target_top - pad) / max_top))
        visible = self._last - self._first
        self._command("moveto", max(0.0, min(1.0 - visible, rel * (1.0 - visible))))

    def _redraw(self) -> None:
        self.delete("all")
        if not self.needs_scroll:
            self.configure(cursor="")
            return
        self.configure(cursor="hand2")
        w = self.winfo_width()
        if w <= 2 or self.winfo_height() <= 20:
            return
        y1, y2 = self._thumb_coords()
        cx = w // 2
        col = self._accent if self._dragging else self._thumb
        self.create_line(cx, y1, cx, y2, fill=col, width=4, capstyle=tk.ROUND)


class InfoIcon(tk.Canvas):
    """Subtle circular (i) badge that shows a compact themed tooltip on hover or click."""

    def __init__(self, parent: tk.Misc, text: str) -> None:
        super().__init__(parent, width=15, height=15, highlightthickness=0, bd=0, cursor="hand2")
        self._text = text
        self._bg = "#121216"
        self._muted = "#83838e"
        self._accent = "#3b82f6"
        self._tip_bg = "#1b1b21"
        self._tip_fg = "#f8f8fa"
        self._hover = False
        self._tip_win: Optional[tk.Toplevel] = None

        self.bind("<Enter>", self._on_enter)
        self.bind("<Leave>", self._on_leave)
        self.bind("<Button-1>", self._on_click)
        self.bind("<Destroy>", lambda _e: self.hide_tip())

    def set_theme(self, bg: str, muted: str, accent: str, tip_bg: str, tip_fg: str) -> None:
        self._bg = bg
        self._muted = muted
        self._accent = accent
        self._tip_bg = tip_bg
        self._tip_fg = tip_fg
        self.configure(bg=bg)
        self._redraw()

    def _redraw(self) -> None:
        self.delete("all")
        col = self._accent if self._hover else self._muted
        self.create_oval(1, 1, 13, 13, outline=col, width=1)
        self.create_text(7, 7, text="i", fill=col, font=("Segoe UI", 7, "bold"))

    def _on_enter(self, _event: tk.Event) -> None:
        self._hover = True
        self._redraw()
        self.show_tip()

    def _on_leave(self, _event: tk.Event) -> None:
        self._hover = False
        self._redraw()
        self.hide_tip()

    def _on_click(self, _event: tk.Event) -> None:
        if self._tip_win is not None:
            self.hide_tip()
        else:
            self.show_tip()

    def show_tip(self) -> None:
        self.hide_tip()
        try:
            win = tk.Toplevel(self)
            win.overrideredirect(True)
            win.attributes("-topmost", True)
            win.configure(bg=self._accent)

            inner = tk.Frame(win, bg=self._tip_bg, bd=0, highlightthickness=0)
            inner.pack(padx=1, pady=1)

            lbl = tk.Label(
                inner,
                text=self._text,
                bg=self._tip_bg,
                fg=self._tip_fg,
                font=("Segoe UI", 8),
                justify="left",
                padx=8,
                pady=6,
            )
            lbl.pack()

            win.update_idletasks()
            tw = win.winfo_reqwidth()
            th = win.winfo_reqheight()
            sw = self.winfo_screenwidth()
            sh = self.winfo_screenheight()

            x = self.winfo_rootx() + 18
            y = self.winfo_rooty() + 18
            if x + tw > sw - 12:
                x = max(8, self.winfo_rootx() - tw - 6)
            if y + th > sh - 48:
                y = max(8, self.winfo_rooty() - th - 6)
            win.geometry(f"+{x}+{y}")
            self._tip_win = win
        except Exception:
            self._tip_win = None

    def hide_tip(self) -> None:
        if self._tip_win is not None:
            try:
                self._tip_win.destroy()
            except Exception:
                pass
            self._tip_win = None


class FishingMacroApp:
    def __init__(self) -> None:
        init_dpi_awareness()
        set_app_user_model_id("roihan123.roburbia.fishingmacro")

        self.config = MacroConfig.load()
        self.engine = FishingMacroEngine(self.config)

        self.root = tk.Tk()
        self.root.title("Roburbia Fishing Macro — by roihan123")
        self.root.resizable(True, True)
        self.root.attributes("-topmost", True)

        self._theme_name = self.config.theme if self.config.theme in THEMES else "dark"
        self._accent = self.config.accent if self.config.accent.startswith("#") else ACCENT_PRESETS[0]

        self._overlay_open = False
        self._save_timer_id: Optional[str] = None
        self._icon_photo: Optional[ImageTk.PhotoImage] = None
        self._header_logo_photo: Optional[ImageTk.PhotoImage] = None
        self._btn_photo: Optional[ImageTk.PhotoImage] = None
        self._bar_photo: Optional[ImageTk.PhotoImage] = None
        self._cast_photo: Optional[ImageTk.PhotoImage] = None

        self._apply_window_icon()

        # Themeable widget registries
        self._bg_frames: list[tk.Widget] = []
        self._surface_frames: list[tk.Widget] = []
        self._alt_frames: list[tk.Widget] = []
        self._text_labels: list[tuple[tk.Widget, str]] = []   # (widget, surface_role)
        self._muted_labels: list[tuple[tk.Widget, str]] = []
        self._accent_labels: list[tuple[tk.Widget, str]] = []
        self._tonal_buttons: list[tk.Button] = []
        self._sliders: list[FlatSlider] = []
        self._info_icons: list[InfoIcon] = []
        self._mode_buttons: dict[str, tk.Button] = {}
        self._accent_dots: dict[str, tk.Canvas] = {}
        self._check_widgets: list[tk.Checkbutton] = []
        self._entries: list[tk.Entry] = []

        self._build_ui()
        self._apply_theme()
        self._refresh_region_labels()
        self._fit_window_to_screen()

        self.root.bind_all("<MouseWheel>", self._on_mousewheel)
        self.root.bind_all("<Button-4>", self._on_mousewheel)
        self.root.bind_all("<Button-5>", self._on_mousewheel)

        self.hotkeys = HotkeyWatcher(
            {
                VK_F4: lambda: self.root.after(0, self.select_catch_card_region),
                VK_F5: lambda: self.root.after(0, self.select_cast_bar_region),
                VK_F6: lambda: self.root.after(0, self.select_bar_region),
                VK_F7: lambda: self.root.after(0, self.select_button_region),
                VK_F8: lambda: self.root.after(0, self.toggle_macro),
                VK_F9: lambda: self.root.after(0, self.emergency_stop),
            }
        )
        self.hotkeys.start()

        self.root.protocol("WM_DELETE_WINDOW", self._on_close)
        self._poll_ui()

    # ------------------------------------------------------------------
    # Helpers to create borderless tonal widgets
    # ------------------------------------------------------------------

    def _apply_window_icon(self) -> None:
        ico_path = _get_resource_path("assets/logo.ico")
        png_path = _get_resource_path("assets/logo.png")
        try:
            if ico_path.exists():
                self.root.iconbitmap(default=str(ico_path))
        except Exception:
            pass
        try:
            if png_path.exists():
                im = Image.open(png_path).convert("RGBA").resize((64, 64), Image.Resampling.LANCZOS)
                self._icon_photo = ImageTk.PhotoImage(im)
                self.root.iconphoto(True, self._icon_photo)
        except Exception:
            pass

    def _card(self, parent: tk.Misc, pady=(0, 8)) -> tk.Frame:
        f = tk.Frame(parent, bd=0, highlightthickness=0)
        f.pack(fill="x", pady=pady)
        self._surface_frames.append(f)
        return f

    def _tonal_btn(self, parent: tk.Misc, text: str, cmd, width: int = 0, pady: int = 5, padx: int = 10) -> tk.Button:
        kw = dict(
            text=text,
            command=cmd,
            font=("Segoe UI", 8, "bold"),
            relief="flat",
            bd=0,
            highlightthickness=0,
            cursor="hand2",
            pady=pady,
            padx=padx,
        )
        if width:
            kw["width"] = width
        btn = tk.Button(parent, **kw)
        self._tonal_buttons.append(btn)
        return btn

    def _section_header(self, parent: tk.Misc, title: str, tip: str, pady=(9, 6)) -> tk.Frame:
        hdr = tk.Frame(parent, bd=0, highlightthickness=0)
        hdr.pack(fill="x", padx=12, pady=pady)
        self._surface_frames.append(hdr)

        lbl = tk.Label(hdr, text=title, font=("Segoe UI", 8, "bold"), bd=0)
        lbl.pack(side="left")
        self._muted_labels.append((lbl, "surface"))

        icon = InfoIcon(hdr, tip)
        icon.pack(side="left", padx=(5, 0), pady=(1, 0))
        self._info_icons.append(icon)
        return hdr

    def _build_ui(self) -> None:
        scroll_wrap = tk.Frame(self.root, bd=0, highlightthickness=0)
        scroll_wrap.pack(fill="both", expand=True)
        self._bg_frames.append(scroll_wrap)

        self._vscroll = FlatScrollbar(scroll_wrap, command=self._on_scrollbar_move, width=10)
        self._vscroll.pack(side="right", fill="y")

        self._canvas = tk.Canvas(
            scroll_wrap,
            bd=0,
            highlightthickness=0,
            yscrollincrement=16,
        )
        self._canvas.pack(side="left", fill="both", expand=True)
        self._canvas.configure(yscrollcommand=self._on_canvas_yscroll)

        self._content_host = tk.Frame(self._canvas, bd=0, highlightthickness=0)
        self._bg_frames.append(self._content_host)
        self._canvas_win = self._canvas.create_window(
            (0, 0), window=self._content_host, anchor="nw"
        )

        outer = tk.Frame(self._content_host, bd=0, highlightthickness=0)
        outer.pack(fill="both", expand=True, padx=(12, 2), pady=12)
        self._bg_frames.append(outer)

        self._canvas.bind("<Configure>", self._on_canvas_configure)
        self._content_host.bind("<Configure>", self._on_content_configure)

        # --- Top Bar (Title + Accent Dots + Dark/Light Toggle) ---
        top_bar = tk.Frame(outer, bd=0, highlightthickness=0)
        top_bar.pack(fill="x", pady=(0, 8))
        self._bg_frames.append(top_bar)

        title_wrap = tk.Frame(top_bar, bd=0, highlightthickness=0)
        title_wrap.pack(side="left")
        self._bg_frames.append(title_wrap)

        self.lbl_logo = tk.Label(title_wrap, bd=0, highlightthickness=0)
        self.lbl_logo.pack(side="left", padx=(0, 6))
        self._bg_frames.append(self.lbl_logo)

        lbl_title = tk.Label(title_wrap, text="ROBURBIA MACRO", font=("Segoe UI", 9, "bold"), bd=0)
        lbl_title.pack(side="left")
        self._text_labels.append((lbl_title, "bg"))

        lbl_by = tk.Label(title_wrap, text=" by roihan123", font=("Segoe UI", 8), bd=0)
        lbl_by.pack(side="left", pady=(1, 0))
        self._muted_labels.append((lbl_by, "bg"))

        # Theme toggle button (Dark / Light)
        self.btn_theme = self._tonal_btn(top_bar, "Light", self._toggle_theme, padx=8, pady=2)
        self.btn_theme.pack(side="right")

        # Single accent swatch dots
        dots_wrap = tk.Frame(top_bar, bd=0, highlightthickness=0)
        dots_wrap.pack(side="right", padx=(0, 8))
        self._bg_frames.append(dots_wrap)

        for hex_col in ACCENT_PRESETS:
            dot = tk.Canvas(dots_wrap, width=16, height=16, bd=0, highlightthickness=0, cursor="hand2")
            dot.pack(side="left", padx=2)
            dot.bind("<Button-1>", lambda _e, c=hex_col: self._set_accent(c))
            self._accent_dots[hex_col] = dot

        # --- Status Card ---
        hdr = self._card(outer, pady=(0, 8))

        hdr_top = tk.Frame(hdr, bd=0, highlightthickness=0)
        hdr_top.pack(fill="x", padx=12, pady=(10, 2))
        self._surface_frames.append(hdr_top)

        self.lbl_state = tk.Label(hdr_top, text="PAUSED", font=("Segoe UI", 13, "bold"), bd=0)
        self.lbl_state.pack(side="left")

        self.lbl_input = tk.Label(hdr_top, text="IDLE", font=("Consolas", 8, "bold"), padx=8, pady=3, bd=0)
        self.lbl_input.pack(side="right")

        self.lbl_btn_pill = tk.Label(hdr_top, text="BTN: --", font=("Consolas", 8, "bold"), padx=8, pady=3, bd=0)
        self.lbl_btn_pill.pack(side="right", padx=(0, 6))

        self.lbl_detail = tk.Label(hdr, text="F8 to start", font=("Segoe UI", 8), anchor="w", bd=0)
        self.lbl_detail.pack(fill="x", padx=12, pady=(0, 10))
        self._muted_labels.append((self.lbl_detail, "surface"))

        # --- Primary Controls (Start/Pause + Stop) ---
        ctrl_row = tk.Frame(outer, bd=0, highlightthickness=0)
        ctrl_row.pack(fill="x", pady=(0, 8))
        self._bg_frames.append(ctrl_row)

        self.btn_toggle = tk.Button(
            ctrl_row,
            text="Start  (F8)",
            command=self.toggle_macro,
            font=("Segoe UI", 10, "bold"),
            relief="flat",
            bd=0,
            highlightthickness=0,
            cursor="hand2",
            pady=8,
        )
        self.btn_toggle.pack(side="left", fill="x", expand=True, padx=(0, 6))

        self.btn_stop = self._tonal_btn(ctrl_row, "Stop (F9)", self.emergency_stop, padx=14, pady=8)
        self.btn_stop.pack(side="right")

        # --- Live Vision Preview & Stats Card ---
        vis = self._card(outer, pady=(0, 8))

        vis_hdr = self._section_header(
            vis,
            "VISION",
            "Live view of your selected boxes.\nUncheck Preview to save a bit of CPU.",
        )

        self.var_preview = tk.BooleanVar(value=True)
        chk_prev = tk.Checkbutton(
            vis_hdr,
            text="Preview",
            variable=self.var_preview,
            command=self._on_preview_toggle,
            font=("Segoe UI", 8),
            bd=0,
            highlightthickness=0,
            cursor="hand2",
        )
        chk_prev.pack(side="right")
        self._check_widgets.append(chk_prev)

        vis_body = tk.Frame(vis, bd=0, highlightthickness=0)
        vis_body.pack(fill="x", padx=12, pady=(0, 10))
        self._surface_frames.append(vis_body)

        left_col = tk.Frame(vis_body, bd=0, highlightthickness=0)
        left_col.pack(side="left", fill="both", expand=True, padx=(0, 10))
        self._surface_frames.append(left_col)

        top_left = tk.Frame(left_col, bd=0, highlightthickness=0)
        top_left.pack(fill="x", pady=(0, 8))
        self._surface_frames.append(top_left)

        self.lbl_btn_img = tk.Label(
            top_left,
            text="BTN",
            width=12,
            height=6,
            font=("Consolas", 8),
            bd=0,
            highlightthickness=0,
        )
        self.lbl_btn_img.pack(side="left", padx=(0, 10))
        self._alt_frames.append(self.lbl_btn_img)

        stats_col = tk.Frame(top_left, bd=0, highlightthickness=0)
        stats_col.pack(side="left", fill="y")
        self._surface_frames.append(stats_col)

        self.lbl_stats = tk.Label(
            stats_col,
            text="Casts     0\nHooks     0\nCatches   0\nRate     --/hr\nLoop     -- Hz",
            font=("Consolas", 8),
            justify="left",
            anchor="w",
            bd=0,
        )
        self.lbl_stats.pack(anchor="w")
        self._text_labels.append((self.lbl_stats, "surface"))

        btn_rst = self._tonal_btn(stats_col, "Reset", self.engine.reset_stats, padx=8, pady=2)
        btn_rst.pack(anchor="w", pady=(6, 0))

        self.lbl_cast_img = tk.Label(
            left_col,
            text="CAST BAR",
            width=30,
            height=2,
            font=("Consolas", 8),
            bd=0,
            highlightthickness=0,
        )
        self.lbl_cast_img.pack(anchor="w", pady=(4, 0))
        self._alt_frames.append(self.lbl_cast_img)

        self.lbl_bar_img = tk.Label(
            vis_body,
            text="FISH\nBAR",
            width=11,
            height=13,
            font=("Consolas", 8),
            bd=0,
            highlightthickness=0,
        )
        self.lbl_bar_img.pack(side="right")
        self._alt_frames.append(self.lbl_bar_img)

        # --- Calibration Card ---
        cal = self._card(outer, pady=(0, 8))

        self._section_header(
            cal,
            "REGIONS",
            "Press a hotkey to freeze your screen and drag a box.\nF7 & F6 are required. F5 & F4 are optional.",
        )

        def _cal_row(btn_text: str, cmd) -> tk.Label:
            row = tk.Frame(cal, bd=0, highlightthickness=0)
            row.pack(fill="x", padx=12, pady=3)
            self._surface_frames.append(row)
            b = self._tonal_btn(row, btn_text, cmd, width=18, pady=4, padx=8)
            b.pack(side="left")
            lbl = tk.Label(row, text="--", font=("Consolas", 8), bd=0)
            lbl.pack(side="right")
            return lbl

        self.lbl_btn_rect = _cal_row("Button   [F7]", self.select_button_region)
        self.lbl_bar_rect = _cal_row("Fish Bar [F6]", self.select_bar_region)
        self.lbl_cast_rect = _cal_row("Cast Bar [F5]", self.select_cast_bar_region)
        self.lbl_card_rect = _cal_row("Catch    [F4]", self.select_catch_card_region)

        spacer = tk.Frame(cal, height=6, bd=0, highlightthickness=0)
        spacer.pack(fill="x")
        self._surface_frames.append(spacer)

        # --- Tuning Card ---
        tune = self._card(outer, pady=(0, 8))

        self._section_header(
            tune,
            "TUNING",
            "Cast Power: release point on the cast bar.\nCast Hold: backup hold time if F5 isn't set.\nDamping: higher = less bounce, lower = faster.\nFish Lead: helps catch fast darting fish.",
        )

        # Segmented Cast Input Mode buttons (Auto | Mouse | Space)
        mode_row = tk.Frame(tune, bd=0, highlightthickness=0)
        mode_row.pack(fill="x", padx=12, pady=(0, 6))
        self._surface_frames.append(mode_row)

        lbl_m = tk.Label(mode_row, text="Cast Input", font=("Segoe UI", 8), bd=0)
        lbl_m.pack(side="left")
        self._text_labels.append((lbl_m, "surface"))

        seg_wrap = tk.Frame(mode_row, bd=0, highlightthickness=0)
        seg_wrap.pack(side="right")
        self._alt_frames.append(seg_wrap)

        for label, key in CAST_MODES:
            b = tk.Button(
                seg_wrap,
                text=label,
                command=lambda k=key: self._set_cast_mode(k),
                font=("Segoe UI", 8, "bold"),
                relief="flat",
                bd=0,
                highlightthickness=0,
                cursor="hand2",
                padx=9,
                pady=3,
            )
            b.pack(side="left")
            self._mode_buttons[key] = b

        self._add_slider(tune, "Cast Power", "cast_target_pct", 0.50, 0.99, 0.01, "%", 100.0)
        self._add_slider(tune, "Cast Hold", "cast_hold_sec", 0.25, 2.50, 0.05, "s", 1.0)
        self._add_slider(tune, "Catch Delay", "post_catch_delay_sec", 0.40, 4.50, 0.10, "s", 1.0)
        self._add_slider(tune, "Damping", "kd_bar", 0.04, 0.28, 0.01, "", 1.0)
        self._add_slider(tune, "Fish Lead", "kd_fish", 0.00, 0.16, 0.01, "", 1.0)

        # Bottom checkboxes
        opts = tk.Frame(tune, bd=0, highlightthickness=0)
        opts.pack(fill="x", padx=12, pady=(6, 10))
        self._surface_frames.append(opts)

        self.var_focus = tk.BooleanVar(value=self.config.require_roblox_focus)
        chk_f = tk.Checkbutton(
            opts,
            text="Roblox only",
            variable=self.var_focus,
            command=lambda: self.engine.update_config(require_roblox_focus=self.var_focus.get()),
            font=("Segoe UI", 8),
            bd=0,
            highlightthickness=0,
            cursor="hand2",
        )
        chk_f.pack(side="left")
        self._check_widgets.append(chk_f)

        self.var_topmost = tk.BooleanVar(value=True)
        chk_t = tk.Checkbutton(
            opts,
            text="On top",
            variable=self.var_topmost,
            command=lambda: self.root.attributes("-topmost", self.var_topmost.get()),
            font=("Segoe UI", 8),
            bd=0,
            highlightthickness=0,
            cursor="hand2",
        )
        chk_t.pack(side="right")
        self._check_widgets.append(chk_t)

        # --- Logging & Discord Card ---
        log_card = self._card(outer, pady=(0, 0))

        log_hdr = self._section_header(
            log_card,
            "DISCORD",
            "Paste a Discord channel Webhook URL to get catch\nphotos & hourly recaps on your phone.\nSave photos keeps up to 100 JPEGs in logs/photos.",
            pady=(9, 4),
        )

        self.lbl_log_status = tk.Label(log_hdr, text="Ready", font=("Segoe UI", 8), bd=0)
        self.lbl_log_status.pack(side="right")
        self._accent_labels.append((self.lbl_log_status, "surface"))

        # Webhook URL input row (masked by default)
        url_row = tk.Frame(log_card, bd=0, highlightthickness=0)
        url_row.pack(fill="x", padx=12, pady=(2, 6))
        self._surface_frames.append(url_row)

        lbl_url = tk.Label(url_row, text="Webhook", font=("Segoe UI", 8), bd=0)
        lbl_url.pack(side="left", padx=(0, 8))
        self._muted_labels.append((lbl_url, "surface"))

        self._webhook_masked = True
        self.var_webhook = tk.StringVar(value=self.config.discord_webhook_url)
        self.ent_webhook = tk.Entry(
            url_row,
            textvariable=self.var_webhook,
            show="•",
            font=("Consolas", 8),
            relief="flat",
            bd=0,
            highlightthickness=0,
        )
        self.ent_webhook.pack(side="left", fill="x", expand=True, ipady=5, padx=(0, 6))
        self._entries.append(self.ent_webhook)
        self.var_webhook.trace_add("write", self._on_webhook_edit)

        self.btn_reveal = self._tonal_btn(url_row, "Show", self._toggle_webhook_mask, padx=8, pady=4)
        self.btn_reveal.pack(side="right")

        # Notification toggles row
        dc_opts = tk.Frame(log_card, bd=0, highlightthickness=0)
        dc_opts.pack(fill="x", padx=12, pady=(0, 6))
        self._surface_frames.append(dc_opts)

        self.var_dc_catches = tk.BooleanVar(value=self.config.discord_send_catches)
        self.var_dc_hourly = tk.BooleanVar(value=self.config.discord_hourly_summary)
        self.var_dc_disc = tk.BooleanVar(value=self.config.discord_disconnect_alert)
        self.var_save_photos = tk.BooleanVar(value=self.config.save_local_photos)

        for txt, var, key in [
            ("Catches", self.var_dc_catches, "discord_send_catches"),
            ("Hourly", self.var_dc_hourly, "discord_hourly_summary"),
            ("DC alert", self.var_dc_disc, "discord_disconnect_alert"),
            ("Save photos", self.var_save_photos, "save_local_photos"),
        ]:
            c = tk.Checkbutton(
                dc_opts,
                text=txt,
                variable=var,
                command=lambda v=var, k=key: self.engine.update_config(**{k: v.get()}),
                font=("Segoe UI", 8),
                bd=0,
                highlightthickness=0,
                cursor="hand2",
            )
            c.pack(side="left", padx=(0, 6))
            self._check_widgets.append(c)

        # Action buttons row (Test | Recap | Logs)
        dc_btns = tk.Frame(log_card, bd=0, highlightthickness=0)
        dc_btns.pack(fill="x", padx=12, pady=(0, 10))
        self._surface_frames.append(dc_btns)

        self._tonal_btn(dc_btns, "Test", self._on_test_webhook, padx=12, pady=4).pack(
            side="left", padx=(0, 6)
        )
        self._tonal_btn(dc_btns, "Recap", self._on_send_recap, padx=12, pady=4).pack(
            side="left", padx=(0, 6)
        )
        self._tonal_btn(dc_btns, "Logs", self._on_open_logs, padx=12, pady=4).pack(side="right")

    def _add_slider(
        self,
        parent: tk.Frame,
        label: str,
        key: str,
        lo: float,
        hi: float,
        step: float,
        unit: str,
        scale_display: float,
    ) -> None:
        row = tk.Frame(parent, bd=0, highlightthickness=0)
        row.pack(fill="x", padx=12, pady=2)
        self._surface_frames.append(row)

        top = tk.Frame(row, bd=0, highlightthickness=0)
        top.pack(fill="x")
        self._surface_frames.append(top)

        val = float(getattr(self.config, key))
        fmt = "{:.0f}" if (step * scale_display) >= 1.0 else "{:.2f}"

        lbl = tk.Label(top, text=label, font=("Segoe UI", 8), bd=0)
        lbl.pack(side="left")
        self._text_labels.append((lbl, "surface"))

        val_lbl = tk.Label(top, text=f"{fmt.format(val * scale_display)}{unit}", font=("Consolas", 8, "bold"), bd=0)
        val_lbl.pack(side="right")
        self._accent_labels.append((val_lbl, "surface"))

        def _changed(v: float) -> None:
            val_lbl.config(text=f"{fmt.format(v * scale_display)}{unit}")
            self.engine.update_config(save=False, **{key: v})
            self._schedule_save()

        slider = FlatSlider(row, lo, hi, step, val, _changed)
        slider.pack(fill="x", pady=(1, 2))
        self._sliders.append(slider)

    # ------------------------------------------------------------------
    # Theme & Accent Engine (Pure Tonal + 1 Accent Color)
    # ------------------------------------------------------------------

    def _toggle_theme(self) -> None:
        self._theme_name = "light" if self._theme_name == "dark" else "dark"
        self.engine.update_config(theme=self._theme_name)
        self._apply_theme()

    def _set_accent(self, hex_col: str) -> None:
        self._accent = hex_col
        self.engine.update_config(accent=hex_col)
        self._apply_theme()

    def _apply_theme(self) -> None:
        t = THEMES[self._theme_name]
        acc = self._accent

        self.root.configure(bg=t["bg"])
        self._canvas.configure(bg=t["bg"])
        self._vscroll.set_theme(t["bg"], t["surface_hover"], acc)
        self.btn_theme.config(text="Light" if self._theme_name == "dark" else "Dark")

        for f in self._bg_frames:
            f.configure(bg=t["bg"])
        for f in self._surface_frames:
            f.configure(bg=t["surface"])
        for f in self._alt_frames:
            f.configure(bg=t["surface_alt"])

        for lbl, role in self._text_labels:
            lbl.configure(bg=t[role], fg=t["text"])
        for lbl, role in self._muted_labels:
            lbl.configure(bg=t[role], fg=t["muted"])
        for lbl, role in self._accent_labels:
            lbl.configure(bg=t[role], fg=acc)

        for btn in self._tonal_buttons:
            btn.configure(
                bg=t["surface_alt"],
                fg=t["text"],
                activebackground=t["surface_hover"],
                activeforeground=t["text"],
            )

        for chk in self._check_widgets:
            chk.configure(
                bg=t["surface"],
                fg=t["muted"],
                selectcolor=t["surface_alt"],
                activebackground=t["surface"],
                activeforeground=t["text"],
            )

        for ent in self._entries:
            ent.configure(
                bg=t["surface_alt"],
                fg=t["text"],
                insertbackground=t["text"],
                selectbackground=acc,
                selectforeground=t["on_accent"],
            )

        for s in self._sliders:
            s.set_theme(t["surface"], t["surface_alt"], acc, t["text"])

        for icon in self._info_icons:
            icon.set_theme(t["surface"], t["muted"], acc, t["surface_alt"], t["text"])

        # Accent swatch dots
        for hex_col, dot in self._accent_dots.items():
            dot.configure(bg=t["bg"])
            dot.delete("all")
            if hex_col == acc:
                dot.create_oval(1, 1, 15, 15, fill=t["text"], outline="")
                dot.create_oval(3, 3, 13, 13, fill=hex_col, outline="")
            else:
                dot.create_oval(3, 3, 13, 13, fill=hex_col, outline="")

        self._style_cast_mode_buttons()
        self._refresh_region_labels()

        # Tint header 123 logo cleanly to white (dark mode) or black (light mode)
        logo_p = _get_resource_path("assets/logo_transparent.png")
        tinted = _make_tinted_logo(logo_p, 20, t["text"])
        if tinted is not None:
            self._header_logo_photo = tinted
            self.lbl_logo.configure(image=self._header_logo_photo, bg=t["bg"])

        # Match native Windows title bar to Dark/Light theme
        self.root.update_idletasks()
        set_window_dark_titlebar(self.root.winfo_id(), self._theme_name == "dark")

    def _style_cast_mode_buttons(self) -> None:
        t = THEMES[self._theme_name]
        cur = self.config.cast_input_mode
        for key, b in self._mode_buttons.items():
            if key == cur:
                b.configure(
                    bg=self._accent,
                    fg=t["on_accent"],
                    activebackground=self._accent,
                    activeforeground=t["on_accent"],
                )
            else:
                b.configure(
                    bg=t["surface_alt"],
                    fg=t["muted"],
                    activebackground=t["surface_hover"],
                    activeforeground=t["text"],
                )

    def _set_cast_mode(self, key: str) -> None:
        self.engine.update_config(cast_input_mode=key)
        self._style_cast_mode_buttons()

    # ------------------------------------------------------------------
    # Responsive Window Sizing & Smooth Scrolling
    # ------------------------------------------------------------------

    def _fit_window_to_screen(self) -> None:
        """Size and position the window cleanly inside the monitor work area
        so smaller displays / higher Windows DPI scaling never clip the bottom."""
        self.root.update_idletasks()
        try:
            wx, wy, ww, wh = get_work_area_rect()
        except Exception:
            wx, wy = 0, 0
            ww = max(640, self.root.winfo_screenwidth())
            wh = max(480, self.root.winfo_screenheight() - 60)

        req_w = max(380, self._content_host.winfo_reqwidth() + 12)
        req_h = max(420, self._content_host.winfo_reqheight())

        # Reserve space for the native title bar and window borders
        max_w = max(320, ww - 24)
        max_h = max(340, wh - 56)

        init_w = min(req_w, max_w)
        init_h = min(req_h, max_h)
        min_w = min(350, max_w)
        min_h = min(380, max_h)

        self.root.minsize(min_w, min_h)

        pos_x = wx + max(8, min(ww - init_w - 16, (ww - init_w) // 2))
        pos_y = wy + max(8, (wh - init_h - 36) // 2)
        self.root.geometry(f"{init_w}x{init_h}{pos_x:+d}{pos_y:+d}")
        self.root.after(20, self._sync_scrollregion)

    def _on_canvas_configure(self, event: tk.Event) -> None:
        if event.width > 1:
            self._canvas.itemconfigure(self._canvas_win, width=event.width)
            self.lbl_detail.configure(wraplength=max(200, event.width - 42))
        self._sync_scrollregion()

    def _on_content_configure(self, _event: tk.Event) -> None:
        self._sync_scrollregion()

    def _sync_scrollregion(self) -> None:
        bbox = self._canvas.bbox("all")
        if not bbox:
            return
        self._canvas.configure(scrollregion=bbox)
        content_h = bbox[3] - bbox[1]
        view_h = self._canvas.winfo_height()
        if view_h > 1 and content_h <= view_h:
            self._canvas.yview_moveto(0.0)
            self._vscroll.set(0.0, 1.0)
        else:
            lo, hi = self._canvas.yview()
            self._vscroll.set(lo, hi)

    def _on_canvas_yscroll(self, first: str, last: str) -> None:
        self._vscroll.set(float(first), float(last))

    def _on_scrollbar_move(self, *args) -> None:
        self._canvas.yview(*args)

    def _on_mousewheel(self, event: tk.Event) -> None:
        if self._overlay_open or not self._vscroll.needs_scroll:
            return
        if getattr(event, "num", None) == 4:
            step = -2
        elif getattr(event, "num", None) == 5:
            step = 2
        else:
            delta = getattr(event, "delta", 0)
            if delta == 0:
                return
            mag = max(1, abs(delta) // 40)
            step = -mag if delta > 0 else mag
        self._canvas.yview_scroll(step, "units")

    # ------------------------------------------------------------------
    # Actions & Calibration
    # ------------------------------------------------------------------

    def _on_preview_toggle(self) -> None:
        self.engine.set_preview_enabled(self.var_preview.get())

    def _refresh_region_labels(self) -> None:
        t = THEMES[self._theme_name]
        acc = self._accent

        def _fmt(lbl: tk.Label, rect: Optional[list[int]], empty_txt: str) -> None:
            if rect:
                x, y, w, h = rect
                lbl.config(text=f"{w}x{h} @ {x},{y}", bg=t["surface"], fg=acc)
            else:
                lbl.config(text=empty_txt, bg=t["surface"], fg=t["muted"])

        _fmt(self.lbl_btn_rect, self.config.button_rect, "--")
        _fmt(self.lbl_bar_rect, self.config.bar_rect, "--")
        _fmt(self.lbl_cast_rect, self.config.cast_bar_rect, "Optional")
        _fmt(self.lbl_card_rect, self.config.catch_card_rect, "Auto")

    def _schedule_save(self) -> None:
        if self._save_timer_id is not None:
            try:
                self.root.after_cancel(self._save_timer_id)
            except Exception:
                pass
        self._save_timer_id = self.root.after(350, self._flush_save)

    def _flush_save(self) -> None:
        self._save_timer_id = None
        self.engine.save_config()

    def _launch_overlay(self, prompt: str, config_key: str) -> None:
        if self._overlay_open:
            return
        self.engine.stop()
        self._overlay_open = True
        self.root.withdraw()

        def _open() -> None:
            def _done(rect: Optional[Rect]) -> None:
                self._overlay_open = False
                self.root.deiconify()
                self.root.lift()
                if rect is not None:
                    self.engine.update_config(**{config_key: list(rect)})
                    self._refresh_region_labels()

            RegionSelectorOverlay(
                self.root,
                prompt=prompt,
                accent_color=self._accent,
                on_selected=_done,
            )

        self.root.after(60, _open)

    def select_button_region(self) -> None:
        self._launch_overlay(
            prompt="Box the CAST / HOOK button",
            config_key="button_rect",
        )

    def select_bar_region(self) -> None:
        self._launch_overlay(
            prompt="Box the blue FISH ON! bar",
            config_key="bar_rect",
        )

    def select_cast_bar_region(self) -> None:
        self._launch_overlay(
            prompt="Box the cast power bar",
            config_key="cast_bar_rect",
        )

    def select_catch_card_region(self) -> None:
        self._launch_overlay(
            prompt="Box the catch card",
            config_key="catch_card_rect",
        )

    def _on_webhook_edit(self, *_args) -> None:
        self.engine.update_config(save=False, discord_webhook_url=self.var_webhook.get().strip())
        self._schedule_save()

    def _toggle_webhook_mask(self) -> None:
        self._webhook_masked = not self._webhook_masked
        self.ent_webhook.configure(show="•" if self._webhook_masked else "")
        self.btn_reveal.configure(text="Show" if self._webhook_masked else "Hide")

    def _on_test_webhook(self) -> None:
        self.lbl_log_status.config(text="Sending test...")

        def _worker() -> None:
            ok, msg = self.engine.test_discord_webhook()
            self.root.after(0, lambda: self.lbl_log_status.config(text=msg if ok else f"Err: {msg}"))

        threading.Thread(target=_worker, daemon=True).start()

    def _on_send_recap(self) -> None:
        self.engine.send_recap_now()
        self.lbl_log_status.config(text="Recap queued")

    def _on_open_logs(self) -> None:
        logs_dir = self.engine.telemetry.logs_dir
        logs_dir.mkdir(parents=True, exist_ok=True)
        try:
            os.startfile(str(logs_dir))
        except Exception:
            pass

    def toggle_macro(self) -> None:
        if self._overlay_open:
            return
        ok, msg = self.engine.toggle()
        if not ok and not self.engine.is_calibrated():
            self.lbl_detail.config(text=msg)

    def emergency_stop(self) -> None:
        self.engine.stop()

    # ------------------------------------------------------------------
    # Periodic UI Refresh (~18 FPS)
    # ------------------------------------------------------------------

    def _poll_ui(self) -> None:
        t = THEMES[self._theme_name]
        acc = self._accent
        snap = self.engine.get_snapshot()

        # State headline (accent when active, muted when paused)
        state_fg = acc if snap.running and snap.state != "WAIT_FOCUS" else t["muted"]
        self.lbl_state.config(text=snap.state, bg=t["surface"], fg=state_fg)
        self.lbl_detail.config(text=snap.detail)

        # Live detected button pill (CAST / REEL IN / HOOK! / REEL / NONE)
        btn_txt_map = {
            "CAST": "CAST",
            "REEL_IN": "REEL IN",
            "HOOK": "HOOK!",
            "REEL": "REEL",
            "BUSY": "...",
            "NONE": "--",
        }
        b_disp = btn_txt_map.get(snap.button_label, snap.button_label)
        if snap.button_label == "HOOK":
            self.lbl_btn_pill.config(text=f"BTN: {b_disp}", bg=acc, fg=t["on_accent"])
        elif snap.button_label != "NONE":
            self.lbl_btn_pill.config(text=f"BTN: {b_disp}", bg=t["surface_alt"], fg=t["text"])
        else:
            self.lbl_btn_pill.config(text="BTN: --", bg=t["surface_alt"], fg=t["muted"])

        # Live input pill
        if snap.holding_space:
            self.lbl_input.config(text="SPACE ▲", bg=acc, fg=t["on_accent"])
        elif snap.holding_mouse:
            self.lbl_input.config(text="MOUSE ●", bg=acc, fg=t["on_accent"])
        else:
            self.lbl_input.config(text="IDLE", bg=t["surface_alt"], fg=t["muted"])

        # Primary Start / Pause button (single accent when idle, tonal lift when running)
        if snap.running:
            self.btn_toggle.config(
                text="Pause  (F8)",
                bg=t["surface_alt"],
                fg=t["text"],
                activebackground=t["surface_hover"],
                activeforeground=t["text"],
            )
        else:
            self.btn_toggle.config(
                text="Start  (F8)",
                bg=acc,
                fg=t["on_accent"],
                activebackground=acc,
                activeforeground=t["on_accent"],
            )

        fps_str = f"{snap.fps:.0f} Hz" if snap.fps > 1 else "-- Hz"
        rate_str = f"{snap.hourly_rate:.0f}/hr" if snap.hourly_rate > 0 else "--/hr"
        self.lbl_stats.config(
            text=(
                f"Casts     {snap.casts}\n"
                f"Hooks     {snap.hooks}\n"
                f"Catches   {snap.catches}\n"
                f"Rate      {rate_str}\n"
                f"Loop      {fps_str}"
            )
        )
        self.lbl_log_status.config(text=snap.telemetry_status)

        if self.var_preview.get():
            if snap.button_preview is not None:
                self._btn_photo = ImageTk.PhotoImage(Image.fromarray(snap.button_preview))
                self.lbl_btn_img.config(image=self._btn_photo, text="", width=96, height=96)
            if snap.bar_preview is not None:
                self._bar_photo = ImageTk.PhotoImage(Image.fromarray(snap.bar_preview))
                self.lbl_bar_img.config(image=self._bar_photo, text="", width=84, height=210)
            if snap.cast_preview is not None:
                self._cast_photo = ImageTk.PhotoImage(Image.fromarray(snap.cast_preview))
                self.lbl_cast_img.config(image=self._cast_photo, text="", width=220, height=36)

        self.root.after(55, self._poll_ui)

    def _on_close(self) -> None:
        for icon in self._info_icons:
            icon.hide_tip()
        for seq in ("<MouseWheel>", "<Button-4>", "<Button-5>"):
            try:
                self.root.unbind_all(seq)
            except Exception:
                pass
        self.hotkeys.stop()
        self.engine.shutdown()
        self.root.destroy()

    def run(self) -> None:
        self.root.mainloop()


if __name__ == "__main__":
    FishingMacroApp().run()
