"""生成「接近实拍」的书页检测合成测试图（V-01d）。

依据负责人 2026-12-21 实拍照片中暴露的问题，画出相同的场景要素（全部为程序画出的假书页，
灰块代替文字，不含任何真实书籍或照片内容）：
  - 书皮一圈深蓝窄边，左页有从左下角渐暗的阴影，左侧露出一叠书页侧边；
  - 书下压一张白卡片向左伸出，书旁边是一片浅色、几乎无色的地面或椅面，与书页一样亮；
  - 上方有键盘（浅色按键），下方是深色衣服，右下有手指按着书页；
  - 桌面是被灯照亮、偏黄的木纹（亮度接近有阴影的书页，但颜色明显）。
输出：app/src/test/resources/pages_real/<名称>.jpg 与 truth.txt
truth.txt 每行：名称 期望 tlx tly trx try brx bry blx bly（期望：page 必须找到且准确；maybe 可返回 null，找到则必须准确）
用法：python3 tools/make_reallike_samples.py
"""
import os
import cv2
import numpy as np

W, H = 480, 640
OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "test", "resources", "pages_real")


def scene(rng, wood_light=False):
    img = np.zeros((H, W, 3), np.float32)
    # 偏黄木纹桌面（BGR），被灯照亮时亮度接近有阴影的纸
    base = np.array([60, 120, 185], np.float32) if wood_light else np.array([40, 80, 140], np.float32)
    img[:] = base
    grain = cv2.GaussianBlur(rng.normal(0, 16, (H, W)).astype(np.float32), (0, 0), sigmaX=10, sigmaY=1.2)
    img += grain[..., None]
    return img


def keyboard(img, x0, y0, x1, y1):
    img[y0:y1, x0:x1] = (45, 45, 48)
    kw, kh = 14, 12
    y = y0 + 6
    while y + kh < y1 - 4:
        x = x0 + 6
        while x + kw < x1 - 4:
            img[y:y + kh, x:x + kw] = (70, 70, 74)
            x += kw + 4
        y += kh + 5
    # 右侧一块浅色按键（照片里粘进书页的那种）
    img[y1 - 40:y1 - 8, x1 - 70:x1 - 20] = (200, 205, 208)


def clothing(img, ytop):
    img[ytop:, :] = (30, 35, 50)
    img[ytop:, W // 2 - 6:W // 2 + 6] = (215, 220, 225)  # 衣服上的白色拉链边


def page_texture(pw, ph, rng):
    p = np.full((ph, pw, 3), (232, 238, 241), np.float32)
    mx, my = int(pw * 0.1), int(ph * 0.08)
    y = my
    while y < ph - my:
        x = mx
        while x < pw - mx:
            wlen = int(rng.integers(6, 22))
            if x + wlen > pw - mx:
                break
            p[y:y + 4, x:x + wlen] = 60
            x += wlen + 4
        y += 9
    return p


def book(img, rng, quad, cut_right=False):
    """quad：整本书（两页合起来）的四角像素 tl,tr,br,bl；返回书页（不含书皮）的四角。"""
    q = np.float32(quad)
    # 书皮深蓝窄边：比书页外扩 4 像素
    c = q.mean(axis=0)
    cover = c + (q - c) * 1.03
    cv2.fillConvexPoly(img, np.int32(np.round(cover)), (120, 60, 30))
    # 左侧书页叠边：几条灰白细条
    tl, tr, br, bl = q
    for k in range(5):
        off = np.float32([-(k + 1) * 2.2, 0])
        cv2.line(img, tuple(np.int32(tl + off)), tuple(np.int32(bl + off)), (190 - k * 12,) * 3, 2)
    # 两页纸
    pw, ph = 300, 400
    tex = np.concatenate([page_texture(pw, ph, rng), page_texture(pw, ph, rng)], axis=1)
    # 书脊阴影
    ramp = np.ones(tex.shape[1], np.float32)
    g = np.linspace(0.6, 1.0, 40)
    ramp[pw - 40:pw] = g[::-1]
    ramp[pw:pw + 40] = g
    tex *= ramp[None, :, None]
    src = np.float32([[0, 0], [tex.shape[1] - 1, 0], [tex.shape[1] - 1, ph - 1], [0, ph - 1]])
    M = cv2.getPerspectiveTransform(src, q)
    warped = cv2.warpPerspective(tex, M, (W, H), flags=cv2.INTER_LINEAR)
    mask = cv2.warpPerspective(np.ones((ph, tex.shape[1]), np.float32), M, (W, H))
    img[:] = img * (1 - mask[..., None]) + warped * mask[..., None]
    return q


def left_shadow(img, quad, strength=0.32):
    """左页阴影：从左下角向右上渐亮（人身遮光）。只作用在书页范围内。"""
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    tl, tr, br, bl = quad
    cx = (tl[0] + tr[0]) / 2
    d = np.clip(((cx - xx) / max(1.0, cx - bl[0])) * 0.6 + ((yy - tl[1]) / max(1.0, bl[1] - tl[1])) * 0.4, 0, 1)
    img *= (1 - strength * d)[..., None]


def card(img, quad):
    tl, tr, br, bl = quad
    x0 = int(bl[0] - 22)
    y0 = int(bl[1] - 70)
    img[y0:int(bl[1] - 8), x0:int(bl[0] + 30)] = (238, 240, 242)


def floor_strip(img, x0, y0, x1, y1, color=(186, 190, 192)):
    img[y0:y1, x0:x1] = color


def finger(img, cx, cy):
    ov = img.copy()
    cv2.ellipse(ov, (cx, cy), (16, 58), 20, 0, 360, (150, 175, 215), -1)
    img[:] = ov


def norm(quad):
    return [(float(x) / (W - 1), float(y) / (H - 1)) for x, y in quad]


def main():
    os.makedirs(OUT, exist_ok=True)
    truth = []
    rng = np.random.default_rng(20261221)

    def save(name, img, quad, kind):
        img = np.clip(img + rng.normal(0, 3, img.shape), 0, 255).astype(np.uint8)
        cv2.imwrite(os.path.join(OUT, name + ".jpg"), img, [cv2.IMWRITE_JPEG_QUALITY, 82])
        truth.append(name + f" {kind} " + " ".join(f"{v:.4f}" for p in norm(quad) for v in p))

    # 1. 书在画面中较小，左页阴影、书下白卡片、右侧浅色地面紧贴书、上方键盘、下方衣服
    img = scene(rng)
    keyboard(img, 60, 70, 420, 170)
    clothing(img, 470)
    q = [(70, 215), (395, 210), (398, 445), (66, 450)]
    floor_strip(img, 400, 330, W, 470)
    card(img, q)
    q = book(img, rng, q)
    left_shadow(img, q)
    save("small_spread_strip", img, q, "maybe")

    # 2. 同上，右下角有手指按着书页
    img = scene(rng)
    keyboard(img, 70, 60, 430, 160)
    clothing(img, 480)
    q = [(80, 220), (405, 214), (408, 452), (76, 458)]
    floor_strip(img, 410, 340, W, 480)
    card(img, q)
    q = book(img, rng, q)
    left_shadow(img, q)
    finger(img, 392, 470)
    save("small_spread_finger", img, q, "page")

    # 3. 书很大、右边被画面切掉（书页一直延伸到画面右缘）
    img = scene(rng)
    keyboard(img, 140, 0, 480, 95)
    clothing(img, 560)
    q = [(85, 130), (560, 115), (560, 525), (80, 540)]
    card(img, q)
    q = book(img, rng, q)
    left_shadow(img, q, 0.25)
    vis = [(85, 130), (W - 1, 115 + (130 - 115) * (560 - (W - 1)) / (560 - 85)),
           (W - 1, 540 - (540 - 525) * ((W - 1) - 80) / (560 - 80)), (80, 540)]
    save("large_cut_right", img, vis, "page")

    # 4. 浅色地面从书一直连到画面右缘，被灯照亮的偏黄木桌：不得把画面右缘当成书边
    img = scene(rng, wood_light=True)
    keyboard(img, 60, 60, 420, 160)
    clothing(img, 480)
    q = [(70, 215), (380, 212), (383, 448), (66, 452)]
    floor_strip(img, 383, 330, W, 480)
    card(img, q)
    q = book(img, rng, q)
    left_shadow(img, q)
    save("strip_to_edge_lit_wood", img, q, "maybe")

    with open(os.path.join(OUT, "truth.txt"), "w") as f:
        f.write("\n".join(truth) + "\n")


if __name__ == "__main__":
    main()
