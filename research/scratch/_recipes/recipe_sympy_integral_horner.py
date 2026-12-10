"""Starter recipe: symbolic normalization check + Horner-form FMA emitter for Slang.

Copy into research/scratch/<your_script>.py and adapt; never import as a library.
"""

from __future__ import annotations

import sympy as sp


def main() -> None:
    x = sp.Symbol("x", real=True, positive=True)
    # Example: Beer-Lambert transmittance Taylor / Pade check over optical depth x in [0, 2]
    exact = sp.exp(-x)
    poly = sp.series(exact, x, 0, 5).removeO()
    horner_expr = sp.horner(poly, x)

    # Example: verify PDF normalization integral over [0, 1]
    u = sp.Symbol("u", real=True, nonnegative=True)
    pdf = 2 * (1 - u)
    norm = sp.integrate(pdf, (u, 0, 1))
    cdf = sp.integrate(pdf, (u, 0, x))
    inv_cdf = sp.solve(sp.Eq(cdf, u), x)

    print("PDF integral over [0, 1]:", norm)
    print("CDF(x):", sp.simplify(cdf))
    print("Inverse CDF candidates:", inv_cdf)
    print("Horner FMA Slang form:", sp.ccode(horner_expr))


if __name__ == "__main__":
    main()
