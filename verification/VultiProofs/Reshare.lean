import VultiProofs.Lagrange

/-!
# Reshare keeps the secret

Models `pq_share::reshare_part` and `pq_share::sum` (docs/PQ-HYBRID.md
5.4). Each participant `i` of the old member set `P` deals a fresh
polynomial `g i` whose constant is `λ_i · (its old share)`. A new member's
share is the sum of the parts it receives.

`reshare_keeps_secret`: any `threshold` new members interpolate to the old
secret. The same statement covers the P-384 reshare of `x`, which uses the
same arithmetic over another field.
-/

open Polynomial

namespace Vulti

variable {F : Type*} [Field F] {ι κ : Type*} [DecidableEq ι] [DecidableEq κ]

theorem reshare_keeps_secret
    {P : Finset ι} {x : ι → F} (hx : Set.InjOn x P)
    (f : F[X]) (hf : f.degree < P.card)
    (g : ι → F[X])
    (hg0 : ∀ i ∈ P, (g i).eval 0 = lagrangeAtZero P x i * f.eval (x i))
    {T : Finset κ} {y : κ → F} (hy : Set.InjOn y T)
    (hgd : ∀ i ∈ P, (g i).degree < T.card) :
    ∑ m ∈ T, lagrangeAtZero T y m * ∑ i ∈ P, (g i).eval (y m) = f.eval 0 := by
  have hG : (∑ i ∈ P, g i).degree < T.card :=
    lt_of_le_of_lt (degree_sum_le P g)
      ((Finset.sup_lt_iff (WithBot.bot_lt_coe _)).2 hgd)
  have h := interpolate_at_zero hy (∑ i ∈ P, g i) hG
  simp only [eval_finset_sum] at h
  rw [h, Finset.sum_congr rfl hg0]
  exact interpolate_at_zero hx f hf

end Vulti
