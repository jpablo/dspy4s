# Signatures — User Guide

> A pragmatic guide to dspy4s's signatures layer. For design
> rationale see [TYPED_SIGNATURES.md](TYPED_SIGNATURES.md); for the
> implementation arc see
> [TYPED_SIGNATURES_IMPLEMENTATION_PLAN.md](TYPED_SIGNATURES_IMPLEMENTATION_PLAN.md).

## Quick start

```scala
import dspy4s.programs.strategies.Predict
import dspy4s.signatures.{InputField, OutputField, Spec, Signature}

// 1. Describe your I/O as a DSPy-style spec trait.
trait QA extends Spec:
  def question: InputField[String]
  def answer:   OutputField[String]
  def score:    OutputField[Double]

// 2. Build the signature.
val sig = Signature.of[QA]

// 3. Run it. (RuntimeContext is summoned from RuntimeEnvironment as today.)
given dspy4s.core.contracts.RuntimeContext =
  dspy4s.core.runtime.RuntimeEnvironment.current

val result = Predict(sig).apply((question = "Capital of France?"))

result.map(_.output.answer)   // type: String
result.map(_.output.score)    // type: Double
result.map(_.raw.lmUsage)     // raw escape hatch (completions, usage, etc.)
```

That's the whole loop. The rest of this guide explains the six
authoring surfaces, the supported types, and the few sharp edges to
know about.

---

## Authoring surfaces

The layer exposes **six ways** to define a signature. All six
compile down to the same `Signature[I, O]` (and pass through the same
adapter / LM / runtime path), so you can mix them freely in one
project — pick whichever fits each call site.

### 1. Trait-as-spec macro — `Signature.of[T <: Spec]`

The recommended surface and closest match for Python DSPy: a
trait extending `Spec` declares abstract methods wrapped in
`InputField[T]` / `OutputField[T]`.

```scala
import dspy4s.signatures.{InputField, OutputField, Spec, Signature}

enum Emotion:
  case sadness, joy, love

object Emotion extends dspy4s.signatures.FieldCodec.FlatEnum[Emotion]

trait EmotionSpec extends Spec:
  def sentence:  InputField[String]
  def sentiment: OutputField[Emotion]

val sig = Signature.of[EmotionSpec]
```

The runtime name defaults to the trait name. Pass
`name = "Emotion"` or `instructions = "Classify emotion."` when you
want to override either value at construction time.

End-to-end I/O uses Scala named tuples:
`Predict(sig).apply((sentence = "..."))` accepts a named-tuple input,
and `tp.output.sentiment` has type `Emotion`. Compile-time
validation catches methods not wrapped in the marker types, methods
with parameters, missing `FieldCodec[X]`, duplicate field names,
concrete methods, and empty spec traits.

A spec trait can extend another spec trait. The fields of the parent
come first, then the fields of the subtrait, each in source order.

See [`modules/examples/.../signatures/SpecExample.scala`](../../modules/examples/src/main/scala/dspy4s/examples/signatures/SpecExample.scala).

### 2. Function signatures — `Signature.fromType[F]`

Concise Scala function types can declare signatures without a
throwaway method body. Input fields come from the function parameter
types. Output fields come from the return type:

- scalar return values become one output field named `result`
- named-tuple return values keep their labels
- case-class / product return values keep their product field names
- the decision types (`Noul`, `Score`, `Choice`) and `History` are one
  value, thus they become one output field named `result`
- an input and an output with the same name are a compile error

The nicest form uses named function parameters and named-tuple outputs:

```scala
val sig =
  Signature.fromType[
    (sentence: String) => (sentiment: Emotion, confidence: Double)
  ]

Predict(sig).apply((sentence = "..."))
  .map(_.output.sentiment)   // type: Emotion
```

Anonymous inputs are supported too. A single anonymous input is named
`input`; multiple anonymous inputs are named `input1`, `input2`, and so
on. A single scalar output is named `result`:

```scala
val sig = Signature.fromType[String => Emotion]
// signature string: input -> result
```

The runtime name defaults to `"Signature"` for DSPy-style anonymous
declarations. Pass `name = "Classify"` when a stable name is useful for
debugging or tracing. You can also pass signature-level instructions at
construction time:

```scala
val sig =
  Signature.fromType[(comment: String) => (toxic: Boolean)](
    instructions = "Mark toxic comments..."
  )
```

If you already have an implementation method, `Signature.from(method)`
can inspect that method directly. The method is not called; only its
parameter names, parameter types, and return type are used:

```scala
def classify(sentence: String): (sentiment: Emotion) =
  runExistingClassifier(sentence)

val sig = Signature.from(classify)
// signature string: sentence -> sentiment
```

Use this when a compact local function type is the clearest description
of the program boundary. Reach for trait specs when you want the most
DSPy-like surface or a dedicated named declaration.

See [`modules/examples/.../signatures/FunctionExample.scala`](../../modules/examples/src/main/scala/dspy4s/examples/signatures/FunctionExample.scala).

### 3. Case classes — `Signature.derived[I, O]`

Two case classes describe inputs and outputs; `zio.blocks.schema.Schema`-backed
derivation produces the runtime metadata and performs product
encoding/decoding. This is useful when you already have domain case
classes, want case-class `copy` / pattern matching, or prefer named
product types over named tuples.

```scala
import zio.blocks.schema.Schema

case class EmotionInput(sentence: String) derives Schema
case class EmotionOutput(sentiment: Emotion) derives Schema

val sig = Signature.derived[EmotionInput, EmotionOutput]("Emotion")
```

End-to-end I/O: `Predict(sig).apply(EmotionInput("..."))`
returns `Either[DspyError, Prediction[EmotionOutput]]`, and
`tp.output.sentiment` has type `Emotion`.

Requires `Schema[I]` and `Schema[O]` in scope. zio-blocks
**auto-derives** `Schema[Product]` for case classes whose fields
already have a `Schema` (primitives, `FieldCodec.FlatEnum`-companion
enums, standard collections). `derives Schema` on the case class is
the one-line way to make that derivation explicit.

See [`modules/examples/.../signatures/CaseClassExample.scala`](../../modules/examples/src/main/scala/dspy4s/examples/signatures/CaseClassExample.scala).

### 4. Programmatic builder — `Signature.builder(name)`

Fluent construction for callers that don't want a case class per
signature (REPL exploration, dynamic shapes assembled from config,
tests).

```scala
import dspy4s.core.contracts.SignatureLayout

val layout: SignatureLayout =
  Signature
    .builder("Toxicity")
    .input[String]("comment")
    .output[Boolean]("toxic")
    .output[Double]("confidence")
    .instructions("Mark toxic comments...")
    .build
```

Returns a plain `SignatureLayout` (the runtime, erased contract) — not
a `Signature[I, O]`. Pass it to `DynamicPredict` when you need
to run it. Per-field types come from the `FieldCodec[T]` typeclass,
so enum metadata (allowed cases, display name) flows through
automatically.

See [`modules/examples/.../signatures/BuilderExample.scala`](../../modules/examples/src/main/scala/dspy4s/examples/signatures/BuilderExample.scala).

### 5. String DSL — `Signature.fromString("inputs -> outputs")`

The DSPy-style string DSL, lifted into the wrapper. I/O types
stay as `Map[String, Any]` because the DSL has no static schema, but
the resulting signature still flows through `Predict[I, O]` and the
`Prediction[O]` pipeline.

```scala
val sig = Signature.fromString("question -> answer").toOption.get

Predict(sig).apply(Map("question" -> "Capital of France?"))
  .map(_.output("answer"))   // Any — no static type
```

Use when prototyping, when the signature shape is loaded from
configuration, or when all fields are strings. Reach for one of the
compile-time surfaces above the moment you want non-string outputs
or enum-constrained values.

Underneath, `SignatureLayout.parse(dsl, instructions = "")` is the
lower-level entry point if you want the raw layout without the `Signature[I, O]`
wrapper.

### 6. Layout escape hatch — `SignatureLayout.create / parse`

Rare. Direct construction of a `SignatureLayout` value, bypassing the
signature surface entirely. You hand it to `DynamicPredict` and get back
`Prediction[DynamicValue.Record]`; its `.raw` retains the `RawPrediction` containing completions and usage. Use only
when interoperating with code that already speaks the erased
contract.

---

## Choosing a surface

| Surface | When to reach for it | I/O on results? |
|---|---|:---:|
| **Trait spec** | **Most production code; DSPy-style authoring** | ✅ |
| Method / function | Compact local signatures; scalar or named-tuple outputs | ✅ |
| Case classes | Existing domain models; case-class `copy` / pattern matching | ✅ |
| Builder | Dynamic / config-driven shapes; tests | ❌ (returns `SignatureLayout`) |
| String DSL (`fromString`) | Runtime-defined signatures; all-string fields | ❌ (`Map` I/O) |
| `SignatureLayout` direct | Interop with the erased runtime | ❌ |

The trait-spec API is the **recommended default**. The others exist
because each has a niche where it's a better fit.

---

## Signature instructions

All signatures can carry DSPy-style signature-level instructions:

```scala
val sig =
  Signature.fromType[(comment: String) => (toxic: Boolean)](
    instructions = "Mark toxic comments..."
  )
```

Constructor-time `instructions = ...` is the common-case path.
`Signature.withInstructions(...)` is also available for composition:
it preserves the input and output shapes while updating the
underlying `SignatureLayout` that adapters use for prompt formatting.

---

## Supported field types

The `FieldCodec` typeclass covers the MVP type vocabulary:

| Type | Pass-through accepts | String coercion accepts |
|---|---|---|
| `String` | `String` | Boolean / numeric primitives (`.toString`) |
| `Int` | a whole number of each numeric type in `Int` range | number strings with a whole value like `"42"`, `"3.0"`, `"1e3"`, `"1_000"`, and `"$1,200"` |
| `Double` | each numeric type | number strings like `"1.5"`, `".5"`, `"1e3"`, `"$2,399.50"`, `"inf"`, and `"nan"` |
| `Boolean` | `Boolean`; the numbers 1 and 0 | `"true"` / `"yes"` / `"on"` / `"t"` / `"y"` / `"1"` and `"false"` / `"no"` / `"off"` / `"f"` / `"n"` / `"0"` (case-insensitive, trimmed) |
| Scala enum (`FieldCodec.FlatEnum`) | already-decoded enum value | flat case name like `"joy"` |
| Standard containers, e.g. `List[A]`, `Seq[A]`, `Vector[A]`, `Set[A]`, `Map[K, V]`, `Option[A]` | adapter-like `Map` / `Seq` / primitive tree, when nested types have `FieldCodec`s | clear primitive strings inside nested values |
| Product with `zio.blocks.schema.Schema[A]` | adapter-like `Map` / `Seq` / primitive tree | clear primitive strings inside the product |

Notably **not** auto-coerced:

- A number other than 1 and 0 → `Boolean` (rejected)
- A number with a fraction, such as `3.5` or `"3.5"` → `Int` (rejected; no silent truncation)
- A text that only Java reads as a number, such as `"3d"` or `"0x1p3"` → a number (rejected)

[PORT_DIFFERENCES.md](../port/PORT_DIFFERENCES.md) (section 17) compares this rule with upstream.

Supported for structured fields:

- Trait specs, method signatures, and case-class signatures can all use
  product fields with a `zio.blocks.schema.Schema[A]` in scope.
- Nested lists, maps, options, and other `zio-blocks-schema`-supported
  members are supported inside those product fields.
- Use `FieldCodec.FlatEnum[A]` for enum companions when the enum appears in
  a schema-backed product. It supplies both the field decoder and the flat
  Kyo schema.

Deferred to a later phase:

- Literal-union types (`"sadness" | "joy" | "love"`) — use Scala enums
  for now
- Custom domain codecs beyond what `FieldCodec` covers

To support a custom type, write a `FieldCodec[YourType]` instance
and import it into scope.

---

## Prompt forms of a field type

A field type can have a prompt form: the text of a value in the prompt, the type description in the field list, and,
for an output, the read of a value from the reply. Upstream DSPy does this with a subclass of `dspy.Type`. In dspy4s, a
given `InputType[A]` (for an input) or `OutputType[A]` (for an output) gives the form of the type `A`. The package
`dspy4s.core.prompt` has the algebra (`Render`, `Read`, `Doc`) and the type `Code`.

```scala
import dspy4s.core.prompt.Code

final case class Ask(question: String, context: Code["scala"])
final case class Answer(explanation: String, fix: Code["scala"])

val fix = Predict(Signature.derived[Ask, Answer]("fix"))
```

- The request shows `context` in a ```` ```scala ```` fence, and the field list names the type `Code` with its
  description. The note of `fix` asks for one fence, and the read takes the body of the fence.
- The derivation looks for each form with the normal search of givens, where you derive the signature: a given in the
  companion of the type, an import, or a given in scope. A field with no form shows its value as JSON, as before.
- An output field whose type has an `InputType` and no `OutputType` does not compile.
- The record stays structural: the inputs, the traces, the demos and `Prediction.raw` hold `{"text": "..."}` for a
  `Code` value. Only the prompt shows the form.
- `signature.withInputForm("context", form)` and `signature.withOutputForm("fix", form)` change the form of one field.
  The compiler checks the name of the field and its type.

The design and the laws are in [PROMPT_FORMS.md](PROMPT_FORMS.md).

---

## Enum support and the wire-format note

For DSPy-style flat enum fields, define the enum normally and make its
companion extend `FieldCodec.FlatEnum`:

```scala
enum Sentiment:
  case sadness, joy, love, anger, fear, surprise

object Sentiment extends FieldCodec.FlatEnum[Sentiment]
```

The decoder accepts either an already-decoded `Sentiment` value or a
flat string carrying the case name (`"joy"`). The encoder produces the
case name string. Adapters render enum fields with the allowed cases
visible to the LM via `FieldSpec.metadata`:

```scala
fieldSpec.metadata.get(FieldMetadata.EnumCases)
// Some("sadness,joy,love,anger,fear,surprise")
fieldSpec.metadata.get(FieldMetadata.EnumName)
// Some("Sentiment")
```

Adapters that don't understand these well-known keys (defined in
`dspy4s.core.contracts.FieldMetadata`) ignore them harmlessly.

This one-line companion also provides `zio.blocks.schema.Schema[Sentiment]`,
so the same enum works inside nested schema-backed products:

```scala
import zio.blocks.schema.Schema

case class Citation(title: String, score: Double) derives Schema
case class Classification(sentiment: Sentiment, citations: List[Citation]) derives Schema

trait Classify extends Spec:
  def sentence: InputField[String]
  def result:   OutputField[Classification]
```

**Wire-format note**: `zio-blocks-schema`'s default enum derivation encodes
Scala enums as `DynamicValue.Variant` (which serializes to a discriminated
object `{"caseName":{}}`), not as flat strings. dspy4s's
`ZioSchemaCodec.dynamicToAny` flattens the variant to the case-name string
(`"joy"`) at the adapter boundary, so the LM sees the LLM-friendly form
while `Signature` keeps the structural shape internally.

```scala
enum Mood:
  case happy, sad

object Mood extends FieldCodec.FlatEnum[Mood]
```

Schema-backed products normalize clear primitive strings before handing
the record to `zio-blocks-schema`, so `"0.9"` can decode as `Double`.
They still reject lossy conversions such as `0.9` into `Int`; no silent
truncation.

---

## Accessing `RawPrediction`

The wrapper preserves the underlying prediction for callers
that need completions, LM usage, or other adapter metadata:

```scala
val tp = Predict(sig).apply((question = "...")).toOption.get

tp.output.answer        // direct access
tp.raw.lmUsage          // Option[LmUsage] — core + provider-specific token counts
tp.raw.completions      // Option[Completions] — multiple candidates
tp.raw.value("answer")  // dynamic accessor on RawPrediction
```

`tp.raw` is the `RawPrediction` assembled by the shared
`PredictEngine`, before the output decode. `Predict[I, O]` and
`DynamicPredict` are sibling modules over that engine; the signatures module
preserves the raw prediction while also decoding its values into
`tp.output`. Trace and history record those same raw values.

---

## Per-call runtime knobs

`Predict.apply` exposes the same knobs as the dynamic path through
`ProgramCall`:

```scala
Predict(sig).apply(
  input        = (question = "..."),
  config       = Map("temperature" -> 0.7, "max_tokens" -> 50),
  traceEnabled = true   // false to suppress this call from the trace
)
```

`config` flows into `ProgramCall.config` → `LmRequest.options`, so
anything the underlying provider understands (sampling parameters,
cache controls, response-format hints, …) works the same as it does
via `DynamicPredict`.

---

## `Signature[I, O]` vs `SignatureLayout`

`Signature[I, O]` is a thin wrapper around a `SignatureLayout` plus
two `Shape` instances (one for input encoding, one for output
decoding). The shared `PredictEngine` and adapters consume the
**erased** `SignatureLayout` (`sig.layout`); the `Predict` adds
encoding and decoding around that raw engine call:

- New code can opt in surface-by-surface.
- Dynamic programs keep record-valued I/O; their uniform module result is `Prediction[DynamicValue.Record]`.
- Adapter authors don't need to know about the `Signature[I, O]` wrapper.

When you need to drop into the erased world (passing a signature to
something that takes `SignatureLayout`), use `sig.layout`. When you
need the value back, that's what `Prediction.output` is for.

Note that `SignatureLayout`'s cohort-mutation helpers (`withInputFields` and
`withOutputFields`) are `private[dspy4s]` — only composite programs like
`MultiChainComparison` use them. User code stays on
the `Signature` API.

---

## Known limitations

These are documented gaps, surfaced so you can plan around them:

- **Trait spec uses named tuples for I/O**: this gives dot-access
  and compile-time field-name checks, but it is not a case class. If
  you need case-class `copy`, extractors, or pattern matching, use
  `Signature.derived[I, O]`.
- **Literal-union output types**: not yet a `FieldCodec` instance;
  use a Scala enum.
- **Multi-completion decoding**: only the primary prediction is
  decoded into `Prediction.output` today. The raw completions are
  still on `tp.raw.completions` for manual decoding.

---

## Where to go from here

- **Examples**: [`modules/examples/.../signatures/`](../../modules/examples/src/main/scala/dspy4s/examples/signatures/)
- **Type bridge** (how Scala types translate to LM-visible types,
  why the wire vocabulary is small, what you can put on the Scala
  side): [TYPE_BRIDGE.md](../architecture/TYPE_BRIDGE.md)
- **Architecture**: [ARCHITECTURE.md](../architecture/ARCHITECTURE.md)
- **Design doc**: [TYPED_SIGNATURES.md](TYPED_SIGNATURES.md)
- **Implementation arc** (phase-by-phase outcomes, design deviations,
  open questions): [TYPED_SIGNATURES_IMPLEMENTATION_PLAN.md](TYPED_SIGNATURES_IMPLEMENTATION_PLAN.md)
- **Tests as documentation**: the signatures module's test files
  (`modules/signatures/src/test/scala/dspy4s/signatures/PhaseN*.scala`) double
  as worked examples for every behavior described above.
