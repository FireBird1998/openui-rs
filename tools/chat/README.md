# The chat app

A sandboxed Mac app that sends the open thread to the Thesys Gateway's Chat
Completions endpoint and draws each answer natively as it streams, with
upstream's Swift OpenUI runtime (`packages/swift-lang`, products `OpenUI` and
`OpenUILang`) and its Intelligent UI library
(`packages/libraries/intelligent-ui-swift`, `OpenUIIntelligentUI`). SwiftPM
fetches both by URL from `https://github.com/thesysdev/openui.git`, whose root
`Package.swift` exposes `OpenUI`, `OpenUILang` and `OpenUIIntelligentUI`.
Upstream's README says `from: "1.3.0"`, but the repository has no SwiftPM
release tag (its tags are npm packages'), so the app pins the commit that
merged both packages, `73b7d49938b38d1df25f61ec31e1497953254399`; move to
`from: "1.3.0"` once that tag exists. Set `OPENUI_CHECKOUT` to a local
checkout of thesysdev/openui to build against it instead (SwiftPM then drops
the `openui` pin from `Package.resolved`; do not commit that). swift-lang
needs Swift 6.4 (Xcode 27). Each answer is drawn by
`OpenUIView(program, isStreaming:, state:)` with the library set by
`.openUILibrary`; the runtime owns the session, and the answer keeps its
state so entered values survive a redraw. The app does not link the core's
Rust binding.

It asks for the Intelligent UI library in full prompt mode: the system
message is lang-core's prompt for that library,
`Sources/ChatKit/Library/intelligent-ui-prompt.txt`. The Swift runtime cannot
write a prompt: upstream builds it on a backend with lang-core's
`generateSystemPrompt` from the exported spec (`IntelligentUI.library.specJSON`)
and the TypeScript library's `promptOptions` without the HtmlView clause. The
app has no backend, so it keeps the last copy upstream shipped,
intelligent-ui-swift's `expected-prompt.txt` test fixture (removed upstream in
30cd0bb62). The Gateway's cloud prompt mode names react-ui's library, which
this one is not. A test checks the prompt lists every component in the
library's spec; it cannot check the rest of the text.
Why it started as SwiftUI on the Swift binding:
[ADR 0018](../../docs/adr/0018-the-chat-app-is-swiftui-on-the-swift-binding.md).
The plan for the rest is spec #129.

The **Threads** sidebar lists this app's conversations in Thesys, newest first.
Select a thread to reopen it, or use **New Chat** to start a blank one. The first
message supplies the title. The row's actions open a rename dialog or delete
the thread immediately. Deleting the open thread returns to a blank chat.
A new thread appears in the sidebar once its first turn is saved. Failed
turns show an error and leave the saved transcript in place. If an append's
result is uncertain, the app reads the stored items before sending another
message.

## Run it with your key

1. Build and open it:

   ```bash
   scripts/chat.sh run
   ```

   This builds the app (no Rust), wraps it as
   `target/chat/debug/Chat.app` with its resource bundles in
   `Contents/Resources`, signs it ad hoc for this Mac with the
   sandbox entitlements in `App/Chat.entitlements` (network client and server),
   and opens it. `CHAT_BUILD_DIR` and `CHAT_APP_DIR` put the SwiftPM build
   and the app elsewhere, for example in a scratch folder.
2. Open **Chat > Settings…** (⌘,), paste your Thesys API key into the field
   and press **Save**. The key goes into your login Keychain under the
   service `dev.openui-rs.chat`; the field is cleared and the key is never
   shown again. **Remove Key** deletes it.
3. Type a message and press Return (Shift-Return for a new line), or click a
   starter. While an answer runs, the send button is a stop button.
4. Use the toolbar to select a model or switch the theme. The model
   selection is shared and saved. The app follows macOS appearance until you
   flip the toggle, then remembers the chosen light or dark theme.

Saving a new key, or removing it, while an answer is arriving stops that
answer: no further request is made under the old key, and the answer is not
saved to the thread (#299). The callout says the key changed.

After a rebuild the app's ad hoc signature changes, so macOS may ask once for
your login password before the app reads the key: choose **Always Allow**.

## What to try and what to report

Please report back, for each item, what you saw. Copy the Gateway's message
from the red callout when there is one (it is selectable). No key appears in
it: the app takes the key out of any message it shows.

1. **A first message.** Click "Compare breakfast nutrition". Does an answer
   stream in and draw (a table, a chart, cards)? If nothing draws, is the
   bubble empty (an answer with no OpenUI Lang program draws as nothing, as
   in the template)?
2. **The default model.** The app asks for `anthropic/claude-sonnet-5.5`.
   Does the Gateway accept it, or does the callout show an error? Quote the
   error exactly. An explicit model refusal selects and remembers
   `google/gemini-3.6-flash-free` for the next send. The callout stays
   visible until you send again.
3. **The Intelligent UI library.** Do the answers use its components (`Col`,
   `Title`, `Text`, `Card`, `Table`, `Chart`, `Form`…) and draw, or do they
   use names it does not have, or plain prose?
4. **Stop.** Send "Help me pick a car" and press stop while it streams. Does
   the partial answer stay, with no error?
5. **The error shape.** In Settings, save a deliberately wrong key (for
   example `not-a-key`), send a message, and quote the callout. Then save
   your real key again. Say whether the error came at once or after the
   answer had started (the cookbook says the Gateway reports some errors,
   such as an unknown model, inside a successful stream). A failed request
   restores the thread to its committed turns.
6. **A follow-up.** After an answer, send "Make it shorter". Does the second
   answer take the first into account?
7. **Actions.** Click a button or submit a form in a new or reopened answer.
   Check that a reply streams and the user bubble shows the action label.
   A submission with entered fields shows a collapsed **Form data**
   disclosure. After the next reply finishes saving, use a control in an
   earlier answer. Absolute HTTP and HTTPS links open in the default
   browser. If an action reply fails, the callout shows the reason and
   the thread returns to its pre-action turns.

If anything fails without a message, open Console.app, filter on the process
`Chat`, and send what it shows around the failure (the app logs no requests
and no key).

### Notion sign-in

Chat reuses a dynamic client registration with its issuing authorization
server and original loopback redirect. A failed Keychain write keeps the
registration in memory for a retry while Chat is running. A token refresh
whose Keychain write fails is kept in memory the same way (#289): a provider
that rotates refresh tokens has already retired the saved one. The next
attempt saves it before using it, and removing the server drops it. An expired client
secret requires a replacement, and the previous saved grant stays in place
until that replacement signs in and saves successfully.
[MCP client registration](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/client-registration#authorization-server-binding) ·
[Swift SDK 0.12.1 registration handling](https://github.com/modelcontextprotocol/swift-sdk/blob/a0ae212ebf6eab5f754c3129608bc5557637e605/Sources/MCP/Base/Authorization/OAuthAuthorizer.swift#L673-L697) ·
[RFC 7591 registration response](https://www.rfc-editor.org/rfc/rfc7591.html#section-3.2.1)

Chat saves a completed OAuth grant before fetching tools so a failed tools
request can be retried without signing in again. If Settings refuses a
newly added server's tool list, Chat clears its saved grant because the
server has no Settings entry. The registration stays in memory for the
next attempt. If a registration response is lost, Chat has
no issued client ID to retain. RFC 7591 returns that ID in the successful
response. [RFC 7591 registration response](https://www.rfc-editor.org/rfc/rfc7591.html#section-3.2.1)

Use your own Notion account in the browser. Report the app's status or
error text and the tool count or a few tool names. Keep callback URLs, codes,
keys, tokens and account details private.

- [ ] Open **Chat > Settings… > MCP Servers**. Enter
  `https://mcp.notion.com/mcp` and click **Connect**. Confirm the browser
  opens Notion, lets you grant access to the intended workspace, then
  shows OpenUI Chat's loopback confirmation page. Report where the flow
  stops if you do not see that page.
- [ ] Expand the server in Settings. Check which tools are listed and
  that their switches start on. Turn one off, quit and reopen Chat,
  then use **Refresh Tools**. Report whether the tool list refreshes
  with that switch still off and whether the browser opens again.
- [ ] After the access token expires, use **Refresh Tools** again. Report
  whether the tools refresh without a browser. If refresh fails, report
  the message, whether the previous tools and switches stay visible, and
  whether **Sign In Again** completes.
- [ ] Check that the list loads despite Notion returning HTTP 405 to a
  standalone GET. In SDK 0.12.1 the optional standalone SSE GET stops
  on 405. Chat disables that GET and accepts JSON or SSE response bodies
  on Streamable HTTP POSTs. The loopback test verifies listing against a
  fixture with that 405 and a tools page returned as POST SSE.
- [ ] Use **Remove** if you want to delete this server and its login
  from Chat. Report whether adding it again repeats browser sign-in.
- [ ] Verify the real Keychain store. After connecting, locate the generic
  password item for the server under the `dev.openui-rs.chat` service.
  Use **Remove** and confirm the same item disappears from the Keychain.
  Keep the item's contents private.
- [ ] Inspect the signed `Chat.app` bundle with
  `codesign -d --entitlements :- /path/to/Chat.app`. Confirm exactly
  three entitlements are true: `com.apple.security.app-sandbox`,
  `com.apple.security.network.client`, and
  `com.apple.security.network.server`.

See [Notion’s MCP client guide](https://developers.notion.com/guides/mcp/build-mcp-client)
for its discovery and refresh behavior. The checklist requires a live
Notion account. The local tests use synthetic credentials.

### Tools in a chat

Each answer offers the model the enabled tools of the servers in **Chat >
Settings… > MCP Servers** (#155), as Chat Completions function tools: the
tool's description and input schema as the server listed them, under a
name made safe for the model (the tool's name with every character outside
`A–Z a–z 0–9 _ -` made `_`, cut to 40 characters, then `_` and 12 hex digits
of a hash of the server address and the exact name). That name always means
the same server's tool, so look-alike names on two servers never mix up.

- A tool its server marks read-only runs at once. Any other tool shows
  **Allow**, **Always allow this tool** and **Decline** above the composer,
  with the server address and the arguments. Declining sends the model a
  refusal as the tool's result. **Always allow** is kept per server and tool;
  Settings lists it under the server with **Revoke**.
- The prompt shows the arguments in full as compact JSON, with invisible
  and direction-changing characters (bidi controls such as U+202E, U+2028,
  U+2029, C0 and C1 controls) written as `\u{…}`, as tool names are.
  Arguments that name the same key twice in one object (keys compared as a
  Swift dictionary compares them) are a malformed call: the tool does not
  run and the model gets an error as its result, since the person would
  see both values and the tool get one.
- No answer in the prompt is the default button, so Return allows nothing;
  Escape declines. Apple's alert guidance says to avoid a default button
  when people should read an alert rather than press Return. Each prompt is
  a fresh view, and a press answers only the prompt it was shown on, so a
  second press cannot allow the next call.
- The tool's result goes back to the model as lang-core's `extractToolResult`
  reads it: structured content first, else the text, as JSON when it parses.
  A tool's error, a failed call, an unknown tool or unreadable arguments
  goes back as the result too, as the cookbook's tool loop does.
- Each answer shows its calls under a collapsed timeline, worded as
  react-ui's: **Working** while the answer is being made, then **Behind the
  scenes** (with "· N failed" when calls failed). Opened, each row reads
  "Using …", "Used …" or "… failed" (the tool's name in words, or one of
  react-ui's built-in labels such as "Searched the web"), or waiting,
  declined or stopped; opening a row shows its arguments, then its result.
  Names are shown with invisible characters written as `\u{…}`, and with a
  fully escaped line when a name is not plain ASCII.
- One answer makes at most 10 model calls (#129, amendment 5). If the tenth
  still asks for tools, they run, no eleventh call is made, and the answer
  says so.
- One reply may ask for at most 64 tool calls
  (`ChatThread.maxToolCallsPerReply`). A reply that asks for more runs none
  of them, not even the read-only or always-allowed ones: the answer ends at
  that reply's text and says so, as at the tenth model call. This is a
  departure from upstream's template, whose tool loop has no cap; the
  product manager set it on 2026-12-06 after #155's review found that one
  reply could ask for about 40,000 calls within its 1 MiB, each run
  unprompted when read-only and its result kept, re-sent and stored. A
  stored answer with a reply past the cap is refused when the thread is
  reopened, as one past the model calls is.
- **Stop** during a tool call or an approval ends the answer: the call is
  cancelled and the model's next request gets "stopped" as its result.
- A saved thread stores each call as a `function_call` item and each result
  as a `function_call_output` item between the person's message and the
  answer's text, as the template's server stores them, and reopening it
  rebuilds the timeline.

Bounds: one reply's tool calls hold at most 1 MiB of call IDs, names and
arguments (`ThesysGateway.maxToolCallBytes`, the same 1 MiB as a line from
the Gateway and an answer's text), and every piece, and every event of none,
counts toward it. A reply's tool calls run only when its first finish reason
says it finished (`tool_calls` or `stop`). Only the first choice is read: a
streamed choice whose `index` is not 0 is ignored (one with no index is read
as the first, as upstream's adapter reads `choices[0]`).

To try it (report what you saw): with Notion connected, ask "Find my most
recent page" (a read-only search runs without asking), then "Create a page
called Test" (Chat asks first; try Decline, then Always allow). Open
**Behind the scenes** under each answer. Reopen the thread from the sidebar
and check the timeline is still there. Revoke the permission in Settings and
ask again. Press stop while a prompt waits.

### A drawn answer's own queries and mutations (#156): not yet

A drawn answer's `Query` and `Mutation` do not reach the MCP tools yet:
no `.openUITools` provider is set, so, as in the template, a query keeps its
defaults and a mutation does nothing. Swift-lang can take a provider, but
the model would also have to be told about the tools, and the prompt cannot
say so. The system message is a fixed copy of lang-core's prompt for the
library without tools; lang-core's `generateSystemPrompt` with `tools` adds
the tool list and also turns on its Query, Mutation, Data Workflow and
filter sections and changes its verification rules. The Swift runtime has
no prompt generator, the app has no backend, and it no longer links the
core's binding (whose `crates/openui-lang/src/prompt.rs` has one), so there
is no way here to write that prompt. Unblocking it needs one of: a backend
that runs `generateSystemPrompt`, the binding's prompt generator linked
again, or a prompt generator in swift-lang upstream.

## How it is built and tested

- `Sources/ChatKit/KeyStore.swift`: the key store interface and its Keychain
  implementation (a generic password item, no access group).
- `Sources/ChatKit/Gateway.swift`: the Gateway client interface and its
  implementation over an HTTP transport, reading OpenAI-format server-sent
  events.
- `Sources/ChatKit/ChatThread.swift`: one thread, sending, stopping, errors,
  and each answer's program (`AssistantTurn`). `ChatView.swift`'s
  `AnswerView` draws it. A press reaches the thread as a `ChatAction`:
  `@ToAssistant` (or a button without an action) comes through
  `.onOpenUIAction` and becomes the next user turn, written as react-ui's
  `buildActionUserMessage` writes it; a link (`@OpenUrl` or a markdown
  link) also comes through `.onOpenUIAction`, as `.openURL` (the runtime
  opens nothing itself), and opens only if it is an absolute HTTP or HTTPS
  URL.
- `Sources/ChatKit/Message.swift`: a port of lang-core's message protocol
  (`parseMessage`, `buildMessage`); `Tests/ChatKitTests/MessageTests.swift`
  checks it against the corpus's goldens.
- `Sources/ChatKit/Conversations.swift`: the Conversations client. It uses a
  frontend token scoped to `demo-user` and `openui-mac-chat` for the sidebar
  and a bearer-key request to append each turn. The workspace reconstructs
  messages from the stored items when a thread is opened.
- `Sources/ChatKit/ChatTools.swift` and `ToolViews.swift`: the tools offered
  to the model, their safe names and how names are shown, the timeline and
  the approval prompt. `ChatThread` runs the calls; `MCPSettings` is the
  toolbox, shared by Settings and the chat windows.
- `Sources/ChatKit/Library/`: the Intelligent UI system prompt.
- `Sources/ChatKit/JSON.swift`: `JSONValue`, copied from OpenUINative.
- `Tests/ChatKitTests/`: tests with an in-memory key store and recorded
  exchanges in `Recordings/`. Those recordings are shaped by hand in OpenAI's
  format until a real run supplies real ones.

```bash
scripts/chat.sh test       # the chat app's tests

# A debug build shows a recorded answer without a key or a request:
open --env CHAT_REPLAY_ANSWER="$(cat answer.oui)" target/chat/debug/Chat.app
```

## Dependencies

Upstream's Swift packages come from thesysdev/openui (MIT, `LICENSE`) at
`73b7d49938b38d1df25f61ec31e1497953254399`, linked: the `OpenUI`,
`OpenUILang` and `OpenUIIntelligentUI` modules. Their macros need
swift-syntax 604.0.0 (Apache-2.0 with Swift Runtime Library Exception,
`LICENSE.txt`), which runs at build time only, as the compiler plugin, and
is not linked into the app.

The app uses the official MCP Swift SDK 0.12.1. The SDK's code is in an MIT
to Apache-2.0 licensing transition. Its CC-BY-4.0 documentation is outside
the shipped app.

| Package | Resolved version | Licence in the pinned checkout | Link status |
| --- | --- | --- | --- |
| swift-system | 1.4.0 | Apache-2.0 with Swift Runtime Library Exception (`LICENSE.txt`) | Linked |
| swift-log | 1.6.2 | Apache-2.0 (`LICENSE.txt`) | Linked |
| eventsource | 1.1.0 | Apache-2.0 (`LICENSE`) | Linked |
| swift-atomics | 1.3.0 | Apache-2.0 with Swift Runtime Library Exception (`LICENSE.txt`) | Resolution only |
| swift-collections | 1.3.0 | Apache-2.0 with Swift Runtime Library Exception (`LICENSE.txt`) | Resolution only |
| swift-nio | 2.94.0 | Apache-2.0 (`LICENSE.txt`) | Resolution only |

Besides openui and swift-syntax, SwiftPM resolved only swift-atomics,
swift-collections and swift-nio in addition to the four linked MCP packages. The linkage audit verifies that the
Chat executable contains none of those three resolution-only packages.

`scripts/check-viewer.sh` checks the package pins, produces the Chat
executable's linker map, and checks its static inputs and Mach-O load
commands. Run just that audit with
`python3 scripts/check-chat-linkage.py` (pass `--disable-sandbox` if needed
in a nested sandbox).

## Request and response limits

An answer may grow to 1 MiB, the runtime's message limit
(`OpenUILimits.messageBytes`, internal to the runtime, so the app repeats
the number); the delta that would pass it ends the answer.
The app cancels the request and shows why under the answer, and refuses a
stored answer past the limit when a thread is reopened. The network clients apply the following bounds.

- `ThesysGateway.maxLineBytes`, 1 MiB: the longest server-sent-event line the
  app buffers. It equals the answer limit; a longer line is
  refused with "The Gateway sent a line longer than 1 MiB."
- `ThesysGateway.maxErrorBodyBytes`, 64 KiB: how much of an HTTP error body is
  read for its message; the rest is not read.
- Conversations reads at most 8 MiB of JSON for each response
  (`defaultHostByteLimit`, the core's `maxJsonBytes`). The sidebar requests the first
  100 conversations, and reopening follows up to 50 item pages.

- MCP bounds each successful HTTP response to the same host input limit,
  each error body to the Gateway's error-body cap, and each tools listing to
  32 pages and 1,024 tool names. An HTTP request has a 30-second resource
  timeout and a browser hand-back has two minutes from opening the browser.
  Callback listener shutdown allows one second (`LoopbackHTTPListener.shutdownDeadline`)
  for its local close and acknowledgement. If that deadline expires, Chat
  closes the native socket directly and reports "The sign-in listener took too
  long to stop. Its port was closed. Try again." The port is free at once, so
  sign-in can be retried immediately. No SDK, specification or upstream value
  exists for this bound. Measured over 1,000 closes each on arm64 macOS 27.2,
  a normal shutdown took a median of 41 µs idle and 68 µs under load, and at
  most 0.756 ms idle and 4.8 ms under load. The maintainer approved this
  one-second value on 2026-11-25.
- The sign-in callback listener serves 8 connections at once
  (`LoopbackHTTPListener.maxConcurrentConnections`), gives each 5 seconds
  and 16 KiB of request head, and since #289 sets no limit on connections in
  all. Each connection's 5-second timer is cancelled when the connection
  closes, so short connections leave no timeout work behind. When all 8 are taken, a new connection evicts the oldest one that has
  yet to send a whole request. Connections that send nothing (a browser's
  preconnect) or a refused request (a favicon) therefore cannot keep the
  real redirect out until the two-minute wait ends. Until #289 the listener
  took 16 connections in all and refused a ninth open one.

### OAuth addresses

Sign-in requests, and opens in the browser, only addresses that
`MCPAuthorization` admits: HTTPS, or plain HTTP to the `127.0.0.1` host of
an `http://127.0.0.1` server address. The host of an HTTPS URL must be
public. A literal address is checked as written, and since #289 a name is
looked up first and every address it resolves to is checked. The
resource metadata, authorization server metadata, authorization,
registration and token URLs are all checked this way. The refused ranges
are listed on `MCPHostAddress.isPublic`: private, loopback, link-local
(including cloud metadata at 169.254.169.254), CGNAT, IPv6 unique local and
link-local, and IPv6 addresses that embed an IPv4 address from those ranges
(mapped, compatible or NAT64); an embedded public IPv4 address is public. Before #289 loopback and
`0.0.0.0` were admitted, and a name was never looked up.

Image and HtmlView have no such rule. A photo URL may name any host, and
an HtmlView page may load images from any HTTPS host. That matches upstream,
where the browser loads both (an image, and the page in an iframe). Those
requests are plain GETs that carry no credentials the app holds. During sign-in the app
sends requests itself to addresses a remote server chose: a registration
POST, an authorization code and verifier, and refresh tokens. The person
never sees those addresses, so a server could otherwise aim them at this
Mac or its local network.
