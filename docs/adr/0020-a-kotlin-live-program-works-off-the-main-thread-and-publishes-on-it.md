---
status: accepted
---

> 2026-12-06: the Kotlin library was removed; upstream's is used instead.

# A Kotlin live program works off the main thread and publishes on it

Decided in #260, the first live-program ticket of spec #257, which left the
threading rule to it. ADR 0006 (a native session owns one worker; commands
run in the order they were submitted) and ADR 0014 (the JavaScript driver
has one owner) are the precedents. ADR 0019's first slice assumed this rule
for `show`; this record makes it the rule for every call.

## What happened

Every call of the generated binding is blocking: it sends a command to the
session's Rust worker and waits for the reply (ADR 0006). The Swift library
makes those calls on the main actor, and then decodes the tree's JSON there
too. With a large tool result in the tree that freezes the main thread for
as long as the work takes, on the delivery and again on every keystroke
after it: about 26 s in a debug build at the 8 MiB result limit (#256).
The spec asks the Kotlin library not to copy that where coroutines make it
natural.

## The decision

- **One thread of control owns a live program**: in an app, the main thread.
  What it shows (`root`, `state`, `errors`, the limit flags, `isBlocked` and
  the rest) is Compose state, read there. Every call that reaches the core
  (`show`, `set`, `write`) is a suspending function, called from a coroutine
  on that thread's dispatcher, such as a view model's scope.
- **Calls run one at a time, in the order they were made**, behind a fair
  mutex. A call runs all of its work (the core's calls, through JNA to the
  session's worker, and decoding what they return into the element tree)
  on a worker dispatcher, `Dispatchers.Default`, and then publishes one
  immutable display, the whole of what that call produced, on the calling
  dispatcher. The main thread does a constant amount of work per call,
  whatever the size of the tree.
- **A call that has its turn finishes.** Its work runs under `NonCancellable`,
  so a coroutine cancelled during it still publishes what the session did;
  what is shown and what the session holds never disagree (#268). A call
  cancelled while waiting for its turn does nothing.
- **Disposal never waits for the core.** `dispose` marks the live program
  ended at once; when a call is in progress, that call releases the session
  when it finishes. Later calls refuse with `Disposed`.

What runs where:

| Work | Where |
|---|---|
| Reading what is shown | the owning thread (main) |
| Waiting for the turn, publishing the display | the calling dispatcher (main) |
| Parsing, reading the response, replacing the program, writing state or a marker, evaluating, the snapshot and version | the worker dispatcher, waiting on the session's Rust worker |
| Decoding the tree, the snapshot, the parse result's diagnostics and the response bundle | the worker dispatcher |
| Creating the session, marking binding props and registering library functions | the constructor's thread (short calls, no evaluation) |
| A library function's Kotlin implementation, when the core calls it while evaluating (#269) | the session's callback thread (ADR 0009), while the call waits on the worker dispatcher; a call back into the same live program from there is refused, not queued; functions of two live programs that call each other can wait for each other for ever, so neither may call back into a live program whose function may be calling it |
| Releasing the session | the thread that disposes when idle, else the worker dispatcher at the end of the call in progress |

`ThreadingTest` proves it with dispatchers the test controls: the main
queue keeps running while the core's work waits on the worker; nothing is
published until main runs; and for a tree of about 900 KB the worker
allocates megabytes while main allocates under 100 KB (counted per thread
by the JVM, not by a clock), for a show and for a state write. Order,
cancellation and disposal in flight are proved the same way.

## Considered and rejected

- **Blocking calls confined to the main thread**, as the Swift library does.
  Simple, and a click's result is drawn in the same frame, but it is the
  freeze #256 records.
- **Blocking calls from any thread, under a single-owner rule.** It leaves
  every app to move the work off the main thread itself, and two owners
  would race on what is shown.
- **A thread of the library's own per live program.** The session already
  has its own worker for the Rust side (ADR 0006), and the mutex already
  gives one order; a second thread would only add a hop.
- **Suspending reads.** What is shown is immutable once published, so
  reading it needs no turn.

## Consequences

- Observable results are the core's, exactly; only when they reach the main
  thread changes. Upstream's renderer runs everything on the JavaScript
  thread; a call here publishes a frame or more after it is made.
- A write from a drawing can arrive after an evaluation it did not see. The
  Swift library's rule for that carries over: a marker from an earlier
  evaluation writes only while the same marker is at its place in the tree
  now, and otherwise refuses as stale.
- The tool provider driver (#81) attaches to the same queue: a delivery is
  one call whose finish, evaluation and decoding run on the worker and whose
  display is published on main. That is the lane the Swift design for #256
  describes, without the lease, because nothing here calls the session from
  the main thread.
- Forms, actions and host events (#261) are calls of the same kind.
- A drawing of a large tree still costs what Compose spends on it on the
  main thread. #262 moved the one such cost that grows with a single
  element, laying out a long text, to a worker, drawing only the lines in
  view (`kotlin/OpenUICompose/README.md`, "Long text"); a tree of very many
  elements is still composed and laid out on the main thread.
