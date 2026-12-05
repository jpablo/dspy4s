# Code harness: context management in eight harnesses

Status: research, 2026-12-03. This document answers aspect 2 of
[CODE_HARNESS_DESIGN_SPACE.md](CODE_HARNESS_DESIGN_SPACE.md), "Context engineering": what the model sees at each step,
and at what cost. It adds opencode and Claude Code to the harnesses of [CODE_HARNESS.md](CODE_HARNESS.md), section 2.
It also states what dspy4s does now. It makes no decision. Section 7 lists the questions for the redesign.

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
- **The usual strategy is a prefix summary with a verbatim tail.** pi, opencode, Codex (local), deepseek-harness,
  atc and Claude Code all replace the old part of the conversation with one summary, and keep a recent part word for
  word. The size of the tail is a budget in tokens (Codex 20,000; pi 20,000; opencode 2,000 to 15,000; deepseek-harness
  16% of the window; atc 20% of the window).
- **Compaction runs only when the context is nearly full.** The trigger is a share of the window or the window minus
  a reserve: 80% (atc, deepseek-harness), 90% (Codex), the window minus 16,384 tokens (pi), the window minus 20,000
  tokens (opencode), the window limit (Claude Code). Before the trigger, the model sees the whole conversation.
- **Only uniichat summarizes each message at once.** It is a chat that never ends, and its summary tree is the model
  of the dspy4s memory tree. uniichat is also the only harness whose model never sees an old message in full.
- **Cheap steps come before the summary.** deepseek-harness cuts long old tool results with no model call, and then
  measures again. opencode can clear old tool outputs (off by default). All harnesses cut a large tool output when it
  arrives.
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
| uniichat | All messages forever, and a tree of summary nodes | Each new message, in the background | None | A cheap model (`compactor`, default `claude-api:haiku-5.5:high:slow`) | Only the messages of the open call. Each older message shows as a line of at most 512 bytes |
| deepseek-harness | An append-only event log; the "surface" is a projection where an event replaces a range and must cite each hidden event | min(80% of the window, window minus output minus 65,536), before each step; on a model switch; on an overflow | A cut of each old tool result over 8,192 code points to its head and tail, with no model call; then a new measure | The conversation model, or a separate summary model; 8 fixed sections | A tail of 16% of the window; a call and its result stay together |
| Codex | Live items in memory; an append-only rollout JSONL; SQLite for metadata | min(configured limit, 90% of the window) before or during a turn; a hard cap at 95%; `/compact` | None | Remote (default for OpenAI): the server returns an opaque, encrypted item. Local: the same model with `compact/prompt.md` | The user messages, newest first, up to 20,000 tokens (local) or 64,000 (remote) |
| tacit | Not applicable: the host agent owns the context | | | | |
| opencode | SQLite rows of messages and parts | The window minus a reserve (default min(20,000, max output)), from the usage of the provider; an overflow error; `/compact` | Optional prune of old tool outputs (off by default) | A hidden `compaction` agent, the session model unless set; a fixed Markdown template that merges the earlier summary | A tail of 25% of the usable window, from 2,000 to 15,000 tokens |
| Claude Code | A JSONL transcript per session in `~/.claude/projects/` | At the limit of the window (on a 1M model with `auto`, near 400K); `/compact [instructions]`; also when the session is idle | "Tool-result clearing" is named but not described | Not documented | Not documented. After the summary, it loads again: CLAUDE.md, the memory, the 5 newest changed files, and the bodies of the skills in use |

### 3.2 The detail, the outputs, the choice and the subagents

| Harness | Old detail on disk | The model gets it back | Large tool output | User choice | Subagent context |
|---|---|---|---|---|---|
| atc | No: the compacted history replaces it | No. A note tells the model to ask the person or read the file again | Cut at 40,000 characters: the first 2/3 and the last 1/3 | Numbers only | No subagents. `chat()` is one call with no history |
| pi | Yes, in the session file | Only through bash: `PI_SESSION_FILE` names the file. Nothing tells the model to read it | 2,000 lines or 50 KB. bash keeps the end and writes the full output to a temp file; read gives an offset | Numbers, and extensions that cancel a compaction, give their own summary, or change the messages before each call | Example extension only: a new process with the task and no history; only the last text comes back |
| uniichat | Yes, all of it | Yes: `zoom(id, n)` opens a line into its halves, `zoom(id, 1)` gives the message, `zoom("Name")` the log of an agent. The prompt says to zoom before a guess | Head and tail over 30,000 characters; the full text stays in the log, and read gives pages | The models only; the sizes are constants | The view of the chat and its own full log; the parent gets a message that ends with `zoom("Name")` |
| deepseek-harness | Yes, in the log | Only with the opt-in package `tool-session-query`; the base bundle does not mount it | Over 12,500 tokens, the full text goes to a file; the model gets the head, the tail, the path and a hint | Numbers, the summary model, a table per model; `CompactionEngine` is a service with one implementation | `spawn` starts empty; `fork` copies the log up to the last turn end; the last text comes back |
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

The eight harnesses use five families of strategies. The first two are the common ones.

| Family | Harnesses | What the model sees | Cost |
|---|---|---|---|
| Full conversation, then a prefix summary | pi, opencode, Codex (local), deepseek-harness, atc, Claude Code | All of the conversation until the window is nearly full; then one summary and a recent tail | One summary call at a time; each compaction breaks the cache |
| Replace with a citation | deepseek-harness (its form of the family above) | A surface where each summary or cut names the events that it hides | The same; the log can always rebuild the history |
| A summary on the server | Codex (remote, the default for OpenAI) | An opaque item that only that provider reads | No local control of the summary |
| A fresh window and tools to read the past | Codex (`token_budget`, off by default) | The first context and the kept items; the history tools give the rest | The model must call the tools |
| A tree of summaries with zoom | uniichat, dspy4s | Each old message as one short line, and `zoom` for the full text | A summary call for each long message, in the background |

These techniques do not depend on the family:

- **Cut a large output when it arrives**, and keep the full text in a file with a hint (pi, opencode,
  deepseek-harness, Claude Code).
- **Cut old tool outputs before a summary**, with no model call (deepseek-harness, and opencode with `prune`).
- **Keep the messages of the person word for word** after a compaction (Codex), or a note of the task (atc).
- **Keep facts that a summary loses** in a list: the files read and changed (pi), the files to load again (Claude
  Code).
- **Refuse a summary that is not smaller** than its source (atc, deepseek-harness).
- **Update the earlier summary** in place of a new one from the start (pi, opencode, deepseek-harness).
- **Add a change of the instructions at the end** as a diff, so the cached start stays (pi, Codex, deepseek-harness,
  opencode v2).
- **Compact and retry once after an overflow error** (pi, deepseek-harness, opencode).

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
  (`CA/extensions/types.ts:785-795,885-898`).
- bash writes the full output to `$TMPDIR/<prefix>-<hex>.log` and gives the path (`CA/tools/bash.ts:255,339-352`).

### 5.3 uniichat

- Node (0, i) is message i, and node (l, i) merges (l-1, 2i) and (l-1, 2i+1) (`Memory.ts:7-9`). A node has at most
  512 bytes (`Memory.ts:142`).
- The builder starts when a message arrives, with at most 64 jobs at a time (`Memory.ts:143,430-443`). A line that is
  too long gets up to 5 tries (`Memory.ts:144`).
- The view takes a new leaf for each message. Over 128,000 bytes, it merges pairs down to half, the oldest detail
  first (`Memory.ts:145-147,837-862,897-960`).
- No old message shows in full, not even the last reply (`Tools.ts:150-163`). The prompt tells the model to zoom
  before it guesses (`prompt.txt:39-42`).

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
- A tool result over 12,500 tokens goes to a file, with the head, the tail, the path, and "Use read with
  offset/limit, or grep this path" (`spill/spill-policy/src/index.ts:99-127`).

### 5.5 Codex

- The rollout `~/.codex/sessions/YYYY/MM/rollout-<ts>-<thread_id>.jsonl` is append-only, and keeps the full tool
  outputs (`rollout/src/recorder.rs:82`; `core/src/context_manager/history.rs:518`).
- The limit is min(the configured limit, 90% of the window) (`protocol/src/openai_models.rs:534-545`). A compaction
  after the turn is off by default (`config/src/config_toml.rs:189-193`).
- Three implementations: the remote compaction for OpenAI and Azure (`model-provider/src/capabilities.rs:34-41`), the
  local summary (`core/src/compact.rs`), and the fresh window of `token_budget`
  (`core/src/compact_token_budget.rs:16-69`).
- After a compaction, the harness puts the canonical context back before the last message of the person
  (`core/src/compact.rs:646-695`).
- Each section of the world state has a SHA-1 fingerprint. A change adds a diff message
  (`context/world_state/mod.rs:352-361,497-517`).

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

These facts come from the code on `main` at 4ea2f819, and from the review of session 3e49e531.

- **The strategies.** `trait ContextStrategy` (`modules/harness/src/main/scala/dspy4s/harness/Context.scala:83`) has
  two implementations: `Window` and `MemoryTree`. `StrategyName.PrefixSummary` has no code, and a session with it
  fails at the start (`WorkRuntime.strategyOf`).
- **The choice.** Each work session of the person gets the memory tree (`WorkRuntime.config`), and the controller too
  (`Controller.scala:78`). Only `start(goal, scope, strategy)` of the controller and the program API choose a
  strategy. The person cannot choose one.
- **The limits.** A projection has a budget of 40,000 characters (`HarnessLimits.budget`). The view of the memory tree
  has at most 100,000 more (`MemoryTree.DefaultViewChars`). An observation has at most 4,000 characters
  (`HarnessLimits.maxObservation`). The harness counts characters, not tokens.
- **The memory tree.** The open turn shows in full. Each message of an earlier turn shows as one line of at most 512
  bytes (`MemoryLine.MaxBytes`). A longer message gets a `compress` line from the first 16,000 characters
  (`MemoryTree.MaxSource`). `zoom(ref)` gives the full text. The summary calls run in a background builder.
- **The difference from the other harnesses.** dspy4s summarizes each long message when its turn ends, also when
  the window has much room. The prefix-summary harnesses show the whole conversation until the window is nearly
  full. In session 3e49e531, the view used less than 4 KB of its 100,000 characters, but the list of 104 models was
  already one line.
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
   The [memory study](CODE_HARNESS_MEMORY.md) looks at how the agent can find the right reference before it calls `zoom`.
7. **How does the prompt cache stay?** A compaction always breaks the cache, so it must be rare. A change of the
   instructions goes at the end.
8. **Does the memory tree change for the controller?** For example: show a long message in full while the view has
   room, or say in the line what it leaves out ("the output lists 104 models; zoom 0.6 gives the names").
