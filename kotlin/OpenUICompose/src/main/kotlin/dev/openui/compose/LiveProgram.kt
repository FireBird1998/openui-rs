package dev.openui.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.openui.compose.ffi.ActionOutput
import dev.openui.compose.ffi.EvaluationHandle
import dev.openui.compose.ffi.EvaluationOutput
import dev.openui.compose.ffi.OpenUiException
import dev.openui.compose.ffi.ParseOutput
import dev.openui.compose.ffi.ResponseState
import dev.openui.compose.ffi.RuntimeSession
import dev.openui.compose.ffi.StreamSession
import dev.openui.compose.ffi.parse
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
 * **Forms, actions and host events.** A person's interactions are calls of
 * the same kind: [enter] a value into a field, [click] a button (which
 * checks its form's fields by the program's rules first, as upstream's
 * does), or [run] an element's action. What a plan asks of the app (send a
 * message to the assistant, open a link, a custom action, a query or
 * mutation) reaches [onHostEvent] as a [HostEvent]. A mutation's event waits
 * for the app: the plan carries on when [resume] is given it, with
 * success or failure. Nothing blocks a thread while it waits, and the plan
 * waits only in the core; disposing the live program ends it, and a later
 * [resume] refuses with [OpenUIException.Kind.Disposed]. While the response
 * [isBlocked], [click] and [run] do nothing and return normally, as upstream
 * ignores the click, and [enter] and [write] refuse; app writes ([set],
 * [setField]) and [resume] work.
 *
 * A tool provider performs the program's queries and mutations once
 * attached ([attachToolProvider], ToolProvider.kt).
 */
public class LiveProgram internal constructor(
    internal val library: Library,
    root: String?,
    promptSpec: String?,
    bindings: List<BindingProp>,
    internal val work: CoroutineDispatcher,
    onHostEvent: (HostEvent) -> Unit = {},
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
     * before anything is made. [onHostEvent] receives the host events.
     */
    public constructor(
        library: Library,
        root: String? = null,
        promptSpec: String? = null,
        bindings: List<BindingProp> = emptyList(),
        onHostEvent: (HostEvent) -> Unit = {},
    ) : this(library, root, promptSpec, bindings, Dispatchers.Default, onHostEvent)

    /**
     * Receives every host event, in order: what a program asks the app to
     * do. It is called on the dispatcher of the call that produced the
     * events ([run], [click], [resume]; the main dispatcher in an app), after
     * what the call changed is shown, and before that call returns.
     *
     * A blocking call into this live program from the handler
     * (`runBlocking { live.set(…) }`) waits forever, since the call that is
     * handing the events over holds the call lock; a suspending call launched
     * from there works.
     */
    public var onHostEvent: (HostEvent) -> Unit = onHostEvent

    private val functions = FunctionCalls()

    // Checked before the session is made, so a refusal leaves nothing to release.
    private val rootName: String? = when {
        root != null -> appName(root, "the root name")
        else -> library.root?.let { appName(it, "the library's root") }
    }

    private val bindingNames: List<BindingProp> = bindings.map {
        BindingProp(appName(it.component, "a binding prop's component name"), appName(it.prop, "a binding prop's prop name"))
    }

    internal val session: RuntimeSession = core {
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

    internal val isDisposed: Boolean get() = lifetime.isEnded

    /** The tool provider driver while one is attached (ToolProvider.kt); set and cleared in a turn. */
    @Volatile internal var driver: QueryDriver? = null

    // Drivers whose attach is waiting for its turn or in it: made and
    // recorded on the calling thread, so a [dispose] made meanwhile stops
    // them before their provider is ever called (ToolProvider.kt).
    private val attaching = ArrayList<QueryDriver>(0)

    /** Records a driver whose attach is about to queue its turn; false once disposed. */
    internal fun enrol(attached: QueryDriver): Boolean = synchronized(attaching) {
        if (lifetime.isEnded) false else attaching.add(attached)
    }

    /** The attach of [attached] has ended, taken or refused. */
    internal fun withdraw(attached: QueryDriver) {
        synchronized(attaching) { attaching.remove(attached) }
    }

    /** Why queries are paused (ToolProvider.kt). */
    internal val queryPause = QueryPause()

    /**
     * One publication: no reader sees a new root with an old store snapshot,
     * limit flags, identity or blocked flag.
     */
    internal class Display(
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
        /** The core's handle on this evaluation, which finds an action plan in it; used only by calls, under the lock. */
        val evaluation: EvaluationHandle? = null,
        /** The queries' status from this evaluation (ToolProvider.kt). */
        val queries: QueryStatus = QueryStatus(),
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
     * while it is true. Meanwhile [write] and [enter] refuse, and [run] and
     * [click] do nothing and return normally, as upstream ignores the click.
     */
    public val isBlocked: Boolean get() = display.blocked

    /**
     * What the last call a drawn control made (a Button's click, a Select's
     * pick) was refused with, as OpenUINative's `failure`: a click from a
     * drawing a new program replaced (Stale), one after [dispose], a Button
     * whose label isn't text. Null when it worked; cleared when a drawn
     * control's next call begins. The library's controls are disabled while
     * the response [isBlocked], so a person never causes a Blocked refusal.
     * An app's own calls throw as usual and don't set it.
     */
    public var failure: OpenUIException? by mutableStateOf(null)
        internal set

    /** The core's parser diagnostic for a response bundle whose scripts section is invalid. */
    public val parserError: JsonElement? get() = display.parserError

    /**
     * What the queries are doing, from the evaluation on screen; empty
     * without a tool provider ([attachToolProvider]).
     */
    public val queries: QueryStatus get() = display.queries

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
            refuseWhileBlocked(current)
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

    // Forms

    /**
     * Enters what a person typed or picked into the form control drawn from
     * [into] (an Input, TextArea or Select, or an app's own field), inside
     * the form [form] (null outside a form): through its binding marker when
     * its `value` prop is one, or else into the form field its `name` prop
     * names, which the form's events then carry. The tree is evaluated
     * again. Entering the value it already holds does nothing, as upstream's
     * controls write nothing then. A null [value] makes a form field
     * undefined; a binding refuses it ([OpenUIException.Kind.RefusedWrite]).
     *
     * Refused, changing nothing: while the response [isBlocked]; with
     * [OpenUIException.Kind.Stale] when what was drawn from [into] is gone
     * (see [run]); with [OpenUIException.Kind.InvalidArgument] for an element
     * with no name; and with [OpenUIException.Kind.RefusedWrite] when the
     * store refuses the value, or the form or field name holds a lone
     * surrogate.
     */
    public suspend fun enter(value: JsonElement?, into: Element, form: String? = null) {
        perform { current ->
            refuseWhileBlocked(current)
            val element = currentElement(current, into, form) ?: throw stale()
            val name = textOf(element.prop("name"))
                ?: throw OpenUIException(OpenUIException.Kind.InvalidArgument, "${element.typeName} has no name to enter a value under")
            val formName = form?.let { writeName(it, "the form name") }
            val fieldName = writeName(name, "the field name")
            if (sameJson(value, heldValue(current, element, fieldName, formName, composite = true))) return@perform null
            val bound = element.prop("value") as? PropValue.Binding
            val changed = if (bound != null) {
                value ?: throw OpenUIException(OpenUIException.Kind.RefusedWrite, "a binding cannot be set to undefined")
                session.writeBinding(coreJson(bound.marker.json), coreJson(value))
            } else {
                session.setField(formName, null, fieldName, value?.let(::coreJson), true).changed
            }
            if (changed) evaluated(current) else null
        }
    }

    /**
     * Writes a form field that no binding holds, as upstream's renderer
     * writes one: `{value, componentType}` under [name] in the form [form]'s
     * entry of the store (at the top level when [form] is null or empty). A
     * null [value] makes it undefined. [componentType] is kept beside the
     * value and travels in events' form state; upstream's own Input and
     * Select give none. [save] asks for the state to be saved now, as
     * upstream's renderer then calls its save callback; the result says
     * whether it was asked. The tree is evaluated again if the store changed.
     *
     * An app write, like [set]: it works while a response streams. Throws,
     * with the core's kind, if the store refuses the value; a form, field or
     * component name holding a lone surrogate is refused with
     * [OpenUIException.Kind.RefusedWrite]. Then nothing changed.
     */
    public suspend fun setField(
        form: String?,
        name: String,
        value: JsonElement?,
        componentType: String? = null,
        save: Boolean = true,
    ): FieldWrite = call { current ->
        val written = session.setField(
            form?.let { writeName(it, "the form name") },
            componentType?.let { writeName(it, "the component type") },
            writeName(name, "the field name"),
            value?.let(::coreJson),
            save,
        )
        Turn(if (written.changed) evaluated(current) else null, FieldWrite(written.changed, written.saveRequested))
    }

    /**
     * A form field's value, as the core reads it: in [form]'s fields (a
     * top-level field when [form] is null or empty), its `value` when it is
     * a stored `{value, componentType}`; null when it is undefined. A name
     * holding a lone surrogate is refused with
     * [OpenUIException.Kind.InvalidArgument].
     */
    public suspend fun field(form: String?, name: String): JsonElement? = call {
        Turn(null, readField(form?.let { readName(it, "the form name") }, readName(name, "the field name")))
    }

    /**
     * Whether the state variable or field [name] is pristine: it holds its
     * declared starting value, which a later program's declaration may
     * replace, as the core's store reports it. A name holding a lone
     * surrogate is refused with [OpenUIException.Kind.InvalidArgument].
     */
    public suspend fun isPristine(name: String): Boolean = call {
        Turn(null, session.isPristine(readName(name, "the name")))
    }

    // Actions

    /**
     * Runs the action in [element]'s prop [prop], as a click on it does: a
     * plan runs its steps (set state, reset it, run a query or mutation,
     * continue the conversation, open a link, a custom action), an older
     * `{type, …}` action object becomes one host event, and no action at all
     * asks to continue the conversation with [message]. [form] is the form
     * the element sits in (null outside one); its fields go with the events.
     * The tree is evaluated again, then the host events go to [onHostEvent],
     * and the result says what ran. A step that fails stops the plan; the
     * steps before it took effect ([ActionResult.failure]).
     *
     * Only an element of this program runs anything, and only while what was
     * drawn from it is still there: one from the current evaluation, or one
     * from an earlier evaluation that is exactly the element now at its
     * place, in a form of the same name (a click that came before the
     * redraw). Otherwise this throws [OpenUIException.Kind.Stale] and nothing
     * happens, so a click runs exactly the action that was on screen.
     * While the response [isBlocked] (streaming, or a bundle that hasn't
     * settled) it does nothing and returns a result with no events and no
     * failure, as upstream's `triggerAction` ignores the click; read
     * [isBlocked] to know. A prop holding something that isn't an action is
     * refused with [OpenUIException.Kind.InvalidHandle]. A [message] is sent
     * as given, every UTF-16 unit of it. It checks no form; [click] does.
     */
    public suspend fun run(prop: String, element: Element, message: String, form: String? = null): ActionResult = call { current ->
        if (current.blocked) return@call Turn(null, ActionResult())
        val drawn = currentElement(current, element, form) ?: throw stale()
        ran(current, drawn, prop, message, form)
    }

    /**
     * Clicks the Button drawn from [button], as upstream's Button does: a
     * primary button whose action sends something away (a message to the
     * assistant, a custom action, a mutation; or an older action object, or
     * none) first checks the fields of the form it sits in by their rules
     * (`rules: {required: true, email: true}`), and when any field breaks
     * one, runs nothing and gives each such field's error, in upstream's
     * words ([ActionResult.fieldErrors]). Otherwise it runs the button's
     * `action` with its label as the message (see [run], whose refusals it
     * shares). While the response [isBlocked] it does nothing, checks
     * nothing and returns a result with no events and no failure, as [run]
     * does. A Button whose label isn't text is refused with
     * [OpenUIException.Kind.InvalidArgument].
     *
     * The fields checked are the form's Input, TextArea, Select, RadioGroup,
     * CheckBoxGroup, Slider, DatePicker, Chips and OptionCards with rules,
     * each read as its control shows it; a nested form's fields are its own.
     * Of a Tabs, only the fields of the tab the drawing recorded as on screen
     * are checked, as upstream checks only what is mounted; with none
     * recorded, every tab's.
     *
     * The fields are read in the click's turn; their rules are checked after
     * it, outside the call lock, on the one thread the library keeps for form
     * checks (never the main thread, never `Dispatchers.Default`), and the
     * action then runs in a later turn, only if the fields hold what was
     * checked: a field changed during the check is checked again, as often
     * as that takes, and the click gives that check's errors or runs with the
     * new values. A click from a draw that has gone (a new program shown
     * meanwhile) is refused as stale.
     *
     * **A `pattern` rule is written by the model, and a match can take
     * arbitrarily long** (a pattern such as `^(a+)+$` backtracks
     * exponentially, as in JavaScript; no limit is set, #253). On Android a
     * running match cannot be stopped: while one runs, every other form check
     * in the process waits behind it, and that one thread stays busy until the
     * match ends. Cancelling the click or disposing this live program takes
     * effect only before its match starts or after it ends: a click still
     * waiting for the thread then checks nothing and ends with its
     * cancellation or [OpenUIException.Kind.Disposed], and a click whose match
     * is running ends that way when the match ends, never with an answer.
     */
    public suspend fun click(button: Element, form: String? = null): ActionResult {
        // The invariant: a plan runs only if the fields it was checked against
        // are the fields in the store at the moment it runs. The check runs
        // outside the call lock (a match can take arbitrarily long), so check
        // and run are made atomic with respect to field values by reading the
        // fields again in the turn that runs the plan: if any checked field's
        // value, its rules, or which fields are checked (the recorded tab
        // included) differ from what was checked, the new fields are checked
        // again, as often as that takes, and the plan runs only after a check
        // of exactly what the store then holds. A new program shown meanwhile
        // makes the button stale, the path any replaced drawing takes.
        var fields = call { current ->
            if (current.blocked) return@call Turn(null, null)
            val drawn = currentElement(current, button, form) ?: throw stale()
            label(drawn)
            Turn<List<FieldCheck>?>(null, checkedFields(current, drawn, form))
        } ?: return ActionResult()
        while (true) {
            if (fields.isNotEmpty()) {
                val errors = checkedOnPatternThread(fields)
                if (errors.isNotEmpty()) return ActionResult(fieldErrors = errors)
            }
            val checkedAgainst = fields
            val outcome: Any = call { current ->
                if (current.blocked) return@call Turn<Any>(null, ActionResult())
                val drawn = currentElement(current, button, form) ?: throw stale()
                val now = checkedFields(current, drawn, form)
                if (!sameChecks(now, checkedAgainst)) return@call Turn<Any>(null, Recheck(now))
                val ran = ran(current, drawn, "action", label(drawn), form)
                Turn<Any>(ran.display, ran.value, ran.events, ran.thrown)
            }
            if (outcome is Recheck) fields = outcome.fields else return outcome as ActionResult
        }
    }

    /** The fields changed while they were checked: these are the store's now, to check again. */
    private class Recheck(val fields: List<FieldCheck>)

    /** The fields a click of [drawn] checks: none unless it is a primary button whose action sends something away. */
    private fun checkedFields(current: Display, drawn: Element, form: String?): List<FieldCheck> =
        if (isPrimary(drawn) && checksForm(drawn.prop("action"))) {
            fieldsToCheck(current, drawn, form?.let { readName(it, "the form name") })
        } else {
            emptyList()
        }

    /** Whether [a] and [b] are the same fields, in order, with the same values and rules. */
    private fun sameChecks(a: List<FieldCheck>, b: List<FieldCheck>): Boolean =
        a.size == b.size && a.indices.all { i ->
            a[i].name == b[i].name && sameJson(a[i].value, b[i].value) &&
                (a[i].rules == null && b[i].rules == null || a[i].rules != null && b[i].rules != null && sameValue(a[i].rules!!, b[i].rules!!))
        }

    /**
     * [fields]' errors, checked on [PatternThread] in its turn, outside the
     * call lock; a click waiting for the thread ends when cancelled or when
     * this live program is disposed (Disposed).
     */
    private suspend fun checkedOnPatternThread(fields: List<FieldCheck>): Map<String, String> = coroutineScope {
        val check = async {
            PatternThread.turn.withLock { withContext(PatternThread.dispatcher) { checked(fields) } }
        }
        waitingChecks.add(check)
        if (lifetime.isEnded) check.cancel()
        try {
            check.await()
        } catch (cancelled: CancellationException) {
            if (lifetime.isEnded) throw disposed()
            throw cancelled
        } finally {
            waitingChecks.remove(check)
        }
    }

    /** A test seam: called on [PatternThread] as each check of a click's fields begins. */
    internal var beforeCheck: (suspend () -> Unit)? = null

    /** A Button's label as the message it sends; refused when it isn't text. */
    private fun label(drawn: Element): String = textOf(drawn.prop("label")) ?: if (drawn.partial) "" else
        throw OpenUIException(OpenUIException.Kind.InvalidArgument, "${drawn.typeName} has no label to send")

    /**
     * Which tab of each Tabs the drawing shows, by the path of the Tabs'
     * `items` (`/fields/0/items`), as OpenUINative's form keeps
     * `selectedTabs`: a form's check walks only the recorded tab's content,
     * and every tab's when none is recorded. The index counts the TabItems,
     * nulls left out. The drawing records it with [selectTab].
     */
    internal val selectedTabs: MutableMap<String, Int> = java.util.concurrent.ConcurrentHashMap()

    /** Records that the Tabs drawn from [tabs] shows tab [index]; null when it is no longer drawn. */
    internal fun selectTab(tabs: Element, index: Int?) {
        val path = tabs.path ?: return
        val items = if (path == "/") "/items" else "$path/items"
        if (index == null) selectedTabs.remove(items) else selectedTabs[items] = index
    }

    /** The clicks' form checks in progress or waiting for [PatternThread], which [dispose] cancels. */
    private val waitingChecks: MutableSet<Job> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** A field to check: its name, what it holds and its rules. */
    private class FieldCheck(val name: String, val value: JsonElement?, val rules: PropValue?)

    /**
     * [fields]' errors, by name, in order, on [PatternThread] and outside the
     * call lock. A click cancelled or disposed while it waits for that thread
     * checks nothing; one cancelled or disposed while its match runs ends,
     * with that cancellation or Disposed, only when the match ends.
     */
    private suspend fun checked(fields: List<FieldCheck>): Map<String, String> {
        beforeCheck?.invoke()
        val errors = LinkedHashMap<String, String>()
        for (field in fields) {
            stopIfEnded()
            validationError(field.value, field.rules)?.let { errors[field.name] = it }
        }
        stopIfEnded()
        return errors
    }

    /** Ends the click: Disposed after [dispose], its cancellation once cancelled. */
    private suspend fun stopIfEnded() {
        if (lifetime.isEnded) throw disposed()
        currentCoroutineContext().ensureActive()
    }

    /**
     * Ends the mutation [event] asked for: with [succeeded], the plan carries
     * on from the step after it, with the program, state and query results
     * as they are now; otherwise it stops there. The tree is evaluated again
     * and the plan's further host events go to [onHostEvent], as a click's
     * do. An event that doesn't wait on a mutation does nothing. An event
     * resumed before is refused with [OpenUIException.Kind.ConsumedHandle],
     * one from another live program with
     * [OpenUIException.Kind.ForeignHandle], and any after [dispose] with
     * [OpenUIException.Kind.Disposed]. Works while a response streams.
     */
    public suspend fun resume(event: HostEvent, succeeded: Boolean): ActionResult {
        val continuation = event.continuation ?: return ActionResult()
        return call { current -> finished(current, session.resume(continuation, succeeded)) }
    }

    /** Runs what [drawn]'s [prop] holds, as [run] describes. */
    private fun ran(current: Display, drawn: Element, prop: String, message: String, form: String?): Turn<ActionResult> {
        val origin = drawn.origin ?: throw stale()
        val located = find(current.root, origin.steps + prop)
            ?: throw OpenUIException(OpenUIException.Kind.InvalidHandle, "nothing at ${origin.path} in the tree")
        val formName = form?.let { readName(it, "the form name") }
        val text = message.withLoneSurrogateStandIns()
        val output = when (val value = located.value) {
            null -> session.run(null, text, formName)
            is PropValue.Scalar -> if (value.json == JsonNull) session.run(null, text, formName) else throw notAnAction(prop)
            is PropValue.ActionPlan -> {
                val evaluation = current.evaluation ?: throw OpenUIException(OpenUIException.Kind.InvalidHandle, "no evaluated tree")
                session.actionAt(evaluation, located.jsonPath).use { session.run(it, text, formName) }
            }
            is PropValue.Record -> session.runLegacy(coreJson(value.json()), text, formName)
            else -> throw notAnAction(prop)
        }
        return finished(current, output)
    }

    private fun notAnAction(prop: String) = OpenUIException(OpenUIException.Kind.InvalidHandle, "$prop holds no action")

    /**
     * After an action ran or resumed: the tree evaluated again if the store
     * changed, and the host events. The store may have changed even when the
     * evaluation fails, so the events (and a mutation's continuation) are
     * delivered regardless, and the evaluation's failure is thrown after.
     */
    private fun finished(current: Display, output: ActionOutput): Turn<ActionResult> {
        val events = hostEvents(output)
        var thrown: Throwable? = null
        val next = try {
            if (session.version().toLong() != current.version) evaluated(current) else null
        } catch (error: OpenUIException) {
            thrown = error
            null
        }
        val result = ActionResult(
            events = events,
            failure = output.failure?.let { ActionFailure(it.step?.toInt(), publicError(it.error)) },
            sizeLimited = output.sizeLimited,
            depthLimited = output.depthLimited,
        )
        return Turn(next, result, events, thrown)
    }

    /**
     * The fields with rules of the form [drawn] sits in, with what each
     * holds, in the order they are found; empty outside a form. A later field
     * of the same name replaces an earlier one, as upstream's registry does.
     */
    private fun fieldsToCheck(current: Display, drawn: Element, formName: String?): List<FieldCheck> {
        val steps = drawn.origin?.steps ?: return emptyList()
        var form: Element? = null
        for (end in steps.size - 1 downTo 0) {
            val candidate = (find(current.root, steps.subList(0, end))?.value as? PropValue.ElementValue)?.element
            if (candidate?.typeName == "Form") {
                form = candidate
                break
            }
        }
        if (form == null) return emptyList()
        val fields = LinkedHashMap<String, Element>()
        // Depth first, in prop order, without recursion: a stack of what is left, last first.
        val pending = ArrayList<PropValue>()
        form.props.asReversed().forEach { pending.add(it.value) }
        while (pending.isNotEmpty()) {
            when (val value = pending.removeAt(pending.size - 1)) {
                is PropValue.ElementValue -> {
                    val element = value.element
                    if (element.typeName == "Form") continue
                    if (element.typeName == "Tabs") {
                        val selected = element.path?.let { selectedTabs[if (it == "/") "/items" else "$it/items"] }
                        if (selected != null) {
                            // OpenUINative's `props.elements("items", of: "TabItem")`: nulls
                            // left out, and no tabs when any item is something else.
                            val items = (element.prop("items") as? PropValue.ListValue)?.items.orEmpty()
                                .filterNot { (it as? PropValue.Scalar)?.json == JsonNull }
                                .map { (it as? PropValue.ElementValue)?.element?.takeIf { e -> e.typeName == "TabItem" } }
                            val tabs = if (items.any { it == null }) emptyList() else items.filterNotNull()
                            tabs.getOrNull(selected)?.prop("content")?.takeUnless { (it as? PropValue.Scalar)?.json == JsonNull }
                                ?.let { pending.add(it) }
                            continue
                        }
                    }
                    if (element.typeName in fieldTypes && rulesOf(element.prop("rules")).isNotEmpty()) {
                        textOf(element.prop("name"))?.let { name ->
                            fields.remove(name)
                            fields[name] = element
                        }
                    }
                    element.props.asReversed().forEach { pending.add(it.value) }
                }
                is PropValue.ListValue -> value.items.asReversed().forEach { pending.add(it) }
                is PropValue.Record -> value.fields.asReversed().forEach { pending.add(it.value) }
                else -> {}
            }
        }
        return fields.map { (name, element) ->
            // Input and Select show an empty control for a list or record value prop.
            val composite = element.typeName != "Input" && element.typeName != "Select"
            FieldCheck(name, heldValue(current, element, readName(name, "the field name"), formName, composite), element.prop("rules"))
        }
    }

    /**
     * What a form control drawn from [element] holds, as it shows it: the
     * state variable its binding reads, or else its form field, which until
     * it has a value is the `value` prop (a list or record one only when
     * [composite]). Null when undefined.
     */
    private fun heldValue(current: Display, element: Element, name: String, form: String?, composite: Boolean): JsonElement? =
        when (val value = element.prop("value")) {
            is PropValue.Binding -> current.state[value.marker.target]
            null -> readField(form, name)
            is PropValue.Scalar -> if (value.json == JsonNull) readField(form, name) else readField(form, name) ?: value.json
            else -> if (composite) readField(form, name) ?: value.json() else readField(form, name)
        }

    /** The core's reading of a form field (OpenUINative's `field`); null when it is undefined. */
    private fun readField(form: String?, name: String): JsonElement? =
        session.getField(form, name)?.let { readJson(it, "a form field") }

    /**
     * What a call by an element of an earlier draw acts on (OpenUINative's
     * `current`): itself while it is from the current evaluation; from an
     * earlier evaluation of this program, the element now at its place, but
     * only when it is exactly what was drawn, inside a form of the same name.
     * Null when what was drawn there is gone.
     */
    private fun currentElement(current: Display, element: Element, form: String?): Element? {
        val origin = element.origin ?: return null
        if (origin.program !== current.program) return null
        if (origin.generation == current.generation) return element
        val found = find(current.root, origin.steps) ?: return null
        val now = (found.value as? PropValue.ElementValue)?.element ?: return null
        if (found.form != form || !sameValue(PropValue.ElementValue(now), PropValue.ElementValue(element))) return null
        return now
    }

    /** Refused while the response shown is blocked: with the bundle's error, or as streaming. */
    private fun refuseWhileBlocked(current: Display) {
        if (current.blocked) {
            throw current.responseError?.let { OpenUIException(OpenUIException.Kind.Blocked, it) }
                ?: OpenUIException(OpenUIException.Kind.Streaming, "a response is streaming, so nothing was done")
        }
    }

    /**
     * Ends the runtime session. Its first step is dispose's cutoff; then the
     * tool provider's calls in flight and its refresh timer are cancelled,
     * and a click waiting for its form check ends with
     * [OpenUIException.Kind.Disposed].
     *
     * A turn admitted before dispose's cutoff finishes and may publish once
     * after dispose returns; nothing is admitted after the cutoff.
     *
     * App calls admitted as turns after the cutoff throw
     * [OpenUIException.Kind.Disposed] (argument checks may fail first). The
     * session is released once no turn is using it, so this never waits for
     * the core. A second call takes no new cutoff and releases nothing; it may
     * stop the tool provider again.
     */
    public fun dispose() {
        val releaseNow = lifetime.end()
        val drivers = synchronized(attaching) { listOfNotNull(driver) + attaching }
        drivers.forEach(QueryDriver::stop)
        if (releaseNow) release()
        // A click waiting for the form-check thread ends now, Disposed; one
        // whose match is running ends so when the match ends.
        waitingChecks.forEach { it.cancel() }
    }

    /** [dispose], so a view model can hand a live program to `addCloseable`. */
    override fun close(): Unit = dispose()

    private fun release() {
        session.dispose()
        reader.close()
        display.evaluation?.close()
    }

    /** [call] for a call that returns nothing. */
    private suspend fun perform(operation: (Display) -> Display?) {
        call { current -> Turn(operation(current), Unit) }
    }

    /**
     * Runs one call of the core ([show], [set], [write], [enter],
     * [setField], [field], [isPristine], [run], [resume] and both turns of a
     * [click]) in a [turn], with the queries kept up to date around it
     * ([queryTurn], ToolProvider.kt).
     */
    private suspend fun <T> call(operation: (Display) -> Turn<T>): T =
        turn { current -> queryTurn(current, operation) }

    /**
     * Runs one turn: after the calls before it, with what is shown as it
     * is now, on the worker dispatcher; then publishes what it produced on
     * the caller's dispatcher, does there what it hands the caller's
     * dispatcher while it still has its turn (the tool provider driver
     * starts calls there), and hands its host events to [onHostEvent]
     * there. Its reports go out after the turn, then its error is thrown.
     * A call cancelled while it waits for its turn does nothing; once it has
     * its turn, the core's part is not cancelled halfway, and what it did is
     * published and its events handed over (#268).
     */
    internal suspend fun <T> turn(operation: (Display) -> Turn<T>): T =
        checkNotNull(runTurn(operation = operation)).value

    /**
     * The driver claims its work on the worker, calling the lifetime's enter
     * function under its own monitor. A refused delivery or wake ends quietly.
     */
    internal suspend fun driverTurn(
        admit: (() -> Boolean) -> Boolean,
        operation: (Display) -> Turn<Unit>,
    ) {
        runTurn(admit, operation)
    }

    private suspend fun <T> runTurn(
        admitOnWorker: ((() -> Boolean) -> Boolean)? = null,
        operation: (Display) -> Turn<T>,
    ): Turn<T>? {
        val callers = functions.admit()
        // The guards, in order: calls.lock() can cancel the wait; then
        // admission, where dispose's cutoff is the lifetime: an app turn's
        // lifetime.enter() on this dispatcher can refuse it (Disposed), and a
        // driver turn's claim on the worker checks the driver's `stopped` and
        // enters the lifetime under the driver's monitor, ending quietly if
        // either refuses; last, the core can refuse a closed session as Disposed.
        calls.lock()
        // From here on the call is not cancelled: the result of a
        // withContext returning into a cancelled coroutine is dropped,
        // so the switch to the worker, the publication and the events
        // all happen inside a non-cancellable context on the caller's
        // dispatcher. A cancelled caller sees its cancellation once this
        // is done.
        return withContext(NonCancellable) caller@{
            val turn = try {
                if (admitOnWorker == null && !lifetime.enter()) throw disposed()
                val current = display
                val turn = withContext(work) worker@{
                    if (admitOnWorker != null && !admitOnWorker(lifetime::enter)) return@worker null
                    try {
                        functions.during(callers) {
                            operation(current).also { turn ->
                                // The evaluation shown now is superseded once the
                                // new display is published, which nothing stops.
                                val next = turn.display?.evaluation
                                if (next != null && next !== current.evaluation) current.evaluation?.close()
                            }
                        }
                    } catch (error: OpenUiException) {
                        if (admitOnWorker == null || error !is OpenUiException.Disposed) throw publicError(error)
                        null
                    } finally {
                        if (lifetime.leave()) release()
                    }
                } ?: return@caller null
                turn.display?.let { display = it }
                // The driver's calls start before the app's handler runs, so
                // a handler that throws leaves no wanted call unstarted.
                turn.dispatch()
                turn.events.forEach { onHostEvent(it) }
                turn
            } finally {
                calls.unlock()
            }
            turn.report()
            turn.thrown?.let { throw it }
            turn
        }
    }

    /** The tree evaluated again from the store as it is now. */
    internal fun evaluated(current: Display): Display {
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
            evaluation = output.evaluation,
            queries = queryStatus(output.querySnapshotJson, output.queryEvaluationError),
        )
    }

    /**
     * Whether a call may use the session, and who releases it: [dispose]
     * releases it at once when no call is using it, and otherwise the call
     * does when it leaves, so disposing never waits for the core.
     */
    private class Lifetime {
        @Volatile private var ended = false

        /** Disposed; read without the lock, by a pattern match asking whether to stop. */
        val isEnded: Boolean get() = ended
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

/** The controls whose rules a form checks, as upstream's form registers them. */
private val fieldTypes = setOf(
    "Input", "Select", "TextArea", "RadioGroup", "CheckBoxGroup", "Slider", "DatePicker", "Chips", "OptionCards",
)

/** What [find] found: the value (null for a prop the element doesn't have), its path in the core's JSON, and the innermost form above it. */
private class Place(val value: PropValue?, val jsonPath: List<String>, val form: String?)

/**
 * What is at the end of [steps] (prop names, list indices and record keys
 * from [root]), with its path in the core's JSON (`props` before each prop
 * name) and the name of the innermost Form above it; null when the steps
 * lead nowhere. The last step may be a prop the element doesn't have.
 */
private fun find(root: Element?, steps: List<String>): Place? {
    var current: PropValue = PropValue.ElementValue(root ?: return null)
    val jsonPath = ArrayList<String>()
    var form: String? = null
    for ((i, step) in steps.withIndex()) {
        when (val at = current) {
            is PropValue.ElementValue -> {
                jsonPath.add("props")
                jsonPath.add(step)
                if (at.element.typeName == "Form") form = textOf(at.element.prop("name"))
                current = at.element.prop(step) ?: return if (i == steps.size - 1) Place(null, jsonPath, form) else null
            }
            is PropValue.ListValue -> {
                val index = step.toIntOrNull() ?: return null
                current = at.items.getOrNull(index) ?: return null
                jsonPath.add(index.toString())
            }
            is PropValue.Record -> {
                current = at.fields.firstOrNull { it.name == step }?.value ?: return null
                jsonPath.add(step)
            }
            else -> return null
        }
    }
    return Place(current, jsonPath, form)
}
