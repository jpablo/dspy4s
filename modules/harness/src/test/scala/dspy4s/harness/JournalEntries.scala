package dspy4s.harness

import dspy4s.harness.kernel.{Command, Entry, Move, Rejection, SessionState, Source}

extension (journal: Journal)

  /** A commit of raw entries, for a test (SESSION_STATE.md, 4.6). Each entry becomes a checked move at the state of the
    * journal (`Move.checkedAll`), and an entry that does not fit gives `Rejection.OutOfOrder`, as before the moves. The
    * code of the harness makes its moves with the transitions of `Moves`.
    */
  def commitEntries(entries: Entry*): Either[Rejection, SessionState] =
    Move
      .checkedAll(journal.state, entries.toVector)
      .left
      .map(e => Rejection.OutOfOrder(e.entry))
      .flatMap(moves => journal.run(Command.Commit(moves), Source.Harness))
