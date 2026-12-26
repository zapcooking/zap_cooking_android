package cooking.zap.app.viewmodel

/** A change a member asked for in a room. It's kept until it's done, or a page has shown why it isn't. */
data class RoomChange(
    val relayUrl: String,
    val groupId: String,
    val action: Action,
    /** Who it's about, for [Action.ROLE] and [Action.REMOVE]. */
    val target: String?,
    val state: State = State.UnderWay,
    /** Asks for the same again. */
    val tryAgain: () -> Unit,
) {
    enum class Action { JOIN, CREATE, DETAILS_OF_NEW, EDIT, INVITE, ROLE, REMOVE, LEAVE, DELETE }

    sealed interface State {
        data object UnderWay : State
        /** The relay never got it: no connection, or no login. */
        data object NotSent : State
        /** The relay never got it: the member or their signing app didn't sign it. */
        data object NotSigned : State
        data class Refused(val reason: String) : State
        /** The relay didn't answer, and its own record shows it wasn't made. */
        data object NotMade : State
        /** The relay didn't answer, and its record doesn't say. */
        data object Unknown : State
    }

    fun isSame(other: RoomChange) = relayUrl == other.relayUrl && groupId == other.groupId &&
        action == other.action && target == other.target
}

/** Whether this change is being made in a room now. */
fun List<RoomChange>.underWay(relayUrl: String, groupId: String, action: RoomChange.Action, target: String? = null) = any {
    it.state == RoomChange.State.UnderWay && it.relayUrl == relayUrl && it.groupId == groupId &&
        it.action == action && it.target == target
}
