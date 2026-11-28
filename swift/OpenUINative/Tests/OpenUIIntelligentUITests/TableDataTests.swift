// Table's cells, rows and alignment against upstream's lib/Table rule. The
// expected values are what upstream's own lines (NUMERIC, the column filter
// and toLocaleString) gave in Bun 1.3 for the same inputs.
@testable import OpenUIIntelligentUI
@testable import OpenUINative
import SwiftTestSupport
import Testing

private func table(columns: [PropValue], rows: [PropValue]) -> Element {
    Element(typeName: "Table", props: [
        Prop(name: "columns", value: .list(columns)),
        Prop(name: "rows", value: .list(rows)),
    ], partial: false, hasDynamicProps: false, statementId: nil)
}

private func badge(_ text: String) -> Element {
    Element(typeName: "Badge", props: [Prop(name: "text", value: .scalar(.string(text)))],
            partial: false, hasDynamicProps: false, statementId: nil)
}

private func scalar(_ value: JSONValue) -> PropValue { .scalar(value) }
private func text(_ value: String) -> PropValue { .scalar(.string(value)) }
private func number(_ value: Double) -> PropValue { .scalar(.number(value)) }

@Suite(NativeTestWatchdog()) struct TableDataTests {
    @Test(arguments: [
        ("0", true), ("12", true), ("1,234", true), ("1,234.56", true), ("-5", true), ("+5", true),
        ("−5", true), ("$5", true), ("€1.2k", true), ("£3M", true), ("¥10", true), ("₹1,00,000", true),
        ("$ 5", true), ("5 %", true), ("45%", true), ("1.2k", true), ("3K", true), ("4m", true),
        ("5M", true), ("6b", true), ("7B", true), ("8bn", true), ("- 5", true), ("5,,", true),
        ("5\u{a0}%", true), ("-$1.2bn", true), ("5 bn", true), ("5 k", true), ("\u{feff}5", true),
        ("5\u{2028}%", true), ("5 ", true),
        ("", false), ("5.", false), (".5", false), ("5.5.5", false), ("1e3", false), ("5bnn", false),
        ("5 kb", false), ("5%%", false), ("$-5", false), ("five", false), ("\u{663}", false),
        ("\u{ff15}", false), ("5  %", false), ("€€5", false), ("5Bn", false), ("1.2.3", false),
        ("$", false), ("5x", false), ("--5", false), ("5.%", false), ("1,2.", false), ("¢5", false),
        ("5 %%", false), ("$5k%", false), ("Infinity", false), ("NaN", false),
    ])
    func amountsFollowUpstreamsNumericPattern(input: String, matches: Bool) {
        #expect(TableData.isAmount(Array(input.utf16)) == matches)
    }

    @Test(arguments: [
        ("numbers", [number(1), number(2.5)], true),
        ("amounts", [text("$1.2k"), text("45%")], true),
        ("ignored empty markers", [number(1), text("n/a"), text("—"), text("–"), text("-"), text("N/A"),
                                   text(" - "), scalar(.null), text(""), text("  —  "), text("N/a")], true),
        ("only empty markers", [text("n/a"), text("-"), scalar(.null)], false),
        ("no rows", [], false),
        ("a word", [number(1), text("x")], false),
        ("a space is not empty", [number(1), text(" ")], false),
        ("a boolean", [number(1), scalar(.bool(true))], false),
        ("a component", [number(1), .element(badge("tag"))], false),
        ("a list", [number(1), .list([text("2")])], false),
        ("trimmed no-break spaces", [text("\u{a0}5\u{a0}")], true),
        ("two dashes", [text("--")], false),
        ("billions", [text("5 bn")], true),
        ("an em dash among numbers", [number(2), text("—")], true),
    ] as [(String, [PropValue], Bool)])
    func columnsAlignRightByUpstreamsRule(name: String, cells: [PropValue], right: Bool) {
        let data = TableData(element: table(columns: [text("A")], rows: cells.map { .list([$0]) }), path: "/")
        #expect(data.rightAligned == [right], "\(name)")
    }

    @Test func missingCellsAreIgnoredWhenAligning() {
        let data = TableData(element: table(columns: [text("A"), text("B")],
                                            rows: [.list([number(1)]), .list([number(2), text("x")])]), path: "/")
        #expect(data.rightAligned == [true, false])
        #expect(data.rows.map(\.cells) == [[.text("1")], [.text("2"), .text("x")]])
    }

    @Test(arguments: [
        (1234.5678, "1,234.57"), (0.005, "0.01"), (1.005, "1.01"), (-0.0, "-0"), (1e21, "1,000,000,000,000,000,000,000"),
        (0.1 + 0.2, "0.3"), (999.999, "1,000"), (-1234, "-1,234"), (1e-7, "0"), (123456789.125, "123,456,789.13"),
        (2.675, "2.68"), (-0.004, "-0"), (5e-324, "0"), (12345, "12,345"),
        (.infinity, "∞"), (-.infinity, "-∞"), (.nan, "NaN"),
    ] as [(Double, String)])
    func numbersPrintAsUpstreamsLocaleString(value: Double, printed: String) {
        #expect(TableData.numberText(value) == printed)
    }

    @Test func rowsThatAreNotListsAreDroppedAndExtraCellsAreNotDrawn() {
        let data = TableData(element: table(columns: [text("Name"), text("Score")], rows: [
            .list([text("Ada"), number(1234.5), text("extra"), .element(badge("extra"))]),
            text("not a row"), scalar(.null), .element(badge("not a row")),
            .list([text("Grace")]),
            .record([Prop(name: "Name", value: text("Linus"))]),
            .list([.element(badge("lead")), number(7)]),
        ]), path: "/children/0")
        #expect(data.columns == ["Name", "Score"])
        #expect(data.rows.map(\.index) == [0, 4, 6])
        #expect(data.rows.map(\.cells) == [
            [.text("Ada"), .text("1,234.5")],
            [.text("Grace")],
            [.element(path: "/children/0/rows/6/0"), .text("7")],
        ])
        #expect(data.elements.keys.sorted() == ["/children/0/rows/6/0"])
        #expect(data.elements["/children/0/rows/6/0"]?.typeName == "Badge")
    }

    @Test func cellsAndColumnsBecomeTextAsUpstreamsStringDoes() {
        let data = TableData(element: table(
            columns: [text("A"), number(1), scalar(.null), scalar(.bool(true)), .list([number(1), scalar(.null), number(2)]),
                      .record([])],
            rows: [.list([text("**bold**"), scalar(.null), scalar(.bool(false)), .list([number(1.5), text("x")]),
                          .record([]), number(3)])]
        ), path: "/")
        #expect(data.columns == ["A", "1", "", "true", "1,,2", "[object Object]"])
        #expect(data.rows.first?.cells == [.text("**bold**"), .text(""), .text("false"), .text("1.5,x"),
                                          .text("[object Object]"), .text("3")])
    }

    @Test func shortRowsHoldOnlyTheCellsTheInputHas() {
        let columns = (0..<2_000).map { text("C\($0)") }
        let rows = [PropValue](repeating: .list([]), count: 2_000) + [.list([number(1), text("x")])]
        let data = TableData(element: table(columns: columns, rows: rows), path: "/")
        #expect(data.rows.count == 2_001)
        #expect(data.rows.reduce(0) { $0 + $1.cells.count } == 2)
        #expect(data.rightAligned.count == 2_000)
        #expect(data.rightAligned.prefix(3) == [true, false, false])
    }

    @Test func missingOrMalformedPropsDrawNoTable() {
        let none = TableData(element: Element(typeName: "Table", props: [], partial: true, hasDynamicProps: false,
                                              statementId: nil), path: "/")
        #expect(none.columns.isEmpty && none.rows.isEmpty)
        let noColumns = TableData(element: table(columns: [], rows: [.list([text("a")])]), path: "/")
        #expect(noColumns.rows.map(\.cells) == [[]])
    }
}
