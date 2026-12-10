package dspy4s.harness

import dspy4s.core.contracts.{ConfigurationError, DspyError, FieldSpec, RuntimeContext}
import dspy4s.core.contracts.SignatureLayout
import dspy4s.core.data.RawPrediction
import dspy4s.harness.guest.{Data, DataShape, Mode, Scope, preamble}
import dspy4s.harness.kernel.*
import dspy4s.harness.sandbox.{Layout, Profiles, SandboxedShell}
import dspy4s.lm.contracts.LanguageModel
import dspy4s.programs.contracts.{Module, ModuleLifecycle, Prediction, ProgramCall}
import dspy4s.programs.strategies.Predict
import dspy4s.signatures.{Shape, Signature}
import zio.blocks.schema.json.Json

import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.{FileVisitResult, Files as JFiles, Path, SimpleFileVisitor, StandardCopyOption}
import java.util.Comparator
import scala.util.Try

/** A harness for one task (9): a dspy4s `Module`, so the optimizers take it.
  *
  * `forward` copies the workspace, starts a journal in memory and a REPL with the handlers of the mode, and sends an
  * `Input` with the values of the input fields (5.1). Then it runs `drive` and reads the last `TurnEnded`. `Submitted`
  * gives the output through `Data[O]`. `Replied` and `Exhausted` run the `finisher` leaf. `Failed`, `Aborted` and
  * `Crashed` give a `DspyError`, and the error of `Aborted` gives the reason of the stop. A copy or a private folder
  * that fails also gives a `DspyError`. An exception closes an open turn with a stop, the entries of a repair and
  * `TurnEnded(Crashed)` (4.4). An interrupt of the thread of the call does the same, and the flag of the thread stays
  * set (9). This path needs no writer and no thread other than the cell thread. After a cell that confuses the
  * compiler, the effects start a new REPL with the preamble, the store and the note of lost names (6). At the end of
  * the call, the current REPL is closed, the budget of the tree is closed, `env.journals` gets the journal on each
  * path, and the copy and the private folders are gone.
  *
  * Since phase 5, a cell has `Llm^` and `Children^` (8.1). The `subQuery` leaf answers `llmQuery`, and `rlm` runs a
  * child turn inside the cell. A child has the same path as the top session of the call (`SessionTree.session`): its
  * own journal, a new REPL, the same `policy` leaf, the window strategy, and the same copy of the workspace with the
  * same files and shell (8.1: "The scope of the parent"). Only `submit` gives the value of a child (5.1). The policy
  * calls of the whole tree and the queries take from one `Budget` of `limits.modelCalls` calls, the top session keeps
  * the calls of its next steps, and a REPL at the depth `limits.depth` has no `Children^` (8.2).
  *
  * A proposal for the review: the harness has the leaves `policy`, `finisher` and `subQuery`, the leaves that run in a
  * program call. `goal` comes with the goals of sessions in phase 7.
  */
final case class Harness[I, O](
    signature: Signature[I, O],
    policy   : Predict[PolicyInput[ProgramTask], PolicyStep],
    finisher : Predict[FinishInput, O],
    subQuery : Predict[SubQuery, SubAnswer],
    strategy : ContextStrategy,
    env      : HarnessEnv,
    limits   : HarnessLimits
)(using val inputData: Data[I], val outputData: Data[O])
    extends Module[I, O]:
  val moduleName: String = "harness"

  protected val lifecycle: ModuleLifecycle[I] = ModuleLifecycle.typed(signature.inputShape)

  protected def forward(call: ProgramCall[I])(using RuntimeContext): Either[DspyError, Prediction[O]] =
    val id      = SessionTree.newId()
    val journal = MemoryJournal(() => System.currentTimeMillis(), env.secrets)
    // `Module.apply` installs the context of the call, so a query and a child on another thread get it (9).
    val host = HostThreads.ofThisThread()
    // `env.journals` gets the journal also after an error that `repaired` does not catch, for example a fatal error.
    try SessionTree.repaired(journal) {
        Harness.inFolder(Harness.forkWorkspace(env.workspace)) { fork =>
          Harness.inFolder(JFiles.createTempDirectory("dspy4s-journals-")) { journals =>
            val layout = Layout.forSession(env.home, journals, Layout.hooksFolder(fork).toVector)
            Harness.inFolder(layout.temp)(_ => run(call.input, fork, layout, journal, host, id))
          }
        }
      }
    finally env.journals(id, journal.log)

  /** The mode of a session at `depth` of a call (5.2, 8.2): the mode of the environment at the top, and
    * `base.meet(Mode.closed)` for a child (`SessionTree.modeAt`).
    */
  private[harness] def modeAt(depth: Int): Mode = SessionTree.modeAt(env.mode, Mode.closed, limits, depth)

  /** The tree of a call with `parts`: the leaves, the limits, the secrets and the mode of this harness. */
  private def treeOf(parts: TreeParts): SessionTree =
    SessionTree(policy, subQuery, limits, env.secrets, env.mode, parts, factsOf, strategy)

  /** The limits and the sandbox of an activation of `config` in this harness, for its `Activate`. */
  private def factsOf(config: SessionConfig): HostFacts = limits.facts(env.backend, env.hosts, env.home, config.env)

  /** The work of one call in the copy `fork`. */
  private def run(input: I, fork: Path, layout: Layout, journal: MemoryJournal, host: HostThreads, id: SessionId)(using
      RuntimeContext
  ): Either[DspyError, Prediction[O]] =
    val fields = inputData.encode(input) match
      case Json.Object(pairs) => pairs.toVector
      case _                  => Vector.empty
    val inputShapes = inputData.shape match
      case DataShape.Record(_, shapes) => shapes()
      case _                           => Vector.empty
    for
      _       <- Either.cond(fields.nonEmpty || inputShapes.isEmpty, (), ConfigurationError("the input is not a record"))
      text    <- preamble(outputData.shape, inputShapes).left.map(e => ConfigurationError(s"no preamble: $e"))
      outcome <- top(fields, text, fork, layout, journal, host, id)
      output  <- result(outcome, fields, journal)
    yield output

  /** The top session of a call: the files and the shell of the copy, which each child shares (8.1), the budget of the
    * tree, and the turn (`SessionTree`). At the end of the call, the budget closes, so a child that outlives the call
    * can make no more calls (9), and the shell closes.
    */
  private def top(
      fields : Vector[(String, Json)],
      text   : String,
      fork   : Path,
      layout : Layout,
      journal: MemoryJournal,
      host   : HostThreads,
      id     : SessionId
  )(using RuntimeContext): Either[DspyError, TurnOutcome] =
    val scope   = Scope.Fork(fork.toString, env.workspace.fold("")(_.toString))
    val profile = Profiles.forMode(env.mode, Layout.real(fork), layout, env.hosts, env.backend.exists(_.closesNames))
    val budget  = Budget(limits.modelCalls)
    val files   = LocalFiles(fork, profile, layout.secretNames)
    val parts   = Harness.programParts(budget, host, scope, env.journals).copy(files = Some(files), root = Some(fork))
    val config  = treeOf(parts).configAt(0, text, scope, ModelChoice(Harness.modelName, Map.empty))
    val shell   = SandboxedShell(config, layout, env.hosts, env.backend, limits.execTimeout)
    val tree    = treeOf(parts.copy(shell = Some(shell)))
    try
      val task = SessionTree.programTask(Harness.instructions(signature), fields, Some(text))
      tree.session(config, task, fields, 0, journal, id, Source.User)
    finally
      budget.close()
      shell.close()

  /** The output of the call from the outcome of its turn. The call of the finisher has the adapter of the context in a
    * `MarkerAdapter`, so a near-marker of its reply, for example `[[ ## completed ##]]`, counts as the exact marker.
    */
  private def result(outcome: TurnOutcome, fields: Vector[(String, Json)], journal: MemoryJournal)(using
      RuntimeContext
  ): Either[DspyError, Prediction[O]] =
    SessionTree.submitted(outcome, journal.log, outputData).flatMap {
      case Some(output) => Right(Prediction(output, RawPrediction(signature.outputShape.encode(output))))
      case None         =>
        val finish = FinishInput(
          Harness.task(Harness.instructions(signature), fields),
          Harness.transcript(journal.log, limits.turnTextChars)
        )
        finisher(finish)(using MarkerAdapter.leafContext(summon[RuntimeContext]))
    }

object Harness extends HarnessGivens:

  /** The first instructions of the policy leaf: the work rules (9). An optimizer can change them. */
  val policyInstructions: String =
    "Solve the task with Scala 3 code in a REPL. At each step, give a short text and the code of one cell. The cell " +
      "runs, and the next step sees its output. Use the functions of the API reference. Keep a value for a later cell " +
      "in a val or in the store. Prefer a Vector or a List to an Array, and convert the result of split at once, " +
      "for example text.split(\",\").toVector. When you have the result, call submit with it. A step with no code " +
      "ends the work. In that step, leave out the code field."

  /** The first instructions of the finisher leaf. */
  val finisherInstructions: String = "Give the output of the task from the steps of the work."

  /** The first instructions of the subQuery leaf, which answers `llmQuery` (9). They set no length, because the prompt
    * of the cell can ask for a list or a long extract. An optimizer can change them.
    */
  val subQueryInstructions: String = "Answer the prompt of the code."

  /** The description of each field of the policy, by name (CODE_HARNESS_DESIGN.md, 10.6). The system message shows each
    * one after the name of its field. A measured request (2026-11-12) showed each field with no description, so the
    * model did not know what a field held. The texts fit a work session and a program call.
    */
  val policyFields: Map[String, String] = Map(
    "task"         -> "What to do, and the facts of the place of the work.",
    "apiReference" -> "The calls that a cell can make: Scala source with comments.",
    "memory"       -> (
      "What the context strategy keeps of the turns before the history: lines or a summary, with references, " +
        "or empty. Its first line tells its form. zoom(ref) reads a part, and search(words) finds a message."
    ),
    "userRequest" -> "The person's messages for this turn, oldest first. Later messages can change the request.",
    "status"      -> (
      "The number of this step and the keys of the store. In a chat, also the times of the turn. In a top " +
        "session, also the model calls that are left for queries and children."
    ),
    "observation" -> "The latest cell output, harness notes, and other incoming messages. History labels each speaker.",
    "history"     -> (
      "The steps before this one, oldest first: earlier turns, then this turn. The newest earlier turns are " +
        "complete while they fit. A note can take the place of a part that was left out, and the note tells how to " +
        "read it."
    ),
    "reasoning" -> "Your thoughts before the text and the code.",
    "text"      -> "A short text for the person about this step.",
    "code"      -> "The Scala 3 code of one cell. A step with no code ends the turn."
  )

  /** The signature of the policy leaf with `instructions` and the descriptions of `policyFields`, for a task of type
    * `T`: `ProgramTask` for a program call, and `WorkTask` of harness-host for a work session. Each policy of the
    * harness and of a work session has this signature. It is `inline`, so the derivation finds the form of `T` where
    * `T` is known (docs/signatures/PROMPT_FORMS.md, 7.5 and 7.8).
    */
  inline def policySignature[T](instructions: String): Signature[PolicyInput[T], PolicyStep] =
    withPolicyFields(Signature.derived[PolicyInput[T], PolicyStep]("policy", instructions))

  /** `base` with the descriptions of `policyFields` in its layout. The shapes, and so the view, stay. */
  private[harness] def withPolicyFields[I, O](base: Signature[I, O]): Signature[I, O] =
    val layout                                                  = base.layout
    def described(fields: Vector[FieldSpec]): Vector[FieldSpec] =
      fields.map(field => policyFields.get(field.name).fold(field)(text => field.copy(description = Some(text))))
    SignatureLayout.create(
      layout.name,
      described(layout.inputFields),
      described(layout.outputFields),
      layout.instructions
    )
      .fold(
        error => throw IllegalStateException(s"the policy signature is not valid: ${error.message}"),
        made => base.copy(layout = made)
      )

  /** The policy leaf of a program call with the instructions and the settings of `policy`, the policy leaf of another
    * kind of task. The probe of a work runtime runs a program call with the leaf of the work sessions. The demos stay
    * out, because a demo of `policy` holds a task of another type.
    */
  def programPolicy[T](policy: Predict[PolicyInput[T], PolicyStep]): Predict[PolicyInput[ProgramTask], PolicyStep] =
    Predict(
      signature = policySignature[ProgramTask](policy.signature.instructions.getOrElse("")),
      name = policy.name,
      runtime = policy.runtime,
      config = policy.config,
      lm = policy.lm,
      tools = policy.tools,
      decisions = policy.decisions
    )

  /** The name of the model of the runtime, for the configuration of the session. */
  private def modelName(using context: RuntimeContext): String =
    context.lm.collect { case model: LanguageModel => model.id }.getOrElse("none")

  /** The parts of the tree of a program call (`TreeParts`): `budget`, `host`, `scope` and the sink `journals` of the
    * journals of the children, which gets the journal of each child at its end (`ChildJournals.atEnd`), with no files
    * and no shell yet. A child gets `Mode.closed` as its ceiling (5.2), and its policy calls run on its thread
    * (`PolicyRunner.Direct`).
    */
  private[harness] def programParts(
      budget  : Budget,
      host    : HostThreads,
      scope   : Scope,
      journals: (SessionId, Vector[Logged]) => Unit
  ): TreeParts =
    TreeParts(budget, host, None, None, None, scope, Mode.closed, journals = ChildJournals.atEnd(journals))

  /** A harness for `signature` with the first leaves: a policy with `policyInstructions`, a finisher that gives the
    * output fields of `signature`, and a subQuery leaf with `subQueryInstructions`. The three leaves have the names
    * `policy`, `finisher` and `subQuery`, and the window strategy.
    */
  def forTask[I: Data, O: Data](
      signature: Signature[I, O],
      env      : HarnessEnv,
      limits   : HarnessLimits = HarnessLimits()
  ): Harness[I, O] =
    val policy   = policySignature[ProgramTask](policyInstructions)
    val finisher =
      Signature.fromShapes("finisher", finisherInstructions, Shape.derived[FinishInput], signature.outputShape)
    val subQuery = Signature.derived[SubQuery, SubAnswer]("subQuery", subQueryInstructions)
    Harness(
      signature,
      Predict(policy, name = Some("policy")),
      Predict(finisher, name = Some("finisher")),
      Predict(subQuery, name = Some("subQuery")),
      Window,
      env,
      limits
    )

  /** A copy of `workspace` in a new private folder under `parent`, or an empty folder for `None` (9). The copy keeps
    * the symbolic links as links. It leaves out each file that is not a regular file, a folder or a link, such as a
    * named pipe, a socket or a device, because the open of a named pipe can wait with no limit. On an exception, the
    * part of the copy is deleted, and the exception goes on. The caller deletes the folder.
    */
  def forkWorkspace(workspace: Option[Path], parent: Path = Path.of(System.getProperty("java.io.tmpdir"))): Path =
    val created = JFiles.createTempDirectory(parent, "dspy4s-fork-")
    try
      val fork = Layout.real(created)
      workspace.foreach { source =>
        val from = Layout.real(source)
        JFiles.walkFileTree(
          from,
          new SimpleFileVisitor[Path]:
            override def preVisitDirectory(dir: Path, attributes: BasicFileAttributes): FileVisitResult =
              JFiles.createDirectories(fork.resolve(from.relativize(dir).toString)): Unit
              FileVisitResult.CONTINUE
            override def visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult =
              val target = fork.resolve(from.relativize(file).toString)
              if attributes.isSymbolicLink then JFiles.createSymbolicLink(target, JFiles.readSymbolicLink(file)): Unit
              else if !attributes.isOther then JFiles.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES): Unit
              FileVisitResult.CONTINUE
        ): Unit
      }
      fork
    catch
      case e: Exception =>
        delete(created)
        throw e

  /** The text of the API reference (5.1) for a cell of `mode`: a header, and the parts of the source text of the guest
    * API that compile in `mode` (`ApiReference`). The policy input holds it as a typed `ApiText` (`ApiText.of`).
    */
  def apiReference(mode: Mode): String = ApiText.render.render(ApiText.of(mode)).layout

  /** The instructions of a signature: the head of the task of a call. */
  private[harness] def instructions(signature: Signature[?, ?]): String =
    signature.layout.instructions.filter(_.trim.nonEmpty).getOrElse("Do the task.")

  /** The text of the task of `SessionTree.programTask` (`ProgramTask.render`), for the task of the finisher. */
  private[harness] def task(head: String, fields: Vector[(String, Json)], preamble: Option[String] = None): String =
    ProgramTask.render.render(SessionTree.programTask(head, fields, preamble)).layout

  /** The steps of a call as text for the finisher, in about `max` characters (`HarnessLimits.turnTextChars`). A step
    * gives its text and its code. The output of a cell comes after a label with the outcome of the cell in words
    * (`CellOutcome.words`), for example `Output (the cell did not compile):`. So the finisher reads the outcome in
    * words, and not as a Scala value. A step whose reply did not parse gives the text of `UnparsedNote.step`, with the
    * parse error and the start of the reply (9).
    *
    * Each of these texts is a part. A transcript that does not fit keeps its newest parts whole, and its first line is
    * the note of the cut (`transcriptCut`), so the finisher sees the last steps of the work and knows that the start is
    * gone. When the newest part alone does not fit, it keeps its start and its end (`Window.ends`). Before the review
    * of 2026-12-09 (finding 2), the cut kept the start of the work, so a call with long outputs gave the finisher only
    * its first steps.
    */
  private[harness] def transcript(log: Vector[Logged], max: Int): String =
    val parts = log.map(_.entry).collect {
      case Entry.Acted(_, text, code)         => (Vector(text) ++ code.map(c => s"```scala\n$c\n```")).mkString("\n")
      case Entry.Observed(output, outcome, _) => s"Output (${outcome.words}):\n$output"
      case Entry.Unparsed(error, start)       => UnparsedNote.step(error, start)
    }
    val whole = parts.mkString("\n\n")
    if whole.length <= max then whole
    else
      // The note of all the parts is at least as long as the note of the cut, so the kept parts and the note fit.
      val room  = max - transcriptCut(parts.size).length - 2
      val kept  = Window.newest(parts, room)(_.length + 2)
      val shown = if kept.nonEmpty then kept else parts.lastOption.toVector.map(last => Window.ends(last, room, cutOf))
      s"${transcriptCut(parts.size - shown.size)}\n\n${shown.mkString("\n\n")}"

  /** The first line of a transcript that does not fit: the number of the oldest parts that the cut left out. */
  private[harness] def transcriptCut(parts: Int): String =
    s"[The $parts oldest parts of the work are cut, so that the newest parts fit.]"

  /** The note in a part of a transcript that alone does not fit, with the number of characters that the cut removed. */
  private def cutOf(omitted: Int): String = s"\n[$omitted characters were cut from the middle.]\n"

  /** Gives the result of `body` for `folder`, and deletes the folder after it. */
  private def inFolder[A](folder: Path)(body: Path => A): A =
    try body(folder)
    finally delete(folder)

  /** Deletes a folder and each file in it, and gives nothing when a part is gone. */
  private def delete(folder: Path): Unit =
    if JFiles.exists(folder) then
      Try {
        val paths = JFiles.walk(folder)
        try paths.sorted(Comparator.reverseOrder[Path]()).forEach(p => Try(JFiles.deleteIfExists(p)): Unit)
        finally paths.close()
      }: Unit
