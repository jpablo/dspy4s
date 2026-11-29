# The parts of the policy prompt: a proposal

Status: draft, 2026-11-28. No review yet. Update of 2026-11-29: the parts of the task of a work session are built as
`WorkTask` (harness-host), with the `Doc` and `Render` of docs/signatures/PROMPT_FORMS.md in place of the
`PromptRender` of 4.2. The text is the same as before, for each kind of task (`WorkTaskLaws`). The record (4.3), the
adapter (4.4) and the inspector (4.5) are not built. The user asked for it after the prompt view of
the inspector (OBSERVABILITY.md, 5.8) showed that the prompt has a structure, but the code keeps that structure only
up to the moment that it makes the text.

Section 2 gives what the harness has now. Section 4 gives the design: typed parts, one render, a record of the parts,
a fixed place for the fixed fields, and an inspector that reads the record. Section 6 gives the order of the work, and
section 7 gives the choices.

## 1. Goals

- Each part of the policy prompt has a type in the code, up to the call of `Predict`.
- One function makes the text of each field from its parts. The first version of that function gives the same bytes
  as the code of today, so the model gets the same prompt.
- The session records the parts that it sends, so the inspector reads the parts and does not parse the text again.
- The fixed fields go to the end of the system message by a rule of the adapter, not by a match on the text that the
  chat adapter made.
- The signature of the policy, its fields and the chat format stay as they are. An optimizer can change the
  instructions and nothing else, as now.

The proposal leaves out a change of the text that the model reads. Section 7 keeps two such changes as choices for
later.

## 2. What the harness has now

The policy is `Predict[PolicyInput, PolicyStep]` with the signature of `Harness.policySignature`. The chat adapter
writes the system message from that signature: the input fields, the output fields, the format with its markers, and
the objective. It also reads the reply into a typed `PolicyStep`. So at the level of the fields, the structure is
typed and the adapter of dspy4s uses it.

Below that level, each input field but `history` is a `String`. The code makes each one by hand, and four places lose
or rebuild the structure:

| Place | What it does now | What it loses |
|---|---|---|
| The builders of the fields | `WorkRuntime.taskOf` joins the folder, the approval rule, `Profiles.words`, `ProjectFiles.section`, the goal and the rule of the owner. `Harness.task` joins the head, the input fields and the preamble. `Harness.apiReference` joins a header and the text that `ApiReference` keeps. `Status.render` and `MemoryTree.render` make text from typed values. | The parts of each field. `ProjectFiles.Part`, `Status` and the view of the memory are typed, but the text replaces them before the call. |
| `PolicyAdapter.moved` | It looks for the marker text of `task`, `apiReference` and `memory` at the start of the last user message. It cuts that text and puts it at the end of the system message. | A request that does not match keeps the fixed fields after the history. In 2026-11-15 and 2026-11-16, 17 requests did not match because of white space (CODE_HARNESS_DESIGN.md, 10.6). |
| The journal and the exchange file | The journal has no prompt. The exchange file has the exact body of each request. | No record of the parts. |
| The inspector | `Instructions.parse`, `Framed.parse` and `Prompt.calls` read the parts back from the body. `Prompt.scala` and `Instructions.scala` have 455 lines. | Each parse must agree with the text of the adapter and of `ApiReference`. A change of a text can break a view with no error. |

The data of the parts is already in the code, as values:

- the scope, the guard, the owner, the goal and the loop of the session (`SessionConfig`, the journal state);
- the profile of the shell (`Profile`), which `Profiles.words` reads;
- the files of the project (`ProjectFiles.Part`: the name, the text and the size);
- each definition of the guest API that the filter of `ApiReference` keeps;
- the step, the keys of the store and the times of the turn (`Status`);
- the parts of the view of the memory (`View`, which `MemoryTree.render` reads);
- the earlier steps of the turn (`History`, with `observation`, `reasoning`, `text` and `code` in each message).

## 3. The words of this proposal

- **Part:** one typed value that gives one piece of the text of a field. For example, one file of the project.
- **Render:** the pure function that makes the text of a field from its parts.
- **Prompt parts:** the parts of the fields that stay the same in the steps of a turn: the instructions, the layout of
  the signature, `task` and `apiReference`.
- **Fixed fields:** `task`, `apiReference` and `memory` (`PolicyAdapter.Fixed`), as now.

## 4. The design

### 4.1 The typed parts

Each field gets a type for its parts. The names are proposals.

```scala
/** The task of a policy call. */
enum TaskParts derives Schema:
  /** A chat turn of a work session (`WorkRuntime.chatTask` and `taskOf`). */
  case Work(
      folder  : String,
      approval: Boolean,
      shell   : ShellRules,
      project : Vector[ProjectFiles.Part],
      goal    : Option[GoalParts]
  )
  /** The controller (`Controller.task`). */
  case Controller(home: String)
  /** A program call or a child (`Harness.task`). */
  case Program(head: String, inputs: Vector[(String, String)], preamble: Option[String])

/** The goal of a session and the rule of its owner (`taskOf`). */
final case class GoalParts(goal: String, owner: OwnerRule, looping: Boolean) derives Schema

/** What the owner of a session waits for: no report, a report at each turn, a report after the loop, or no report
  * now because the debt is closed.
  */
enum OwnerRule derives Schema:
  case NoReport, EachTurn, AfterLoop, NotNow

/** The words of the shell, one sentence for each rule of `Profiles.words`. */
final case class ShellRules(sentences: Vector[String]) derives Schema

/** The API reference: the header, and each definition that the mode keeps, in the order of the source. */
final case class ApiParts(header: String, files: Vector[ApiFile]) derives Schema
final case class ApiFile(name: String, definitions: Vector[ApiDefinition]) derives Schema
final case class ApiDefinition(name: String, signature: String, comment: String, source: String) derives Schema

/** A field of the signature as the system message shows it: its name, its type name and its description. */
final case class FieldPart(name: String, typeName: String, description: String) derives Schema

/** The parts of a policy prompt that stay the same in a turn. */
final case class PromptParts(
    instructions: String,
    inputs      : Vector[FieldPart],
    outputs     : Vector[FieldPart],
    task        : TaskParts,
    api         : ApiParts
) derives Schema
```

- `SignatureLayout` has no `Schema`, so the record keeps only what the system message shows of each field. That is
  what the inspector shows now (`FieldText`).
- `ProjectFiles.Part` gets a `Schema`.
- `ShellRules` keeps the sentences, not the data of the profile. The inspector shows a list of the rules, and a change
  of one rule shows as one changed line. A type for each kind of rule is a choice (7, C4).
- `ApiReference` already finds the start and the end of each definition. It can give the definitions as data, so the
  inspector does not parse the Scala text again. The code of `Prompt.calls` moves to `ApiReference`.
- `Status`, `View` and `History` are typed now, and they stay as they are.

### 4.2 One render

`PromptRender` makes `PolicyInput` from the parts and the projection of the step:

```scala
object PromptRender:
  def task(parts: TaskParts): String
  def api(parts: ApiParts): String
  def input(prompt: PromptParts, projection: Projection): PolicyInput
```

- The render is pure. The same parts give the same text, so the prompt cache keeps the start of the request (P2).
- The first version gives the same bytes as the builders of today for each kind of task (P1). The old builders stay
  until the law passes for each kind. Then they go.
- The memory text, the status, the observation and the history come from the projection of the strategy, as now.
- `HarnessEffects` takes a `Vector[Logged] => TaskParts` in place of `task`, and `ApiParts` in place of `reference`.
  It adds the instructions and the fields of its policy signature to make `PromptParts`, and it calls
  `PromptRender.input` before the policy call.

### 4.3 The record of the parts

A new entry of the journal holds the prompt parts:

```scala
case PromptRecorded(parts: PromptParts)
```

- `HarnessEffects` commits it before the first policy call of an activation, and again before a call whose parts
  differ from the last record. In the live sessions of 2026-11-22, the task changed between turns, for example the
  rule of the owner. Within a turn, the parts do not change.
- The fold of the state ignores the entry, as it ignores `DerivedRead` (P4).
- The entry goes through the mask of the journal, as each entry does (P9). The files of the project come through the
  file calls, so the rules of `read` already apply to them.
- The size: the files of the project have at most 8,000 characters each (`ProjectFiles.MaxChars`). In session
  6921bb78, the instructions and the fixed fields of the session had 17,926 characters in all. The entry comes one
  time for each change. The exchange file already holds the whole body at each request, so the entry adds little.
- The memory view changes at each turn, and it can have 109,000 characters. The first version does not record it. A
  `DerivedRead` already names the build that the turn read (7, C2).
- The status, the observation and the history come from entries that the journal has now: `StepStarted`, `Observed`,
  `Acted` and the state of the store.

### 4.4 A fixed place for the fixed fields

`PolicyAdapter.format` changes. It does not cut text from the formatted prompt. It formats the prompt with no fixed
field, and it then adds the fixed fields to the system message:

1. Remove `task`, `apiReference` and `memory` from the inputs of the invocation.
2. Call `delegate.format` with that invocation. The layout stays whole, so the system message still lists each field.
3. Add `FixedHeader` and the marker text of the fixed fields that are not empty (`formatUserMessageContent`) to the
   end of the system message.

The chat adapter skips an input field that the values do not have, when the field has no default value
(`AdapterTextSupport.withInputDefaults`). The fields of `PolicyInput` have no default value. The history messages
hold `observation`, `reasoning`, `text` and `code` (`Window`), and no fixed field. So the last user message has only
the status, the observation and the output reminder.

- The rule applies to each request, so no request can keep the fixed fields after the history (P6).
- Where `moved` matched, the new rule gives the same messages (P7). Where it did not match, the new rule puts the
  fixed fields in the system message. That is the intent of 10.6.
- The rule stays in the harness. The chat adapter of DSPy has no such option, so the chat adapter of dspy4s does not
  change.

### 4.5 The inspector reads the record

- `Item.NewPrompt` comes from `PromptRecorded`, not from a compare of the bodies (`Prompt.starts`).
- The `Instructions` tab reads the layout and the instructions of the record. The `Task` tab shows the parts of the
  task: the folder, the shell rules as a list, each file of the project, and the goal. The `API` tab reads the
  definitions of the record.
- The `Changes` tab compares two records part by part. So it can say, for example, "the rule of the owner changed" or
  "AGENTS.md changed", and not only show a line diff of the whole task.
- A new check: the inspector renders the record and compares the text with the text in the request body. A difference
  shows as a note on the prompt item. So a bug in the render or in the adapter shows in the inspector (P8).
- An old session has no record. The choice C3 decides if the parsers stay for it.

## 5. The laws

The numbers are for this proposal. They get final numbers when the work is built.

| Law | Statement |
|---|---|
| P1 | For each kind of task (work, controller, owned with and without a goal loop, a debt that is open or closed, program, child), `PromptRender` gives the same text as the builders of today. The same holds for the API reference in each mode. |
| P2 | The render is pure: two calls with equal parts give equal text. |
| P3 | `PromptRecorded` has a round trip through its `Schema`. |
| P4 | A journal with and without `PromptRecorded` entries folds to the same state. |
| P5 | An activation records the parts before its first policy call, and it records them again only when they change. |
| P6 | Each policy request with a fixed field that is not empty has the fixed fields at the end of the system message, after `FixedHeader`. No other message has the marker of a fixed field. |
| P7 | For each request where `moved` matched, the new adapter gives the same messages. |
| P8 | The text that the inspector renders from a record is the text of the fields in the request. A changed byte gives a note. |
| P9 | A secret in a part gives the mask in the entry, as in each other entry. |

## 6. The order of the work

1. **The parts and the render.** Add the types and `PromptRender`, with P1 and P2 against the builders of today. The
   prompt does not change. Then remove the old builders.
2. **The record.** Add `PromptRecorded`, its commit in `HarnessEffects`, P3 to P5 and P9.
3. **The adapter.** Change `PolicyAdapter.format` (4.4), with P6 and P7. Remove `moved`.
4. **The inspector.** Read the record for the prompt item and its tabs, with P8. Then decide C3.
5. **A live run.** Check that the endpoint reuses the same share of the prompt tokens from its cache as before.

Steps 1 and 3 do not depend on each other. Step 2 needs step 1, and step 4 needs step 2.

## 7. The choices

| Choice | The question | The proposal |
|---|---|---|
| C1 | Where does the record go: an entry of the journal, or a file next to the exchange file? | The journal. The inspector reads it already, it has the mask, and `DerivedRead` is an entry that the fold ignores too. |
| C2 | Does the record hold the view of the memory? | Not in the first version. Later, record the keys of the lines of the view, not their text. |
| C3 | Do the text parsers of the inspector stay for old sessions? | Keep them for a session with no record, and remove them after the old sessions are not needed. The public API can change (no users), but the old session files are on the disk of the user. |
| C4 | Do the shell rules get a type for each kind of rule? | Not now. A sentence for each rule is enough for the view and the diff. |
| C5 | Does dspy4s get a text form for a typed field, as the `format` method of a custom type in DSPy? Then `PolicyInput` can hold `TaskParts`, and the adapter makes the text. | Later. It changes the adapters of dspy4s, and the harness gets the same result with the render of 4.2. |
| C6 | Does the task become more input fields, for example `rules` and `project`? | Later, with a live check. It changes the text that the model reads, so it is a change of the prompt, not of the code. |
