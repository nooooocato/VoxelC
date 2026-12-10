"""Starter recipe: minimax / Chebyshev-weighted polynomial fitter with FP32 & FP16 error bounds.

Copy into research/scratch/<your_script>.py and adapt; never import as a library.
"""

from __future__ import annotations

import numpy as np
from scipy.optimize import minimize


def target_fn(x: np.ndarray) -> np.ndarray:
    # Example: fast transmittance / Porter-Duff anti-baldness curve on [0, 1]
    return 1.0 - np.exp(-2.5 * x)


def eval_horner(coeffs: np.ndarray, x: np.ndarray) -> np.ndarray:
    acc = np.zeros_like(x)
    for c in coeffs:
        acc = acc * x + c
    return acc


def main() -> None:
    xs = np.linspace(0.0, 1.0, 4096, dtype=np.float64)
    ys = target_fn(xs)

    init = np.polyfit(xs, ys, deg=3)
    res = minimize(
        lambda c: float(np.max(np.abs(eval_horner(c, xs) - ys))),
        init,
        method="Nelder-Mead",
        options={"maxiter": 8000, "xatol": 1e-10, "fatol": 1e-10},
    )
    c64 = res.x
    c32 = c64.astype(np.float32)
    c16 = c64.astype(np.float16)

    err32 = float(np.max(np.abs(eval_horner(c32.astype(np.float64), xs) - ys)))
    err16 = float(np.max(np.abs(eval_horner(c16.astype(np.float64), xs.astype(np.float16).astype(np.float64)) - ys)))

    print("Coeffs (high->low deg, fp32):", ", ".join(f"{v:.7g}f" for v in c32))
    print(f"Max abs error (FP32): {err32:.3e}")
    print(f"Max abs error (FP16): {err16:.3e}")


if __name__ == "__main__":
    main()
