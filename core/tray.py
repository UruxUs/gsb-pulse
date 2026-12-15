"""Windows System Tray & high-craft supersampled application icon generator."""

from __future__ import annotations

import math
import threading
from typing import Any, Callable

from PIL import Image, ImageDraw, ImageFilter
import pystray


STATUS_COLORS = {
    "connected": ((16, 185, 129), (6, 78, 59)),          # Emerald
    "connected_no_portal": ((16, 185, 129), (6, 78, 59)),
    "authenticated_limited": ((56, 189, 248), (12, 74, 110)),
    "connecting": ((245, 158, 11), (120, 53, 15)),        # Amber
    "portal_login_needed": ((245, 158, 11), (120, 53, 15)),
    "online_non_gsb": ((99, 102, 241), (49, 46, 129)),    # Indigo
    "offline": ((239, 68, 68), (127, 29, 29)),            # Crimson
}


def _lerp_color(c1: tuple[int, int, int], c2: tuple[int, int, int], t: float) -> tuple[int, int, int]:
    return (
        int(c1[0] + (c2[0] - c1[0]) * t),
        int(c1[1] + (c2[1] - c1[1]) * t),
        int(c1[2] + (c2[2] - c1[2]) * t),
    )


def render_brand_icon(
    size: int = 256,
    accent: tuple[int, int, int] = (16, 185, 129),
    secondary: tuple[int, int, int] = (6, 182, 212),
    tray_mode: bool = False,
) -> Image.Image:
    """Render a 4x supersampled, razor-sharp GSB Pulse squircle icon with Wi-Fi + Pulse mark."""
    S = max(256, size * 4)
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))

    # 1. Squircle mask
    pad = int(S * 0.05)
    radius = int(S * 0.24)
    mask = Image.new("L", (S, S), 0)
    mdraw = ImageDraw.Draw(mask)
    mdraw.rounded_rectangle([pad, pad, S - pad, S - pad], radius=radius, fill=255)

    # 2. Rich deep obsidian + subtle emerald/cyan diagonal ambient gradient
    bg = Image.new("RGBA", (S, S), (9, 15, 26, 255))
    bg_draw = ImageDraw.Draw(bg)
    top_left = (12, 24, 38)
    bot_right = (8, 36, 42)
    for y in range(pad, S - pad):
        t = (y - pad) / max(1, (S - 2 * pad))
        col = _lerp_color(top_left, bot_right, t)
        bg_draw.line([(pad, y), (S - pad, y)], fill=(*col, 255))

    # Soft radial accent glow behind the mark
    glow = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    gdraw = ImageDraw.Draw(glow)
    cx, cy = S // 2, int(S * 0.52)
    gr = int(S * 0.36)
    gdraw.ellipse([cx - gr, cy - gr, cx + gr, cy + gr], fill=(*accent, 75))
    glow = glow.filter(ImageFilter.GaussianBlur(radius=int(S * 0.11)))
    bg = Image.alpha_composite(bg, glow)

    # Apply squircle mask
    squircle = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    squircle.paste(bg, (0, 0), mask)
    img = Image.alpha_composite(img, squircle)

    draw = ImageDraw.Draw(img)

    # 3. Crisp outer glass rim + accent border
    rim_w = max(4, int(S * 0.022))
    draw.rounded_rectangle(
        [pad, pad, S - pad, S - pad],
        radius=radius,
        outline=(*accent, 210 if tray_mode else 160),
        width=rim_w,
    )
    inner_pad = pad + rim_w
    draw.rounded_rectangle(
        [inner_pad, inner_pad, S - inner_pad, S - inner_pad],
        radius=max(8, radius - rim_w),
        outline=(255, 255, 255, 36),
        width=max(2, int(S * 0.008)),
    )

    # 4. Precision Wi-Fi arcs (3-tier or 2-tier for tray readability)
    arc_cx = S // 2
    arc_cy = int(S * 0.64)
    stroke_w = max(8, int(S * (0.068 if tray_mode else 0.056)))

    arcs = (
        (int(S * 0.36), (255, 255, 255, 245)),
        (int(S * 0.24), (209, 250, 229, 240)),
    )
    if not tray_mode:
        arcs = (
            (int(S * 0.37), (255, 255, 255, 245)),
            (int(S * 0.255), _lerp_color((255, 255, 255), secondary, 0.45) + (245,)),
        )

    for r, col in arcs:
        bbox = [arc_cx - r, arc_cy - r, arc_cx + r, arc_cy + r]
        draw.arc(bbox, start=222, end=318, fill=col, width=stroke_w)
        # Round end-caps for each arc
        for deg in (222, 318):
            rad = math.radians(deg)
            ex = arc_cx + r * math.cos(rad)
            ey = arc_cy + r * math.sin(rad)
            cap_r = stroke_w * 0.48
            draw.ellipse([ex - cap_r, ey - cap_r, ex + cap_r, ey + cap_r], fill=col)

    # 5. Signature Pulse / Heartbeat Wave across the lower core
    py = int(S * 0.67)
    pw = max(7, int(S * (0.052 if tray_mode else 0.044)))
    pts = [
        (int(S * 0.22), py),
        (int(S * 0.35), py),
        (int(S * 0.42), int(S * 0.53)),
        (int(S * 0.50), int(S * 0.77)),
        (int(S * 0.58), int(S * 0.47)),
        (int(S * 0.65), py),
        (int(S * 0.78), py),
    ]
    # Soft glow under pulse line
    p_glow = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    pg_draw = ImageDraw.Draw(p_glow)
    pg_draw.line(pts, fill=(*accent, 170), width=int(pw * 2.1), joint="curve")
    p_glow = p_glow.filter(ImageFilter.GaussianBlur(radius=int(S * 0.025)))
    img = Image.alpha_composite(img, p_glow)

    draw = ImageDraw.Draw(img)
    draw.line(pts, fill=(*accent, 255), width=pw, joint="curve")
    for px, ppy in pts:
        cr = pw * 0.45
        draw.ellipse([px - cr, ppy - cr, px + cr, ppy + cr], fill=(*accent, 255))

    # Core bright highlight dot at the pulse peak
    dot_r = max(4, int(S * 0.032))
    draw.ellipse(
        [int(S * 0.58) - dot_r, int(S * 0.47) - dot_r, int(S * 0.58) + dot_r, int(S * 0.47) + dot_r],
        fill=(255, 255, 255, 255),
    )

    return img.resize((size, size), Image.Resampling.LANCZOS)


def make_tray_icon(status: str = "connected", size: int = 64) -> Image.Image:
    primary, _ = STATUS_COLORS.get(status, ((16, 185, 129), (6, 78, 59)))
    return render_brand_icon(size=size, accent=primary, tray_mode=True)


def save_app_ico(output_path: str) -> None:
    """Generate a crisp multi-resolution Windows .ico file for the packaged EXE."""
    base = render_brand_icon(size=256, accent=(16, 185, 129), secondary=(6, 182, 212), tray_mode=False)
    base.save(
        output_path,
        format="ICO",
        sizes=[(256, 256), (128, 128), (64, 64), (48, 48), (32, 32), (16, 16)],
    )


class TrayController:
    def __init__(
        self,
        on_show: Callable[[], None],
        on_connect: Callable[[], None],
        on_disconnect: Callable[[], None],
        on_toggle_warp: Callable[[], None],
        on_quit: Callable[[], None],
    ) -> None:
        self._on_show = on_show
        self._on_connect = on_connect
        self._on_disconnect = on_disconnect
        self._on_toggle_warp = on_toggle_warp
        self._on_quit = on_quit
        self._icon: pystray.Icon | None = None
        self._last_status = ""

    def start(self) -> None:
        menu = pystray.Menu(
            pystray.MenuItem("GSB Pulse'u Aç", lambda icon, item: self._on_show(), default=True),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("Tek Tıkla Bağlan", lambda icon, item: self._on_connect()),
            pystray.MenuItem("Oturumu Sonlandır", lambda icon, item: self._on_disconnect()),
            pystray.MenuItem("Cloudflare WARP Aç / Kapat", lambda icon, item: self._on_toggle_warp()),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("Çıkış", lambda icon, item: self._on_quit()),
        )
        self._icon = pystray.Icon(
            "GSBPulse",
            make_tray_icon("connecting"),
            "GSB Pulse — Başlatılıyor…",
            menu,
        )
        threading.Thread(target=self._icon.run, daemon=True, name="pulse-tray").start()

    def update(self, snapshot: dict[str, Any]) -> None:
        if not self._icon:
            return
        status = snapshot.get("overall_status", "offline")
        portal = snapshot.get("portal") or {}
        primary = portal.get("primary")
        warp_on = (snapshot.get("warp") or {}).get("connected", False)

        lines = ["GSB Pulse"]
        if status == "connected":
            lines.append("Durum: Bağlı" + (" + WARP" if warp_on else ""))
        elif status == "connected_no_portal":
            lines.append("Durum: GSBWIFI Bağlı" + (" + WARP" if warp_on else ""))
        elif status == "portal_login_needed":
            lines.append("Durum: Giriş Bekleniyor")
        elif status == "connecting":
            lines.append("Durum: Bağlanıyor…")
        elif status == "online_non_gsb":
            lines.append("Durum: İnternet Aktif")
        else:
            lines.append("Durum: Çevrimdışı")

        if primary:
            rem_gb = primary["remaining_mb"] / 1024.0
            tot_gb = primary["total_mb"] / 1024.0
            lines.append(f"Kota: {rem_gb:.2f} / {tot_gb:.1f} GB")

        try:
            self._icon.title = "\n".join(lines)[:127]
            if status != self._last_status:
                self._last_status = status
                self._icon.icon = make_tray_icon(status)
        except Exception:
            pass

    def notify(self, title: str, message: str) -> None:
        if self._icon:
            try:
                self._icon.notify(message, title)
            except Exception:
                pass

    def stop(self) -> None:
        if self._icon:
            try:
                self._icon.stop()
            except Exception:
                pass
            self._icon = None
