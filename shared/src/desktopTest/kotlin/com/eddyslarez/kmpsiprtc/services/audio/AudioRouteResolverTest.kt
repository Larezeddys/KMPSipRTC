package com.eddyslarez.kmpsiprtc.services.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class AudioRouteResolverTest {

    private val laptopMic = RouteCandidate("{0.0.1.00000000}.{aaaa}", "Microphone Array (Realtek(R) Audio)", isSystemDefault = false)
    private val headsetMic = RouteCandidate("{0.0.1.00000000}.{bbbb}", "Headset Microphone (Jabra Evolve2 65)", isSystemDefault = true)
    private val stereoMix = RouteCandidate("{0.0.1.00000000}.{cccc}", "Stereo Mix (Realtek(R) Audio)", isSystemDefault = false)

    private val devices = listOf(stereoMix, laptopMic, headsetMic)

    private fun resolve(preferred: String?, pinned: Boolean = false, current: String? = null, list: List<RouteCandidate> = devices) =
        AudioRouteResolver.resolve(preferred, list, pinned, current)

    @Test
    fun withoutPreferenceTheModuleKeepsFollowingTheSystemDefault() {
        val decision = assertIs<RouteDecision.FollowSystem>(resolve(null))
        assertEquals(RouteReason.NO_PREFERENCE, decision.reason)
        assertEquals(headsetMic, decision.systemDefault)
    }

    @Test
    fun choosingTheCurrentSystemDefaultDoesNotPinTheModule() {
        val decision = assertIs<RouteDecision.FollowSystem>(resolve(headsetMic.id))
        assertEquals(RouteReason.PREFERRED_IS_SYSTEM_DEFAULT, decision.reason)
    }

    @Test
    fun aPresentNonDefaultChoiceIsApplied() {
        val decision = assertIs<RouteDecision.UseDevice>(resolve(laptopMic.id))
        assertEquals(laptopMic, decision.device)
        assertEquals(RouteReason.PREFERRED, decision.reason)
    }

    @Test
    fun choiceSavedByNameIsStillApplied() {
        val decision = assertIs<RouteDecision.UseDevice>(resolve("Microphone Array (Realtek(R) Audio)"))
        assertEquals(laptopMic, decision.device)
    }

    @Test
    fun missingChoiceFallsBackToSystemDefaultWithoutPinning() {
        val decision = assertIs<RouteDecision.FollowSystem>(resolve("{0.0.1.00000000}.{gone}"))
        assertEquals(RouteReason.PREFERRED_MISSING, decision.reason)
        assertEquals(headsetMic, decision.systemDefault)
    }

    @Test
    fun missingChoiceOnPinnedModuleMovesItToTheSystemDefaultNotToTheFirstIndex() {
        val decision = assertIs<RouteDecision.UseDevice>(resolve("{0.0.1.00000000}.{gone}", pinned = true, current = "{0.0.1.00000000}.{gone}"))
        assertEquals(headsetMic, decision.device)
        assertEquals(RouteReason.PREFERRED_MISSING, decision.reason)
    }

    @Test
    fun clearedChoiceOnPinnedModuleFollowsTheNewSystemDefault() {
        val decision = assertIs<RouteDecision.UseDevice>(resolve(null, pinned = true, current = laptopMic.id))
        assertEquals(headsetMic, decision.device)
        assertEquals(RouteReason.NO_PREFERENCE, decision.reason)
    }

    @Test
    fun pinnedModuleWithoutKnownDefaultKeepsItsCurrentDevice() {
        val noDefault = devices.map { it.copy(isSystemDefault = false) }
        val decision = assertIs<RouteDecision.UseDevice>(resolve(null, pinned = true, current = laptopMic.id, list = noDefault))
        assertEquals(laptopMic.id, decision.device.id)
    }

    @Test
    fun choiceComesBackAfterReconnecting() {
        assertIs<RouteDecision.FollowSystem>(resolve(laptopMic.id, list = listOf(stereoMix, headsetMic)))
        val decision = assertIs<RouteDecision.UseDevice>(resolve(laptopMic.id, list = listOf(headsetMic, laptopMic, stereoMix)))
        assertEquals(laptopMic, decision.device)
    }

    @Test
    fun emptyListNeverPicksADevice() {
        assertIs<RouteDecision.FollowSystem>(resolve(laptopMic.id, pinned = true, list = emptyList()))
    }

    @Test
    fun levelOfSilenceIsZeroAndOfFullScaleIsOne() {
        assertEquals(0f, DesktopMicrophoneLevelMeter.pcm16Level(ByteArray(960), 480))
        val fullScale = ByteArray(4).also {
            it[0] = 0x00; it[1] = 0x80.toByte()
            it[2] = 0x00; it[3] = 0x80.toByte()
        }
        assertEquals(1f, DesktopMicrophoneLevelMeter.pcm16Level(fullScale, 2))
        assertEquals(0f, DesktopMicrophoneLevelMeter.pcm16Level(ByteArray(3), 10))
    }
}
