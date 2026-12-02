package dspy4s.harness.kernel

/** The moves after a crash (4.4): `Moves.closeTurn` of the open turn with `Crashed`, or nothing with no open turn. The
  * old entries never change, and nothing runs an effect with an unknown outcome again automatically.
  */
def repair(s: SessionState): Vector[Move[Life]] = s.asTurn.fold(Vector.empty)(Moves.closeTurn(_, TurnOutcome.Crashed))
