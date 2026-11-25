# Runtime binding application interface

Taken from UniFFI 0.32.2 output. Generated converters, unsafe/testing
constructors and native-object cleanup machinery are omitted. Capabilities
are objects: ParsedProgram, EvaluationHandle, ActionHandle, ContinuationHandle and WantedToolCall.
They have no application constructor or numeric slot. See [session semantics
and limits](runtime-binding.md).

Apps with an MCP client can call the standalone
`extractMcpToolResult(responseJson: String, limits: ParseLimits)` function in
Swift or Kotlin; WebAssembly exports the same free function. It returns JSON
text with a `value` field or an `error` field containing the tool's raw error
message: the Rust helper's `ToolReported` outcome, which the query manager
reports as `mcp-error` (a `tool-error` is a call that failed). The text is a
`completeToolCall` outcome as it stands. Malformed JSON, a response that
would throw a JavaScript TypeError, and a limit refusal raise `InvalidJson`,
`Evaluation`, and `LimitExceeded`, respectively. The helper applies
`resultSize` (fixed result ceiling), `work`, and `depth` before producing
the outcome. `peakMemory` is an expression-evaluation limit. The helper's
byte ceiling bounds JSON size, and parsing can allocate more than that ceiling.

The helper projects infinity to `null` and negative zero to `0` in JSON.
To preserve those values in a live program, pass the original MCP response
JSON text in the `mcpResponseJson` field of a `completeToolCall` outcome. The
session extracts and delivers the value inside Rust.

A component library comes from the JSON Schema upstream's
`library.toJSONSchema()` prints, or from a library definition in plain-data
form ([library definitions](library-definition.md)). Both are host input,
held to `RuntimeLimits.maxJsonBytes` in bytes (`LimitExceeded`, "host input
byte limit") before they are read: the plain constructor and
`fromDefinition` hold them to the default (8 MiB), `fromSchemaWithLimits`
and `fromDefinitionWithLimits` to the limits given (#140). A schema that is
not JSON is `InvalidSchema`, as before; of the `RuntimeLimits`, only
`maxJsonBytes` applies to a schema. Every other refusal of a definition, a
refused definition as well as malformed JSON, is `InvalidJson` with the
core's message (upstream's text where upstream has one; a dedicated kind is
tracked on #146). Of the `RuntimeLimits`, only `maxJsonBytes` and
`evaluation.depth` apply to a definition; the other fields are accepted and
ignored. Either way the library costs time and memory in step with its size:
action shapes that params refer to are shared, not copied. A defined library's JSON Schema and prompt spec are read as
JSON text, byte for byte as upstream writes them; both are nil for a library
loaded from a JSON Schema. A defined library also gives its system prompt,
`prompt(options)` (upstream's `library.prompt(options)`), and its OpenUI Cloud
config block, `cloudConfig(options, instructions)` (upstream's
`generateSystemPrompt({cloud: true, library: library.toSpec(), ...})`), byte
for byte (#135); both are nil for a library loaded from a JSON Schema. The
library applies its configured limits to the options JSON and Cloud instructions.
Either input longer than `maxJsonBytes` yields `LimitExceeded`. Malformed
options JSON or options nesting beyond three times the effective
`evaluation.depth` plus 32 containers yield `InvalidPromptSpec`. If the
assembled request exceeds that nesting limit or the generator otherwise
refuses it, the binding returns `Prompt` with the core's message. A runtime
session over a defined library given no prompt spec takes its binding props
and root from the definition.

The core requests 512 KiB of stack plus 6 KiB for each array or object on
the deepest path in the assembled prompt request. Deeper options increase
the stack request when they extend that path. At the default
`evaluation.depth` of 256 the core requests at most about 5.2 MiB.
See [Prompt depth](runtime-binding.md#prompt-depth) for the measured cost
at a raised limit and the risk of a crash on iOS.

```swift
convenience init(schema: String) throws
static func fromSchemaWithLimits(schema: String, limits: RuntimeLimits) throws -> ComponentLibrary
static func fromDefinition(definition: String) throws -> ComponentLibrary
static func fromDefinitionWithLimits(definition: String, limits: RuntimeLimits) throws -> ComponentLibrary
func componentNames() -> [String]
func jsonSchema() -> String?
func promptSpec() -> String?
func prompt(options: String?) throws -> String?
func cloudConfig(options: String?, instructions: String?) throws -> String?
```

```kotlin
constructor(schema: String)
// companion object:
fun fromSchemaWithLimits(schema: String, limits: RuntimeLimits): ComponentLibrary
fun fromDefinition(definition: String): ComponentLibrary
fun fromDefinitionWithLimits(definition: String, limits: RuntimeLimits): ComponentLibrary
fun componentNames(): List<kotlin.String>
fun jsonSchema(): kotlin.String?
fun promptSpec(): kotlin.String?
fun prompt(options: kotlin.String?): kotlin.String?
fun cloudConfig(options: kotlin.String?, instructions: kotlin.String?): kotlin.String?
```

Swift (`import OpenUIFFI`); fallible calls throw OpenUiError:

```swift
convenience init(library: ComponentLibrary, promptSpec: String?) throws
static func withLimits(library: ComponentLibrary, promptSpec: String?, limits: RuntimeLimits) throws -> RuntimeSession
func setQueryExtraValues(toolName: String, valuesJson: String) throws
func attachToolProvider() throws
func advanceQueryClock(nowMs: UInt64) throws
func pauseQueries() throws
func resumeQueries() throws
func resumeQueriesAt(nowMs: UInt64) throws
func attachToolProviderAt(nowMs: UInt64, minimumMs: UInt64) throws
func attachToolProviderWithMinimum(minimumMs: UInt64) throws
func detachToolProvider() throws
func evaluateWithResponse(responseState: ResponseState) throws -> EvaluationOutput
func replaceProgramWithResponse(program: ParsedProgram, persisted: String?, projected: String?, nativeView: Bool, responseState: ResponseState) throws -> ReplacementOutput
func completeToolCall(call: WantedToolCall, outcomeJson: String) throws
func finishToolCall(call: WantedToolCall, outcomeJson: String) throws
func takeQueryUpdate() throws -> QueryEffects
func retryFailedQueries() throws
func actionAt(evaluation: EvaluationHandle, path: [String]) throws -> ActionHandle
func dispose()
func evaluate() throws -> EvaluationOutput
func get(name: String) throws -> String?
func getField(form: String?, name: String) throws -> String?
func initialize(persisted: String?) throws -> InitializationOutput
func initializeField(form: String?, componentType: String?, name: String, json: String?, streaming: Bool) throws -> FieldWriteOutput?
func isPristine(name: String) throws -> Bool
func markBinding(component: String, prop: String) throws
func registerFunction(name: String, callback: LibraryFunction) throws
func replaceProgram(program: ParsedProgram, persisted: String?, projected: String?, nativeView: Bool) throws -> ReplacementOutput
func pendingContinuations() throws -> UInt64
func resume(continuation: ContinuationHandle, succeeded: Bool) throws -> ActionOutput
func run(action: ActionHandle?, message: String, form: String?) throws -> ActionOutput
func runLegacy(json: String, message: String, form: String?) throws -> ActionOutput
func set(name: String, json: String?) throws -> Bool
func setField(form: String?, componentType: String?, name: String, json: String?, save: Bool) throws -> FieldWriteOutput
func setProgram(program: ParsedProgram) throws
func setReferenceValues(json: String) throws
func snapshot() throws -> String
func undecidedBindings() throws -> [BindingPair]
func version() throws -> UInt64
func writeBinding(marker: String, json: String) throws -> Bool
```

Kotlin (`import uniffi.openui_ffi.*`); constructors and fallible methods
carry @Throws(OpenUiException::class), while dispose is infallible:

```kotlin
constructor(library: ComponentLibrary, promptSpec: String?)
// companion object:
fun withLimits(library: ComponentLibrary, promptSpec: String?, limits: RuntimeLimits): RuntimeSession
fun setQueryExtraValues(toolName: String, valuesJson: String)
fun attachToolProvider()
fun advanceQueryClock(nowMs: ULong)
fun pauseQueries()
fun resumeQueries()
fun resumeQueriesAt(nowMs: ULong)
fun attachToolProviderAt(nowMs: ULong, minimumMs: ULong)
fun attachToolProviderWithMinimum(minimumMs: ULong)
fun detachToolProvider()
fun evaluateWithResponse(responseState: ResponseState): EvaluationOutput
fun replaceProgramWithResponse(program: ParsedProgram, persisted: String?, projected: String?, nativeView: Boolean, responseState: ResponseState): ReplacementOutput
fun completeToolCall(call: WantedToolCall, outcomeJson: String)
fun finishToolCall(call: WantedToolCall, outcomeJson: String)
fun takeQueryUpdate(): QueryEffects
fun retryFailedQueries()
fun actionAt(evaluation: EvaluationHandle, path: List<kotlin.String>): ActionHandle
fun dispose()
fun evaluate(): EvaluationOutput
fun get(name: kotlin.String): kotlin.String?
fun getField(form: kotlin.String?, name: kotlin.String): kotlin.String?
fun initialize(persisted: kotlin.String?): InitializationOutput
fun initializeField(form: kotlin.String?, componentType: kotlin.String?, name: kotlin.String, json: kotlin.String?, streaming: kotlin.Boolean): FieldWriteOutput?
fun isPristine(name: kotlin.String): kotlin.Boolean
fun markBinding(component: kotlin.String, prop: kotlin.String)
fun registerFunction(name: kotlin.String, callback: LibraryFunction)
fun replaceProgram(program: ParsedProgram, persisted: kotlin.String?, projected: kotlin.String?, nativeView: kotlin.Boolean): ReplacementOutput
fun pendingContinuations(): kotlin.ULong
fun resume(continuation: ContinuationHandle, succeeded: kotlin.Boolean): ActionOutput
fun run(action: ActionHandle?, message: kotlin.String, form: kotlin.String?): ActionOutput
fun runLegacy(json: kotlin.String, message: kotlin.String, form: kotlin.String?): ActionOutput
fun set(name: kotlin.String, json: kotlin.String?): kotlin.Boolean
fun setField(form: kotlin.String?, componentType: kotlin.String?, name: kotlin.String, json: kotlin.String?, save: kotlin.Boolean): FieldWriteOutput
fun setProgram(program: ParsedProgram)
fun setReferenceValues(json: kotlin.String)
fun snapshot(): kotlin.String
fun undecidedBindings(): List<BindingPair>
fun version(): kotlin.ULong
fun writeBinding(marker: kotlin.String, json: kotlin.String): kotlin.Boolean
```

Records (Swift field types; Kotlin maps Bool to Boolean, UInt64 to ULong,
arrays to List, OpenUiError to OpenUiException, and keeps record/object names):

```swift
struct RuntimeLimits {
    public var evaluation: ParseLimits
    public var referencePreparation: ParseLimits
    public var maxJsonBytes: UInt64
    public var maxContinuations: UInt64
    public var maxActionPathBytes: UInt64?
    public var maxCacheBytes: UInt64?
}
struct BindingPair {
    public var component: String
    public var prop: String
}
struct EvaluationOutput {
    public var json: String
    public var sizeLimited: Bool
    public var depthLimited: Bool
    public var evaluation: EvaluationHandle
    public var querySnapshotJson: String? // defaults to nil
    public var queryEvaluationError: OpenUiError? // defaults to nil
    public var isQueryLoading: Bool // defaults to false
    public var parserErrorJson: String? // defaults to nil
    public var blocked: Bool // defaults to false
}
struct QueryEffects {
    public var changed: Bool
    public var calls: [WantedToolCall]
    public var evaluationError: OpenUiError?
    public var actions: [ActionOutput] // defaults to []
    public var nextRefreshDueMs: UInt64? // defaults to nil
    public var readerRoundsLimited: Bool // defaults to false
}
struct ResponseState {
    public var streaming: Bool // defaults to false
    public var isBundle: Bool // defaults to false
    public var complete: Bool // defaults to true
    public var error: String? // defaults to nil
    public var scripts: [String] // defaults to []
    public var scriptRevision: String? // defaults to nil
}
struct ReplacementOutput {
    public var initialization: InitializationOutput
    public var projection: InitializationOutput
    public var evaluation: EvaluationOutput
    public var snapshot: String
    public var version: UInt64
}
struct InitializationOutput {
    public var changed: Bool
    public var refused: [StateRefusal]
}
struct StateRefusal {
    public var name: String
    public var error: OpenUiError
}
struct FieldWriteOutput {
    public var changed: Bool
    public var saveRequested: Bool
}
struct ActionOutput {
    public var events: [String]
    public var failure: ActionFailureOutput?
    public var sizeLimited: Bool
    public var depthLimited: Bool
    public var continuation: ContinuationHandle?
}
struct ActionFailureOutput {
    public var step: UInt64?
    public var error: OpenUiError
}
struct ParseOutput {
    public var program: ParsedProgram
    public var json: String
    public var depthLimited: Bool
    public var sizeLimited: Bool
    public var parseNanos: UInt64
    public var jsonNanos: UInt64
}
```

Swift error cases / Kotlin OpenUiException subclasses: Disposed, ForeignHandle,
StaleHandle, ConsumedHandle, EvictedHandle, InvalidHandle, InvalidMarker, InvalidToolCall, ReferenceConflict; InvalidJson(reason),
RefusedWrite(reason), Evaluation(reason), LimitExceeded(reason), Worker(reason), and existing
InvalidSchema(reason), InvalidPromptSpec(reason), Prompt(reason), and
QueriesPaused(reason), which only an action's failure carries (#117), and
InvalidAttribute(reason), which `buildMessage` raises for a message attribute
name or value it cannot URI-encode (a lone surrogate, where upstream throws a
`URIError`; malformed parts stay InvalidJson). A library definition that
is refused, not only one that is malformed, is InvalidJson with the core's
message (#146 tracks a dedicated kind). Reasons are
String. ActionOutput.failure.error and StateRefusal.error use the same typed error.
ParseLimits has eight optional UInt64/ULong fields: programSize, resultSize,
resultFloor, amplification, resultCeiling, depth, work, peakMemory; all default to absent.
peakMemory counts portable evaluation reservations (ADR 0011), not process heap.
RuntimeSession's default constructor uses RuntimeLimits defaults; withLimits
takes a record containing the four existing fields and optional maxActionPathBytes
and maxCacheBytes (the query cache's byte cap; absent uses the evaluation
result-size ceiling).

State admission uses the existing `RuntimeLimits.evaluation` result-size ceiling
(`resultCeiling`, or `resultSize` which sets both floor and ceiling); default
8 MiB. It is independent of drawing's scaled room and referencePreparation.
No separate field, method or error variant was added. All Store refusals use
RefusedWrite(reason), whose reason includes the configured byte cap. Initialize
reports each refused persisted/default entry in InitializationOutput.refused and
can accept other entries in the same batch. See [state admission](runtime-binding.md)
and [ADR 0005](adr/0005-admit-total-state-incrementally.md); native session
ownership remains [ADR 0006](adr/0006-native-runtime-sessions-own-a-worker-and-opaque-capabilities.md).


Swift `public protocol LibraryFunction: AnyObject, Sendable` declares
`func call(argumentsJson: String) throws -> String?`. Kotlin `LibraryFunction`
declares `fun call(argumentsJson: String): String?`. Throw Swift
`FunctionError.Thrown(reason: String)` / Kotlin `FunctionException.Thrown(reason)`
for the runtime's exact thrown-message diagnostic. registerFunction itself
throws OpenUiError / OpenUiException on registration refusal. Names must be
declared; at most 256 names and maxJsonBytes of names plus 64 bytes per entry
are retained. Native calls run on the session worker without a timeout. Same-session calls
on that worker or inside a host destructor refuse; reentrant dispose is an
infallible no-op. Other threads queue normally, and their dispose waits for the
callback to return. Host code must not wait for another thread to call this same
session. See the
[callback contract and limitations](runtime-binding.md#host-library-functions).
`maxActionPathBytes` defaults to nil/null; set 4096 for a smaller opt-in path cap.

The new maxActionPathBytes constructor parameter is last and defaults to nil/null
in generated Swift/Kotlin; existing four-argument initializers keep working.

For evaluation-memory sizing, profile identical inputs/callbacks in Rust with
`Limits::with_peak_memory(usize::MAX)` and read `EvaluationMemory.accounted_peak`
from `evaluate_tree_with_memory`, `EvaluationSession::memory` or
`ActionRun::memory`. Include all resumed segments and use at least the peak of an uncut profile.
The conservative cumulative account is not a heap multiplier. Binding result
records report flags, not accounted bytes; a binding-only host can bisect the
smallest uncut allowance for a fixed input. `referencePreparation.peakMemory`
is rejected by session construction with the existing `LimitExceeded` error,
including zero and the maximum value; no session or Store state is changed.
Calls that omit it retain their existing behavior.

Call `takeQueryUpdate()` after session operations to claim wanted calls and the
redraw flag. Read each call's `toolName()` and optional `argumentsJson()` and
pass the object back to `completeToolCall`. A driver with the provider's
final answer passes it to `finishToolCall` instead, so that an outcome
refused under the limits or as invalid JSON, an oversized diagnostic
included, settles the call as a tool error rather than leaving the receipt
live. A refused draw preserves the
previous root and evaluation handle. On a blocked first draw, a query with
a provider reads as null. Without a provider it reads its declared default,
as in the upstream renderer. [Driving queries](runtime-binding.md#driving-queries)
