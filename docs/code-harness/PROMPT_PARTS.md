# The parts of the policy prompt: a proposal

Status: draft, 2026-11-28, revised on 2026-11-29. No review yet. The user asked for it after the prompt view of the
inspector (OBSERVABILITY.md, 5.8) showed that the prompt has a structure, but the code kept that structure only up to
the moment that it made the text.

What is built:

- The typed parts of the task of a work session (`WorkTask`, harness-host), with the `Doc` and `Render` of
  docs/signatures/PROMPT_FORMS.md (commit 0a853998). The text is the same as before for each kind of task.
- 2026-11-29: the record of the parts (4.3) and the inspector view of the record (4.5), commit 63cb7ff5.
- 2026-11-29: the fixed place of the fixed fields (4.4), with the laws P6 and P7 in `PolicyPromptLaws`.
- 2026-12-09: the memory goes to the start of the first user message, and not to the end of the system message
  (4.4). The laws P6 and P7 have new statements.
- 2026-11-29: the task of the policy is a typed value on the boundary of dspy4s (PROMPT_FORMS.md, 7.8, round 5,
  steps 1 and 2). The task of a program call has parts too (`ProgramTask`), and the record comes from the view of the
  policy signature.
- 2026-11-29: the API reference is a typed value on the boundary too (`ApiText`, step 3), with a label for each file
  and each definition. The inspector reads the calls from the record.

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

The parts are values of Scala types, and a `Render` of each type gives a `Doc`: the text and its labeled spans
(PROMPT_FORMS.md, 4 and 5). The first field with parts is the task of a work session:

```scala
enum WorkTask:
  case Control(home: Path)
  case Chat(folder: Path, asks: Boolean, shell: String, project: Vector[ProjectFiles.Part], goal: Option[Goal])

final case class Goal(text: String, rule: GoalRule)
enum GoalRule:
  case Plain, Loop, EachTurn, NotNow, AfterLoop
```

`WorkTask.render` gives the labels `folder`, `approval`, `shell`, `project` (with one label for each file, for
example `AGENTS.md`), `goal`, `goal/text` and `goal/rule`, and for the controller `home`, `approval` and `commands`.
`ProjectFiles.render` labels the block of each file. An empty part leaves no label and no blank line.

The task of a program call (`Harness.task`), the API reference, the status and the memory view are still plain texts.
Each one can get its own type later, in the same way (7, C7).

### 4.2 One render

`HarnessEffects` takes the task as a function from the journal to a `Doc`, not to a `String`. The text of the policy
input is the layout of that `Doc`. A program call gives `Doc.text` of its task, with no label. A work session gives
`WorkTask.render` of `WorkRuntime.taskParts`. `WorkTaskLaws` keeps the builders of the text before the parts, and it
checks that the text is the same for each of 1,024 combinations of the inputs (P1).

Since round 5 of PROMPT_FORMS.md (7.8, step 2), the function gives a typed task, a `ProgramTask` or a `WorkTask`. The
view of the policy signature gives its `Doc`, for the request and for the record (4.3).

### 4.3 The record of the parts

A new entry of the journal holds the recorded fields of a policy call:

```scala
final case class PromptPart(start: Int, end: Int, path: Vector[String])
final case class PromptField(name: String, text: String, parts: Vector[PromptPart])

case PromptRecorded(fields: Vector[PromptField])
```

- `text` is the text of the field as the policy input has it, and each part is a span of the `Doc` of the field: a
  range of `text` and its labels. The types are in the kernel, so the journal does not depend on `Doc`.
- The first version records one field: `task`. A field with no parts, for example the task of a program call, is
  recorded too, so the inspector can check each call. Since round 5 of PROMPT_FORMS.md (7.8), the record holds each
  formed field of the policy input: `task` and `apiReference`, each with its labeled parts.
- `HarnessEffects` commits the entry at the first policy call of each activation, and again before a call whose
  recorded fields differ from the last record of the activation. It comes in the step, after the `StepStarted`, with
  the `DerivedRead` entries, and before the `Acted`. The grammar of a step becomes
  `Step ::= StepStarted (DerivedRead | PromptRecorded)* [ Acted [ Cell ] ]`. Since the live check of 2026-12-09 a
  step can also hold an `Overflowed` in that place (CODE_HARNESS_CONTEXT.md, 8.1, rule 8).
- The fold of the state ignores the entry, as it ignores `DerivedRead` (P4).
- The mask of the journal (5.6) can change the length of the text, and then the spans would point at the wrong
  characters. So the mask cuts the text at each start and each end of a part, masks each piece, and moves each start
  and each end by the new lengths. A secret value never crosses the edge of a part in practice: the parts are the
  folder line, the shell rules and whole files. When the pieces do not give the mask of the whole text, the entry
  keeps the mask of the whole text and no part (P9).
- The size: the files of the project have at most 8,000 characters each (`ProjectFiles.MaxChars`), and the entry comes
  one time for each change. The exchange file already holds the whole body at each request.
- The memory view changes at each turn, and it can have 109,000 characters. It is not recorded (7, C2). A
  `DerivedRead` already names the build that the turn read.

### 4.4 A fixed place for the fixed fields

`PolicyAdapter.format` changes. It does not cut text from the formatted prompt. It formats the prompt with no fixed
field, and it then adds the fixed fields:

1. Remove `task`, `apiReference` and `memory` from the inputs of the invocation.
2. Call `delegate.format` with that invocation. The layout stays whole, so the system message still lists each field.
3. Add `FixedHeader` and the marker text of the fields of the session that are not empty (`task` and `apiReference`,
   `PolicyAdapter.SessionFields`, with `formatUserMessageContent`) to the end of the system message.
4. Add the marker text of the memory, when it is not empty, and an empty line to the start of the first user message
   (since 2026-12-09). At the first step of a turn, that message is the last message. At a later step, it is the
   first step of the history.

Step 4 assumes that the first user message is the request of the turn. The chat adapter puts the demos before the
history, so a demo would get the memory (the review of 2026-12-09, finding 14). No code gives the policy demos, but
an optimizer can give a leaf demos. So before step 1, an invocation with demos gets a `ConfigurationError` that names
the count of the demos, and no request goes out (`PolicyAdapter.demosRefused`).

The memory changes at each turn, so it does not go to the system message. The OpenAI endpoint of the live sessions
de4b77a3 and 0bac937d reused only a system message that it saw before. 144 of 144 requests with a new system message
had no cached token, also when the first 93.7 to 99.6 percent of the bytes were the same as in the request before. A
request with the same system message got the size of that system message from the cache, and no more, also after 19
messages that were the same. So with the memory at the end of the system message, the first step of each turn had no
cached token. Now the system message stays the same in a session. An estimate on the two sessions gives 2.1 and 1.13
times the cached tokens. DeepSeek reuses each start that it saw before, so it gets the same start as before: the
system message, the memory, and the steps of the turn.

A live check on 2026-12-09 (gpt-6.1-terra, the replay of session 3e49e531 with three turns, the prefix summary and
the memory tree): the first step of the second and of the third turn got 8,180 cached tokens, and 0 before the change.
A later step gets less than before, because the memory is no longer a part of the system message: 8,180 and not 9,185.
Each run got 32,720 cached tokens in all, and 18,370 and 17,938 before the change. Both answers were right.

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

- The prompt item of a policy call (`PromptMark`) gets the last `PromptRecorded` of the journal at or before the call
  (`SessionFile.lastOfKind`), as it gets the last `Activated`.
- The `Task` tab opens on a new view, `Parts`: one row for each part, in the order of the text, with its labels, its
  size, and its text behind a click. A nested part, for example a file of the project, is under its part. The
  `Markdown` and `Raw` views stay.
- A check: the tab compares the recorded text with the task in the request. When they are equal, a note names the
  record. When they differ, a warning says so. A difference shows a bug in the record or in the adapter.
- The `Changes` tab names the parts of the task that changed, when the two calls have a record. For example: "The
  parts that changed: goal / rule". The line diff stays under it.
- The Entries view has a line for each `PromptRecorded`, with the fields, the count of their parts and their sizes.
  The chat and the trajectory show no row for it, as for `DerivedRead`.
- A journal from before the record has no `PromptRecorded`. Its `Task` tab stays as before, with a note that the
  journal has no record of the parts (7, C3).

## 5. The laws

The numbers are for this proposal. They get final numbers when the work is built.

| Law | Statement |
|---|---|
| P1 | For each kind of task, the text of `WorkTask.render` is the text of the builders before the parts. Built: `WorkTaskLaws`. |
| P2 | The render is pure: two calls with equal parts give equal text. |
| P3 | `PromptRecorded` has a round trip through the codec of the journal. |
| P4 | A journal with and without `PromptRecorded` entries folds to the same state. The entry is valid only during a policy call. |
| P5 | An activation records the fields at its first policy call, and again only when they change. |
| P6 | Each policy request has the fields of the session that are not empty at the end of the system message, after `FixedHeader`, and a memory that is not empty at the start of the first user message. No other place has the marker of a fixed field. Since 2026-12-09. |
| P7 | The memory changes only the start of the first user message: the system message and each other message are the same as in the request with no memory. Since 2026-12-09. From 2026-11-29 to 2026-12-08, P7 was: for each request where `moved` matched, the new adapter gives the same messages. |
| P8 | The recorded text of the task is the text of the field `task` in the request. The inspector shows a warning for a difference. |
| P9 | The mask of a `PromptRecorded` masks the text and each part, and each part still covers the same piece of the text. A secret that crosses the edge of a part gives the mask of the whole text and no part. |

## 6. The order of the work

1. **The parts and the render.** Done on 2026-11-29 (0a853998), for the task of a work session.
2. **The record.** Done on 2026-11-29: `PromptRecorded`, its commit in `HarnessEffects`, its mask, and P4, P5 and P9
   (`DecideLaws`, `HarnessLaws`, `SecretLaws`, `WorkLaws`). P3 is the codec of the journal, which each entry has.
3. **The inspector.** Done on 2026-11-29: the `Parts` view, the check, the changed parts and the line of the Entries
   view, with P8 (law L36 of OBSERVABILITY.md, `PromptLaws`).
4. **The adapter.** Done on 2026-11-29: `PolicyAdapter.format` and `withFixed` (4.4), with P6 and P7. `moved` is
   gone. On 2026-12-09 the memory went to the start of the first user message, and P6 and P7 got new statements.
5. **A live run.** Check the record of a real session in the inspector, and the share of the prompt tokens that the
   endpoint reuses from its cache. The record is checked on 2026-11-30 (PROMPT_FORMS.md, 7.8, step 4): the inspector
   shows the parts of the task and of the API reference, and each request has the recorded texts. The cache share is
   measured on 2026-11-30 with the DeepSeek API: after the first request of a session, 87.7% of the prompt tokens came
   from the cache, also at the first step of a new turn (PROMPT_FORMS.md, 7.8, step 4). On 2026-11-12, a request
   reused 256 of 3,245 tokens.

Steps 2 and 3 go together. Step 4 does not depend on them.

## 7. The choices

| Choice | The question | The proposal |
|---|---|---|
| C1 | Where does the record go: an entry of the journal, or a file next to the exchange file? | The journal. The inspector reads it already, it has the mask, and `DerivedRead` is an entry that the fold ignores too. |
| C2 | Does the record hold the view of the memory? | Not in the first version. Later, record the keys of the lines of the view, not their text. |
| C3 | Do the text parsers of the inspector stay for old sessions? | Yes, for a session with no record. The record covers the task and, since round 5 (PROMPT_FORMS.md, 7.8, step 3), the API reference: the calls come from its labeled parts. The parse of the instructions stays in each case, and the parse of the reference stays for a journal with no record of it. |
| C4 | Does the record hold the typed parts (`WorkTask` as JSON) or the text with its spans? | The text with its spans. The kernel does not depend on the types of the host, the mask works on texts, and the inspector shows texts. The typed parts can come later if a view needs a value that the text does not show. |
| C5 | Does dspy4s get a text form for a typed field? | Built: PROMPT_FORMS.md, 7.2 to 7.7 (round 4, parts 1 to 3). Round 5 (PROMPT_FORMS.md, 7.8, accepted on 2026-11-29) puts the task of the policy on the boundary. |
| C6 | Does the task become more input fields, for example `rules` and `project`? | Later, with a live check. It changes the text that the model reads. |
| C7 | Which field gets parts next? | Done: the program task, with the task of a work session (PROMPT_FORMS.md, 7.8, step 2), and the API reference with its calls (step 3). Later: the status. |
