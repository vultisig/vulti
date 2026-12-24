import Mathlib.LinearAlgebra.Lagrange

/-!
# Lagrange coefficients at zero

Models `lagrange_at_zero` in `crates/vulti-core/src/group.rs`:

```text
num = Π_{j ≠ i} x_j        den = Π_{j ≠ i} (x_j - x_i)        λ_i = num / den
```

The main result, `interpolate_at_zero`, is the fact every threshold
operation in Vulti rests on: weighting the values of a polynomial at the
members' points by these coefficients gives its value at zero.
-/

open Polynomial

namespace Vulti

variable {F : Type*} [Field F] {ι : Type*} [DecidableEq ι]

/-- The Lagrange coefficient of member `i` at zero over the member set `s`,
written the way the Rust computes it. `x` maps a member to its point. -/
def lagrangeAtZero (s : Finset ι) (x : ι → F) (i : ι) : F :=
  (∏ j ∈ s.erase i, x j) / ∏ j ∈ s.erase i, (x j - x i)

/-- The Rust's coefficient is Mathlib's Lagrange basis polynomial at zero. -/
theorem lagrangeAtZero_eq_basis_eval (s : Finset ι) (x : ι → F) (i : ι) :
    lagrangeAtZero s x i = (Lagrange.basis s x i).eval 0 := by
  unfold lagrangeAtZero Lagrange.basis Lagrange.basisDivisor
  rw [eval_prod, ← Finset.prod_div_distrib]
  refine Finset.prod_congr rfl fun j _ => ?_
  simp only [eval_mul, eval_C, eval_sub, eval_X, zero_sub]
  rw [div_eq_mul_inv, ← neg_sub (x i) (x j), inv_neg]
  ring

/-- A polynomial of degree below the number of members is recovered at zero
from its values at the members' (distinct) points. -/
theorem interpolate_at_zero {s : Finset ι} {x : ι → F} (hx : Set.InjOn x s)
    (f : F[X]) (hf : f.degree < s.card) :
    ∑ i ∈ s, lagrangeAtZero s x i * f.eval (x i) = f.eval 0 := by
  conv_rhs => rw [Lagrange.eq_interpolate hx hf]
  simp only [Lagrange.interpolate_apply, eval_finset_sum, eval_mul, eval_C]
  exact Finset.sum_congr rfl fun i _ => by
    rw [lagrangeAtZero_eq_basis_eval, mul_comm]

end Vulti
