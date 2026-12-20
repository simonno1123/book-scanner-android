"""生成去除彩色手写笔迹（V-07）的合成测试图。

全部为程序画出的假书页（深色小块代替文字）和程序画出的「笔迹」（随机平滑曲线、下划线、圈、勾），
不含任何真实书籍、案件内容、真实笔迹或真实印章。页面已裁好（整张图就是书页），模拟处理后的成品页。
笔迹按透光墨水画（与底色相乘）：压在黑字上仍是黑色，与真实圆珠笔 / 签字笔接近。
输出：app/src/test/resources/ink/<名称>.jpg、truth.txt，
以及有笔迹的样张的 <名称>.mask.png（笔迹像素为白色）、<名称>.print.png（画笔迹之前的印刷文字像素为白色）、有印章的样张的 <名称>.seal.png（印章像素为白色）。
- truth.txt 每行：名称 期望；期望为 ink（应去除）或 none（必须不改动）。
用法：python3 tools/make_ink_samples.py
"""
import math
import os
import sys

import cv2
import numpy as np

sys.path.insert(0, os.path.dirname(__file__))
from make_straighten_samples import PAPER, H, W, text_page  # noqa: E402

OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "test", "resources", "ink")

# BGR
BLUE = (150, 55, 30)
PALE_BLUE = (205, 135, 95)
RED = (45, 35, 195)
GREEN = (70, 125, 30)
PURPLE = (140, 40, 110)
SEAL_RED = (50, 50, 205)


def ink(img, layer, color):
    """按透光墨水把 layer（0–1）画到 img 上：与底色相乘。"""
    k = np.array(color, np.float32) / 255.0
    a = np.clip(layer, 0, 1)[..., None]
    img *= 1 - a * (1 - k[None, None, :])


def scribble(rng, layer, x0, y0, length, height, thick):
    """一段「手写」：沿 x 前进、上下起伏的平滑曲线，中间偶尔断开（像字与字之间）。"""
    n = max(8, length // 3)
    xs = np.linspace(x0, x0 + length, n)
    phase = rng.uniform(0, 6.28, 3)
    freq = rng.uniform(0.15, 0.35, 3)
    ys = y0 + height * 0.5 * (np.sin(xs * freq[0] + phase[0]) * 0.6 + np.sin(xs * freq[1] + phase[1]) * 0.3
                              + np.sin(xs * freq[2] + phase[2]) * 0.2)
    xs = xs + 3 * np.sin(xs * 0.4 + phase[0])
    pts = np.stack([xs, ys], -1)
    gap_every = int(rng.integers(10, 18))
    for i in range(len(pts) - 1):
        if i % gap_every == gap_every - 1:
            continue
        p0 = tuple(int(v * 4) for v in pts[i])
        p1 = tuple(int(v * 4) for v in pts[i + 1])
        cv2.line(layer, p0, p1, 1.0, thick, cv2.LINE_AA, shift=2)


def note_block(rng, layer, x0, y0, w, lines, line_h=16, thick=2):
    for k in range(lines):
        x = x0
        y = y0 + k * line_h
        while x < x0 + w - 20:
            seg = int(rng.integers(25, 60))
            scribble(rng, layer, x, y, min(seg, x0 + w - x), 9, thick)
            x += seg + int(rng.integers(6, 12))


def underline(layer, lines, idx, thick=2, wobble=1.5, rng=None):
    l, t, r, b, _ = lines[idx]
    y = b + 3
    xs = np.arange(l, r, 4)
    ys = y + wobble * np.sin(xs * 0.05 + (rng.uniform(0, 6) if rng is not None else 0))
    for i in range(len(xs) - 1):
        cv2.line(layer, (int(xs[i] * 4), int(ys[i] * 4)), (int(xs[i + 1] * 4), int(ys[i + 1] * 4)), 1.0, thick,
                 cv2.LINE_AA, shift=2)


def circle_word(layer, cx, cy, ax, ay, thick=2):
    cv2.ellipse(layer, (cx, cy), (ax, ay), 4, 20, 395, 1.0, thick, cv2.LINE_AA)


def check(layer, x, y, s, thick=3):
    cv2.line(layer, (x, y), (x + s // 3, y + s // 2), 1.0, thick, cv2.LINE_AA)
    cv2.line(layer, (x + s // 3, y + s // 2), (x + s, y - s // 2), 1.0, thick, cv2.LINE_AA)


def seal(img, cx, cy, r):
    m = np.zeros(img.shape[:2], np.float32)
    cv2.circle(m, (cx, cy), r, 1.0, 5, cv2.LINE_AA)
    # 五角星
    pts = []
    for k in range(10):
        rr = r * (0.35 if k % 2 == 0 else 0.15)
        a = -math.pi / 2 + k * math.pi / 5
        pts.append((cx + rr * math.cos(a), cy + rr * math.sin(a)))
    cv2.fillPoly(m, [np.int32(pts)], 1.0, cv2.LINE_AA)
    # 弧形排列的「字」（小方块）
    for k in range(9):
        a = math.radians(200 + k * 17)
        x = cx + r * 0.7 * math.cos(a)
        y = cy + r * 0.7 * math.sin(a)
        cv2.rectangle(m, (int(x - 4), int(y - 4)), (int(x + 4), int(y + 4)), 1.0, -1)
    cv2.rectangle(m, (cx - r // 2, cy + r // 3), (cx + r // 2, cy + r // 3 + 8), 1.0, -1)
    ink(img, m * 0.9, SEAL_RED)
    return m > 0.3


def save(name, img, clean, expected, mask, truth, seal_mask=None):
    if mask is not None:
        # 印刷文字真值：画笔迹之前页面上的深色像素
        g = cv2.cvtColor(np.clip(clean, 0, 255).astype(np.uint8), cv2.COLOR_BGR2GRAY)
        cv2.imwrite(os.path.join(OUT, name + ".print.png"), (g < 120).astype(np.uint8) * 255)
    cv2.imwrite(os.path.join(OUT, name + ".jpg"), np.clip(img, 0, 255).astype(np.uint8), [cv2.IMWRITE_JPEG_QUALITY, 85])
    if mask is not None:
        cv2.imwrite(os.path.join(OUT, name + ".mask.png"), mask.astype(np.uint8) * 255)
    if seal_mask is not None:
        cv2.imwrite(os.path.join(OUT, name + ".seal.png"), seal_mask.astype(np.uint8) * 255)
    truth.append("%s %s" % (name, expected))


def warm_paper(img, bgr):
    k = np.array(bgr, np.float32) / np.array(PAPER, np.float32)
    return img * k[None, None, :]


def main():
    os.makedirs(OUT, exist_ok=True)
    for f in os.listdir(OUT):
        os.remove(os.path.join(OUT, f))
    rng = np.random.default_rng(707)
    truth = []

    def page(**kw):
        return text_page(rng, **kw)

    def layer():
        return np.zeros((H, W), np.float32)

    def finish(name, img, lay, color, clean, seal_mask=None):
        ink(img, lay, color)
        save(name, img, clean, "ink", lay > 0.3, truth, seal_mask)

    # 1 页边手写批注（蓝色圆珠笔）
    img, lines = page(margin=(0.2, 0.08))
    clean = img.copy()
    lay = layer()
    note_block(rng, lay, 8, 120, 100, 6)
    note_block(rng, lay, W - 112, 420, 100, 4)
    finish("margin_notes_blue", img, lay, BLUE, clean)

    # 2 红笔下划线 + 圈词
    img, lines = page()
    clean = img.copy()
    lay = layer()
    for i in (3, 4, 12, 20):
        underline(lay, lines, i, rng=rng)
    l, t, r, b, _ = lines[8]
    circle_word(lay, l + 60, (t + b) // 2, 48, 13)
    finish("red_underline_circle", img, lay, RED, clean)

    # 3 蓝笔笔画穿过正文（压在黑字上）
    img, lines = page()
    clean = img.copy()
    lay = layer()
    for k in range(3):
        y = 200 + k * 160
        scribble(rng, lay, 80, y, 420, 40, 2)
    finish("strokes_over_text", img, lay, BLUE, clean)

    # 4 绿色勾与短批注
    img, lines = page()
    clean = img.copy()
    lay = layer()
    for i in (2, 9, 15, 26):
        l, t, r, b, _ = lines[i]
        check(lay, max(4, l - 34), (t + b) // 2, 22)
    note_block(rng, lay, 300, 735, 220, 1)
    finish("green_checks", img, lay, GREEN, clean)

    # 5 浅蓝、淡的笔迹
    img, lines = page(margin=(0.2, 0.08))
    clean = img.copy()
    lay = layer()
    note_block(rng, lay, 10, 300, 95, 5, thick=2)
    finish("pale_thin_blue", img, lay, PALE_BLUE, clean)

    # 6 泛黄旧书 + 蓝笔
    img, lines = page(margin=(0.2, 0.08))
    img = warm_paper(img, (178, 214, 236))
    clean = img.copy()
    lay = layer()
    note_block(rng, lay, 8, 200, 100, 5)
    for i in (5, 6):
        underline(lay, lines, i, rng=rng)
    finish("yellow_paper_blue", img, lay, BLUE, clean)

    # 7 阴影渐变页 + 紫色笔
    img, lines = page()
    img *= (np.linspace(0.62, 1.0, W)[None, :, None] * np.linspace(1.0, 0.85, H)[:, None, None])
    clean = img.copy()
    lay = layer()
    for i in (1, 7, 18):
        underline(lay, lines, i, rng=rng)
    note_block(rng, lay, 120, 760, 300, 1)
    finish("shadow_purple", img, lay, PURPLE, clean)

    # 8 蓝笔批注 + 红色印章（印章必须保留）
    img, lines = page(margin=(0.2, 0.08))
    sm = seal(img, 470, 620, 60)
    clean = img.copy()
    lay = layer()
    note_block(rng, lay, 8, 150, 100, 5)
    finish("notes_with_seal", img, lay, BLUE, clean, sm)

    # 9 红笔下划线 + 红色印章
    img, lines = page()
    sm = seal(img, 150, 640, 55)
    clean = img.copy()
    lay = layer()
    for i in (2, 3, 10):
        underline(lay, lines, i, rng=rng)
    finish("red_lines_with_seal", img, lay, RED, clean, sm)

    # ---- 必须不改动
    img, _ = page()
    save("plain", img, img.copy(), "none", None, truth)

    img, _ = page()
    img = warm_paper(img, (170, 210, 236))
    save("yellow_paper", img, img.copy(), "none", None, truth)

    # 手机镜头色差：红、蓝通道错开 1–2 像素，黑字边缘带彩边
    img, _ = page()
    b, g, r = cv2.split(img)
    r = np.roll(r, 2, axis=1)
    b = np.roll(b, -1, axis=1)
    img = cv2.merge([b, g, r])
    save("color_fringe", img, img.copy(), "none", None, truth)

    # 轻微色差：只有红通道错开 1 像素
    img, _ = page()
    b, g, r = cv2.split(img)
    r = np.roll(r, 1, axis=1)
    img = cv2.merge([b, g, r])
    save("color_fringe_mild", img, img.copy(), "none", None, truth)

    # 只有红色印章
    img, _ = page()
    seal(img, 450, 650, 60)
    save("seal_only", img, img.copy(), "none", None, truth)

    # 彩色插图（大块）
    img, _ = page(figure=True)
    blob = cv2.GaussianBlur(rng.normal(0, 1, (200, 420)).astype(np.float32), (0, 0), 10)
    blob = (blob - blob.min()) / (blob.max() - blob.min())
    img[360:560, 90:510] = np.stack([200 * blob + 30, 90 + 100 * (1 - blob), 60 + 150 * blob], -1)
    save("color_figure", img, img.copy(), "none", None, truth)

    # 荧光笔划过的行（宽、亮的彩色带）
    img, lines = page()
    lay = layer()
    for i in (4, 5, 11):
        l, t, r, b, _ = lines[i]
        cv2.rectangle(lay, (l - 3, t - 4), (r + 3, b + 4), 1.0, -1)
    ink(img, lay * 0.85, (90, 250, 250))
    save("highlighter", img, img.copy(), "none", None, truth)

    # 已转灰度的页（笔迹已无颜色，无法区分）
    img, lines = page(margin=(0.2, 0.08))
    lay = layer()
    note_block(rng, lay, 8, 150, 100, 5)
    ink(img, lay, BLUE)
    gray = cv2.cvtColor(np.clip(img, 0, 255).astype(np.uint8), cv2.COLOR_BGR2GRAY).astype(np.float32)
    img = np.stack([gray] * 3, -1)
    save("gray_page_with_notes", img, img.copy(), "none", None, truth)

    # 整页彩色照片
    blob = cv2.GaussianBlur(rng.normal(0, 1, (H, W)).astype(np.float32), (0, 0), 30)
    blob = (blob - blob.min()) / (blob.max() - blob.min())
    img = np.stack([200 * blob + 30, 90 + 120 * (1 - blob), 60 + 160 * blob], -1)
    save("full_color_photo", img, img.copy(), "none", None, truth)

    with open(os.path.join(OUT, "truth.txt"), "w") as f:
        f.write("\n".join(truth) + "\n")


if __name__ == "__main__":
    main()
