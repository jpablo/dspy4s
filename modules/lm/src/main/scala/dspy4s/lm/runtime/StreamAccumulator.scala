package dspy4s.lm.runtime

import dspy4s.lm.contracts.LmChunk
import dspy4s.lm.contracts.LmMode
import dspy4s.lm.contracts.LmOutput
import dspy4s.lm.contracts.LmToolCallDelta
import dspy4s.lm.providers.ToolCallAssembler
import dspy4s.core.contracts.DynamicValues
import zio.blocks.schema.{DynamicValue, PrimitiveValue}

import scala.collection.mutable

/** The output of a stream, built from its chunks in order (upstream lm15 `StreamAccumulator` in
  * `dspy/_vendor/lm15/result.py`, read through `legacy_output` in `dspy/clients/call_result.py`):
  *
  *   - The text is the joined text of the chunks.
  *   - The tool calls come from the tool-call deltas of the chunks, with the rule of `mode`
  *     ([[ToolCallAssembler.assemble]]).
  *   - The reasoning is the joined reasoning of the chunks, as the output of a plain call. The citations are the
  *     citations of the chunks in order, as the output of a plain call in the Responses mode.
  *   - The answers of a decision reply are the answers of the last chunk that has them ([[LmChunk.answers]]).
  *   - In the chat mode, the metadata has the `finish_reason` of the last chunk with a finish reason, as the output of
  *     a plain chat call. A consumer reads it, for example to find a reply that the provider cut at its token limit
  *     (`length`). The finish reason `error`, and an empty finish reason, give no entry. A plain call in the Responses
  *     mode has no such entry, so its stream output has none.
  *
  * [[ManagedLanguageModel]] and the stream wrapper of `streamify` use this class, so the two give the same output.
  *
  * @param mode
  *   the mode of the model that gives the stream.
  */
final class StreamAccumulator(mode: LmMode):
  private val text       = new StringBuilder
  private val reasoning  = new StringBuilder
  private val citations  = mutable.ArrayBuffer.empty[DynamicValue.Record]
  private val toolDeltas = mutable.ArrayBuffer.empty[LmToolCallDelta]
  private var answers    = Option.empty[DynamicValue.Record]
  private var finish     = Option.empty[String]

  /** Add the text, the reasoning, the citations, the tool-call deltas, and the answers of `chunk`. */
  def push(chunk: LmChunk): Unit =
    text.append(chunk.text)
    reasoning.append(chunk.reasoning)
    citations ++= chunk.citations
    toolDeltas ++= chunk.toolCalls
    chunk.answers.foreach(found => answers = Some(found))
    chunk.finishReason.filter(reason => mode == LmMode.Chat && reason.nonEmpty && reason != "error").foreach(reason =>
      finish = Some(reason)
    )

  /** Remove the parts of all chunks, for a new attempt. */
  def clear(): Unit =
    text.clear()
    reasoning.clear()
    citations.clear()
    toolDeltas.clear()
    answers = None
    finish = None

  /** The output of the chunks so far. */
  def output: LmOutput =
    LmOutput(
      text = text.toString,
      toolCalls = ToolCallAssembler.assemble(toolDeltas, mode),
      reasoning = reasoning.toString,
      citations = citations.toVector,
      answers = answers,
      metadata = finish.fold(DynamicValue.Record.empty)(reason =>
        DynamicValues.recordFromEntries(Vector("finish_reason" ->
          DynamicValue.Primitive(PrimitiveValue.String(reason))))
      )
    )
