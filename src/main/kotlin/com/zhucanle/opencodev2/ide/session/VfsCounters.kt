package com.zhucanle.opencodev2.ide.session

internal data class VfsStats(val received: Long, val filtered: Long, val effective: Long)

/** Count completed listener callbacks, including before notifications, without retaining paths. */
internal class VfsCounters {
    private var filtered = 0L
    private var effective = 0L

    @Synchronized
    fun record(applied: Boolean) {
        if (applied) effective++ else filtered++
    }

    @Synchronized
    fun snapshot() = VfsStats(filtered + effective, filtered, effective)
}
