package jp.tngm.sorayomi

import org.json.JSONArray
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

private val radarTimestamp = DateTimeFormatter.ofPattern("uuuuMMddHHmmss", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)

internal data class RadarFrame(
    val base: String, val valid: String, val baseTime: Instant, val validTime: Instant,
    val member: String,
)

internal fun radarFrames(entries: JSONArray, element: String): List<RadarFrame> =
    (0 until entries.length()).mapNotNull { index ->
        val item = entries.optJSONObject(index) ?: return@mapNotNull null
        val elements = item.optJSONArray("elements") ?: return@mapNotNull null
        if ((0 until elements.length()).none { elements.optString(it) == element }) return@mapNotNull null
        val base = item.optString("basetime")
        val valid = item.optString("validtime")
        fun time(value: String) = runCatching {
            require(value.length == 14)
            LocalDateTime.parse(value, radarTimestamp).toInstant(ZoneOffset.UTC)
        }.getOrNull()
        RadarFrame(base, valid, time(base) ?: return@mapNotNull null, time(valid) ?: return@mapNotNull null,
            item.optString("member", if (element == "rasrf") "" else "none"))
    }

internal fun showRadarGraph(width: Float, height: Float): Boolean = width >= 220f && height >= 105f

internal fun fillPrefecture(
    width: Int,
    height: Int,
    startX: Int,
    startY: Int,
    isLand: BooleanArray,
    isBorder: BooleanArray,
): BooleanArray {
    val size = width * height
    val filled = BooleanArray(size)
    if (width <= 0 || height <= 0 || startX !in 0 until width || startY !in 0 until height) return filled
    if (isLand.size < size || isBorder.size < size) return filled

    fun passable(index: Int): Boolean = isLand[index] && !isBorder[index]

    var seed = startY * width + startX
    if (!passable(seed)) {
        if (!isBorder[seed]) return filled
        var bestIndex = -1
        var bestDist2 = Int.MAX_VALUE
        for (radius in 1..16) {
            if (radius * radius >= bestDist2) break
            val minY = (startY - radius).coerceAtLeast(0)
            val maxY = (startY + radius).coerceAtMost(height - 1)
            val minX = (startX - radius).coerceAtLeast(0)
            val maxX = (startX + radius).coerceAtMost(width - 1)
            for (y in minY..maxY) {
                for (x in minX..maxX) {
                    val dy = y - startY
                    val dx = x - startX
                    if (maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != radius) continue
                    val idx = y * width + x
                    if (!passable(idx)) continue
                    val dist2 = dx * dx + dy * dy
                    if (dist2 < bestDist2) {
                        bestDist2 = dist2
                        bestIndex = idx
                    }
                }
            }
        }
        if (bestIndex < 0) return filled
        seed = bestIndex
    }

    val queue = IntArray(size)
    var head = 0
    var tail = 0
    filled[seed] = true
    queue[tail++] = seed

    while (head < tail) {
        val current = queue[head++]
        val x = current % width
        val y = current / width
        if (x > 0) {
            val next = current - 1
            if (!filled[next] && passable(next)) {
                filled[next] = true
                queue[tail++] = next
            }
        }
        if (x + 1 < width) {
            val next = current + 1
            if (!filled[next] && passable(next)) {
                filled[next] = true
                queue[tail++] = next
            }
        }
        if (y > 0) {
            val next = current - width
            if (!filled[next] && passable(next)) {
                filled[next] = true
                queue[tail++] = next
            }
        }
        if (y + 1 < height) {
            val next = current + width
            if (!filled[next] && passable(next)) {
                filled[next] = true
                queue[tail++] = next
            }
        }
    }
    return filled
}
