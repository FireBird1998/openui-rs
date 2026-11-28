package dev.openui.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import dev.openui.compose.ffi.ComponentLibrary
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A prop's type in a library definition, in the plain-data form the core
 * reads (ADR 0017, `docs/library-definition.md`). The core turns it into
 * the library's JSON Schema and prompt signature, as upstream's
 * `createLibrary` does for the zod type; nothing here checks a type itself.
 * Whether a prop is optional or a binding belongs to the prop, not its type.
 */
public class PropType private constructor(
    internal val json: JsonObject,
    /**
     * The first name inside this type (an inline object's field, a named
     * type's name, in its parts too) that holds a lone surrogate, for
     * [createLibrary] to refuse; worked out once per type from its parts',
     * so a type shared many times or nested deep costs no walk.
     */
    internal val loneName: LoneName? = null,
) {
    private constructor(kind: String, fields: Map<String, JsonElement> = emptyMap(), loneName: LoneName? = null) :
        this(JsonObject(mapOf("kind" to JsonPrimitive(kind)) + fields), loneName)

    public companion object {
        /** Text: upstream's `z.string()`. */
        public val string: PropType = PropType("string")

        /** A number: `z.number()`. */
        public val number: PropType = PropType("number")

        /** `true` or `false`: `z.boolean()`. */
        public val boolean: PropType = PropType("boolean")

        /** Any value: `z.any()`. */
        public val any: PropType = PropType("any")

        /** Any value, as upstream's `z.unknown()` declares it; the prompt shows it as `any`. */
        public val unknown: PropType = PropType("unknown")

        /** One of these words: `z.enum(values)`. */
        public fun words(values: List<String>): PropType =
            PropType("enum", mapOf("values" to JsonArray(values.map(::JsonPrimitive))))

        /**
         * A list of `items`: `z.array(items)`; with [minItems], at least that
         * many: `z.array(items).min(minItems)`.
         */
        public fun array(items: PropType, minItems: Int? = null): PropType =
            PropType("array", mapOf("items" to items.json) + (minItems?.let { mapOf("minItems" to JsonPrimitive(it)) } ?: emptyMap()),
                items.loneName)

        /** Any one of `options`, tried in order: `z.union(options)`. */
        public fun union(options: List<PropType>): PropType =
            PropType("union", mapOf("options" to JsonArray(options.map { it.json })), options.firstNotNullOfOrNull { it.loneName })

        /**
         * An object with these fields, in this order: `z.object({...})`.
         * OpenUINative calls it `object`, a word Kotlin keeps for itself.
         */
        public fun objectOf(fields: List<FieldDefinition>): PropType =
            PropType("object", mapOf("fields" to JsonArray(fields.map { it.json })),
                fields.firstNotNullOfOrNull { field -> loneSurrogateAt(field.name).takeIf { it >= 0 }?.let { LoneName("a field name", it) } }
                    ?: fields.firstNotNullOfOrNull { it.type.loneName })

        /** An object with any keys, each holding `values`: `z.record(z.string(), values)`. */
        public fun record(values: PropType): PropType = PropType("record", mapOf("values" to values.json), values.loneName)

        /** `type` or `null`: `type.nullable()`. */
        public fun nullable(type: PropType): PropType = PropType("nullable", mapOf("type" to type.json), type.loneName)

        /** An element of the component called `name`, declared in the library or not. */
        public fun component(name: String): PropType = PropType("component", mapOf("name" to JsonPrimitive(name)))

        /**
         * An action: any action plan, or with `name` the one action of that
         * name (a built-in such as `OpenUrl`, or one the library declares).
         */
        public fun action(name: String? = null): PropType =
            PropType("action", name?.let { mapOf("name" to JsonPrimitive(it)) } ?: emptyMap())

        /** `type` under a name the prompt shows in its place: zod's `.meta({id: name})`. */
        public fun named(name: String, type: PropType): PropType =
            PropType("named", mapOf("name" to JsonPrimitive(name), "type" to type.json),
                loneSurrogateAt(name).takeIf { it >= 0 }?.let { LoneName("a type name", it) } ?: type.loneName)
    }
}

/**
 * A field of an inline object ([PropType.objectOf]), or a parameter of a
 * function or action ([defineFunction], [defineAction]), in declaration order.
 */
public class FieldDefinition(
    public val name: String,
    public val type: PropType,
    public val optional: Boolean = false,
    /**
     * The value it takes when left out: zod's `.default(value)`. Null is
     * none; `JsonNull` is a default of `null`.
     */
    public val default: JsonElement? = null,
) {
    internal val json: JsonObject = buildJsonObject {
        put("name", name)
        put("type", type.json)
        if (optional) put("optional", true)
        default?.let { put("default", it) }
    }
}

/** One positional argument of a component, in declaration order. Only a prop can be a binding. */
public class PropDefinition(
    public val name: String,
    public val type: PropType,
    public val optional: Boolean = false,
    /** The prop takes a `$variable` and writes it back: upstream's `$binding<type>`. */
    public val binding: Boolean = false,
    /** The value it takes when left out: zod's `.default(value)`. Null is none; `JsonNull` is a default of `null`. */
    public val default: JsonElement? = null,
) {
    internal val json: JsonObject = buildJsonObject {
        put("name", name)
        put("type", type.json)
        if (optional) put("optional", true)
        if (binding) put("binding", true)
        default?.let { put("default", it) }
    }
}

/** A named group of components for the prompt, with notes shown under it. */
public class ComponentGroup(
    public val name: String,
    public val components: List<String>,
    public val notes: List<String>? = null,
) {
    internal val json: JsonObject = buildJsonObject {
        put("name", name)
        put("components", JsonArray(components.map(::JsonPrimitive)))
        notes?.let { put("notes", JsonArray(it.map(::JsonPrimitive))) }
    }
}

/** A component declared for a library: its name, what it is for, its props, and what draws it. */
public class DefinedComponent internal constructor(
    public val name: String,
    /** Its props, in order, for [createLibrary] to check their names. */
    internal val props: List<PropDefinition>,
    /** The composable that draws the component's evaluated element; none leaves it to `ElementView`. */
    internal val content: (@Composable (Element) -> Unit)?,
    internal val json: JsonObject,
)

/**
 * Declares a component, as upstream's `defineComponent` does: a name, a
 * description for the prompt, its positional props, and the composable
 * that draws its evaluated element. `ElementView` draws an element of this
 * component with [content], given the element; without it, an element is
 * drawn as one of the library's base components when it has the name
 * (`TextContent`), and otherwise as a labelled box.
 */
public fun defineComponent(
    name: String,
    description: String,
    props: List<PropDefinition>,
    content: (@Composable (element: Element) -> Unit)? = null,
): DefinedComponent =
    DefinedComponent(name, props, content, buildJsonObject {
        put("name", name)
        put("description", description)
        put("props", JsonArray(props.map { it.json }))
    })

/** A component library the core built from a library definition, shared by every live program on it. */
public class Library internal constructor(
    internal val inner: ComponentLibrary,
    /** The root component the library declared; with no `root` statement, a program's entry is its first call of it. */
    internal val root: String?,
    components: List<DefinedComponent>,
    /** The functions declared for the library; a live program registers those with an implementation. */
    internal val functions: List<DefinedFunction> = emptyList(),
) {
    /** What draws each component, by name. As in the core's library, the last declaration of a name wins. */
    internal val drawings: Map<String, (@Composable (Element) -> Unit)?> = components.associate { it.name to it.content }

    /**
     * The library's JSON Schema, as JSON text, byte for byte as upstream's
     * `JSON.stringify(library.toJSONSchema())`.
     */
    public val jsonSchema: String
        get() = checkNotNull(core { inner.jsonSchema() }) { "a library made from a definition has a schema" }

    /**
     * The library's prompt spec, as JSON text, byte for byte as upstream's
     * `JSON.stringify(library.toSpec())`.
     */
    public val promptSpec: String
        get() = checkNotNull(core { inner.promptSpec() }) { "a library made from a definition has a spec" }
}

/** The library of the live program being drawn, for `ElementView` to find a component's composable. */
internal val LocalLibrary = staticCompositionLocalOf<Library?> { null }

/**
 * Builds a library from `components`, as upstream's `createLibrary` does:
 * the core turns the definition into the library's JSON Schema and prompt
 * spec. `groups` order the components in the prompt; `root` is the
 * library's root component, which the prompt names and which a program
 * with no `root` statement starts from. `functions` and `actions` are the
 * library's own ([defineFunction], [defineAction]), in the order the prompt
 * lists them; an empty list declares none. `id` is copied into the prompt
 * spec, as upstream's `createLibrary({id})` copies it.
 *
 * A component, prop, function, action or parameter name, an inline
 * object's field name or a named type's name holding a lone
 * surrogate (half of a UTF-16 pair on its own) is refused with
 * [OpenUIException.Kind.InvalidArgument] before anything is made, as a
 * live program's root and binding names are: U+FFFD in its place could
 * match a name that really holds U+FFFD, and the core would keep the lone
 * unit where no program text can reach it. Descriptions, defaults and other
 * text cross with the lone unit kept, as the core keeps it.
 *
 * The core refuses a definition it can't use, with an [OpenUIException]
 * carrying its kind and message: [OpenUIException.Kind.InvalidJson] naming
 * what is wrong (a `root` that isn't one of the components, or a function
 * or action whose name is taken by a built-in, a component or another
 * declaration, in upstream's words), or [OpenUIException.Kind.LimitExceeded]
 * for a definition longer than the core's host input limit.
 */
public fun createLibrary(
    components: List<DefinedComponent>,
    groups: List<ComponentGroup>? = null,
    root: String? = null,
    functions: List<DefinedFunction> = emptyList(),
    actions: List<DefinedAction> = emptyList(),
    id: String? = null,
): Library {
    for (component in components) {
        definitionName(component.name, "a component name")
        for (prop in component.props) {
            definitionName(prop.name, "a prop name of ${component.name}")
            typeNames(prop.type, "the type of prop ${prop.name} of ${component.name}")
        }
    }
    for (function in functions) {
        definitionName(function.name, "a function name")
        for (param in function.params) {
            definitionName(param.name, "a parameter name of ${function.name}")
            typeNames(param.type, "the type of parameter ${param.name} of ${function.name}")
        }
        function.returns?.let { typeNames(it, "the return type of ${function.name}") }
    }
    for (action in actions) {
        definitionName(action.name, "an action name")
        for (param in action.params) {
            definitionName(param.name, "a parameter name of ${action.name}")
            typeNames(param.type, "the type of parameter ${param.name} of ${action.name}")
        }
    }
    val definition = buildJsonObject {
        put("components", JsonArray(components.map { it.json }))
        groups?.let { put("componentGroups", JsonArray(it.map { group -> group.json })) }
        if (functions.isNotEmpty()) put("functions", JsonArray(functions.map { it.json }))
        if (actions.isNotEmpty()) put("actions", JsonArray(actions.map { it.json }))
        root?.let { put("root", it) }
        id?.let { put("id", it) }
    }
    return Library(core { ComponentLibrary.fromDefinition(coreJson(definition)) }, root, components, functions)
}

/** A name inside a type holding a lone surrogate: what it is, and the UTF-16 index of the lone surrogate in it. */
internal class LoneName(val what: String, val at: Int)

/** The UTF-16 index of [text]'s first lone surrogate (half of a pair on its own), or -1. */
private fun loneSurrogateAt(text: String): Int {
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
            i += 2
            continue
        }
        if (c.isSurrogate()) return i
        i++
    }
    return -1
}

private fun lone(what: String, at: Int): Nothing =
    throw OpenUIException(OpenUIException.Kind.InvalidArgument, "$what holds a lone surrogate at UTF-16 index $at, so nothing was done")

/**
 * A name in a definition, as given; one holding a lone surrogate is refused
 * with [OpenUIException.Kind.InvalidArgument], with the rule and words of
 * the live program's names (#261's `appName`). [what] names it.
 */
private fun definitionName(name: String, what: String) {
    val at = loneSurrogateAt(name)
    if (at >= 0) lone(what, at)
}

/** Refuses [type] if a name inside it holds a lone surrogate; [where] says whose type it is. */
private fun typeNames(type: PropType, where: String) {
    type.loneName?.let { lone("${it.what} in $where", it.at) }
}
