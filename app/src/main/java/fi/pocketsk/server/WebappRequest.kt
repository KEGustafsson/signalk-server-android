package fi.pocketsk.server

/**
 * The server's stops so far, counted by [ServerStatus] as each state is published, for a screen
 * that does not hear of every one. Pure, so it is unit-tested.
 *
 * [rests] is how many times the server has come to rest, stopped or given up, and [stoppings] how
 * many times it began to stop, for a restart too. [restsAfterStopping] is [rests] as it was when
 * the last stopping ended, null when that ended in giving up.
 */
internal data class Stops(val rests: Int = 0, val stoppings: Int = 0, val restsAfterStopping: Int? = null) {
    /** The count once the server goes from [from] to [to]. */
    fun next(from: ServerState, to: ServerState): Stops {
        // A start that failed before it began goes from one rest to another: it counts too.
        val gaveUp = to is ServerState.Failed && to !== from
        val rests = if (gaveUp || (from.isActive && !to.isActive)) rests + 1 else rests
        val began = to is ServerState.Stopping && from !is ServerState.Stopping
        val ended = from is ServerState.Stopping && to !is ServerState.Stopping
        return Stops(
            rests = rests,
            stoppings = if (began) stoppings + 1 else stoppings,
            restsAfterStopping = if (ended) rests.takeUnless { to is ServerState.Failed } else restsAfterStopping,
        )
    }
}

/**
 * The webapp [name], asked for by a shortcut, a deep link or the Webapps card, to be opened once
 * the server answers. Pure, so it is unit-tested.
 *
 * It is dropped once the server has come to rest since ([rests] of [Stops], as it was then): a
 * server that gave up, or was stopped from the Dock, the tile or the notification, must not be
 * started again for it, nor the webapp open by surprise when the owner next starts the server.
 * The exception is one asked for while the server was stopping ([stopping], which stop that was):
 * it waits for that stop to be over, and starts the server then. A stop after that one drops it
 * like any other, whether or not the screen heard of either.
 */
internal data class WebappRequest(val name: String, val rests: Int, val stopping: Int?) {
    /** The request as it stands with the server in [state] after [stops], or null when it is dropped. */
    fun follow(state: ServerState, stops: Stops): WebappRequest? = when {
        stopping == null -> takeIf { stops.rests == rests }
        stops.stoppings != stopping -> null
        state is ServerState.Stopping -> this
        stops.restsAfterStopping == stops.rests -> copy(rests = stops.rests, stopping = null)
        else -> null
    }

    companion object {
        /** [name] asked for with the server in [state] after [stops]. */
        fun of(name: String, state: ServerState, stops: Stops) =
            WebappRequest(name, stops.rests, stops.stoppings.takeIf { state is ServerState.Stopping })
    }
}
