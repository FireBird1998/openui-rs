package dev.openui.compose

/**
 * An exactly 8 MiB ASCII MCP envelope. Its chart has 4096 rows and a numeric
 * string in every row, so preparing the plot reads over 7 MiB of cells.
 * The remaining bytes are the tool's source note, outside the plotted rows.
 */
internal fun largeChartResponse(extraCellBytes: Int = 0): String = buildString(8 shl 20) {
    append("""{"structuredContent":{"rows":[""")
    for (i in 0 until 4096) {
        if (i > 0) append(',')
        append("[\"Day$i\",\"")
        if (i == 4095) repeat(extraCellBytes) { append(' ') }
        append(i.toString().padStart(1792))
        append("\"]")
    }
    append("],\"note\":\"")
    repeat((8 shl 20) - length - 3) { append('x') }
    append("\"}}")
}
