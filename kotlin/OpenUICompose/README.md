# Drawing programs in OpenUICompose

`ElementView(live)` draws a live program's evaluated tree with Material 3,
in the app's Material theme, light or dark (ADR 0019). Each element is drawn
at the first of these that applies:

1. **The app's own component.** `ElementDrawing.component` is asked first
   for every element and returns a composable, or null to leave the element
   to the library. Default: none.
2. **The composable its component was defined with** (`defineComponent`).
   A component declared without one is drawn by the base component of the
   same name, if there is one: an app declares the base components it wants
   that way, as a Kotlin library is built only from definitions (OpenUINative
   draws such a component with the fallback instead).
3. **A base component**, below, when its props can be drawn.
4. **The fallback**, `ElementDrawing.fallback`, for anything else: an unknown
   component, or a base component whose props can't be drawn (a list where
   text belongs, say). Default: the component's name in an outlined box.

`ElementDrawing.wrapper` wraps every element drawn at levels 1 to 3, and not
the fallback. Default: none. An app sets all three with
`CompositionLocalProvider(LocalElementDrawing provides ElementDrawing(...))`,
and a defined composable's `ElementView(child)` draws with the same one.

An element still arriving in a streaming response (`Element.partial`) is
drawn with the props it has so far: a missing text reads as empty and a
missing list as no items, so it doesn't flip to the fallback and back.

`ElementView(element)` draws one element and no limit notice. The notice
("Cut at the size limit", "Cut at the depth limit") belongs to a live
program, so `ElementView(live)` draws it above the tree; the wrapper, which
is per element, doesn't carry it (#268).

## The base components

| Component | Drawn as |
|---|---|
| `TextContent(text, size)` | Material `Text` in the theme's `bodyLarge`; `small` is `bodyMedium`, `large` `titleLarge`, `small-heavy` semibold `bodyMedium`, `large-heavy` bold `headlineSmall` |
| `Stack(children, direction, gap, align, justify, wrap)` | a column (children full width unless `align` says otherwise), a row, or with `wrap` a flow row; gaps `none` 0, `xs` 4, `s` 8, `m` 12, `l` 16, `xl` 24, `2xl` 32 dp, as OpenUINative |
| `Card(children, variant, ...)` | a stack with 16 dp padding in an `ElevatedCard` (`card`, the default); a filled `Card` on `surfaceContainerHighest` (`sunk`); no surface, 4 dp padding (`clear`) |
| `CardHeader(title, subtitle)` | `titleMedium` (a heading for TalkBack) over `bodyMedium` in `onSurfaceVariant` |
| `Callout(variant, title, description)`, `TextCallout` | a title (`titleSmall`) and description (`bodyMedium`) on the status's colours with a border; one item for TalkBack, the status as its state |
| `Tag(text, icon, size, variant)` | a pill with its label (`labelSmall`, `labelMedium`, `labelLarge`) and its `icon` element drawn before it; one item for TalkBack, the status as its state |

A text that wasn't evaluated (its expression failed or was cut) is shown as
its expression, in italics in `onSurfaceVariant`, as OpenUINative shows it.

## Long text

Text longer than 4,096 UTF-16 units, which a model can send up to the core's
program size limit, is not a Material `Text`: Compose lays a `Text` out on the
main thread, and one TextContent of 1,048,556 letters held it for 112 s on the
arm64 emulator (#258). It is laid out by Android's `StaticLayout` on a worker,
in pieces of at most 2,048 units, and only the lines in view are drawn. Every
character is laid out and drawn when scrolled to; nothing is cut and no limit
is added. What differs from a `Text`:

- The text appears a frame or more after it is shown, once its layout is
  ready; while a longer text is laid out the previous one stays.
- A piece ends at a line break where it can; with none in reach, after a
  space, and with none, at a character boundary. Only those last two start a
  line where wrapping might not have. Lines break greedily, not by Compose's
  paragraph strategy.
- Text taller than the 16,777,215 pixels one Compose layout can be, in a
  scrolling column (500,000 lines, say), is drawn in a view of the window's
  height that scrolls itself, with TalkBack's scroll actions, rather than
  stopping the app.
- TalkBack is given the whole text; Compose passes at most its first 100,000
  characters on to the accessibility service, as for any `Text`.
- It can't be selected, as no base text can.

A tree of very many elements is still composed and laid out on the main
thread, element by element; this covers one long text.

## Differences from upstream

Material 3 owns the pixels (ADR 0019); these are the differences in what is
shown, not in what a program means.

- **TextContent's Markdown.** Upstream renders `text` as Markdown. Material 3
  has no Markdown text, and no Markdown library is among the spec's
  dependencies, so it is shown as plain text, as OpenUINative shows it.
- **Status colours.** Upstream's info, success and warning tints have no
  Material 3 role: the colour scheme's only status is `error`. Error and
  danger use `errorContainer`, `onErrorContainer` and `error`; info, success
  and warning use fixed blue, green and amber with a light and a dark form,
  picked by the theme's surface; neutral uses `surfaceContainerHigh` and
  `outlineVariant`. TalkBack is told the status in words.
- **Callout's `visible`.** Upstream hides a callout whose `$visible` is false
  and sets it to false after 3 s. Writing a binding from a drawing comes with
  forms and inputs (#261); until then a callout is always shown, as in
  OpenUINative.
- **Card in a row.** Upstream's cards share a row's space; here children of a
  row that starts at the start share it equally (`weight`), cards or not, and
  other rows give each child its own width.
- **Tag's icon** is drawn as its element is (the app's `Icon` component, or
  the fallback box); OpenUINative leaves it out.
