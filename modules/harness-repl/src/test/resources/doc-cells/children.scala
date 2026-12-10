// mode: children
// The cells of the part "Children" of site/docs/harness/guest-api.md. DocCellLaws runs them in order, in one REPL.

// --8<-- [start:a-child-for-each-error]
val log    = "logs/app.log"
val errors = grep(log, "ERROR", 20)
val tasks  = errors.map { hit =>
  val near = readLines(log, (hit.line - 50).max(1), 100).mkString("\n")
  val task = s"Find the cause of the error at line ${hit.line} of the log. Use grep with from and to for more lines."
  (task, Map("log" -> log, "near" -> near))
}
val causes = rlmBatched[String](tasks)
errors.zip(causes).foreach {
  case (hit, Right(cause)) => println(s"line ${hit.line}: $cause")
  case (hit, Left(error))  => println(s"line ${hit.line}: the child failed: $error")
}
// --8<-- [end:a-child-for-each-error]
