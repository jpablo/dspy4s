package dspy4s.harness

import dspy4s.core.contracts.RuntimeContext
import dspy4s.harness.guest.{Files, Llm}
import dspy4s.lm.contracts.{ContentPart, LanguageModel, LmRequest, Message, MessageRole}
import dspy4s.programs.strategies.Predict
import zio.blocks.schema.{DynamicValue, Schema}

/** The input of the `subQuery` leaf (CODE_HARNESS_DESIGN.md, 9): the prompt of an `llmQuery` of a cell.
  *
  * Section 9 names the types `Query` and `Answer`. The review of phase 5 kept the names `SubQuery` and `SubAnswer`,
  * because the signature of a user often has its own type `Answer`, and a wildcard import would clash with it.
  */
final case class SubQuery(prompt: String) derives Schema

/** The output of the `subQuery` leaf (9): the answer to the prompt. */
final case class SubAnswer(answer: String) derives Schema

/** The handler of `Llm^` (5.1, 6, 9): the `subQuery` leaf answers each query of a cell.
  *
  *   - `query` spends one shared call of the budget that `budget` gives (`Budget.spendShared`): the budget of the
  *     program call, or of the turn of a work session (phase 7). It runs the leaf through `host`, so the call has the
  *     context of the program call and its trace reaches the trace of the call. The call has the adapter of that
  *     context in a `MarkerAdapter`, so a near-marker of the reply, for example `[[ ## completed ##]]`, counts as the
  *     exact marker and is no part of the answer. The call has the options that `options` gives at the time of the
  *     call: the options of the model of the session, for example `reasoning_effort`, as a call to the policy has them
  *     (CLI_SCREEN.md, 14.4). A review of 2026-12-03 found an `llmQuery` with no `reasoning_effort` in a session at the
  *     effort `high`. A spent budget and a failed model call throw an exception with a plain message, so the cell
  *     fails.
  *   - `queryBatched` runs at most `width` queries at the same time on host threads, and keeps the order of the
  *     prompts. Each prompt spends one call of the budget. When one query fails, it throws, and the message has the
  *     index of that prompt. A cell cannot start a thread, but the host can (6).
  *   - `queryImages` sends the prompt and the images of `images` to the model of the context in one request, with no
  *     adapter, and the text of the first output is the answer (CODE_HARNESS_DESIGN.md 9, choice 24). It checks the
  *     budget, the model and each file before it spends one shared call, so a refused call spends none. A model that
  *     does not declare image input (`LanguageModel.supportsImageInput`) gets no request. With no `images`, the call
  *     throws, because the session reads no files.
  *   - `queryBatched` with more prompts than the shared calls that are left (`Budget.left`) throws before its first
  *     call, so it spends no call. The message gives the number of calls that are left, so the next cell can send fewer
  *     prompts. Before this check, a batch made each call that the budget allowed, and then the cell failed with no
  *     answer, so the batch spent the budget for nothing.
  */
final class LeafLlm(
    leaf   : Predict[SubQuery, SubAnswer],
    budget : () => Budget,
    host   : HostThreads,
    width  : Int,
    options: () => DynamicValue.Record,
    images : Option[ImageFiles] = None
) extends Llm:

  def query(prompt: String): String =
    budget().spendShared().left.foreach(error => throw IllegalStateException(s"llmQuery: $error"))
    val now = options()
    host.run(leaf(SubQuery(prompt), now)(using MarkerAdapter.leafContext(summon[RuntimeContext]))) match
      case Right(prediction) => prediction.output.answer
      case Left(error)       => throw IllegalStateException(s"llmQuery: the model call failed: ${error.message}")

  override def queryImages(prompt: String, paths: Vector[String])(using Files): String =
    val files = images.getOrElse(throw IllegalStateException("llmQueryImages: this session reads no files"))
    budget().checkShared().left.foreach(error => throw IllegalStateException(s"llmQueryImages: $error"))
    host.run {
      val model = summon[RuntimeContext].lm match
        case Some(lm: LanguageModel) => lm
        case _                       => throw IllegalStateException("llmQueryImages: this session has no model")
      if !model.supportsImageInput then throw IllegalStateException(LeafLlm.noImages(model.id))
      val parts = files.load(paths).map(_.part)
      budget().spendShared().left.foreach(error => throw IllegalStateException(s"llmQueryImages: $error"))
      val message = Message(MessageRole.User, parts = ContentPart(kind = "text", payload = prompt) +: parts)
      model.call(LmRequest(model = model.id, messages = Vector(message), options = options())) match
        case Right(response) => response.outputs.headOption.map(_.text).filter(_.trim.nonEmpty)
            .getOrElse(throw IllegalStateException("llmQueryImages: the model gave no text"))
        case Left(error) => throw IllegalStateException(s"llmQueryImages: the model call failed: ${error.message}")
    }

  def queryBatched(prompts: Vector[String]): Vector[String] =
    LeafLlm.fits("llmQueryBatched", prompts.size, "prompt", "prompts", budget())
    inBatch(prompts, width)(query) match
      case Right(answers)     => answers
      case Left((i, failure)) =>
        throw IllegalStateException(s"llmQueryBatched: the prompt $i failed: ${plainMessage(failure)}")

object LeafLlm:

  /** The error of `llmQueryImages` for a model that does not declare image input (choice 24). */
  private[harness] def noImages(model: String): String =
    s"llmQueryImages: the model $model of this session takes no images, so no request went out. When the model takes " +
      "images, the person can write \"images\": true in its entry of the provider file."

  /** Throws before a batch of `size` items when the shared calls of `budget` that are left are fewer than `size`
    * (`Budget.left`), with no spend. `op` names the call, and `item` and `items` name one item and more items, for
    * example `prompt` and `prompts`. A closed budget also throws, with its error. A batch with no items does not throw.
    */
  private[harness] def fits(op: String, size: Int, item: String, items: String, budget: Budget): Unit =
    if size > 0 then
      budget.checkShared().left.foreach(error => throw IllegalStateException(s"$op: $error"))
      val left = budget.left
      if size > left then
        throw IllegalStateException(
          s"$op: ${counted(size, item, items)} need at least ${counted(size, "model call", "model calls")}, and " +
            s"the budget has only ${counted(left, "call", "calls")} left for queries and children. No call ran. " +
            s"Send at most $left, for example only the parts that grep found."
        )

/** For example `1 prompt` and `2 prompts`: `n` with the word `one` for 1, and with the word `more` for each other
  * number.
  */
private[harness] def counted(n: Int, one: String, more: String): String = if n == 1 then s"1 $one" else s"$n $more"

/** The message of an exception, or its name when it has no message. */
private[harness] def plainMessage(e: Exception): String = Option(e.getMessage).getOrElse(e.toString)
