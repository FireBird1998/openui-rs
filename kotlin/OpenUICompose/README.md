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

| `Button(label, action, variant, type, size)` | Material 3's filled `Button` (`primary`, the default, and any unknown word), `OutlinedButton` (`secondary`) or `TextButton` (`tertiary`, and upstream's alias `ghost`); `type` `destructive` draws it in the theme's error colours (a filled button on `error` with `onError`; an outlined or text one in `error`). `size` sets its least height and label: `extra-small` 28 dp in `labelSmall`, `small` 32 dp in `labelMedium`, `medium` (the default) Material's 40 dp and `large` 48 dp in `labelLarge`; Material keeps every one's touch target at 48 dp |
| `Buttons(buttons, direction)` | its buttons 12 dp apart, the full width it is given: a row that wraps (`row`, the default) or a column whose buttons are as wide as it, as upstream's `openui-buttons` |
| `Tabs(items)` of `TabItem(value, trigger, content)` | a Material 3 `PrimaryScrollableTabRow` of the items that have a value, each a `Tab` (TalkBack's tab role and selected state) with its trigger in `titleSmall`, and under it the shown tab's content, a column 16 dp apart with 16 dp around it; no items draws nothing; an item that isn't a TabItem makes the Tabs the fallback, as OpenUINative's |
| `Table(columns)` of `Col(label, data, type)` | column-oriented, as upstream's: each Col's `data` is one value a row (a value that isn't a list is one row); headers in `bodySmall` in `onSurfaceVariant`, cells in `bodySmall` on one line, every other row tinted, inside an outlined box (`outlineVariant`, 16 dp corners) that scrolls sideways when the table is wider; ten rows a page, with "Previous page" and "Next page" buttons and "page / pages" when there are more; TalkBack is told it is a table of rows and columns, the headers as headings; right to left, its first column is on the right, as a browser's table in a `dir="rtl"` page (react-ui sets no direction on it). A table whose columns add up past what one Compose layout can be (2^24 - 1 pixels), or whose rows do in an unbounded height, is the window's size on that side and scrolls itself through all of it, as a tall container does; nothing is cut |

### Clicks, and when a control is disabled

A Button's click is the live program's `click`, with the Form it is drawn in:
a primary button whose action sends something away checks that form's
fields first and, when one breaks a rule, runs nothing and hands the errors
to the form drawing for its fields to show (`Controls.kt`, the contract the
Form drawing keeps). A Button is disabled while the live program
`isBlocked` (streaming, or a response bundle that hasn't settled), as
upstream's `disabled={isStreaming}`, so a person never meets a Blocked
refusal; and while its own click is still running, so one press runs one
action (a difference, below). Drawn with no live program
(`ElementView(element)` on its own) it is enabled, as OpenUINative's, and a
tap does nothing: nothing is sent, no host event reaches the app and no
failure is kept, as OpenUINative's action returns when it has no live
program. A refusal of a click (a drawing a new program replaced, a disposed
live program) is kept in `LiveProgram.failure` (public, `OpenUIException?`,
the Kotlin form of OpenUINative's `failure`), not thrown into the app. A
click whose form check is still running when its button leaves the screen
is cancelled with it and runs nothing; one that has begun its turn in the
core finishes (ADR 0020).

A Tabs records the tab it shows with the live program whenever it is drawn,
so a form's check walks only the fields a person can see, as upstream's
(an inactive tab is unmounted, so its fields aren't checked); when it shows
no tab, none of its tabs' fields are checked, and when it leaves the screen
nothing is recorded, so every tab's are. Which tab is shown is upstream's
`TabsRenderer` rule: until the person picks a tab, the last tab whose
content grew since it was last drawn; so while a response streams the tab
being written is shown, and a Tabs drawn whole at once shows its **last**
tab (upstream's two effects both run on its first render, and the second,
which picks the last tab that grew from nothing, wins). Once a tab is
picked it stays, whatever arrives. Measured against react-ui 0.18.1 in
headless Chrome 158 and Firefox 159 (issue #312) and pinned by the device
tests: (a) a three-tab program drawn at once shows the last tab; (b)
streamed a statement a line, a tab is selected on the line that adds it,
before its content arrives (a content list of references not yet defined is
empty, and `"[]"` counts as growth), ending on the last; (c) after a person
picks a tab, later growth in other tabs doesn't move it.

What a Tabs remembers (the pick, and the sizes it compares) and a Table's
page belong to its place in the tree, its `Element.path`, as upstream's
React state belongs to the component's place (react-lang keys a list's
items by index; read from the source, not measured in a browser). A new
program with the Tabs at the same path keeps them: with a tab removed, the
pick stays, and when the picked tab is the one removed no tab is shown (no
trigger selected, no panel) until the person picks one, as Radix shows
nothing for a value no tab has. A Tabs or Table at another path (an item put
before it, say) starts afresh, so a Tabs drawn whole shows its last tab
again. Upstream also starts afresh when a component above it changes at the
same path (a Stack becoming a Card); here only the path counts. The pick,
and a table's page, survive the activity being recreated; a tab or table
that leaves the screen (on a tab not shown) starts afresh when drawn again,
as upstream's unmounted ones do.

A Callout's variant is drawn as upstream maps it (genui-lib
`Callout/index.tsx`): info, warning, success and neutral as named, "error"
with the warning look, and an unknown word or none as info. A TextCallout's
and a Tag's word is drawn as named, neutral when absent or unknown.

An empty title or description (Callout, TextCallout, CardHeader's subtitle and
title) is left out, as upstream leaves out a value that isn't truthy (`title &&`).

A text that wasn't evaluated (its expression failed or was cut) is shown as
its expression, in italics in `onSurfaceVariant`, as OpenUINative shows it.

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

The rule is CSS's: CSS Flexible Box Layout Level 1, section 4.5 (Automatic
Minimum Size of Flex Items) gives a flex item that is not a scroll container
`min-width: auto` along a row, its content-based minimum, which is its
min-content (CSS Box Sizing Level 3, section 5). The library asks that only
of what it draws itself: every component it draws carries a kind that tells
its container what it is (text, a container, a Tag). An app's own component,
a defined composable or an app's fallback is a layout the library doesn't
own and is never asked (Compose refuses intrinsic sizes of a layout that
subcomposes, such as a `LazyRow` or a `BoxWithConstraints`), so it is
treated as CSS treats a scroll container: its minimum width is 0.

**Behind an app's wrapper** (`ElementDrawing.wrapper`), the item is still
the library's element: its kind and minimum width are worked out from the
element itself, with Compose's own text measurement, never asked of the
wrapper, so each element is given what it is given unwrapped. They are
worked out in the same measure, once per element and per tree, and kept only
for the tree shown and the inputs text is measured with (font scale,
typography, letter spacing, fonts, including one that loads late, and layout
direction); a new tree or any of those changing works them out again.

### Taller than its host

A column never gives its child less than its own content height: CSS sets
`min-height: auto` along a column's main axis by the same section 4.5, as it
sets `min-width: auto` along a row's. So in a host that doesn't scroll (a
fixed height, a window the keyboard has shrunk) nothing is squeezed: the
column reports the height it is given, its children past its bottom are
drawn there, not clipped, and the host decides whether that scrolls. In a
host that scrolls nothing changes: every child is measured in an unbounded
height, as before.

In a host that doesn't scroll every child is measured with the larger of
the room left and the tallest Compose's `Constraints` can hold at its width,
asked of Compose itself: 262,142 px at a phone's width, because
`Constraints` packs its four bounds into 64 bits and a width under 8,191 px
leaves the height 18 bits, stored plus one so 0 can mean unbounded
(2^18 - 2). The library's own content is almost always shorter, so it gets
its content height. The library can't ask an app's component its height (see
above), so that bound is its height at most: never the room left, which
would squeeze it, and never an unbounded height, which Compose refuses for a
vertical scroller such as a `LazyColumn` ("measured with an infinity maximum
height constraints").

The library bounds every size it hands to Compose in a normal host. A host
that sizes the drawing by `IntrinsicSize`, with content or minimum sizes at
Compose's own limits, can still meet Compose's limit (#454).

### Limits

- **Anything a wrapper adds squeezes or moves the content.** The element is
  given its own minimum, and what the wrapper takes out of that comes off the
  content: padding squeezes it by exactly the padding; a fixed width or a
  sibling node (a `Spacer`) is the wrapper's own layout; a `Box`, which passes
  loose constraints on, un-stretches content a column stretches. Text given
  less than its minimum breaks inside its box, never past it. A wrapper that
  draws the content twice side by side gives the second copy what is left,
  possibly nothing; an empty wrapper (`Box {}`) draws nothing.
- **A Tabs behind a wrapper takes its last tab's minimum.** Its minimum
  width is its shown panel's (upstream mounts only the shown tab's content),
  but behind an app's wrapper the minimum is worked out from the element
  alone, which doesn't record the tab a person picked: it is the panel the
  Tabs shows when drawn whole, its last tab's, even after a person picks
  another tab. Unwrapped, the Tabs' own node reports the shown panel's.
- **The library's own content taller than the bound** (262,142 px on a
  phone) in a column that doesn't scroll is not drawn as CSS draws it: the
  column item stops at the bound, so what follows it is drawn over its
  overflow, and a single text taller than the bound is cut there with no
  notice. #426 tracks it (its test is kept aside until then).
- **A word wider than 262,142 px** in a text of 4,096 units or fewer (a
  Material `Text`) breaks inside itself. That is the widest a width can be
  in Compose's `Constraints` (2^18 - 2, the same platform bound as the height
  above, sideways), so a row that widens an item to its minimum gives such
  a word that width, and its lines break inside the word, where CSS would
  lay it out on one line and let it spill. It takes about 2,950 W's at a
  100 px font. A longer text never gets there this way: it works its
  minimum out from pieces of at most 2,048 units, each starting a line.
  Nothing is cut: every character is laid out, and `WideWordTest` samples
  ink along every line. #426 tracks it with the height.
- **An app component taller than the bound** (262,142 px on a phone) in a
  column that doesn't scroll is laid out at the bound: what its own layout
  does with less is its own (a Compose `Column` gives its last children
  nothing). Never a crash. An app could one day declare that a component is
  not a scroller (#268).
- **What is below a long text may move once.** Before a long text's worker
  answers, its height is worked out from its length and width alone, so what
  is below it is placed near where it will be; when its layout arrives, it
  moves once. A text of 4,096 units or fewer is measured in the frame it is
  shown and nothing moves.
- **Hidden ink under the next Card (until #317).** A row's content that
  overflows a growing Card lies under the next Card's opaque surface (tree 1:
  the third word under the second Card), the same with or without a wrapper.
  CSS paints it the same way: flex items paint atomically, as inline blocks
  do, in order-modified document order (CSS Flexible Box Layout Level 1,
  section 4.3), so a later item, its background included, paints over an
  earlier item's overflow. Upstream shows the word only because its default
  Card is transparent (react-ui's default `card` variant has no surface); a
  later `sunk` Card, which has one, covers it there too. #317 removes the
  default Card's surface, and the tests ask for that ink again then.
- **Scale and rotate.** A wrapper that scales or rotates draws outside the
  box by the app's choice; the layout is the unscaled one.
- **An empty `Box {}` wrapper** draws nothing of the element.
- **A `LazyColumn` in a host that scrolls**, as an app's component or a
  wrapper, is measured in an unbounded height and Compose refuses it, as it
  refuses a `LazyColumn` in any scrolling `Column`.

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
- Its minimum width, its widest unbreakable run, is measured on the worker
  for every run (by ICU's line breaking, as Android breaks lines), never on
  the main thread, and told to its container, which gives it at least that,
  behind an app's wrapper too. Its lines are laid out at exactly the width it
  is given: given less all the same (a wrapper's own width), they break
  inside words, inside its box. Until its worker answers it has its short
  form's minimum when it grew from one, and 0 otherwise.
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
- **Spilled content and the next item.** A later item is drawn over what
  an earlier one spilled into it, as a browser paints flex items (atomically,
  in order-modified document order: CSS Flexible Box Layout Level 1, section
  4.3), so a Card's or Callout's surface beside a Card that shrank in a row
  covers the end of its content. Upstream's default Card has no surface, so
  there a default Card covers nothing; here it does until #317.
- **A text's minimum width.** A Material `Text` (4,096 units or fewer) gives
  Compose's own minimum width, the widest of its ten longest runs between
  break opportunities, so a shorter but wider run can be broken inside the
  word at a narrow width. A long text measures every run.
- **CardHeader's long word.** Upstream's header breaks a word too long for
  its width (`overflow-wrap: break-word`); here the word keeps its width and
  spills.
- **A Tag's label longer than 4,096 units** wraps instead of being cut with
  an ellipsis: one line that long would be laid out on the main thread.
- **A Button is disabled while its own click runs.** Upstream's button
  stays enabled, but its form check runs synchronously inside the click
  handler, so the click has returned before a second one can arrive. Here
  the check runs off the main thread (a form's patterns are matched on the
  library's thread), so the button is disabled until its click returns;
  otherwise a second tap could start a second submit while the first is
  still being checked. A double tap sends once.
- **Button sizes and colours.** Upstream's four sizes and its accent and
  destructive tokens have no Material 3 equivalent; the sizes are the
  heights and label styles in the table above, the accent is the theme's
  `primary`, and destructive is the theme's `error`.
- **Tab triggers** are Material 3 tabs under a primary indicator, not
  upstream's segmented pills; a trigger is never cut with an ellipsis
  (upstream cuts one past 232 px), so a long one makes its tab wider and the
  row scrolls.
- **Table loading skeleton.** Upstream draws a placeholder table while a
  query is loading and the table has no rows; queries come with the tool
  provider driver (#81), so until then an empty table is drawn as its
  headers.
- **Col `type`** is not drawn by upstream's Table (it reads only `label` and
  `data`), so it isn't here; OpenUINative right-aligns `number` columns and
  draws `action` cells of its own `rows` form, which upstream doesn't have.
- **A Card in a table cell** (or any element) is as wide as its own
  content: each cell is measured once at an unbounded width and its column
  is as wide as its widest cell, so nothing in a cell spills. Upstream's
  block in a `<td>` stretches to its column's width; that would need each
  cell's intrinsic width, which the library doesn't ask of a layout it
  doesn't own (an app's component may subcompose).
- **A Table in a host with a bounded height** (no scrolling parent) is laid
  out at that height: it reports at most the height it is given, and rows
  past it are placed beyond it, where the host draws or clips them. The
  table scrolls itself vertically only in an unbounded height, and only
  once its rows add up past what one Compose layout can hold; below that,
  rows past the host's height are the host's to make reachable, by drawing
  the table in a scrolling column or list. Sideways the table always
  scrolls (inside its own box), and itself past Compose's bound.
- **A table cell's long text.** A cell's text up to 4,096 units is on one
  line, as upstream's `nowrap`; a longer one is laid out off the main
  thread (see Long text), which wraps it at the window's width.
- **Tag's icon** is drawn as its element is (the app's `Icon` component, or
  the fallback box); upstream draws the icon named, and OpenUINative leaves it
  out.
