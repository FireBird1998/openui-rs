package dev.openui.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.openui.compose.ffi.EvaluationOutput
import dev.openui.compose.ffi.ParseOutput
import dev.openui.compose.ffi.ResponseState
import dev.openui.compose.ffi.RuntimeSession
import dev.openui.compose.ffi.StreamSession
import dev.openui.compose.ffi.parse
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * A component and one of its props that is a two-way binding: given a state
 * variable, an input drawn from it reads and writes that variable.
 *
 * A [LiveProgram] given one whose name holds a lone surrogate (half of a
 * UTF-16 pair on its own) refuses it with
 * [OpenUIException.Kind.InvalidArgument]; a name with whole pairs is a name
 * like any other.
 */
public data class BindingProp(
    /** The component's name, as the library declares it. */
    public val component: String,
    /** The prop of [component] that is a two-way binding. */
    public val prop: String,
)

/**
 * A program kept live by a runtime session: a model's response read and
 * parsed by the core, evaluated against a store of state, and evaluated
 * again whenever the store changes. Draw it with `ElementView(live)`; what it
 * shows ([root], [state], the limit flags, [isBlocked] and the rest) is
 * Compose state, so a drawing recomposes when it changes.
 *
 * **Threading (ADR 0020).** Every call that reaches the core is a suspending
 * function. Calls run one at a time, in the order they were made; the core's
 * work and the decoding of what it returns run on a worker dispatcher, never
 * on the calling thread, and what they produce is published all at once on
 * the calling coroutine's dispatcher when they are done. Call them from the
 * main dispatcher (a view model's scope, say) and the main thread is never
 * blocked by the core. A call that has started the core's work finishes it
 * and publishes what it did even when its coroutine is cancelled meanwhile,
 * so what is shown and what the session holds never disagree.
 *
 * A lone surrogate (half of a UTF-16 pair on its own) in the program or
 * response text is read as U+FFFD, as the core's other readers read it
 * (ADR 0015), and so is one in the prompt spec text, as the Swift library
 * and the WebAssembly package receive it. A name the app gives (the root,
 * the library's root, a [BindingProp]'s names) holding one is refused with
 * [OpenUIException.Kind.InvalidArgument], not changed (ruled on #261).
 *
 * Forms, actions, host events and tool calls come with #261 and #81.
 */
public class LiveProgram internal constructor(
    internal val library: Library,
    root: String?,
    promptSpec: String?,
    bindings: List<BindingProp>,
    private val work: CoroutineDispatcher,
) : AutoCloseable {
    /**
     * A session for programs in [library]. [root] is the library's root
     * component, the one `createLibrary` was given when it is null: with no
     * `root` statement, the first statement calling it is the program's
     * entry. The props that are two-way bindings come from the
     * library's definition, or from [promptSpec] when it is given (its
     * signatures' `$binding<…>` props; the library object or the whole
     * spec), and from [bindings], for components the spec doesn't describe.
     *
     * A name holding a lone surrogate, in [root], the library's root or
     * [bindings], is refused with [OpenUIException.Kind.InvalidArgument]
     * before anything is made.
     */
    public constructor(
        library: Library,
        root: String? = null,
        promptSpec: String? = null,
        bindings: List<BindingProp> = emptyList(),
    ) : this(library, root, promptSpec, bindings, Dispatchers.Default)

    private val functions = FunctionCalls()

    // Checked before the session is made, so a refusal leaves nothing to release.
    private val rootName: String? = when {
        root != null -> appName(root, "the root name")
        else -> library.root?.let { appName(it, "the library's root") }
    }

    private val bindingNames: List<BindingProp> = bindings.map {
        BindingProp(appName(it.component, "a binding prop's component name"), appName(it.prop, "a binding prop's prop name"))
    }

    private val session: RuntimeSession = core {
        val session = RuntimeSession(library.inner, promptSpec?.let { responseText(it, streaming = false) })
        try {
            for (binding in bindingNames) session.markBinding(binding.component, binding.prop)
            functions.register(library, session)
        } catch (error: Throwable) {
            session.dispose()
            throw error
        }
        session
    }

    /** The core's reader of a raw response that grows (ADR 0015); its parser is the stream's. */
    private val reader: StreamSession = try {
        StreamSession(library.inner, rootName)
    } catch (error: Throwable) {
        session.dispose()
        throw error
    }

    private val calls = Mutex()
    private val lifetime = Lifetime()

    /**
     * One publication: no reader sees a new root with an old store snapshot,
     * limit flags, identity or blocked flag.
     */
    private class Display(
        val root: Element? = null,
        val errors: List<RuntimeIssue> = emptyList(),
        val state: JsonObject = JsonObject(emptyMap()),
        val version: Long = 0,
        val sizeLimited: Boolean = false,
        val depthLimited: Boolean = false,
        val validationErrors: List<ValidationIssue> = emptyList(),
        val stateRefusals: List<StateRefusal> = emptyList(),
        val blocked: Boolean = false,
        val streaming: Boolean = false,
        val responseError: String? = null,
        val parserError: JsonElement? = null,
        /** The response state each evaluation of this program is given. */
        val response: ResponseState = ResponseState(),
        /** The parse of the program shown was cut: what is shown stays cut whatever the store holds. */
        val parseSizeLimited: Boolean = false,
        val parseDepthLimited: Boolean = false,
        /** The program shown, by identity: a new one with every show. Null before the first. */
        val program: Any? = null,
        /** Which evaluation this is; it rises with each one. */
        val generation: Long = 0,
    )

    private var display: Display by mutableStateOf(Display())

    /** The evaluated tree's root; null before a program is shown, or when the program has no root. */
    public val root: Element? get() = display.root

    /** What failed while evaluating the tree, in the core's order. */
    public val errors: List<RuntimeIssue> get() = display.errors

    /**
     * The store's snapshot: every state variable and form field that has a
     * value, by name, in the store's order. Undefined values are left out.
     */
    public val state: JsonObject get() = display.state

    /**
     * A state variable's value (its name with the `$`); null when it has
     * none. The name is looked up in [state] as given, a lone surrogate included.
     */
    public fun value(name: String): JsonElement? = display.state[name]

    /** The store's version: it rises each time the store changes. */
    public val version: Long get() = display.version

    /**
     * The core cut what is shown at a size limit: the response, its parse,
     * the evaluated tree or the work of evaluating it grew past one. What is
     * shown is not the whole program; `ElementView(live)` says so above it.
     */
    public val sizeLimited: Boolean get() = display.sizeLimited

    /** The core cut what is shown at its nesting depth limit, while parsing or evaluating. */
    public val depthLimited: Boolean get() = display.depthLimited

    /**
     * What the parser found wrong with the program shown, against the
     * library: unknown components, props of the wrong type, required props
     * left out. Empty for a program that is fine.
     */
    public val validationErrors: List<ValidationIssue> get() = display.validationErrors

    /** The state values the store refused when the program shown was taken, and why. */
    public val stateRefusals: List<StateRefusal> get() = display.stateRefusals

    /** The response shown is still streaming: the last [show] was given `streaming = true`. */
    public val isStreaming: Boolean get() = display.streaming

    /**
     * The response shown has not settled: it is streaming, or it is a
     * response bundle that is incomplete or has an invalid scripts section.
     * The core's `blocked` from the evaluation on screen (ADR 0016); upstream
     * hands it to its components as `isStreaming`, and they draw disabled
     * while it is true. [write] refuses meanwhile.
     */
    public val isBlocked: Boolean get() = display.blocked

    /** The core's parser diagnostic for a response bundle whose scripts section is invalid. */
    public val parserError: JsonElement? get() = display.parserError

    /**
     * Shows a whole program. The core parses it in one go against the
     * library; a program past one of the core's limits is cut there and
     * shown as far as it goes, with [sizeLimited] or [depthLimited] set.
     *
     * The store takes the program's state declarations (a value set before
     * survives; a declared starting value fills in or replaces one still
     * pristine), [persisted] values win over both, and the tree is evaluated.
     * The replacement is atomic (ADR 0012): a program the session refuses
     * throws, with the core's kind, and leaves the program, the store and
     * what is shown as they were. Every show draws a new program: elements
     * and markers from before it are stale.
     */
    public suspend fun show(program: String, persisted: JsonObject? = null) {
        perform { current ->
            val parse = parse(responseText(program, streaming = false), library.inner, rootName)
            replaced(current, parse, ResponseState(), persisted)
        }
    }

    /**
     * Reads and shows the whole raw response so far: a program, a message
     * in the message format or a response bundle. Call it with the text so
     * far as each chunk of a stream arrives (`streaming = true`), then once
     * more with the whole response (`streaming = false`); the core's reader
     * goes on from what it read last, so a response that only grows costs
     * about what pushing its new text does (ADR 0015). Elements still
     * arriving are marked [Element.partial], and the drawing [isBlocked]
     * until the response settles.
     *
     * The core's reader refuses a response past one of its limits (with
     * [OpenUIException.Kind.LimitExceeded]) rather than cutting it; then, as
     * for any refusal, what is shown stays as it was. Otherwise as [show]
     * of a whole program, [persisted] included.
     */
    public suspend fun show(response: String, streaming: Boolean, persisted: JsonObject? = null) {
        perform { current ->
            val read = reader.readResponse(responseText(response, streaming), streaming)
            val bundle = try {
                parseObject(read.bundle, "the response bundle")
            } catch (error: OpenUIException) {
                read.parse.program.close()
                throw error
            }
            val scripts = bundle["scripts"] as? JsonArray
            val complete = (bundle["complete"] as? JsonPrimitive)?.booleanOrNull
            val isBundle = (bundle["isBundle"] as? JsonPrimitive)?.booleanOrNull
            if (scripts == null || complete == null || isBundle == null) {
                read.parse.program.close()
                throw OpenUIException(OpenUIException.Kind.Decode, "the response bundle is missing fields")
            }
            val state = ResponseState(
                streaming = streaming,
                isBundle = isBundle,
                complete = complete,
                error = text(bundle, "error"),
                scripts = scripts.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content },
                scriptRevision = text(bundle, "scriptRevision"),
            )
            replaced(current, read.parse, state, persisted)
        }
    }

    /** [parse] shown in place of the program shown now, as one transaction (ADR 0012). */
    private fun replaced(current: Display, parse: ParseOutput, response: ResponseState, persisted: JsonObject?): Display =
        parse.program.use { program ->
            val meta = parseObject(parse.json, "the parse result")["meta"] as? JsonObject
            val validation = (meta?.get("errors") as? JsonArray)?.mapNotNull(::validationIssue).orEmpty()
            val replaced = session.replaceProgramWithResponse(program, persisted?.let(::coreJson), null, false, response)
            decoded(
                replaced.evaluation, replaced.snapshot, replaced.version, current,
                program = Any(),
                response = response,
                parseSizeLimited = parse.sizeLimited,
                parseDepthLimited = parse.depthLimited,
                validationErrors = validation,
                stateRefusals = replaced.initialization.refused.map { StateRefusal(it.name, publicError(it.error)) },
            )
        }

    /**
     * Sets a state variable (its name with the `$`; null makes it
     * undefined), and evaluates the tree again if that changed anything, so
     * everything that reads the variable shows the new value. Throws, with
     * the core's kind, if the store refuses the value; then nothing changed.
     * Works while a response streams, as upstream's store does.
     *
     * A [name] holding a lone surrogate (an unpaired UTF-16 surrogate) is
     * refused with [OpenUIException.Kind.RefusedWrite], not changed, and
     * nothing changes; so a variable whose persisted key holds a lone
     * surrogate can be read with [value] but cannot be addressed by `set`.
     * A name with whole surrogate pairs is a name like any other.
     *
     * A blocking call into this live program (`runBlocking { live.set(…) }`)
     * from inside a synchronous snapshot write observer waits forever, since
     * the publication that runs the observer holds the call lock; a suspending
     * call launched from there works.
     */
    public suspend fun set(name: String, value: JsonElement?) {
        perform { current ->
            val changed = session.set(variableName(name), value?.let(::coreJson))
            if (changed) evaluated(current) else null
        }
    }

    /**
     * Writes a value through a binding marker from the tree: the marker's
     * expression turns it into what is stored, and the tree is evaluated
     * again. A marker from the current evaluation writes. One from an
     * earlier evaluation of the same program (a second keystroke that came
     * before the redraw) writes only while the same marker is at its place in
     * the tree now; otherwise this throws [OpenUIException.Kind.Stale] and
     * changes nothing. Refused while the response [isBlocked], as upstream's
     * inputs are disabled then.
     */
    public suspend fun write(marker: BindingMarker, value: JsonElement) {
        perform { current ->
            if (current.blocked) {
                throw current.responseError?.let { OpenUIException(OpenUIException.Kind.Blocked, it) }
                    ?: OpenUIException(OpenUIException.Kind.Streaming, "a response is streaming, so nothing was done")
            }
            val origin = marker.origin
            if (origin == null || origin.program !== current.program ||
                (origin.generation != current.generation &&
                    (locate(current.root, origin.steps) as? PropValue.Binding)?.marker != marker)
            ) {
                throw stale()
            }
            val changed = session.writeBinding(coreJson(marker.json), coreJson(value))
            if (changed) evaluated(current) else null
        }
    }

    /** Whether [element] is from this program's current evaluation: what is drawn from it is what the tree holds now. */
    public fun isCurrent(element: Element): Boolean {
        val origin = element.origin ?: return false
        val current = display
        return origin.program === current.program && origin.generation == current.generation
    }

    /**
     * Ends the runtime session and releases it. A call in progress finishes
     * first, without blocking this one; later calls refuse with
     * [OpenUIException.Kind.Disposed]. What is shown stays as it was.
     * Calling it again does nothing.
     */
    public fun dispose() {
        if (lifetime.end()) release()
    }

    /** [dispose], so a view model can hand a live program to `addCloseable`. */
    override fun close(): Unit = dispose()

    private fun release() {
        session.dispose()
        reader.close()
    }

    /**
     * Runs one call: after the calls before it, with what is shown as it
     * is now, on the worker dispatcher; then publishes what it produced
     * (nothing for null) on the caller's dispatcher. A call cancelled while
     * it waits for its turn does nothing; once it has its turn, the core's
     * part is not cancelled halfway, and what it did is published (#268).
     */
    private suspend fun perform(operation: (Display) -> Display?) {
        val callers = functions.admit()
        calls.withLock {
            // From here on the call is not cancelled: the result of a
            // withContext returning into a cancelled coroutine is dropped,
            // so the switch to the worker and the publication both happen
            // inside a non-cancellable context on the caller's dispatcher.
            // A cancelled caller sees its cancellation once this is done.
            withContext(NonCancellable) {
                if (!lifetime.enter()) throw disposed()
                val current = display
                val next = withContext(work) {
                    try {
                        functions.during(callers) { core { operation(current) } }
                    } finally {
                        if (lifetime.leave()) release()
                    }
                }
                if (next != null) display = next
            }
        }
    }

    /** The tree evaluated again from the store as it is now. */
    private fun evaluated(current: Display): Display {
        if (current.program == null) {
            return Display(
                state = parseObject(session.snapshot(), "the store's snapshot"),
                version = session.version().toLong(),
                generation = current.generation,
            )
        }
        return decoded(
            session.evaluateWithResponse(current.response), session.snapshot(), session.version(), current,
            program = current.program,
            response = current.response,
            parseSizeLimited = current.parseSizeLimited,
            parseDepthLimited = current.parseDepthLimited,
            validationErrors = current.validationErrors,
            stateRefusals = current.stateRefusals,
        )
    }

    /** What an evaluation shows, decoded; publishable only once every part of it was read. */
    private fun decoded(
        output: EvaluationOutput,
        snapshot: String,
        version: ULong,
        base: Display,
        program: Any,
        response: ResponseState,
        parseSizeLimited: Boolean,
        parseDepthLimited: Boolean,
        validationErrors: List<ValidationIssue>,
        stateRefusals: List<StateRefusal>,
    ): Display {
        output.evaluation.close()
        val tree = parseObject(output.json, "the evaluated tree")
        val generation = base.generation + 1
        val rootJson = tree["root"] ?: JsonNull
        val root = if (rootJson == JsonNull) null else elementOrNull(rootJson, Origin(program, generation, emptyList()))
            ?: throw OpenUIException(OpenUIException.Kind.Decode, "the evaluated tree's root isn't an element")
        return Display(
            root = root,
            errors = (tree["errors"] as? JsonArray)?.mapNotNull(::runtimeIssue).orEmpty(),
            state = parseObject(snapshot, "the store's snapshot"),
            version = version.toLong(),
            sizeLimited = parseSizeLimited || output.sizeLimited,
            depthLimited = parseDepthLimited || output.depthLimited,
            validationErrors = validationErrors,
            stateRefusals = stateRefusals,
            blocked = output.blocked,
            streaming = response.streaming,
            responseError = response.error,
            parserError = output.parserErrorJson?.let { readJson(it, "the parser's diagnostic") },
            response = response,
            parseSizeLimited = parseSizeLimited,
            parseDepthLimited = parseDepthLimited,
            program = program,
            generation = generation,
        )
    }

    /**
     * Whether a call may use the session, and who releases it: [dispose]
     * releases it at once when no call is using it, and otherwise the call
     * does when it leaves, so disposing never waits for the core.
     */
    private class Lifetime {
        private var ended = false
        private var busy = false

        /** A call starts; false once disposed. */
        @Synchronized fun enter(): Boolean {
            if (ended) return false
            busy = true
            return true
        }

        /** A call ends; true when it must release what dispose could not. */
        @Synchronized fun leave(): Boolean {
            busy = false
            return ended
        }

        /** Disposal; true when the caller releases now. */
        @Synchronized fun end(): Boolean {
            if (ended) return false
            ended = true
            return !busy
        }
    }
}

private fun stale() = OpenUIException(OpenUIException.Kind.Stale, "the program changed since this was drawn, so nothing was done")

private fun disposed() = OpenUIException(OpenUIException.Kind.Disposed, "session disposed")

private fun text(json: JsonObject, key: String): String? = (json[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun parseObject(text: String, what: String): JsonObject =
    readJson(text, what) as? JsonObject ?: throw OpenUIException(OpenUIException.Kind.Decode, "$what isn't a JSON object")

/** What is at the end of [steps] (prop names, list indices and record keys from [root]); null when they lead nowhere. */
private fun locate(root: Element?, steps: List<String>): PropValue? {
    var current: PropValue = PropValue.ElementValue(root ?: return null)
    for (step in steps) {
        current = when (current) {
            is PropValue.ElementValue -> current.element.prop(step)
            is PropValue.ListValue -> step.toIntOrNull()?.let { current.items.getOrNull(it) }
            is PropValue.Record -> current.fields.firstOrNull { it.name == step }?.value
            else -> null
        } ?: return null
    }
    return current
}
