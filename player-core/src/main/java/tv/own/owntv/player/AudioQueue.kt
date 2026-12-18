package tv.own.owntv.player

import tv.own.owntv.core.R

enum class AudioRepeat(val labelRes: Int) {
    OFF(R.string.common_off),
    ALL(R.string.audio_repeat_all),
    ONE(R.string.audio_repeat_one),
}

data class AudioQueue(val items: List<MediaMeta> = emptyList(), val index: Int = 0)

internal fun audioQueueNext(order: List<Int>, current: Int, repeat: AudioRepeat): Int? {
    if (current !in order) return null
    if (repeat == AudioRepeat.ONE) return current
    return order.getOrNull(order.indexOf(current) + 1)
        ?: order.firstOrNull().takeIf { repeat == AudioRepeat.ALL }
}
