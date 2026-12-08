# Code harness memory retrieval

Research draft, 2026-12-05.

An agent can need an exact detail long after the turn that recorded it. This study asks how dspy4s can find
that detail in the current session or in an earlier one. The compaction study asks what the harness puts in
the model's context at each step. The two meet when compaction removes a detail from the prompt and the agent
must find it again.
[Compaction study](CODE_HARNESS_CONTEXT.md#7-questions-for-the-redesign)

## Search over event logs

Arjun Kumar's Hatchery post reports tests in which agents used full-text search and read-only SQL on original
event logs. This approach led the reported BEAM comparisons at history sizes up to 10 million tokens. On
LongMemEval V2, the highest reported score came from another agent that searched original transcripts. In a
separate database task, a wiki built between sessions helped some smaller models and gave little or no gain on
the strongest models tested.
[The bitter lesson for agent memory, 2026-12-02](https://hatchery.build/blog/the-bitter-lesson-for-agent-memory)

Hatchery proposes using the event log as the source of truth and using summaries or search results to direct
the agent to the original entries. The benchmark results support testing direct search in dspy4s. The proposed
combination of summaries and search still needs evaluation on dspy4s sessions.
[Hatchery discussion](https://hatchery.build/blog/the-bitter-lesson-for-agent-memory#discussion)

## What dspy4s can recover today

The memory tree derives its view from the session journal. `zoom(ref)` returns the text of a recorded message
at a leaf or the references and summaries of the two branches below a parent. The controller can also call
`zoom(session, ref)` on a specific session. Each call starts with a reference.
[MemoryTree.scala](../../modules/harness/src/main/scala/dspy4s/harness/MemoryTree.scala) · [HostSessions.scala](../../modules/harness-host/src/main/scala/dspy4s/harness/host/HostSessions.scala)

In session `3e49e531`, the next turn received a single summary line for a list of 104 model names. Can the
agent find the original list from only the topic and the summary?
[Session example](CODE_HARNESS_CONTEXT.md#6-dspy4s-now)

## Result with zoom alone

On 2026-12-05, `openai/gpt-6.1-terra` with low reasoning effort returned **5 of 5 model IDs in the correct
order**. It found the saved summary for the list, called `zoom("0.6")` once, and returned
`["tts-1", "tts-1-1106", "tts-1-hd", "tts-1-hd-1106", "whisper-1"]`. The turn took 5.58 seconds.
The endpoint reported 16,171 input tokens and 100 output tokens across two policy calls.

This run replayed the original list from session `3e49e531` using the local CLI at `e931084c` with working-tree
provider changes. An isolated copy held the journal through entry 53 and its saved memory through build 5.
The copy used an empty workspace, and the replay disabled new summary calls. The first policy request
contained the saved summary with reference `0.6`. All five exact IDs first appeared in the next policy request, after the call to `zoom`. The journal
records that call at entry 61, its output at entry 63, and the exact answer at entry 66. Entry 49 of the
original journal contains the 104 names used for scoring.

To repeat the run, put the journal prefix and saved memory in a separate harness root. Open the copy with
`scripts/dspy4s-harness --root "$replay_root" --session 3e49e531 --script --no-memory-calls` and send this line.

> In the first model catalog listing in this session, what were the last five model IDs, in the order shown?
> Return only a JSON array of five strings. Use zoom(ref) as your only tool to recover details from earlier turns.

The question named the tool. The model found the reference from the saved summary. This is one measured
replay. The proposed comparison below covers more cases and adds journal search.

## Proposed controlled comparison

1. Create a session with a list of 104 fixed model names. Add later turns with similar lists. After the memory
   tree summarizes the original list, ask for the last five names in the first list, in order. Use the saved
   list to score the answer.
2. Compare the current memory tree and `zoom` with the same view plus read-only full-text journal search. In
   the search version, return a short excerpt and a reference to the original message. Use the same journal,
   question, model, and budget in both runs.
3. Record exact answer accuracy, the reference used, the number of retrieval calls, tokens, and response time.
   Repeat with the original list in an earlier session. Use a topic or date as the clue and measure whether
   the agent finds the correct session and message.

## Search in dspy4s

Step 4 of the compaction plan built `search(query)` on 2026-12-08: a search of the memory log of the own session.
In the `Window` strategy, with no reference in the prompt, 3 of 5 runs called it and each of them gave the right
answer. The other runs did not search.
With a note that names the references of the left-out cells, 4 of 5 `Window` runs searched. In `PrefixSummary`, with a
summary that named no reference, 5 of 5 runs searched and gave the right answer.
[Compaction study, 8.4](CODE_HARNESS_CONTEXT.md#84-the-order-of-work)
