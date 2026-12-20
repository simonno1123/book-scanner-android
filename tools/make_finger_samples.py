"""生成去除按书手指（V-04）的合成测试图。

全部为程序画出的假书页（深色小块代替文字）和程序画出的「手指」（肤色圆头长条 + 明暗 + 指甲 + 阴影），
不含任何真实书籍、案件内容或真人照片。页面已裁好（整张图就是书页），模拟处理后的成品页。
输出：app/src/test/resources/fingers/<名称>.jpg、truth.txt，以及有手指的样张的 <名称>.mask.png
- truth.txt 每行：名称 期望；期望为 finger（应去除）或 none（必须不改动）。
- <名称>.mask.png：手指（含指甲）所在像素为白色，其余为黑色（不含阴影）。
用法：python3 tools/make_finger_samples.py
"""
import os
import sys

import cv2
import numpy as np

sys.path.insert(0, os.path.dirname(__file__))
from make_straighten_samples import PAPER, H, W, text_page  # noqa: E402

OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "test", "resources", "fingers")

# BGR
LIGHT_SKIN = (150, 178, 226)
MID_SKIN = (105, 140, 196)
DARK_SKIN = (45, 78, 128)


def finger(img, mask, side, pos, length, width, skin, rng, tilt=0.0):
    """从 side（left/right/top/bottom）边伸进来的一根手指：pos 为沿边位置（0–1），length 为伸进深度（像素），width 为粗细。"""
    h, w = img.shape[:2]
    layer = np.zeros((h, w), np.float32)
    # 先在「从左边伸进来」的坐标系里画，再旋转到对应边
    if side in ("left", "right"):
        cy = int(pos * h)
        x_end = length
        p0 = (-width, cy)
        p1 = (x_end - width // 2, int(cy + tilt * length))
    else:
        cx = int(pos * w)
        y_end = length
        p0 = (cx, -width)
        p1 = (int(cx + tilt * length), y_end - width // 2)
    cv2.line(layer, p0, p1, 1.0, width, cv2.LINE_AA)
    cv2.circle(layer, p1, width // 2, 1.0, -1, cv2.LINE_AA)
    if side == "right":
        layer = layer[:, ::-1].copy()
        p1 = (w - 1 - p1[0], p1[1])
    if side == "bottom":
        layer = layer[::-1, :].copy()
        p1 = (p1[0], h - 1 - p1[1])
    # 阴影：向右下偏移的模糊暗影
    shifted = cv2.warpAffine(layer, np.float32([[1, 0, 5], [0, 1, 6]]), (w, h), borderValue=0)
    sh = cv2.GaussianBlur(shifted, (0, 0), 6) * 0.35
    img *= (1 - sh)[..., None]
    # 手指明暗：中间亮、两侧暗
    dist = cv2.distanceTransform((layer > 0.5).astype(np.uint8), cv2.DIST_L2, 5)
    shade = 0.72 + 0.28 * np.clip(dist / max(1.0, width / 2.0), 0, 1)
    color = np.array(skin, np.float32)[None, None, :] * shade[..., None]
    color += rng.normal(0, 4, color.shape)
    # 指甲：指尖附近较浅的椭圆
    nail = np.zeros((h, w), np.float32)
    nx, ny = p1
    ax = (width // 3, width // 4) if side in ("left", "right") else (width // 4, width // 3)
    cv2.ellipse(nail, (int(nx), int(ny)), ax, 0, 0, 360, 1.0, -1, cv2.LINE_AA)
    nail *= layer
    color = color * (1 - 0.45 * nail[..., None]) + np.array((205, 210, 238), np.float32) * 0.45 * nail[..., None]
    a = cv2.GaussianBlur(layer, (0, 0), 1.0)[..., None]
    img[:] = img * (1 - a) + color * a
    mask |= layer > 0.5


def save(name, img, expected, mask, truth):
    cv2.imwrite(os.path.join(OUT, name + ".jpg"), np.clip(img, 0, 255).astype(np.uint8), [cv2.IMWRITE_JPEG_QUALITY, 80])
    if mask is not None:
        cv2.imwrite(os.path.join(OUT, name + ".mask.png"), mask.astype(np.uint8) * 255)
    truth.append("%s %s" % (name, expected))


def warm_paper(img, bgr):
    """把纸色换成 bgr（旧书泛黄），文字保持深色。"""
    k = np.array(bgr, np.float32) / np.array(PAPER, np.float32)
    return img * k[None, None, :]


def main():
    os.makedirs(OUT, exist_ok=True)
    for f in os.listdir(OUT):
        os.remove(os.path.join(OUT, f))
    rng = np.random.default_rng(404)
    truth = []

    def page(**kw):
        p, _ = text_page(rng, **kw)
        return p

    def fresh():
        return np.zeros((H, W), bool)

    cases = [
        ("thumb_left", {}, [("left", 0.55, 95, 70, LIGHT_SKIN, 0.05)]),
        ("thumb_right", {}, [("right", 0.4, 105, 76, MID_SKIN, -0.08)]),
        ("two_thumbs", {}, [("left", 0.7, 90, 66, LIGHT_SKIN, 0.0), ("right", 0.3, 100, 70, LIGHT_SKIN, 0.1)]),
        ("finger_bottom", {}, [("bottom", 0.35, 110, 56, MID_SKIN, 0.1)]),
        ("dark_skin_left", {}, [("left", 0.45, 100, 72, DARK_SKIN, 0.0)]),
        ("deep_over_text", {}, [("right", 0.6, 170, 70, LIGHT_SKIN, 0.05)]),
        ("small_tip_left", {}, [("left", 0.3, 50, 40, LIGHT_SKIN, 0.0)]),
        ("two_fingers_left", {}, [("left", 0.5, 95, 46, MID_SKIN, 0.0), ("left", 0.58, 80, 46, MID_SKIN, 0.02)]),
    ]
    for name, kw, fingers in cases:
        img = page(**kw)
        m = fresh()
        for (side, pos, length, width, skin, tilt) in fingers:
            finger(img, m, side, pos, length, width, skin, rng, tilt)
        save(name, img, "finger", m, truth)

    # 阴影渐变的页 + 右手拇指
    img = page()
    img *= (np.linspace(0.65, 1.0, W)[None, :, None] * np.linspace(1.0, 0.85, H)[:, None, None])
    m = fresh()
    finger(img, m, "right", 0.5, 95, 70, LIGHT_SKIN, rng)
    save("shadow_thumb_right", img, "finger", m, truth)

    # 泛黄旧书 + 左手拇指
    img = warm_paper(page(), (178, 214, 236))
    m = fresh()
    finger(img, m, "left", 0.5, 95, 70, MID_SKIN, rng)
    save("yellow_paper_thumb", img, "finger", m, truth)

    # ---- 必须不改动
    save("plain", page(), "none", None, truth)
    save("yellow_paper", warm_paper(page(), (170, 210, 236)), "none", None, truth)

    # 页内的肤色插图（不贴边）
    img = page()
    cv2.ellipse(img, (300, 380), (110, 140), 0, 0, 360, MID_SKIN, -1, cv2.LINE_AA)
    cv2.ellipse(img, (300, 380), (60, 30), 0, 0, 360, (60, 80, 120), -1, cv2.LINE_AA)
    save("skin_figure_inside", img, "none", None, truth)

    # 页边整条橙褐色装饰条（贴边很长）
    img = page()
    img[:, :28] = (90, 140, 205)
    save("warm_edge_band", img, "none", None, truth)

    # 靠近页边的红色印章（不贴边）
    img = page()
    cv2.circle(img, (530, 640), 48, (50, 50, 205), 5, cv2.LINE_AA)
    cv2.circle(img, (530, 640), 10, (50, 50, 205), -1, cv2.LINE_AA)
    cv2.rectangle(img, (505, 600), (555, 612), (50, 50, 205), -1)
    cv2.rectangle(img, (505, 668), (555, 680), (50, 50, 205), -1)
    save("red_stamp", img, "none", None, truth)

    # 贴边的暖色照片（大块，像插图出血）
    img = page()
    blob = cv2.GaussianBlur(rng.normal(0, 1, (300, 260)).astype(np.float32), (0, 0), 12)
    blob = (blob - blob.min()) / (blob.max() - blob.min())
    photo = np.stack([70 + 80 * blob, 120 + 70 * blob, 190 + 50 * blob], -1)
    img[250:550, 340:600] = photo
    save("warm_photo_bleed", img, "none", None, truth)

    # 整页暖色照片
    blob = cv2.GaussianBlur(rng.normal(0, 1, (H, W)).astype(np.float32), (0, 0), 30)
    blob = (blob - blob.min()) / (blob.max() - blob.min())
    img = np.stack([80 + 90 * blob, 120 + 80 * blob, 180 + 60 * blob], -1)
    save("warm_full_photo", img, "none", None, truth)

    with open(os.path.join(OUT, "truth.txt"), "w") as f:
        f.write("\n".join(truth) + "\n")


if __name__ == "__main__":
    main()
