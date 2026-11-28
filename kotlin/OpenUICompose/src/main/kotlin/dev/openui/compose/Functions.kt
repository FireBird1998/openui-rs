package dev.openui.compose

import dev.openui.compose.ffi.FunctionException
import dev.openui.compose.ffi.LibraryFunction
import dev.openui.compose.ffi.RuntimeSession
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A library function's implementation: it is given the checked arguments as
 * one object, each under its parameter's declared name, and returns the
 * call's value. Null is JavaScript's `undefined` (as for `LiveProgram.set`),
 * and `JsonNull` is `null`.
 */
public typealias FunctionImplementation = (arguments: JsonObject) -> JsonElement?

/** A function declared for a library: its name, its declaration, and the Kotlin code that runs it, if any. */
public class DefinedFunction internal constructor(
    /** The name a program calls it by, `@Name(...)`, and the prompt lists it under. */
    public val name: String,
    /** Its parameters, in order, and what it returns, for [createLibrary] to check their names. */
    internal val params: List<FieldDefinition>,
    internal val returns: PropType?,
    internal val implementation: FunctionImplementation?,
    internal val json: JsonObject,
)

/**
 * Declares a library function, as upstream's `defineFunction` does: a name,
 * a description for the prompt, its parameters in order and, optionally,
 * the type it returns. A program calls it as `@Name(arguments)`.
 *
 * The [implementation] is Kotlin code: it never enters the core. A live
 * program on the library registers it with its runtime session, and the
 * core calls it while it evaluates, with the arguments it has checked
 * against [params], and checks what it returns against [returns]. Without an
 * implementation (while a library is in development, say) a call gives
 * null, and the function takes none of the session's 256 registrations.
 *
 * **Where it runs (ADR 0020).** Synchronously, on the runtime session's
 * callback thread: a thread the core owns, one per live program, while the
 * live program's call waits for it on the worker dispatcher. Never the main
 * thread, and never the thread that made the call. There is no time limit:
 * an implementation that never returns keeps that call, and every call
 * after it on the same live program, waiting (ADR 0009). Each live program
 * has its own callback thread, so an implementation shared by several (two
 * live programs on one library) may run on several threads at once, and
 * must be safe to. A live program holds its registered implementations
 * until it is disposed, so an implementation that captures its own live
 * program keeps it alive until then. Do not rely on how often a library
 * function is called: the core reuses a call whose arguments are unchanged
 * (ADR 0009's argument caching), so it may be called fewer times than
 * upstream calls it.
 *
 * **What crosses (the JSON boundary rule).** The arguments arrive as the
 * core's JSON, read without recursion; the value returned crosses back
 * through the library's one JSON writer. An implementation that throws, or
 * returns a value the writer refuses (a forged literal, more than the
 * core's 8 MiB host input limit) or the core refuses (nested past its depth
 * limit, or the wrong type for [returns]), gives null and a runtime error
 * in `LiveProgram.errors`, `@Name threw: …` with the reason, as upstream's
 * runtime reports a function that throws; the rest of the program is
 * evaluated as usual. A non-finite number becomes `null`, and a lone
 * surrogate in a string comes back as the lone unit it is.
 *
 * **Calling back.** From inside the implementation, a suspending call of the
 * live program running it (directly, or through another live program's
 * function it calls) is refused at once with [OpenUIException.Kind.Worker],
 * "session already in use", as the core refuses a call back into a session
 * whose function is running; waiting for it would never end. The guard
 * knows only the thread it runs on: an implementation that waits for
 * another thread to make that call, such as `runBlocking(Dispatchers.IO) {
 * live.set(...) }` or `withContext(Dispatchers.IO)`, waits for ever instead
 * of being refused, as ADR 0009 says. Functions of two live programs that
 * call each other can wait for each other for ever (each live program's call
 * waiting for the other's): do not call back into a live program whose
 * function may be calling you.
 */
public fun defineFunction(
    name: String,
    description: String,
    params: List<FieldDefinition>,
    returns: PropType? = null,
    implementation: FunctionImplementation? = null,
): DefinedFunction =
    DefinedFunction(name, params, returns, implementation, buildJsonObject {
        put("name", name)
        put("description", description)
        put("params", JsonArray(params.map { it.json }))
        returns?.let { put("returns", it.json) }
    })

/** An action declared for a library: its name and its declaration. */
public class DefinedAction internal constructor(
    /** The name a program runs it by as an action step, `@Name(...)`, and a `PropType.action(name)` slot names. */
    public val name: String,
    /** Its parameters, in order, for [createLibrary] to check their names. */
    internal val params: List<FieldDefinition>,
    internal val json: JsonObject,
)

/**
 * Declares a custom action, as upstream's `defineAction` does: a name, a
 * description for the prompt and its parameters in order. A program runs it
 * as an action step, `@Name(arguments)`, and a prop of type
 * `PropType.action(name)` takes it. Running it hands the app a host event
 * with its checked parameters (#261).
 */
public fun defineAction(name: String, description: String, params: List<FieldDefinition>): DefinedAction =
    DefinedAction(name, params, buildJsonObject {
        put("name", name)
        put("description", description)
        put("params", JsonArray(params.map { it.json }))
    })

/**
 * Which live programs' library functions are running on a thread, so a call
 * from inside one is refused rather than left waiting for the call that is
 * running it. One per live program.
 */
internal class FunctionCalls {
    /**
     * The live programs whose functions the call in progress was made from,
     * then this one: what a function of this live program runs inside.
     * Calls run one at a time, so there is one at most.
     */
    @Volatile private var running: List<FunctionCalls> = emptyList()

    /**
     * Before a call takes its turn, on the thread making it: refuses it when
     * that thread is running a function of this live program, and returns
     * the live programs it is running functions of.
     */
    fun admit(): List<FunctionCalls> {
        val inside = current.get()
        if (inside.any { it === this }) throw OpenUIException(OpenUIException.Kind.Worker, "session already in use")
        return inside
    }

    /** Runs [work], the core's part of a call made from inside [callers]' functions. */
    fun <T> during(callers: List<FunctionCalls>, work: () -> T): T {
        running = callers + this
        try {
            return work()
        } finally {
            running = emptyList()
        }
    }

    /** Registers each implemented function of [library] with [session], to run inside this live program. */
    fun register(library: Library, session: RuntimeSession) {
        for (function in library.functions) {
            val implementation = function.implementation ?: continue
            // createLibrary refused a name holding a lone surrogate, so the
            // binding can send every name as it is.
            session.registerFunction(function.name, HostFunction(implementation, this))
        }
    }

    /** Runs a function's [body] on the session's callback thread, inside the call that is running it. */
    fun <T> inside(body: () -> T): T {
        val previous = current.get()
        current.set(running)
        try {
            return body()
        } finally {
            current.set(previous)
        }
    }

    private companion object {
        val current: ThreadLocal<List<FunctionCalls>> = ThreadLocal.withInitial { emptyList() }
    }
}

/** A Kotlin implementation as the core calls it: JSON text in, JSON text out, a failure as the reason it gives. */
private class HostFunction(
    private val implementation: FunctionImplementation,
    private val calls: FunctionCalls,
) : LibraryFunction {
    override fun call(argumentsJson: String): String? {
        val result = try {
            val arguments = readJson(argumentsJson, "the arguments") as? JsonObject
                ?: throw OpenUIException(OpenUIException.Kind.Decode, "the arguments aren't a JSON object")
            calls.inside { implementation(arguments) } ?: return null
        } catch (error: Throwable) {
            // Errors too (a stack overflow in the implementation, say): the
            // generated binding catches only exceptions, and the callback
            // thread must go on serving the session.
            throw FunctionException.Thrown(reason(error))
        }
        return try {
            coreJson(result)
        } catch (error: Throwable) {
            // Writing reads the caller's value, which can fail in any way
            // (a list whose get throws, say); the core's own words for a
            // result past the host input limit.
            throw FunctionException.Thrown(
                if ((error as? OpenUIException)?.kind == OpenUIException.Kind.LimitExceeded) "host function result byte limit"
                else reason(error),
            )
        }
    }

    /**
     * What the error says, for the core's `@Name threw: …`. The generated
     * binding can't send a lone surrogate, so one becomes U+FFFD; an error
     * with no message is named by its class.
     */
    private fun reason(error: Throwable): String = responseText(error.message ?: error.javaClass.name, streaming = false)
}
