from PIL import Image
from pathlib import Path

src = Path(r"C:\Users\xn\.cursor\projects\d-codes-workspace-mayun-webrtc-sfu\assets\mti-sfu-logo.jpg")
img = Image.open(src).convert("RGBA")
bbox = img.getbbox()
if bbox:
	img = img.crop(bbox)

px = img.load()
w, h = img.size
for y in range(h):
	for x in range(w):
		r, g, b, a = px[x, y]
		if r < 18 and g < 18 and b < 22:
			px[x, y] = (0, 0, 0, 0)

web = Path(r"d:\codes\workspace-mayun\webrtc-sfu\webrtc-sfu-module-web\public")
web.mkdir(parents=True, exist_ok=True)
img.resize((512, 512), Image.Resampling.LANCZOS).save(web / "logo.png", optimize=True)
img.resize((192, 192), Image.Resampling.LANCZOS).save(web / "logo-192.png", optimize=True)
img.resize((32, 32), Image.Resampling.LANCZOS).save(web / "favicon.png", optimize=True)
img.resize((180, 180), Image.Resampling.LANCZOS).save(web / "apple-touch-icon.png", optimize=True)

assets = Path(r"d:\codes\workspace-mayun\webrtc-sfu\webrtc-sfu-module-web\src\assets")
assets.mkdir(parents=True, exist_ok=True)
img.resize((512, 512), Image.Resampling.LANCZOS).save(assets / "logo.png", optimize=True)

res = Path(r"d:\codes\workspace-mayun\webrtc-sfu\webrtc-sfu-module-android\app\src\main\res")
densities = {
	"mipmap-mdpi": 48,
	"mipmap-hdpi": 72,
	"mipmap-xhdpi": 96,
	"mipmap-xxhdpi": 144,
	"mipmap-xxxhdpi": 192,
}
for folder, size in densities.items():
	d = res / folder
	d.mkdir(parents=True, exist_ok=True)
	out = img.resize((size, size), Image.Resampling.LANCZOS)
	out.save(d / "ic_launcher.png", optimize=True)
	out.save(d / "ic_launcher_round.png", optimize=True)

drawable = res / "drawable"
drawable.mkdir(parents=True, exist_ok=True)
fg = Image.new("RGBA", (1024, 1024), (0, 0, 0, 0))
logo = img.resize((720, 720), Image.Resampling.LANCZOS)
fg.paste(logo, ((1024 - 720) // 2, (1024 - 720) // 2), logo)
fg.save(drawable / "ic_launcher_foreground.png", optimize=True)

fg_sizes = {
	"mipmap-mdpi": 108,
	"mipmap-hdpi": 162,
	"mipmap-xhdpi": 216,
	"mipmap-xxhdpi": 324,
	"mipmap-xxxhdpi": 432,
}
for folder, size in fg_sizes.items():
	d = res / folder
	fg.resize((size, size), Image.Resampling.LANCZOS).save(d / "ic_launcher_foreground.png", optimize=True)

print("exported", web / "logo.png")
