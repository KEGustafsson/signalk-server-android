package fi.pocketsk

/**
 * The Wi-Fi lock modes the server's service holds (see SignalKService.acquireLocks, PLAN §6): low
 * latency, which only acts while the screen is on and the app in front, and below API 34 high
 * performance too, which keeps the radio out of power save with the screen off. Low latency is
 * from API 29 and the platform refuses its number on Android 8 and 9, so there only high
 * performance is asked for. API 34 deprecates high performance and turns it into a low-latency
 * lock, so there it adds nothing and is left out. The values are written out here rather than read
 * from the deprecated constant, and WifiLockModesTest pins them.
 */
object WifiLockModes {
    /** `WifiManager.WIFI_MODE_FULL_HIGH_PERF`. */
    const val FULL_HIGH_PERF = 3
    /** `WifiManager.WIFI_MODE_FULL_LOW_LATENCY`. */
    const val FULL_LOW_LATENCY = 4
    /** Android 10, where low latency arrives. */
    private const val API_29 = 29
    /** Android 14. */
    private const val API_34 = 34

    fun forSdk(sdk: Int): List<Int> = when {
        sdk < API_29 -> listOf(FULL_HIGH_PERF)
        sdk < API_34 -> listOf(FULL_LOW_LATENCY, FULL_HIGH_PERF)
        else -> listOf(FULL_LOW_LATENCY)
    }
}
