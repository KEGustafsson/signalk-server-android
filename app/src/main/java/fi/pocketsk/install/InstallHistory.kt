package fi.pocketsk.install

/**
 * What has been installed on this phone, and what happened to it: `files/sk/install-history.json`,
 * shown in the Dock's Updates card (docs/PLAN.md §5.2, §8.1). Its other job is to remember the
 * versions that failed their health gate, so the same broken release is not promoted again
 * unasked.
 *
 * Pure: the rules are unit-tested here, and [InstallManager] reads and writes the file.
 */
internal data class InstallHistory(val entries: List<Entry> = emptyList()) {

    enum class Outcome {
        /** Installed, passed the smoke test and made live. */
        PROMOTED,

        /** The install or the smoke test failed; the live slot was not touched. */
        FAILED,

        /** Taken back by hand ("Rollback to …"): nothing says the version is broken. */
        ROLLED_BACK,

        /** Taken back by the health gate after promotion: this version does not run here. */
        BAD,
    }

    /** One install or rollback. [at] is wall-clock milliseconds; [detail] is shown as it is. */
    data class Entry(
        val at: Long,
        val version: String,
        val slot: String,
        val source: String,
        val outcome: Outcome,
        val detail: String? = null,
    )

    /**
     * Whether [version] does not run on this phone, by the last word on it. One the health gate
     * took back and the owner put in place again is good until the gate takes it back once more:
     * it may be the only version to go back to when the next one fails.
     */
    fun isBad(version: String): Boolean =
        entries.lastOrNull { it.version == version && (it.outcome == Outcome.BAD || it.outcome == Outcome.PROMOTED) }?.outcome == Outcome.BAD

    /** Newest first, as the Updates card lists them. */
    val newestFirst: List<Entry> get() = entries.sortedByDescending { it.at }

    /** This history with [entry] added, the oldest dropped beyond [MAX_ENTRIES]. */
    operator fun plus(entry: Entry): InstallHistory = InstallHistory((entries + entry).takeLast(MAX_ENTRIES))

    companion object {
        /**
         * Enough for a few years of upgrades; a bad version older than this may be offered
         * again, which is what anyone would expect of a release that old.
         */
        const val MAX_ENTRIES = 100

        /**
         * What going back from [from] to [to] says of [from]: that it is bad here when its health gate
         * [failed], unless both slots hold the same version, which then runs well from the other.
         */
        fun goingBack(failed: Boolean, from: String?, to: String): Outcome = if (failed && from != to) Outcome.BAD else Outcome.ROLLED_BACK
    }
}
