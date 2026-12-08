package house.homehub.telly

/** Where this TV is: what it's tuned to, on demand or in the guide. Shared by the player's parts. */
class Session {
    var lineup: Lineup? = null
    var index = 0 // in lineup.channels
    var tab = 0 // the view CH+ CH− go through, in lineup.tabs
    var previousIndex: Int? = null // Back while watching: the channel before this one
    var now: Now? = null // the channel's airing, as loaded
    var live = true
    var tuning = 0 // each tune's number: a slow answer for an older one is dropped
    var started = false
    var lastDriftCheck = 0L
    var demand: Demand? = null // playing on demand, not a channel
    var parked: Pair<Watchable, Long>? = null // on demand when Live took over: Back returns to it
    var parkedLast = false // it's the last thing left, so Back means it
    var guideOpen = false
    var before: Before? = null // what was playing when the guide opened
}

/** Where the TV was when the guide opened: Back returns there. */
data class Before(val index: Int, val live: Boolean, val position: Long, val playing: Boolean,
                  val onDemand: Pair<Watchable, Long>? = null)
