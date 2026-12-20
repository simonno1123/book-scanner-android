"""生成弯曲文字行逐行拉直（V-13b）的合成测试图。

全部为程序画出的假书页（深色小块代替文字），不含任何真实书籍或案件内容。
平面页的画法沿用 tools/make_straighten_samples.py，再按已知的位移场把文字行弯曲。
输出：app/src/test/resources/dewarp/<名称>.jpg、<名称>.boxes 与 truth.txt
- truth.txt 每行：名称 期望；期望为 curved（应拉直）或 none（必须不改动）。
- curved 的样张另有 <名称>.field：每行「x y d」，表示以页面中线为基准、中线处高度为 y 的文字行
  在第 x 列比中线处低 d 像素（d 为负表示高于中线处）。
- <名称>.boxes 每行：左 上 右 下（像素），模拟弯曲页上离线识别保存的每行外接框。
用法：python3 tools/make_dewarp_samples.py
"""
import os
import sys

import cv2
import numpy as np

sys.path.insert(0, os.path.dirname(__file__))
from make_straighten_samples import PAPER, H, W, text_page  # noqa: E402

OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "test", "resources", "dewarp")


def warp(img, g):
    """warped(x, y) = img(x, y - g(x, y))：平面页上高度 y0 的点下移约 g(x, y0)。"""
    ys, xs = np.mgrid[0:H, 0:W].astype(np.float32)
    off = g(xs, ys).astype(np.float32)
    return cv2.remap(img, xs, ys - off, cv2.INTER_LINEAR, borderValue=PAPER)


def field(g, lines):
    """真值：取均匀分布的 9 行文字，每行 13 个点，返回 (x, 中线处高度 yc, 相对中线的位移 d)。"""
    x0 = min(l[0] for l in lines)
    x1 = max(l[2] for l in lines)
    cx = np.float32(W / 2.0)
    picked = [lines[int(i)] for i in np.linspace(0, len(lines) - 1, 9)]
    out = []
    for (_, t, _, b, _) in picked:
        yf = np.float32((t + b) / 2.0)
        y = float(yf + g(cx, yf))
        for x in np.linspace(x0 + 5, x1 - 5, 13):
            d = float(g(np.float32(x), yf)) - float(g(cx, yf))
            out.append((x, y, d))
    return out


def boxes_after(g, lines):
    """弯曲后每行的外接框（沿行取若干点）。"""
    res = []
    for (l, t, r, b, _) in lines:
        xs = np.linspace(l, r, 12).astype(np.float32)
        top = [t + float(g(x, np.float32(t))) for x in xs]
        bot = [b + float(g(x, np.float32(b))) for x in xs]
        x0, y0 = max(0, int(l)), max(0, int(min(top)))
        x1, y1 = min(W, int(r)), min(H, int(np.ceil(max(bot))))
        if x1 > x0 and y1 > y0:
            res.append((x0, y0, x1, y1))
    return res


def u_of(x):
    return (x - W / 2.0) / (W / 2.0)


def t_of(y):
    return (y - H / 2.0) / (H / 2.0)


def main():
    os.makedirs(OUT, exist_ok=True)
    rng = np.random.default_rng(2413)
    truth = []

    def save(name, img, g, lines, expected):
        cv2.imwrite(os.path.join(OUT, name + ".jpg"),
                    cv2.cvtColor(np.clip(img, 0, 255).astype(np.uint8), cv2.COLOR_BGR2GRAY),
                    [cv2.IMWRITE_JPEG_QUALITY, 75])
        with open(os.path.join(OUT, name + ".boxes"), "w") as f:
            for b in (boxes_after(g, lines) if lines else []):
                f.write("%d %d %d %d\n" % b)
        if expected == "curved":
            with open(os.path.join(OUT, name + ".field"), "w") as f:
                for (x, y, d) in field(g, lines):
                    f.write("%.1f %.1f %.2f\n" % (x, y, d))
        truth.append("%s %s" % (name, expected))

    def bow(a):
        return lambda x, y: a * (1 - u_of(x) ** 2)

    def curl(a, side):
        # 书脊一侧纸面抬起：越靠书脊越高，透视下上半页的行向上翘、下半页向下弯（以中间行为界）
        def z(x):
            v = np.maximum(0, (side * u_of(x) - 0.25) / 0.75)
            return v * v
        return lambda x, y: a * z(x) * t_of(y)

    cases = [
        ("bow_down_26", bow(26), {}),
        ("bow_up_14", bow(-14), {}),
        ("bow_grows_down", lambda x, y: 30 * (1 - u_of(x) ** 2) * (0.35 + 0.65 * (y / H)), {}),
        ("curl_right", curl(40, 1), {}),
        ("curl_left", curl(34, -1), {}),
        ("bow_tilt", lambda x, y: 20 * (1 - u_of(x) ** 2) + np.tan(np.radians(2.0)) * (x - W / 2.0), {}),
        ("bow_figure", bow(22), {"figure": True}),
        ("bow_dense", bow(16), {"line_h": 6, "pitch": 12}),
        ("bow_large", bow(24), {"line_h": 14, "pitch": 30}),
        ("bow_columns", bow(20), {"columns": 2}),
    ]
    for name, g, kw in cases:
        page, lines = text_page(rng, **kw)
        save(name, warp(page, g), g, lines, "curved")

    # 阴影：书脊一侧变暗
    page, lines = text_page(rng)
    g = bow(18)
    img = warp(page, g) * np.linspace(0.6, 1.0, W)[None, :, None]
    save("bow_shadow", img, g, lines, "curved")

    # 必须不改动的样张
    zero = lambda x, y: 0 * x
    page, lines = text_page(rng)
    save("flat_0", page, zero, lines, "none")

    page, lines = text_page(rng)
    tilt = lambda x, y: np.tan(np.radians(3.0)) * (x - W / 2.0)
    save("tilt_only_3", warp(page, tilt), tilt, lines, "none")

    page, lines = text_page(rng)
    slight = bow(2.5)
    save("slight_bow", warp(page, slight), slight, lines, "none")

    # 每行各自随机起伏（不是纸面弯曲造成的，无法用平滑模型拉直）
    page, lines = text_page(rng)
    def wavy(x, y):
        # 起伏方向随行交替（相邻几行弯向相反），纸面弯曲不会这样
        return 6.0 * np.sin(2 * np.pi * np.asarray(y) / 37.0) * np.sin(2 * np.pi * np.asarray(x) / 260.0)
    save("wavy_lines", warp(page, wavy), wavy, lines, "none")

    blank = np.full((H, W, 3), PAPER, np.float32) + rng.normal(0, 3, (H, W, 3))
    save("blank", blank, zero, [], "none")

    photo = cv2.GaussianBlur(rng.normal(128, 70, (H, W)).astype(np.float32), (0, 0), 10)
    photo = np.clip((photo - photo.mean()) * 5 + 128, 0, 255)
    save("photo", np.repeat(photo[..., None], 3, 2), zero, [], "none")

    with open(os.path.join(OUT, "truth.txt"), "w") as f:
        f.write("\n".join(truth) + "\n")


if __name__ == "__main__":
    main()
