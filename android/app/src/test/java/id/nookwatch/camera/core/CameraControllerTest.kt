package id.nookwatch.camera.core

import id.nookwatch.camera.core.CameraController.Effect
import id.nookwatch.camera.core.CameraController.Event
import id.nookwatch.camera.core.CameraController.Link
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraControllerTest {

    private fun online(): CameraController = CameraController().apply {
        handle(Event.Connecting)
        handle(Event.SignalingUp)
    }

    private fun assertIdle(c: CameraController) {
        assertFalse("capture must be off", c.state.capturing)
        assertTrue("no viewer", c.state.viewers.isEmpty())
        assertFalse(c.state.live)
    }

    @Test
    fun startsIdleWithCameraOff() {
        val c = CameraController()
        assertIdle(c)
        assertEquals(Link.OFFLINE, c.state.link)
        assertEquals(listOf<Effect>(), c.handle(Event.Connecting))
        assertEquals(Link.CONNECTING, c.state.link)
        assertEquals(listOf<Effect>(), c.handle(Event.SignalingUp))
        assertEquals(Link.ONLINE, c.state.link)
        // Signaling alone never opens the camera.
        assertIdle(c)
    }

    @Test
    fun fullLifecycleIdleLive1Live2RejectThirdStopOneStopLast() {
        val c = online()

        // idle -> live 1: capture starts before the first PeerConnection.
        assertEquals(
            listOf(Effect.StartCapture(Profile.NORMAL), Effect.OpenPeer("v1")),
            c.handle(Event.StreamStart("v1", "iPhone Ibu")),
        )
        assertTrue(c.state.live)
        assertEquals(1, c.state.viewers.size)

        // live 1 -> live 2: same source, second PeerConnection, no second capture.
        assertEquals(listOf(Effect.OpenPeer("v2")), c.handle(Event.StreamStart("v2", "Tablet Ayah")))
        assertEquals(listOf("v1", "v2"), c.state.viewers.map { it.id })

        // Third viewer refused, state unchanged.
        assertEquals(
            listOf(Effect.Refuse("v3", "viewer_limit_reached")),
            c.handle(Event.StreamStart("v3", "Laptop")),
        )
        assertEquals(2, c.state.viewers.size)

        // stop one: only that PeerConnection closes, camera stays on.
        assertEquals(listOf(Effect.ClosePeer("v1")), c.handle(Event.StreamStop("v1", last = false)))
        assertTrue(c.state.capturing)
        assertEquals(listOf("v2"), c.state.viewers.map { it.id })

        // stop last: PeerConnection closes, then capture stops.
        assertEquals(
            listOf(Effect.ClosePeer("v2"), Effect.StopCapture),
            c.handle(Event.StreamStop("v2", last = true)),
        )
        assertIdle(c)
        assertEquals(Link.ONLINE, c.state.link)
    }

    @Test
    fun lastFlagFromServerStopsEverythingEvenIfLocalListDisagrees() {
        val c = online()
        c.handle(Event.StreamStart("v1", "a"))
        c.handle(Event.StreamStart("v2", "b"))
        val fx = c.handle(Event.StreamStop("v1", last = true))
        assertEquals(listOf(Effect.ClosePeer("v1"), Effect.ClosePeer("v2"), Effect.StopCapture), fx)
        assertIdle(c)
    }

    @Test
    fun stopForUnknownViewerWhileIdleDoesNothing() {
        val c = online()
        assertEquals(listOf<Effect>(), c.handle(Event.StreamStop("ghost", last = true)))
        assertIdle(c)
    }

    @Test
    fun revokeAllStopsCameraAndEveryPeer() {
        val c = online()
        c.handle(Event.StreamStart("v1", "a"))
        c.handle(Event.StreamStart("v2", "b"))
        assertEquals(
            listOf(Effect.ClosePeer("v1"), Effect.ClosePeer("v2"), Effect.StopCapture),
            c.handle(Event.RevokeAll),
        )
        assertIdle(c)
        // Revoke-all while idle is harmless.
        assertEquals(listOf<Effect>(), c.handle(Event.RevokeAll))
    }

    @Test
    fun signalingErrorStopsCamera() {
        val c = online()
        c.handle(Event.StreamStart("v1", "a"))
        val fx = c.handle(Event.SignalingDown("ws_error"))
        assertEquals(listOf(Effect.ClosePeer("v1"), Effect.StopCapture), fx)
        assertIdle(c)
        assertEquals(Link.OFFLINE, c.state.link)
    }

    @Test
    fun noStreamWhileSignalingOffline() {
        val c = CameraController()
        assertEquals(listOf(Effect.Refuse("v1", "signaling_offline")), c.handle(Event.StreamStart("v1", "a")))
        assertIdle(c)
    }

    @Test
    fun captureFailureStopsEverythingAndKeepsReason() {
        val c = online()
        c.handle(Event.StreamStart("v1", "a"))
        assertEquals(listOf(Effect.ClosePeer("v1"), Effect.StopCapture), c.handle(Event.CaptureFailed("no_camera")))
        assertIdle(c)
        assertEquals("no_camera", c.state.lastError)
    }

    @Test
    fun failedPeerOfLastViewerStopsCamera() {
        val c = online()
        c.handle(Event.StreamStart("v1", "a"))
        c.handle(Event.StreamStart("v2", "b"))
        assertEquals(listOf(Effect.ClosePeer("v1")), c.handle(Event.PeerFailed("v1")))
        assertTrue(c.state.capturing)
        assertEquals(listOf(Effect.ClosePeer("v2"), Effect.StopCapture), c.handle(Event.PeerFailed("v2")))
        assertIdle(c)
        assertEquals(listOf<Effect>(), c.handle(Event.PeerFailed("v2")))
    }

    @Test
    fun repeatedStartRenegotiatesWithoutNewCapture() {
        val c = online()
        c.handle(Event.StreamStart("v1", "a"))
        assertEquals(listOf(Effect.ClosePeer("v1"), Effect.OpenPeer("v1")), c.handle(Event.StreamStart("v1", "a")))
        assertEquals(1, c.state.viewers.size)
    }

    @Test
    fun throttleKeepsCameraButLowersProfile() {
        val c = online()
        c.handle(Event.StreamStart("v1", "a"))
        assertEquals(listOf(Effect.ChangeProfile(Profile.THROTTLED)), c.handle(Event.Thermal(ThermalLevel.THROTTLE)))
        assertTrue(c.state.live)
        assertEquals(Profile.THROTTLED, c.state.profile)
        // A viewer joining while hot gets the throttled profile from the start.
        c.handle(Event.StreamStop("v1", last = true))
        assertEquals(
            listOf(Effect.StartCapture(Profile.THROTTLED), Effect.OpenPeer("v2")),
            c.handle(Event.StreamStart("v2", "b")),
        )
        assertEquals(listOf(Effect.ChangeProfile(Profile.NORMAL)), c.handle(Event.Thermal(ThermalLevel.NORMAL)))
    }

    @Test
    fun cutoffStopsCameraDisconnectsAndRefusesUntilCool() {
        val c = online()
        c.handle(Event.StreamStart("v1", "a"))
        c.handle(Event.StreamStart("v2", "b"))
        assertEquals(
            listOf(Effect.ClosePeer("v1"), Effect.ClosePeer("v2"), Effect.StopCapture, Effect.DisconnectSignaling),
            c.handle(Event.Thermal(ThermalLevel.CUTOFF)),
        )
        assertIdle(c)
        assertEquals(Link.OFFLINE, c.state.link)

        // A late reconnect during cutoff is closed again.
        assertEquals(listOf(Effect.DisconnectSignaling), c.handle(Event.SignalingUp))
        assertEquals(Link.OFFLINE, c.state.link)
        assertEquals(listOf(Effect.Refuse("v3", "signaling_offline")), c.handle(Event.StreamStart("v3", "c")))

        // Cooling down reconnects signaling but does not start the camera.
        assertEquals(listOf(Effect.ConnectSignaling), c.handle(Event.Thermal(ThermalLevel.THROTTLE)))
        assertIdle(c)
        c.handle(Event.SignalingUp)
        assertEquals(Link.ONLINE, c.state.link)
    }

    @Test
    fun cutoffWhileIdleOnlyDisconnects() {
        val c = online()
        assertEquals(listOf(Effect.DisconnectSignaling), c.handle(Event.Thermal(ThermalLevel.CUTOFF)))
        assertIdle(c)
    }

    @Test
    fun everyStartCaptureIsBalancedByStopCapture() {
        // Random walk over events: capture is on exactly when a viewer is listed.
        val c = online()
        val rnd = java.util.Random(7)
        var starts = 0
        var stops = 0
        repeat(2000) {
            val e = when (rnd.nextInt(8)) {
                0, 1 -> Event.StreamStart("v${rnd.nextInt(4)}", "x")
                2, 3 -> Event.StreamStop("v${rnd.nextInt(4)}", rnd.nextInt(4) == 0)
                4 -> Event.RevokeAll
                5 -> if (rnd.nextBoolean()) Event.SignalingDown("x") else Event.SignalingUp
                6 -> Event.PeerFailed("v${rnd.nextInt(4)}")
                else -> Event.Thermal(ThermalLevel.entries[rnd.nextInt(3)])
            }
            val fx = c.handle(e)
            starts += fx.count { it is Effect.StartCapture }
            stops += fx.count { it == Effect.StopCapture }
            assertEquals(c.state.viewers.isNotEmpty(), c.state.capturing)
            assertTrue(c.state.viewers.size <= Protocol.MAX_VIEWERS)
            assertEquals(if (c.state.capturing) starts - 1 else starts, stops)
        }
    }
}
