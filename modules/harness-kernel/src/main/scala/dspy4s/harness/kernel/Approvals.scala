package dspy4s.harness.kernel

import zio.blocks.schema.json.Json

/** What the handler `guarded` does with a call (5.5). */
enum GuardResult derives CanEqual:
  case Run

  /** The call waits for a person. The rule has `Exact` arguments: the narrowest rule. */
  case NeedsPerson(rule: GuardRule)

  case Refused(reason: String)

/** The check of a call (5.5). The handler `guarded` calls it after the commit of `EffectStarted`, so it reads the
  * grants at that place. A grant changes only `Ask`, and a session with no person never gets `NeedsPerson`.
  */
def guardCheck(s: SessionState, op: String, args: Json): GuardResult =
  val host = op == GuardRule.HostExecOp
  if host && !s.config.hostExec then GuardResult.Refused("host execution is disabled for this session")
  else
    val exact   = GuardRule(op, ArgMatch.Exact(args))
    val granted = s.grants.exists { grant =>
      if host then grant.lifetime == GrantLifetime.Once && grant.rule == exact
      else grant.rule.matches(op, args)
    }
    val verdict = s.config.guard.verdict(op, args).join(if host then Verdict.Ask else Verdict.Allow)
    verdict match
      case Verdict.Allow                           => GuardResult.Run
      case Verdict.Deny                            => GuardResult.Refused("a rule denies this call")
      case Verdict.Ask if granted                  => GuardResult.Run
      case Verdict.Ask if s.config.owner.hasPerson => GuardResult.NeedsPerson(exact)
      case Verdict.Ask                             => GuardResult.Refused("no person can answer in this session")

/** True when the goal check can run (8.5): a loop is on, and the session has a goal, no open turn, no release, no
  * pending call, and no turn that can start. A message that waits can start a turn only when the limit of the
  * unattended turns does not hold it. A check either starts a turn or ends the loop, so it runs once after the start of
  * a loop and once after each `TurnEnded`.
  */
def goalCheckDue(s: SessionState): Boolean =
  s.loop.isDefined && s.config.goal.nonEmpty && !s.closed && !s.releasing && s.position == Position.NoTurn &&
    s.pending.isEmpty && (s.waiting == 0 || held(s))
