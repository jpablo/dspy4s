# Prompt forms: the algebra

Status: round 6, 2026-11-30: the boundary of section 7, the harness on the boundary (7.8) and the cell of a policy
step (7.9) are accepted. Built so far, in `dspy4s.core.prompt`:

- `Doc` and `Render`, with the laws of 4.2 and 5.2 in `PromptLawSuite` (commit 0a853998). The harness uses them for the
  task of a work session (`WorkTask`), and it records the parts in the journal (`PromptRecorded`, commit 63cb7ff5).
- Part 1 of the boundary (2026-11-29, commit 92eca684): `Read`, `Form`, `InputType`, `OutputType`, `Code`,
  `FieldForm` and `PromptView`, with the laws Q1 to Q4, F1, F2, V0 to V3 in `FormLawSuite`.
- Part 2 of the boundary (2026-11-29, commit e28cbb46): `ViewAdapter` in the adapters module,
  `FieldSpec.typeDescription` and `FieldSpec.typeNote` with their text in the prompt, and the install in
  `PredictEngine`, with the laws B1, B4, V2, V6, V7 and V8 in `ViewAdapterSuite` and `ViewEngineSuite`.
- Part 3 of the boundary (2026-11-29): the derivation of 7.5. `Shape.view`, the union of the views of a composed shape,
  the search of givens in `Signature.derived` and in the signature macros (`ShapeForms`), `withInputForm` and
  `withOutputForm`, and `Predict` gives the view to the engine. The tests are in `ShapeFormsSuite` (signatures) and
  `SignatureViewSuite` (programs), with V1, V2, V4, V5, V6 and V7 end to end.

Round 5 (7.8, the harness on the boundary) is accepted. Step 1 is built (2026-11-29): `PromptView.docs`, with
`show` as the layout of its Docs, and `InputType.text`, with the laws V9, V9b and V10 in `FormLawSuite` and
`ViewAdapterSuite`. Step 2 is built (2026-11-29): the task of the policy is a `ProgramTask` or a `WorkTask` on the
boundary, the record of its parts comes from the view, and each request has the same bytes as before (H1). Step 3
is built (2026-11-29): the API reference is an `ApiText` on the boundary, with a label for each file and each
definition, and the inspector reads the calls from the record.

Round 6 (7.9, the cell of a policy step) is done (2026-11-30). Step 1: the read of `Code` takes a fence with no
language and the language in any case, and a text with only fence lines is the empty code (`Read.fenceWhere` finds the
fences as Markdown does). `OutputType.option` and `InputType.option` give the form of `Option`, with their givens, and
`Read.option` reads a null text as no value. The laws are C1, C2 and Q5 in `FormLawSuite`, and C2 for a derived
signature in `ShapeFormsSuite`. Step 2: the cell of a policy step is an `Option[Code["scala"]]`, an empty code is no
cell, and the history shows each cell in its fence, with the laws C3 (`CellReadLaws`) and C4 (`HarnessLaws`). The live
check L1 passes with that rule.

Round 7 (7.10, the status and the memory as typed values) is proposed (2026-11-30). It waits for the decision of the
user.

So a signature with a field of a type that has a form, for example `Code["scala"]`, now shows that field with its form.
A signature with no such field gives the same prompt as before (B1). This file is the running record of the algebra:
the types, the operations and the laws.

## 1. The need

A field of a typed signature has a Scala type. Today the chat adapter writes the value of a field that is not a
`String` as JSON (upstream `format_field_value`, DSPy parity). Upstream DSPy lets a type change that with a subclass of
`dspy.Type`: `format()` gives the prompt form, and `description()` gives a line in the field list. dspy4s has no such
hook. Only `History`, `ToolCalls`, `Reasoning` and the decision types have a special form, and the adapter code fixes
that set (PORT_GAPS.md, G-32).

The goal is not a copy of `dspy.Type`. The goal is a typed, functional and composable mechanism that does the same
work, or similar work.

`dspy.Type` has six concerns in one class: the prompt form, the type description, the read of a value from text, the
stream parse, the native features of a model, and the markers of media parts. This design separates them. It covers
the first three. The other three are separate algebras (section 8).

## 2. The examples

| | Type | Wanted prompt form |
|---|---|---|
| E1 | `Code["scala"]` | The source as it is. As an output, the read removes a ```` ```scala ```` fence. |
| E2 | `TaskParts` of the harness | Sections: the folder line, the shell rules, the project files, the goal. |
| E3 | `ProjectFile`, also in a `Vector` in E2 | A framed block with a cut note. |
| E4 | `Option[Goal]` | Nothing for `None`. Not the text `None`. |
| E5 | `Status` | One line: `Step 3 of 5. The keys of the store: a, b.` |
| E6 | A case class with no form | JSON, as now. |
| E7 | `Vector[ProjectFile]` as full blocks in one prompt and as names in another | Two forms for one type. |
| E8 | An image | A content part, not text. Out of scope now (8). |

## 3. The decisions so far

| Round | Decision |
|---|---|
| 1 | Accepted: `Render` (for inputs) and `Form` (for outputs) are two algebras. Reason: the render of a product composes, but the read of a product cannot split the text back (5.3). |
| 2 | Accepted: build `Doc` and `Render` first, as a pure library, with the harness as the first user. The boundary of section 7, O1, `Read`, `Form` and the field types wait for that evidence. |
| 3 | Found: the boundary of round 2 has a flaw (7.2). The record must stay structural, and the prompt must be a view of the record. |
| 4 | Accepted (2026-11-29): the record stays structural (7.2), and the view runs in an adapter that wraps the adapter of the call (`ViewAdapter`, 7.4). A signature finds its forms by the normal search of givens where it is derived, and `withForm` can change the form of one field (7.5, O1 revised). |
| 5 | Accepted (2026-11-29): the task of the policy of the harness goes on the boundary (7.8). The policy input is `PolicyInput[T]` for the kind of the session, the record of the parts comes from `PromptView.docs`, and the first step changes no byte of a request (H1). |
| 6 | Accepted (2026-11-30): the cell of a policy step is an `Option[Code["scala"]]`, with a form for `Option` in the library (7.9). The live check L1 decides before the commit of the harness change, and a plain cell type is the fallback. Done (2026-11-30): L1 passes with one more rule, a code field with only fence lines is no code (7.9, Option 1). |
| 7 | Proposed (2026-11-30): the status and the memory of the policy input are typed values on the boundary (7.10). The budget of a strategy counts the layout of their Docs, and the record holds each formed field, with one record for each change of a field. No byte of a request changes (H5). |

## 4. `Doc`: the content of a prompt

### 4.1 The operations

```scala
Doc.empty               : Doc
Doc.text(s: String)     : Doc
Doc.join(sep: String)   : (Doc, Doc) => Doc     // a family of joins, one for each separator
Doc.label(name: String) : Doc => Doc            // a name that the model does not see

a ++ b == Doc.join("\n\n")(a, b)                // blocks
a +/ b == Doc.join("\n")(a, b)                  // lines

// Observations
layout : Doc => String                          // the text that the model reads
outline: Doc => Vector[Span]                    // the labeled ranges of that text
final case class Span(start: Int, end: Int, path: Vector[String])
```

### 4.2 The laws

| Law | Statement |
|---|---|
| D1 | `text("") == empty` |
| D2 | For each `sep`, `join(sep)` is a monoid with the identity `empty`: `join(sep)(empty, d) == d == join(sep)(d, empty)`, and `join(sep)` is associative. |
| D3 | `layout(join(sep)(text(x), text(y))) == x + sep + y` for `x` and `y` that are not empty. |
| D4 | `layout(label(n, d)) == layout(d)`: a label does not change the text. |
| D5 | `label(n, empty) == empty` |
| D6 | For a `d` that is not empty, `outline(label(n, d))` has a span `(0, layout(d).length, Vector(n))`, and each span of `outline(d)` with `n` at the start of its path. |
| D7 | `outline(join(sep)(a, b))` has the spans of `a`, and the spans of `b` moved by `layout(a).length + sep.length`. With an empty side, nothing moves. |
| D8 | For each span `s` of `outline(d)`, `layout(d).substring(s.start, s.end)` is the layout of the labeled part. |

### 4.3 Notes

- D1 and D2 solve E4. An empty part disappears, and it leaves no extra separator. A plain `String` with a join is not
  a monoid, because `"" + "\n\n" + b` is not `b`. So `Doc` is not only a `String`.
- The two infix forms have the same precedence in Scala, because both start with `+`. So code with both should use
  parentheses, or `Doc.join` with a list.
- D4 to D8 give the inspector the parts of a field with no parse. A span points into the exact text of the request.
  So the inspector can mark a part in the raw body, and a test can check that the part is really there (D8).
- The denotation: a `Doc` is an annotated text, a `String` with a set of nested labeled spans. `layout` is the text,
  and `outline` is the spans. Each law above is a plain fact about that pair. So the implementation is
  `opaque type Doc = (String, Vector[Span])`, with the laws as the code.

## 5. `Render[A]`: how a value shows in a prompt

### 5.1 The operations

```scala
Render(f: A => Doc)          : Render[A]
Render.text                  : Render[String]
Render.default[A: Schema]    : Render[A]                // not built: the text of the chat adapter, JSON for a record
Render.empty                 : Render[A]
r.contramap(f: B => A)       : Render[B]
Render.join(sep)(r1, r2)     : Render[A]                // pointwise: a => join(sep)(r1(a), r2(a))
r.label(name)                : Render[A]                // a => label(name, r(a))
Render.either(ra, rb)        : Render[Either[A, B]]

// Derived
r1 ++ r2 == Render.join("\n\n")(r1, r2)
ra.zip(rb)     == ra.contramap(_._1) ++ rb.contramap(_._2)         : Render[(A, B)]
Render.option(r) == Render.either(Render.empty, r).contramap(_.toRight(()))
Render.each(sep)(r): Render[Vector[A]]

// Observation
render: Render[A] => A => Doc
```

### 5.2 The laws

| Law | Statement |
|---|---|
| R1 | `r.contramap(identity) == r` |
| R2 | `r.contramap(f).contramap(g) == r.contramap(f compose g)` |
| R3 | For each `sep`, `Render.join(sep)` is a monoid with the identity `Render.empty`, because `A => Doc` gets the monoid of `Doc` point by point. |
| R3b | `Render.join(sep)(r1, r2)(a) == Doc.join(sep)(r1(a), r2(a))` |
| R3c | `ra.zip(rb)((a, b)) == ra(a) ++ rb(b)` |
| R4 | `Render.either(ra, rb)(Left(a)) == ra(a)`, and `Render.either(ra, rb)(Right(b)) == rb(b)`. |
| R5 | `Render.option(r)(None) == empty`, and `Render.option(r)(Some(a)) == r(a)`. |
| R6 | `each(sep)(r)(Vector()) == empty`, and `each(sep)(r)(xs ++ ys) == join(sep)(each(sep)(r)(xs), each(sep)(r)(ys))`. So `each` is a monoid homomorphism from `Vector`. |
| R7 | `layout(Render.default(a))` is the text that the chat adapter writes for `a` in a field with no form: JSON for a record or a list, and the plain text for a `String`. Not built, because the harness does not need it. It comes with the boundary. |
| R8 | `r.label(n).contramap(f) == r.contramap(f).label(n)` |
| R9 | `r.label(n)(a) == label(n, r(a))`. Added in round 3: with R8 only, a `label` that does nothing passes, and a mutant showed it. |

### 5.3 Notes

- The structure is known: a contravariant functor (R1, R2), divisible through `zip` (R3), and decidable through
  `either` (R4). The product needs no primitive of its own: `zip` comes from `contramap` and the pointwise monoid.
- `each` can come from the other operations, by recursion on the head and the tail of the vector. R6 says that the
  result is the same as one `join` of all the items.
- A render for a case class comes from the renders of its fields, with `contramap` and `++`. For example:

  ```scala
  given Render[Work] =
    Render.text.contramap[Work](w => s"The folder of the session: ${w.folder}.").label("folder") ++
      ShellRules.render.contramap[Work](_.shell).label("shell") ++
      Render.each("\n\n")(ProjectFile.render).contramap[Work](_.project).label("project") ++
      Render.option(Goal.render).contramap[Work](_.goal).label("goal")
  ```

- The denotation of `Render[A]` is the function `A => Doc`. So the implementation is
  `opaque type Render[-A] = A => Doc`, and each law above is a line of code.

## 6. `Read[A]` and `Form[A]`: the read of an output

### 6.1 The operations

```scala
Read.text                       : Read[String]          // the text with no space at its two ends
Read.fence(language: String)    : Read[String]          // only the body of one fence of that language
Read.fenceWhere(what)(accepts)  : Read[String]          // the body of the first fence whose language `accepts` (7.9)
Read.option(r: Read[A])         : Read[Option[A]]       // no value for a null text, else Some of `r` (7.9)
Read.never                      : Read[A]
r.map(f: A => B)                : Read[B]
r.emap(f: A => Either[ReadError, B]) : Read[B]
r1 orElse r2                    : Read[A]

final case class Form[A](render: Render[A], read: Read[A])
form.imap(f: A => B, g: B => A) : Form[B]

// Observation
read: Read[A] => String => Either[Vector[ReadError], A]
```

### 6.2 The laws

| Law | Statement |
|---|---|
| Q1 | `r.map(identity) == r`, and `r.map(f).map(g) == r.map(g compose f)`. |
| Q2 | `orElse` is a monoid with the identity `Read.never`. A failure of `r1 orElse r2` has the errors of `r1`, then the errors of `r2`. `Read.never` fails with no error. |
| Q3 | `Read.fence(l)` reads the body of the first fence of the language `l`, with no space at its two ends. A text with no such fence fails. The law holds when the text before the fence has no fence line of `l` and the body has no line of ```. Since round 6 the read finds the fences as Markdown does: in a fence, only a line of ``` ends it, so a fence line in a fence starts no fence. |
| Q4 | `Read.text(s) == Right(s.strip)` |
| Q5 | `Read.option(r)` reads a null text of `LenientValues.NullTexts` (empty, `null`, `none` and `n/a`, in any case) as `None`, and each other text `s` as `r(s).map(Some(_))` (7.9, C2). |
| F1 | The round trip on the values that `read` gives: when `read(s) == Right(a)`, then `read(layout(render(a))) == Right(a)`. |
| F2 | `form.imap(f, g)` keeps F1 when `f(g(b)) == b` for each `b`. |

### 6.3 Notes

- The first form of F1 was `read(layout(render(a))) == Right(a)` for each `a`. It fails for `Form.text`, because the
  read strips the text, and the chat parser strips each value too. The ugly law said that the quantifier was wrong. A
  reply gives only stripped values, so the law must hold on the values that a read can give. That is F1. It is the law
  that matters: a value read from a reply reads the same after the history shows it again.
- `Read` is not a monoid on products, and `Form` has no `zip` (decision of round 1). A composite output stays JSON, or
  it gets a `Form` with markers that the read can find again.
- Q2 keeps the errors as a vector, the free monoid, so the identity law holds on the errors too.
- `Code["scala"]` (E1): the render is `Render.text` in a fence of the language. Since round 6 (7.9, C1) the read is the
  fence of the language in any case, `orElse` a fence with no language, `orElse` the text when it has no fence line.

## 7. The field types and the boundary

### 7.1 `InputType[A]` and `OutputType[A]`

A name and a description belong to a type, not to a render. If `Render` held a name, `r.contramap(f)` would give a
`Render[B]` with the name of `A`. That law came out wrong, so the name is not in `Render`.

```scala
trait InputType[A]:
  def name: String                     // the type name in the field list
  def description: Option[String]      // the line "Type description of <name>: ..."
  def render: Render[A]

trait OutputType[A] extends InputType[A]:
  def read: Read[A]
  def note: Option[String]             // the note of the placeholder in the structure
  final def form: Form[A] = Form(render, read)
```

- The name and the description are data. No law uses them, so they get no algebra.
- An output field needs an `OutputType`, because the history and the demos render an output, and the reply gives
  it. A type with only an `InputType` cannot be the type of an output field. The compiler refuses such a signature, so
  each signature that compiles is valid.

### 7.2 The rule: the record stays structural

Round 2 put the boundary in the `Shape`: `encode` wrote `layout(render(a))` as a `String` value, and `decode` applied
`read`. Round 3 found the flaw. dspy4s uses the encoded record as data, not only as the text of a prompt:
`ProgramRunner.fromSignature` decodes input records to run a program, the harness does the same (`HarnessGivens`), and
the traces, the demos and the datasets keep the records. If `encode` writes the text of a formed field, the decode of
an input type with no read fails, and the law `decode(encode(a)) == Right(a)` of `RoundTripShape` breaks. The traces
would also keep text in place of structure.

So the rule is: **the record stays structural, and the prompt is a view of the record.** The render runs when the
request is made, on the inputs, the demos and the messages of the history. The read runs when the reply comes, and
its value goes into a structural record. Upstream DSPy calls `format()` at the same moment, on the objects of the
inputs, the demos and the history. In dspy4s these are records, so the view decodes a value before its render.

### 7.3 `FieldForm` and `PromptView`: the forms at the level of the record

```scala
/** The form of one field at the level of the record. */
final case class FieldForm(
    name       : String,                                            // the type name in the field list
    description: Option[String],                                    // "Type description of <name>: ..."
    show       : DynamicValue => Either[DspyError, Doc],            // decode the value, then render it
    read       : Option[String => Either[DspyError, DynamicValue]], // an output: read the text, then encode it
    note       : Option[String]                                     // the note of the placeholder of an output
)

object FieldForm:
  def input[A](t: InputType[A])(decode: DynamicValue => Either[DspyError, A]): FieldForm
  def output[A](t: OutputType[A])(decode: DynamicValue => Either[DspyError, A], encode: A => DynamicValue): FieldForm

/** The forms of the fields of a signature, by the name of the field. */
final case class PromptView(forms: Map[String, FieldForm]):
  def show(values: DynamicValue.Record): Either[DspyError, DynamicValue.Record] // each formed field becomes its text
  def read(values: DynamicValue.Record): Either[DspyError, DynamicValue.Record] // each formed output becomes a value
  def docs(values: DynamicValue.Record): Either[DspyError, Vector[(String, Doc)]] // the Doc of each formed field (7.8)
  def ++(other: PromptView): PromptView                                         // the union; this side wins a name

object PromptView:
  val empty: PromptView
```

- `FieldForm` is the bridge between the typed algebra (sections 4 to 7.1) and the records. `FieldForm.input` is the
  decode of the field, then `render`. `FieldForm.output` adds `read`, then the encode of the field. The typed render
  stays the only place that makes the text of a value.
- The codec of the field comes as two functions, not as a `Schema`. A record holds the wire form of a value
  (`Reflects.wireOf`), and the decode of the wire form is in the signatures module. So the derivation (part 3) gives
  the codec of its shape, and the form and the record agree on each structural value.
- The form of an input field has no `read`. The form of an output field has both, because the demos and the history
  show an output too.
- `PromptView` is data with functions in it, so it is not in `SignatureLayout`. The layout stays data that a
  `PredictorKey` can compare.

### 7.4 `ViewAdapter`: where the view runs

`ViewAdapter(view, delegate)` is a `DelegatingAdapter`, as `PolicyAdapter` of the harness is:

- **format:** it applies `view.show` to the inputs of the call, to each demo, and to each message of the history
  field. Then it calls `delegate.format`. A formed field is then a `String` value: the chat writer writes it as it
  is (`PythonText.str`).
- **parse:** it calls `delegate.parse`, then `view.read` on the values. The chat parser reads a field with an opaque
  `TypeRef` as plain text (`AdapterTextSupport.coerceText`). A failed read is a `ParseError` with the raw reply, so the
  fallback adapter gets the call, and `wrap` gives the fallback the same view (V7).
- **formatUserMessageContent:** it applies `view.show` too, so the trajectory of `ReAct` shows the same text.
- **The layout:** the adapter presents each formed field in the layout that it gives to its delegate: the type name
  of the form as an opaque `TypeRef`, so the parser reads the field as a text, and the description and the note of the
  form in the data members `FieldSpec.typeDescription` and `FieldSpec.typeNote`. So the view is the one source of the
  form, and the derivation (7.5) needs no change of the field specs. `PromptText.descriptions` writes the line of the
  type description for each field that has one, as it does for `ToolCalls` (B4), and the note and the reminder of a
  formed output are `must be <note>`. The output JSON schema of a formed output field is a string schema (V8).
- **Where it goes:** `PredictEngine` wraps the resolved adapter in a `ViewAdapter` when the view of the signature is
  not empty. `DynamicPredict` has no view, so it does not change (B1).

Outside the adapter, each value is structural: the encoded inputs, `Prediction.raw`, the traces, the demos that an
optimizer makes from the traces, and the decode of the output shape (V4).

### 7.5 How a signature gets its view (O1, revised)

- `Shape` has a member `view: PromptView`, empty by default, and `withView(view)`, which keeps the fields, the codec
  and the JSON schema. A composed shape has the union of the views of its parts (V5): `Shape.pair`, so
  `appendInput` and `appendInputs`, and the prepended output of `prependOutput`. `withOutputs` takes the view of its
  new output shape. So `ChainOfThought`, `ReAct` and `MultiChainComparison`, which build their signatures with these
  operations, keep the forms of the fields of the user. `Signature.view` is the union of the views of the two shapes.
- `Signature.derived` and the signature macros (`of`, `fromType`, `from` and `fromString`) use
  `Shape.canonicalInput` for the inputs and `Shape.canonicalOutput` for the outputs. Each one is `inline`. Through
  the `Mirror` of the type (a case class, a named tuple or a tuple), `ShapeForms` looks for an `InputType` (for an
  input field) or an `OutputType` (for an output field) of the type of each field, with the normal search of givens,
  at the place of the derivation. A type with no form gets no entry, so its value is JSON as before (E6). An output
  field whose type has an `InputType` and no `OutputType` does not compile, and the error names the field.
- The search gives the name in the code of each field. The shape keys its view by the wire name of the field
  (`Modifier.rename`, `Modifier.fieldNaming`), from the reflect of its schema. A transient field gets no form.
- The codec of a form is the canonical schema of the type of its field (`Shape.canonicalSchema`), with the decode of
  the shape and the wire encode. The record of a canonical shape holds the field with the same structure, so the form
  and the record agree on each value. `ShapeFormsSuite` checks this agreement for a list of texts.
- `signature.withInputForm(field, form)` and `signature.withOutputForm(field, form)` change the form of one field.
  The round 4 decision called them `withForm`. Two names are necessary, because an input needs an `InputType` and an
  output needs an `OutputType`. `field` is the name in the code. A macro (`FormMacro`) checks at compile time that the
  inputs (or the outputs) have the field and that its type is the type of the form, and it gives the wire name. The
  last form of a field wins. A composed input is a pair, so apply these operations before `appendInput`.
- **Why not the companion only (the proposal of round 2).** With the rule of 7.2, a form changes only the text of a
  prompt, not a stored value. A trace, a demo and a dataset do not depend on it. The unit of one meaning is the value
  of the signature, which fixes its view one time, where it is derived. So the normal rules of givens are enough, and a
  given in scope or `withInputForm` can give a second form (E7) with no new type.
- **Why not a field selector.** `withInputForm(_.context, form)` would get the type from the selector. But the
  compiler writes the selection of a field of a named tuple as `NamedTuple.apply(x)(1)`, so the macro would depend on
  a detail of the compiler. The name and the macro check give the same safety.
- **A note of the build.** An output form uses `ZioSchemaCodec.valueEncoder`, a normal function. The first build used
  the eta expansion `Reflects.wireOf[A](_)` in the inline code. With Scala 3.10.1, the inlined code then referred to
  the package `dspy4s.core.contracts` as a class, and the call failed with a `NoClassDefFoundError`.

### 7.6 The laws of the boundary

| Law | Statement |
|---|---|
| V0 | `PromptView` with `++` is a monoid with the identity `empty`. |
| V1 | For a formed input field of type `A`: the text of `view.show(encode(a))` at the field is `layout(render(a))`. |
| V2 | For a formed output field of type `A`: `decode(view.read(text))` is `OutputType.read(text)`. |
| V3 | F1 through the view: when `view.read` gives `v` for a reply, the read of the text of `view.show(v)` gives `v`. So a step of the history reads the same. |
| V4 | Outside the adapter each value is structural: `Prediction.raw` decodes to `O`, a trace holds the encoded inputs, and `decode(encode(a)) == Right(a)` still holds. |
| V5 | The view of a composed shape is the union of the views of its parts. |
| V6 | One view for each place: a value has the same text in a demo, in a message of the history and in the request. |
| V7 | A failed read is a `ParseError` with the raw reply, and the fallback adapter has the same view. |
| V8 | The output JSON schema of a formed output field is a string schema. |
| B1 | A signature with no formed field gives the same prompt bytes as today. An empty view does nothing. |
| B4 | The field list has `Type description of <name>: <description>` after a field whose type has a description. |

### 7.7 An example

```scala
final case class Code[L <: String & Singleton](text: String) derives Schema

object Code:
  given [L <: String & Singleton](using lang: ValueOf[L]): OutputType[Code[L]] =
    OutputType(
      name = "Code",
      description = Some(s"Source code in ${lang.value}."),
      render = Render.text.contramap[Code[L]](c => s"```${lang.value}\n${c.text}\n```"),
      read = (Read.fence(lang.value) orElse Read.text).map(Code(_)),
      note = Some(s"the source in one ```${lang.value} fence")
    )

final case class Ask(question: String, context: Code["scala"])
final case class Answer(explanation: String, fix: Code["scala"])

val fix = Predict(Signature.derived[Ask, Answer]("fix"))
```

- The request shows `context` in a fence, with the type `Code` and its description in the field list. The note of
  `fix` asks for one fence. The read takes the body of the fence, or the whole text with no fence.
- The trace keeps `{"text": "..."}` for `context` and for `fix`. A demo that an optimizer makes from the trace shows
  the two fences again, with the same render.
- F1 holds for the values that the read gives: such a value has no fence in it and no space at its two ends.
- The build of part 1 found two cases where F1 failed. First, a text with a fence line of another language read as
  plain text: its render made a second fence, and the read of the history gave a part of it. Second, a plain text with
  the line end `\r\n` read back with `\n`. So the plain read of `Code` refuses a text with a fence line, and it joins
  the lines with `\n`. The generator of `FormLawSuite` makes such replies, and two mutants check each rule.

### 7.8 The harness on the boundary (round 5)

Status: accepted, 2026-11-29. Steps 1 to 4 are done (2026-11-30).

The policy of the harness is the first real user of the boundary. Today each input field of `PolicyInput` but
`history` is a `String`:

- The harness makes each text with `Render` or by hand: `WorkTask.render`, `Harness.task`, `Harness.apiReference`,
  `Status.render` and `MemoryTree.render`.
- It records the parts of the task with a second call of the render (`HarnessEffects.field`).
- The output `code` is an `Option[String]`. `HarnessEffects.unfenced` and `NoCode` read it by hand.

Round 5 puts the task of the policy on the boundary first.

**The goals**

- The task of a policy call is a typed value up to the adapter, and the trace keeps its structure (7.2).
- The view of the policy signature is the one source of the text of the task and of its record (`PromptRecorded`).
- The first step gives the same bytes in each request as now. A change of the text that the model reads comes later,
  with a live check.

**Two operations for the algebra (core)**

```scala
final case class PromptView(forms: Map[String, FieldForm]):
  /** The Doc of each formed field of `values` that has a value, in the order of the record. */
  def docs(values: DynamicValue.Record): Either[DspyError, Vector[(String, Doc)]]

object InputType:
  /** The input type of a value that the model reads as plain text: the name of `TypeRef.string`, no description. */
  def text[A](render: Render[A]): InputType[A]
```

- `show` factors through `docs`: the text of each formed field is the layout of its Doc (V9). So the record and the
  request come from one function, and P8 of PROMPT_PARTS.md holds by construction.
- A field with an `InputType.text` form has the field list of a `String` field (V10). The name is true: the model
  reads the task as a text, and the parts are only in the outline.

**The types (harness and harness-host)**

```scala
final case class PolicyInput[T](
    task        : T,
    apiReference: String,
    memory      : String,
    status      : String,
    observation : String,
    history     : History
)

/** The task of a program call: the head, the input fields with their cut texts, and the preamble. */
final case class ProgramTask(head: String, inputs: Vector[(String, String)], preamble: Option[String])

object ProgramTask:
  given InputType[ProgramTask] = InputType.text(render) // the labels head, inputs/<name>, preamble and submit

// harness-host
object WorkTask:
  given InputType[WorkTask] = InputType.text(render)    // the render of PROMPT_PARTS.md, 4.1
```

- The type parameter `T` is the kind of the session: `ProgramTask` for a program call (`Harness.forTask`), and
  `WorkTask` for a work session and for the controller.
- Each kind derives its policy signature where `T` is known: `inline def policySignature[T](instructions)`. So the
  search of givens finds the form of `T` (7.5).
- `WorkTask` holds its folder and its home as a `String`, because the canonical schema has no `Path`, and the record
  must stay structural.
- `HarnessEffects[T]` takes `task: Vector[Logged] => T` and `policy: Predict[PolicyInput[T], PolicyStep]`. Before
  the call, it gets the Doc of the task from the view of the policy signature (`docs` of the encoded input), and it
  records it. It does not render the task itself.
- The order of the adapters: `PredictEngine` puts the `ViewAdapter` around the adapter of the context, which is the
  `PolicyAdapter` of the call. So the view first gives the text of the task, and then `PolicyAdapter` moves the fixed
  fields of the session to the end of the system message, and the memory to the start of the first user message
  (since 2026-12-09). The parse goes the other way: `PolicyAdapter`, with its rule for a
  reply with no markers, and then `view.read`.

**The laws**

| Law | Statement |
|---|---|
| V9 | For each formed field `n` of `values`: the text of `show(values)` at `n` is the layout of the Doc of `docs(values)` at `n`. |
| V9b | `docs` has one Doc for each formed field with a value, in the order of the record. A null has no Doc. |
| V10 | A field with an `InputType.text` form gives the same field list, the same structure and the same request as a `String` field with the same text. |
| H1 | For each kind of task, the request of a policy call has the same bytes as the request before round 5. The reference keeps the builders before the round: `WorkTaskLaws`, with its 1,024 combinations, and the program task in `PolicyPromptLaws`. The one change: a program task with an empty head has no two blank lines at its start, because an empty part of a Doc leaves no separator. |
| H2 | The fields of a `PromptRecorded` are the Docs of the view: `docs(encode(input))` for the recorded names. |
| H3 | `decode(encode(input)) == Right(input)` for `PolicyInput[ProgramTask]` and `PolicyInput[WorkTask]`, and the trace of a policy call holds the encoded task. |
| H4 | An optimizer changes only the instructions of the policy, so the view of its signature stays. |

**The order of the work**

1. Core: `docs` (V9) and `InputType.text` (V10). Done on 2026-11-29. V9b is a second law of `docs`: one Doc for each
   formed field with a value, in the order of the record.
2. The harness and the host, in one change, because `HarnessEffects` is generic: `ProgramTask`, `PolicyInput[T]`,
   `HarnessEffects[T]`, `policySignature[T]`, the record from the view, and `WorkTask` with a `String` folder. The
   laws H1 to H4. No byte of a request changes. Done on 2026-11-29:
   - The reference of H1 is `PolicyInput[String]`: a `String` task has no form, so its request is the request before
     round 5. H1 compares the request of each typed task with the request of its text.
   - The probe of a work runtime runs a program call, so it gets `Harness.programPolicy`: the leaf of a program call
     with the instructions and the settings of the work leaf, and with no demos.
   - The first message of a program call (`Entry.Input`) is the text of its task, as before.
   - The tests: `PolicyPromptLaws` (H1, H3, H4, the outline of a program task, `programPolicy`), `WorkTaskLaws` (H1
     and H3 for each of the 1,024 work tasks) and `HarnessLaws` (H2, the record, and the first message). Mutants: 9
     in the harness module and 1 in the host.
3. The API reference as its calls (C7 of PROMPT_PARTS.md): a typed `Reference` with one label for each definition,
   recorded as a second field. The inspector shows the calls from the record, and the parse of the text stays for an
   old journal (C3). The MCP server gives the same text as now. Done on 2026-11-29:
   - harness-repl does not depend on core, so the module has the tree only: `ApiReference.parts(mode)` gives the kept
     files, each with its items (a definition with its name, its comments, its code, its body and its end, or a blank
     line). `ApiReference(mode)`, the text of the MCP server, is the text of these items.
   - The harness has the typed value `ApiText` (the header and the files), its render with a label for each file and
     each named definition (for example `Guest.scala` / `api` / `read`), and its form `InputType.text`. The policy
     input holds it, so the record of a policy call has two fields: `task` and `apiReference`.
   - The laws: the text of the items is the text of the filter before round 5 for each of the 2,187 modes
     (`ApiReferenceLaws`, with a copy of the old filter in `OldApiReference`); the text of an `ApiText` is the header
     and that text; a request with an `ApiText` has the bytes of the request of the policy input before round 5
     (`InputBefore` in `PolicyPromptLaws`); each call of `object api` has a label whose span covers its text.
   - The inspector: `PromptMark.calls` comes from the labeled parts of the record of the reference, when it has them,
     and the API tab has the note of the check (P8). A journal with no record keeps the parse of the text.
   - The record of a reference has at most about 18,000 characters, one time for each activation.
4. A live run: the record of the task and of the reference in the inspector, and the share of the prompt that the
   endpoint reuses from its cache (PROMPT_PARTS.md, step 5). Done in part on 2026-11-30, with the session `b0ebd8b1`
   of the CLI in script mode (two turns in a folder with `AGENTS.md`, `README.md` and `words.txt`):
   - The endpoint of the CLI file (`gpt-6.1-terra` at the default URL) answered each request with HTTP 429 (no
     credits). Each policy call records its fields before its request, so the record could be checked.
   - The journal has one `PromptRecorded`, at the first call: `task` with 5 labeled parts (`folder`, `shell`,
     `project`, `project / AGENTS.md`, `project / README.md`) and `apiReference` with 46. The second turn has no new
     record, because the fields did not change (P5).
   - The texts of `task` and `apiReference` in the system message of each of the two requests are the recorded texts,
     byte for byte (P8 and H2).
   - The inspector of the new build: the Task tab and the API tab say that the request has the text of record #5, and
     the API tab has the 17 calls of `object api` from the record.
   - The cache share, on 2026-11-30 with the DeepSeek API (`deepseek-flash` at `https://api.deepseek.com`, the CLI
     file `.env.deepseek`), session `05a26265`, three turns of two steps each. Each of the six policy requests has
     the recorded texts of `task` and `apiReference`, and the journal has one record. The share of the prompt that
     the endpoint reused (`prompt_cache_hit_tokens` / `prompt_tokens`):

     | Turn | Step | Prompt tokens | From the cache | Share |
     |---|---|---|---|---|
     | 1 | 1 | 3,405 | 0 | 0% |
     | 1 | 2 | 3,785 | 3,072 | 81.2% |
     | 2 | 1 | 3,596 | 3,072 | 85.4% |
     | 2 | 2 | 3,743 | 3,328 | 88.9% |
     | 3 | 1 | 3,695 | 3,328 | 90.1% |
     | 3 | 2 | 3,856 | 3,584 | 92.9% |

     So 16,384 of the 22,080 prompt tokens came from the cache (74.2%), and 87.7% after the first request. The first
     step of a new turn also reuses the start of the system message, because the instructions, the task and the API
     reference come before the memory, which changes at each turn. A measured request of 2026-11-12 reused 256 of
     3,245 tokens. The endpoint keeps a cached prefix in units of 256 tokens.
5. Later, each with a live check, because each one changes the text that the model reads:
   - The output `code` as a typed cell: an `OutputType` whose read takes the body of a fence, with a form for
     `Option` (E4). Then `unfenced` and `NoCode` go. The read must accept what the models write. The rule of
     `PolicyAdapter.values` comes from the live session of 2026-11-11. The design is 7.9 (round 6, done on 2026-11-30).
   - The status and the memory as typed values, through `Projection`. The budget of a strategy then counts the layout
     of their Docs. The design is 7.10 (round 7, proposed on 2026-11-30).

**The choices**

| | The question | The proposal |
|---|---|---|
| R1 | One policy input for each kind of session (`PolicyInput[T]`), or one closed task type in the harness? | `PolicyInput[T]`. `WorkTask` is in harness-host, and the harness does not depend on that module. The kind of the session picks the type, and the search of givens picks the form, as for each signature. |
| R2 | The record from `docs` in `HarnessEffects`, or from an outline sink of the adapter (O6)? | `docs`. It is pure, so the record and the request agree with no new service. O6 stays for a program that does not know its view. |
| R3 | The type name of the task in the field list | `str`, through `InputType.text`. A new name, for example `Task`, changes the bytes of the system message, and the model gets no new fact from it. |
| R4 | Does the trace hold the typed task, with the files of the project in it? | Yes, by the rule of 7.2. Each file has at most 8,000 characters (`ProjectFiles.MaxChars`), and the trace holds the same text now. |
| R5 | Do the status and the memory come first? | No. They go through `Projection` and the budget of the strategies, and they change at each step. The task and the reference stay the same in a session, so they come first. |

### 7.9 The cell of a policy step (round 6)

Status: accepted, 2026-11-30. Done, 2026-11-30: step 1 (core) and step 2 (the harness). The first L1 found a new kind
of reply. An experiment measured it, and the user chose the rule of "Option 1" below. With that
rule, L1 passes. It is the first part of step 5 of 7.8.

**What the harness has now**

- The policy step is `PolicyStep(reasoning: Reasoning, text: String, code: Option[String])`. The prompt shows
  ``2. `code` (str): The Scala 3 code of one cell. A step with no code ends the turn.``, with no note.
- `HarnessEffects` reads the code by hand. `unfenced` takes the body of one outer fence of any language, and `NoCode`
  makes the texts `""`, `null` and `None` no code. `Acted` and the history hold the code with no fence.
- `Window` writes the code of each earlier step of the turn as a plain text. A step with no cell has no `code` key,
  so the chat adapter writes `None`, and a model can copy it.
- `PolicyAdapter.values` reads a reply with no field markers: one ```` ```scala ```` fence gives the code.
- The live check of 2026-11-30 (DeepSeek, 7.8, step 4): the 3 cells were plain code with no fence, and the 3 steps
  with no cell had an empty `code` section.

**The proposal: the library type `Code["scala"]` in an `Option`**

```scala
final case class PolicyStep(reasoning: Reasoning, text: String, code: Option[Code["scala"]])

object OutputType:
  /** The form of an optional value: no value has the empty text, and a null text reads as no value. */
  def option[A](t: OutputType[A]): OutputType[Option[A]]
  given [A](using t: OutputType[A]): OutputType[Option[A]] = option(t)
// InputType gets the same given for InputType[A] in its own companion (R6.5).
```

- **The read of `Code` (core)** takes two more forms of a fence: a fence with no language, and the language in any
  case (```` ```Scala ````). F1 still holds, because the render writes the fence of the language.
- **The form of `Option[A]` (E4, core):** the render of no value is the empty text, and of `Some(a)` is the render of
  `a`. The read of a null text of `LenientValues.NullTexts` (empty, `null`, `none`, `n/a`, in any case) is no value.
  Each other text is `Some` of the read of `A`. The name and the description are those of `A`, and the note is the
  note of `A` with ", or empty for no value".
- **The harness:** `PolicyStep.code` is an `Option[Code["scala"]]`, so the derivation finds the form (7.5).
  `HarnessEffects` gives `Acted` the text of the code, and `unfenced` and `NoCode` go. `Window` writes the code of a
  step as the structural value of a `Code` (`{"text": ...}`), so the record stays structural (7.2), and the view
  shows it in its fence (V6). A step with no cell keeps no `code` key. `PolicyAdapter.values` does not change: the
  body of its fence has no fence line, so the read of `Code` takes it as it is.
- **What the model reads changes:** the field list says ``2. `code` (Code): ...`` with the line `Type description of
  Code: Source code in scala.`, the structure has the note of the code (one ```` ```scala ```` fence, or empty), the
  reminder has it too, and the code of each earlier step of the turn is in its fence. So the live check L1 decides.

**The laws**

| Law | Statement |
|---|---|
| C1 | F1 for `Code`, also for a reply with a fence with no language and a fence with the language in another case. |
| C2 | The form of `Option[A]`: the read of each null text is no value, the read of each other text is `Some` of the read of `A`, the render of no value is the empty text, and F1 holds for `Option[Code["scala"]]`. |
| C3 | For each code field of a generator, the new read gives the code of the reads before round 6 (`unfenced` and `NoCode`), but for the cases in the table below. The reference keeps the old reads. |
| C4 | The history of a turn shows the code of each earlier step in its fence, and the record of the history holds the structural value. |
| L1 | Live, with DeepSeek: the same three turns as in 7.8, step 4, with the form before and after round 6. The new form must give no more parse errors (no more fallback calls) and the same answers. |

The cases where the read changes (C3):

| A code field | Before round 6 | After round 6 |
|---|---|---|
| `Here is the cell:` and then a ```` ```scala ```` fence | the whole text, which does not compile | the body of the fence |
| A ```` ```python ```` fence | the body of the fence, as Scala | a read error, so the fallback adapter gets the call |
| `n/a`, or `NONE` | a code that does not compile | no code |
| A plain text with one line that starts with ```` ``` ````, and no fence around the text | the text | a read error |
| A fence whose code has white space at the start of its first line, or empty lines at its two ends | the code with that white space | the code with no white space at its two ends, as the chat adapter gives a code with no fence |
| A fence whose end ```` ``` ```` is on the last line of the code | the code | a read error |
| Only fence lines and no line of code, for example a lone ```` ``` ```` or ```` `````` ```` | the text as a code, which does not compile | no code (Option 1 below) |

The law of C3 (`CellReadLaws`, 1,000 cases) found the last two rows. The reads before round 6 stay in the test as
`OldCellRead`. A model that indents a whole cell in a fence thus gets the first line with no indent. In a cell with
indented blocks, that can give a compile error.

**The live check L1**

The same three turns as in 7.8, step 4, in the same folder, with the CLI in script mode and the DeepSeek API
(`deepseek-flash`). The reference is the run of round 5, session `05a26265`.

| Run | Policy calls | Fallback calls | Cells | Steps with no cell | Answers |
|---|---|---|---|---|---|
| Round 5 (`05a26265`) | 6 | 0 | 3, plain code with no fence | 3: an empty `code` section | 3 files; 3 lines; `# Live check` |
| Round 6, 1 (`e05fe951`) | 7 | 0 | 4, each in one ```` ```scala ```` fence | 3: 2 empty sections, 1 with no `code` marker | the same |
| Round 6, 2 (`51d786f6`) | 6 | 1 | 3, each in one ```` ```scala ```` fence | 3: 1 empty section, 1 reply with no markers, 1 `code` section with only the line ```` ``` ```` | the same |

- Each request has the field list ``2. `code` (Code): ...``, the line `Type description of Code: Source code in
  scala.`, the note `must be the source code in one ```scala fence, or empty for no value` in the structure and in
  the reminder, and the code of each earlier step of the turn in its fence (C4).
- The first request has 3,461 prompt tokens (3,405 in round 5). The share of the cache after the first request is
  88.1% in run 1 (87.7% in round 5).
- Run 1 has one more step, because the model checked the end of `words.txt` with a second cell. The form does not
  cause it.
- Run 2: at the last step, the `code` section of the reply was only the line ```` ``` ````. It is no null text and no
  fence that ends, so the read failed, and the fallback adapter gave the step (`"code": ""`). The reads before round 6
  would run ```` ``` ```` as a cell, which does not compile. But the model did not write a fence before round 6.
- So L1 fails on run 2 by its letter: one fallback call more than the reference.

**The experiment after L1 (2026-11-30)**

The question: when, and how often, does the model write a code field that is not a code, and is the text about the
field unclear? The method: send each of the 13 recorded policy requests of the two runs again, 10 times for each of
three texts. Only the text about the field `code` changes:

- `r5`: the text of round 5: `code` (str), no type description, no note, and the code of the history with no fence.
- `r6`: the text of round 6, as recorded.
- `clear`: the text of round 6 with the note `must be the source code in one ```scala fence, or empty with no fence
  for no value`.

Each reply is classed by the rules of the read of round 6. The 6 first steps of a turn are steps with a cell. The 7
later steps are mostly steps that answer the person, with no cell.

| Text | First steps (60 replies) | Later steps (70 replies) | A fence with no code |
|---|---|---|---|
| `r5` | 46 plain code, 13 in a ```` ```scala ```` fence, 1 with no markers | 39 empty, 29 with no `code` marker, 2 plain code | 0 of 70 |
| `r6` | 59 in a fence, 1 with no markers | 37 empty, 10 with no marker, 2 in a fence, 12 empty fences, 9 only fence lines | 21 of 70 (30%) |
| `clear` | 60 in a fence | 43 empty, 12 with no marker, 8 empty fences, 7 only fence lines | 15 of 70 (21%) |

- When: only at a step with no cell. Each step with a cell had a correct fence.
- How often: 30% of the steps with no cell, at each of the 7 later requests but one (10% to 50% for each request).
  With the text of round 5: never.
- The text: the clearer note helps a little, but it does not stop the form. The note, the reminder and the history
  all show the code in a fence, so at a step with no code the model writes the fence with no code in it.
- A second defect of the first build: the read gave an empty fence as the empty code, so the harness ran an empty
  cell and the turn did not end. The generator of C3 had no empty fence. The reads before round 6 took an empty fence
  as no code.

**Option 1 (the user's choice, 2026-11-30)**

- Core: the read of `Code` takes a text with no line of code, only fence lines and empty lines, as the empty code. F1
  holds: the render of the empty code is an empty fence, and its read is the empty code.
- The harness: an empty code is no cell (`PolicyStep.cell`). So an empty fence and a lone fence line end the turn, as
  an empty field does, with no fallback call. The note stays: the clearer text does not remove the form, and the read
  now takes it.
- C3 has the empty fence (no change from before round 6) and the row of only fence lines. `HarnessLaws` has a turn for
  each of ```` ``` ````, ```` ```scala ```` with ```` ``` ````, and ```` `````` ````.

**The live check L1 with Option 1**

| Run | Policy calls | Fallback calls | Steps with no cell | Answers |
|---|---|---|---|---|
| 3 (`88ab9495`) | 8 | 0 | 3: 2 lone ```` ``` ````, 1 empty fence | the same |
| 4 (`397db78f`) | 6 | 0 | 3: 1 lone ```` ``` ````, 1 empty fence, 1 empty section | the same |

Each fence with no code ended its turn with no cell and no fallback call. So L1 passes: no more fallback calls than
the reference, and the same answers. Run 3 has two more steps, because the model checked two answers with a second
cell (as in run 1). The cache share of the first request of runs 3 and 4 is 96%, because the endpoint kept the start
of the earlier runs.

**The order of the work**

1. Core: the two forms of the fence (C1), and the form of `Option` with its givens (C2).
2. The harness: `PolicyStep.code`, `Window`, `HarnessEffects`, and C3 and C4.
3. The live check L1, before the commit of step 2. When L1 fails, the harness keeps a plain cell form (R6.1).

**The choices**

| | The question | The proposal |
|---|---|---|
| R6.1 | `Code["scala"]`, whose note asks for a fence, or a cell type with a plain render and the reads of today, which changes no text that the model reads? | `Code["scala"]`. One type of code in the library, and the reply and the history agree (V6). L1 decides, and the plain cell type is the fallback. After the first L1 and the experiment, the user kept `Code["scala"]` with Option 1: a code field with only fence lines is no code. |
| R6.2 | A fence of another language: a read error, or its body? | A read error. The fallback adapter gets the call, and L1 counts such errors. |
| R6.3 | A step with no cell in the history: no `code` key (the adapter writes `None`), or an empty text? | No key, as now. The read of the reply takes `None` as no value. |
| R6.4 | The null texts: `LenientValues.NullTexts` or the `NoCode` set of the harness? | `LenientValues.NullTexts`: one rule for each optional field. |
| R6.5 | The given of `InputType[Option[A]]`: in the companion with a lower priority, or no given and an explicit form? | A lower priority. An `OutputType[A]` is an `InputType[A]` too, so two givens of the same priority would be ambiguous for an input. As built, no priority is necessary: the given is in the companion of `InputType`, and the search for an `InputType[Option[A]]` does not look in the companion of `OutputType`. So the search for an input finds one form. |

### 7.10 The status and the memory as typed values (round 7)

Status: proposed, 2026-11-30. It waits for the decision of the user. It is the second part of step 5 of 7.8, and the
last open item of that step.

**What the harness has now**

- `PolicyInput.status` and `PolicyInput.memory` are `String` fields. `Window` makes the status text with
  `Status.of(now, journal).render`. `MemoryTree.project` makes the memory text: `MemoryTree.Header`, a newline and
  `MemoryTree.render(m, v)`, or the empty text when no part of the view has a line. The window gives the empty text.
- `Projection(status: String, observation: String, history: History, memory: String)`. Its `size` counts
  `status.length`, `observation.length`, the strings of the history and `memory.length`. The window gives the history
  the room `budget - status.length - observation.length`. The memory tree gives the memory its own room,
  `MemoryTree.room(viewChars)`, on top of the budget. The limit of a view counts each part with `ViewLimit.lineChars`.
  That count reads only the messages, because the line of a part can come later (CODE_HARNESS_DESIGN.md, 7.2, choice
  9).
- `PolicyAdapter` leaves out a fixed field whose value is the empty text. An empty memory is such a field, so a request
  with no memory has no `memory` marker. Since 2026-12-09 a memory that is not empty starts the first user message,
  and it is not in the system message (PROMPT_PARTS.md, 4.4).
- The record (`PromptRecorded`) holds `task` and `apiReference`. The memory is not recorded (C2 of PROMPT_PARTS.md), and
  the status has no parts (C7). `HarnessEffects.record` commits all the recorded fields when one of them changes.
- The trace of a policy call holds the status and the memory as texts. So the step, the keys of the store, the times and
  the references of the parts of the memory are not values in the trace (7.2).

**The goals**

- The status and the memory are typed values up to the adapter, and the trace keeps their structure (7.2).
- The form of each field is the one source of its text in the request, of its record, and of its count in the budget of
  a strategy.
- No byte of a request changes (H5). So the text that the model reads stays the same, and each strategy keeps the same
  messages.

**The types (harness)**

```scala
final case class PolicyInput[T](
    task        : T,
    apiReference: ApiText,
    memory      : MemoryText,
    status      : Status,
    observation : String,
    history     : History
)

final case class Projection(
    status     : Status,
    observation: String,
    history    : History,
    memory     : MemoryText = MemoryText.empty
):
  /** The characters that a budget counts: the layout of the status and of the memory, the observation, and each string
    * in the history.
    */
  def size: Int =
    Projection.chars(status) + observation.length + history.messages.map(Projection.text).sum + Projection.chars(memory)

object Projection:
  /** The characters of the text that the model reads for `a`: the layout of the Doc of its form. */
  def chars[A](a: A)(using form: InputType[A]): Int = form.render.render(a).layout.length

// The fields of `Status` and `TurnTimes` stay as they are now.
object Status:
  /** The sentence of the step, the sentence of the keys and the times, with one space between two parts, and the
    * labels `step`, `store` and `times`.
    */
  val render: Render[Status]
  given InputType[Status] = InputType.text(render)

/** The memory before the open turn, as the policy reads it: one part for each part of the view with a line, oldest
  * first.
  */
final case class MemoryText(parts: Vector[MemoryText.Part])

object MemoryText:
  final case class Part(id: NodeId, line: String)
  val empty: MemoryText = MemoryText(Vector.empty)

  /** The parts of the view `v` whose node has a line in `m`, each with the text of its line. */
  def of(m: Memory, v: View): MemoryText

  /** The empty Doc for no part. Else `MemoryTree.Header` with the label `header`, then one line `[ref] line` for each
    * part, with the reference of the part as its label (for example `3.5`). A newline in a line becomes a space.
    */
  val render: Render[MemoryText]
  given InputType[MemoryText] = InputType.text(render)
```

The two renders, as a sketch:

```scala
val render: Render[Status] = Render { s =>
  Doc.join(" ")(
    Doc.text(s.where).label("step"),                       // "Step 3 of 5." or the note of the last steps
    Doc.text(s"The keys of the store: ${s.store}.").label("store"),
    Render.option(TurnTimes.render).render(s.times).label("times")
  )
}

private val part: Render[MemoryText.Part] = Render { p =>
  Doc.text(s"[${p.id.ref}] ${p.line.replace('\n', ' ').replace('\r', ' ')}").label(p.id.ref)
}

val render: Render[MemoryText] = Render { m =>
  if m.parts.isEmpty then Doc.empty
  else Doc.text(MemoryTree.Header).label("header") +/ Render.each(Doc.Line)(part).render(m.parts)
}
```

- The structure is known. The render of the status is a `join` of three parts with one space, and the times are a
  `Render.option`. So a status with no times has no third part and no space at its end (D2, R5), as the text of now.
  The render of the parts of the memory is `Render.each(Doc.Line)`, a monoid homomorphism from `Vector` (R6). So the
  layout of `n` parts is the sum of the parts and `n - 1` newlines. With W3, this gives the room of the memory.
- The empty memory is a value, not `None` (R7.1). Its Doc is empty, so its text is empty, and `PolicyAdapter` leaves out
  the field as now.
- The canonical schema of the policy input covers the new types, as it covers `ApiText` (7.5). `TurnKind` has a schema
  in the kernel. The record holds a `NodeId` as its level and its index.
- `MemoryText.of` takes the place of `MemoryTree.render`, and the render of a part takes the place of `View.line`.
  `Window` gives `MemoryText.empty`.
- No operation of the core changes. `Projection.chars` is a composite of `render` and `layout` in the harness. The work
  is in the harness, in the tests of harness-host that build a policy input, and in the inspector.

**The budget**

- `Projection.size` counts the layout of the Doc of the status and of the memory, through their given forms. The
  derivation of the policy signature finds the same givens (7.5). So one given makes the text of a field in the request
  and its count in the budget (W1).
- `Window` gives the history the room `budget - Projection.chars(status) - observation.length`.
- `ViewLimit.lineChars` stays the count of the limit of a view. It cannot read the Doc of a line that does not exist
  yet. W3 ties it to the Doc: the span of each part, with its newline, has at most that count.
- The texts stay the same (S1, M1), so each size stays the same, and each strategy keeps the same messages (H5).

**The record**

- `recordedFields` does not change: it gives the Doc of each formed field. Since `status` and `memory` get forms, it
  gives four fields.
- `HarnessEffects.record` keeps the last recorded field of each name. It commits a `PromptRecorded` with only the fields
  that differ from their last record in the activation (H6). So `task` and `apiReference` come one time in an
  activation, `memory` one time in each turn whose view changed, and `status` at each step. The view of the memory
  stays the same during a turn, so the memory has at most one record in a turn.
- The inspector gives a call the last record of each field at or before the call, in the activation of the call. The
  read goes back from the call until it has each field, or until the `Activated` of the call (`SessionFile.lastOfKind`).
  The `Parts` view and the check P8 apply to `status` and `memory` as they apply to the task.
- P5 of PROMPT_PARTS.md becomes: "An activation records each field at its first policy call, and again only when that
  field changes. A record holds only the fields that changed." C2 and C7 of PROMPT_PARTS.md change with R7.4 and R7.5.
- The size: a status record has about 100 to 300 characters. A memory record has at most `MemoryTree.room(viewChars)`
  characters, 100,117 with the default limit. The exchange file already holds the memory text in each request.
- The mask of the journal (5.6) masks each recorded field, as now (P9). A line of the memory is a summary of a message,
  so it can hold a secret value.

**The laws**

| Law | Statement |
|---|---|
| S1 | For each status of a generator (the step, the limit, the keys, the kind and the times), the layout of `Status.render` is the text of `Status.render` before round 7. The reference keeps the old function (`OldStatus`). |
| S2 | The outline of a status has the spans `step`, `store` and, with times, `times`, in this order. Each span covers its sentence (D8). |
| M1 | For each memory and view of the generators of `MemoryTreeLaws`, the layout of `MemoryText.render(MemoryText.of(m, v))` is the field memory before round 7: the empty text when no part of the view has a line, else `MemoryTree.Header`, a newline and `MemoryTree.render(m, v)`. The reference keeps the old function (`OldMemory`). The generator makes lines with `\n` and `\r` in them. |
| M2 | The outline of a memory that is not empty has the span `header`, then one span for each part, in the order of the view, with the reference of the part as its label. The span of a part covers `[ref] line` (D8). |
| W1 | For each projection of each strategy: `size` is `chars(status) + observation.length`, plus the strings of the history, plus `chars(memory)`. `chars(status)` and `chars(memory)` are the lengths of the texts of the two fields in `view.show(encode(input))` of the policy signature. So the budget counts the texts of the request. |
| W2 | The budget of a strategy holds as now, with the new size: `size <= maxSize(budget)` for the window (`WindowLaws`, `ChatWindowLaws`), and for the memory tree `chars(memory) <= MemoryTree.room(viewChars)` and `size - chars(memory) <= budget` when the view fits its limit (`MemoryTreeLaws`). |
| W3 | The limit of a view counts at least the layout of each part. For each part of the view with a line, the span of its label and one newline have at most `ViewLimit.lineChars(m, id)` characters. A message of level 0 that is its own line has exactly that number. |
| H5 | For each kind of task, the request of a policy call has the same bytes as the request before round 7. The reference is the policy input with the texts of `OldStatus` and `OldMemory` as `String` fields (`InputBefore` of `PolicyPromptLaws`). The law runs on the statuses and the memories of the generators, and on the projections of the journals of `WindowLaws`, `ChatWindowLaws` and `MemoryTreeLaws` with their budgets, so the history is the same too. An empty memory gives no `memory` field. |
| H6 | A policy call records the field `n` with the Doc `d` of `docs(encode(input))` when `field(n, d)` differs from the last record of `n` in the activation. The record has these fields in the order of the input. A call with no such field commits no record. The inspector gives a call the last record of each field at or before it, in the activation, and P8 holds for each field. |
| H7 | `decode(encode(input)) == Right(input)` for `PolicyInput[ProgramTask]` and `PolicyInput[WorkTask]`, with each status and each memory of the generators. The trace of a policy call holds the structural status and memory. |
| L2 | Live, with DeepSeek: the same three turns as in 7.8, step 4, and in L1 of 7.9. The journal has the records of H6, each request has the recorded texts, and the run gives no more fallback calls and the same answers as the reference. |

**The mutants**

| Mutant | The law that kills it |
|---|---|
| The status render puts two spaces before the times. | S1, H5 |
| The status render gives a space for no times. | S1 |
| The label `store` covers the sentence of the step too. | S2 |
| The status form has the name `Status` (an `InputType` with no `text`). | H5 |
| The memory render gives the header for an empty memory. | M1, H5 |
| The memory render keeps a newline of a line. | M1 |
| `MemoryText.of` keeps a part with no line. | M1 |
| The label of a part is the reference of the part before it. | M2 |
| `Projection.size` counts the memory as 0. | W1 |
| `Projection.size` counts the length of `status.toString`. | W1 |
| `Window` does not take the status from the room of the history. | W2, H5 |
| `ViewLimit.lineChars` counts no newline. | W3 |
| The record commits all the fields when one field changes. | H6 |
| The record leaves out the status. | H6 |
| `Status.times` is a transient field of the schema. | H7 |
| The inspector takes the last record of any field. | H6 (`PromptLaws` of the inspector) |

**The live check L2**

The same three turns as in 7.8, step 4, and as L1 of 7.9, in the same folder, with the CLI in script mode and the
DeepSeek API (`deepseek-flash`, the CLI file `.env.deepseek`). The reference is runs 3 and 4 of L1 (`88ab9495` and
`397db78f`). The memory tree is the strategy of a work session, so turns 2 and 3 have a memory.

1. The record: the first record has `task`, `apiReference`, `memory` (empty) and `status`. Then `memory` comes one time
   in each of turns 2 and 3, and `status` comes at each step. No record holds a field that did not change.
2. The text: in each request, the text of `status` and of `memory` is the text of the last record of that field (P8).
   The field list shows `status` (str) and `memory` (str). The inspector shows the parts of the two fields.
3. The parts of the memory: the memory text of each request of turns 2 and 3 has the header and one line for each part,
   and its record has a label for each line, with the reference of the line (M2).
4. The model: no more fallback calls than the reference, and the same answers (3 files; 3 lines; `# Live check`).
5. The cache: the share of the prompt from the cache after the first request. No byte changes, so the share must be in
   the range of the reference runs.

L2 passes when items 1 to 4 hold for each call. Item 5 is a measure: a lower share needs a reason.

A second part, for R7.4: one live session of 15 turns, as the long test of the memory calls comparison of 2026-11-15,
measures the size of the memory records, of the journal and of the exchange file. With these numbers, the user keeps
the text of the memory in the record, or takes the record with no text (R7.4).

**The order of the work**

1. The types and the renders: `Status.render` as a `Render[Status]`, `MemoryText` with `of` and `render`, and the old
   functions in the tests (`OldStatus` and `OldMemory`). The laws S1, S2, M1 and M2. No field of the policy input
   changes.
2. The record of each field: `HarnessEffects.record` and the inspector, with H6 for `task` and `apiReference`. P5 of
   PROMPT_PARTS.md changes. No byte of a request changes.
3. The boundary: `PolicyInput`, `Projection` and its `size`, `Window`, `MemoryTree.project`, `HarnessEffects`, and the
   tests that build a policy input. The laws W1 to W3, H5, H7, and H6 with the four fields. No byte of a request
   changes.
4. The live check L2, before the commit of step 3.

Step 2 comes before step 3. With the rule of now, a status that changes at each step would make a record of all the
fields at each step.

**The choices**

| | The question | The proposal |
|---|---|---|
| R7.1 | The empty memory: a `MemoryText` with no part, or `None` of an `Option[MemoryText]`? | A `MemoryText` with no part. `None` is a null in the record, and the view keeps a null as it is (V9b). So the chat adapter writes the text `None` for the field, and `PolicyAdapter` does not leave out a null. The empty `MemoryText` gives the empty text, so the field goes out as now. |
| R7.2 | The type name of the two fields in the field list | `str`, through `InputType.text`, as R3 of round 5. A new name changes the bytes, and the model gets no new fact from it. |
| R7.3 | What does the budget count: the layout through the given form, or the text of a render that the strategy calls by its name? | The given form (`Projection.chars`). The derivation of the policy signature finds the same given, so one given makes the text and the count (W1). W1 compares the count with the view of the real signature, so it finds a strategy that counts another render. |
| R7.4 | Does the record hold the memory with its text? | Yes. Then one rule applies to each formed field (H2, H6), P8 compares texts, and the mask works on texts. This replaces C2 of PROMPT_PARTS.md ("not in the first version"). The cost: at most one record in a turn, of at most 100,115 characters with the default limit. The other option is a record with the parts and a SHA-256 of the text, where the inspector applies the parts to the text of the request. That needs a new member of `PromptField` and a second form of P8. The second part of L2 measures the cost. |
| R7.5 | Does the record hold the status, which changes at each step? | Yes, with the rule of H6: one small record at each step. The inspector then shows the step, the keys and the times of each call from the record. C7 of PROMPT_PARTS.md names the status as the next field with parts. |
| R7.6 | One record with all the fields when one field changes (as now), or one record with the fields that changed? | The fields that changed (H6). With the status in the record, the rule of now would record the task, the API reference and the memory again at each step. |
| R7.7 | Does the budget count the fence of a code in the history? | Not in this round. The view shows the code of a history message in its fence (7.9, C4), with 13 characters more than the code, and the text `None` for a step with no code. `Projection.text` counts only the code. A count of the fence can change the choice of the messages, and so the bytes of a request. Later, with its own law and its own check. |
| R7.8 | Does the observation get a type too? | Not in this round. Step 5 of 7.8 names the status and the memory. The observation holds the output of a cell, its time note and the notes of the harness (`NewReplNote`, `RefusedCallNote`), and the window cuts it. A typed observation with these parts can come later, in the same way. |

## 8. What stays out

Each of these is a separate algebra with its own observation:

- The expansion of `History` into messages. Its observation is a list of messages, not a `Doc`.
- Native tool calls and native reasoning: they change the signature and the request options.
- Streaming: the parse of chunks.
- Media parts (E8): later, `Doc` can take the type of its atoms as a parameter, with text now and images when G-32
  is closed. Then `layout` becomes an observation into content parts.

## 9. The checks

Each law is a property with generated values:

- The generator of `Doc` uses only `empty`, `text`, `join` and `label`, never the representation.
- `valid(d)`: each span is in the text, and the spans nest. The generator is checked against it.
- The equality of two `Doc` values is the equality of `layout` and `outline`.
- R7 and B1 run the existing adapter suites with no change.
- V1 to V8 run with a scripted model: `ViewAdapterSuite` (adapters) and `ViewEngineSuite` (programs) with a view by
  hand, and `SignatureViewSuite` (programs) with a derived signature with `Code` fields: its request, its demos, its
  trace, a failed read with the fallback, `ChainOfThought` over it, and the signatures of `ReAct`.
- The derivation runs in `ShapeFormsSuite` (signatures): the search, the wire names, a given in scope (E7), the compile
  errors, the union of a composed shape (V5), and the two operations of one field.
- The mutant files `modules/core/src/test/mutants.toml`, `modules/adapters/src/test/mutants.toml`,
  `modules/programs/src/test/mutants.toml` and `modules/signatures/src/test/mutants.toml` hold a mutant for each rule.
- F1 runs for each `OutputType` of the library, with replies from the generator and from real replies.

## 10. The seven marks

| Mark | State |
|---|---|
| Compositional | `Render` composes with `contramap`, `join` and `either`. `Doc` composes with `join` and `label`. |
| Task-relevant | Each operation has an example: E1 to E5. |
| Parsimonious | `zip`, `option` and `each` are derived. `++` and `+/` are two separators of one `join`. |
| Orthogonal | The name is out of `Render`. The read is out of `Render`. Streaming and native features are out. |
| Closed | `Doc` has no error case. An output field with no `OutputType` does not compile. A failed read is a `ParseError`, so a call keeps its fallback. |
| Complete | Open: a `Form` with markers for a composite output. |
| Generalized | Open: the type of the atoms of `Doc` (E8). |

## 11. Open questions

| | Question | Proposal |
|---|---|---|
| O1 | How does the derivation find the `InputType` of a type? | Accepted in round 4 and built in part 3 (7.5): the normal search of givens where the signature is derived, and `withInputForm` or `withOutputForm` for one field. Round 2 proposed the companion object only, through a macro. The rule of 7.2 makes a form a part of the prompt only, so the coherence of a type is not needed. |
| O2 | The order of the work | Done: `Doc` and `Render` (round 3), the record of the outlines in the harness (`PromptRecorded`), part 1 of the boundary (`Read`, `Form`, the field types, `Code`, `FieldForm`, `PromptView`), part 2 (`ViewAdapter`, its install, and the type texts of `FieldSpec`), and part 3 (the derivation, 7.5). Done: steps 1 to 4 of 7.8 (round 5), and the cell of a policy step (7.9, round 6) with its live check L1. Next: the typed status and memory (7.10, round 7, proposed). Later, when a user needs them: the reflection of GEPA through the view (O5) and the outline sink (O6). |
| O3 | Does the derivation give a `Render` for a case class with no form, made from the labeled fields? | Not now. JSON stays the default (E6). A derived labeled render can come later as an explicit choice. |
| O4 | The module | Built in `core` (`dspy4s.core.prompt`): `Doc` and `Render` need only the `Monoid` of the algebra module, and the harness uses them now. `Render.default` needs the text of the chat adapter, so it goes with the boundary. |
| O5 | What does the reflection of GEPA show for a formed field: the structural JSON of the trace, or the text that the model got? | The text, through the view of the signature of the predictor, because the reflection reasons about the prompt. |
| O6 | Does `ViewAdapter` give the `Doc` of each formed field to a sink of the context? | Later, for a program that does not know its view. Round 5 records the parts of the harness with `PromptView.docs` (7.8, R2). |
| O7 | How does a formed output stream? | The listener gets the text of the field as it comes, as for a text field now. The read runs at the end of the reply. |
| O8 | Where do the new types go? | `Read`, `InputType`, `OutputType`, `FieldForm` and `PromptView` in `dspy4s.core.prompt`: they need only `Doc` and the `Schema` of zio-blocks, which core has. `ViewAdapter` in adapters. `Shape.view`, `ShapeForms`, `withInputForm`, `withOutputForm` and `FormMacro` in signatures. The install in `PredictEngine`, and the view of `Predict`. |
| O9 | Does a form apply to a value inside a record field? | No. A form is a property of the type of a field. A value inside a record of a field is JSON with its structure, unless the form of the outer type uses the render of the inner type. |
