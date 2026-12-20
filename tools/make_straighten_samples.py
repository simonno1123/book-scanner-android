"""生成文字行拉直（V-13）的合成测试图。

全部为程序画出的假书页（深色小块代替文字），不含任何真实书籍或案件内容。
输出：app/src/test/resources/straighten/<名称>.jpg、<名称>.boxes 与 truth.txt
- truth.txt 每行：名称 期望；期望为倾斜角度（度，正值表示文字行向右下倾斜）或 none（必须不改动）。
- <名称>.boxes 每行：左 上 右 下（像素），模拟离线识别保存的每行外接框（与 PageTexts 的 .lines 前四列相同）。
用法：python3 tools/make_straighten_samples.py
"""
import math
import os
import cv2
import numpy as np

W, H = 600, 800
OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "test", "resources", "straighten")
PAPER = (232, 238, 242)


def text_page(rng, line_h=8, pitch=18, margin=(0.1, 0.08), figure=False, columns=1, col_skew=None):
    """平面页：纸色背景 + 文字行（深色小块）。返回 (图, 每行四点轮廓列表)。"""
    p = np.full((H, W, 3), PAPER, np.float32)
    lines = []
    mx, my = int(W * margin[0]), int(H * margin[1])
    fig = (int(W * 0.15), int(H * 0.45), int(W * 0.85), int(H * 0.7)) if figure else None
    col_w = (W - 2 * mx - (columns - 1) * 30) // columns
    for c in range(columns):
        x0 = mx + c * (col_w + 30)
        y = my
        while y < H - my - line_h:
            if fig and fig[1] - pitch < y < fig[3]:
                y += pitch
                continue
            x = x0
            seg = []
            end = x0 + col_w if rng.random() > 0.12 else x0 + int(col_w * rng.uniform(0.3, 0.8))
            while x < end:
                wlen = int(rng.integers(10, 42))
                if x + wlen > end:
                    break
                shade = float(rng.uniform(30, 70))
                p[y:y + line_h, x:x + wlen] = shade
                # 字块内留一些空隙，像笔画
                for _ in range(wlen // 6):
                    gx = int(rng.integers(x, x + wlen))
                    p[y:y + line_h, gx:gx + 1] = PAPER
                seg.append((x, x + wlen))
                x += wlen + int(rng.integers(5, 9))
            if seg:
                lines.append((seg[0][0], y, seg[-1][1], y + line_h, c))
            y += pitch
    if fig:
        x0, y0, x1, y1 = fig
        blob = cv2.GaussianBlur(rng.normal(120, 60, (y1 - y0, x1 - x0)).astype(np.float32), (0, 0), 6)
        blob = np.clip((blob - blob.mean()) * 4 + 110, 10, 230)
        p[y0:y1, x0:x1] = blob[..., None]
    p += rng.normal(0, 3, p.shape)
    return p, lines


def rotate(img, deg, lines, col_deg=None):
    """按 deg 度旋转（正值：文字行向右下倾斜），空出的角用纸色填满（模拟已裁好的页）。"""
    c = (W / 2, H / 2)
    m = cv2.getRotationMatrix2D(c, -deg, 1.0)
    out = cv2.warpAffine(img, m, (W, H), flags=cv2.INTER_LINEAR, borderValue=PAPER)
    boxes = []
    for (l, t, r, b, _) in lines:
        pts = np.array([[l, t, 1], [r, t, 1], [r, b, 1], [l, b, 1]], np.float32) @ m.T
        x0, y0 = pts.min(0)
        x1, y1 = pts.max(0)
        x0, y0 = max(0, int(x0)), max(0, int(y0))
        x1, y1 = min(W, int(math.ceil(x1))), min(H, int(math.ceil(y1)))
        if x1 > x0 and y1 > y0:
            boxes.append((x0, y0, x1, y1))
    return out, boxes


def shade(img):
    g = np.linspace(0.6, 1.0, W)[None, :, None]
    v = np.linspace(1.0, 0.85, H)[:, None, None]
    return img * g * v


def bow(img, amount):
    """上下文字行弯成弧形（中间下沉 amount 像素）。"""
    ys, xs = np.mgrid[0:H, 0:W].astype(np.float32)
    off = amount * (1 - ((xs - W / 2) / (W / 2)) ** 2)
    return cv2.remap(img, xs, ys - off, cv2.INTER_LINEAR, borderValue=PAPER)


def main():
    os.makedirs(OUT, exist_ok=True)
    rng = np.random.default_rng(1307)
    truth = []

    def save(name, img, expected, boxes):
        cv2.imwrite(os.path.join(OUT, name + ".jpg"), cv2.cvtColor(np.clip(img, 0, 255).astype(np.uint8), cv2.COLOR_BGR2GRAY),
                    [cv2.IMWRITE_JPEG_QUALITY, 75])
        with open(os.path.join(OUT, name + ".boxes"), "w") as f:
            for b in boxes:
                f.write("%d %d %d %d\n" % b)
        truth.append("%s %s" % (name, expected))

    for name, deg, kw in [
        ("tilt_p1_5", 1.5, {}),
        ("tilt_m2_5", -2.5, {}),
        ("tilt_p4", 4.0, {}),
        ("tilt_m0_8", -0.8, {}),
        ("tilt_p2_dense", 2.0, {"line_h": 6, "pitch": 12}),
        ("tilt_m3_large", -3.0, {"line_h": 14, "pitch": 30}),
        ("figure_p3", 3.0, {"figure": True}),
        ("columns_m1_8", -1.8, {"columns": 2}),
    ]:
        page, lines = text_page(rng, **kw)
        img, boxes = rotate(page, deg, lines)
        save(name, img, "%.2f" % deg, boxes)

    page, lines = text_page(rng)
    img, boxes = rotate(page, 2.2, lines)
    save("shadow_p2_2", shade(img), "2.20", boxes)

    page, lines = text_page(rng)
    img, boxes = rotate(page, 0.0, lines)
    save("flat_0", img, "none", boxes)

    page, lines = text_page(rng)
    img, boxes = rotate(page, 0.15, lines)
    save("tiny_0_15", img, "none", boxes)

    # 弯曲的文字行：左右两半斜向相反，不能用整页旋转拉直
    page, lines = text_page(rng)
    img, boxes = rotate(page, 0.0, lines)
    save("curved_lines", bow(img, 26), "none", boxes)

    # 两栏倾斜方向不同（例如拼贴或拍到相邻页）
    left, l_lines = text_page(rng, columns=2)
    a, ab = rotate(left, 3.0, l_lines)
    b, bb = rotate(left, -2.0, l_lines)
    mixed = a.copy()
    mixed[:, W // 2:] = b[:, W // 2:]
    save("mixed_columns", mixed, "none", [x for x in ab if x[2] <= W // 2] + [x for x in bb if x[0] >= W // 2])

    blank = np.full((H, W, 3), PAPER, np.float32) + rng.normal(0, 3, (H, W, 3))
    save("blank", blank, "none", [])

    photo = cv2.GaussianBlur(rng.normal(128, 70, (H, W)).astype(np.float32), (0, 0), 10)
    photo = np.clip((photo - photo.mean()) * 5 + 128, 0, 255)
    save("photo", np.repeat(photo[..., None], 3, 2), "none", [])

    with open(os.path.join(OUT, "truth.txt"), "w") as f:
        f.write("\n".join(truth) + "\n")


if __name__ == "__main__":
    main()
