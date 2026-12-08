package org.rideintercom.link

internal const val RIDER_NAME_MAX_BYTES = 64

internal fun normalizeRiderName(input: String): String {
    val clean = StringBuilder()
    val points = input.trim().codePoints().iterator()
    var remaining = RIDER_NAME_MAX_BYTES
    while (points.hasNext()) {
        val point = points.nextInt()
        if (Character.isISOControl(point) || point in 0xD800..0xDFFF ||
            point in 0x2028..0x202E || point in 0x2066..0x2069) continue
        val value = String(Character.toChars(point))
        val size = value.toByteArray(Charsets.UTF_8).size
        if (size > remaining) break
        clean.append(value)
        remaining -= size
    }
    return clean.toString().trim()
}
