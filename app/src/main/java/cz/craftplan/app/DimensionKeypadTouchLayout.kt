package cz.craftplan.app

internal data class KeypadTouchCell(val paintedWidth: Int, val before: Int, val after: Int) {
    val touchWidth: Int get() = paintedWidth + before + after
}

/** Clear partition in integer pixels; odd-sized gaps still have exactly one owner at each pixel. */
internal fun splitKeypadTouchWidth(width: Int, gap: Int, count: Int): List<KeypadTouchCell> {
    require(width >= 0 && gap >= 0 && count > 0)
    val actualGap = if (count > 1) gap.coerceAtMost(width / (count - 1)) else 0
    val content = width - actualGap * (count - 1)
    val equalWidth = content / count
    val remainder = content % count
    return List(count) { index ->
        KeypadTouchCell(equalWidth + (if (index < remainder) 1 else 0),
            if (index == 0) 0 else actualGap / 2,
            if (index == count - 1) 0 else actualGap - actualGap / 2)
    }
}
