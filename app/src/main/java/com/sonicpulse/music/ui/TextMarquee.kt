package com.sonicpulse.music.ui

import android.text.TextUtils
import android.widget.TextView

/**
 * The string each label was last armed for, so re-arming the same text is a no-op. Weak keys, so a
 * recycled view is never kept alive by this.
 */
private val armedFor = java.util.WeakHashMap<TextView, String>()

/**
 * Scroll a single-line label instead of cutting it off with an ellipsis.
 *
 * Song titles, artist credits and the home greeting are the places on these screens where the text is
 * longer than the column on purpose — a film credit like "DEVI SRI PRASAD (DSP) • MM KEERAVANI" is the
 * information rather than decoration, and "Good afternoon, Nimali" loses the part that makes it
 * personal. Truncating hides both, and the available width shifts with the user's font scale, so no
 * fixed cut-off point is ever right.
 *
 * TextView animates the marquee only while the view is focused or selected, and a programmatic setText()
 * does not restart it, so the flag is cleared and re-asserted once the new text has been measured —
 * without that, the first long title scrolls and every later one sits still. TextView creates its
 * marquee only when the text genuinely does not fit, so selecting a label that fits costs nothing: a
 * short title stays perfectly still instead of drifting under a thumb.
 */
fun TextView.startMarqueeOnOverflow() {
    if (!com.sonicpulse.music.ui.motion.Motion.enabled) {
        isSelected = false
        ellipsize = TextUtils.TruncateAt.END
        return
    }
    val shown = text?.toString().orEmpty()
    // Re-arming a marquee that is already scrolling this exact string restarts it from the beginning.
    // These labels are refreshed from player events and on every tab switch, so without this guard the
    // text would stutter at the left edge instead of running across the screen.
    if (armedFor[this] == shown && isSelected) return
    armedFor[this] = shown
    isSingleLine = true
    ellipsize = TextUtils.TruncateAt.MARQUEE
    marqueeRepeatLimit = Int.MAX_VALUE
    isSelected = false
    post { isSelected = true }
}
