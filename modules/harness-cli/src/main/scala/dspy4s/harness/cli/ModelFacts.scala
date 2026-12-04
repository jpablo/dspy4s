package dspy4s.harness.cli

import dspy4s.harness.host.ListedModels

/** What the endpoint of the model tells about it (CLI_SCREEN.md, 14.4): the size of its context window in tokens, and
  * its levels of the reasoning effort. A fact that the endpoint does not give is empty. The client takes the facts of
  * the model of a session from the cache of its provider and from its entry (docs/code-harness/PROVIDERS.md, 10, item
  * 6, `ModelDesk.facts`).
  */
final case class ModelFacts(window: Option[Long], levels: Vector[String]) derives CanEqual:

  /** The levels that `/reasoning` takes: `none`, then the levels of the endpoint, or `Effort.Common` with no list. */
  def choices: Vector[String] = (Effort.Off +: (if levels.isEmpty then Effort.Common else levels)).distinct

object ModelFacts:

  /** No facts: the endpoint did not answer, or it does not know the model. */
  val unknown: ModelFacts = ModelFacts(None, Vector.empty)

  /** The facts of the model `model` in `text`, the reply of `GET /models`: the entry of `data` whose id is `model`, or
    * ends with `/` and `model`, as `owner/model` (`ListedModels.parse`). A text that is not such a reply, or a reply
    * with no entry of the model, gives `unknown`.
    */
  def parse(text: String, model: String): ModelFacts =
    ListedModels.parse(text, 0L).toOption.flatMap(_.find(model)).fold(unknown)(m => ModelFacts(m.window, m.levels))
