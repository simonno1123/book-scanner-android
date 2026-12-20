"""生成书脊一侧单边下沉的弯曲书页合成测试图（V-03b）。

全部为程序画出的假书页（灰块代替文字），不含任何真实书籍或案件内容。
与 make_page_samples.py 的样张分开生成，不影响已有样张。
输出：app/src/test/resources/pages/spine_*.jpg 与 pages/spine.txt
spine.txt 每行：名称 期望 tlx tly trx try brx bry blx bly，再接上边 11 个点、下边 11 个点（x y）
  （归一化画面坐标；四角为纸张未弯曲时的位置，边上的点为实际纸边在 u = 0, 0.1, …, 1 处的位置；
   期望为 flatten（应展平）、better（允许不处理，处理了不能更差）或 keep（必须原样不动））
用法：python3 tools/make_spine_samples.py
"""
import os
import sys

import cv2
import numpy as np

sys.path.insert(0, os.path.dirname(__file__))
from make_page_samples import W, H, OUT, desk, sheet, shadow, norm  # noqa: E402


def main():
    os.makedirs(OUT, exist_ok=True)
    rng = np.random.default_rng(20261220)
    rows = []

    def page(name, expect, desk_kind, quad, top, bottom, shade=0.0, gutter=None):
        """top/bottom：u∈[0,1] → 上/下边竖向位移（占纸高，向下为正），文字行在两者间线性过渡。"""
        img = desk(desk_kind, rng)
        tex = sheet(300, 420, rng, gutter=gutter)
        th, tw = tex.shape[:2]
        pad = int(0.12 * th)
        hc = th + 2 * pad
        ys, xs = np.mgrid[0:hc, 0:tw].astype(np.float32)
        u = xs / (tw - 1)
        s0 = top(u) * th
        s1 = bottom(u) * th
        src_y = (ys - pad - s0) / (1 + (s1 - s0) / (th - 1))
        bent = cv2.remap(tex, xs, src_y.astype(np.float32), cv2.INTER_LINEAR, borderValue=(0, 0, 0))
        mask_src = cv2.remap(np.ones((th, tw), np.float32), xs, src_y.astype(np.float32), cv2.INTER_LINEAR, borderValue=0)
        src = np.float32([[0, pad], [tw - 1, pad], [tw - 1, pad + th - 1], [0, pad + th - 1]])
        M = cv2.getPerspectiveTransform(src, np.float32(quad))
        warped = cv2.warpPerspective(bent, M, (W, H), flags=cv2.INTER_LINEAR, borderValue=(0, 0, 0))
        mask = np.clip(cv2.warpPerspective(mask_src, M, (W, H), flags=cv2.INTER_LINEAR, borderValue=0), 0, 1)[..., None]
        img[:] = img * (1 - mask) + warped * mask
        if shade:
            shadow(img, shade)
        img = np.clip(img, 0, 255).astype(np.uint8)
        cv2.imwrite(os.path.join(OUT, name + ".jpg"), img, [cv2.IMWRITE_JPEG_QUALITY, 80])
        # 真值：上、下纸边在 u = 0, 0.1, …, 1 处的位置（归一化画面坐标）
        edges = []
        for ty, fn in ((pad, top), (pad + th - 1, bottom)):
            for k in range(11):
                uk = k / 10
                q = M @ np.array([uk * (tw - 1), ty + fn(np.float64(uk)) * th, 1.0])
                edges += [q[0] / q[2] / (W - 1), q[1] / q[2] / (H - 1)]
        rows.append(f"{name} {expect} " + " ".join(f"{v:.4f}" for p in norm(quad) for v in p) +
                    " " + " ".join(f"{v:.4f}" for v in edges))

    single = [[95, 110], [390, 110], [390, 520], [95, 520]]
    tilted = [[120, 95], [395, 140], [370, 545], [70, 505]]

    # 书脊在右，下沉较缓（三次曲线）：原有的「直线 + 抛物线」模型已能展平
    page("spine_right_dark", "flatten", "dark", single, lambda u: 0.05 * u ** 3, lambda u: -0.04 * u ** 3, gutter="right")
    # 书脊在左，浅色桌面
    page("spine_left_light", "flatten", "light", single, lambda u: 0.045 * (1 - u) ** 3, lambda u: -0.035 * (1 - u) ** 3, gutter="left")
    # 整页轻弯曲 + 书脊一侧缓慢下沉（两边同向）：弯曲都不够明显，允许不处理，处理了不能更差
    page("spine_bow_dark", "better", "dark", single,
         lambda u: 0.02 * 4 * u * (1 - u) + 0.04 * u ** 3, lambda u: 0.02 * 4 * u * (1 - u) + 0.03 * u ** 3)
    # 以下为 V-03b：下沉集中在靠书脊的一段，原模型拟合不上
    page("spine_steep_dark", "flatten", "dark", single, lambda u: 0.05 * u ** 8, lambda u: -0.04 * u ** 8, gutter="right")
    page("spine_steep_left_light", "flatten", "light", single, lambda u: 0.06 * (1 - u) ** 10, lambda u: -0.05 * (1 - u) ** 10, gutter="left")
    page("spine_steep_tilted_dark", "flatten", "dark", tilted, lambda u: 0.05 * u ** 8, lambda u: -0.04 * u ** 8, gutter="right")
    page("spine_steep_shadow_gray", "flatten", "gray", single, lambda u: 0.06 * u ** 12, lambda u: -0.05 * u ** 12, shade=0.2)
    # 下沉只在最后很短一段（像悬崖）：允许不处理，处理了不能更差
    page("spine_cliff_dark", "better", "dark", single, lambda u: 0.04 * u ** 20, lambda u: -0.03 * u ** 20, gutter="right")
    # 下沉很小（<0.5%）：保持原样
    page("spine_tiny_dark", "keep", "dark", single, lambda u: 0.004 * u ** 3, lambda u: -0.003 * u ** 3)

    with open(os.path.join(OUT, "spine.txt"), "w") as f:
        f.write("\n".join(rows) + "\n")


if __name__ == "__main__":
    main()
