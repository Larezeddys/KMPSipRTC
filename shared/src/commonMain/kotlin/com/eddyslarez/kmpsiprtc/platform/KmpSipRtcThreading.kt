package com.eddyslarez.kmpsiprtc.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlin.concurrent.Volatile

/**
 * Dispatcher del trabajo interno de [com.eddyslarez.kmpsiprtc.KmpSipRtc] y del que entrega sus
 * callbacks (`onComplete`, listeners). Por defecto `Dispatchers.Main` en todas las plataformas,
 * como la versión original (en escritorio, el hilo de eventos de Swing; sin
 * kotlinx-coroutines-swing, `Dispatchers.Default`).
 *
 * Se lee al crear la instancia: hay que fijarlo antes del primer `KmpSipRtc.getInstance()`.
 */
object KmpSipRtcThreading {
    @Volatile
    var dispatcherOverride: CoroutineDispatcher? = null

    val dispatcher: CoroutineDispatcher
        get() = dispatcherOverride ?: platformDefaultSipDispatcher()
}

internal expect fun platformDefaultSipDispatcher(): CoroutineDispatcher

/** `true` donde el guardián de registro comparte el NetworkManager del núcleo. */
internal expect fun platformSharesNetworkManager(): Boolean

/** `true` donde `SipCoreManager.dispose()` también libera el motor WebRTC. */
internal expect fun platformReleasesWebRtcOnDispose(): Boolean

/**
 * `true` donde el motor WebRTC de las llamadas se crea al arrancar el núcleo SIP. En escritorio es
 * `false`: la factoría y el módulo de audio nacen con cada llamada, fuera del hilo de la interfaz, y
 * se liberan al terminar la última.
 */
internal expect fun platformCreatesCallMediaAtStartup(): Boolean

/** `false` en escritorio: allí no hay push y un REGISTER nunca debe llevar parámetros de push por recuperación. */
internal expect fun platformRegistersForPush(): Boolean
