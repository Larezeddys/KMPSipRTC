package com.eddyslarez.kmpsiprtc.services.sip

import kotlin.time.TimeSource

/** Milisegundos de un reloj monótono común al limitador, la renovación y el guardián. */
internal object RegisterClock {
    private val start = TimeSource.Monotonic.markNow()

    fun nowMs(): Long = start.elapsedNow().inWholeMilliseconds
}
