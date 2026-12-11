# Memory

At each step, the policy call gets a projection of the journal. The projection holds the status, the output of the
last cell, the earlier steps of the turn, and the earlier turns. The context strategy of the session makes it. The budget of a
projection is 40,000 characters (`HarnessLimits.budget`). The memory tree puts two parts on top of the budget: the
tail, which is the newest turns in full, and its view of summary lines, in at most 100,000 more characters
(`HarnessLimits.viewChars`). The budget counts characters, because the harness has no tokenizer.

This page tells how the memory tree keeps the earlier turns of a long session. It also tells how a cell reads a full
text with `zoom`, and what the summary calls cost.

## The strategies

| Strategy | Sessions | The earlier turns in the projection |
|---|---|---|
| Window | a program call (by default), a child of `rlm`, and a session whose configuration has the strategy `Window` | in a work session, the newest turns in full (the tail). Before them, one short message for each older turn, with its messages and its reply. The newest messages that fit the budget stay, but the steps of the open turn that heard a message come first, so a long turn keeps its question. `search(words)` finds a message that is not there any more. |
| Prefix summary | each new work session of the terminal client (by default) | the newest turns in full (the tail). Before them, one summary of the older turns. A background builder writes the summary, so a turn never waits for it. Until the summary is ready, a note gives the references of the turns that it will cover. `zoom("0.i")` gives the full text of a message. |
| Memory tree | the controller, and a session whose configuration has the strategy `MemoryTree` | the newest turns in full (the tail). Before them, a view of summary lines, oldest first. `zoom(ref)` gives the full text of a part. |

Each strategy cuts a long output, text or code with no model call. It adds a note with the number of characters
that the cut removed. The open turn is the same in both: the steps of the turn that fit the budget.

At each step of a chat, the model gets your request and any later messages you sent in that turn in the
`userRequest` field. The latest cell output and messages from other sources go in `observation`.
Both fields count toward the context budget. If your messages exceed their share, the field keeps the start and end
and marks the cut. A new turn starts with its own request.

The strategy is a field of the configuration of the session, so a session keeps it when it opens again. The settings of
the client give the strategy of a new work session: the inspector page `/config`, tab Modes and limits, changes it. A session that
the controller starts with `start(goal, scope, strategy)` gets the strategy of that call (see
[Sessions and the controller](sessions.md)).

To give one new session another strategy, start the client with `--strategy NAME`. To change the strategy of a session
that is open, type `/strategy NAME`. The names are `Window`, `PrefixSummary` and `MemoryTree`. The change is the
journal entry `StrategyChanged`, and the next step uses the new strategy, also in the middle of a turn. Each strategy
makes its data from the same journal, so a change loses no text. `/strategy` with no name shows the strategy of the
session and what each strategy keeps.

```text
› /strategy MemoryTree
  → The context strategy of the session is now MemoryTree. The next step uses it.
``` `StrategyName.PrefixSummary` keeps the same tail, and puts one summary
of the older turns in the field memory in place of the lines. The limit of the tail can change, for example after a
change of the model. Then the summary keeps the turns that it holds, and the next summaries add the turns after them.
The session file keeps each summary, so a reopen makes no summary again. When a summary call fails 3 times for the
same turns in one run of the session, those turns leave with no summary, and the field memory names their messages. A
reopen tries them again, so you can fix the model or its options first.

## The tail

The tail is the newest turns that ended. The policy call gets them in full, in the history, before the steps of the
open turn. So the turn after a long output sees all of that output, with no `zoom` call and no summary call.

- A turn of the tail has the same messages that it had while it was open: one message for each step, with the
  messages that the step heard, the output of the cell before it, and its text and code. A turn that ended with no
  reply has one more message, with the report of its outcome.
- Each field of a message has about 5,000 characters, an eighth of the budget. A longer text is cut, with a note. A
  long output keeps its start and its end, and the messages that the step heard after the cell stay apart from it.
- A turn that ends adds its messages at the end of the history. No earlier message changes, so the provider keeps its
  prompt cache.

The tail has a limit in characters. The harness makes it from a limit in tokens:

| Part | Default |
|---|---|
| The tokens of a request (`HarnessLimits.contextTokens`) | 100,000 |
| The characters of these tokens, at 4 characters for each token | 400,000 |
| Minus the open turn (`HarnessLimits.budget`) | 40,000 |
| Minus the room of the field memory: the view of the memory tree (100,117), the summary of the prefix summary (14,091), or none for the window | 100,117 |
| Minus the fixed parts: the instructions, the task and the API reference | 56,000 |
| The limit of the tail of the memory tree | 203,883 |

The limit of the tail is 289,909 characters for the prefix summary, and 304,000 for the window. A new work session
counts 4 characters for each token at its first turn. After the first turn with a usage, it takes the characters for
each prompt token of its last policy call, from 1 to 4. After that, it takes a new value only when the value differs
by more than 10 %. The characters are the text of each message of the request, because the provider counts each
message. A program call and a child count 3 characters for each token, because they make no call again after a refusal.

The session file keeps the value of each model. So a reopened session starts from it, and a change of the model uses
the value of the new model. When the provider refuses a request as too long, the step makes its call again one time
with a smaller tail. The call again goes out only when its request is smaller. Else the step ends with the error of
the provider, and the error says that the harness made no call again. A rate limit is not a refusal of this kind.

The numbers of the error give the context window of the model. With the size of the refused request, they also give
its characters for each token. An error with no numbers halves the tokens of the tail. The session keeps this for the
model too, so the next turns do not get the old tail. The journal records each refusal, and the terminal prints one
line for it. The line gives the numbers of the error, what the tail uses now, and what the step did.

- When the tail and a new turn take more than the limit, the oldest turns leave the tail. They leave until the tail
  takes at most half of its limit. Then these turns are parts of the view, as summary lines.
- So the tail changes its start seldom, and the view stays the same between two changes.
- The newest turn stays in the tail when it fits the limit alone.
- A model with a small context window gets a smaller limit: its window minus 16,384 tokens for a reply, if that is
  less than 100,000 tokens. The window is the `window` of the model entry, else the window of the listed model (see
  [Providers and models](providers.md#the-files)). At the start of a session with the memory tree, a window of 64,913
  tokens or less gives no tail.
- A session with no tail shows each turn that ended only as lines of the view.
- To give a session a smaller tail, start the client with `--context-tokens N`, or set the limit "Request tokens" on
  the inspector page `/config`, tab Modes and limits. A smaller `window` in the model entry also gives a smaller tail.

## What the memory tree keeps

The memory log has one message for each step of the session. The text of each message starts with its speaker:

| Message | Text |
|---|---|
| A message of the person | `The person wrote: ...` |
| A message of the harness, for example the end of a job | `The harness wrote: ...` |
| A cell and its output | `The model ran a cell: ...`, then the text, the code and the output |
| A step whose reply did not follow the field format | `The model wrote a failed step: ...`, then the parse error and the start of the reply |
| The end of a turn | `The model replied: ...` |

A turn that ends in another way gives the text of its report. The control entries of the journal give no message.

The memory tree builds a binary tree of lines over the log:

- **Level 0.** One line for each message. A message of 512 bytes or less is its own line, with no model call. For a
  longer message, the leaf `compress` writes one summary line. It gets the first 16,000 characters of the message
  (`MemoryTree.MaxSource`), and its instructions ask for one line of at most 400 characters.
- **Level 1 and higher.** The part `level.index` covers the messages from `index * 2^level` up to
  `(index + 1) * 2^level - 1`. The leaf `merge` writes its line from the lines of its two halves. For example, `1.0`
  covers the messages 0 and 1, and `2.1` covers the messages 4 to 7.
- **The size of a line.** A line has at most 512 bytes of UTF-8 (`MemoryLine.MaxBytes`). When a reply of `compress`
  or `merge` is longer, the leaf `shorten` gets that reply and writes a shorter line. When the reply of `shorten` is
  also too long, the harness cuts it at the end of a character.

On this page, a call of `compress`, `merge` or `shorten` is a summary call. The memory tree builds only the parts that
the view needs: each part of the view, and each part under it. The view covers the turns before the tail, so a
message of more than 512 bytes gets its `compress` line when its turn leaves the tail. In a session with no tail, the
view covers all the messages, and each such message gets its line at once. A view that holds each message as a part of
level 0 needs no `merge` call.

The lines go to the table `memory` of the session file `<root>/sessions/<id>.db`. The key of a line holds a SHA-256 of
the texts under the part, so a line never goes to other messages. When a session opens again, the memory tree reads
its lines, and it makes no new summary call for them.

## The view

The view is a list of parts that cover the messages of the turns before the tail, oldest first. In a session with no
tail, it covers the messages up to the reply of the last turn. The policy call gets it in the input field `memory`.
For example, the view of one short turn has three parts of level 0:

````text
The memory of the older turns of this session, oldest first. Each line is [ref] summary. Read a part with zoom(ref).
[0.0] The person wrote: How many lines does README.md have?
[0.1] The model ran a cell: I count the lines. ```scala println(read("README.md").linesIterator.size) ``` 42
[0.2] The model replied: README.md has 42 lines.
````

- The view counts at most 100,000 characters (`HarnessLimits.viewChars`). A message of 512 bytes or less counts its
  characters, and each other part counts 512, each with its reference and its newline. The count reads only the
  messages, so a summary never changes the view. A session of about 150 short messages keeps each message as its own
  part of level 0.
- A new message can give the view more than 100,000 characters. Then the view puts the part of the next level in place
  of its two halves, the oldest pair first. It continues until its lines take 50,000 characters or fewer.
- The view gets its own room on top of the budget: the header, its newline and the 100,000 characters, which is
  100,117 characters in all. The harness never cuts the view. The open turn gets the whole budget of 40,000.
- The view stays the same during a turn. A session has no view while each of its turns is in the tail.
- Each line break in a summary line becomes a space, so each part is one line of the text.

## Read a part with zoom

A cell reads the full text of a part with this function of the guest API:

```text
def zoom(ref: String)(using t: Turn): String
```

`zoom` needs no capability. Each mode binds `Turn`, so a cell can call `zoom` in each mode.

- A reference of level 0, for example `0.3`, gives the whole text of that message, with its speaker. It also reads
  a message of a turn of the tail, which has no line in the view.
- A reference of a higher level, for example `2.1`, gives the lines of its two halves. Each line has its reference:
  `[1.2] ...` and `[1.3] ...` on two lines.
- A part that the memory does not have gives an error that names the parts of the view and the range `0.0` to `0.n`
  of the messages. Each of them zooms, so the model can zoom a part of the view and then zoom a half of it.
- A text of another form gives the error `x is not a reference of the memory. A reference is level.index, for example
  3.5.`
- In a session with the window, `zoom` gives the error `this session has no memory tree, so zoom has nothing to read`.

An error comes into the cell as an exception, so the cell fails with the text of the error. The output of the cell
also has the trace of the exception. The trace keeps the first frame of the harness, which shows where the host threw.
One line such as `... 9 frames of the guest API call` replaces the other frames of the call.

A typical cell reads the message under a short line:

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/memory.scala:zoom-a-message"
```

A cell can also go down the tree, and then search the whole text of a message:

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/memory.scala:zoom-down"
```

In the terminal client, each `zoom` call of a cell has a line such as `zoom 0.0`, and the summary of the cell says
`Read the memory`. A zoom of the controller into another session also names that session, for example `zoom s-1: 0.0`.

## Find a message with search

`search(words)` gives the messages of this session that hold each of the words, in any case, newest first: at most
10, each as its reference `0.i` and a short excerpt. `zoom("0.i")` then gives the whole message. The search reads the
journal, so it works with each strategy, and it finds a detail that no summary line names.

The controller uses `search(session, words)` for another session. Its text then names the calls for that session,
for example `zoom(SessionRef("s-1"), "0.i")`. In a cell of the controller, `zoom("0.i")` reads the memory of the
controller.

## When the summary calls run

- A builder makes the summary calls in the background, on a thread of the session. It starts with the first turn of
  an open, and it builds after each new entry of the journal. A turn never waits for it.
- The builder makes the lines of a turn when that turn leaves the tail. A session whose turns are all in the tail
  makes no summary call.
- At the first step of each turn, the memory tree adds the new messages of the journal to its log, and it reads the
  lines that the builder stored. A part with no stored line yet gets the start of its text as a stand-in line. The
  later steps of the turn use the same memory, so a line that the builder stores during a turn comes to the view in
  the next turn.
- The journal records the build number of the lines that the first step read, in a `DerivedRead` entry. The inspector
  shows it as a part of the step.
- A summary call starts only when no policy call of the session waits for its reply, because both go to the same
  endpoint. A summary call that runs goes on to its end.
- The summary calls of one round do not need each other, so they run at the same time, at most 4
  (`HarnessLimits.batch`). The rounds run one after the other.
- While the summary calls run, the footer and the status line show a label, for example
  `the memory: 2 of 5 summaries`, also between turns.
- Each turn has a budget of 64 summary calls (`HarnessLimits.summaryCalls`), apart from the 200 model calls of the
  turn (`HarnessLimits.modelCalls`). After the budget, the builder waits for the next turn. The store does not keep a
  stand-in, so the builder makes the part again in a later turn.
- A failed summary call gives the start of its text as the line, and the store keeps that line. So one bad message
  does not stop the session.
- A stop of a turn does not stop the builder. The close of the session stops it and cuts its calls, and the store
  keeps the lines that ended.
- A cell that calls `zoom` reads the newest lines of the builder.

Each summary call is a model call, but no step waits for it. The time depends on the endpoint, the model, and the
options of the summary requests. To measure the cost, run the same task with and without `--no-memory-calls`. In a
script (`--script`), put a line `/wait 5` between the messages. It waits for the end of the turn, then 5 s, as a person
does. Without it, the next turn starts at once, and its view can show stand-ins.

## Turn off the summary calls

```bash
dspy4s-harness --no-memory-calls
```

- The memory tree makes no summary call. A message of more than 512 bytes shows its first 512 bytes in
  the view. A part above level 0 shows the start of the lines of its two halves.
- The prefix summary makes no summary call. Each turn that leaves the tail leaves with no summary, and the field memory
  names its messages, so the model reads them with `zoom`.
- The flag does not change the tail: the newest turns stay in full.
- `zoom` still gives the whole text of a message. So the model must use `zoom` to read a fact after byte 512.
- The store does not keep these lines. A later run without the flag builds the summaries.
- The flag applies to each session of the host: a new session, a session that opens again with `--session`, and the
  controller.
- `--inspect` does not take the flag.

## The options of the summary requests

The field `summaryOptions` of the model entry holds a JSON object. Each summary request sends it as the option bag of
the provider. The summaries use the model of the session, so a change with `/model` also changes the summary requests.
[Providers and models](providers.md#the-files) tells more.

| `summaryOptions` | `nativeReasoning` | The options of each summary request |
|---|---|---|
| not set | `true` | `{"reasoning_effort": "none"}` |
| not set | `false` or not set | no option |
| `{}` | any value | no option |
| another JSON object | any value | that object |

A provider file with a `summaryOptions` that is not a JSON object is not right, and the client prints its problem.

A summary line needs no reasoning. Set the options that turn off the reasoning on your endpoint. For example, a model
on vLLM that reasons can take this entry:

```json
"my-model": { "enabled": true, "summaryOptions": { "chat_template_kwargs": { "enable_thinking": false } } }
```

The first start imports `DSPY_SUMMARY_OPTIONS` of a `.env` file into `summaryOptions`.

`/reasoning` changes only the policy calls. It does not change the summary requests.

## The memory part of the footer

```text
  ~/code/shop · work mode · my-model · reasoning low · context 18k of 1M (2%) · memory 13k of 270k chars
```

- `memory 13k of 270k chars` gives the size of the last projection that a policy call got, and its largest size, in
  characters: the budget of 40,000, the room of the view and the limit of the tail. The projection holds the status,
  the last output, the steps of the open turn, the tail, and the view. A session with no tail shows `of 140k chars`.
- The instructions, the task and the API reference are not in the count. So this part does not tell how full the
  context of the model is. The `context` part tells that.
- The client shows whole thousands, for example `13k`.
- After a session opens again, the footer has no memory part until the first step.
- In a narrow terminal, the folder gets shorter first. Then the memory part goes.

## Try it

1. Start a session with `dspy4s-harness` in a test folder. Paste this message on one line, and press Enter:

    ```text
    Notes for the shop service. The service has three parts: the web front end, the cart API and the payment worker. The front end is a single page app that talks to the cart API over HTTP. The cart API keeps the carts in Postgres and sends the paid orders to a queue. The payment worker reads the queue, calls the payment provider and writes the result back to the cart API. Each part has its own folder, its own build file and its own tests. The team runs the tests in CI for each pull request, and a release needs two approvals. The logs go to the shared log server, and each part writes one JSON line for each request. The staging port of the cart API is 9917. Reply only with OK.
    ```

    The memory message has 698 bytes, and the port starts at byte 673. Then type
    `What is the staging port of the cart API?`. You must see a reply with `9917`, with no cell. The first turn is in
    the tail, so the second turn has the whole note. The footer shows no summaries, and its memory part ends with
    `of 270k chars`.

2. Type `/quit`. Run `dspy4s-harness --inspect`, and open the session (see [The inspector](inspector.md)). It has only
   exchange rows of `policy`. The request of the second turn has the note and the first reply as messages before the
   question.

3. Give your model a small window, so its sessions have no tail: put `"window": 70000` in its model entry (see
   [Providers and models](providers.md#the-files)). Start a new session, and send the same two messages. You must see
   a reply with `9917`. After the first reply, the footer can show `the memory: 0 of 1 summaries` while the builder
   makes the line of the long message. The memory part of the footer ends with `of 140k chars`.

4. Type `/quit`. Start a new session with `dspy4s-harness --no-memory-calls`, and send the same two messages. Now the
   line `[0.0]` of the view stops before the port. You must see a cell with the call line `zoom 0.0`, and then a
   reply with `9917`.

5. Run `dspy4s-harness --inspect`, and open the last two sessions. The session of step 3 has an exchange row of
   `compress`, and of `shorten` for a reply that was too long. It has no row of `merge`, because its view needs no
   merge. The session of step 4 has only exchange rows of `policy`.

6. Remove the `window` field from the model entry, or put the real window there.

Next: [The inspector](inspector.md).
