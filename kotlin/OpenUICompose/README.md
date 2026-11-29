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

The upstream reference is the react-ui library at the pinned commit in
`reference/UPSTREAM` (47b9cae). The vendored tree holds lang-core and the
renderer, not react-ui's `genui-lib`, so the drawings below were compared
with react-ui 0.18.1's `src/genui-lib` (the package installed for
`examples/next-compare`), whose descriptions of these components are the same,
byte for byte, as the pinned fixture `conformance/real-libraries/react-ui.json`.

| Component | Drawn as |
|---|---|
| `TextContent(text, size)` | Material `Text` in the theme's `bodyLarge`; `small` is `bodyMedium`, `large` `titleLarge`, `small-heavy` semibold `bodyMedium`, `large-heavy` bold `headlineSmall` |
| `Stack(children, direction, gap, align, justify, wrap)` | CSS flexbox as upstream lays it out: a column or a row, with `wrap` a wrapping row; `align` defaults to `stretch`; a wrapping Stack turns `justify` "between" into "start"; gaps `none` 0, `xs` 4, `s` 8, `m` 12, `l` 16, `xl` 24, `2xl` 32 dp, as OpenUINative |
| `Card(children, variant, ...)` | the same flexbox, the full width it is given, with 16 dp padding on Material 3's elevated card surface (`card`, the default: `surfaceContainerLow`, `shapes.medium`, a level-1 shadow); the filled card's (`sunk`: `surfaceContainerHighest`); no surface, 4 dp padding (`clear`). In a row a Card grows to share the free space (upstream's `flex: 1`) |
| `CardHeader(title, subtitle)` | `titleMedium` (a heading for TalkBack) over `bodyMedium` in `onSurfaceVariant` |
| `Callout(variant, title, description)`, `TextCallout` | a title (`titleSmall`) and description (`bodyMedium`) on the look's colours with a border, the full width it is given; with neither, an empty callout, as upstream draws it; one item for TalkBack, the look's status as its state |
| `Tag(text, icon, size, variant)` | a pill with its label (`labelSmall`, `labelMedium`, `labelLarge`) and its `icon` element drawn before it; in a row as wide as its label; never wider than it is given, its label on one line cut with an ellipsis, as upstream's; one item for TalkBack, the whole label, the status as its state |

A Callout's variant is drawn as upstream maps it (genui-lib
`Callout/index.tsx`): info, warning, success and neutral as named, "error"
with the warning look, and an unknown word or none as info. A TextCallout's
and a Tag's word is drawn as named, neutral when absent or unknown.

An empty title or description (Callout, TextCallout, CardHeader's subtitle and
title) is left out, as upstream leaves out a value that isn't truthy (`title &&`).

A text that wasn't evaluated (its expression failed or was cut) is shown as
its expression, in italics in `onSurfaceVariant`, as OpenUINative shows it.

## Charts

Declare `BarChart`, `LineChart` or `PieChart` in the app's library without
a composable. Both `ElementView` overloads draw them. The component,
wrapper and fallback hooks keep their normal precedence.

| Component | Inputs and drawing |
|---|---|
| `BarChart(labels, series, variant?, xLabel?, yLabel?, height?)` | Grouped by default. `stacked` stacks positive and negative values on their respective sides of zero. |
| `LineChart(labels, series, variant?, xLabel?, yLabel?, height?)` | Smooth by default (`natural`). Also accepts `linear` and midpoint `step`. |
| `PieChart(labels, values, variant?, appearance?)` | Pie by default. `donut` opens the centre and `semiCircular` draws the upper half. Accepts legacy `Slice(category, value)` elements in the first argument without values (when the library's first prop admits them: a string-typed one has them pruned), or a library definition with a named `slices` prop. |

For example, `BarChart(["Mon","Tue"], [Series("Sales",[3,7])])` draws
the same data as `BarChart(["day","Sales"], $rows)` with `$rows` holding
`[["Mon",3],["Tue",7]]`. The latter is the query-result form in react-ui's
`buildChartData`. Written as a literal in a prop declared as Series, those
rows are pruned by the core's validation, as upstream's validation prunes
them; from state or a tool result they arrive whole.

**A non-number in the data.** As upstream (react-ui 0.18.1, measured in
headless Chrome), a literal is validated and its non-number dropped, so
the values after it move up a category:
`BarChart(["A","B","C"], [Series("Net",[1,"bad",9])])` draws A 1, B 9 and
C with its label and a zero bar; a line and a pie do the same. The same
data from state or a query isn't validated: it keeps its place and the
non-number is zero (A 1, B 0, C 9). A non-number never refuses the chart.
The pruning is the core's array validation, the one
[conformance/QUIRKS.md quirk 32](../../conformance/QUIRKS.md) describes for
library functions; `ChartDrawingTest` pins all six cases. Its
first column supplies category labels and its remaining column names
supply series. The chart consumes the evaluated elements. Its drawing
works the same when the core got those arrays from an MCP result.

**Value rules.** The category array defines the domain for `Series`
elements and for the labels/values pie. Extra values have no category.
A Cartesian cell uses JavaScript numeric conversion, including numeric
strings and booleans. Missing, null and nonnumeric cells plot at zero.
Series names come from the first point's keys in JavaScript key order.
Repeated series names overwrite the same cell, and a series called
`category` writes the category. For a pie only numeric cells count in the
labels/values form. Empty values produce no pie. Slices sort by descending
value, ties in input order. Nonpositive values remain in the legend with
zero angular extent.

**Android presentation and differences from react-ui.**

- Vico 2.2.1 draws the Cartesian charts using the app's Material 3 theme.
  Series and slices cycle through primary, secondary and tertiary. Vico has
  no pie layer in this release. Compose Canvas draws the arcs and the
  donut's 60% hole. Arc spacing, typography, axes, marks and the legend
  use native styling. Vico's cubic connector approximates the web natural
  spline. A one-category line has a point so its value remains visible.
- The web wrappers condense the plot to its container. Here a Vico viewport
  pans and zooms horizontally. Category positions follow input row order,
  including separate positions for duplicate labels. Axis titles sit next
  to the plot. The plot is 180 dp tall by default and never shorter, the
  minimum OpenUINative's charts keep, so a small, zero or negative height
  never draws an empty plot. A taller explicit height fits within the
  Android window, and in a host of bounded height the plot gets only what
  the axis titles, category selector and legend leave, down to 180 dp. A
  host too short for all of them gets a taller column, which it may scroll.
  Before the window is measured the screen's width and height stand in for
  its size.
- A tick shows its category's name when that name, measured as Vico draws
  it, fits across the plot, and otherwise the one-based row number. Every
  tick slot is at least as wide as the widest tick shown, and the plot
  can't be zoomed out below that, so Vico never narrows or clips a tick
  label; a wide plot pans instead.
  The category selector retains the entire label. An empty category gets a
  positional label such as `Category 2` in the selector, on the axis and
  in TalkBack. Vico requires a nonempty tick label. An unnamed series reads
  as `Series 1` by its position, and an unnamed slice by the position it
  was given, before slices are sorted.
- In a row that doesn't wrap, #262 round 4 can give a chart no width when a
  sibling takes it all (a long text, a full-width Card, another chart). #262
  round 5 lets a base component report its own content's minimum, and a
  chart will report the widest of its legend entries' and category labels'
  unbreakable minimums, with their padding (`ChartDrawingTest`'s row test
  waits for it).
- Select a category to bring it into view and read its individual values.
  A scrolling legend exposes each series or slice to TalkBack with a name,
  numeric value and checked state. Tapping it toggles visibility. At least
  one distinct name stays visible, including when slice labels repeat.
  These controls replace pointer hover and web tooltips. Selection and
  visibility restart when a new evaluated element replaces the drawing,
  and when the activity is recreated (turned, say): they are drawing state,
  not program state. A live program kept in a view model draws the same
  chart again after a turn, a trip to the background, the display sleeping,
  a lock and unlock (which keep the selection: nothing is recreated), a
  close and reopen that shows the same program, and any of these while a
  large chart is still being prepared (`ChartLifecycleTest`).
  A replacement appears when its model is ready.
  Numeric readouts use plain numbers, with scientific notation where needed.
- An incomplete element draws the data it already has. A chart with nothing
  to plot says so in text in its place, which TalkBack reads: "Grouped bar
  chart, no categories to draw", "Pie chart, no slices to draw", or, with
  categories and no series, "Grouped bar chart, 2 categories, no series to
  draw" above its category selector. A pie's summary counts what it draws:
  "Pie chart, 2 slices, 1 drawn" when a slice isn't positive, and "Pie
  chart, 1 slice, none drawn" in place of a blank canvas. Android has no
  query-loading skeleton here. Malformed tabular rows without cells read as
  empty rows. When a numeric conversion produces infinity, the chart reports
  it and keeps the original values accessible in the legend.
- All rows and series remain addressable. The library prepares each revision
  on a worker dispatcher, including value conversion, sorting, Vico models
  and pie angles. Only visible legend and category controls are composed.
  Contiguous zero runs in a line retain their endpoints and the zero points
  adjoining nonzero values. Bars with zero height need no rectangle.
  Values use a common scale before Vico converts their positions to pixels.
  The legend retains the unscaled values even when their difference is too
  small for a pixel.
- Vico normally caches two plot-sized bitmaps per line series. Here its line
  layer draws prepared series in succession using the same bitmap pair and
  shared axes. Grouped bars use their common width to compute each series'
  offset directly. Plot drawing still takes UI-thread work in proportion to
  what is drawn.

The input contracts above follow `genui-lib/Charts`, `genui-lib/helpers.ts`
and `components/Charts` at react-ui commit `47b9cae`. The single
`Chart(type, data, ...)` component belongs to the separate Intelligent UI
library.

**Size check.** The same fixture feeds the JVM live-program test and the
Android drawing test. Its 8,388,608-byte ASCII MCP envelope contains 4,096
chart rows (7,400,363 JSON bytes). The JVM test also presents an envelope
one byte larger, then moves bytes from the source note to the numeric cell
in the last row. It searches for the largest chart payload of that shape
the live program will publish whole and prints its size. The screen test scrolls to the last row and reads its
value, rejects any access to the supplied rows on the main looper, and logs
the longest main-looper heartbeat gap. These are fixture sizes. A device
measurement is pending.

## Deep and tall trees

Compose measures and places a tree by recursing through its layout nodes on
the main thread's stack. Stack, Card, CardHeader and Callout are each ONE
layout node with no layout modifier: padding, gaps, arrangement, wrapping and
the surface are that node's own work, rather than Material's `Card` (a
`Surface`'s `Box` and a `Column`, each with layout modifiers), which
overflowed the stack at 64 nested Cards. Every depth the core admits (128
levels) is drawn. Measured on the arm64 API 36 emulator (not on GitHub's
x86_64 one), with trees built past the core's maximum:

| Nesting | Draws | Runs out of stack |
|---|---|---|
| Card in Card | 256 levels | 300 |
| Stack in Stack | 256 | 400 |
| Card and Stack in turn | 256 | not reached at 256 |
| Card with an app wrapper adding one `Box` per level | 127 (also inside Scaffold and a LazyColumn) | 150 |

The core admits 128 levels. An app's wrapper or own component adds its nodes
to every level it wraps, so a heavier wrapper lowers the depth the app can
draw; no depth is capped and nothing is cut.

In an unbounded height (a scrolling column, a lazy list's item) nothing this
library draws is taller than half of the 16,777,215 pixels one Compose layout
may be (8,388,607): a long text, or a container whose items add up past it,
is drawn in a view of the window's height that scrolls itself, rather than
stopping the app. The half left over is room for what an app or a parent
puts around it. Nothing is cut.

### Narrower than its content

A container keeps the width it is given, and content wider than that spills
out of it, drawn and not clipped, as CSS's visible overflow: no react-ui
container (Card, Stack, Callout, CardHeader) nor react-lang's Renderer root
(a plain `div` with `position: relative`) sets `overflow`, and react-ui's
chat message is what clips it upstream (`overflow: hidden`). An item is never
given less than its minimum width: a text's widest run with no place to break
(a word), and a container's content side by side in a row or the widest of
it in a column, plus its padding. Upstream lets these shrink below their
content, and so does this library: a Card growing in a row (`flex: 1;
min-width: 0`), any container a column stretches (its width is the column's),
each down to its own padding and no further (CSS's `box-sizing: border-box`),
and a Tag, which cuts its label. So in Cards nested past a phone's width each
Card is as narrow as its padding and the text inside keeps its word's width,
one Card's padding further right at each level. ElementView adds no scroll and no clip:
what holds the overflow is the host's choice (a `horizontalScroll`, a clip).
A container reports at most its constraints, so a Compose parent places it
where it says, and the overflow hangs to the right of it (to the left in a
right-to-left layout).

The minimum widths are asked once per measure pass: the outermost container
measuring starts a pass, each container keeps its answer for the rest of it,
so a deep tree costs each level once.

What a person sees: past that height (about 3,500 screens of a 2,400-pixel phone), the
tall item is as tall as the window and its content scrolls inside it. A
swipe on it scrolls it, and once it reaches its first or last line a swipe
moves the list around it instead. TalkBack scrolls it with its scroll
actions, from the first character to the last.

## Long text

Text longer than 4,096 UTF-16 units, which a model can send up to the core's
program size limit, is not a Material `Text`: Compose lays a `Text` out on the
main thread, and one TextContent of 1,048,556 letters held it for 112 s on the
arm64 emulator (#258). It is laid out by Android's `StaticLayout` on a worker,
in pieces of at most 2,048 units, and only the lines in view are drawn. Every
character is laid out and drawn when scrolled to; nothing is cut and no limit
is added. What differs from a `Text`:

- The text appears a frame or more after it is shown, once its layout is
  ready; while a longer text is laid out the previous one stays, and a text
  that grows past 4,096 units while it streams keeps its short form drawn
  until its first long layout is ready.
- Its lines are laid out at the width it is given but never narrower than its
  widest unbreakable run (measured on the worker for every run, by ICU's line
  breaking, as Android breaks lines); given less, they spill out of it.
- Its font size, line height and letter spacing are resolved as a Material
  `Text` resolves them, in sp or em. A font that
  loads later (downloadable or resolved asynchronously) lays it out again.
- A piece ends at a line break where it can (`\r\n` stays whole); with none
  in reach, after a space that ends a character, and with none, at a
  character boundary. Only those last two start a line where wrapping might
  not have. Lines break greedily, not by Compose's paragraph strategy.
- A paragraph cut across pieces takes its direction once, from its first
  strong character, and every piece of it is laid out in that direction (an
  invisible left-to-right or right-to-left mark is laid out before it).
- Of the text style it uses the font family, weight and style, size, line
  height and letter spacing. It ignores `textAlign`, text decoration,
  `fontFeatureSettings`, shadow and `lineHeightStyle`; no base component sets
  them today, so this matters only to an app that changes the theme's styles.
- If Android fails to lay out a piece, that piece is shown as a line saying
  how many characters could not be laid out, in its place, and the rest is
  drawn; TalkBack still has the whole text.
- TalkBack is given the whole text, and Compose passes at most its first
  100,000 characters on to the accessibility service, as for any `Text`.
- It can't be selected, as no base text can.

A tree of very many elements is still composed and laid out on the main
thread, element by element; this covers one long text.

## Differences from upstream

Material 3 owns the pixels (ADR 0019); these are the differences in what is
shown, not in what a program means.

- **Markdown.** Upstream renders TextContent's `text` and Callout's
  `description` as Markdown. Material 3 has no Markdown text, and no Markdown
  library is among the spec's dependencies, so they are shown as plain text,
  as OpenUINative shows them.
- **Status colours.** Upstream's info, success and warning tints have no
  Material 3 role: the colour scheme's only status is `error`. Danger uses
  `errorContainer`, `onErrorContainer` and `error`; info, success and warning
  use fixed blue, green and amber with a light and a dark form, picked by the
  theme's surface; neutral uses `surfaceContainerHigh` and `outlineVariant`.
  TalkBack is told the status in words.
- **Callout's `visible`.** Upstream hides a callout whose `$visible` is false
  and sets it to false after 3 s. Writing a binding from a drawing comes with
  forms and inputs (#261); until then a callout is always shown, as in
  OpenUINative.
- **Stretching in a row.** Upstream's rows stretch every item to the row's
  height (`align-items: stretch`). Here the items keep their own heights and
  a Card's or Callout's surface is drawn down to the row's height, which is
  what the stretch shows; their content stays at the top, as upstream's does.
  Measuring every item twice (Compose's intrinsic sizes) would also stretch
  the bounds TalkBack reports, but it doubles the recursion a deep tree
  costs.
- **Shrinking in a row.** Upstream's flex items shrink together when a row
  is too narrow; here items that don't grow are given the room left in turn,
  as a Compose `Row` gives it, so a later one can get less.
- **Card padding.** Upstream's `card` variant has no padding (a 1 px clear
  border), `sunk` 18 px, `clear` 18 px at the sides only; here a Card has
  Material 3's 16 dp (4 dp for `clear`), so nested Cards run out of width
  sooner than upstream's, and their content spills sooner.
- **Spilled content and the next item.** A browser paints overflowing text
  above the next item's background; Compose draws the next item over what
  spilled into it, so a Card's or Callout's surface beside a Card that shrank
  in a row can cover the end of its content.
- **A text's minimum width.** A Material `Text` (4,096 units or fewer) gives
  Compose's own minimum width, the widest of its ten longest runs between
  break opportunities, so a shorter but wider run can be broken inside the
  word at a narrow width. A long text measures every run.
- **CardHeader's long word.** Upstream's header breaks a word too long for
  its width (`overflow-wrap: break-word`); here the word keeps its width and
  spills.
- **A Tag's label longer than 4,096 units** wraps instead of being cut with
  an ellipsis: one line that long would be laid out on the main thread.
- **Tag's icon** is drawn as its element is (the app's `Icon` component, or
  the fallback box); upstream draws the icon named, and OpenUINative leaves it
  out.
