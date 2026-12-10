"""Starter recipe: Z3 counterexample search + mpmath precision check for shader/LOD math.

Copy into research/scratch/<your_script>.py and adapt; never import as a library.
"""

from __future__ import annotations

import mpmath as mp
import z3


def check_infinite_reversed_z_ulp() -> None:
    mp.mp.dps = 50
    z_near = mp.mpf("0.05")
    for dist_m in (16, 256, 4096, 32768, 46340):
        rev_z = z_near / mp.mpf(dist_m)
        q24 = int(mp.floor(rev_z * (1 << 24)))
        # Approximate depth step corresponding to 1 LSB at 24-bit unorm
        step_m = (mp.mpf(dist_m) ** 2) / (z_near * (1 << 24))
        print(f"dist={dist_m:6d} m | revZ={float(rev_z):.3e} | q24={q24:8d} | 1-LSB step={float(step_m):.4f} m")


def prove_conservative_bound_with_z3() -> None:
    # Example: verify that clamped coverage alpha in [0, 1] never produces division by zero
    alpha = z3.Real("alpha")
    eps = z3.RealVal("1e-6")
    solver = z3.Solver()
    solver.add(alpha >= 0, alpha <= 1)
    solver.add(alpha + eps <= 0)
    print("Z3 counterexample for (alpha + 1e-6 <= 0) on [0, 1]:", solver.check())


def main() -> None:
    check_infinite_reversed_z_ulp()
    prove_conservative_bound_with_z3()


if __name__ == "__main__":
    main()
