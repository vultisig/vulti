import VultiProofs.Lagrange

/-!
# The Shamir key `k`

Models `crates/vulti-core/src/pq_share.rs` (docs/PQ-HYBRID.md 5.3).

* `deal` builds the coefficient list `[k, c₁, …]` and gives each member the
  Horner evaluation at its point: `horner`.
* `interpolate` weights the shares by `lagrange_at_zero` and adds them.

Proved here:

* `interpolate_recovers_k`: any set of at least `threshold` members
  recovers `k`.
* `one_share_bijective`: in the 2-of-n case one share says nothing about
  `k`.
-/

open Polynomial

namespace Vulti

variable {F : Type*} [Field F] {ι : Type*} [DecidableEq ι]

/-- `coeffs.iter().rev().fold(ZERO, |acc, c| acc * x + c)`. -/
def horner (coeffs : List F) (x : F) : F :=
  coeffs.foldr (fun c acc => acc * x + c) 0

/-- The polynomial a coefficient list stands for, lowest degree first. -/
noncomputable def ofCoeffs : List F → F[X]
  | [] => 0
  | c :: cs => C c + X * ofCoeffs cs

theorem horner_eq_eval (cs : List F) (x : F) :
    horner cs x = (ofCoeffs cs).eval x := by
  induction cs with
  | nil => simp [horner, ofCoeffs]
  | cons c cs ih =>
    have step : horner (c :: cs) x = horner cs x * x + c := rfl
    rw [step, ih]
    simp only [ofCoeffs, eval_add, eval_C, eval_mul, eval_X]
    ring

/-- The first coefficient is the value at zero: the dealt secret. -/
theorem ofCoeffs_eval_zero (k : F) (cs : List F) :
    (ofCoeffs (k :: cs)).eval 0 = k := by
  simp [ofCoeffs]

/-- `threshold` coefficients make a polynomial of degree below `threshold`. -/
theorem ofCoeffs_degree_lt (cs : List F) :
    (ofCoeffs cs).degree < cs.length := by
  rw [degree_lt_iff_coeff_zero]
  induction cs with
  | nil => intro m _; simp [ofCoeffs]
  | cons c cs ih =>
    intro m hm
    have hm' : cs.length + 1 ≤ m := by simpa using hm
    obtain ⟨n, rfl⟩ : ∃ n, m = n + 1 := ⟨m - 1, by omega⟩
    simp only [ofCoeffs, coeff_add, coeff_C_succ, coeff_X_mul, zero_add]
    exact ih n (by omega)

/-- **Any `threshold` members recover `k`.** `cs` holds the random
coefficients, so the threshold is `cs.length + 1`. -/
theorem interpolate_recovers_k (k : F) (cs : List F) {s : Finset ι} {x : ι → F}
    (hx : Set.InjOn x s) (ht : cs.length + 1 ≤ s.card) :
    ∑ i ∈ s, lagrangeAtZero s x i * horner (k :: cs) (x i) = k := by
  simp_rw [horner_eq_eval]
  rw [interpolate_at_zero hx _
    (lt_of_lt_of_le (ofCoeffs_degree_lt _) (by exact_mod_cast ht))]
  exact ofCoeffs_eval_zero k cs

/-- **One share says nothing about `k`** (threshold 2). For a member whose
point `a` is not zero and any secret `k`, the random coefficient `c` and
the share `k + c·a` determine each other. So a uniformly random `c` gives a
uniformly random share whatever `k` is: every `k` fits the share a member
holds, each with exactly one `c`. -/
theorem one_share_bijective (k a : F) (ha : a ≠ 0) :
    Function.Bijective fun c : F => k + c * a := by
  constructor
  · intro c d h
    have h' : k + c * a = k + d * a := h
    exact mul_right_cancel₀ ha (add_left_cancel h')
  · intro y
    refine ⟨(y - k) / a, ?_⟩
    show k + (y - k) / a * a = y
    rw [div_mul_cancel₀ _ ha]
    ring

/-- The 2-of-n share is the Horner evaluation `deal` computes. -/
theorem horner_pair (k c a : F) : horner [k, c] a = k + c * a := by
  simp [horner]
  ring

end Vulti
