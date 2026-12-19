"""Render the bottom-left driver control screen textures and a state preview.

Geometry is expressed in the 552 x 304 reference panel space (measured from the
800 x 450 design mock-ups); textures are written at 2x with 4x supersampling.
"""
from pathlib import Path
import math
from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "src/main/resources/assets/lccmtr"
FONT_DIR = ASSETS / "font"
OUT = ASSETS / "textures/gui"
K = 2          # texture pixels per reference unit
SS = 4         # supersampling for antialiasing

W, H = 552, 304
PANEL = (64, 64, 64, 230)
WHITE = (255, 255, 255, 255)
BLUE = (71, 115, 203, 255)
ORANGE = (238, 130, 47, 255)
YELLOW = (255, 192, 0, 255)
RED = (191, 0, 0, 255)
LIMIT_RED = (255, 0, 0, 255)
GREEN = (0, 172, 71, 255)
DOOR_GREEN = (7, 178, 84, 255)
GRAY = (191, 191, 191, 255)

# (x, y, width, height, radius) in reference units.
STATUS = (332, 16, 111, 64, 14)
GEAR = (451, 16, 80, 64, 14)
ATO = (451, 90, 80, 28, 8)
MANUAL = (451, 125, 80, 29, 8)
TEMP_STOP = (333, 91, 110, 27, 8)
DOOR_L = (21, 147, 81, 29, 8)
DOOR_R = (105, 147, 81, 29, 8)
LIMIT_OUT = (103, 23, 64, 36, 8)
LIMIT_IN = (107, 27, 56, 28, 5)


def rect(draw, box, fill, s):
    x, y, w, h, r = box
    draw.rounded_rectangle((x * s, y * s, (x + w) * s - 1, (y + h) * s - 1), radius=r * s, fill=fill)


def font(bold, size, s):
    name = "misans_bold.ttf" if bold else "misans_regular.ttf"
    return ImageFont.truetype(str(FONT_DIR / name), round(size * s))


def text(draw, s, value, cx, cy, size, color, bold=False, left=None, max_width=None, squeeze=False):
    f = font(bold, size, s)
    box = draw.textbbox((0, 0), value, font=f)
    tw = box[2] - box[0]
    if max_width is not None and tw > max_width * s and squeeze:
        return  # squeezed text is drawn by the Java renderer; preview keeps it clipped
    x = left * s if left is not None else cx * s - tw / 2 - box[0]
    draw.text((x - box[0], cy * s - (box[1] + box[3]) / 2), value, font=f, fill=color)


def base_panel(s, blank=False):
    im = Image.new("RGBA", (W * s, H * s), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    rect(d, (0, 0, W, H, 14), PANEL, s)
    if blank:
        rect(d, LIMIT_OUT, LIMIT_RED, s)
        rect(d, LIMIT_IN, WHITE, s)
        for box in (STATUS, GEAR, ATO, MANUAL, DOOR_L, DOOR_R):
            rect(d, box, WHITE, s)
        text(d, s, "KM/H", 113, 67, 16, WHITE, left=113)
    return im


def render_state(speed="48", limit="80", status="运行", status_color=BLUE, gear="P3", gear_color=BLUE,
                 ato=True, manual=False, temp_stop=False, doors=("左门开", "右门开"),
                 speed_color=WHITE, info=(("线路名", "交路名"), ("开往", "站名"), ("本站", "站名"), ("下一站", "站名")), s=SS):
    im = base_panel(s)
    d = ImageDraw.Draw(im)
    rect(d, STATUS, WHITE, s)
    text(d, s, status, 332 + 111 / 2, 48, 46, status_color)
    if gear is None:
        rect(d, GEAR, RED, s)
        rect(d, (455, 20, 72, 56, 10), GRAY, s)
    else:
        rect(d, GEAR, WHITE, s)
        text(d, s, gear, 451 + 40, 48, 46, gear_color)
    if temp_stop:
        rect(d, TEMP_STOP, WHITE, s)
        text(d, s, "临时停车", 333 + 55, 104, 20, (255, 190, 0, 255))
    if ato:
        rect(d, ATO, WHITE, s)
        text(d, s, "ATO", 451 + 40, 103.5, 26, GREEN)
    elif manual:
        rect(d, MANUAL, WHITE, s)
        text(d, s, "手动驾驶", 451 + 40, 139, 16, YELLOW)
    if doors and "左门开" in doors:
        rect(d, DOOR_L, WHITE, s)
        text(d, s, "左门开", 21 + 40.5, 160, 19, DOOR_GREEN)
    if doors and "右门开" in doors:
        rect(d, DOOR_R, WHITE, s)
        text(d, s, "右门开", 105 + 40.5, 160, 19, DOOR_GREEN)
    # speed digits (squeezed horizontally into 82 units like the reference)
    f = font(False, 67, s)
    box = d.textbbox((0, 0), speed, font=f)
    tw, th = box[2] - box[0], box[3] - box[1]
    lim = 82 * s
    if tw > lim:
        glyph = Image.new("RGBA", (tw, th), (0, 0, 0, 0))
        ImageDraw.Draw(glyph).text((-box[0], -box[1]), speed, font=f, fill=speed_color)
        glyph = glyph.resize((int(lim), th), Image.LANCZOS)
        im.alpha_composite(glyph, (18 * s, int(48.5 * s - th / 2)))
    else:
        d.text((18 * s - box[0], 48.5 * s - (box[1] + box[3]) / 2), speed, font=f, fill=speed_color)
    text(d, s, limit, 103 + 32, 41, 27, LIMIT_RED, bold=True)
    text(d, s, "KM/H", 113, 67, 16, WHITE, left=113)
    row_y = (191, 219, 247, 275)
    for i, (label, value) in enumerate(info):
        text(d, s, label, 24, row_y[i], 24, WHITE, left=24)
        text(d, s, value, 107 if i == 0 else 144, row_y[i], 24, WHITE, left=107 if i == 0 else 144)
    return im.resize((W * K, H * K), Image.LANCZOS)


def save(im, path):
    path.parent.mkdir(parents=True, exist_ok=True)
    im.save(path)


if __name__ == "__main__":
    save(base_panel(SS).resize((W * K, H * K), Image.LANCZOS), OUT / "mtr_drive_hud_base.png")
    save(base_panel(SS, blank=True).resize((W * K, H * K), Image.LANCZOS), OUT / "mtr_drive_hud_blank.png")
    preview = Path(__file__).resolve().parents[1] / "build/drive_hud_preview"
    states = [
        render_state(),
        render_state(status="制动", status_color=ORANGE, gear="B3", gear_color=ORANGE, ato=False, manual=True),
        render_state(status="停车", status_color=ORANGE, gear=None, ato=False, manual=True, doors=("左门开",)),
        render_state(ato=False, manual=True),
        render_state(speed="89", status="超速", status_color=YELLOW, speed_color=YELLOW, ato=False, manual=True),
        render_state(speed="120", status="超速", status_color=RED, speed_color=RED, ato=False, manual=True),
        render_state(status="停车", status_color=ORANGE, gear=None, temp_stop=True, ato=True, doors=()),
    ]
    sheet = Image.new("RGBA", (W * K, H * K * len(states)), (255, 255, 255, 255))
    for i, st in enumerate(states):
        sheet.alpha_composite(st, (0, i * H * K))
    save(sheet, preview / "states.png")
    print("written", OUT)
