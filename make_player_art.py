from PIL import Image, ImageDraw, ImageFont

BG = (7, 9, 13)
ACCENT = (46, 204, 163)
SURF = (21, 27, 38)


def font(size, bold=True):
    for name in ("segoeuib.ttf", "arialbd.ttf", "arial.ttf"):
        try:
            return ImageFont.truetype(name, size)
        except Exception:
            continue
    return ImageFont.load_default()


def rounded(size, radius, fill):
    img = Image.new("RGBA", size, (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle([0, 0, size[0] - 1, size[1] - 1], radius=radius, fill=fill)
    return img


def icon():
    s = 512
    img = rounded((s, s), 108, BG + (255,))
    d = ImageDraw.Draw(img)
    # play triangle in accent
    d.polygon([(190, 140), (190, 372), (372, 256)], fill=ACCENT + (255,))
    # rounded bar beneath, like a shelf of content
    d.rounded_rectangle([150, 400, 362, 424], radius=12, fill=SURF + (255,))
    img.save("player/app/src/main/res/drawable/icon.png")


def banner():
    w, h = 320, 180
    img = Image.new("RGBA", (w, h), BG + (255,))
    d = ImageDraw.Draw(img)
    # accent glow block
    d.rounded_rectangle([18, 40, 118, 140], radius=22, fill=SURF + (255,))
    d.polygon([(52, 66), (52, 114), (94, 90)], fill=ACCENT + (255,))
    d.text((132, 68), "BIZZFY", font=font(30), fill=(238, 242, 248, 255))
    d.text((134, 106), "PLAYER", font=font(18), fill=ACCENT + (255,))
    img.save("player/app/src/main/res/drawable/banner.png")


icon()
banner()
print("written")
