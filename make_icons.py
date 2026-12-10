"""Draws the app icons (web/icon-192.png, web/icon-512.png)."""
import os

import cv2
import numpy as np

WEB = os.path.join(os.path.dirname(os.path.abspath(__file__)), "web")

for size in (192, 512):
    s = size / 512
    img = np.zeros((size, size, 3), np.uint8)
    img[:] = (25, 20, 15)  # BGR of #0f1419
    c = (int(256 * s), int(240 * s))
    cv2.circle(img, c, int(150 * s), (240, 240, 240), -1, cv2.LINE_AA)       # camera body
    cv2.circle(img, c, int(105 * s), (40, 32, 26), -1, cv2.LINE_AA)          # bezel
    cv2.circle(img, c, int(62 * s), (191, 212, 45), -1, cv2.LINE_AA)         # lens (#2dd4bf)
    cv2.circle(img, c, int(28 * s), (38, 42, 6), -1, cv2.LINE_AA)
    cv2.circle(img, (int(232 * s), int(216 * s)), int(12 * s), (255, 255, 255), -1, cv2.LINE_AA)
    cv2.ellipse(img, (int(256 * s), int(430 * s)), (int(120 * s), int(26 * s)), 0, 0, 360, (240, 240, 240), -1, cv2.LINE_AA)
    cv2.imwrite(os.path.join(WEB, f"icon-{size}.png"), img)
print("icons written")
