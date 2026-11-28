import OpenUINative
import SwiftUI

/// Math draws its `tex` source, as upstream's `str(props.tex)` gives it, in
/// the monospaced system font at 1.12em. No byte of the source is dropped:
/// selection and Select All cover the whole source in both forms, as does
/// the block's Copy. Inline Copy is SwiftUI's own, tested only on a screen.
///
/// The block form uses Code's viewport (#171): a drawing surface the size of
/// the visible rectangle, one byte offset per row, horizontal checkpoints on
/// long rows, and selection by original byte offsets. It centers source that
/// fits and keeps 4 points of padding above and below.
///
/// The inline form is one native SwiftUI text, with no cap of its own. It is
/// bounded only by the session's limits on the program and its values. The
/// review of #185 measured an uncapped first draw of this view on an arm64
/// Mac (macOS 27.0.1, 600 × 400-point offscreen window; median of three fresh
/// processes, largest process peak RSS including a 69–71 MiB harness):
///
/// | Source | One line, inline in prose | Many lines, inline in prose |
/// | ---: | ---: | ---: |
/// | 16 KiB | 32.8 ms, 103.8 MiB | 120.8 ms, 111.2 MiB |
/// | 64 KiB | 64.4 ms, 177.8 MiB | 522.6 ms, 211.6 MiB |
/// | 256 KiB | 222.3 ms, 472.1 MiB | 1,918.9 ms, 603.8 MiB |
/// | 1 MiB | 774.4 ms, 1,651.5 MiB | 10,989.3 ms, 1,878.0 MiB |
///
/// One-line input repeats `x+y=z+`; many-line input repeats `x + y = z\n`.
/// The same review measured the earlier whole-string block at 336.8 ms and
/// 2,554.3 MiB for one 1 MiB line, which drew a blank frame, and 7,880.1 ms
/// and 2,171.0 MiB for 1 MiB of short lines; the viewport replaces it. Inline
/// rows that depend on the width are #251's work.
///
/// Like Code, rows longer than 256 bytes are shaped in 256-byte segments, so
/// combining marks, joined emoji and right-to-left runs that straddle a
/// segment boundary can draw incorrectly in the block form.
struct MathDrawing: View {
    let element: Element
    @Environment(\.intelligentTheme) private var theme
    @Environment(\.paragraphType) private var paragraph
    @Environment(\.font) private var font
    @Environment(\.fontResolutionContext) private var context
    @Environment(\.codePasteboards) private var pasteboards

    var body: some View {
        let tex = jsString(element.prop("tex"))
        let em = paragraph?.metrics.size ?? font?.resolve(in: context).pointSize ?? 16
        let ink = paragraph?.color ?? theme.ink
        if element.truthy("inline") {
            Text(verbatim: tex)
                .font(.system(size: em * 1.12))
                .fontDesign(theme.mono)
                .foregroundStyle(ink.color)
                .textSelection(.enabled)
                .textCase(nil)
                // Recreate the native selection view whenever its bytes change.
                .id(ExactText(text: tex))
                .frame(height: tex.isEmpty ? 0 : nil)
                .fixedSize(horizontal: false, vertical: true)
        } else {
            let pasteboards = pasteboards
            CodeBody(source: tex,
                     metrics: SourceMetrics(fontSize: em * 1.12, lineHeight: nil, inset: CGPoint(x: 0, y: 4), centered: true),
                     ink: ink,
                     write: { CodePasteboard.write($0, to: pasteboards.open(.general)) })
        }
    }
}
