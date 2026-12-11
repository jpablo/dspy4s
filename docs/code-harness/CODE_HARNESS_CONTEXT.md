# Code harness: context management in eight harnesses

Status: research, 2026-12-03, with a recommendation of 2026-12-05. This document answers aspect 2 of
[CODE_HARNESS_DESIGN_SPACE.md](CODE_HARNESS_DESIGN_SPACE.md), "Context engineering": what the model sees at each step,
and at what cost. It adds opencode and Claude Code to the harnesses of [CODE_HARNESS.md](CODE_HARNESS.md), section 2.
It also describes what dspy4s does now. Section 7 lists the questions for the redesign. Section 8 gives the
recommended strategy, its acceptance test, and the order of work. Steps 1 to 4 of that order are built (8.4).

The request came after the review of the live session 3e49e531. In that session, a work session of the person lost
the names of a model list after one turn, because the memory tree shows a long message as one line of at most 512
bytes. The design said that the memory tree is for the controller, and that each work session has a context strategy
of its own ([CODE_HARNESS.md](CODE_HARNESS.md), 7.1 and 7.2; [CODE_HARNESS_DESIGN.md](CODE_HARNESS_DESIGN.md), 7). The
code gives the memory tree to each work session (section 6).

## 1. The sources

Each harness was read from its source, with no build and no run. Claude Code is closed source, so its facts come
from its documentation and its changelog. A fact in this document has a reference to the source, a path and a line
in the repository of that harness, or a page of the documentation.

| Harness | Source | Version |
|---|---|---|
| atc | `~/GitHub/atc`, `app/src/atc/` | 85906d2, 2026-10-17 |
| pi | `~/GitHub/pi-mono`, `packages/coding-agent/src/core/` (CA) and `packages/ai/src/` (AI) | 2ec55d808, 2026-10-19 |
| uniichat | `~/GitHub/uniichat` | 0500bf6, 2026-10-19 |
| deepseek-harness | `~/GitHub/deepseek-harness/packages/` | ce7073d5125, 2026-10-30 |
| Codex | `~/GitHub/codex/codex-rs/` | 970111f6cb, 2026-10-23 |
| tacit | `~/GitHub/tacit` | 9b036bcd, 2026-10-15 |
| opencode | `~/GitHub/opencode`, `packages/opencode/src/` (O) and `packages/core/src/` (C) | 57ef3828, 2026-09-07 |
| Claude Code | `code.claude.com/docs/en/`, read 2026-12-03, and `~/GitHub/claude-code/CHANGELOG.md` | docs of 2026-12-03 |

The questions for each harness are the six questions of the design space, and three more:

1. What is the source of truth, and how does the harness make the context of each step from it?
2. When does compaction run, which steps does it take, and which model does it use?
3. Can the model get the detail back after a compaction? How?
4. Which standing instructions go into the context?
5. Which parts of the prompt stay the same from step to step, so that the prompt cache holds?
6. How does the harness count and limit the tokens?
7. Can a user or a session choose or change the strategy?
8. What does the harness do with a large tool output?
9. What context does a subagent get, and what comes back to the parent?

## 2. Summary

- **Each harness keeps the full history on disk.** Only atc writes the compacted history over the old one. The
  others keep an append-only log, and the context is a projection of it.
- **The usual strategy is a prefix summary with a verbatim tail.** pi, opencode, deepseek-harness and atc replace the
  old part of the conversation with one summary, and keep a recent part word for word. The size of the tail is a
  budget in tokens (pi 20,000; opencode 2,000 to 15,000; deepseek-harness 16% of the window minus the reserved output;
  atc 20% of the window). Codex (local) also writes one summary, but it keeps only the messages of the person, newest
  first, up to 20,000 tokens. Claude Code writes one summary, and its documentation does not say what stays word for
  word.
- **Compaction runs only when the context is nearly full.** The trigger is a share of the window or the window minus
  a reserve: 80% (atc), the smaller of 80% and the window minus the output and 65,536 tokens (deepseek-harness), 90%
  (Codex), the window minus 16,384 tokens (pi), the input limit of the model minus at most 20,000 tokens (opencode),
  the window limit (Claude Code). Before the trigger, the model sees the whole conversation.
- **Only uniichat summarizes each long message at once.** It is a chat that never ends, and its summary tree is the
  model of the dspy4s memory tree. uniichat is also the only harness whose model never sees a long old message in
  full: a message of more than 512 bytes shows as a summary line.
- **Cheap steps come before the summary.** deepseek-harness cuts each long tool result with no model call, also the
  newest one, and then measures again. opencode can clear old tool outputs (off by default). All harnesses cut a large
  tool output when it arrives.
- **A large output goes to a file.** pi (bash), opencode, deepseek-harness and Claude Code (MCP) write the full
  output to a file, and give the model the path and a hint to read it with an offset.
- **Few harnesses let the model read the old detail.** uniichat has `zoom`. Codex and deepseek-harness have history
  tools, but only behind a feature flag or an opt-in package. pi gives the path of the session file in a variable. The
  others have nothing.
- **No harness lets a session choose among named strategies.** The strategy is fixed. Users change numbers (the
  trigger, the tail, the prompt of the summary), or install a hook or an extension (pi, opencode, Claude Code).
  Codex picks one of three implementations from the capability of the provider and a feature flag.
- **The prompt cache shapes the design.** pi, Codex, deepseek-harness and opencode v2 add a change of the
  instructions as a new message at the end, so the start of the prompt does not change. A compaction always breaks the
  cache.

## 3. The comparison

### 3.1 The source of truth and the compaction

| Harness | Source of truth | Trigger | Steps before the summary | Summary model | What stays word for word |
|---|---|---|---|---|---|
| atc | A message list in memory, saved to `~/.atc/sessions/<sha>.json` | 80% of the window (`autoCompactThreshold`), and `/compact` | None. Afterwards, a cut of whole exchanges from the front down to 75% of the budget | The current model, a summary of at most 1,000 words | The newest exchanges in 20% of the window, and a JSON note of the task (the first request, 8 recent requests, the goal, the todos) |
| pi | An append-only JSONL tree of entries per session | The window minus 16,384 tokens; also on an overflow error (compact, then retry once); `/compact [focus]` | None | The current model; fixed sections (Goal, Constraints, Progress, Key Decisions, Next Steps, Critical Context); an earlier summary gets updated | The newest 20,000 tokens, never cut at a tool result; lists of the files read and changed |
| uniichat | All messages forever, and a tree of summary nodes | Each new message, in the background | None | A cheap model (`compactor`, default `claude-api:haiku-5.5:high:slow`) | Only the messages of the open call. Each older message shows as a line of at most 512 bytes, so only a short message shows word for word |
| deepseek-harness | An append-only event log; the "surface" is a projection where an event replaces a range and must cite each hidden event | min(80% of the window, window minus output minus 65,536), before each step; on a model switch; on an overflow | A cut of each tool result over 8,192 code points to its head and tail, with no model call; then a new measure | The conversation model, or a separate summary model; 8 fixed sections | A tail of 16% of the window minus the reserved output; a call and its result stay together |
| Codex | Live items in memory; an append-only rollout JSONL; SQLite for metadata | min(configured limit, 90% of the window) before or during a turn; a hard cap at 95%; `/compact` | None | Remote (default for OpenAI): the server returns an opaque, encrypted item. Local: the same model with `compact/prompt.md` | The user messages, newest first, up to 20,000 tokens (local) or 64,000 (remote) |
| tacit | Not applicable: the host agent owns the context | | | | |
| opencode | SQLite rows of messages and parts | The input limit of the model minus a reserve (default min(20,000, max output)), or the window minus the max output for a model with no input limit; the count comes from the usage of the provider; an overflow error; `/compact` | Optional prune of old tool outputs (off by default) | A hidden `compaction` agent, the session model unless set; a fixed Markdown template that merges the earlier summary | A tail of 25% of the usable window, from 2,000 to 15,000 tokens |
| Claude Code | A JSONL transcript per session in `~/.claude/projects/` | At the limit of the window (on a 1M model with `auto`, near 400K); `/compact [instructions]`; also when the session is idle | "Tool-result clearing" is named but not described | Not documented | Not documented. After the summary, it loads again: CLAUDE.md, the memory, the 5 newest changed files, and the bodies of the skills in use |

### 3.2 The detail, the outputs, the choice and the subagents

| Harness | Old detail on disk | The model gets it back | Large tool output | User choice | Subagent context |
|---|---|---|---|---|---|
| atc | No: the compacted history replaces it | No. A note tells the model to ask the person or read the file again | Cut at 40,000 characters: the first 2/3 and the last 1/3 | Numbers only | No subagents. `chat()` is one call with no history |
| pi | Yes, in the session file | Only through bash: `PI_SESSION_FILE` names the file. Nothing tells the model to read it | 2,000 lines or 50 KB. bash keeps the end and writes the full output to a temp file; read gives an offset | Numbers, and extensions that cancel a compaction, give their own summary, or change the messages before each call | Example extension only: a new process with the task and no history; only the last text comes back |
| uniichat | Yes, all of it | Yes: `zoom(id, n)` opens a line into its halves, `zoom(id, 1)` gives the message, `zoom("Name")` the log of an agent. The prompt says to zoom before a guess | Head and tail over 30,000 characters; the full text stays in the log, and read gives pages | The models only; the sizes are constants | The view of the chat and its own full log; the parent gets a message that ends with `zoom("Name")` |
| deepseek-harness | Yes, in the log | Only with the opt-in package `tool-session-query`; the base bundle does not mount it | Over 12,500 tokens (a setting of the base bundle), the full text goes to a file; the model gets the head, the tail, the path and a hint | Numbers, the summary model, a table per model; `CompactionEngine` is a service with one implementation | `spawn` starts empty; `fork` copies the log up to the last turn end; the last text comes back |
| Codex | Yes, in the rollout, with full tool outputs | Only with the feature `token_budget` and its history tools, which call an OpenAI backend | Cut in the middle at about 10,000 tokens; no file | Numbers, the prompt of the summary; three implementations from the provider capability and a flag | The initial prompt, or a fork of the context; the parent gets a `FINAL_ANSWER` message |
| tacit | Not applicable | Not applicable | Cut at 10 MiB; the host cuts more | `--no-session` only | None |
| opencode | Yes, rows stay; a prune only sets a time | No tool found | 2,000 lines or 50 KB; the full output goes to `tool-output/` for 7 days, with a hint to read it or to give the work to the `explore` agent | `compaction.auto`, `prune`, `tail_turns`, `preserve_recent_tokens`, `reserved`; plugin hooks | A new session with the task only; the parent gets the last text |
| Claude Code | The transcript stays on disk (30 days by default) | Not documented | Bash 30,000 characters; a file read 25,000 tokens; MCP 25,000 tokens, and a text over 50,000 characters goes to a file | `DISABLE_AUTO_COMPACT`, `CLAUDE_AUTOCOMPACT_PCT_OVERRIDE`, the window, `PreCompact` and `PostCompact` hooks, `/clear` | Its own prompt, CLAUDE.md, git status and the task, no history (a fork gets the history); the parent gets the last report |

### 3.3 The instructions, the cache and the tokens

| Harness | Standing instructions | Prompt cache | Token count |
|---|---|---|---|
| atc | A system prompt from code with the API source; it tells the model to read AGENTS.md itself | Two Anthropic marks; a cut or a compaction rewrites the first message, so the cut goes to 75% to make cuts rare | (chars + 3) / 4, scaled by a factor from the provider count |
| pi | Named sections in XML tags; AGENTS.md or CLAUDE.md from the root to the cwd; a skill shows its name, description and path | Three Anthropic marks; a later tool or prompt change goes in as a diff at the end; a cache warmer | The provider count, and chars / 4 for the newer messages |
| uniichat | `prompt.txt` and the rules of the config | Marks on the system prompt and on the last full block of 4 view lines; the view changes only at its end, except at a merge | UTF-8 bytes |
| deepseek-harness | Ordered sections; AGENTS.md and CLAUDE.md in a user message (64 KB); a skill catalog with descriptions of 500 characters | Machine paths stay out of the system prompt; a change goes in as a new message; the summary call reuses the prefix of the last request | The provider count, and chars / 4 for the rest |
| Codex | Base instructions; AGENTS.md from the root to the cwd (32 KiB) in a user message; skills in 2% of the window | Each section of the "world state" has a fingerprint, and a change goes in as a diff | The provider count, and 4 bytes per token for the rest |
| opencode | A prompt for each model family, the environment with the date, AGENTS.md or CLAUDE.md, the skills | Anthropic marks on 2 system and 2 last messages; the date and the instruction files can break the cache; v2 freezes the system part | The provider count, and chars / 4 |
| Claude Code | A system prompt that is not published; CLAUDE.md at four levels with imports; the first 200 lines of the memory; skill descriptions, and the body on use | Stable parts first; a compaction, a model switch or an effort change breaks the cache | `/context` and the status line; the method is not documented |

## 4. The strategies, in families

The eight harnesses use five families of strategies. The first family is the common one. The second is a form of
it.

| Family | Harnesses | What the model sees | Cost |
|---|---|---|---|
| Full conversation, then a prefix summary | pi, opencode, Codex (local), deepseek-harness, atc, Claude Code | All of the conversation until the window is nearly full; then one summary and a recent tail (Codex: only the messages of the person) | One summary call at a time; each compaction breaks the cache |
| Replace with a citation | deepseek-harness (its form of the family above) | A surface where each summary or cut names the events that it hides | The same; the log can always rebuild the history |
| A summary on the server | Codex (remote, the default for OpenAI) | An opaque item that only that provider reads | No local control of the summary |
| A fresh window and tools to read the past | Codex (`token_budget`, off by default) | The first context and the kept items; the history tools give the rest | The model must call the tools |
| A tree of summaries with zoom | uniichat, dspy4s | Each old message as one short line, and `zoom` for the full text | A summary call for each long message, in the background |

These techniques do not depend on the family:

- **Cut a large output when it arrives**, and keep the full text in a file with a hint (pi, opencode,
  deepseek-harness, Claude Code).
- **Cut tool outputs before a summary**, with no model call: each long output (deepseek-harness), or the old outputs
  (opencode with `prune`).
- **Keep the messages of the person word for word** after a compaction (Codex), or a note of the task (atc).
- **Keep facts that a summary loses** in a list: the files read and changed (pi), the files to load again (Claude
  Code).
- **Refuse a summary that is not smaller** than its source (atc, deepseek-harness).
- **Update the earlier summary** in place of a new one from the start (pi, opencode, deepseek-harness).
- **Add a change of the instructions at the end** as a diff, so the cached start stays (pi, Codex, deepseek-harness,
  opencode v2).
- **Compact and retry once after an overflow error** (pi, deepseek-harness). opencode compacts after each overflow
  error, with no limit of one retry.

## 5. The harnesses one by one

### 5.1 atc

- atc keeps a list of messages in memory. Before each round, `context.prepare` fits the list, and the fitted list
  replaces the stored list (`agent/Agent.scala:281-283`). So a compaction loses the old detail.
- The trigger is `autoCompactThreshold` (0.8) of the window (`config/Config.scala:238`). After a failed compaction,
  the next try waits until the use grows by a tenth of the window (`agent/Agent.scala:339`).
- The tail is the largest suffix of whole exchanges in `compactKeepRatio` (0.2) of the window
  (`config/Config.scala:241`; `agent/ContextManager.scala:168-177`).
- A JSON note of the task survives each cut and each compaction: the first request, 8 recent requests, the goal, the
  constraints, the done and open items, and up to 50 todos (`agent/Agent.scala:166-180`).
- A summary that is not smaller fails (`agent/Agent.scala:219`).
- A tool output over 40,000 characters keeps its first 2/3 and its last 1/3 (`agent/ToolOutput.scala:70-75`).

### 5.2 pi

- The session is an append-only JSONL tree (`CA/session-manager.ts:57-194`). The context is the path from the leaf to
  the root, with the newest compaction in place of the entries before `firstKeptEntryId`
  (`CA/session-manager.ts:390-416,476-512`). A `context_edit` entry can hide or replace an earlier entry, and the
  file does not change (`CA/session-manager.ts:519-573`).
- The trigger is `contextTokens > contextWindow - reserveTokens`, with `reserveTokens` 16,384 and `keepRecentTokens`
  20,000 (`CA/compaction/compaction.ts:267-270`; `CA/settings-defaults.ts:9-13`).
- The summary input cuts each tool result to 2,000 characters (`CA/compaction/utils.ts:94,120-155`).
- Extensions can cancel a compaction, give their own summary and cut, or change the messages before each call
  (`CA/extensions/types.ts:785-795,885-898,1511-1514`).
- bash writes the full output to `$TMPDIR/<prefix>-<hex>.log` and gives the path (`CA/tools/bash.ts:255,339-352`;
  `CA/tools/output-accumulator.ts:249`; `packages/coding-agent/src/utils/output-files.ts:17-19`).

### 5.3 uniichat

- Node (0, i) is message i, and node (l, i) merges (l-1, 2i) and (l-1, 2i+1) (`Memory.ts:7-9`). A node has at most
  512 bytes (`Memory.ts:142`).
- The builder starts when a message arrives, with at most 64 jobs at a time (`Memory.ts:143,430-443`). A line that is
  too long gets up to 5 tries (`Memory.ts:144`).
- The view takes a new leaf for each message. Over 128,000 bytes, it merges pairs down to half, the oldest detail
  first (`Memory.ts:145-147,837-862,897-960`).
- A message of 512 bytes or less is its own line, word for word. No longer message shows in full, not even the last
  reply (`Tools.ts:150-163`). The prompt tells the model to zoom before it guesses (`prompt.txt:39-42`).

### 5.4 deepseek-harness

- A replace event must cite each event that it hides in `sourceEventSeqs`, or the append fails
  (`core/session/src/surface.ts:361-363`).
- The threshold is `floor(min(window × 0.8, window − reservedOutput − 65536))`
  (`compaction/compaction-basic/src/config.ts:20,75,191-194`).
- Over the threshold, the pruner cuts each tool result over 8,192 code points to a head of 4,096 and a tail of 1,024,
  and the harness measures again before a summary (`compaction/compaction-basic/src/index.ts:344-350`;
  `compaction/compaction-tool-result-pruner/src/config.ts:7-14`).
- The summary call sends the same prefix as the conversation, so the provider can reuse its cache
  (`compaction/compaction-basic/src/summarizer.ts:25-31`).
- A tool result over `maxInlineTokens` goes to a file, with the head, the tail, the path, and "Use read with
  offset/limit, or grep this path" (`spill/spill-policy/src/index.ts:99-127`; `spill/spill-local/src/index.ts:159`).
  The base bundle sets the limit to 12,500 tokens (`bundle/base/cordis.patch.yml:413-416`). With no limit, the
  plugin is off (`spill/spill-policy/src/index.ts:47-51`).

### 5.5 Codex

- The rollout `~/.codex/sessions/YYYY/MM/DD/rollout-<ts>-<thread_id>.jsonl` is append-only, and keeps the full tool
  outputs (`rollout/src/recorder.rs:1780-1782`; `rollout/src/rollout_file_name.rs:67`;
  `core/src/context_manager/history.rs:518`).
- The limit is min(the configured limit, 90% of the window) (`protocol/src/openai_models.rs:534-545`). A compaction
  after the turn is off by default (`config/src/config_toml.rs:189-193`).
- Three implementations: the remote compaction for OpenAI and Azure (`model-provider/src/capabilities.rs:34-41`), the
  local summary (`core/src/compact.rs`), and the fresh window of `token_budget`
  (`core/src/compact_token_budget.rs:16-69`).
- After a compaction, the harness puts the canonical context back before the last message of the person
  (`core/src/compact.rs:646-695`).
- Each section of the world state has a SHA-1 fingerprint. A change adds a diff message
  (`core/src/context/world_state/mod.rs:352-361,497-517`).

### 5.6 tacit

tacit is an MCP server for a host agent. The host owns the context, so most questions do not apply. A REPL session
keeps its values across calls, so the model can keep data in variables and out of the context.

### 5.7 opencode

- `filterCompacted` drops the messages before the last compaction, and gives: the compaction, the summary, the kept
  tail, and the newer messages (`O/session/message-v2.ts:521-572`).
- The tail budget is `preserve_recent_tokens`, else min(15,000, max(2,000, 25% of the usable window))
  (`O/session/compaction.ts:32-33,115-120`).
- The optional prune keeps the newest 40,000 tokens of tool output, skips the last 2 turns, and acts only when it
  frees more than 20,000 tokens. A pruned part shows as "[Old tool result content cleared]"
  (`O/session/compaction.ts:28-31,288-316`; `O/session/message-v2.ts:293-295`). The config `compaction.prune` is
  false by default (`C/v1/config/config.ts:149-168`).
- A tool output over 2,000 lines or 50 KB goes to `tool-output/`, kept for 7 days (`O/tool/truncate.ts:12-15`).

### 5.8 Claude Code

- The transcript of each session is a JSONL file in `~/.claude/projects/<project>/`, kept 30 days by default
  (sessions page).
- Auto-compact runs at the limit of the window. On a 1M model with `auto`, it runs near 400K tokens (model-config
  page). `CLAUDE_AUTOCOMPACT_PCT_OVERRIDE` sets the trigger as a percent (env-vars page).
- After a compaction, the system prompt, the output style, the CLAUDE.md of the project root, the memory, the skill
  descriptions and the plan come back. Up to 5 recently changed files are read again, and a file over 5,000 tokens
  comes back as a path (context-window page).
- `PreCompact` can block a compaction or add instructions to the summary (hooks page).

## 6. dspy4s now

These facts come from the code on `main` at 962e5052 (2026-12-06), after step 1 of 8.4, and from the review of
session 3e49e531.

- **The strategies.** `trait ContextStrategy` (`modules/harness/src/main/scala/dspy4s/harness/Context.scala:83`) has
  two implementations: `Window` and `MemoryTree`. `StrategyName.PrefixSummary` has no code, and a session with it
  fails at the start (`WorkRuntime.strategyOf`).
- **The choice.** Each work session of the person gets the memory tree (`WorkRuntime.config`), and the controller too
  (`Controller.scala:78`). Only `start(goal, scope, strategy)` of the controller and the program API choose a
  strategy. The person cannot choose one.
- **The limits.** A projection has a budget of 40,000 characters (`HarnessLimits.budget`). The view of the memory tree
  has at most 100,000 more (`MemoryTree.DefaultViewChars`). The model sees at most 4,000 characters of a cell output
  (`HarnessLimits.maxObservation`). A request has at most 100,000 tokens (`HarnessLimits.contextTokens`). The harness
  counts characters, and a token counts as 3 characters (`HarnessLimits.CharsPerToken`). Since 2026-12-10 a work
  session starts at 4 (`TokenEstimate.Start`, 8.1, rule 1).
- **The tokens.** The host has the prompt tokens of the last policy call, from the usage of the provider
  (`ContextUse`). It has the window of a model from the provider file or from `GET /models`, when one of them gives it
  ([PROVIDERS.md](PROVIDERS.md)). The memory tree uses the window for the limit of its tail (`HarnessLimits.tail`). No
  strategy uses the prompt tokens. The client shows the two numbers in its footer.
- **A large output.** `Window.cut` keeps the first 4,000 characters of a cell output, and adds a note with the number
  of characters that it removed. The `Observed` entry holds the cut text. So the journal has each text that the model
  saw, and it does not have the rest of a long output. No file holds the full output. A value with a name stays in
  the REPL, and the note tells the model to print a smaller part of it.
- **The memory tree.** The open turn shows in full. The newest turns that ended also show in full (the tail, 8.4).
  When the tail passes its limit, its oldest turns leave it until it takes half of the limit. Each message of a turn
  that left the tail shows as one line of at most 512 bytes (`MemoryLine.MaxBytes`). A longer message gets a `compress` line from the first 16,000 characters
  (`MemoryTree.MaxSource`). `zoom(ref)` gives the full text. A reference of level 0, for example `0.6`, names one
  message, and `zoom` reads that message with no summary line. The text is a value of the cell, so the model sees its
  first 4,000 characters, and prints a longer text in parts. The summary calls run in a background builder.
- **The live runs.** The 50-turn runs of 2026-11-19 to 2026-11-21 compared the memory tree with and without its
  summary calls ([CODE_HARNESS_DESIGN.md](CODE_HARNESS_DESIGN.md#72-the-builder-choice-20), 7.2). The size of the view
  decided the answers, and the summary calls did not. A view that held each message as its own line gave 42 of 42
  points with no summary call. The messages with the facts of that task were short. Session 3e49e531 shows a case
  that the runs did not have: a long message that the next turn needs.
- **The difference from the other harnesses.** Before step 1, dspy4s summarized each long message when its turn
  ended, also when the window had much room. The prefix-summary harnesses show the whole conversation until the
  window is nearly full. In session 3e49e531, the view used less than 4 KB of its 100,000 characters, but the list of
  104 models was already one line. After step 1, a message gets its line only when its turn leaves the tail.
- **The design.** [CODE_HARNESS_DESIGN.md](CODE_HARNESS_DESIGN.md), 7, gives the prefix summary to a work session,
  and the memory tree to the controller and to a long work session. Phase 8 (`beb683a3`, 2026-11-10) built only the
  memory tree, and made it the default of each new work session.

## 7. Questions for the redesign

1. **Which strategy does a work session get by default?** The common answer is the full conversation and a prefix
   summary near the limit of the window. The memory tree stays for the controller.
2. **How does a person or the controller choose?** A flag (`--context window|prefix|tree`), a command (`/context`),
   a field of the session, or a setting of the provider file. Can a session change its strategy later? The log does
   not change, so a new strategy can derive its data from the same journal ([CODE_HARNESS.md](CODE_HARNESS.md), 7.2).
3. **What is the trigger?** A share of the window (80% or 90%), or the window minus a reserve. dspy4s counts
   characters, so it needs a count of tokens: the usage of the provider for the last call, and an estimate for the
   rest, as pi, Codex, opencode and deepseek-harness do.
4. **What stays word for word?** A recent tail by budget, the messages of the person (Codex), a note of the task
   (atc), the files read and changed (pi).
5. **Which cheap steps come first?** A cut of old cell outputs before a summary call (deepseek-harness), and a file
   for a large output with a hint to read it (pi, opencode, deepseek-harness).
6. **How does the model get the detail back?** dspy4s already has `zoom` and the journal. A prefix summary can keep
   `zoom` over the hidden part, as uniichat does, which no prefix-summary harness has.
   The [memory study](CODE_HARNESS_MEMORY.md) looks at how the agent can find the right reference before it calls
   `zoom`.
7. **How does the prompt cache stay?** A compaction always breaks the cache, so it must be rare. A change of the
   instructions goes at the end.
8. **Does the memory tree change for the controller?** For example: show a long message in full while the view has
   room, or say in the line what it leaves out ("the output lists 104 models; zoom 0.6 gives the names").

## 8. Recommended compaction strategy

A work session gets the prefix summary (`StrategyName.PrefixSummary`). The model sees the whole conversation until the
request is nearly full. Then one summary takes the place of the old turns, and the recent turns stay word for word.
This is the common strategy of [section 4](#4-the-strategies-in-families), and
[CODE_HARNESS_DESIGN.md](CODE_HARNESS_DESIGN.md#7-the-context), 7, already gives it to a work session. The journal
stays the source of truth. The rules of 8.1 answer the questions of section 7. Each number is a start value for
tests.

A step adds at most 16,000 characters of cell output (4,000 before the choice of 2026-12-08), so a session comes to
the trigger only after many steps. The
prefix summary makes no summary call before the trigger.

### 8.1 The rules

1. **The budget is in tokens (question 3).** The input budget is the window of the model minus the tokens of its
   reply, and at most a configured limit, as in Codex. The host has the window from the provider file or from
   `GET /models`. For a model with no known window, the configured limit is the budget. The limit is 100,000 tokens
   (the choice of 2026-12-05). The count takes the whole request: the instructions, the API text, the status
   and the history. Before a policy call, the count is an estimate: the characters divided by 4, times a factor from
   the prompt tokens of the last call (`ContextUse`), as in atc. The harness checks the count before each policy
   call, also before the first call after a change of the model. For this strategy, the budget takes the place of
   `HarnessLimits.budget`. The limit of a cell output is 16,000 characters (the choice of 2026-12-08). The estimate is
   built (`TokenEstimate`, 2026-12-08): 3 characters for each token at the start, then the characters for each prompt
   token of the last policy call, from 1 to 4. The value of the last call applies at the first step of a turn, so the
   tail stays the same during a turn. The live check of 2026-12-09 showed that this is not sufficient for a builder.
   The builder built after the end of a turn with the old value, and the next turn pinned a new one. So the tail of
   the turn was not the tail of the builder, and each turn showed "their summary is not ready". Now a work session
   pins at the commit that ends a turn, before its builder wakes. Also, a pin keeps the value when the new one
   differs by at most 10 % (`TokenEstimate.Tolerance`). The calls of one session gave 3.79 to 4.05 characters of the
   body of the HTTP request for each token, and each such change can move the start of the tail. The review of 2026-12-09 (finding 1) found that each
   activation started at 3 again, so a reopen got another tail, no stored summary matched, and the builder made the
   whole chain again. Now the scope of the estimate is the session: one owner (`SessionEstimate`) holds a value for
   each model, and the table `estimate` of the session file (`FileEstimates`) keeps the ratio, the window and the
   part of rule 8 of each model. A reopen starts from these values. A value applies only to its model, so a
   `ModelChanged` gets the value of the new model, or the start value for a model with no value. The commit that
   ends a turn is the only pin, and the pin and an overflow store each value that changed. A row has a version
   (`FileEstimates.Version`).
   A file of an older build has no table, and a row of another version gives no value. Then the model starts at the
   start value.
   A second live check of 2026-12-09 found that the estimate counted only the instructions and the input texts of
   the policy signature, but the provider counts each message of the request. So a request of 40,759 characters of
   body and 10,448 prompt tokens gave 2.26 characters for each token, not about 3.9. Also, `HarnessLimits.tail`
   subtracts the fixed parts (`HarnessLimits.FixedChars`) from the tokens times the ratio, so these parts counted two
   times, and the largest request used only about 38 % of the room of the tail. Now the numerator is the characters
   of the text of each message of the request, and the denominator is the prompt tokens of the same model call: one
   value, `RequestSize`. A measure is the stream sink of each policy call (`RequestMeasure`). It sees the request
   that the provider gets, also with the drafts of a stream, and the last call with a usage gives the record. The
   table has version 2 (`FileEstimates.Version`): a row of version 1 holds the old ratio, so a reopen does not read
   it. A law of the host measures the fixed parts of a policy request for each mode of the client, with no project
   files and with two long ones: 28,270 to 51,742 characters. The value before, 30,000, was too small, so
   `FixedChars` became 54,000. The law fails when a mode passes the constant. On 2026-12-10, `llmQueryImages` and
   `httpDownload` made the Open mode pass it (54,320 characters), so `FixedChars` is 56,000.
   The decision of 2026-12-10 ("Start at 4, learn ratio") changed the start value. A model with no stored value
   starts at 4 characters for each token (`TokenEstimate.Start`). This applies to a new session, a reopen with no
   stored value, and a `ModelChanged` to a model with no value. The live requests of 2026-12-09 had 3.69 to 4.08
   characters for each prompt token. So the start at 3 gave a tail about 25 % too small. A start value that is too
   high can cause an overflow error, and rule 8 repairs it in the same step. The ratio has a kind (`TokenRatio`): the
   start value or a measure. The first record always takes the place of the start value, also when it differs by at
   most 10 %. The tolerance applies only between two measures. The table `estimate` keeps the kind in the column
   `kind`, so its rows have version 3. A row can hold the start value next to a learned window or part. An example is
   an overflow error with no counts before the first record. A table of version 2 has no column `kind`. The
   open makes it again, so the model starts at the start value. A caller with no estimate keeps 3
   (`HarnessLimits.CharsPerToken`, the default of `HarnessLimits.tail`). A program call and a child are such callers
   (`OverflowRule.NoRetry`). They cannot call again after an overflow, so they cannot repair a value that is too
   high. One ratio for each model is wrong for a request that mixes kinds of text. Since 2026-12-10 the harness counts
   each piece of a request from the usage, and the tail is in tokens (8.5). The ratio counts only the text with no
   count.
2. **The trigger and the target (questions 3 and 7).** A compaction starts when the count passes 85% of the budget. It ends
   when the count is at or below 50% of the budget (the choice of 2026-12-05). Between two compactions, the prompt
   changes only at its end, so the prompt cache holds. The standing instructions do not change between two
   compactions. Since 2026-12-09 the memory field, which holds the summary, starts the first user message, so a new
   summary does not change the system message. An endpoint that reuses only a system message that it saw before then
   reuses it at the first step of each turn too ([PROMPT_PARTS.md](PROMPT_PARTS.md), 4.4).
3. **The cut of old cell outputs comes first (question 5).** Each cell output before the last two turns takes a short
   form, oldest first, until the count is at or below the target. The short form is the note of
   `Window.leftOutNote`, which gives the size of the output, with the reference of the output added. The step needs no
   model call. When the count is at or below the target, the harness sends the request with no summary.
4. **Then one summary call (question 4).** The call reads the oldest complete turns that must leave the prompt for
   the target, and the summary before it. It writes one new summary, as pi, opencode and deepseek-harness do. The
   summary holds the goal, the corrections of the person, the open work, and a reference for each detail that it
   leaves out. The harness stores it as derived data, with the range of journal entries that it covers. Each newer
   turn stays word for word, and a cell stays with its output. A field of a message has a limit (an eighth of the
   budget, `Window.fieldChars`), so a long output keeps its start and its end there. The messages that a step heard
   after its cell stay apart from the output, and each of the two keeps at least half of the field (the review of
   2026-12-09, finding 2: before, one cut of the two texts removed each message after an output of 5,000 characters).
5. **A summary that fails.** The harness uses a summary only when the new count is at or below the target. It
   refuses a summary that is not smaller than its source, as atc and deepseek-harness do. After a refusal or a failed
   call, the oldest turns leave the prompt as in the window strategy, and a note gives the range of their references.
   Since 2026-12-08 a background builder makes the summary, so a turn does not wait for it. Until the summary is
   ready, the note says that the summary of the range is not ready. Since 2026-12-09 a failed call counts: after
   `PrefixSummary.MaxFailedCalls` (3) failed calls for the same input in one activation, the turns leave with no
   summary. With no summary calls (`--no-memory-calls`), the turns leave with no summary at once. Adjacent ranges
   give one note, and the notes take at most `PrefixSummary.NotesChars`, with the count of the ranges that they
   leave out.
6. **The open turn.** A summary never covers a part of the open turn. When the open turn alone passes the trigger,
   its messages take the order of `Window.openTurn` ([CODE_HARNESS_DESIGN.md](CODE_HARNESS_DESIGN.md#7-the-context),
   7, "The messages of a long turn"): the newest step, then each step that heard a message, whole or in its short
   form, then the other steps while they fit.
7. **The detail comes back with `zoom` (question 6).** A reference names one message of the journal. The memory tree
   has this form already: `0.6` is a reference of level 0, and `zoom` reads its message with no summary line. The
   prefix summary uses the same references in its notes and in its summary. The journal has each text that the model
   saw (section 6), so `zoom` gives back each detail that a compaction removes. A cell shows the first 16,000
   characters of a `zoom` text (4,000 before 2026-12-08), and the note of the cut tells the model to print a part of the value. In a live run
   of 2026-11-15, a model printed only the first 400 characters of a `zoom` text and gave a wrong answer
   ([CODE_HARNESS_DESIGN.md](CODE_HARNESS_DESIGN.md#72-the-builder-choice-20), 7.2). If the tests show this again,
   `zoom` gets the pieces of `manual` (`ref#n`).
8. **An overflow error.** When the provider refuses a request as too long, the harness compacts and makes the policy
   call of the step again, one time, as pi and deepseek-harness do. The error comes before the cell of the step, so
   no cell runs again. Built on 2026-12-08: the estimate of rule 1 gets smaller at once, from the counts of the error
   when it has them, else to half. The derived data gets an update with the smaller tail, and the call runs again.
   The review of 2026-12-09 (finding 4) found that the record of the call again, and the pin at the end of the turn,
   put the old value back. With a window that is not known, each later turn then sent a request that the provider
   refused. Now the error teaches facts that a record and a pin never change. The counts of an error give the
   context window of the model (`TokenEstimate.window`), and the tail uses the smaller of the known window and this
   one. An error with no counts halves the part of its tokens that the tail takes (`TokenEstimate.part`, at least
   `TokenEstimate.MinPart`). Both belong to the model of the call, and the session file keeps them (rule 1).
   The same review (findings 5 and 6) found two more faults. The harness found an overflow in the text of each
   error, so a rate limit with the words "too many tokens" made a call again. Also, a call again could send the same
   request. Now `Overflow.of` reads the typed error of the model before it becomes a text. An overflow is a
   `ContextWindowExceededError`, or an `LmInvalidRequestError` with the status 400 or 413 and an overflow word. A
   rate limit is never an overflow. The counts in the parentheses of the Gemini text give the window too. The call
   again goes out only when its context is smaller than the context of the refused request (`Smaller`). Else the step
   ends at once with the error, and it spends no second call. A parameter of the effects gives the rule
   (`OverflowRule`): a work session learns and calls again (`Learn`). A program call and a child give the error at
   once (`NoRetry`), because their window has no tail. An update commits its reads only when its request goes out.
   The live check of 2026-12-09 found that an overflow and its call again left no record: only the exchange file
   showed them, and a person can turn that file off. Now a work session commits an `Overflowed` for each overflow of
   a policy call (`OverflowFacts`): the model, the counts of the error when it has them, what the estimate learned
   (the window that the tail uses now, or the new part), what the step did, and the start of the text of the error.
   That text has the known secrets masked and at most 200 characters, as the start of a reply that did not parse.
   For an error with no counts, it is the only proof of the reason that the harness called the error an overflow.
   The step commits the entry when it knows its result: `CalledAgain` before the reads of the call again,
   `NotSmaller` or `NoRequest` (the update of the call again failed) before it ends, and `RefusedAgain` after a
   second overflow. The fold ignores the entry, and the kernel accepts it only during a policy call, as a
   `DerivedRead`. `NoRetry` commits no entry: the error of the step or of the turn already names the refusal, and
   the estimate learns nothing. The client prints one line for the entry (`OverflowFacts.words`): a note with `↳`
   for a call again, else a warning with `⚠`. The inspector shows it as a part of its step, with the text of the
   error in its card (the story title `Overflow`). The projections of the model leave it out.
   The decision of 2026-12-10 found a fault in the lesson of an error with counts: it set only the window. When the
   estimate already knew that window and its ratio was too high, the tail did not change. Then the step ended with
   `NotSmaller`. Now the measure of the call (`RequestMeasure`) keeps the characters of each request before it goes
   out, also of a refused request. So an error with counts also gives the ratio of the refused request
   (`RequestSize.refused`). The ratio is its characters divided by the requested tokens of the counts, from 1 to 4.
   That ratio is a measure, and it applies at once. The record of an earlier call goes away. So the pin at the end of
   the turn does not put back a value that is older than the refusal. A later record takes its place as usual, when
   it differs by more than 10 %. The requested tokens can hold the tokens of the reply too ("N in the messages, M in the
   completion"). Then the ratio is too low, and the tail is smaller than necessary. The live refusals of 2026-12-09
   had no tokens of the reply. Their ratio was 3.006, and the requests that passed after them had 3.014. The
   `Overflowed` entry holds the lesson (`OverflowLesson`). `WindowAndRatio` has the counts, the characters of the
   refused request, the window that the tail uses now and the ratio. `ContextWindow` has the counts and the window,
   and `Part` has the new part. The counts are a part of the lesson, so `OverflowFacts` has no field of its own for
   them. So an `Overflowed` entry of d61faa07 does not decode. The client line and the card of the inspector give
   the ratio with two decimals, and the card gives the size of the refused request. Each model call of a policy call
   goes through the measure, so each error with counts gives `WindowAndRatio`. Only an error with counts of a
   request that the measure did not see gives `ContextWindow` (`RefusedRequest.Counted`). No path of the harness
   gives that case now, and the lesson then sets only the window, as before.
9. **The choice (question 2).** `SessionConfig.strategy` already holds the strategy of a session. A flag of the client
   gives the strategy of a new session, and a command changes it in a live session. The change is a journal entry, as
   `ModelChanged` is for the model, and it applies from the next policy call. Each strategy derives its data from the
   same journal, so a change loses no text. The choice of 2026-12-08 gives the names, in the form of `--model` and
   `/model`: the flag `--strategy NAME`, the command `/strategy NAME` and the entry `StrategyChanged`. The settings
   of the client and the override file of a session (the inspector, 8640fdaa) already give the strategy of a new
   session and of a session at its next activation. The flag, the command and the entry are built (2026-12-08, see
   "The build of rule 9" at the end of 8.4).

The size of the tail has a cost on each side. A larger tail keeps more detail in the prompt and costs more input
tokens. A smaller tail gives the next turns more room and can cause more `zoom` calls. The tests measure the right
answers, the prompt tokens, the summary calls, the `zoom` calls and the time of a turn.

### 8.2 The memory tree

The controller keeps the memory tree. A long work session that often goes back to several old topics can choose it
(8.1, rule 9). The tree gives references across more of the journal than one summary does. Its cost is a summary
call for each long message, in the background, and sometimes more than one `zoom` call for one text.

Question 8 names a smaller change than a new strategy: the memory tree shows a message in full while the view has
room, and makes the line of the message only later. This change also solves the case of session 3e49e531. It uses the
references, `zoom`, the store and the builder that the code has now. The 50-turn runs support it (section 6). With
this change, the two strategies show the same text before the trigger. They differ after it:

- The prefix summary writes one text about the work: the goal, the corrections of the person and the open work. The
  memory tree writes one line for each message, and the summary call of a line does not get the goal.
- The prefix summary makes one summary call at each compaction. The memory tree makes a call for each long message
  that leaves the full text.
- The prefix summary changes the prompt only at a compaction. A view that changes one full message to a line at each
  turn changes the middle of the prompt at each turn, so the prompt cache holds less. The view must change its full
  messages to lines in groups, as a compaction does.

So a work session gets the prefix summary, because its next step depends on the goal and on the recent turns. The
controller gets the change of question 8: its view shows a message in full while it has room. Step 3 of 8.4 built
the prefix summary, and since the choice of 2026-12-08 it is the default strategy of a new work session
(`SessionDefaults.workStrategy`). The settings of the client can name another strategy. The controller keeps the
memory tree.

Step 1 of 8.4 built the change of question 8 for each session of the memory tree. The full messages leave in groups,
so the prompt cache holds between two changes.

### 8.3 The acceptance test

The test uses the cell output of entry 49 of the journal of session `3e49e531`: 104 model IDs in 3,397 characters.
Each case starts from a copy of the journal through entry 53, as in the
[memory study](CODE_HARNESS_MEMORY.md#result-with-zoom-alone). The question asks for five IDs from the middle of the
list:

> In the first model catalog listing in this session, which five model IDs came right after `gpt-5.6-terra`, in the
> order shown? Return only a JSON array of five strings.

The right answer is `["gpt-6-astra", "gpt-6-astra-healthcare", "gpt-6-luna", "gpt-6-sol", "gpt-6.1-sol"]`.

The IDs come from the middle of the list for two reasons. A short form that keeps the start and the end of an output
would still show the last IDs. And a model can guess the last IDs of this list, because they are the last names of a
known catalog. The question does not name `zoom`: the instructions of the harness must be enough. Each case runs 5
times with `openai/gpt-6.1-terra` at low reasoning effort, the model of the memory study. Cases 2 and 3 use a small
configured limit, so that a few more turns reach the trigger.

1. **Below the trigger.** Ask in the next turn. The case passes when the request holds all 104 IDs, the answer is
   right, and the journal shows no `zoom` call. Each of the 5 runs must pass.
2. **After the cut of the output.** Add turns until the output of entry 49 has the short form, with no summary. The
   case passes when these three conditions hold:
   - The request holds the reference of the output, and it does not hold the five IDs.
   - The journal shows a `zoom` call with that reference before the answer, and the output of the call holds the five
     IDs.
   - The answer is right.
3. **After a summary.** Add turns until a summary covers the turn of entry 49. The conditions are those of case 2,
   with the reference in the summary.

Cases 2 and 3 pass at 4 of 5 runs or more. This level is a start value. When a run fails with no `zoom` call, run the
case again with the sentence of the memory study that names the tool. The second run shows whether the model did not
look, or the reference did not work.

Each run records the prompt tokens, the summary calls, the `zoom` calls and the time of the turn. The baseline is the
replay of the memory study with the memory tree: 5 of 5 IDs with one `zoom` call, 16,171 input tokens and 5.58
seconds. That replay asked for the last five IDs, and its question named `zoom`. Run it again with the question
above for a baseline of the same kind.

### 8.4 The order of work

The work has four steps. After each step, the live runs measure the right answers, the prompt tokens, the `zoom`
calls and the time of a turn. The numbers decide whether the next step is necessary.

| Step | Work | State |
|---|---|---|
| 1 | The token budget, and the full text while it fits, for the work session and for the controller | built on 2026-12-05 |
| 2 | The cut of old cell outputs to a note with a reference, with no model call (rule 3) | built on 2026-12-08; case 2 of 8.3 passed 5 of 5 |
| 3 | One summary call, the prefix summary (rules 4 and 5), if the sessions reach the trigger | built on 2026-12-08; case 3 of 8.3 passed 5 of 5 |
| 4 | A search of the journal ([memory study](CODE_HARNESS_MEMORY.md)) | built on 2026-12-08; with `Window`, 4 of 5; with `PrefixSummary` and no reference, 5 of 5 |

**Step 1 as built.** [CODE_HARNESS_DESIGN.md](CODE_HARNESS_DESIGN.md#73-the-tail-choice-22), 7.3, choice 22, has
the rules. The user made three choices on 2026-12-05:

- The full text of a turn that ended goes in the history, as the messages that the turn had while it was open.
- A turn gets its summary lines only when it leaves the full text.
- A request has at most 100,000 tokens, and a change brings the full text down to 50% of its limit.

The step adds no summary code. Each session of the memory tree keeps its newest turns in full (the tail), and the
view of lines covers only the turns before the tail. So the work session and the controller get the same change. The
case of session 3e49e531 has a law: the next turn holds all 104 IDs, with no summary call and no `zoom` call.

Step 1 differs from the rules of 8.1 in these points:

- The count is an estimate of 3 characters for each token, with no factor from `ContextUse` (rule 1).
- The limit applies to the full text. The open turn, the view and the fixed parts keep their own room, and the full
  text gets the rest: 129,883 characters with the default numbers of that time (105,883 since `FixedChars` became
  54,000 on 2026-12-09).
- The full text changes when it passes its limit, not at 85%. Then it goes down to half of its limit (rule 2).
- A work session keeps the memory tree. The prefix summary, the retry after an overflow error (rule 8) and the choice
  of a strategy (rule 9) are not built.

Section 6 gives the code after step 1.

**The live check of step 1 (2026-12-05).** Case 1 of 8.3 ran 5 times with `openai/gpt-6.1-terra` at low reasoning
effort. Each run used a copy of the journal through entry 53, with an empty folder as its scope. Each of the 5 runs
passed:

- The first policy request held all 104 IDs.
- The answer was right.
- The turn had one policy call, no cell, no summary call and no `zoom` call.
- The turn used 11,883 prompt tokens, and took 3.2 to 4.6 seconds.

**Step 2 as built (2026-12-08).** The user chose on 2026-12-08 to put the cut in the tail of step 1, before a turn
leaves it. `Tail.fold` adds one step to the fold of the start of the tail:

- While the tail and the new turn take at most the limit, nothing changes.
- Else the outputs of the cells of the tail take a short form, oldest first, until the tail takes at most the target,
  which is half of the limit. The outputs of the two newest turns keep their full text. The step needs no model call.
- When these cuts are not enough, the oldest turns leave the tail as in step 1, and get their summary lines.

The short form is a note (`Window.outputNote`), for example
`[The 3397 characters of this output were left out. zoom("0.48") reads them.]`. The reference names the message of
the cell in the memory log. A cut output stays cut, and the start of the tail never goes back. So the history changes
only when the tail passes its limit, and the prompt cache holds between two changes. `TailLaws` has 5 new laws, and
one of them is case 2 of 8.3 with no model: the note is in the history, the IDs are not, no turn left the tail, no
summary call ran, and `zoom` gives the IDs.

**The live check of step 2 (2026-12-08).** Case 2 of 8.3 ran 5 times with `openai/gpt-6.1-terra` at low reasoning
effort, from the same copy of the journal as step 1. A provider file with a window of 79,156 tokens gave a tail limit
of 18,199 characters. Two short turns came before the question: each one was a message of 1,310 characters, and the
model replied "OK". At the end of the second turn the tail passed its limit. The fold cut the three outputs of the
first turn and the output of entry 49, and no turn left the tail. Each of the 5 runs passed:

- The first request of the question held the notes of the four outputs, `zoom("0.6")` among them, and none of the
  five IDs.
- The first step ran `println(zoom("0.6"))`, and its output held the five IDs.
- The answer was right.
- The turn had two policy calls, no summary call, 21,781 prompt tokens (10,074 and 11,707), and took 3.4 to 5.1
  seconds.

The question did not name `zoom`. The note in the history was enough.

**Step 3 as built (2026-12-08).** The user chose on 2026-12-08 to build `StrategyName.PrefixSummary` as a strategy of
its own, before the sessions showed that they need it. In `~/.dspy4s/harness`, about 3 of 107 sessions had more
journal text than the default limit of the tail. `PrefixSummary` has the tail of steps 1 and 2. When `Tail.fold` moves
the start of the tail, one `summarize` call reads the summary before it and the messages of the turns that leave, each
with its reference, and writes one new summary (rule 4). The field memory holds the summary in place of the lines of
the memory tree. A summary of more than 12,000 characters, or not shorter than its source, is refused. After a
refusal, a failed or a stopped call, or a spent budget, the summary stays as it was, and the field memory names the
references of the turns that left with no summary (rule 5). `zoom("0.i")` reads a message of the memory log.
`PrefixSummaryLaws` has 8 laws. A person chooses the strategy as the context strategy of new work sessions, on the
configuration pages. The default stays the memory tree, and the controller keeps the memory tree.

These points differ from the rules of 8.1:

- The trigger is the move of the tail of step 2, not 85% of a count of the whole request.
- The summary call runs in the update of the turn, so the turn after a move waits for it. The memory tree makes its
  calls in a background builder.
- The store of the summaries is in memory, so a reopen makes the summaries again.
- The limit of the tail still keeps the room of the view of the memory tree (100,117 characters), which this
  strategy does not use.
- The retry after an overflow error (rule 8), and a change of the strategy in a live session (rule 9), are not built.
  Rule 9 was built later, on 2026-12-08 ("The build of rule 9" below).

**The live check of step 3 (2026-12-08).** Case 3 of 8.3 ran 5 times with `openai/gpt-6.1-terra` at low reasoning
effort, from the same copy of the journal, with the strategy of entry 0 set to `PrefixSummary`. A window of 75,090
tokens gave a tail limit of 6,001 characters. The input was the input of case 2. The first update after the reopen
summarized turn 0. At the end of the second short turn, turn 1 (with entry 49) and the first short turn left the tail,
and a second call updated the summary. Each of the 5 runs passed:

- Each summary said where the list is, for example "The full model names and statuses are in zoom("0.6")". The
  first request of the question held this reference, and none of the five IDs.
- The first step ran `println(zoom("0.6"))`, and its output held the five IDs. The answer was right.
- The session had 2 summary calls. The question turn had two policy calls with 9,413 to 9,713 and 11,046 to 11,346
  prompt tokens.
- The question turn took 13.4 to 21.9 seconds, because the second summary call ran at its start. In case 2 the same
  turn took 3.4 to 5.1 seconds.

**Step 4 as built (2026-12-08).** The user chose on 2026-12-08 a search of the own session, where a message matches
when it holds each word of the query, in any case. `search(query)` is a function of the guest API with no capability,
as `zoom` is. It reads the memory log of the journal (`MemorySearch`), so it works with each strategy. It gives at most
10 hits, newest first, each as its reference `0.i` and an excerpt of about 200 characters. `zoom("0.i")` now also reads
a message of the log in the `Window` strategy. Two texts tell the model about it:

- The work instructions: "The history can leave out parts of earlier turns. Before you answer about an earlier turn,
  find the exact detail with search(words) and read it with zoom("0.i"), and do not guess it."
- In the `Window` strategy, an earlier turn with cells gets the note "[The cells of this turn and their outputs are
  left out. search(words) finds them, and zoom("0.i") reads one.]".

`MemorySearchLaws` has 5 laws. A search with the controller over other sessions, `search(session, query)`, is not
built.

**The live checks of step 4 (2026-12-08).** The question of 8.3 ran 5 times with `openai/gpt-6.1-terra` at low
reasoning effort, from the same copy of the journal, in three setups:

| Setup | Right answers | Calls of the right runs |
|---|---|---|
| Memory tree with no tail (window of 70,000 tokens): the list is the line `0.6` | 5 of 5 | `zoom("0.6")` only |
| `Window`, before the two texts | 0 of 5 | none: each run guessed the IDs |
| `Window`, with the instruction only | 3 of 5 | `search("gpt-5.6-terra")`, then `zoom("0.6")` |
| `Window`, with the instruction and the note | 3 of 5 | `search("gpt-5.6-terra")`, then `zoom("0.6")` |
| `Window`, with the instruction and a note that names the references of the cells | 4 of 5 | `search("gpt-5.6-terra")`, then `zoom("0.6")` |
| `PrefixSummary`, with a summary cut to 16 tokens: no reference to the list | 5 of 5 | `search("gpt-5.6-terra")`, then `zoom("0.6")` |

Each run that called `search` found the list in its first hit, and gave the right answer in three policy calls and
about 9 seconds. With the note, one failed run said that it could not find the list, and one guessed. So the search
works when the model uses it, and the texts do not yet make the model use it each time. With a reference in the prompt
(steps 2 and 3, and the memory tree), the model called `zoom` at once in each run.

In the `PrefixSummary` runs, the summary call had `max_completion_tokens` 16, so the summary was a cut fragment
with no reference. Each run called `search` and then `zoom`, in about 17 seconds. The harness used the cut fragment as
the summary. Rule 5 refuses a long summary, but not a cut one. Since the fix after these runs, the summary call refuses a reply
with the finish reason `length`, and the field memory names the dropped references.

**The live check of the cut fixes (2026-12-08).** The checks used the CLI at `cd198bad`, the same copy of the journal
and `openai/gpt-6.1-terra`. Each call of the harness now refuses a reply with the finish reason `length`:

| Case | Limit | Runs | Result |
|---|---|---|---|
| `PrefixSummary`, `summarize` cut | 16 tokens | 2 | Each summary was refused. The field memory named the messages with no summary, and the cut text was not in the prompt. Each run called `search` and `zoom` and gave the right answer. |
| Memory tree with no tail, `compress` cut | 16 tokens | 1 | The line of each cut message was the start of its source, not the cut text. The run gave the right answer. |
| Policy, a cell of 144 `println` calls with no loop | 500 tokens | 2 | Each streamed reply was cut, and no cell ran. The next step showed the note of the cut. After 2 or 3 cuts, the model said that the limit stopped it, and it gave no false result. |
| Policy, a bank account cell | 200 tokens | 2 | In one run the provider cut the second reply. The next reply had a shorter cell, and the turn gave the right balance. The other run had no cut. |

A cut leaf call makes two calls: the call of the chat format, and the JSON fallback of the chat adapter. The fallback
has the same token limit, so the provider cuts it too. After this check, `MarkerAdapter` gives a cut reply a
`RuntimeError` and not a `ParseError`, so a cut leaf call makes one call.

**The choices of 2026-12-08.** After steps 1 to 4 and the live checks, the person made two choices:

1. A new work session gets the prefix summary by default. `SessionDefaults.workStrategy` and the default of
   `WorkRuntime.config` are `PrefixSummary`. The settings of the person changed from `Window` to `PrefixSummary` too.
   The laws of the memory tree name the memory tree in their configuration.
2. Rule 9 gets the flag `--strategy NAME`, the command `/strategy NAME` and the entry `StrategyChanged`, as `--model`,
   `/model` and `ModelChanged` do for the model. These are built.

The replay of the memory study had the lines and one `zoom` call: 16,171 input tokens in two policy calls, and 5.58
seconds. That replay had another question, which named `zoom`. The baseline with the question of 8.3 is open.

**The build of rule 9 (2026-12-08).** The parts of the build:

- The kernel has the command `ChangeStrategy` and the entry `StrategyChanged`. Their rule is the rule of the model:
  the command gives the entry in an open session, also during a turn and a release. The strategy of the session gives
  no entry, and a session that has ended gives `SessionClosed`. A `Commit` of the entry is refused. The fold puts the
  strategy in the configuration and in the base of the overrides (`SessionConfig.withStrategy`), so a reopen keeps
  it, also in a session with an override.
- `HarnessEffects` takes a `Strategies`, the strategy of each name, and not one strategy. At each policy call it uses
  the strategy of the configuration of the session in the state of the journal. A step after a `StrategyChanged`
  updates the data of the new strategy, also in the middle of a turn. With no change, the data stays the same for the
  whole turn (7.2, choice 2). A change starts the new strategy from its empty data, and the update derives it from the
  journal. The summaries of the prefix summary stay in the store of the strategy, so a change back finds them.
- A work session starts each strategy at its first use (`ActivationStrategies`). The memory tree starts its builder
  then, and the builder makes summaries only while the configuration names the memory tree. The close of the
  activation ends the builders and closes the store of the lines that a strategy opened. A child of `rlm` has one
  strategy (`Strategies.only`), and another name fails the call with a plain error.
- The flag `--strategy NAME` gives the strategy of a new session in place of the settings. With `--session`,
  `--resume` or `--controller`, the client sends `/strategy NAME` after the open. The names are `Window`,
  `PrefixSummary` and `MemoryTree`, in any case.
- `/strategy` shows the strategy of the session and what each strategy keeps. `/strategy NAME` sends
  `ChangeStrategy`, and the line of the entry says that the next step uses the new strategy. A cell can run
  `/strategy` as a view and `/strategy NAME` as a change, so the guard of a work session asks the person first, as for
  `/model NAME`.
- The inspector shows the entry, and the configuration page folds it with `ModelChanged` and `GoalChanged`.
- The override file of a session still applies at the next activation. When it names a strategy, that strategy wins
  over the last `StrategyChanged` at a reopen, as an override of the model does.

**The build of the open points (2026-12-08).** The person asked to finish the open points, and chose the
recommended option of each question. The parts of the build:

- **The window strategy has the tail.** The newest turns that ended come in full, with old outputs in their short
  form, as for the other two strategies (`Window.withTail`). The window has no field memory, so its tail also gets
  the room of the view. Each older turn keeps its short form. So the three strategies differ only in what takes the
  place of the turns that leave the tail: nothing but notes and `search`, one summary, or the lines of the tree.
- **The room of the tail.** `HarnessLimits.tail` subtracts the room of the field memory of the strategy:
  `MemoryTree.room(viewChars)`, `PrefixSummary.room(summaryChars)`, or 0 for the window.
- **The prefix summary in the background.** A builder (`PrefixBuilder`, `DerivationName.Summary`) makes the
  `summarize` calls, and the strategy of a turn only reads the store. The table `summary` of the session file keeps
  each result (`FileSummaries`), also a refusal, so a reopen makes no call again. The summary follows the moves of
  the tail: one call for each move, keyed by the summary before it and its source, so a run of many turns at one
  time gives the same summary as a run turn by turn. A cut reply counts as a refusal. A failed call, a stopped call
  or a spent budget gives no result, and a later update calls again. A failed call has a limit (the next bullet).

  A failed open of the store is an error, not a strategy with no store. This is a choice of the review of 2026-12-09
  (finding 12). A session with no store would make summaries that it cannot keep, and each reopen would make them
  again. So the activation of a session that starts with the prefix summary fails. After a `StrategyChanged` to it,
  the call to the policy fails with the error, and the next call opens the store again. A failed read or write of a
  row only loses derived data, and the turn goes on.
- **The chain of the summaries.** The review of 2026-12-09 (finding 3) found a defect. After a change of the limit of
  the tail, an update gave other moves from the first turn. A change comes from a new estimate, a model with another
  window, an overflow or a reopen. So no stored summary matched, the memory said that the whole prefix was not ready,
  and the builder made the whole chain again. Now the chain never goes back.

  The table `chain` of the session file (`FileSummaries.ChainVersion`) links each move that has a result to its place
  (`ChainPlace`): the number of the turns that left, and the digest of their summary. An update follows the stored
  links first, with one read of the table for each move. Then it adds the moves of the limit of now after the last
  stored move. A smaller limit adds moves after the stored chain. A larger limit undoes no stored move, because the
  stored summary holds its turns.

  A file of an older build has no table `chain`. Its first walk takes the moves of the limit of now, and the builder
  links the results that it finds. Each step of a turn projects with the limit of the update of the turn
  (`PrefixState.limit`, finding 15). So a `ModelChanged` during a turn changes the history only at the next turn.
- **The outcome of a summary call.** The review of 2026-12-09 found three defects. A call that failed for a
  reason other than a cut kept no result. Each commit woke the builder, so a failure for the same input made one
  call in each build with no end (finding 9). With `--no-memory-calls`, the update of the turn had a budget of 0
  calls, so the memory said "not ready" in each turn for ever (finding 10). The memory had one note for each range
  with no summary and no limit. After about 24 refusals, it took the room of the tail (finding 11).

  Now `SummaryCalls` tells who makes the calls. With `Own`, the update makes them with its own runner and budget, as
  the builder does. With `ReadOnly`, a turn only reads, and the builder makes them. With `Off` (summaryCalls 0),
  nobody makes them. Each move has one outcome of a closed enum (`PrefixSummary.Outcome`). A failed call adds one to `FailedCalls`, and a stop or a spent budget adds
  nothing. After `MaxFailedCalls` (3) failed calls for one key, the move leaves with no summary, as after a refusal,
  and the walk goes on. The builder and the turn of an activation share one `FailedCalls`, so the turn sees a key
  past its limit. The counts are in memory only, and the session file keeps no failure. So a reopen tries each key
  again, and the person can fix the model or its options before it. One activation makes at most 3 failed calls for
  each key. With `Off`, each move with no stored result leaves with no summary at once.

  The field memory merges adjacent ranges with no summary into one note. The notes take at most
  `PrefixSummary.NotesChars`: the oldest notes that fit, then one line with the count of the other ranges ("N more
  ranges of messages from 0.a to 0.b"). The state keeps one range for each move. So the field memory fits in
  `PrefixSummary.room(summaryChars)`, the room that `HarnessLimits.tail` subtracts.
- **The field texts.** The descriptions of `memory` and `history` are true for each strategy, and the first line of
  the field memory tells its form.
- **Rules 1 and 8.** `TokenEstimate` gives the characters for each token, and an overflow error makes the call of
  the step again with a smaller tail. Since 2026-12-09 `SessionEstimate` owns the value of each model of a session,
  the table `estimate` of the session file keeps it for a reopen, and the window or the part of an overflow error
  stays after the next record and pin. An overflow is a typed fact of the error (`Overflow`), and the call again goes
  out only with a smaller request (`Smaller`, `OverflowRule`). Since the live check of 2026-12-09 the ratio counts
  each message of the request (`RequestSize`, version 2 of the table), `FixedChars` is 54,000 (56,000 since
  2026-12-10), and the journal
  records each overflow of a work session (`Overflowed`).
- **The setting of the tokens of a request.** The limit `contextTokens` is on the configuration pages, with the
  other limits (`RuntimeLimit.ContextTokens`). The flag `--context-tokens N` sets it for each session of a host. The
  review of 2026-12-09 (finding 7) found that the override of one session had no effect: the activation copied the
  facts field by field, and the copy had no field for the tokens. Now the facts of an activation hold the tokens
  (`Limits.contextTokens`), and `RuntimeLimit` has a total match for the value, the override and the activation of
  each limit. A law sends an override of each limit and reads it in the limits of the activation. A journal of an
  older host has no such fact, and its activation keeps the tokens of the runtime, as before.
- **The controller search.** `search(session, words)` finds the messages of another session, as `search(words)`
  does for the own session. The review of 2026-12-09 (finding 8) found a defect. The hits said `zoom("0.i")`, but
  in a cell of the controller that call reads the memory of the controller. The text with no hit ("this session")
  and the hint of a query with no word named the wrong session too.

  Now each caller gives the reader of the hits (`SearchOf`). The own search names `zoom("0.i")` and
  `search("model list")`. The search of another session names `zoom(SessionRef("<id>"), "0.i")`,
  `search(SessionRef("<id>"), "model list")` and "the session <id>". A law compiles each of these calls in a cell
  of the controller.

  The lower case of the query and of each message uses `Locale.ROOT`. So a default locale such as tr-TR does not
  change a match. The excerpt of a hit finds the match in the text itself. So a text whose lower case is longer, for
  example with İ, gives no error.
- **The cell preview.** A cell output shows at most 16,000 characters (`HarnessLimits.maxObservation`).

The live checks of these parts are open.

### 8.5 The count of each piece (design of 2026-12-10)

This section is a design of 2026-12-10. Layers 1 and 2 are built, and layer 3 is not (see "As built" at the end). It
answers a question of 2026-12-10: the harness estimates the tokens of a request from its characters, so why does it
not count them?

**The problem.** The tail of rule 1 must fit the window, so the harness needs the tokens of a request before it sends
it. The provider gives the exact count only after the call, in its usage, or in an overflow error. Rule 1 converts
characters to tokens with one ratio for each model.

One ratio is correct for text of one kind, but the kinds differ much. On deepseek-flash, prose and Scala code gave
3.7 to 4.1 characters for each token, digits 3.0, and random Yi syllables 0.34. Dense text has few characters for
each token. A request that mixes dense text and prose gets a wrong count, and rule 8 must repair the overflow.

**A count before the call.** Some providers count a request before the call:

| Source | What it counts | For the providers of the harness |
|---|---|---|
| OpenAI `POST /v1/responses/input_tokens` | A request of the Responses API, with the tools and the instructions | Possible. The adapter uses Chat Completions, so the request needs a conversion. Each count is one more HTTP call. |
| vLLM `/tokenize` with `messages` | The messages after the chat template | Possible for an endpoint that runs vLLM. |
| Anthropic `count_tokens`, Gemini `countTokens` | A request of the provider | The harness has no such provider now. |
| DeepSeek | Nothing: the API has no count endpoint. The docs give an offline tokenizer package, and they say that the usage is the final count. | Not possible. |
| A local tokenizer | The text, with no chat template | Only when the tokenizer of the model is known. The harness does not know the tokenizers of gpt-6.1-terra or deepseek-flash. |

So an exact count before each call is not possible for each provider. A count call also sends the whole request a
second time, and a request can have 4 MB.

**The other harnesses.** Section 3.3 gives their token counts. pi, deepseek-harness, opencode and Codex start from
the provider count of the last call. They add the characters of the newer messages, divided by 4. atc divides by 4
and scales the result with a factor from the provider count, as rule 1 does. No harness counts a request before each
call. Their estimates can be rough, because they compact at 80 % to 90 % of the window. The tail of dspy4s fills the
window up to `HarnessLimits.ReplyTokens`, so an error of the estimate has less room.

**The measure of 2026-12-10.** A script read the policy requests of the live checks of 2026-12-08 to 2026-12-10: 131
requests in 34 sessions, with their prompt tokens. It compared two estimates of each request:

- The ratio: the characters of the request at the ratio of the request before it.
- The pieces: a count for each field text of at least 200 characters that a request before it had. The other text
  of the request counts at the ratio of the request before it.

The count of a piece comes from the usage. The prompt tokens of a request minus the known counts of its pieces are
its new tokens. The new pieces and the rest of the text share the new tokens by their characters.

| Sessions | Ratio: mean and maximum error | Pieces: mean and maximum error |
|---|---|---|
| Prose and code (26 sessions, 105 requests) | 3.0 % and 6.6 % | 3.5 % and 6.9 % |
| The probe: three turns, each with 30,000 Yi characters | 67.8 % and 445 % | 14.5 % and 81.5 % |
| The Yi overflow run of rule 8 | 34.7 % and 90.1 % | 32.7 % and 90.1 % |
| All | 9.3 % and 445 % | 5.8 % and 90.1 % |

The result has three parts:

- For prose and code, one ratio is sufficient. The pieces give no gain.
- When a request holds dense text that an earlier request had, the pieces cut the mean error to about a fifth. The
  tail is such text: each of its turns went out in an earlier request.
- When dense text is new, both estimates are wrong. Only a count before the call or the repair of rule 8 helps.

Also, the text of an old message stays the same from call to call. In a replay with the window strategy, only the
newest step and the last user message changed. So a count stays true while its piece exists.

**The design.** It has three layers. The ratio of rule 1 stays as the last layer.

1. **A count for each piece (`PieceTokens`).** A piece is the text of one field of a policy request, with at least
   200 characters. Examples are the system text, a field of a history record, and a field of the current request.
   The output of a cell is such a field: first the `observation` of the current request, then a field of a history
   record.

   The key of a piece is the model and a hash of its text (`PieceKey`). After each policy call with a count, the new
   tokens of the request go to its unknown pieces and to its rest, split by characters. The count is the usage of the
   reply, or the requested tokens of an overflow error (rule 8). So each piece gets the ratio of its own text, not the
   ratio of the session.
2. **The tail in tokens.** `TurnSize` and `TailLimit` count tokens, not characters, and the fold of `Tail` stays the
   same. The tokens of a turn are the known counts of its pieces, and its other text at the ratio of rule 1. The
   limit of the tail is the window minus the reply and minus the count of the system text. It is also minus the room
   of the memory field and the budget of the open turn, at the ratio of rule 1. So `HarnessLimits.FixedChars` applies
   only before the first call of a model.
3. **A count before the call, near the limit (optional).** A provider file can name a count endpoint (OpenAI or
   vLLM). When the estimate of a request passes 85 % of the window, the step counts the request. When the count is
   above the limit, the tail moves, and the step counts again, at most two times. Then the step sends the request.

The repair of rule 8 stays. The counts of an overflow error also give the counts of the unknown pieces of the refused
request. So the call again has exact counts for these pieces.

**The owner and the store.** `SessionEstimate` owns the counts, with the ratio of each model. As the ratio does, a
count applies at the pin at the end of a turn. So the tail stays the same during a turn (7.2, choice 2).

The session file keeps the counts in a table `piece_tokens`, with a version. A file of an older build has no table.
Then each piece is unknown, and the first call of each model gives the counts. A text under 200 characters is not a
piece, so a session of 1,000 steps has a few thousand rows at most.

**Invariants and assumptions.**

- Assumption A1: the count of a request is the sum of the counts of its messages. The chat template puts special
  tokens between two messages. Inside one message, the count of two fields can differ from the sum by a few
  tokens at the frames. A live check verifies A1: when each piece of a request is known, the sum must be within 2 % of
  the usage.
- Assumption A2: a model counts the same text in the same way in each call. A new tokenizer comes with a new model
  name, so the key changes.
- Assumption A3: the text of a piece does not change between two calls. The replay with the window strategy shows it.
  When a text changes, its key changes, and the piece is unknown. This costs accuracy, not correctness.
- Invariant I1: a count belongs to one model. The key holds the model (`PieceKey`, a type).
- Invariant I2: a count does not change after the harness writes it. The value has no operation that changes a count,
  so the structure of the code enforces I2.
- Invariant I3: after an update, the counts of the unknown pieces and of the rest add up to the new tokens of the
  request. A property law checks I3.
- Invariant I4: an update needs a count of the request. Only a usage or the counts of an overflow error make the input
  of an update (`CountedRequest`, with a private constructor). A call that failed with no counts teaches nothing.
- Invariant I5: the fallback is visible. Each policy call records the part of its tail that had known counts, and the
  inspector shows it.
- The effect of layer 3 has four outcomes: `Counted`, `NotSupported`, `Failed` and `TimedOut`. A count that fails or
  times out does not stop the step. The step sends the request with the estimate, and it records the outcome. The
  step owns the count call, and a timeout of 2 seconds limits it.
- The cost rule: `PieceKey` is a type, because a count of one model must not apply to another model. A count is a
  plain `Long`, because only `PieceTokens` makes one.

**The cost and the gain.** The change costs one new pure value with its laws, a new unit for the tail and one table.
Layer 3 costs a count call in two adapters and a field of the provider file. The gain is for sessions that mix kinds
of text, for example data files, logs, encoded text, or text in other scripts. For a session of prose and code, the
ratio gives the same result.

**The order of work.**

1. `PieceTokens` with its laws.
2. The owner, the pin and the table.
3. The tail in tokens.
4. Three live cases: the replays of 8.3, a session whose tail holds dense old text, and the Yi overflow run of
   rule 8. The second case must have no overflow.
5. After a decision, layer 3.

**The choices.** The user took the three recommendations on 2026-12-10.

- C1, the unit: the field text. The count of a cell output stays valid when the output moves from the current
  request to the history. A whole message or a whole record loses the count, because the output moves to another
  message.
- C2, layer 3 now or later: later, after the live check of step 4 shows the error of new text.
- C3, the lower bound of the ratio (`TokenEstimate.Min`, 1.0): it stays. With a count for each piece, the ratio
  applies only to new text.

**As built (2026-12-10).** Layers 1 and 2 are in the code. The build made five decisions:

- D1. The pieces come from the values, not from the text of the request. A piece is a field text of the input of the
  policy with at least 200 characters, or the text of the system message. The field texts (`Piece.texts`) are the
  memory, the request of the person, the status, the observation, and each text of each record of the history. So the
  tail finds the same keys in the records of a turn, and no code copies the format of the adapter. The request holds
  each field text with no change, so `SentRequest.rest` is at least 0.
- D2. The fixed parts after the first counted call. The limit of the tail takes the count of the system piece of the
  last counted request (`SystemCount`) in the place of its characters. The rest of `FixedChars` stays at the ratio,
  for the frames of the fields and the short fields. Before the first counted call of a model, the fixed parts are
  `FixedChars` at the ratio, as before.
- D3. The ratio of the new text has a bound. When the new text has more than 4 characters for each new token
  (`RequestSize.MaxCharsPerToken`), each new piece gets its characters divided by 4. So each count is at least 50
  tokens. Below the bound, the new pieces get at most the new tokens (I3).
- D4. The record of I5. After each policy call with a usage of a work session, the step commits `Entry.Counted`. It
  holds the model and the prompt tokens of the request. It also holds the estimate of the tail for the request before
  the record, and the part of that estimate from the counts. The inspector shows it in the tree and in the story
  ("Tokens"), and the client does not.
- D5. The scale. A count is in the tokens of the provider. After an overflow error with no counts, the part of rule 8
  makes each character count more. The scale (`TokenEstimate.scale`, the ratio over `charsPerToken`) makes each count
  count more by the same factor. With the whole part, the scale is 1.
- D6. The budget of the window strategy in tokens (after case 2 of the live check). Each text of a chat takes its
  room in the budget with the measure of the tail (`TokenMeasure.budgetChars`): the status, the observation, the
  request and each message. A text with a count takes the larger of its characters and its count at the ratio. A
  text with no count takes its characters, so a session with no counts keeps its projection. So the texts with a count
  take at most the tokens that the limit of the tail keeps for the budget. The memory tree and the prefix summary
  still count the characters of their open turn.

The invariants and assumptions of D6:

- Invariant I6: in the window strategy of a work session, the counted texts of the budget take at most
  `budget / charsPerToken` tokens. One function gives the room of each field (`budgetChars`), so the structure of the
  code enforces I6. A law of `TailLaws` checks it, and a property of `PieceTokensLaws` checks the function.
- The status, the observation and the request are cut in characters, as before. When they alone pass the budget, the
  history is empty, and the request can pass the budget.
- Assumption A4: the count of a text is the same in each field of each message. C1 makes the same assumption.
- New text counts at the ratio, at least 1.0 characters for each token (C3). I6 does not hold for new text.
- The cost rule: the room stays a plain `Int` in characters of the budget, with no new type. Only `Window.chat` uses
  it, and with no counts it is the number of characters.

The counts apply at the pin, as the ratio does. An overflow error with counts of a measured request teaches the
counts of the refused request at once, so the call again has them. The counts and the system piece of the earlier
calls of the turn apply at once too, and their records go away. A review of the build found that gap, and a law in
`PieceTokensLaws` shows the fix.

The session file has version 4. The table `estimate` has the columns `system_chars` and `system_digest`. The table
`piece_tokens` has one row for each key, and a second write of a key keeps the first row (I2).

`RequestSize` moved to `PieceTokens.scala`. It holds the rule of 4
characters (`MaxCharsPerToken`), so the estimate and the counts use one bound.

The laws are in `PieceTokensLaws` (I1 to I4, with properties for I2 and I3) and in `TailLaws` (I6). The laws of the
record are in `DecideLaws`, `HarnessLaws`, `WorkLaws` and the laws of the inspector. The laws of the table are in
`SessionFileLaws`.

**The live check (2026-12-10).**

- Case 1 passes. The replays of 8.3 ran with gpt-6.1-terra and a window of 46,415 tokens. PrefixSummary and Window
  both gave the right answer with one `search` and one `zoom`. The error of the estimate of each call was -4.6 % to
  +6.8 % with PrefixSummary. With Window, it was -4.4 % to +0.2 %. The first call had no counts, and from the second
  call the counts gave about 90 % of the estimate.
- Case 2 failed first. Twelve turns each held 4,500 Yi characters, with deepseek-flash, the Window strategy and the
  default limits (100,000 tokens). Of 30 requests, 19 had more than 100,000 prompt tokens, at most 138,620. The code
  before 8.5 gave the same result: 9 of 16 requests, at most 130,531.
- The cause was the window part of the strategy, not the tail. The tail held about 2 old turns, in tokens. The window
  part held the 7 turns before them, in its budget of 40,000 characters. The limit counts that budget at the ratio,
  and the ratio was at its floor of 1.0. But 40,000 Yi characters are about 107,000 tokens. So no limit of the tail
  could keep such a request below 100,000 tokens. D6 is the fix.
- With D6, case 2 passes in two runs, and both answered 12. With the first input, the model replied with no cell. The
  most was 89,764 tokens, and from turn 6 each request had about 89,760. With an input that asks for a cell in each
  turn, the most was 95,209 (31 requests).
- But an error of a count gives this margin. The first request of a session had the system text (33,165 characters of
  prose) and 4,500 new Yi characters. The new tokens went to these pieces by their characters, so the system piece
  got 19,083 tokens. Its true count is about 8,000: the request had 22,011 tokens, and the Yi text alone is about
  13,200. So the tail was about 11,000 tokens smaller than with a true count.
- A third run took 10,500 tokens of this margin away with `--context-tokens 110500`. Then the tail is about the tail
  of a true count at 100,000 tokens. The answer was 12 again, but 12 of 29 requests had more than 100,000 tokens, at
  most 119,429.
- 11 of these 12 requests are the second step of a turn. That step holds the new Yi text three times. It is in the
  request of the person, in the message of the first step, and in the code of the cell. New text counts at the floor
  ratio of 1.0 (C3), and Yi has 0.34 characters for each token. So the estimate of these steps was 26 % to 30 % low.
- Case 3 passes. The Yi run of rule 8 used Window, a budget and a `maxObservation` of 2,000,000, and
  `--context-tokens 10000000`. The provider refused one request of 1,203,545 tokens. The lesson was `WindowAndRatio`,
  and the result was `CalledAgain`. The call again had an estimate of 607,371 for 606,325 tokens (+0.2 %). The
  counts gave 605,481 of these tokens, so assumption A1 held for this request.

**Open items.**

- New dense text in the open turn counts at the floor ratio (C3), and it can pass the limit (case 2, third run). Three
  changes can help. The completion tokens of a reply can give the count of its code and its text. A text that holds a
  known piece, for example a quoted message of the person, can count that piece at its count. The new tokens of a
  request can go to its new pieces by the kind of their text, not only by their characters.
- The split by characters gave the system piece 19,083 tokens in place of about 8,000 (case 2). A count never changes
  (I2), so the error stays for the whole session. It makes the tail smaller, which is safe, but it hides other errors.
- The open turn of the memory tree and of the prefix summary counts characters (D6). Dense text of earlier steps of
  the open turn takes its characters there.
- The frames of the messages of the tail are not in the sizes of the turns. Each record of the history adds about
  290 characters of frames and of the reminder of the output fields. The rest of `FixedChars` covers them for a short
  tail. A long tail of short records can need a count of them.
- The sizes of a turn change one time, after the next call: the pieces of its last step get counts only then. The
  prefix summary follows the stored links first (finding 3 of the review of 2026-12-09). So a stored summary stays in
  use.
- `OverflowLesson` does not give the new counts of an overflow. The next `Counted` shows their effect.
