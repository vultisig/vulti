import Mathlib.Data.ZMod.Basic

/-!
# Device ids as field points

`group.rs` turns a device id (a `u8`, never zero) into the scalar
`Scalar::from(id as u64)`. The theorems in this project ask for the
members' points to be distinct, and the secrecy theorem asks for a point
that is not zero. Both hold for every prime-order scalar field Vulti uses,
because the modulus is far above 255.
-/

namespace Vulti

/-- Distinct device ids are distinct scalars. -/
theorem id_injective (p : ℕ) (hp : 255 < p) :
    Function.Injective fun i : Fin 256 => ((i : ℕ) : ZMod p) := by
  intro a b h
  have h' : (a : ℕ) % p = (b : ℕ) % p := (ZMod.natCast_eq_natCast_iff' _ _ _).mp h
  rw [Nat.mod_eq_of_lt (by omega), Nat.mod_eq_of_lt (by omega)] at h'
  exact Fin.ext h'

/-- A device id that is not zero is not the zero scalar. -/
theorem id_ne_zero (p : ℕ) (hp : 255 < p) (i : Fin 256) (hi : i ≠ 0) :
    ((i : ℕ) : ZMod p) ≠ 0 := by
  intro h
  refine hi (id_injective p hp ?_)
  show ((i : ℕ) : ZMod p) = (((0 : Fin 256) : ℕ) : ZMod p)
  simpa using h

end Vulti
