"""Renders the 图云 app mark and exports every size the web app and Android need.

The mark is drawn geometrically instead of being cropped from a bitmap, so it stays crisp at
32x32 and has no watermark/background to clean up. Colours match the product palette:

    plate  #141A24   cloud  #4C8DFF   mesh  #8FE3FF   sweep  #F0B429

Outputs (relative to the repository root):
    webrtc-sfu-module-web/public/{logo.png, logo-192.png, favicon.png, apple-touch-icon.png}
    webrtc-sfu-module-web/src/assets/logo.png
    webrtc-sfu-module-android/app/src/main/res/mipmap-*/{ic_launcher,ic_launcher_round}.png
    webrtc-sfu-module-android/app/src/main/res/mipmap-*/ic_launcher_foreground.png
    webrtc-sfu-module-android/app/src/main/res/drawable/logo.png

    python tools/export_logo.py
"""

from math import cos, radians, sin
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw

ROOT = Path(__file__).resolve().parents[1]
BASE = 2048  # drawn large, downscaled with LANCZOS for every target size

PLATE = (20, 26, 36, 255)
CLOUD = (76, 141, 255, 255)
MESH = (143, 227, 255, 255)
SWEEP = (240, 180, 41, 255)


def _plate_mask(size: int, radius: float = 0.22) -> Image.Image:
    mask = Image.new("L", (size, size), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, size - 1, size - 1], radius=int(size * radius), fill=255)
    return mask


def _plate(size: int, radius: float = 0.22) -> Image.Image:
    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    out.paste(Image.new("RGBA", (size, size), PLATE), (0, 0), _plate_mask(size, radius))
    return out


def _cloud_mask(size: int) -> Image.Image:
    mask = Image.new("L", (size, size), 0)
    draw = ImageDraw.Draw(mask)
    s = size
    draw.ellipse([s * 0.270, s * 0.460, s * 0.500, s * 0.690], fill=255)  # left lobe
    draw.ellipse([s * 0.345, s * 0.345, s * 0.655, s * 0.655], fill=255)  # top lobe
    draw.ellipse([s * 0.500, s * 0.460, s * 0.730, s * 0.690], fill=255)  # right lobe
    draw.rounded_rectangle([s * 0.385, s * 0.520, s * 0.615, s * 0.690], radius=int(s * 0.085), fill=255)
    return mask


def _sweep(size: int) -> Image.Image:
    layer = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(layer)
    s = size
    box = [s * 0.245, s * 0.245, s * 0.755, s * 0.755]
    width = int(s * 0.032)
    # 200°..340° sweeps over the cloud's right shoulder.
    draw.arc(box, start=200, end=340, fill=SWEEP, width=width)
    for angle in (200, 340):
        cx, cy = s * 0.5, s * 0.5
        r = s * 0.255
        px, py = cx + r * cos(radians(angle)), cy + r * sin(radians(angle))
        draw.ellipse([px - width / 2, py - width / 2, px + width / 2, py + width / 2], fill=SWEEP)
    return layer


def _mesh(size: int) -> Image.Image:
    """A sparse triangle lattice, the visual shorthand for a reconstructed point cloud."""
    layer = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(layer)
    s = size
    rows = [0.470, 0.525, 0.580, 0.635]
    spacing = s * 0.058
    grid = []
    for index, y in enumerate(rows):
        offset = 0.0 if index % 2 == 0 else spacing / 2
        row = []
        x = s * 0.315 + offset
        while x < s * 0.690:
            row.append((x, s * y))
            x += spacing
        grid.append(row)

    line_width = max(1, int(s * 0.0032))
    for row_a, row_b in zip(grid, grid[1:]):
        for point in row_a:
            for target in row_b:
                if abs(target[0] - point[0]) <= spacing * 0.8:
                    draw.line([point, target], fill=MESH, width=line_width)
    for row in grid:
        for left, right in zip(row, row[1:]):
            draw.line([left, right], fill=MESH, width=line_width)

    radius = s * 0.0085
    for row in grid:
        for x, y in row:
            draw.ellipse([x - radius, y - radius, x + radius, y + radius], fill=MESH)
    return layer


def _mark(size: int, mesh: bool = True) -> Image.Image:
    """Cloud + sweep + lattice on transparency, no plate: the adaptive-icon layer."""
    layer = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    layer.alpha_composite(_sweep(size))
    fill = Image.new("RGBA", (size, size), CLOUD)
    clear = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    layer.alpha_composite(Image.composite(fill, clear, _cloud_mask(size)))
    if mesh:
        lattice = _mesh(size)
        lattice.putalpha(ImageChops.multiply(lattice.getchannel("A"), _cloud_mask(size)))
        layer.alpha_composite(lattice)
    return layer


def build(size: int = BASE, mesh: bool = True, circular: bool = False, zoom: float = 1.0) -> Image.Image:
    radius = 0.5 if circular else 0.22
    image = _plate(size, radius)
    mark = _mark(size, mesh)
    if zoom != 1.0:
        inner = int(size * zoom)
        scaled = mark.resize((inner, inner), Image.Resampling.LANCZOS)
        mark = Image.new("RGBA", (size, size), (0, 0, 0, 0))
        mark.alpha_composite(scaled, ((size - inner) // 2, (size - inner) // 2))
    image.alpha_composite(mark)
    if zoom != 1.0:  # an enlarged mark must not spill past the plate silhouette
        image.putalpha(ImageChops.multiply(image.getchannel("A"), _plate_mask(size, radius)))
    return image


def _adaptive_foreground(size: int = BASE) -> Image.Image:
    """Adaptive icons crop the outer quarter, so the mark is fitted to the 66 dp safe circle."""
    mark = _mark(size)
    mark = mark.crop(mark.getbbox())
    target = int(size * 0.62)  # ~67 dp of the 108 dp canvas
    scale = target / max(mark.size)
    mark = mark.resize(
        (max(1, round(mark.width * scale)), max(1, round(mark.height * scale))),
        Image.Resampling.LANCZOS,
    )
    canvas = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    canvas.alpha_composite(mark, ((size - mark.width) // 2, (size - mark.height) // 2))
    return canvas


def _save(image: Image.Image, path: Path, size: int) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    image.resize((size, size), Image.Resampling.LANCZOS).save(path, optimize=True)
    print("wrote", path.relative_to(ROOT), size)


def main() -> None:
    full = build(BASE, mesh=True)
    simple = build(BASE, mesh=False, zoom=1.26)  # favicon: no lattice below ~48 px, bolder mark

    web = ROOT / "webrtc-sfu-module-web" / "public"
    _save(full, web / "logo.png", 512)
    _save(full, web / "logo-192.png", 192)
    _save(full, web / "apple-touch-icon.png", 180)
    _save(simple, web / "favicon.png", 32)
    _save(full, ROOT / "webrtc-sfu-module-web" / "src" / "assets" / "logo.png", 512)

    res = ROOT / "webrtc-sfu-module-android" / "app" / "src" / "main" / "res"
    launcher = {
        "mipmap-mdpi": 48,
        "mipmap-hdpi": 72,
        "mipmap-xhdpi": 96,
        "mipmap-xxhdpi": 144,
        "mipmap-xxxhdpi": 192,
    }
    round_full = build(BASE, mesh=True, circular=True)
    for folder, size in launcher.items():
        _save(full, res / folder / "ic_launcher.png", size)
        _save(round_full, res / folder / "ic_launcher_round.png", size)

    # The adaptive icon supplies its own background, so the foreground is the plate-less mark.
    foreground = _adaptive_foreground()

    adaptive = {
        "mipmap-mdpi": 108,
        "mipmap-hdpi": 162,
        "mipmap-xhdpi": 216,
        "mipmap-xxhdpi": 324,
        "mipmap-xxxhdpi": 432,
    }
    for folder, size in adaptive.items():
        _save(foreground, res / folder / "ic_launcher_foreground.png", size)

    # In-app branding on the Android splash/dashboard must match the launcher icon.
    _save(full, res / "drawable" / "logo.png", 512)


if __name__ == "__main__":
    main()
