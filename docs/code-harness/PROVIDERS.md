# The providers and the models of the client: a proposal

Status: built, 2026-12-03. The user asked for this feature on 2026-12-03 and took the choices of section 11 on the
same day. The code has steps 1 to 7 of section 12. Section 14 gives the differences between the code and this spec.
Section 15 (2026-12-03, after the live session 0bac937d) gives the rules of `nativeReasoning`: built on 2026-12-03.
Section 15.5 gives the differences between the code and section 15.

Now a person sets the model in `~/.dspy4s/harness/.env`, and changes the model with an edit of that file and a new
start. This spec gives a model with three parts:

- A person keeps more than one **provider**: an endpoint with a key. Each provider has **models**.
- The person **enables** some providers and some models. Only the enabled models show in the lists and in the picker.
- In a session, the person changes the model by its name, for example `/model deepseek-flash`. The client finds the
  provider of that model.

The model of a session can use the same commands through `command(line)`, with limits (section 7).

## 1. Goals

- Commands of the client add, change and remove providers. A person does not edit a file by hand.
- A session changes its model with one command, also in the middle of a turn. The next call uses the new model.
- The name of a model is enough when only one enabled provider has it.
- The journal records the provider and the model of each change, and never a key.
- A key never goes through the model of a session, and no command of the sandbox can read it.

## 2. What the code has now

- **One file for the settings.** At each start, the client reads `~/.dspy4s/harness/.env` (`EnvFile`). It uses
  `OPENAI_BASE_URL`, `OPENAI_API_KEY`, `DSPY_MODEL`, `DSPY_NATIVE_REASONING`, `DSPY_REASONING_EFFORT`,
  `DSPY_CONTEXT_WINDOW`, `DSPY_SUMMARY_OPTIONS` and `DSPY_EXCHANGES`. A variable of the process wins over the file,
  but the base URL and the key always come from the same place (`EnvFile.merge`).
- **One model for the process.** `Cli.session` makes one `LanguageModel` (`Cli.modelOf`) and puts it in the
  `RuntimeContext`. Each call to the policy, each goal check, each `llmQuery` and each summary of the memory uses it.
- **The model name of a session is only a label.** `SessionConfig.model` is a `ModelChoice(model, options)`. The kernel
  has `ChangeModel` and `ModelChanged`, and `/reasoning LEVEL` uses them (CLI_SCREEN.md, 14.4). But
  `HarnessEffects.ask` reads only `options`. A change of the name changes no request.
- **A program call and its children get the name of the process model.** `Harness` gives them
  `ModelChoice(modelName, Map.empty)`, so they have no effort option.
- **The facts of the model come from the endpoint.** At the start, a daemon thread reads `GET <base>/models`
  (`ModelFacts.fetch`) for the context window and the effort levels.
- **One fixed header.** `OpenAiClient` sends only `Authorization: Bearer <key>`, also with an empty key. So a
  provider that needs another header, or that reads the key from another header, does not work.
- **A cell can run some client commands.** `command(line)` runs a view or a change (`ModelCommands`), and
  `ClientCommand.kindOf` gives the kind of each line. The guard asks the person before a change.
- **The sandbox closes `.env` by its name** (`Layout.secretNames`), in the Seatbelt profile and in the Linux profile.

So the largest change is in the host: it must find the `LanguageModel` of the model of a session at each call.

## 3. The terms

- **A provider** is an endpoint with an OpenAI-compatible API, a key, and a set of models. Its name is the name of its
  file (section 4). A name has lower-case letters, digits, `.`, `_` and `-`, and starts with a letter or a digit. So a
  name has no `/`.
- **A model entry** is a model id of a provider, with the settings of that model and an `enabled` flag. The id is the
  text that a request sends in its `model` field. An id can hold `/`, for example `Qwen/Qwen3-32B`.
- **The listed models** of a provider are the ids that its `GET /models` gave at the last refresh. The cache keeps them
  (section 4.2).
- **The known models** of a provider are its listed models and the ids of its model entries. So a model that the
  endpoint does not list, for example on an endpoint with no `GET /models`, is known when the person adds it.
- **The enabled models** of a provider are the entries with `enabled: true`. A provider also has an `enabled` flag.
- **The visible models** are the pairs (provider, model) where the provider is enabled and the model is enabled. The
  lists, the picker, Tab and the name search of `/model` use only the visible models.
- **A pair** is a provider name and a model id. Its **full name** is `provider/model`, for example
  `deepseek/deepseek-flash`.
- **A model name** is the text that a person types to name a model: a model id, a full name, or the end of an id after
  a `/`.

### 3.1 The name search

`find(name, pairs)` gives the pairs of `pairs` that `name` matches. A name matches the pair (p, m) when one of these
is true:

- `name` is `m`;
- `name` is `p/m`;
- `m` ends with `/` and `name`. So `Qwen3-32B` matches the id `Qwen/Qwen3-32B`.

The result of a search:

- One pair: the search found it.
- No pair: an error with the hint `/models --all`. `/model` says `No enabled model is named NAME.`, and `/models
  enable` and `/models disable` say `No known model is named NAME.` The error gives at most three close names of the
  set of the search, after `Close names:`. A close name is a pair whose id or full name is at most `n / 3` edits
  (Levenshtein) from the name, with `n` the length of the name. The fewest edits come first, and the full name orders
  a tie. For the known models, a name `PROVIDER/ID` with a provider that exists also gets the hint
  `/models add PROVIDER ID` (the live session 3e49e531, 2026-12-03).
- No visible pair, and one known pair: the error `P/M is not enabled.` with the lines that make the pair visible:
  `/models enable P/M`, `/providers enable P`, or both.
- Two or more pairs: the error `NAME names more than one model:`, and the full names of the pairs, in order.

The search has no order of preference. An exact id and a full name have the same weight. So the rule is the same for
each kind of name, and the error tells the person the full name to type.

`/model` searches the visible models. `/models enable` and `/models disable` search the known models of each provider,
also of a provider that is not enabled.

## 4. The files

The files are in the home folder, not in the root of the host. So a run with another `--root` finds them, as it finds
`.env` now. Each file is JSON, read and written with a `Schema` codec (section 11, choice 1). A write goes to a
temporary file first, and then a move replaces the old file. So a reader never sees half a file.

| File (in `~/.dspy4s/harness`) | Holds                                         | Changed by              |
| ----------------------------- | --------------------------------------------- | ----------------------- |
| `providers/NAME.json`         | one provider: its URL, its key, its entries   | `/providers`, `/models` |
| `cache/models/NAME.json`      | the listed models of a provider, and the time | a refresh               |
| `settings.json`               | the default model                             | `/models default`       |

### 4.1 A provider file

```json
{
  "url": "https://api.deepseek.com",
  "key": "FAKE-KEY",
  "enabled": true,
  "models": {
    "deepseek-flash": {
      "enabled": true,
      "nativeReasoning": true,
      "options": { "reasoning_effort": "low" },
      "summaryOptions": { "reasoning_effort": "none" }
    },
    "deepseek-chat": { "enabled": false }
  }
}
```

- `url` is the base URL. `key` is the key. In place of `key`, `keyEnv` can name a variable of the process that holds
  the key, for example `"keyEnv": "DEEPSEEK_API_KEY"` (section 11, choice 2). A file with both is an error. A file with
  neither has no key, and the requests have no `Authorization` header.
- `headers` gives more headers for each request of the provider, for example `{ "OpenAI-Project": "FAKE-PROJECT" }`.
  `headersEnv` names a variable of the process for the value of a header, for example
  `{ "CF-Access-Client-Secret": "GATEWAY_SECRET" }` (section 11, choice 10).
  - A provider with no key can give the key in a header. For example, `{ "api-key": "FAKE-KEY" }` is for a provider
    that reads the key from `api-key`, with no `Bearer`.
  - The names of the headers have no difference of case. A name in both fields is an error.
  - With `key` or `keyEnv`, a header `Authorization` is an error, because the key gives that header.
  - A header `Content-Type` is an error, because each body is JSON.
- The file has the mode `0600`, so only the owner can read it. The client sets the mode at each write.
- `models` is an object, so each id comes once in a provider.
- The fields of an entry:
  - `enabled`: the flag of section 3. The default is `false`.
  - `nativeReasoning`: the model has native reasoning (was `DSPY_NATIVE_REASONING`). The values are `true`, `false`,
    and no field. No field tells that the value is not known yet, and it works as `false` (rules 11 to 13).
  - `options`: the option bag of a new session with this model (was `DSPY_REASONING_EFFORT`). With native reasoning
    and no `reasoning_effort`, a new session gets `low`, as now.
  - `summaryOptions`: the option bag of each summary of the memory (was `DSPY_SUMMARY_OPTIONS`). With native
    reasoning and no `summaryOptions`, a summary sends the effort `none`, as now.
  - `window`: the context window in tokens. It wins over the endpoint (was `DSPY_CONTEXT_WINDOW`).
  - `images`: the model takes images, so `llmQueryImages` sends them (CODE_HARNESS_DESIGN.md 9, choice 24). No field
    gives `true` for `api.openai.com` and `false` for each other address. The client never writes it.
- The name of the provider is not a field. So a file name and a name in the file cannot differ.
- A file that does not read, or that fails the checks of this section (`ModelCatalog.problems`), gives no provider.
  The catalog keeps it in `broken`, with the path of the file and its problem (2026-12-08). Each command and each
  call for that name gives the error `The file of the provider lab fails the checks: PATH: PROBLEM. Fix the file, or
  type /providers remove lab to delete it.` So `/providers url`, `/providers key`, `/models refresh` and `/model` name
  the file and its problem, and not `does not exist`. `/providers remove NAME` deletes such a file, as it deletes a
  good one (6.3, rule 9). `/providers add NAME` and the import of section 9 do not write over it.

### 4.2 The cache

```json
{
  "fetched": 1796290000000,
  "models": [{ "id": "deepseek-flash", "window": 1048576, "levels": ["low", "high", "max"] }]
}
```

- A refresh reads `GET <url>/models` with the key of the provider, as `ModelFacts.fetch` does now. It keeps the id, the
  window and the levels of each entry of `data` (`ModelFacts.parse`).
- The cache holds no key. A person can delete it, and the next refresh makes it again.
- A failed refresh keeps the old cache, and the command gives the error.

### 4.3 The settings file

```json
{ "defaultModel": { "provider": "deepseek", "model": "deepseek-flash" } }
```

The default model is a pair, not a model name. So a new provider with the same id does not change the default.

## 5. The rules

Each rule is a law of the tests (section 12).

1. **A refresh changes only the listed models.** It does not enable a model, and it does not change a session, an
   entry or the default.
2. **The `enabled` flag changes only what a person can pick.** When a person disables a model that a session uses, the
   session keeps it, and its calls still work. `/model` marks it `(not enabled)`.
3. **A session records the pair, not the name.** `/model NAME` sends `ChangeModel` with the pair that the search
   found. When another provider gets the same id later, the session does not change.
4. **The same model sends nothing.** `/model NAME` with the pair of the session sends no command, and says
   `The session already uses deepseek/deepseek-flash.`, as `/reasoning` does now.
5. **The journal holds no key and no URL.** At each call, the host reads the provider of the pair from its file. So a
   new key or a new URL applies to the next call of each session, also of a session that opens again.
6. **A provider that is gone gives an error, not another model.** When the provider of a session has no file, or the
   file has no entry for the model, the next call fails with `The provider deepseek has no model deepseek-flash. Type
   /model to pick another model.` The client never picks another model by itself.
7. **A new model applies to the next call.** This is also true in the middle of a turn, as for the effort now. The
   options of the session become the `options` of the new entry. The effort of the session stays when the new model
   has that level.
8. **A child and a rollout start with the model of their parent.** They get the whole `ModelChoice` of the parent,
   with its options.
9. **The default is visible, or there is no default.** `/models default NAME` searches the visible models.
   `/models disable` and `/providers disable` refuse to hide the default, and `/providers remove` refuses to remove
   it, with the hint to set another default first.
10. **A new session gets the default.** When the default is not visible, for example after an edit of a file by hand,
    the session starts with no model, and the client says so. Each call then fails with the hint of `/model`.
11. **No command changes `nativeReasoning`.** The value tells what the model does, so it is not a preference of a
    person. A person corrects it in the provider file. `/models enable` and `/models add` make an entry with no
    `nativeReasoning` field. An entry with no field works as `false`: the prompt asks for a section `reasoning`, and
    the request sends no effort.
12. **A reply fills a value that is not known, one time.** A reply proves native reasoning when its usage has more
    than 0 reasoning tokens, or when it has a reasoning text. Each call of a session counts. When the entry of the
    model has no `nativeReasoning` field, the client writes `"nativeReasoning": true` in the provider file, and the
    journal of the session records it. The next call of each session uses native reasoning (rule 7).
13. **The client never changes a value of the file.** When the entry says `false` and a reply proves native reasoning,
    the client only tells the person, one time in each session. When the entry says `true` and the provider refuses
    the effort, the error of the call names the file and the entry to correct. A reply with no reasoning proves
    nothing, so it changes nothing.

## 6. The commands

Three commands, one for each place of section 4. `/model` changes a session. `/models` and `/providers` change files,
so a change shows in each client and in each session.

### 6.1 `/model`

- `/model` shows the pair of the session, its options, and the visible models of each provider. The rich console
  shows a picker, as `--resume` does (section 12, step 6).
- `/model NAME` changes the model of the session (rules 3, 4 and 7). It prints
  `The model is now deepseek/deepseek-flash. The next step uses it.`
- When the cache has no entry for the new model, `/model NAME` runs a refresh of its provider first (2026-12-08), as
  the start does for the model of the session (6.4). So rule 7 and the footer use the levels of the list. Before, such
  a model had no levels until `/models refresh`. When the cache still has no entry after the refresh, the text gets a
  note with the result of the refresh: `The refresh of the provider b failed: .... The cache has no entry for b/m4, so
  /reasoning takes the common levels.` A cell that runs `/model NAME` gets the refresh in the action, after the
  approval, because the check runs no refresh (7). The law `/model: NAME with no cache entry refreshes its provider
  first, so the levels of the list apply (6.1)` holds the rule.
- Tab completes the full names and the ids of the visible models.

### 6.2 `/models`

- `/models` lists the visible models, in a group for each provider, with the window and the levels from the cache.
- `/models --all` lists each known model of each provider, with its state: `enabled`, `not enabled`, and
  `not listed` for an entry that the last refresh did not list.
- `/models enable NAME...` and `/models disable NAME...` change the flags (rules 2 and 9).
- `/models add PROVIDER ID` adds an entry by hand and enables it, for a model that the endpoint does not list. It
  takes two words, so an id with `/` is not a problem.
- `/models refresh [PROVIDER]` reads `GET /models` of one provider, or of each enabled provider (rule 1).
- `/models default NAME` sets the default model of a new session (rule 9).

### 6.3 `/providers`

- `/providers` lists each provider: its name, its URL, `enabled` or `not enabled`, the count of enabled models, the
  time of the last refresh, `key set`, `key from VARIABLE` or `no key`, and the names of its headers. It never shows
  a key or the value of a header.
- `/providers add NAME URL` makes the file of a new provider. In the line editor, it asks for the key on a masked line.
  Then it runs a refresh, and the person picks the models to enable.
- `/providers key NAME` asks for a new key on a masked line. `/providers key NAME env VARIABLE` sets `keyEnv`.
- `/providers url NAME URL` changes the URL.
- `/providers header NAME HEADER` asks for the value of a header on a masked line, and puts it in `headers`.
  `/providers header NAME HEADER env VARIABLE` puts the header in `headersEnv`. `/providers header NAME HEADER remove`
  removes the header from both fields.
- `/providers enable NAME` and `/providers disable NAME` change the flag (rule 9).
- `/providers remove NAME` asks for a confirmation, and then deletes the file and its cache (rule 9). It also deletes
  a file that fails the checks of 4.1, so the person does not have to delete it by hand.
- `/providers import` imports the `.env` files (section 9).

A masked line shows `*` for each character, and it does not go into the history file of the editor. The plain console
and the script mode have no masked line. There, `/providers add` makes a provider with no key, and
`/providers key NAME` gives the error `Type the key in the line editor, or use /providers key NAME env VARIABLE.`
`/providers header NAME HEADER` gives the same error, with `/providers header NAME HEADER env VARIABLE`.

### 6.4 The start of the client

- A new session and the controller start with the default model (rule 10).
- `--model NAME` gives the model of a new session for one run. With `--session` or `--resume`, the client sends
  `/model NAME` to the session after the open.
- The facts of the session model come from the cache. When the cache has no entry for it, a daemon thread runs a
  refresh of that provider, as the start reads `GET /models` now. The start does not wait for it.
- `DSPY_EXCHANGES` and `NO_COLOR` stay variables of the process. The client does not read `.env` anymore.

## 7. The model of a session and the commands

A cell runs the commands with `command(line)`. `ClientCommand.kindOf` gives these kinds:

| Line                                                            | Kind                              |
| --------------------------------------------------------------- | --------------------------------- |
| `/model`, `/models`, `/models --all`, `/providers`              | view                              |
| `/model NAME`                                                   | change: the guard asks the person |
| `/models` with `enable`, `disable`, `add`, `refresh`, `default` | change: the guard asks the person |
| each `/providers` line with a word after it                     | person only                       |

The text of a person-only line: `only the person changes a provider. Tell the person to type /providers ...`. So the
model can read each list and change the model of its own session, but no key goes through the model. A view never
shows a key. The manual of the commands (`command(line)` in the API reference) lists the new lines.

Before the guard asks the person, the harness checks a change line with `ClientCommands.check`. The client runs the
pure part of the line on its files: the search, the edit of the catalog or the level, with no write, no refresh and no
command. A line with an error fails at once in its cell, with no record and no approval. In the live session 3e49e531
(2026-12-03), `/models enable` with a name that no provider knew asked the person first, and failed after `/allow`.

## 8. Security

- **The sandbox closes the provider files.** With the default root, the sandbox closes the root of the host, so a
  command cannot read `~/.dspy4s/harness`. With another root, it does not. So the secret paths of the home folder
  (`Layout.secretsUnder`) get `.dspy4s/harness/providers` and `.dspy4s/harness/.env`, in the Seatbelt profile and in
  the Linux profile. The MCP server uses the same list.
- **The mask knows each key and each value of a header.** Each value of a header is a secret, because a header can
  hold a key. The `Secrets` of the client get these values of each provider at the start, and the value of
  `/providers add`, `/providers key` and `/providers header` at once. So a key that a reply or an output holds shows as
  a mask in the journal, in the exchange file and on the screen.
- **The key and the headers go only to their own URL.** A provider sends them only to its `url`, and a refresh uses
  the same URL and the same headers. This keeps the rule of `EnvFile.merge`.
- **No key and no value of a header in the journal, the cache, the settings file or the history file.**

## 9. The import of the `.env` files

The client stops the use of `.env` (section 11, choice 3). The first start with no `providers` folder imports the
files once, and prints one line for each provider that it made. `/providers import` runs the same import later.

- Each `~/.dspy4s/harness/.env.NAME` gives the provider `NAME`. `~/.dspy4s/harness/.env` gives the provider `default`.
- `OPENAI_BASE_URL` gives `url`, else the default URL of the OpenAI client. `OPENAI_API_KEY` gives `key`.
- `DSPY_MODEL` gives one enabled entry, with `nativeReasoning`, `options`, `summaryOptions` and `window` from the other
  variables of the file. `DSPY_NATIVE_REASONING=true` gives `true`, `false` gives `false`, and no variable gives no
  field (rule 11).
- When `.env` has the same URL and the same key as a `.env.NAME`, it gives no provider. Its `DSPY_MODEL` becomes an
  entry of `NAME`, and that pair becomes the default.
- Else the default is the model of `.env`. With no `.env`, there is no default, and the client says so.
- The import skips a name that has a file already. It does not delete the `.env` files. It ignores `DSPY_EXCHANGES`,
  because that variable stays a variable of the process.

For example, `.env.deepseek` and `.env.lab`, and a `.env` that is a copy of `.env.deepseek`, give two providers,
`deepseek` and `lab`, and the default `deepseek/<the model of .env>`.

## 10. How it works

1. **Kernel.** `ModelChoice` gets the field `provider: String = ""`. A journal from before this change has no
   provider, so it decodes with `""`. The default must not change later, because the JSON codec leaves out a field
   with its default value (CODE_HARNESS_DESIGN.md, 8.1). For such a choice, the host finds the pair with the name
   search over the visible models, at each call. `ChangeModel` and `ModelChanged` stay as they are.
2. **The catalog (a new pure part of harness-host).** The types `ProviderFile`, `ModelEntry`, `ListedModels` and
   `Settings`, and the functions `known`, `visible` and `find`, with no IO. The IO is a small layer: read, write with a
   move, the mode `0600`, and the import.
3. **The client of the endpoint (lm).** `OpenAiClient` gets a field `headers: Map[String, String] = Map.empty`. It
   sends them with each request and each stream, and it sends `Authorization` only when the key is not empty. The
   refresh (`ModelFacts.fetch`) sends the same headers.
4. **The resolver (harness-host).** `ModelResolver.of(choice): Either[String, LanguageModel]` reads the provider of the
   pair, and makes an `OpenAiLanguageModel` with its URL, its key, its headers and the capabilities of the entry. It
   keeps the model of each pair, and makes it again when the modification time of the provider file changes. So two
   clients of the same home folder see each change.
5. **The calls (harness, harness-host).** The call to the policy, the goal check, `llmQuery`, the summaries of the
   memory and the builder take the model of the session from the resolver at each call, and put it in their
   `RuntimeContext`. A failure of the resolver is the failure of that call (rule 6). A child and a rollout get the
   `ModelChoice` of their parent (rule 8). The call to the policy, the goal check and `llmQuery` also send the options
   of the `ModelChoice`, for example `reasoning_effort` (since 2026-12-08 for `llmQuery`).
6. **The facts (CLI).** `ModelFacts` comes from the cache entry of the pair and from the `window` of the entry. The
   footer, `/reasoning` and `/status` read the facts of the session pair, so a new model gives new levels and a new
   window.
7. **The commands (CLI).** The lines of section 6 in `Lines`, the views in `Views`, the changes in the loop and in
   `ModelCommands`, the kinds in `ClientCommand.kindOf`, and the help text.
8. **The screen.** A `ModelChanged` with a new pair shows `The model is now deepseek/deepseek-flash. The next step
   uses it.` A change of only the options shows the text of now. The footer shows the model id, and `/config` and the
   inspector show the full name.

## 11. The choices

The user took these choices on 2026-12-03. Each item gives the option that was taken, then the option that was not
taken.

1. **JSON with the `Schema` codec.** It is the one codec of the project, and the commands make the edits. Not taken:
   TOML, which is easier to edit by hand.
2. **The key in the file, or a variable named by `keyEnv`.** Not taken: only one of the two. Also not taken for now:
   the keychain of the system.
3. **An import of the `.env` files, and then no `.env`.** `--model` replaces `DSPY_MODEL` for one run. Not taken: the
   `.env` file as a second source of the settings.
4. **The summaries and the builder use the model of the session.** Not taken for now: a separate model for the
   summaries.
5. **No alias in the first version.** The full name resolves each clash. Not taken: short names that the person
   chooses.
6. **The listed models come from a refresh, and the enabled models from the file.** A refresh runs when the person
   adds a provider and with `/models refresh`. Since then, it also runs at the start and with `/model NAME` for a model
   with no cache entry (6.1, 6.4). Not taken: a list from the endpoint at each start, or only a list by
   hand.
7. **A disabled model stays in the sessions that use it** (rule 2). Not taken: the calls of such a session fail.
8. **A provider that is gone gives an error** (rule 6). Not taken: the client picks the default model.
9. **The model of a session can read the lists, change its own model, and change the models, with the guard.** Only
   the person changes a provider. Not taken: the model also changes the providers.
10. **The headers of a provider, with values in the file or in variables (`headers`, `headersEnv`).** Each value is a
    secret, and a provider with no key can give its key in a header. The user asked for it after the first commit of
    this spec. Not taken: no headers, or a field that names the header of the key. Also not taken for now: the query
    parameters of the URL, for example the `api-version` of Azure OpenAI.
11. **The file gives `nativeReasoning`, and a reply fills a value that is not known** (rules 11 to 13, section 15).
    The user took this choice on 2026-12-03, after the live session 0bac937d. Not taken: a command that sets the value,
    because the value is not a preference. Also not taken: a client that never writes the value, and a test call at
    `/models enable`, which costs a paid call and proves nothing when the reply has no reasoning tokens.

## 12. The order of the work

The laws come first in each step, and each law fails before its change.

1. **Kernel.** `ModelChoice` with `provider`: it goes through its `Schema` with no change, and a choice with no
   `provider` field decodes with `""`.
2. **The catalog.** Property laws: the search (each result is in the set, the full name of each pair finds that
   pair when no other id makes a clash, no order of preference), rules 1, 2, 9 and 10 on the pure functions, the
   files through their `Schema`, the errors of the headers of section 4.1, and the import of section 9 with fake
   `.env` texts.
3. **The resolver and the calls.** With two fake endpoints: after `ChangeModel`, the next call to the policy goes to
   the URL of the other provider with its key; a new key in the file applies to the next call; a provider that is
   gone gives the error of rule 6; a child gets the model of its parent; a summary uses the model of the session; each
   call and each refresh sends the headers of the provider; a provider with no key sends no `Authorization` header;
   the exchange file shows a mask for the value of each header.
4. **The sandbox.** A command cannot read a file in `providers`, with the default root and with another root, in the
   Seatbelt profile and in the Linux profile.
5. **The commands.** Each line of section 6 in the plain console, the kinds of section 7, the masked line with no
   history, Tab, `--model`, and the start with no default.
6. **The picker of `/model`** in the rich console.
7. **The rest.** The mutants, the nodes of the blueprint, the pages `terminal-client.md` and a new page on the
   providers in `site/docs/harness`, and the scripts of `scripts/live` that check `DSPY_MODEL`.
8. **A live run.** Two providers, a change of the model in the middle of a session, and the exchange file of the
   session shows the URL of each call.

## 13. For later

- Aliases that the person chooses (choice 5).
- A separate model for the summaries and for the builder (choice 4).
- A model name for a session that the controller starts.
- Other kinds of API, for example the Anthropic API. A provider file would get a field `api` with the default
  `openai`.
- The keychain of the system for the keys (choice 2).
- The query parameters of the URL, for example the `api-version` of Azure OpenAI (choice 10).
- `/models` shows the value of `nativeReasoning` of each entry: `native`, `prompt`, or `not known` (section 15).

## 14. What the code changed

The code follows this spec, with these differences and additions:

- **Rule 7.** A new model keeps the effort of the session only when the options of its entry have an effort. So a
  model with no effort gets no effort. The levels of the new model are the levels that `/reasoning` takes for it:
  `none`, and the levels of the cache, or `low`, `medium` and `high` when the cache lists no levels for it
  (`ModelFacts.choices`).
- **`/providers add`.** After the add, the client runs a refresh and prints a hint: `/models --all` and
  `/models enable NAME`. The person does not pick the models in the same command.
- **The plain console.** `/providers add` makes a provider with no key, as section 6.3 says. `/providers key` and
  `/providers header` with no `env` give the error of section 6.3.
- **The masked line.** JLine gives a masked read no history line, so the client needs no code of its own for the
  history (`EditorConsole.secret`). Prints of other threads wait while the picker of `/model` has the terminal
  (`ClientConsole.onTerminal`).
- **The root model.** The `RuntimeContext` of the host holds a model that always fails (`NoModel`). Each call takes
  the model of its session from the resolver, so a call that does not do so fails at once.
- **The variables.** The client does not read `DSPY_SUMMARY_OPTIONS` and `DSPY_CONTEXT_WINDOW` of the process
  anymore. Only the import reads them, from a `.env` file. `DSPY_EXCHANGES` and `NO_COLOR` stay.
- **The errors of a provider file.** The error of a file that does not decode keeps only the words and the offset of
  the codec, because the dump of the text can show a key (`ProviderStore.placeOf`).
- **The facts.** The footer reads the provider files at most once a second. A change of a command of the client
  shows at once.
- **The names.** `ProviderConnection` is the URL, the key and the headers of a provider.
  `EnvImport.ReasoningEffort` and `EnvImport.ContextWindow` are the names of the variables of the import.
- **The pages.** `site/docs/harness/providers.md` tells the commands to a person. `first-run.md` and
  `terminal-client.md` point to it.

## 15. The native reasoning of a model

Status: built, 2026-12-03. Section 15.5 gives the differences between the code and this section.

### 15.1 Why

In the live session 0bac937d, `/models enable openai/gpt-6-luna` made an entry with no `nativeReasoning`. The client
read that entry as `false`, so each prompt asked for a section `reasoning`, and no request sent an effort. But the
model reasons on its own: each reply had 36 to 335 reasoning tokens. So the model thought two times for each step,
and OpenAI used its default effort, not `low`. No command can set the value, and the client did not tell the person.

The endpoint does not tell before a call whether a model reasons on its own. `GET /models` of OpenAI gives only the
ids. But each reply tells it, and the client already reads the two signs: the reasoning tokens of the usage
(`TokenCategory.Reasoning`) and the reasoning text of a reply (`LmOutput.reasoning`, from `reasoning_content` or
`reasoning`). The sign works in one direction only. A reply with reasoning proves native reasoning. A reply with no
reasoning proves nothing: `gpt-6.1-terra` reasons on its own, but 8 of its 12 replies in the same session had 0
reasoning tokens at the effort `low`.

### 15.2 The rules

Rules 11 to 13 of section 5. More details:

- **The value of an entry.** `ModelEntry.nativeReasoning` becomes `Option[Boolean]`, with `None` for no field. The
  codec writes `Some(false)` as `false`, so a `false` that a person wrote stays in the file after a write of the
  client. Each place that reads the value reads `None` as `false`: the model of the resolver, `startOptions` and
  `summaryOptions`.
- **The proof.** A reply proves native reasoning when the reasoning tokens of its usage are more than 0, or when the
  reasoning text of one of its outputs is not empty. For a stream, the chunks with reasoning text and the usage of the
  last chunk count. Each call of the session model counts: the policy, a summary, the goal check, `llmQuery` and the
  builder.
- **The write.** After a call that proves native reasoning, the client reads the provider file of now and changes only
  the field of that entry, only when the field is still not there. Then it writes the file with the store, with the
  mode `0600`. The resolver reads the new file at the next call, so the next call of each session sends the effort and
  asks for no section `reasoning`. The parse of the call that gave the proof does not change, because each call fixes
  its prompt form and its effort before the call (`NativeReasoning.planned`). A change in the middle of a turn is
  correct, as for `/model` (rule 7).
- **The effort.** The options of the session do not change. A call with native reasoning and no effort sends `low`
  (`NativeReasoning`), as a new session does (`startOptions`).
- **The journal.** The session whose call gave the proof records one entry with the pair, the proof, and whether the
  client wrote the file. The screen shows one of these lines:
  - `openai/gpt-6-luna reasons on its own: a reply had 335 reasoning tokens. The client wrote "nativeReasoning":
    true in ~/.dspy4s/harness/providers/openai.json.`
  - `openai/gpt-6-luna reasons on its own: a reply had 335 reasoning tokens, but
    ~/.dspy4s/harness/providers/openai.json says "nativeReasoning": false. Correct that line if the model reasons on
    its own.` This line comes at most one time for each pair in a session.
  - With a reasoning text and no token count, the proof is `a reply had a reasoning text`.
- **The refused effort.** When the entry says `true` and a call fails with an HTTP 400 whose body names
  `reasoning_effort` or `reasoning`, the error of the call ends with: `The entry openai/gpt-x in
  ~/.dspy4s/harness/providers/openai.json says "nativeReasoning": true. If the model does not take an effort, set it
  to false there.` The client does not change the file, because each provider writes this error in other words.

### 15.3 The risk

The flag has two meanings: the model reasons on its own, and the model takes `reasoning_effort` (`LmCapabilities`). A
reply proves only the first meaning. A model on a private endpoint can give a reasoning text and refuse the effort.
Then the written `true` makes each call fail, and the hint of the refused effort tells the person to write `false`.
After that, rule 13 keeps the `false`.

### 15.4 The order of the work

The laws come first in each step, and each law fails before its change.

1. **The entry.** `Option[Boolean]` through the `Schema` of the provider file: no field gives `None`, `false` gives
   `Some(false)`, and a write keeps `false`. The import of section 9 with the three forms of `DSPY_NATIVE_REASONING`.
   `/models enable` and `/models add` give `None`.
2. **The proof and the write.** With a fake endpoint: a reply with reasoning tokens, and a reply with a reasoning
   text, each in a call and in a stream, write `true` for an entry with no field, and the next request has the effort
   and no section `reasoning`. An entry with `false` or `true` does not change. A reply with no reasoning changes
   nothing. A write keeps the other entries and the other fields of the file, and the mode `0600`.
3. **The journal and the screen.** The entry of the journal, its line on the screen, and the one line in each session
   for a `false`.
4. **The refused effort.** A fake HTTP 400 that names `reasoning_effort` gives the hint for `true`, and no hint for
   another error.
5. **The rest.** The mutants, the nodes of the blueprint, and the page `site/docs/harness/providers.md`.

### 15.5 What the code changed

The code follows section 15, with these differences and additions:

- **The proof of a text.** A reasoning text proves native reasoning only when it is not blank. A text of spaces and
  line ends proves nothing, because an endpoint can send such a field with no reasoning (`SessionModel.signOf`).
- **A stream.** The proof of a stream acts one time, when the stream ends or when it closes
  (`SessionModel.Watched`). A stream that closes before its end counts the chunks that it read.
- **The write.** `ProviderStore.fillNative` holds one lock of the process for the read and the write. So two sessions
  of one client give one write, and only the session whose reply made the write records an entry with `wrote` true. A
  session whose reply comes after that write records no entry, because the file says `true`. Two clients of one home
  folder have no common lock. Each one can write `true`, and each of their sessions then records one entry.
- **A change during the call.** When the entry had no field at the start of the call, and a person writes `false`
  before the reply, the client writes nothing. The session tells the `false`, as for an entry that said `false`
  (`NativeFill.SaysFalse`).
- **The entry of the journal.** `Entry.ReasoningProved(ReasoningProof(provider, model, sign, file, wrote))`. The
  sign is `Tokens(count)` or `Text`. `file` is the path as a person types it, with `~` for the home folder
  (`ProviderStore.shownPath`). A store outside the home folder gives the whole path. A commit of the harness gives
  the entry at each place of an open session, and it changes only the next `seq`. The mask of the journal masks its
  strings, as for each other entry.
- **One line for a `false`.** The model of an activation keeps the pairs that it told. A new activation reads the log
  of the session, and records no entry when the log has one for the pair. So the line comes one time for each pair in
  a session, also after the session opens again.
- **The words.** One token gives `a reply had 1 reasoning token`. A count of 1,000 or more has commas, as each other
  count of the client.
- **The screen.** A write is a note, with the mark and the tone of a `ModelChanged`. A `false` is a warning, with the
  warning mark and tone, because the person must correct the file. The inspector shows the line in the card, in the
  summary of the entry and in the chat, with the title `Native reasoning`.
- **The refused effort.** The hint goes on an `LmInvalidRequestError` with the status 400 whose message or provider
  code holds `reasoning`, with no regard to case. `reasoning_effort` holds `reasoning`. The message holds the message
  of the provider, or a part of the body when the provider gave no message (`OpenAiErrors.fromResponse`). The error
  of OpenAI does not keep the field `param`, so a body that names the effort only in `param` gives no hint. A 400 that
  the client reads as a context window error or as an unknown model gives no hint. In a stream, the error chunk gets
  the same hint.
- **The import.** `DSPY_NATIVE_REASONING` gives `true` for `true` and `false` for `false`, after a trim. Another
  value gives no field, so a reply can fill it.
- **An error of the proof.** An error or an exception of the write or of the journal does not reach the call. The
  call keeps its result.
- **No journal.** `SessionModel` takes the journal of the session as an option. With no journal, the client writes
  the file and records nothing.
- **The capabilities.** `ModelResolver.modelOf` gives a model with native reasoning the capabilities of the URL of its
  provider (`LmCapabilities.forBaseUrl`), and adds reasoning to them. So a model of `api.openai.com` keeps function
  calling and the response schema. A model with no field or with `false` has only the capabilities of its URL.
