# VoxelC Ephemeral Math & Numerical Scratchpad (`research/scratch/`)

This directory is an **optional, zero-framework mathematical workbench** for symbolic derivations, polynomial/LUT curve fitting, FP16/FP32 error-bound proofs, and allocator/LOD counterexample checks.

## Hard Rules (Keep It Light — Zero Architectural Bonsai)

1. **Zero Engine / Build Coupling**: Nothing here is ever compiled by Gradle, scanned by PMD/`jscpd`/`repoAtlas`, or shipped in any JAR. Contributors who do not install Python are 100% unaffected.
2. **Git-Ignored Working Space**: Everything you create directly inside `research/scratch/` is git-ignored; only this `README.md` and the 3 starter scripts in `_recipes/` are tracked.
3. **Never Build a Framework**: Keep scratch scripts disposable and single-file. When a derivation succeeds, graduate **only**:
   - the clean production `.slang` / `.java` implementation + standard `L0`/`L1` contract tests, and
   - the 10–25 line reproducible formula/table/bounds note inside the active track's `spec.md` or `ablation.md`.

## Optional Setup (Project-Local `.venv`)

```sh
# POSIX (Linux/macOS):
python3 -m venv .venv && . .venv/bin/activate && pip install -r research/requirements-math.txt

# Windows (PowerShell):
py -m venv .venv; .\.venv\Scripts\Activate.ps1; pip install -r research/requirements-math.txt
```

## Starter Recipes (`_recipes/`)

- `_recipes/recipe_sympy_integral_horner.py` — Symbolic normalization / analytic CDF / Horner-form FMA shader expression emitter (`SymPy`).
- `_recipes/recipe_scipy_minimax_lut.py` — Polynomial / rational approximation fitter with FP32 & simulated FP16 max absolute/relative error report (`NumPy` + `SciPy`).
- `_recipes/recipe_z3_fp16_bounds.py` — Interval / zero-NaN / conservative inequality proof template (e.g., infinite Reversed-Z precision & frustum/Hi-Z safety bounds via `Z3` + `mpmath`).
