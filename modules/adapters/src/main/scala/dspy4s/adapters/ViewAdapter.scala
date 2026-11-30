package dspy4s.adapters

import dspy4s.adapters.contracts.{
  Adapter,
  AdapterInvocation,
  AdapterStreamingState,
  DelegatingAdapter,
  FormattedPrompt,
  ParsedOutput
}
import dspy4s.core.collections.Traverse
import dspy4s.core.contracts.{
  DspyError,
  DynamicValues,
  FieldSpec,
  History,
  JsonSchemaRefs,
  ParseError,
  RuntimeContext,
  SignatureLayout,
  TypeRef,
  updated
}
import dspy4s.core.prompt.PromptView
import dspy4s.lm.contracts.LmOutput
import zio.blocks.schema.{DynamicValue, Schema}

/** The adapter that makes the prompt a view of the record (docs/signatures/PROMPT_FORMS.md, 7.4): the adapter
  * `delegate`, with the forms of `view` on the values that it reads and writes.
  *
  *   - **format:** each formed field of the inputs, of each demo and of each message of the history becomes its text
  *     (`PromptView.show`). Then `delegate` formats the prompt.
  *   - **parse:** `delegate` parses the reply, and each formed output becomes its structural value (`PromptView.read`).
  *     A failed read is a `ParseError` with the raw reply, so the call gets the fallback, which has the same view.
  *   - **The layout:** a formed field has the type name of its form as an opaque `TypeRef`, so the parser reads it as a
  *     text, with the description and the note of its form (`FieldSpec.typeDescription` and `typeNote`).
  *   - **The output schema:** a formed output has a string schema, because the reply gives its text.
  *
  * Outside this adapter each value stays structural: the inputs, the traces, the demos and the prediction. An empty
  * view changes nothing (B1).
  */
final case class ViewAdapter(view: PromptView, delegate: Adapter) extends DelegatingAdapter:

  override protected def wrap(next: Adapter): Adapter = ViewAdapter(view, next)

  override def format(invocation: AdapterInvocation)(using RuntimeContext): Either[DspyError, FormattedPrompt] =
    if view.isEmpty then delegate.format(invocation) else shown(invocation).flatMap(delegate.format)

  override def parse(invocation: AdapterInvocation, output: LmOutput)(using
      RuntimeContext
  ): Either[DspyError, ParsedOutput] =
    if view.isEmpty then delegate.parse(invocation, output)
    else
      delegate.parse(presented(invocation), output).flatMap { parsed =>
        view.read(parsed.values).left.map(error => ParseError("adapter", error.message, raw = Some(output.text)))
          .map(values => parsed.copy(values = values))
      }

  /** The text of the values of a turn, with the text of each formed field. A value that the view cannot show stays as
    * it is, because this text cannot fail.
    */
  override def formatUserMessageContent(layout: SignatureLayout, values: DynamicValue.Record): String =
    if view.isEmpty then delegate.formatUserMessageContent(layout, values)
    else delegate.formatUserMessageContent(ViewAdapter.presented(view, layout), view.show(values).getOrElse(values))

  override def streamingState(layout: SignatureLayout)(using RuntimeContext): Option[AdapterStreamingState] =
    delegate.streamingState(if view.isEmpty then layout else ViewAdapter.presented(view, layout))

  /** `invocation` with the layouts and the output schema of the view. */
  private def presented(invocation: AdapterInvocation): AdapterInvocation =
    invocation.copy(
      layout = ViewAdapter.presented(view, invocation.layout),
      signatureLayout = invocation.signatureLayout.map(ViewAdapter.presented(view, _)),
      outputJsonSchema = invocation.outputJsonSchema.map(ViewAdapter.stringOutputs(view, invocation.layout, _))
    )

  /** `invocation` presented, with the text of each formed field of its inputs, its demos and its history. */
  private def shown(invocation: AdapterInvocation): Either[DspyError, AdapterInvocation] =
    val history = invocation.layout.inputFields.find(_.typeRef == TypeRef.history).map(_.name)
    for
      values  <- view.show(invocation.inputs.values)
      withLog <- history.fold(Right(values))(name => shownHistory(values, name))
      demos   <- Traverse.either(invocation.demos)(demo => view.show(demo.values).map(v => demo.copy(values = v)))
    yield presented(invocation).copy(inputs = invocation.inputs.copy(values = withLog), demos = demos)

  /** `values` with the text of each formed field of each message of the history field `name`. */
  private def shownHistory(values: DynamicValue.Record, name: String): Either[DspyError, DynamicValue.Record] =
    History.fromInput(values, name).fold(Right(values)) { history =>
      Traverse.either(history.messages)(view.show).map(messages =>
        values.updated(name, summon[Schema[History]].toDynamicValue(History(messages)))
      )
    }

object ViewAdapter:

  /** `layout` with each formed field as the view presents it: the type name of its form as an opaque `TypeRef`, and the
    * description and the note of its form.
    */
  def presented(view: PromptView, layout: SignatureLayout): SignatureLayout =
    def present(fields: Vector[FieldSpec]): Vector[FieldSpec] =
      fields.map { field =>
        view.forms.get(field.name).fold(field)(form =>
          field.copy(
            typeRef = TypeRef(form.name),
            enumValues = Vector.empty,
            typeDescription = form.description,
            typeNote = form.note
          )
        )
      }
    layout.withInputFields(present(layout.inputFields)).withOutputFields(present(layout.outputFields))

  /** `schema` with a string schema for each output of `layout` that has a form with a read. */
  def stringOutputs(view: PromptView, layout: SignatureLayout, schema: DynamicValue.Record): DynamicValue.Record =
    val names = layout.outputFields.map(_.name).filter(name => view.forms.get(name).exists(_.read.isDefined)).toSet
    if names.isEmpty then schema
    else
      val root = JsonSchemaRefs.inlineRoot(schema)
      DynamicValues.recordGet(root, "properties") match
        case Some(properties: DynamicValue.Record) =>
          val updated = DynamicValues.recordEntries(properties).map { (name, property) =>
            if names.contains(name) then name -> DynamicValues.record("type" -> DynamicValues.string("string"))
            else name                         -> property
          }
          root.updated("properties", DynamicValues.recordFromEntries(updated))
        case _ => root
