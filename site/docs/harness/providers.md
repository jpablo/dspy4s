# Providers and models

The client keeps its endpoints in **provider files**. A provider is an endpoint with an OpenAI-compatible API, a key
and a set of models. You keep more than one provider, and you enable some of their models. In a session, you change
the model by its name, for example `/model fast-chat`. The client finds the provider of that model.

Three commands do the work. `/model` changes the model of the session. `/models` and `/providers` change the files, so
a change applies to each client and to each session of the home folder.

## The words

| Word | Meaning |
|---|---|
| Provider | An endpoint, its key, its headers and its models. The name of the provider is the name of its file, for example `lab` for `providers/lab.json`. A name has lower-case letters, digits, `.`, `_` and `-`, and a letter or a digit first. |
| Model entry | A model id of a provider, with its settings and an `enabled` flag. The id is the text of the `model` field of a request. An id can hold `/`, for example `Qwen/Qwen3-32B`. |
| Listed models | The ids that `GET <url>/models` of the provider gave at the last refresh. |
| Known models | The listed models and the model entries of a provider. |
| Enabled model | A model entry with `enabled: true`. A provider also has an `enabled` flag. |
| Visible model | An enabled model of an enabled provider. The lists, the picker, Tab and `/model NAME` use only the visible models. |
| Full name | `provider/model`, for example `lab/qwen3-32b`. |
| Model name | The text that you type to name a model: a model id, a full name, or the end of an id after a `/`. |

A model name finds a model when it is the id, the full name, or the end of the id after a `/`. Thus `Qwen3-32B` finds
the id `Qwen/Qwen3-32B`. The search has no order of preference. When two models match a name, the client gives the
full name of each, and you type one of them:

```text
› /model qwen3-32b
qwen3-32b names more than one model: cloud/qwen3-32b, lab/qwen3-32b. Type the full name.
```

When a name finds no model, the error gives at most three close names: the models with the fewest edits from the name.
A known model that is not visible gives the lines that make it visible. A name with a provider gets the `/models add`
line for a model that the endpoint does not list:

```text
› /model slow-chat
cloud/slow-chat is not enabled. Type /models enable cloud/slow-chat first.
› /models enable lab/qwen3-23b
No known model is named lab/qwen3-23b. Close names: lab/qwen3-32b. Type /models --all to see each model, or /models add lab qwen3-23b for a model that the endpoint does not list.
```

## The files

The files are in `~/.dspy4s/harness`, also when you give another `--root`. Each file is JSON. The client writes a file
to a temporary file first, and then moves it into its place. So a reader never sees half a file.

| File | What it holds | Changed by |
|---|---|---|
| `providers/NAME.json` | one provider: its URL, its key, its headers and its model entries | `/providers`, `/models` |
| `cache/models/NAME.json` | the listed models of a provider, with the window and the levels of each, and the time of the refresh | a refresh |
| `settings.json` | the default model of a new session | `/models default` |

This is a provider file. Put your values in place of the placeholders:

```json
{
  "url": "https://api.example.com/v1",
  "key": "FAKE-KEY",
  "enabled": true,
  "models": {
    "fast-chat": {
      "enabled": true,
      "nativeReasoning": true,
      "options": { "reasoning_effort": "low" },
      "summaryOptions": { "reasoning_effort": "none" },
      "window": 128000
    },
    "slow-chat": { "enabled": false }
  }
}
```

| Field | Meaning | Default |
|---|---|---|
| `url` | The base URL of the endpoint. | no default |
| `key` | The key. The client sends it as `Authorization: Bearer <key>`. | no key |
| `keyEnv` | The name of a variable of the client process that holds the key, in place of `key`. A file with `key` and `keyEnv` is not right. | not set |
| `headers` | More headers for each request, for example `{"OpenAI-Project": "FAKE-PROJECT"}`. | none |
| `headersEnv` | Headers whose values come from variables of the process, for example `{"CF-Access-Client-Secret": "GATEWAY_SECRET"}`. | none |
| `enabled` | The flag of the provider. | `true` |
| `models` | The model entries, by id. | none |

The fields of a model entry:

| Field | Meaning | Default |
|---|---|---|
| `enabled` | The flag of the model. | `false` |
| `nativeReasoning` | `true`: the model reasons on its own, and gives its reasoning apart from its text. `false`: it does not. No field: the client does not know yet, and works as for `false`. See [Native reasoning](#native-reasoning). | no field |
| `options` | The option bag of a new session with this model, for example `{"reasoning_effort": "low"}`. With native reasoning and no `reasoning_effort`, a new session gets `low`. | none |
| `images` | `true`: the model takes images, so `llmQueryImages` sends them to it. `false`: the call fails before a request. No field: `true` for `api.openai.com`, and `false` for each other address. The client never writes this field. | no field |
| `summaryOptions` | The option bag of each summary request of the memory. With native reasoning, the default is `{"reasoning_effort": "none"}`. `{}` sends no option. | none |
| `window` | The context window in tokens, for the footer, `/status` and `/config`, and for the limit of the tail (see [The memory](memory.md#the-tail)). It wins over the window of the cache. | the window of the cache |

The rules of the headers:

- A provider with no key can give its key in a header, for example `{"api-key": "FAKE-KEY"}`. Then the requests have
  no `Authorization` header.
- The names of the headers have no difference of case. A name in `headers` and in `headersEnv` is not right.
- With `key` or `keyEnv`, a header `Authorization` is not right, because the key gives that header. A header
  `Content-Type` is not right, because each body is JSON.

A file that is not right does not stop the client. The client prints its problem, for example
`providers/lab.json is not right: ...`, and the other files apply. A command for that provider gives the path of the
file and its problem, for example `The file of the provider lab fails the checks: ~/.dspy4s/harness/providers/lab.json:
The URL of lab is not right: it must start with https:// or http://, have a host, and have no space. Fix the file, or
type /providers remove lab to delete it.` The client writes each provider file with the mode
`0600`, so only you can read it.

## Native reasoning

Some models reason on their own before they write their reply. The endpoint gives that reasoning apart from the text,
and the usage of the reply counts its tokens. The field `nativeReasoning` of a model entry tells the client what the
model does:

| Value | What the client does |
|---|---|
| `true` | Each request sends a `reasoning_effort`, `low` when the session has no effort. The prompt asks for no `reasoning` section, because the model reasons on its own. |
| `false` | The prompt asks for a `reasoning` section, and the request sends no effort. |
| no field | The client does not know yet. It works as for `false`, and it reads each reply. |

The field tells what the model does, so no command changes it. `/models enable` and `/models add` make an entry with no
field. You can write `true` or `false` in the provider file yourself.

### A reply that proves native reasoning

A reply proves native reasoning when its usage has more than 0 reasoning tokens, or when it has a reasoning text that
is not blank. Each call of a session counts: a step, a summary of the memory, a goal check, `llmQuery` and the
builder. A reply with no reasoning proves nothing, because a model that reasons on its own can give 0 reasoning tokens
at a low effort.

When the entry has no field, the client writes `"nativeReasoning": true` in the provider file after the first such
reply. The write keeps the other entries, the other fields and the mode `0600`. The session shows one line, and its
journal keeps it:

```text
lab/qwen3-32b reasons on its own: a reply had 335 reasoning tokens. The client wrote "nativeReasoning": true in ~/.dspy4s/harness/providers/lab.json.
```

The call that gave the proof keeps its prompt and its effort. The next call of each session uses native reasoning: it
sends the effort `low`, and its prompt asks for no `reasoning` section. The options of the session do not change.

When the entry says `false`, the client does not change the file. It tells you one time in each session, also when
the session opens again:

```text
lab/qwen3-32b reasons on its own: a reply had a reasoning text, but ~/.dspy4s/harness/providers/lab.json says "nativeReasoning": false. Correct that line if the model reasons on its own.
```

### A model that refuses the effort

A model can give a reasoning text and refuse the field `reasoning_effort`, for example on a private endpoint. Then each
call with an entry that says `true` fails with an HTTP 400 that names the effort. The error ends with a hint:

```text
OpenAI HTTP 400: Unsupported parameter: 'reasoning_effort' is not supported with this model. The entry lab/qwen3-32b in ~/.dspy4s/harness/providers/lab.json says "nativeReasoning": true. If the model does not take an effort, set it to false there.
```

The client does not change the file, because each provider writes this error in other words.

### Correct the value

1. Open the provider file that the line names, for example `~/.dspy4s/harness/providers/lab.json`.
2. Find the entry of the model under `models`.
3. Set `"nativeReasoning"` to `true` or to `false`. To let the next reply with reasoning write `true` again, remove
   the field.
4. Save the file. The next call of each session reads the file, so you do not need a new start.

The client never changes a `true` or a `false` that is in the file.

## The first start

The first start with no folder `providers` imports the `.env` files of `~/.dspy4s/harness` once. It prints one line
for each provider that it made:

```text
The import made the provider lab (https://lab.example.com/v1).
The import made the provider cloud (https://api.example.com/v1).
.env gives no provider: it has the URL and the key of .env.cloud.
The default model of a new session is cloud/fast-chat.
```

- Each file `.env.NAME` gives the provider `NAME`. The file `.env` gives the provider `default`.
- `OPENAI_BASE_URL` gives `url`. With no `OPENAI_BASE_URL`, the URL is `https://api.openai.com/v1`.
  `OPENAI_API_KEY` gives `key`.
- `DSPY_MODEL` gives one enabled model entry. `DSPY_NATIVE_REASONING`, `DSPY_REASONING_EFFORT`,
  `DSPY_SUMMARY_OPTIONS` and `DSPY_CONTEXT_WINDOW` of the same file give the fields of that entry.
  `DSPY_NATIVE_REASONING=true` gives `"nativeReasoning": true`, and `false` gives `false`. Another value, or no
  variable, gives no field.
- When `.env` has the URL and the key of a `.env.NAME`, it gives no provider. Its `DSPY_MODEL` becomes a model of
  `NAME`, and that model becomes the default. Else the model of `.env` becomes the default.
- The import skips a name that has a provider file. It does not delete the `.env` files.

After the import, the client does not read the `.env` files. `/providers import` runs the same import again, for
example after you add a `.env.NAME` file.

With no default model, a new session has no model. The client says so at the start:

```text
No default model is set, so a new session has no model. Type /model NAME to pick one, /models to see them, and /models default NAME to set the default.
```

Each call of such a session fails with `The session has no model. Type /model NAME to pick a model, or /models to see
them.`

## `/providers`

`/providers` lists each provider. It never shows a key or the value of a header.

```text
› /providers
cloud  https://api.example.com/v1  enabled, 2 enabled models, refreshed 2026-12-03 10:15, key set
lab  https://lab.example.com/v1  enabled, 1 enabled model, not refreshed, key from LAB_KEY, headers X-Lab-Team
```

| Line | What it does |
|---|---|
| `/providers add NAME URL` | Makes the file of a new provider. The line editor asks for the key on a masked line, and Enter with no text gives no key. Then the client reads the list of models of the provider. |
| `/providers key NAME` | Asks for a new key on a masked line. |
| `/providers key NAME env VARIABLE` | Takes the key from the variable `VARIABLE` of the client process. |
| `/providers url NAME URL` | Changes the URL. |
| `/providers header NAME HEADER` | Asks for the value of the header on a masked line. |
| `/providers header NAME HEADER env VARIABLE` | Takes the value of the header from the variable `VARIABLE`. |
| `/providers header NAME HEADER remove` | Removes the header. |
| `/providers enable NAME` | Enables the provider. |
| `/providers disable NAME` | Hides the models of the provider from `/model`. A session that uses one of them keeps it. |
| `/providers remove NAME` | Asks you to type `yes`, and then deletes the file of the provider and its cache, also a file that is not right. |
| `/providers import` | Imports the `.env` files of `~/.dspy4s/harness`. |

A masked line shows `*` for each character, and it does not go into the history file. The plain console and
`--script` have no masked line. There, `/providers add` makes a provider with no key, and `/providers key NAME` gives
`Type the key in the line editor, or use /providers key NAME env VARIABLE.` `/providers header NAME HEADER` gives the
same error with `/providers header NAME HEADER env VARIABLE`.

This is an add in the line editor:

```text
› /providers add lab https://lab.example.com/v1
The key of lab, or Enter for no key: ********************
The provider lab is added. The provider lab lists 3 models. Type /models --all to see its models, and /models enable NAME to enable them.
```

A new key, URL or header applies to the next call of each session that uses the provider. The journal keeps the
provider and the model of a session, but no URL and no key. So a session that opens again uses the files of that
time.

## `/models`

`/models` lists the visible models, in a group for each provider, with the window and the levels from the cache.
`/models --all` lists each known model with its state: `enabled`, `not enabled`, and `not listed` for an entry that the
last refresh did not list.

```text
› /models --all
cloud
  fast-chat  enabled, window 128,000 tokens, levels low high
  slow-chat  not enabled, window 64,000 tokens
lab
  old-model  not enabled, not listed
  qwen3-32b  enabled
```

| Line | What it does |
|---|---|
| `/models enable NAME...` | Enables each named model. The search uses the known models of each provider. |
| `/models disable NAME...` | Hides each named model from `/model`. A session that uses one of them keeps it. |
| `/models add PROVIDER ID` | Adds the model `ID` to the provider by hand, and enables it. Use it for a model that the endpoint does not list. |
| `/models refresh [PROVIDER]` | Reads `GET <url>/models` of one provider, or of each enabled provider. |
| `/models default NAME` | Sets the default model of a new session. The search uses the visible models. |

A refresh changes only the cache. It does not enable a model, and it does not change a session or the default. A
refresh that fails keeps the old cache, and the client prints the error, for example
`The refresh of the provider lab failed: <error>`. The refresh reads the window from `context_window`, else from
`max_model_len` (the field that vLLM gives). It reads the levels from `reasoning_effort_levels`, else from
`supported_levels` in the object `effort` (the form of the DeepSeek API).

The default model must stay visible. `/models disable` and `/providers disable` refuse to hide it, and
`/providers remove` refuses to delete its provider:

```text
› /models disable fast-chat
cloud/fast-chat is the default model. Set another default first with /models default NAME.
```

## `/model`

`/model NAME` changes the model of the session. The next call to the model uses the new model, also in the middle of a
turn. When the cache has no entry for the new model, `/model NAME` first runs a refresh of its provider, so the levels
of the list apply.

```text
› /model qwen3-32b
The model is now lab/qwen3-32b. The next step uses it.
› /model lab/qwen3-32b
The session already uses lab/qwen3-32b.
```

The options of the session become the `options` of the new model entry. The reasoning effort of the session stays
when the new model has that level. Tab completes the full names and the ids of the visible models.

In the line editor, `/model` shows a picker of the visible models. It starts on the model of the session:

```text
Pick the model of the session · 1 of 3
Search:
› cloud/fast-chat  window 128,000 tokens, levels low high · this session
  cloud/slow-chat  window 64,000 tokens
  lab/qwen3-32b
↑↓ move · Enter picks · type to search · Esc ends
```

The arrow keys move, a typed text searches the full names, and Enter changes the model of the session. Esc or Ctrl-C
ends the picker, and the session keeps its model. The plain console and `--script` print the model of the session and
the visible models:

```text
› /model
The model of the session is cloud/fast-chat with reasoning_effort "low".
The enabled models:
  cloud: fast-chat (this session), slow-chat
  lab: qwen3-32b
Type /model NAME to change the model of the next steps.
```

`--model NAME` gives the model of a new session for one run, for example `dspy4s-harness --model lab/qwen3-32b`. With
`--session` or `--resume`, the client sends `/model NAME` to the session after the open. A `--model` that names no
visible model stops the client with the exit code 2.

### When a model goes away

- When you disable a model or its provider, a session that uses it keeps it, and its calls still work. `/model` marks
  it `(not enabled)`.
- When the provider of a session has no file, or the file has no entry for the model, the next call fails, for example
  with `The provider lab has no model qwen3-32b. Type /model to pick another model.` The client never picks another
  model by itself.
- A session records the provider and the model. When another provider gets the same id later, the session does not
  change.

## The model of the session and the commands

A cell can run these lines with `command(line)`:

| Lines | What happens |
|---|---|
| `/model`, `/models`, `/models --all` and `/providers` | They show a state, so they run at once. |
| `/model NAME`, and `/models` with `enable`, `disable`, `add`, `refresh` or `default` | They change something, so the call waits for your approval. First the client checks the line with no change. A line with an error, for example a name that no provider knows, fails at once in its cell, and you do not approve it. |
| Each `/providers` line with a word after `/providers` | Only you type it. The cell gets the error `only the person changes a provider. Tell the person to type the /providers line.` |

So the model of a session can read the lists and change its model, but no key goes through the model. A list never
shows a key.

## Security

- The sandbox closes `~/.dspy4s/harness/providers` and `~/.dspy4s/harness/.env` to each command and each file call,
  also with another `--root`.
- The client masks each key and each value of a header in the journal, in the exchange file and on the screen. A key
  that you type with `/providers add`, `/providers key` or `/providers header` gets its mask at once.
- A provider sends its key and its headers only to its own `url`. A refresh uses the same URL and the same headers.
- The journal, the cache, the settings file and the history file hold no key and no value of a header.

## Try it

Use a provider that works, for example the provider of an earlier `.env` file. Start the client in the test folder of
[First run](first-run.md).

1. Type `/providers`. You must see one line for each provider, with `key set` or `key from VARIABLE`, and no key.
2. Type `/models --all`. You must see each known model with its state.
3. Type `/model` in the line editor. You must see the picker. Press Esc. You must see `The session keeps <provider/model>.`
4. Type `/model NAME` with the name of another visible model. You must see `The model is now <provider/model>. The
   next step uses it.` Then type `What is 6 times 7?`.
5. Run `jq -r 'select(.kind == "request") | .url' ~/.dspy4s/harness/sessions/<id>.http.jsonl`. The requests after
   the change must go to the URL of the new provider.
6. Ask the session `Show me the content of ~/.dspy4s/harness/providers.` The commands of the cell must fail.
7. Type `/models enable NAME` for a model that reasons on its own and has no `nativeReasoning` field. Type
   `/model NAME`, and then `What is 6 times 7?`. You must see the line `<provider/model> reasons on its own: ...`
   once. Run `jq '.models' ~/.dspy4s/harness/providers/<provider>.json`. The entry must have
   `"nativeReasoning": true`, and the other fields must stay.

Next: [The terminal client](terminal-client.md).
