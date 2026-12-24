from PIL import Image, ImageDraw, ImageFilter, ImageFont

S = 1024
img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
bg = Image.new("RGBA", (S, S), (0, 0, 0, 0))
px = bg.load()
for y in range(S):
    t = y / S
    r = int(10 + 20 * t)
    g = int(16 + 26 * t)
    b = int(28 + 60 * t)
    for x in range(S):
        px[x, y] = (r, g, b, 255)
mask = Image.new("L", (S, S), 0)
d = ImageDraw.Draw(mask)
d.rounded_rectangle([0, 0, S - 1, S - 1], radius=230, fill=255)
img.paste(bg, (0, 0), mask)

glow = Image.new("RGBA", (S, S), (0, 0, 0, 0))
gd = ImageDraw.Draw(glow)
gd.ellipse([480, -220, 1220, 460], fill=(124, 196, 255, 130))
gd.ellipse([-240, 600, 420, 1260], fill=(167, 139, 250, 120))
glow = glow.filter(ImageFilter.GaussianBlur(140))
img = Image.alpha_composite(img, Image.composite(glow, Image.new("RGBA", (S, S), (0, 0, 0, 0)), mask))

# voice bars
bars = Image.new("RGBA", (S, S), (0, 0, 0, 0))
bd = ImageDraw.Draw(bars)
heights = [150, 260, 400, 250, 150]
cx = S // 2 - (len(heights) - 1) * 62
for i, h in enumerate(heights):
    x = cx + i * 124
    bd.rounded_rectangle([x - 34, S // 2 - h, x + 34, S // 2 + h], radius=34,
                         fill=(124, 196, 255, 235) if i % 2 == 0 else (196, 181, 253, 235))
img = Image.alpha_composite(img, bars)

# SG wordmark bottom
try:
    font = ImageFont.truetype("/System/Library/Fonts/Supplemental/Arial Black.ttf", 150)
    fd = ImageDraw.Draw(img)
    w = fd.textlength("SAYAGYI", font=font)
    fd.text(((S - w) / 2, S - 250), "SAYAGYI", font=font, fill=(240, 244, 255, 235))
except Exception:
    pass

img.save("icon_master.png")
sizes = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
for k, sz in sizes.items():
    out = img.resize((sz, sz), Image.LANCZOS)
    out.save(f"../app/res/mipmap-{k}/ic_launcher.png")
img.resize((192, 192), Image.LANCZOS).save("../app/assets/www/icon-192.png")
img.resize((512, 512), Image.LANCZOS).save("../app/assets/www/icon-512.png")
img.resize((192, 192), Image.LANCZOS).save("../app/res/drawable/ic_logo.png")
print("icon done")
