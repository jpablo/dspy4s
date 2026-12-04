#!/usr/bin/env bash
# Runs a live work session of the harness in the script mode of the CLI (CODE_HARNESS_DESIGN.md, 15, phase 7).
#
# Usage:
#   scripts/live/chat.sh [--root DIR] [--session ID] [--model NAME] [FOLDER] < messages.txt
#
# Each line of the standard input is a message or a command of the CLI, for example `/allow once`. A line waits for
# the end of the turn before it, and the end of the input waits for the open turn. To continue a session in a later
# run, give the id that the first line of the output names, with `--session ID`, or the start of that id.
#
# When the standard input is a terminal, the script runs the CLI for a person, with its line editor and with no
# script mode: scripts/live/chat.sh [FOLDER]. `--list` lists the sessions of the root.
#
# The script needs a provider of the model in ~/.dspy4s/harness/providers (site/docs/harness/providers.md), and a
# default model or --model NAME. The first start of the CLI imports the .env files of ~/.dspy4s/harness once. A
# script can change the model with the line /model NAME. Each HTTP exchange with the
# model goes to the exchange file ROOT/sessions/ID.http.jsonl, next to the journal of the session. exchanges.py prints
# the file, and `scripts/dspy4s-harness --inspect --root ROOT` shows the journal and the exchanges in a browser.
# DSPY_EXCHANGES=off turns the exchange file off.
#
# The script runs the CLI with scripts/dspy4s-harness, which builds the CLI when its class path is missing or older
# than a source file. The CLI runs from a snapshot of the class folders, so a compile in the checkout does not change
# it. HARNESS_CLI_NO_BUILD=1 uses the class path with no build.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"

harness="$HOME/.dspy4s/harness"
if [[ ! -d "$harness/providers" ]] && ! compgen -G "$harness/.env*" >/dev/null; then
  echo "~/.dspy4s/harness has no providers folder and no .env file, so each policy call fails." \
    "Add a provider with /providers add NAME URL." >&2
fi

if [[ -t 0 ]]; then
  # A person at a terminal: the line editor of the CLI.
  exec "$repo/scripts/dspy4s-harness" "$@"
fi
exec "$repo/scripts/dspy4s-harness" --script "$@"
