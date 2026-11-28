#!/usr/bin/env python
"""菜谱配图处理：统一裁切、放大到电视实际需要的尺寸，再做轻微提亮/锐化。

用法：
  python tools/prepare-recipes.py raw <原始图目录>   # 新生成的图 -> app/src/main/assets/recipes/
  python tools/prepare-recipes.py enhance             # 现有图就地提亮锐化（先备份到 .toolchain/gen/old-assets/）

电视右侧大图框的比例是 1280x1024（约 1.25:1），按这个比例出图，屏幕上不做额外裁切，
1280 宽在 1080p 电视上正好是 1:1 的显示宽度，不会因为放大而变糊。
"""
import os
import shutil
import sys

from PIL import Image, ImageEnhance, ImageFilter

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'recipes')
BACKUP = os.path.join(ROOT, '.toolchain', 'gen', 'old-assets')
TARGET_W, TARGET_H = 1280, 1024
QUALITY = 80


def target_size():
    return TARGET_W, TARGET_H


def crop_to_ratio(image, ratio):
    width, height = image.size
    if width / height > ratio:
        keep = int(round(height * ratio))
        left = (width - keep) // 2
        return image.crop((left, 0, left + keep, height))
    keep = int(round(width / ratio))
    top = (height - keep) // 2
    return image.crop((0, top, width, top + keep))


def polish(image):
    """提亮偏暗的图，补一点饱和度和锐度，不改变构图。"""
    grey = image.convert('L')
    histogram = grey.histogram()
    total = sum(histogram) or 1
    running = 0
    mean = 0
    for value, count in enumerate(histogram):
        running += count
        if running * 2 >= total:
            mean = value
            break
    if mean < 95:
        image = ImageEnhance.Brightness(image).enhance(1.0 + min(0.28, (95 - mean) / 260.0))
    image = ImageEnhance.Contrast(image).enhance(1.06)
    image = ImageEnhance.Color(image).enhance(1.10)
    return image


def sharpen(image):
    return image.filter(ImageFilter.UnsharpMask(radius=1.4, percent=115, threshold=3))


def save(image, path):
    image.convert('RGB').save(path, 'JPEG', quality=QUALITY, optimize=True, progressive=True)
    return os.path.getsize(path)


def process_raw(source_dir):
    names = sorted(f for f in os.listdir(source_dir) if f.lower().endswith(('.jpg', '.jpeg', '.png')))
    if not names:
        raise SystemExit('no images in ' + source_dir)
    ratio = TARGET_W / TARGET_H
    total = 0
    for name in names:
        source = os.path.join(source_dir, name)
        target = os.path.join(ASSETS, name.rsplit('.', 1)[0] + '.jpg')
        image = Image.open(source).convert('RGB')
        image = crop_to_ratio(image, ratio)
        image = image.resize(target_size(), Image.LANCZOS)
        image = sharpen(polish(image))
        size = save(image, target)
        total += size
        print('{:<34} {}x{} {:>5.0f}KB'.format(os.path.basename(target), image.width, image.height, size / 1024))
    print('total {:.2f}MB over {} images'.format(total / 1024 / 1024, len(names)))


def process_enhance():
    names = sorted(f for f in os.listdir(ASSETS) if f.lower().endswith('.jpg'))
    os.makedirs(BACKUP, exist_ok=True)
    total = 0
    for name in names:
        target = os.path.join(ASSETS, name)
        backup = os.path.join(BACKUP, name)
        if not os.path.exists(backup):
            shutil.copy2(target, backup)
        image = Image.open(target).convert('RGB')
        source_size = image.size
        image = sharpen(polish(image))
        size = save(image, target)
        total += size
        print('{:<34} {} {:>5.0f}KB'.format(name, source_size, size / 1024))
    print('total {:.2f}MB over {} images'.format(total / 1024 / 1024, len(names)))


if __name__ == '__main__':
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    mode = sys.argv[1]
    if mode == 'raw':
        if len(sys.argv) < 3:
            raise SystemExit('需要原始图目录')
        process_raw(sys.argv[2])
    elif mode == 'enhance':
        process_enhance()
    else:
        raise SystemExit('未知模式: ' + mode)
