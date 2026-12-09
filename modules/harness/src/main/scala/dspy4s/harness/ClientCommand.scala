package dspy4s.harness

import dspy4s.harness.kernel.{ArgMatch, GuardRule, Verdict, VerdictRule}

/** The kind of a line of the terminal client that a cell gives to `command(line)` (phase 2 of the manual, the request
  * of 2026-12-02). The person chose which commands the model can run, and which ones need the approval of the person:
  *
  *   - a view shows a state and changes nothing, so it runs at once: `/status`, `/config`, `/jobs`, `/reasoning`,
  *     `/goal`, `/model`, `/models`, `/models --all` and `/providers`;
  *   - a change waits for the approval of the person (`AskRule`): `/reasoning LEVEL`, `/goal set TEXT`, `/goal off`,
  *     `/inspect [on|off]`, `/model NAME` and `/models` with a word (docs/code-harness/PROVIDERS.md, 7);
  *   - each `/providers` line with a word stays with the person, so no key goes through the model;
  *   - each other command of the client stays with the person, so a cell gets an error with the reason. The kernel
  *     starts a goal loop only for the person (`Rejection.NotPerson`), and it refuses `/close` while a turn is open,
  *     and a cell always runs in a turn.
  *
  * The client runs the line with its own parser and views (`ClientCommands` of harness-host), so the model gets the
  * same text as the person. The recorder gives each call the arguments `line` and `kind`, so the guard tells a view
  * from a change.
  */
object ClientCommand:

  /** The kind of a line. */
  enum Kind derives CanEqual:
    case View
    case Change

    /** A command that only the person types, with the reason in words for the model. */
    case PersonOnly(reason: String)

    /** A text that is not a command of the client. */
    case Unknown

  /** The value of the argument `kind` of a call that changes something. */
  val ChangeWord: String = "change"

  /** The value of the argument `kind` of a view. */
  val ViewWord: String = "view"

  /** The rule of the guard of each session of the person: a call of `command` that changes something waits for the
    * approval of the person.
    */
  val AskRule: VerdictRule = VerdictRule(GuardRule("command", ArgMatch.Prefix("kind", ChangeWord)), Verdict.Ask)

  /** The commands that change only the client of the person, or move it to another session. */
  private val ClientOnly: Set[String] =
    Set("/quit", "/wait", "/reasoning-display", "/help", "/show", "/sessions", "/open", "/reopen", "/controller")

  /** The words after `/models` that change the models. */
  private val ModelWords: Set[String] = Set("enable", "disable", "add", "refresh", "default")

  /** The kind of `line`. The words of the line are split at the spaces. */
  def kindOf(line: String): Kind =
    line.trim.split("\\s+").toList match
      case List("/status") | List("/config") | List("/jobs") | List("/reasoning") | List("/goal") => Kind.View
      case List("/model") | List("/models") | List("/models", "--all") | List("/providers")       => Kind.View
      case List("/strategy")                                                                      => Kind.View
      case List("/reasoning", _) | List("/goal", "off") | List("/inspect")                        => Kind.Change
      case List("/inspect", "on" | "off")                                                         => Kind.Change
      case "/goal" :: "set" :: text if text.nonEmpty                                              => Kind.Change
      case List("/model", _)                                                                      => Kind.Change
      case List("/strategy", _)                                                                   => Kind.Change
      case "/models" :: word :: _ if ModelWords.contains(word)                                    => Kind.Change
      case "/providers" :: _ :: _                                                                 =>
        Kind.PersonOnly("only the person changes a provider. Tell the person to type the /providers line.")
      case "/goal" :: "on" :: _ =>
        Kind.PersonOnly("only the person starts a goal loop. Tell the person to type /goal on N.")
      case "/close" :: _ =>
        Kind.PersonOnly("a session cannot close itself during its turn. Tell the person to type /close after the turn.")
      case "/allow" :: _               => Kind.PersonOnly("only the person approves a call with /allow.")
      case ("/stop" | "/stopall") :: _ =>
        Kind.PersonOnly("a step with no code ends the turn. /stop and /stopall are for the person.")
      case "/stopjob" :: _                          => Kind.PersonOnly("a cell stops a job with stopJob(job).")
      case first :: _ if ClientOnly.contains(first) =>
        Kind.PersonOnly(s"$first changes only the client of the person, so a cell cannot run it.")
      case _ => Kind.Unknown

  /** The word of the argument `kind` of a call of `kind`, or none for a line that a cell cannot run. */
  def word(kind: Kind): Option[String] =
    kind match
      case Kind.View                         => Some(ViewWord)
      case Kind.Change                       => Some(ChangeWord)
      case Kind.PersonOnly(_) | Kind.Unknown => None

  /** The error of a line that a cell cannot run, or none for a line that it can run. */
  def refusal(line: String): Option[String] =
    kindOf(line) match
      case Kind.PersonOnly(reason) => Some(s"${line.trim}: $reason")
      case Kind.Unknown            =>
        // `/effort` is now `/reasoning` (2026-12-02), and the client gives the same hint.
        val renamed = line.trim.split("\\s+").toList match
          case "/effort" :: rest => Some(s"/effort is now /reasoning. Type ${("/reasoning" +: rest).mkString(" ")}.")
          case _                 => None
        Some(renamed.getOrElse(
          s"${line.trim} is not a command that a cell can run. A cell can run /status, /config, /jobs, /reasoning, " +
            "/goal, /model, /strategy, /models, /models --all, /providers, /reasoning LEVEL, /goal set TEXT, /goal off, " +
            "/inspect [on|off], /model NAME, /strategy NAME and /models with enable, disable, add, refresh or default."
        ))
      case Kind.View | Kind.Change => None
