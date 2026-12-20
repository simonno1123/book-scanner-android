"""生成书页检测的合成测试图（V-01）。

全部为程序画出的假书页（灰块代替文字），不含任何真实书籍或案件内容。
输出：app/src/test/resources/pages/<名称>.jpg 与 pages/truth.txt
truth.txt 每行：名称 期望 tlx tly trx try brx bry blx bly（归一化坐标；期望为 page（必须找到）、maybe（可以返回 null，找到则必须准确）或 none（必须返回 null））
用法：python3 tools/make_page_samples.py
"""
import os
import cv2
import numpy as np

W, H = 480, 640
OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "test", "resources", "pages")


def desk(kind, rng):
    if kind == "dark":
        base = np.array([45, 60, 85], np.float32)  # 深色木桌 (BGR)
    elif kind == "light":
        base = np.array([150, 175, 190], np.float32)  # 浅色桌面（米色）
    else:
        base = np.array([95, 95, 95], np.float32)
    img = np.tile(base, (H, W, 1))
    grain = cv2.GaussianBlur(rng.normal(0, 18, (H, W)).astype(np.float32), (0, 0), sigmaX=8, sigmaY=1.5)
    img += grain[..., None]
    img += rng.normal(0, 4, (H, W, 3))
    return img


def sheet(pw, ph, rng, gutter=None):
    """平面纸张贴图：灰白纸 + 文字行。gutter='left'/'right' 在靠书脊一侧加阴影。"""
    p = np.full((ph, pw, 3), (228, 236, 240), np.float32)
    mx, my = int(pw * 0.1), int(ph * 0.08)
    y = my
    while y < ph - my:
        x = mx
        while x < pw - mx:
            wlen = int(rng.integers(8, 30))
            if x + wlen > pw - mx:
                break
            p[y:y + 7, x:x + wlen] = 50
            x += wlen + 6
        y += 15
    if gutter:
        ramp = np.linspace(0.55, 1.0, max(2, pw // 6))
        prof = np.ones(pw)
        if gutter == "left":
            prof[:len(ramp)] = ramp
        else:
            prof[-len(ramp):] = ramp[::-1]
        p *= prof[None, :, None]
    return p


def paste(img, tex, quad, bow=0.0):
    """把贴图按四角（像素）投影到图上；bow>0 时上下边向下弯（轻弯曲）。"""
    th, tw = tex.shape[:2]
    src = np.float32([[0, 0], [tw - 1, 0], [tw - 1, th - 1], [0, th - 1]])
    M = cv2.getPerspectiveTransform(src, np.float32(quad))
    if bow:
        # 先对贴图做竖向弯曲（中间下沉），再投影
        ys, xs = np.mgrid[0:th, 0:tw].astype(np.float32)
        shift = bow * th * 4 * (xs / (tw - 1)) * (1 - xs / (tw - 1))
        mask_src = np.ones((th, tw), np.float32)
        bent = cv2.remap(tex, xs, ys - shift, cv2.INTER_LINEAR, borderValue=(-1, -1, -1))
        mask_src = cv2.remap(mask_src, xs, ys - shift, cv2.INTER_LINEAR, borderValue=0)
        tex = bent
    else:
        mask_src = np.ones((th, tw), np.float32)
    warped = cv2.warpPerspective(tex, M, (W, H), flags=cv2.INTER_LINEAR, borderValue=(0, 0, 0))
    mask = cv2.warpPerspective(mask_src, M, (W, H), flags=cv2.INTER_LINEAR, borderValue=0)
    mask = np.clip(mask, 0, 1)[..., None]
    img[:] = img * (1 - mask) + warped * mask


def shadow(img, strength=0.35):
    """从左上到右下的柔和光照渐变（模拟手机遮挡的阴影）。"""
    ys, xs = np.mgrid[0:H, 0:W].astype(np.float32)
    g = 1 - strength * np.clip((xs / W + ys / H) - 0.6, 0, 1)
    img *= g[..., None]


def finger(img, cx, cy, angle, length=130, width=42):
    skin = (120, 150, 205)
    box = ((cx, cy), (width, length), angle)
    pts = cv2.boxPoints(box).astype(np.int32)
    cv2.fillConvexPoly(img, pts, skin)
    cv2.ellipse(img, (int(cx), int(cy)), (width // 2, width // 2), 0, 0, 360, skin, -1)


def norm(quad):
    return [(x / (W - 1), y / (H - 1)) for x, y in quad]


def main():
    os.makedirs(OUT, exist_ok=True)
    rng = np.random.default_rng(20261219)
    truth = []

    def save(name, img, quad, kind="page"):
        img = np.clip(img, 0, 255).astype(np.uint8)
        cv2.imwrite(os.path.join(OUT, name + ".jpg"), img, [cv2.IMWRITE_JPEG_QUALITY, 80])
        if quad is None:
            truth.append(f"{name} none")
        else:
            truth.append(name + f" {kind} " + " ".join(f"{v:.4f}" for p in norm(quad) for v in p))

    single = [[95, 110], [390, 110], [390, 520], [95, 520]]
    tilted = [[120, 95], [395, 140], [370, 545], [70, 505]]
    persp = [[150, 120], [340, 120], [410, 540], [70, 540]]

    img = desk("dark", rng); paste(img, sheet(300, 410, rng), single); save("single_dark", img, single)
    img = desk("light", rng); paste(img, sheet(300, 410, rng), single); save("single_light", img, single)
    img = desk("dark", rng); paste(img, sheet(300, 420, rng), tilted); save("tilted_dark", img, tilted)
    img = desk("gray", rng); paste(img, sheet(300, 420, rng), persp); save("perspective_gray", img, persp)
    img = desk("light", rng); paste(img, sheet(300, 420, rng), tilted); shadow(img, 0.2); save("shadow_light", img, tilted)
    # 强阴影：允许返回 null（没把握不裁），但一旦给出结果必须准确
    img = desk("light", rng); paste(img, sheet(300, 420, rng), tilted); shadow(img, 0.35); save("shadow_strong_light", img, tilted, "maybe")
    img = desk("dark", rng); paste(img, sheet(300, 420, rng), single, bow=0.025); save("curved_dark", img, single)
    img = desk("dark", rng); paste(img, sheet(300, 420, rng), single); finger(img, 392, 330, 75); save("finger_dark", img, single)

    # 双页摊开：横向图更像真实拍法，这里仍用竖图里横放一本小书
    spread = [[40, 170], [440, 170], [440, 470], [40, 470]]
    img = desk("dark", rng)
    left = sheet(200, 300, rng, gutter="right"); right = sheet(200, 300, rng, gutter="left")
    paste(img, np.concatenate([left, right], axis=1), spread)
    save("spread_dark", img, spread)
    spread2 = [[55, 160], [435, 185], [425, 480], [45, 462]]
    img = desk("light", rng)
    left = sheet(200, 300, rng, gutter="right"); right = sheet(200, 300, rng, gutter="left")
    paste(img, np.concatenate([left, right], axis=1), spread2)
    save("spread_tilted_light", img, spread2)

    # 没把握的情况：只有桌面；纸铺满全画面（无边界）；白纸放在白桌上
    save("desk_only", desk("dark", rng), None)
    img = np.zeros((H, W, 3), np.float32); paste(img, sheet(480, 640, rng), [[-20, -20], [500, -20], [500, 660], [-20, 660]])
    save("paper_fills_frame", img, None)
    img = np.full((H, W, 3), (232, 238, 241), np.float32) + rng.normal(0, 3, (H, W, 3))
    paste(img, sheet(300, 410, rng), single); save("white_on_white", img, None)

    with open(os.path.join(OUT, "truth.txt"), "w") as f:
        f.write("\n".join(truth) + "\n")

    # V-03 展平：整页弯曲的书页（上下边与文字行一起呈抛物线弯曲，弯曲量在上下边之间线性过渡）。
    # 放在最后生成，不影响上面样张的随机序列。
    # curves.txt 每行：名称 tlx tly trx try brx bry blx bly 上边弯曲 下边弯曲
    # （归一化；弯曲为边中点相对两角连线的竖向位移，向下为正）
    curves = []

    def curve(name, desk_kind, quad, top, bottom, shade=0.0):
        img = desk(desk_kind, rng)
        tex = sheet(300, 420, rng)
        th, tw = tex.shape[:2]
        pad = int(0.1 * th)
        hc = th + 2 * pad
        ys, xs = np.mgrid[0:hc, 0:tw].astype(np.float32)
        u = xs / (tw - 1)
        s0 = top * th * 4 * u * (1 - u)
        s1 = bottom * th * 4 * u * (1 - u)
        src_y = (ys - pad - s0) / (1 + (s1 - s0) / (th - 1))
        bent = cv2.remap(tex, xs, src_y, cv2.INTER_LINEAR, borderValue=(0, 0, 0))
        mask_src = cv2.remap(np.ones((th, tw), np.float32), xs, src_y, cv2.INTER_LINEAR, borderValue=0)
        src = np.float32([[0, pad], [tw - 1, pad], [tw - 1, pad + th - 1], [0, pad + th - 1]])
        M = cv2.getPerspectiveTransform(src, np.float32(quad))
        warped = cv2.warpPerspective(bent, M, (W, H), flags=cv2.INTER_LINEAR, borderValue=(0, 0, 0))
        mask = np.clip(cv2.warpPerspective(mask_src, M, (W, H), flags=cv2.INTER_LINEAR, borderValue=0), 0, 1)[..., None]
        img[:] = img * (1 - mask) + warped * mask
        if shade:
            shadow(img, shade)
        img = np.clip(img, 0, 255).astype(np.uint8)
        cv2.imwrite(os.path.join(OUT, name + ".jpg"), img, [cv2.IMWRITE_JPEG_QUALITY, 80])

        def proj(x, y):
            v = M @ np.array([x, y, 1.0])
            return v[0] / v[2], v[1] / v[2]

        bows = []
        for ty, b, (a, c) in ((pad, top, (quad[0], quad[1])), (pad + th - 1, bottom, (quad[3], quad[2]))):
            mx, my = proj((tw - 1) / 2, ty + b * th)
            cy = a[1] + (mx - a[0]) / (c[0] - a[0]) * (c[1] - a[1])
            bows.append((my - cy) / (H - 1))
        curves.append(name + " " + " ".join(f"{v:.4f}" for p in norm(quad) for v in p) +
                      f" {bows[0]:.4f} {bows[1]:.4f}")

    curve("curved_page_dark", "dark", single, 0.03, 0.03)
    curve("curved_page_light", "light", single, 0.035, 0.025)
    curve("curved_up_dark", "dark", single, -0.025, -0.025)
    curve("curved_tilted_dark", "dark", tilted, 0.025, 0.02)
    curve("curved_shadow_gray", "gray", single, 0.03, 0.03, shade=0.2)
    with open(os.path.join(OUT, "curves.txt"), "w") as f:
        f.write("\n".join(curves) + "\n")


if __name__ == "__main__":
    main()
