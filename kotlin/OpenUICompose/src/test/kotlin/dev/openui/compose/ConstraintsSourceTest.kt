package dev.openui.compose

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Compose's `Constraints` pack four sizes into 64 bits, and a width and a
 * height that don't fit together throw when built ("Can't represent a width
 * of ... and height of ..."): #262 met it with a wide word, a wide Card floor
 * and an intrinsic width a host turned into `Constraints.fixedWidth`. So the
 * rule is simple: NO `Constraints` is built anywhere in the library's source
 * outside `Fit.kt`, whose helpers fit them (`fitConstraints`) and cap the
 * intrinsic sizes the library reports. This reads every source file and
 * fails on any construction outside `Fit.kt`: the constructor, plain or
 * qualified; an import of `Constraints` under another name (an alias would
 * hide the constructor); `Constraints.fixed`, `fixedWidth`, `fixedHeight`,
 * `fitPrioritizingWidth` and `fitPrioritizingHeight`; and `copy(...)` with
 * bounds. Constant arguments are no exception: `Constraints(8192, 8192, 0,
 * 262142)` throws as surely as a computed pair.
 *
 * What it is: a text scan that catches the direct forms of building
 * `Constraints` outside `Fit.kt`. It is not a proof: Kotlin has other ways
 * to build one that it doesn't see, and review covers the rest (#454 lists
 * the forms it misses).
 */
class ConstraintsSourceTest {
    /** The library's sources: the JVM tests run in the module's folder. */
    private val root = File("src/main/kotlin")
    private val sources = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /** The one file allowed to build Constraints. */
    private val helperFile = "Fit.kt"

    @Test
    fun noConstraintsAreBuiltOutsideTheHelpersFile() {
        assertTrue("found the library's sources in ${root.absolutePath}", sources.any { it.name == "Flex.kt" } && sources.any { it.name == helperFile })
        val found = sources.filter { it.name != helperFile }.flatMap { file ->
            constructionsIn(file.readText()).map { "${file.name}:${it.first}: ${it.second}" }
        }
        assertTrue(
            "Constraints built outside $helperFile; use fitConstraints (or the intrinsic caps) there instead:\n" + found.joinToString("\n"),
            found.isEmpty(),
        )
    }

    /** Each bypass round 7's review named, and the forms already caught, found by the scanner; what isn't a construction, not. */
    @Test
    fun theScannerFindsEveryFormOfConstruction() {
        val cases = mapOf(
            "the constructor" to "val a = Constraints(0, width, 0, height)",
            "the constructor, multiline" to "val a = Constraints (\n  minWidth = floor,\n  maxWidth = floor,\n)",
            "an import alias" to "import androidx.compose.ui.unit.Constraints as C",
            "the fully qualified constructor" to "val a = androidx.compose.ui.unit.Constraints(0, w, 0, h)",
            "fixed" to "val a = Constraints.fixed(w, h)",
            "fixedWidth" to "val a = Constraints.fixedWidth(w)",
            "fixedHeight" to "val a = Constraints.fixedHeight(h)",
            "fitPrioritizingWidth" to "val a = Constraints.fitPrioritizingWidth(0, w, 0, h)",
            "copy with computed bounds" to "val a = constraints.copy(maxWidth = w, maxHeight = h)",
            "copy with positional bounds" to "val a = constraints.copy(0, w)",
            "a literal invalid pair" to "val a = Constraints(8192, 8192, 0, 262142)",
        )
        for ((name, code) in cases) assertEquals("$name is found: $code", 1, constructionsIn(code).size)
        val allowed = """
            import androidx.compose.ui.unit.Constraints
            fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult = TODO()
            val a = fitConstraints(0, width, 0, height)
            val b = if (w == Constraints.Infinity) 0 else w
            val c = constraints.constrainWidth(w)
            val d = element.copy(name = "x")
            // Constraints(width, height) in a comment
            /* Constraints.fixedWidth(w) in a block */
            val e = "Constraints(1, 2) in a string"
        """.trimIndent()
        assertEquals("none of these builds Constraints", emptyList<Pair<Int, String>>(), constructionsIn(allowed))
    }

    /** Each construction of `Constraints` in [source]: its line and the code. Comments and string literals are skipped. */
    private fun constructionsIn(source: String): List<Pair<Int, String>> {
        val code = stripCommentsAndStrings(source)
        val patterns = listOf(
            // The constructor, plain or qualified (androidx.compose.ui.unit.Constraints(...)).
            Regex("""(?<!\w)Constraints\s*\("""),
            // An import of Constraints under another name, which hides the constructor.
            Regex("""import\s+[\w.]*\bConstraints\s+as\s+\w+"""),
            // Constraints' own factories.
            Regex("""(?<!\w)Constraints\s*\.\s*(fixed|fixedWidth|fixedHeight|fitPrioritizingWidth|fitPrioritizingHeight)\s*\("""),
            // copy(...) with bounds: named, or on a receiver named for constraints.
            Regex("""\.\s*copy\s*\(\s*(minWidth|maxWidth|minHeight|maxHeight)\s*="""),
            Regex("""(?i)constraints\w*\s*\.\s*copy\s*\("""),
        )
        val found = sortedMapOf<Int, String>()
        for (pattern in patterns) {
            pattern.findAll(code).forEach { match ->
                val line = code.substring(0, match.range.first).count { it == '\n' } + 1
                val text = code.lines()[line - 1].trim()
                // One finding per place: a copy on a constraints receiver with named bounds counts once.
                if (found.none { it.key == line }) found[line] = text
            }
        }
        return found.map { it.key to it.value }
    }

    /** [source] with its comments and string literals blanked out, keeping its line breaks so line numbers stay. */
    private fun stripCommentsAndStrings(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> while (i < source.length && source[i] != '\n') i++
                source.startsWith("/*", i) -> {
                    val close = source.indexOf("*/", i + 2).let { if (it < 0) source.length else it + 2 }
                    source.substring(i, close).forEach { if (it == '\n') out.append('\n') }
                    i = close
                }
                source.startsWith("\"\"\"", i) -> {
                    val close = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                    source.substring(i, close).forEach { if (it == '\n') out.append('\n') }
                    out.append("\"\"")
                    i = close
                }
                // A character literal ('"', '\n', '\''), kept whole so its quote opens no string.
                source[i] == '\'' && i + 2 < source.length && (source[i + 1] == '\\' || source[i + 2] == '\'') -> {
                    val close = if (source[i + 1] == '\\') source.indexOf('\'', i + 3) else i + 2
                    out.append("' '")
                    i = close + 1
                }
                source[i] == '"' -> {
                    var close = i + 1
                    while (close < source.length && source[close] != '"' && source[close] != '\n') close += if (source[close] == '\\') 2 else 1
                    out.append("\"\"")
                    i = (close + 1).coerceAtMost(source.length)
                }
                else -> out.append(source[i++])
            }
        }
        return out.toString()
    }
}
