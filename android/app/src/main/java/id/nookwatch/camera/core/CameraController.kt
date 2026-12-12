package id.nookwatch.camera.core

/**
 * The privacy core of the camera unit, free of Android types so it runs in
 * JVM tests. It turns signaling, thermal and user events into effects:
 *
 * - With no viewer watching, nothing captures: camera, microphone and
 *   encoder are off and no PeerConnection exists.
 * - The first stream_start turns capture on; each viewer gets its own
 *   PeerConnection fed by the same camera and microphone tracks.
 * - At most [Protocol.MAX_VIEWERS] viewers; extra ones are refused.
 * - The last stream_stop, a revoke-all, a lost signaling link, a capture
 *   failure or a thermal cutoff closes every PeerConnection and stops capture.
 */
class CameraController(private val maxViewers: Int = Protocol.MAX_VIEWERS) {

    enum class Link { OFFLINE, CONNECTING, ONLINE }

    data class Viewer(val id: String, val name: String)

    data class State(
        val link: Link = Link.OFFLINE,
        val viewers: List<Viewer> = emptyList(),
        val capturing: Boolean = false,
        val thermal: ThermalLevel = ThermalLevel.NORMAL,
        val profile: Profile = Profile.NORMAL,
        val lastError: String? = null,
    ) {
        val live: Boolean get() = capturing && viewers.isNotEmpty()
    }

    sealed interface Event {
        data object Connecting : Event
        data object SignalingUp : Event
        data class SignalingDown(val reason: String) : Event
        data class StreamStart(val viewerId: String, val viewerName: String) : Event
        data class StreamStop(val viewerId: String, val last: Boolean) : Event
        data object RevokeAll : Event
        data class PeerFailed(val viewerId: String) : Event
        data class CaptureFailed(val reason: String) : Event
        data class Thermal(val level: ThermalLevel) : Event
    }

    sealed interface Effect {
        data class StartCapture(val profile: Profile) : Effect
        data object StopCapture : Effect
        data class OpenPeer(val viewerId: String) : Effect
        data class ClosePeer(val viewerId: String) : Effect
        data class ChangeProfile(val profile: Profile) : Effect
        data class Refuse(val viewerId: String, val reason: String) : Effect
        data object DisconnectSignaling : Effect
        data object ConnectSignaling : Effect
    }

    var state: State = State()
        private set

    fun handle(event: Event): List<Effect> {
        val out = mutableListOf<Effect>()
        val s = state
        state = when (event) {
            Event.Connecting -> s.copy(link = Link.CONNECTING)

            Event.SignalingUp -> if (s.thermal == ThermalLevel.CUTOFF) {
                out += Effect.DisconnectSignaling
                s.copy(link = Link.OFFLINE)
            } else {
                s.copy(link = Link.ONLINE, lastError = null)
            }

            is Event.SignalingDown -> shutdown(s, out).copy(link = Link.OFFLINE)

            is Event.StreamStart -> when {
                s.link != Link.ONLINE -> {
                    out += Effect.Refuse(event.viewerId, "signaling_offline")
                    s
                }
                s.thermal == ThermalLevel.CUTOFF -> {
                    out += Effect.Refuse(event.viewerId, "thermal_cutoff")
                    s
                }
                s.viewers.any { it.id == event.viewerId } -> {
                    // The viewer asked again (for example after a reload): renegotiate.
                    out += Effect.ClosePeer(event.viewerId)
                    out += Effect.OpenPeer(event.viewerId)
                    s
                }
                s.viewers.size >= maxViewers -> {
                    out += Effect.Refuse(event.viewerId, "viewer_limit_reached")
                    s
                }
                else -> {
                    var capturing = s.capturing
                    if (!capturing) {
                        out += Effect.StartCapture(s.profile)
                        capturing = true
                    }
                    out += Effect.OpenPeer(event.viewerId)
                    s.copy(viewers = s.viewers + Viewer(event.viewerId, event.viewerName), capturing = capturing)
                }
            }

            is Event.StreamStop -> {
                val remaining = s.viewers.filterNot { it.id == event.viewerId }
                if (remaining.size != s.viewers.size) out += Effect.ClosePeer(event.viewerId)
                if (event.last || remaining.isEmpty()) {
                    shutdown(s.copy(viewers = remaining), out)
                } else {
                    s.copy(viewers = remaining)
                }
            }

            Event.RevokeAll -> shutdown(s, out)

            is Event.PeerFailed -> {
                val remaining = s.viewers.filterNot { it.id == event.viewerId }
                if (remaining.size == s.viewers.size) {
                    s
                } else {
                    out += Effect.ClosePeer(event.viewerId)
                    if (remaining.isEmpty()) shutdown(s.copy(viewers = remaining), out) else s.copy(viewers = remaining)
                }
            }

            is Event.CaptureFailed -> shutdown(s, out).copy(lastError = event.reason)

            is Event.Thermal -> thermal(s, event.level, out)
        }
        return out
    }

    private fun thermal(s: State, level: ThermalLevel, out: MutableList<Effect>): State {
        if (level == s.thermal) return s
        val profile = Profile.forLevel(level)
        return when (level) {
            ThermalLevel.CUTOFF -> {
                val stopped = shutdown(s, out)
                if (s.link != Link.OFFLINE) out += Effect.DisconnectSignaling
                stopped.copy(thermal = level, profile = profile, link = Link.OFFLINE)
            }
            else -> {
                if (s.thermal == ThermalLevel.CUTOFF) {
                    out += Effect.ConnectSignaling
                } else if (s.capturing && profile != s.profile) {
                    out += Effect.ChangeProfile(profile)
                }
                s.copy(thermal = level, profile = profile)
            }
        }
    }

    /** Closes every PeerConnection, then stops capture. */
    private fun shutdown(s: State, out: MutableList<Effect>): State {
        s.viewers.forEach { out += Effect.ClosePeer(it.id) }
        if (s.capturing) out += Effect.StopCapture
        return s.copy(viewers = emptyList(), capturing = false)
    }
}
