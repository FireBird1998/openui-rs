// What Button, IconButton and Pressable share: running their action prop as
// upstream's `useRunAction` does (lib/controls.ts), and staying disabled
// while the response is blocked, as `useIsStreaming()` makes them upstream.
import OpenUINative
import SwiftUI

@MainActor
struct ActionControl {
    let element: Element

    init(_ element: Element) {
        self.element = element
    }

    /// Only Button sends its label when it has no action. IconButton and
    /// Pressable "need an action": without one a click does nothing.
    var sendsLabel: Bool { element.typeName == "Button" }

    /// Button's own `disabled` prop; the other two have none.
    var disabledByProp: Bool { element.typeName == "Button" && element.flag("disabled") }

    /// Enabled only in a live program that accepts interactions: never while
    /// a response streams or its bundle blocks actions.
    func isEnabled(in live: LiveProgram?) -> Bool {
        !disabledByProp && live?.acceptsInteractions == true
    }

    /// The message a click sends when there is no action, and the name read
    /// aloud: Button's label, IconButton's label or else its icon, and a
    /// Pressable's text.
    var message: String { Self.message(of: element) }

    static func message(of element: Element) -> String {
        switch element.typeName {
        case "Button":
            return text(element.prop("label"))
        case "IconButton":
            let label = text(element.prop("label"))
            return label.isEmpty ? text(element.prop("icon")) : label
        default:
            return PressableText.of(element)
        }
    }

    /// `String(value ?? "")` for the scalar a prop holds.
    nonisolated static func text(_ value: PropValue?) -> String {
        switch value?.ruleScalar {
        case let .string(string)?: string
        case let .number(n)?: JavaScript.numberString(n)
        case let .bool(b)?: String(b)
        default: ""
        }
    }

    /// Runs the click: the action's steps in order through the live
    /// program, or the label to the assistant. Inside a Form, anything that
    /// sends checks the form's fields first and stops on an error; a
    /// @Set-only plan never does. Returns whether the action ran. A refusal
    /// changes no state; a failure is kept in `live.failure`.
    @discardableResult
    func run(in live: LiveProgram?, form: String?, validation: FormValidation?) -> Bool {
        guard let live, isEnabled(in: live) else { return false }
        let action = element.prop("action")
        let planned = switch action {
        case nil, .scalar(.null)?: false
        default: true
        }
        // Refusals leave `live.failure` alone; only a run resets it.
        guard planned || sendsLabel else { return false }
        // An element that is no longer what was drawn is refused before the
        // form is checked, so a stale click shows no field errors: `run`
        // refuses it and says why in `live.failure`.
        guard let current = live.current(element, form: form) else {
            live.attempt {
                try live.run("action", of: element, message: Self.message(of: element), form: form)
            }
            return false
        }
        if let validation, !planned || Self.sends(action),
           !IntelligentFormCheck.validate(enclosing: current, in: live, form: form, validation: validation) {
            return false
        }
        var ran = false
        live.attempt {
            try live.run("action", of: current, message: Self.message(of: current), form: form)
            ran = true
        }
        return ran
    }

    /// Whether an action sends something on, as upstream's `sends` decides:
    /// a plan with a message to the assistant, a custom action or a
    /// mutation. Anything that is not a plan (an older action object) sends.
    nonisolated static func sends(_ action: PropValue?) -> Bool {
        guard case let .plan(plan)? = action else { return true }
        return plan.steps.contains { step in
            switch step["type"]?.string {
            case "continue_conversation", "custom_action": true
            case "run": step["refType"] == .string("mutation")
            default: false
            }
        }
    }
}

/// Upstream's `form.validateForm()`: checks every field of the enclosing
/// Form that has rules, shows each one's error, and says whether all pass.
/// A nested Form's fields belong to that form, as upstream registers a field
/// with its nearest Form. Only mounted fields register upstream: a Popover's
/// content is mounted only while it is open (components/Popover/Popover.tsx
/// `{open && ...}`), and its trigger never mounts a field (lib/Popover's
/// `plainTrigger` draws a field as its label). Carousel and Flashcard mount
/// all their content; the library has no Tabs or Accordion.
@MainActor
enum IntelligentFormCheck {
    /// The library's fields drawn natively whose rules a send checks.
    static let fieldTypes: Set<String> = ["Input", "TextArea"]

    static func validate(enclosing element: Element, in live: LiveProgram, form: String?,
                         validation: FormValidation) -> Bool {
        guard let formElement = live.enclosingForm(of: element) else { return true }
        // Keyed by field name, the last registration wins, as upstream's do.
        var fields: [(name: String, value: JSONValue?, rules: [ValidationRule])] = []
        // An explicit stack over a finite, already evaluated tree.
        var pending: [PropValue] = formElement.props.reversed().map(\.value)
        while let value = pending.popLast() {
            switch value {
            case let .element(child):
                if child.typeName == "Form" { continue }
                if child.typeName == "Popover" {
                    if let path = child.path, validation.openPopovers.contains(path),
                       let content = child.prop("content") {
                        pending.append(content)
                    }
                    continue
                }
                if fieldTypes.contains(child.typeName) {
                    let rules = Validation.rules(child.prop("rules"))
                    if !rules.isEmpty {
                        let input = TextInput(child, path: child.path ?? ElementPath.root)
                        fields.removeAll { $0.name == input.name }
                        fields.append((input.name, input.value(in: live, form: form), rules))
                    }
                }
                pending.append(contentsOf: child.props.reversed().map(\.value))
            case let .list(items):
                pending.append(contentsOf: items.reversed())
            case let .record(entries):
                pending.append(contentsOf: entries.reversed().map(\.value))
            case .expression, .binding, .plan, .scalar:
                continue
            }
        }
        for field in fields {
            validation.validate(field.name, value: field.value, rules: field.rules)
        }
        return fields.allSatisfy { validation.errors[$0.name] == nil }
    }
}

/// A Pressable's action message: upstream's `textOf(element)`, the tile's
/// rendered text with whitespace collapsed, up to 120 UTF-16 units.
enum PressableText {
    static let limit = 120
    /// The props whose text a tile shows: Text, Title, Caption, Label,
    /// Badge, Link, Quote and Markdown's text, a ListItem's title and
    /// description, and a nested Button's label.
    private static let textProps: Set<String> = ["text", "title", "description", "label"]
    private static let labelledTypes: Set<String> = ["Button", "Checkbox", "Input", "TextArea", "Select",
                                                     "Slider", "RadioGroup", "DatePicker", "Timer"]

    static func of(_ element: Element) -> String {
        var words: [Substring] = []
        var length = 0
        var pending: [(PropValue, String)] = (element.prop("children").map { [($0, "children")] }) ?? []
        // Stops once the collapsed text passes the limit; the tree is finite.
        while length <= limit, let (value, name) = pending.popLast() {
            switch value {
            case let .element(child):
                if child.typeName == "IconButton" || child.typeName == "Icon" || child.typeName == "Image" { continue }
                let props = child.props.filter { prop in
                    switch prop.value {
                    case .element, .list, .record: true
                    case .scalar: textProps.contains(prop.name) && (prop.name != "label" || labelledTypes.contains(child.typeName))
                    default: false
                    }
                }
                pending.append(contentsOf: props.reversed().map { ($0.value, $0.name) })
            case let .list(items):
                pending.append(contentsOf: items.reversed().map { ($0, name) })
            case let .record(entries):
                pending.append(contentsOf: entries.reversed().map { ($0.value, $0.name) })
            case .scalar:
                let raw = ActionControl.text(value)
                let plain = name == "children" ? raw : String(InlineText.parse(raw).characters)
                for word in plain.split(whereSeparator: \.isWhitespace) {
                    words.append(word)
                    length += word.utf16.count + 1
                }
            default:
                continue
            }
        }
        let joined = words.joined(separator: " ")
        guard joined.utf16.count > limit else { return joined }
        // A cut through a surrogate pair drops the lone half, which a Swift
        // string cannot hold.
        var units = Array(joined.utf16.prefix(limit))
        if let last = units.last, UTF16.isLeadSurrogate(last) { units.removeLast() }
        return String(decoding: units, as: UTF16.self)
    }
}
