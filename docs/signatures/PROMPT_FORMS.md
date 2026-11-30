# Prompt forms: the algebra

Status: round 3, 2026-11-29. `Doc` and `Render` are built in `dspy4s.core.prompt`, with the laws of 4.2 and 5.2 in
`PromptLawSuite` and the mutants of `modules/core/src/test/mutants.toml`. The harness uses them for the task of a work
session (`WorkTask` in harness-host, and `ProjectFiles.render`). `Read`, `Form`, the field types and the boundary of
section 7 are not built. This file is the running record of the algebra: the types, the operations and the laws.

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
| 3 | Found: the boundary of 7.2 has a flaw (7.3). The record must stay structural, and the prompt must be a view of the record. |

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
| Q3 | `Read.fence(l)` reads the body of a fence of the language `l`, with no space at its two ends. A text with no such fence fails. |
| Q4 | `Read.text(s) == Right(s.strip)` |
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
- `Code["scala"]` (E1): the render is `Render.text`, and the read is `Read.fence("scala") orElse Read.text`.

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

### 7.2 Where the types meet the adapter

The adapter sees only a `DynamicValue` and a `FieldSpec`. The Scala type is gone there. So the render and the read
happen at the typed boundary, in the `Shape` of the signature, where the type is still known:

- The derivation of the signature finds the `InputType` or `OutputType` of each field type.
- `encode` writes `layout(render(a))` as a `String` value. The `FieldSpec` gets an opaque `TypeRef` with the name of
  the type, and the description.
- The chat parser already reads a field with an unknown `TypeRef` as plain text (`AdapterTextSupport.coerceText`), and
  the writer writes a `String` value as it is (`PythonText.str`). So the adapter needs one change only: the line of the
  type description, which today exists only for `ToolCalls`.
- The output reminder of such a field says `must be formatted as a valid <name>` (`PromptText.reminderHint`). The
  `note` of the type can take the place of that text.
- `decode` applies `read` to the text of a formed output field, before the decode of the `Schema`.

| Law | Statement |
|---|---|
| B1 | A signature with no formed field gives the same prompt bytes as today. |
| B2 | The adapter text of a formed input field is `layout(render(a))`. |
| B3 | The decode of a formed output field is `read` of the text that the parser gives. |
| B4 | The field list has `Type description of <name>: <description>` after the field, when the type has a description. |

### 7.3 A flaw of 7.2 (round 3)

dspy4s uses the encoded record as data, not only as the text of a prompt. `ProgramRunner.fromSignature` decodes input
records to run a program, the harness does the same (`HarnessGivens`), and the traces, the demos and the datasets keep
the records. If `encode` writes the text of a formed field, the decode of an input type with no read fails, and the law
`decode(encode(a)) == Right(a)` of `RoundTripShape` breaks. The traces would also keep text in place of structure.

So the rule is: the record stays structural, and the prompt is a view of the record. The render runs when the request
is made, on the inputs, the demos and the messages of the history. The read runs when the reply comes, and its value
goes into a structural record. That touches `Predict`, the demos and `History`, so it is more work than one change of
the adapter. The next design round starts here.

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
- F1 runs for each `OutputType` of the library, with replies from the generator and from real replies.

## 10. The seven marks

| Mark | State |
|---|---|
| Compositional | `Render` composes with `contramap`, `join` and `either`. `Doc` composes with `join` and `label`. |
| Task-relevant | Each operation has an example: E1 to E5. |
| Parsimonious | `zip`, `option` and `each` are derived. `++` and `+/` are two separators of one `join`. |
| Orthogonal | The name is out of `Render`. The read is out of `Render`. Streaming and native features are out. |
| Closed | `Doc` has no error case. An output field with no `OutputType` does not compile. |
| Complete | Open: a `Form` with markers for a composite output. |
| Generalized | Open: the type of the atoms of `Doc` (E8). |

## 11. Open questions

| | Question | Proposal |
|---|---|---|
| O1 | How does the derivation find the `InputType` of a type? | Only in the companion object of the type, through a macro, as `Shape.canonicalSchema` ignores ambient schemas. So a type has one prompt form. A second form needs a second type (E7), for example `opaque type FileNames = Vector[ProjectFile]`. |
| O2 | The order of the work | Done for `Doc` and `Render` (round 3), and for the record of the outlines in the harness (`PromptRecorded`, 2026-11-29). Next: the boundary (7.3) with `InputType`, then `Read`, `Form` and `OutputType`, with `Code` as the first type. |
| O3 | Does the derivation give a `Render` for a case class with no form, made from the labeled fields? | Not now. JSON stays the default (E6). A derived labeled render can come later as an explicit choice. |
| O4 | The module | Built in `core` (`dspy4s.core.prompt`): `Doc` and `Render` need only the `Monoid` of the algebra module, and the harness uses them now. `Render.default` needs the text of the chat adapter, so it goes with the boundary. |
