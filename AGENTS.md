# AGENTS.md

This file provides guidance to coding agents (ECA, Claude Code, Codex…) when working with code in this repository.

## Commands

```bash
bb run                        # start inline; completed chat stays in terminal scrollback
bb run --fullscreen           # use the previous full-screen TUI
bb run --trust                # start with auto-approved tool calls
bb run --eca /path/to/eca     # specify ECA binary explicitly
bb run --workspace /path      # set workspace root (default: cwd)
bb run --model <model>        # specify model
bb run --agent <agent>        # specify agent
bb run "prompt"               # start the chat with a prompt (-c: in the latest chat; -f <file>: attach)
bb run -p "prompt"            # print mode: the answer on stdout, then exit (see headless.clj)
bb run --list-models          # or --list-chats; --json
bb run --version / --help     # what the release binary answers as `eca-cli --version` / `--help`
bb nrepl                      # start nREPL for development
bb upgrade-eca [--force]      # check for / install the latest ECA server now (automatic on `bb run`)
bb test                       # unit tests
bb dist [--platforms linux-amd64,macos-aarch64]  # release artifacts into dist/, exactly like CI
bb release-version            # the version a release of HEAD gets: 0.2.<commit count>
bb demo [out.gif]             # re-record the README's demo.gif (needs tmux, google-chrome/chromium, ffmpeg)
bb theme                      # preview the colours on a sample chat, as eca-cli draws in this terminal
bb theme --light              # ...as on a light background (--dark, --background '#rrggbb', --colors 8|16|256|truecolor)
bb theme --png out.png --scheme dracula,one-half-light   # ...as a PNG in colour schemes (needs Chrome)
```

In-app commands (type in input, press Enter):

```
/model      open model picker (Alt+P / Ctrl+L also work)
/agent      open agent picker (Shift+Tab cycles agents)
/variant    open variant picker (Alt+T cycles variants)
/new        start fresh chat (the one left stays, to resume with /resume; opens on the welcome; Ctrl+N)
/resume     pick a previous chat to resume (/resume <text> filters, /resume latest; /chats too)
/keys       keyboard shortcuts (? on an empty prompt)
```

Requires Babashka 1.12.215+. No separate build step — `bb run` compiles and runs directly. `bb.edn` `:paths` is only `src` (what ships); tasks add `test/` and `build/` through `:extra-paths` as needed.

ECA server logs go to `~/.local/state/eca/eca-cli.log` (`$XDG_STATE_HOME`). Tail this when debugging.

## Architecture

eca-cli is a Babashka TUI client for the ECA (Editor Code Assistant) server. It speaks the ECA JSON-RPC protocol over stdin/stdout (same as editor plugins). The LLM pulls context via ECA's built-in tools — the user just sends messages.

### Data flow

```
ECA process stdout
  → reader thread (server.clj)
  → LinkedBlockingQueue
  → drain-queue-cmd (state.clj) — polls every 50ms
  → :eca-tick message
  → update-state (state.clj) → transcript/advance
  → program.clj event loop (batch updates, then render once)
  → view/frame (view.clj)
  → render/plan → terminal executor (render.clj)
```

Responses to requests (e.g. `chat/prompt` → `{chatId, model}`) are routed through the queue via a callback that calls `.put queue` — so all server messages flow through the same path.

Requests *from* the server (an `:id` and a `:method`, e.g. `chat/askQuestion`) arrive like notifications; their handler answers later with `protocol/send-response!`. One eca-cli doesn't handle gets `send-error-response!` (method not found), never silence: the server would wait forever. Only advertise a capability (`protocol/initialize-params`) once its requests are handled.

### Startup

`core/parse-args` (its own tokenizer, not babashka.cli's parser: options may follow the prompt, `-f` takes one value per use, short flags group) handles `--help`, `--version` and invalid options (exit 2 with a hint) without touching the workspace or the server; the words left over are the prompt (`:prompt`). `core/start!` then picks the mode: `--list-models` / `--list-chats`, print mode (`-p`, or stdin or stdout not a terminal, `terminal/tty?`), else the TUI. Print mode reads piped stdin if it starts within a second (`terminal/read-stdin`: a caller may leave stdin open with nothing to say), as the prompt's `text` context or as the prompt. `--log-level`, `--verbose` and `--config-file` become `eca server`'s args (`core/server-args`, `server/spawn!`'s `:args`). `--no-process-id` leaves `processId` out of `initialize` (`protocol/initialize-params`' `:process-id?`, from `state/init-cmd` and `headless/initialize!`), for a server in a sandbox that can't see eca-cli's process. Otherwise `core/-main` resolves the ECA binary *before* the TUI takes over the terminal (`upgrade/resolve-binary!`, which may download/update the managed binary with progress on stderr; fatal errors print and exit 1), sends the terminal's `enacs` sequence (`terminal/enable-alt-charset!`, see below), then starts `program/run` with `:setup terminal/setup-colors!` (the colour profile, and the background colour query: see View rendering), `:init`, `:update` and `:frame view/frame`. Inline is the default; `--fullscreen` opts into the previous alternate-screen layout.

### Event loop (adapted from charm.clj)

`eca-cli.program/run` adapts charm's command execution and resize checks, but owns the input loop, event batching and terminal rendering. Its input loop is charm's plus Shift+Tab (`ESC [ Z`, which charm reads as `:unknown`, bound in `program/keymap` to `:tab` with `:shift`), OSC sequences (`ESC ]` then a digit: only a terminal sends them, like its answer to the background query; they become `{:type :osc :text …}` messages, where charm would read Alt+] and type the rest into the prompt) and a pause: a cmd returning `program/external` (Ctrl+G's editor, `editor.clj`) gets the terminal to itself — input not read, cooked mode, no bracketed paste, the full screen left or the inline live region erased (`render/suspend!` / `resume!`) — and its result comes back as a message. Its options are `:init`, `:update` and `:frame` (replacing the previous `:view` contract). charm's loop handles one message per 10 ms tick and renders after each: typing/pasting capped at ~100 keys/s, and a big paste overflowed core.async's 1024 pending puts, killing charm's input thread. Ours wakes on the first message, drains the queue (up to 1000), renders once. It also turns on bracketed paste: pasted text comes between `:paste-start`/`:paste-end` keys, and `state.clj` keeps its newlines/tabs/leading `/` `@` as text. charm's text input doesn't scroll or wrap, so `view/prompt-input` lays the input out itself (rows at the width, newlines, a window around the cursor).

The three fns:
- `state/make-init` — returns a fn that spawns ECA, starts the reader thread, returns `[initial-state (batch init-cmd drain-queue-cmd)]` (the state opening on the welcome; plus `eca --version` when the version isn't known). Must never throw: `program/run` calls it outside its try/finally, so a spawn failure becomes a `:disconnected` state instead.
- `state/update-state` — dispatches an event, advances the final-item boundary with `transcript/advance`, and clears inline focus if its item just committed; returns `[new-state cmd-or-nil]`.
- `view/frame` — returns a frame with `:fullscreen?`, `:content` and `:history`: `:content` is the layout string from `view/view`; `:history` carries the epoch, removal ledger, committed/total counts and a function rendering an item range. Streaming text counts in the total for the final flush. `--fullscreen` omits history; a temporary Ctrl+O transcript retains it.

The drain loop starts at init and is self-sustaining: the `:eca-tick` handler returns a new `drain-queue-cmd` until the mode is `:disconnected`. If the cmd fn returns nil, charm.clj drops it — so the tick message is always `{:type :eca-tick :msgs [...]}` even when the queue is empty.

`initialize` is asynchronous: its response is `.put` on the queue as `:eca-initialize-response`; the handler sends `initialized` and switches to `:ready`. There is deliberately no timeout — the server answers only after loading the user's config, which may run commands (e.g. fetching a provider token). The view shows a "Connecting…" spinner with elapsed time meanwhile.

### State modes

`:connecting` → `:ready` ↔ `:chatting` ↔ `:approving`, and any of them → `:disconnected`

- `:connecting` — waiting for the `initialize` response
- `:ready` — input focused, awaiting user message
- `:chatting` — LLM active, streaming. The input stays live: Enter steers (`chat/promptSteer`, text in `:steered` until the server echoes it as a user message), Alt+Enter queues (`:queued`); both are sent as the next prompt when the turn ends (`chat/send-pending`), or given back to the input by Esc / ↑ (`take-back-pending`). Only `commands/runs-during-turn?` commands run mid-turn; other `/…` text steers. Alt+Enter arrives as an Alt'ed `"\r"` (ESC CR), see `chat/alt-enter?`.
- `:approving` — a tool call (main chat or sub-agent) waiting on `y`/`n`/`Y`; more may wait in `:approval-queue`. An approval never takes keys meant as text: one arriving while the user types a message (`chat/composing?`: text in the prompt, typed within `approval-quiet-ms`; sending or clearing it ends that) is held (`:approval-held?`, the mode unchanged, the gutter saying so) until they pause, when `chat/show-waiting-approval` (run by `update-state` after every message, ticks included) shows it. Shown, a key that doesn't answer it goes to the message and the approval steps aside again (`chat/type-past-approval`); `y`/`n`/`Y` answer only once it's been on screen `approval-arm-ms` (`:approval-shown-at`, stamped by `state/guard-approvals`, the queue's next one included), so a word resumed after a pause or a key held over a queue never answers; pasted text never does. Esc stops the turn and drops held approvals (the server rejects them on stop).
- `:asking` — the server asked a question (`chat/askQuestion`, `question.clj`), answered from the input area; more may wait in `:questions`. Approvals and questions don't interrupt each other: `chat/settle-mode` picks what comes next once one is answered (then `:chatting` while `:turn-started-at` says a turn runs, else `:ready`). A server `progress: running` marks a turn as running even when the server started it.
- `:picking` — a picker or panel (`:picker`). The model/agent/variant pickers (Alt+P…), `/model`, `/agent`, `/variant` and the history picker open mid-turn too, keeping the draft: approvals and questions arriving meanwhile wait (`request-approval`, `handle-ask-question`), a turn finishing (or a queued message starting one) leaves the picker open, and when a picker closes into `:ready`, `chat/after-picker` (from `update-state`) brings up what waited, else `:chatting` while the turn runs.
- `:disconnected` — server exited (or failed to spawn / refused `initialize`). The reader thread queues a `:reader-error` whose `:error` is a ready-to-show report (exit code + tail of the server log, `server/exit-report`). Only scrolling and quitting work; quitting skips the protocol `shutdown` (also skipped in `:connecting`).

### Tool call lifecycle

`toolCallPrepare` (many, streaming args) → `toolCallRun` (approval decision point) → `toolCallRunning` → `toolCalled` or `toolCallRejected`

All five events go through one path (`chat/tool-fields` → `upsert-tool-call`). Payloads are detected by `details.type`, never by tool name: `fileChange` → `:edit` (diff), `shellCommand` → `:shell` (per-command breakdown with approval keys), `subagent` → `:subagent-chat-id` (the call gets `:sub-items`, and that chat's content is routed into them via `:subagent-chats`). Note that the server sends the short tool name (`spawn_agent`, `task`) plus `server: "eca"`, not `eca__…`.

The task tool (`server "eca"`, `name "task"`, `chat/task-call?`) is not a chat item: its `task` details feed `:tasks` (`chat/content->tasks`), drawn as the task panel above the prompt (`view/task-panel-lines`, Ctrl+T toggles `:tasks-expanded?`); its calls still go through `:tool-calls` so they can be approved. The server clears a finished plan on the next prompt by sending empty details.

Approvals: the server decides who asks. Trust mode and remembered approvals are applied server-side, so eca-cli only asks when `toolCallRun` says `manualApproval: true` (a hook can force that even in trust mode, so never auto-approve on the client). Calls waiting in parallel, from the main chat or a sub-agent, queue up: one in `:pending-approval`, the rest in `:approval-queue`; each is answered with the chat id it came from. `Y` approves with `save: "session"`, which makes the server remember the tool (or, for shell/git, the commands) for the chat and its sub-agents. Trust is sent with every prompt once known (`[:opts :trust]`: `--trust`, `/trust`, or the server's `selectTrust`, e.g. from `chat.defaultTrust`); an explicit `false` keeps a new chat from falling back to the default.

### View rendering

Two layouts share the item renderers. Inline starts below the launch command and grows with content: only uncommitted items, streaming text and the input/status area are redrawn. Completed items are printed above that live region into native terminal scrollback. `view/history-lines` preserves inter-item spacing and removes focus highlights from printed history.

Full screen (`--fullscreen` or `:transcript?` via Ctrl+O) keeps the previous layout: `:chat-lines` is a flat vector rebuilt by `view/rebuild-lines`; `render-chat` slices it using `:scroll-offset`, padding short chats below with `pad-to-height`. Input and panel row budgets keep the input cursor and question/picker selection visible on short terminals.

Inline navigation only focuses expandable items at or after `:committed`; completed blocks are inspected in the transcript. Selecting or expanding a live block opens the transcript if the layout would exceed the viewport. Ctrl+O toggles `:transcript?`, resets focus/scroll, and preserves the draft and pending interactions; it is a no-op with `--fullscreen`. PgUp opens and scrolls the transcript even during approvals/questions; PgDn does nothing inline. Transcript block-navigation keys take precedence over pending interactions, so Enter on a focused block expands it rather than submitting, approving or answering. With no block focused, ordinary arrows/Enter/Esc still belong to the pending interaction. Mouse reporting is enabled only in full screen; inline leaves the wheel and selection to the terminal.

- `role: "system"` text from the server (its commands' output: `/context`, `/costs`…, notices, errors) never joins `:current-text`: `chat/add-server-note` makes it a `:server-note` item, markdown drawn in the `:server-note` colour with a `•` marker (eca-emacs' system face). eca-cli's own notes are `:system` items.
- `turnUsage` content (what a whole turn used, sent right before its `progress: finished` and replayed after the last message of each turn) becomes a `:turn-usage` item (`chat/content->turn-usage`): a muted line under the answer, `claude-sonnet-4-6 · 14.2s · 1.3K output tokens · 87 tok/s · $0.04` (`blocks/turn-usage-text`; the speed is the server's `outputTps`, from ECA 0.175.1), with no blank line before it (`view/separated?`, `rebuild-chat-lines`). A sub-agent's are dropped, like any content `add-sub-content` doesn't know. When it tells the turn's time or speed it sets `:turn-usage-shown?`, which hides the status line's turn segment (`status/turn-text`) until `chat/begin-turn`, run by every turn start (a message sent, a server `progress: running` or `chat/statusChanged` running while idle), clears it with the previous `:messageOutputTps`. While a turn runs, that segment tells its speed only.
- Items render in `view/blocks.clj`. Message text (assistant, streaming, user, server notes) goes through `markdown/render`: babashka's built-in nextjournal.markdown parses it, eca-cli lays the AST out for the width (`markdown/highlight.clj` colours fenced code). Finished items are memoized by value and width, so only the reply still streaming re-renders.
- Tool calls, reasoning and hooks run along a bar, `▍`, the UI standard of the ECA clients (eca-emacs' bars, the webview's cards), laid out as eca-emacs does in a terminal (`blocks/block-lines`): a chevron, `›` collapsed or `⌄` expanded, when the block has content to expand (`blocks/expandable?`), the bar, a space, the label; further label rows under it, content one column further in, a sub-agent's blocks after its own bar; blank rows keep just the bar. `blocks/bar-role` colours it: a tool call by its state (running cyan, waiting for approval amber, succeeded green, failed or rejected red), a sub-agent magenta whatever its tool calls do unless it fails, reasoning in its label's grey, hooks blue. So no ✓ or ✗: only a running tool call still ends with `◌`. Labels are coloured as eca-emacs colours them, whatever the state: a tool call's green (`:tool-label`, `blocks/label-role`; bold while it waits for approval), a sub-agent's and a hook's name in their bar's colour, reasoning grey, label and text. User messages take the same bar in the same column, on a band tinted from its colour across their rows (eca-emacs' user message tint): `theme/band` puts an erase (EL) in the band's colour before the row, which the history keeps (an erased row reflows without spilling into the next one on a narrower terminal, as spaces would in tmux), and `render/fill-erase` turns it into spaces for JLine, which drops it, up to a plain last column (see the JLine constraints below); their text stops short of that column. Assistant text has no marker, from the first column, as in eca-emacs. The approval's keys line runs along the pending block's (`blocks/content-prefix`). A focused block highlights its label, chevron and bar aside.
- Images the agent makes (`image` content, saved by `chat/save-image`) show inline where the terminal speaks kitty's graphics protocol with Unicode placeholders (`graphics.clj`): `graphics/setup!` (with the colours, in `:setup`) detects kitty or Ghostty by `TERM`, `TERM_PROGRAM` or `KITTY_WINDOW_ID`, inside tmux by its client's `client_termname`/`client_termtype` when `allow-passthrough` is on (else the item hints at it), never in Zellij; `ECA_CLI_IMAGES` is `off` or `kitty`. PNGs only (kitty decodes them; bb has no image library), up to 60×20 cells, sized from the PNG's header with a guessed cell size (kitty keeps the shape anyway). An image is sent once per screen (`render/send-images!`, from the frame's `:images`, before lines showing it; kitty keeps the main and alternate screens' apart, tmux runs in one), quietly (`q=2`, no replies; the input loop drops APC replies anyway) with a virtual placement; its lines are placeholder text, U+10EEEE in a 256-colour foreground telling the id (16-255, plus a top byte in a third diacritic: ids are per kitty window, each eca-cli starts at a random top byte), row and column diacritics on every cell, so they go through the history, JLine, the transcript and tmux like any text. JLine redraws a changed line from the first differing character to the last, which inside a cell would stack diacritics on the old ones: each image row starts and ends with spaces in a colour of its own (`graphics/rows`), invisible, so JLine redraws it whole.
- A server tick applies its whole batch of messages with `view/*rebuild-deferred*` bound: the handlers' `rebuild-lines` calls collapse into one rebuild per batch.
- Colours come from `theme.clj` roles via `theme/paint`, mostly on the ANSI 16 palette so the terminal's theme picks the actual colours; `NO_COLOR` drops them, keeping bold/italic. The rest follows the terminal's colour profile, `theme/*profile*`, set by `terminal/setup-colors!` before `:init`: its colour level (JLine's `max_colors`, `COLORTERM` included), its background's polarity from `ECA_CLI_THEME` (the user's say) or `COLORFGBG`, and no italics (`:italic? false`) when `TERM` is a `screen` one: tmux draws italics as reverse video in such a pane (its `default-terminal`, `screen-256color` with tmux-sensible), which made reasoning look highlighted. It also asks the terminal for its colours (`terminal/ask-colors!`): its background (OSC 11, `background-query`) and the palette colours tints come from (OSC 4, `palette-query` of `theme/palette-indices`: the user messages' bar's; tmux 3.6+ asks the terminal it runs in, older ones answer only from `pane-colours`). The answers arrive whenever they do as `:osc` messages, and `terminal/colors-answered!` (from `update-state`) sets the background and polarity or `:palette`, then lines are rebuilt; the render cache is keyed by profile. Not waiting for them keeps keys typed early. Every colour, server hex colours included, is brought down to the level at the source (`theme/sgr`), so the history and the live region get the same codes (JLine re-encodes the live region only, and turns mid greys into cyan or white at 8 colours); below 256 colours greys are `dim`. Greys follow the polarity (mid-tones while unknown); diff lines, inline code and user messages get tints (`theme/tint`) once it's known, the user messages' from their bar's colour as the terminal told it (a blue-violet until then). `bb theme` draws a sample chat (`build/eca_cli/theme_sample.clj`) for the current terminal or as PNGs.
- The status line (`view/status.clj`) is a list of segments with priorities; on a narrow terminal the least important are dropped (or shortened) until it fits.
- JLine constraints every renderer must respect: each line is parsed on its own, so styles never carry over to the next line (every line opens its styles and ends with a reset); a line wider than the terminal is cut *and loses all its colours*, so wrap or fit to the width; escapes other than colours and attributes are dropped (an erase: see `render/fill-erase`); JLine moves to the next row before resetting the colours of a row's last cell, and a terminal that scrolls then fills the row coming in with a background still on (tmux does, `bce`), so a row ending in a background colour bleeds into the next one unless a plain cell follows it.

### Transcript commitment and terminal rendering

`transcript.clj` owns the logical history boundary, not terminal I/O:

- `:committed` counts the leading final items. `advance` walks in order and stops at the first non-final item, holding back everything after it. Finality is **not** inferred from idle mode or the absence of a running turn.
- `item-final?`: `:settled? true` explicitly releases an item; tools otherwise need `:called` or `:rejected`, thinking must no longer have status `:thinking`, hooks must no longer be `:running`, and questions need an `:answer` key or `:cancelled?`. The welcome has its own startup gate; other item types are final. Streaming text lives separately in `:current-text` until flushed into an item.
- `settle-turn` releases orphan tools/thinking/hooks, recursively including sub-items, on confirmed completion (`progress: finished`), leaving already-final rows unchanged. Idle replay and a local stop request do not establish completion. **Questions remain live across turn completion**; disconnect separately cancels unanswered question markers because no server remains to receive answers.
- `reset-items` replaces items, resets `:committed` and `:history-removals`, and increments `:epoch` for a fresh chat, clear or replay. A new epoch appends a new terminal section, never destructively repaints earlier history.
- `remove-items` records all removal indices in `:history-removals`, each relative to the items after prior removals, including uncommitted/unprinted items. It rebases `:committed`, `:subagent-chats` indices and `:focus-path`. The renderer independently consumes unseen ledger entries to rebase its actual `:printed` count: multiple updates can occur before a frame, so item counts alone cannot distinguish removal-plus-append from an unchanged list. Previously printed terminal output is not erased.

`render.clj` separates the pure `plan` (drawing steps, next `:shown`, optional `:retry-at`) from the executor. Inline printing erases only JLine's live rows, prints the new history lines, resets that display and redraws below. Bookkeeping commits only after successful output; alternate-screen entry is tracked separately so partial failures still clean up. Frames use synchronized terminal output.

JLine receives **hard-delimited rows**: each attributed line ends with a newline so `Display.resize` cannot concatenate independent short rows. Every draw supplies an explicit physical cursor at column zero of the last new row, inside the new content even after a panel shrinks; never rely on a stale cursor or pending-wrap state.

Normal inline resizing uses native terminal history reflow and JLine live-region reflow, with a **150 ms debounce** after the last resize (`render/due?` retries even without input). Full-screen geometry changes reset only the alternate screen. The sole inline reanchor case is when the old live region, measured after reflow, exceeds the viewport and its origin is lost: clear only the visible live screen and establish a new origin. This condition stays latched across subsequent resizes, even while the transcript hides the normal screen. **Never clear terminal scrollback**, on resize, transcript toggles or epoch changes.

### Command-line startup and print mode

`startup.clj` carries out what the command line asks of the TUI: `startup/init` (merged into the initial state) pins `--model`/`--agent`/`--variant` (`:pins`: `chat/handle-config-updated` doesn't let the server's `select*` replace them; `selection/choose` unpins) and keeps the prompt, `-f`'s contexts and `-c` in `:startup`. `on-ready` (initialize answered) sends `selectedAgentChanged`/`selectedModelChanged` (so the server offers that model's variants) and, for `-c`, lists the chats; `handle-continue` opens the latest (its `chat/open` response goes onto the server queue, behind the replay, as `:startup-continued`). `startup/tick`, run at the end of every `:eca-tick` (empty ones too), sends the prompt once `server-ready?`: models in, no `$/progress` task running, none started for `quiet-ms` (a prompt sent before models sync fails "No available model found"). `after-turn` applies `--title` once the first turn is over: the server's generated title for a new chat would replace an earlier one.

`headless.clj` is print mode and the lists, without charm: the same `server.clj`/`protocol.clj`, a loop over the server queue (`handle-message` / `handle-content`), initialize without the `askQuestion` capability, `await-ready` as above, then one `chat/prompt` (`prompt-params`: `@path`s spelled out like the TUI's, `-f` contexts, stdin as a `text` context). It rejects calls with `manualApproval` (never approves: the server already applied trust and the user's rules), cancels questions, and finishes on the chat's `progress: finished`, whose `error` (servers ≥ 0.169) makes the exit code 1. The answer (`final-text`) is the assistant text after the last tool call, else before it, else the server's notes (command output). stdout only gets the answer or JSON; warnings go to stderr, progress too when it's a terminal. Tests run it against `test/eca_cli/fixtures/headless_eca.clj`, a scripted server recording what it receives.

### Welcome screen

A new chat opens on a `:welcome` item, the first of `:items`: `welcome.clj` builds it from the state, `view/welcome.clj` draws it (a box titled with the versions; logo | greeting, model, agent, workspace | tips and recent chats, folding into fewer columns as the width shrinks). `make-init` and `/new` put it in (`welcome/fresh`); `welcome/refresh` rebuilds it in place as the facts arrive after startup:

- the server's version: the managed install's `eca-version` marker (`:eca-version` in opts), else `eca --version` run in a cmd (`:server-version`)
- the model, variant and agent: `config/updated` (`chat/handle-config-updated`); later picks don't update it, as in Claude Code
- the recent chats: `chat/list` after `initialize` (`:recent-chats-loaded`)

Before committing the welcome to terminal history, `welcome-settled?` requires both an empty `:welcome-pending` set and every `:init-tasks` entry to be `:done?` (`$/progress`). Early config can precede model discovery, so receiving config alone is insufficient. Disconnect or the first user item releases this wait.

Resuming a chat (`/chats`, `chat/cleared`) and `/clear` drop it. The server's default `welcomeMessage` (it starts `# Welcome to ECA!` and is written for editors) is dropped; one the user configured follows the box (`welcome/custom-message?`). The logo is braille traced from eca's `images/logo.png`, 18×8 cells: the cubes in the accent colour, the `>` in bold.

### Quitting

Ctrl+C and Ctrl+D go through `commands/press-quit-key`, as in Claude Code. Ctrl+C clears a typed input, or stops a running turn (`chat/cancel-turn`, Esc's path); neither counts as a first press. Otherwise the first press sets `:quit-armed {:key :at}`, which the view shows in the status line's place, and a timer cmd sends `:quit-hint-expired` after `quit-window-ms` (ignored if a newer press re-armed). A second press of the same key within the window runs `cmd-quit`. Ctrl+D counts only on an empty input, where it isn't delete-forward. `msg/quit?` and `/quit` quit at once.

On exit, `render/finish!` bypasses the resize debounce, leaves the alternate screen if necessary, and flushes all remaining inline history (including streaming text) without a prompt/status area. `--fullscreen` does not print chat into terminal history. Cleanup steps are independent and exception-guarded: disable bracketed paste, flush the final frame, stop the renderer (end synchronized output, disable mouse reporting, leave the alternate screen, show the cursor), restore terminal attributes, then close the terminal. A failed output stream must not prevent the later restorations.

### Key files

- `src/eca_cli/program.clj` — batched event loop, `:frame` callback, bracketed paste, resize/repaint scheduling and independent cleanup
- `src/eca_cli/render.clj` — pure frame planner and JLine terminal executor for inline/history and alternate-screen rendering
- `src/eca_cli/transcript.clj` — item finality, committed boundary, epochs and removal/rebasing ledger
- `src/eca_cli/server.clj` — process spawn, Content-Length JSON-RPC framing (synchronized writes that return false instead of throwing once the server is gone), reader thread, exit report, queue drain
- `src/eca_cli/protocol.clj` — message constructors, request ID tracking, response correlation
- `src/eca_cli/state.clj` — Elm state machine, ECA content handlers, all key bindings (the list `?` / `/keys` shows is `commands/keybindings`: keep it in step)
- `src/eca_cli/chat.clj` — chat content handlers, tool-call lifecycle, approvals queue, chat routing/switching, prompt submission
- `src/eca_cli/commands.clj` — slash commands: local registry, server commands (`chat/queryCommands`), dispatch, `/` picker items
- `src/eca_cli/question.clj` — `chat/askQuestion`: question queue, `:asking` keys, answers
- `src/eca_cli/picker.clj` — the pickers (model, agent, variant, chat, prompt history, `@`/`#`): filtering, selection, `at-label`
- `src/eca_cli/selection.clj` — model / agent / variant: `choose` (pickers and keys alike), Shift+Tab / Alt+T / Ctrl+P·F2 cycling, recent models (picked ones, in the XDG state file `eca-cli-recent-models.edn`)
- `src/eca_cli/editor.clj` — Ctrl+G: the prompt in `$VISUAL` / `$EDITOR` through `program/external`
- `src/eca_cli/browser.clj` — opens a login's URL in the browser: `open` on macOS, `xdg-open` in a graphical session only
- `src/eca_cli/clipboard.clj` — copying: OSC 52 through the renderer (`copy-in`) and the platform's clipboard tool
- `src/eca_cli/startup.clj` — the command line's prompt, `-f`, `-c`, `--title` and `--model`/`--agent`/`--variant` pins in the TUI
- `src/eca_cli/headless.clj` — print mode (`-p`), `--list-models`, `--list-chats`
- `src/eca_cli/mcp.clj` — `:mcps` (`tool/serverUpdated` / `tool/serverRemoved`), the `/mcp` panel and its per-state actions (`actions-for` → `protocol/mcp-server-action!`), the status-line slot
- `src/eca_cli/providers.clj` — `/providers`: the `providers/list` panel (login state, source, expiry, models, quota), log in through `login.clj`'s flow, `providers/logout`
- `src/eca_cli/history.clj` — `/rollback`, `/flag`, `/flags` (jump / fork / remove), `/timeline`: two-step pickers over the chat's `:user` items (`:content-id` from the server's echo) and `:flag` items. Rollback and add-flag make the server clear the chat and replay it.
- `src/eca_cli/view.clj` — `frame` contract, inline/history and full-screen layouts, chat lines (cached, batched), gutter, approval prompt, pickers and login
- `src/eca_cli/view/blocks.clj` — one renderer per chat item type: messages, tool calls (diffs, argument/output boxes), thinking, hooks, links, system notes; blocks run along a bar coloured by kind and state
- `src/eca_cli/view/status.clj` — the status line: segments, priorities, context-window bar, usage/cost/quota
- `src/eca_cli/welcome.clj` / `src/eca_cli/view/welcome.clj` — the welcome screen: the `:welcome` item and what refreshes it / the logo and the box's layouts
- `src/eca_cli/markdown.clj` — markdown → styled, width-wrapped lines (lists, quotes, code, tables); falls back to plain text on failure
- `src/eca_cli/markdown/highlight.clj` — table-driven syntax highlighting for fenced code
- `src/eca_cli/theme.clj` — colour/attribute roles per colour profile (level, background), SGR helpers bringing colours down to the level, tints, `NO_COLOR`
- `src/eca_cli/graphics.clj` — inline images: what the terminal supports (kitty's graphics protocol, through tmux's passthrough), placements, ids, placeholder rows, transmission
- `src/eca_cli/wrap.clj` — ANSI/width-aware word wrap for plain text
- `src/eca_cli/chats.clj` — EDN persistence of workspace → chat-id map
- `src/eca_cli/paths.clj` — XDG locations and the home directory. Use `paths/home`, never `(System/getProperty "user.home")`: that comes from the user's account and misses a `HOME` set for one run (the demo's)
- `src/eca_cli/upgrade.clj` — ECA binary resolution and the managed install: latest GitHub release (1h check cache), sha256-verified download, staged + no-replace install into `versions/<version>/`, `eca-version` marker, pruning of unused old versions, offline fallback
- `src/eca_cli/terminal.clj` — sends terminfo `enacs`: JLine draws `─│┌…` via the alternate charset, which under screen/tmux terminfo (SO/SI) shows as `qqqq`/`xxxx` unless G1 was designated as DEC graphics first. And the colour profile: level, `ECA_CLI_THEME`/`COLORFGBG`, italics (not under a `screen` `TERM`), the OSC 11 background and OSC 4 palette queries and their answers
- `src/eca_cli/version.clj` — eca-cli's version from the `ECA_CLI_VERSION` jar resource (`dev` in a checkout); sent as `clientInfo.version`
- `build/eca_cli/dist.clj` — `bb dist` / `bb release-version` (not shipped)
- `build/eca_cli/demo.clj`, `build/demo/fake_eca.clj` — `bb demo` and the scripted server it records against (not shipped, see below)
- `build/eca_cli/term_html.clj` — terminal lines to HTML in a colour scheme (`schemes`), and to PNG with headless Chrome: `bb demo`'s frames, `bb theme`'s pictures
- `build/eca_cli/theme_sample.clj`, `build/eca_cli/theme_preview.clj` — `bb theme`: a sample chat with every colour role, drawn with the real renderers (long-standing public ones only, so any version draws it for before/after comparisons)
- `install` — the curl-able install/update script
- `.github/workflows/ci.yml` — tests, build, per-OS smoke tests, release

### Distribution and releases

Every push to `main` is a release, no tag needed (`.github/workflows/ci.yml`): unit tests + lint, `bb dist`, a smoke test of each binary on its own OS (Linux x86_64/arm64, macOS Intel/Apple silicon), a GitHub release tagged `<version line>.<commit count>` (`0.2.117`) with notes listing the commits since the previous release, then the `install` script run against it on Linux and macOS. PRs run everything but the release; docs-only pushes don't trigger it.

- Binaries are self-contained: a babashka binary with the uberjar appended — bb runs the `-main` of a jar glued to itself, so users need neither bb nor a JVM. No GraalVM: one Linux job builds every platform by concatenation. Linux x86_64 embeds bb's fully static (musl) build, so it runs on NixOS/Alpine; bb's arm64 Linux build still needs glibc.
- The embedded bb is the release CI tests with (`BB_VERSION` in the workflow); `bb dist` embeds the version of the bb running it unless `--bb-version` says otherwise.
- Version: `eca-cli.dist/version-line` (`0.2` since inline images, `0.1` before; bump by hand for milestones, a minor release) + `git rev-list --count HEAD`, so a commit always gets the same version (needs full history: `fetch-depth: 0`). `bb dist` stamps it into the jar as the `ECA_CLI_VERSION` resource.
- charm.clj's JVM-only deps (JLine, core.async) are excluded in `bb.edn`: bb embeds its own, and they'd bloat the jar ~10x.
- Assets: `eca-cli-<linux|macos>-<amd64|aarch64>.tar.gz` (holding `eca-cli`, owned by root:root), `eca-cli.jar` (`bb eca-cli.jar` anywhere), each with a `sha256sum -c` compatible `.sha256`. The `install` script relies on these names: it downloads the platform tarball from the latest (or `--version`) release, checks its sha256, runs `--version` on it next to the destination, then renames it over the old binary.

### Demo GIF

`demo.gif` (the README's, at the repo root like the other ECA clients') is recorded by `bb demo [out.gif]` (`build/eca_cli/demo.clj`). It runs eca-cli from source in the default inline layout in a private tmux server against `build/demo/fake_eca.clj`, a scripted ECA server (made-up models, chats and MCP servers, one conversation written in advance: read a file, propose an edit, sum up), in a demo project at `~/dev/my-app` under a temporary HOME. HOME and the `XDG_*` dirs point there, so the user's chats file and config are neither shown nor written. `play!` is the storyboard (keystrokes, waits on screen text); frames are captured with `tmux capture-pane -e -N` (`-N` keeps the ends of rows, which a user message's band fills) whenever the screen changes, turned into HTML in the README's scheme (`term-html`), screenshotted by headless Chrome and assembled by ffmpeg. The pane's style has the scheme's background and its `pane-colours` the scheme's palette colours eca-cli asks for, which tmux answers eca-cli's colour queries with, so its colours are drawn for it. The version shown is `bb release-version`'s. Look through the frames before committing a new GIF: the repo is public.

### ECA binary discovery order

Same as eca-emacs:

1. `--eca` flag (a path, or a command on PATH)
2. `eca` on PATH — used as-is, never updated by eca-cli
3. Managed binary `~/.cache/eca/eca-cli/versions/<version>/eca` (`$XDG_CACHE_HOME`), `<version>` from the `eca-version` marker — auto-installed and auto-updated to the latest release; on Linux x86_64 the static build (runs on NixOS/musl). A missing `eca-version` marker forces a reinstall. An installed version is never overwritten; older ones (and the pre-versions `~/.cache/eca/eca-cli/eca`, still started while it's the only install) are deleted once no process runs them (macOS denies file access to a server whose binary got deleted, eca-emacs#355).

### Session persistence

eca-cli generates a new chat's id itself (`chat/submit-prompt`, as the protocol recommends) and persists it to `~/.local/state/eca/eca-cli-chats.edn` (`$XDG_STATE_HOME`) keyed by workspace path; tests redirect that file (`test-support/isolated-chats-file`). Each startup begins a fresh session — no auto-resume. Use `/resume` (or `/chats`) to explicitly resume a previous chat: it lists every chat (`chat/list`, limit 0) and `picker/chat-list-loaded` opens the chat picker, filtered by the text typed after `/resume`, or resumes the most recent one for `latest`. Its items (`picker/chat-items`, `[label chat-id title]`) leave out the chat on screen; the label is the title (`Untitled` without one, the start date then a number for titles chats share, never an id) and, after `  •  `, columns lined up across the chats: last active, prompts (`userMessageCount`, else messages), agent, model, then running/inline and `⚑` flags, which `view/render-list` draws muted. Typing filters the title only (`picker/match-text`). `/new` (Ctrl+N) leaves the current chat on the server, as the other ECA clients do when a chat is closed, putting it first among the welcome's recent chats, and removes its entry from the chats file; deleting is the server's `/delete-chat` (it asks for `confirm`). `chat/deleted` (that command, another client, the chat retention) drops the chat from the recent ones, and for the chat on screen starts a fresh one (`chat/handle-chat-deleted`): the server tombstones a deleted id.

Chat routing: `chat/contentReceived` is shown only for the chat on screen, or nested under a spawn call for its sub-agents; other chats' messages are dropped. `chat/opened` for another chat (the server forked one off this one: `/fork`, `/btw`) switches the view to it (`chat/switch-to-chat`); the `chat/prompt` response never takes `:chat-id` back. `chat/cleared` only applies to the chat on screen.

### Slash commands

The `/` picker only helps find a command's name: a space leaves it, `/`, the name and the arguments going on in the input (`picker/leave-command-picker`), and Enter on a name nothing matches dispatches what was typed. Test commands by typing them key by key through `update-state`: setting the input and pressing Enter skips the picker. `commands/dispatch-command` handles Enter on `/…`: eca-cli's registry first (with arguments, a name the server also has goes to the server, e.g. `/model x/y`); otherwise the text is sent as a prompt and the server runs its own command (`/compact`, `/fork`, MCP prompts, skills…). Text that only starts with a slash (a path) is a message. A name neither knows is rejected only once the server's list is loaded. The list comes from `chat/queryCommands` into `:server-commands`: fetched after `initialize` and whenever the `/` picker opens. Server commands eca-cli runs itself, as eca-emacs does (`/resume`, the chat picker), are left out of it (`commands/run-by-eca-cli`), so the picker, the signature above the prompt and dispatch use eca-cli's. A registry entry with `:optional-args? true` gets what follows its name (nil without) and runs right away when picked in the `/` picker; `:args? true` ones go to the input for their arguments.

### Context references (`@` / `#`)

As in eca-emacs: `@` at the start of a word opens a picker of contexts (`chat/queryContext`: files, directories, MCP resources; `cursor` and the deprecated `repoMap` left out), `#` one of paths (`chat/queryFiles`). Labels are relative to the workspace when inside it, directories end in `/` (`picker/at-label`); server items sit in the picker as `[label context]`. Answers carry the query they were for and are dropped when the user typed on. Picking with `@` adds the context to `:pending-contexts` and `@label` to the text; with `#`, only `#label`.

On send (`chat/start-turn`), the contexts are the picked ones whose `@label` is still in the text, plus workspace files named by hand with `@` (only tokens that look like paths, with a `/` or `.`, so pasted code's `@Override` or `#include` stay text). The text the server gets spells them out (`expand-refs`): `@/full/path`, and the bare full path for `#`. The chat shows what was typed.

### MCP and provider actions

`/mcp`: Enter on a server opens its actions (`mcp/actions-for`, by status); they're notifications and the result comes back as `tool/serverUpdated`. Enable/disable rewrite the user's ECA config file, and log out drops the server's stored OAuth credentials (server-side, global): only start/stop are harmless to try against a real config. `/providers` logs in through the same `:login` flow as a prompt needing login; with no pending message the login ends in `:ready` with a note.

A login step with a URL is made usable as eca-emacs does (`login/handle-eca-login-action`): an `authorize` URL is opened in the browser when there's one (`browser.clj`: `open` on macOS, `xdg-open` only in a graphical session, never a text browser on our terminal), sent to the clipboard (`clipboard/copy-in`'s OSC 52, which works over SSH, plus the platform's tool) and shown whole, cut into unindented rows of the terminal's width (`view/url-rows`): an OAuth URL runs to 400 characters, and JLine cuts a line wider than the terminal. A `device-code` login copies the code and opens the URL.

### Protocol reference

ECA protocol spec: `../eca/docs/protocol.md`
