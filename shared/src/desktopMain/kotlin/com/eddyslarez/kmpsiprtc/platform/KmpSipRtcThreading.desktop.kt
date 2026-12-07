package com.eddyslarez.kmpsiprtc.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.EmptyCoroutineContext

internal actual fun platformDefaultSipDispatcher(): CoroutineDispatcher = desktopDefaultDispatcher

// El código interno y los callbacks de la app cuentan con un único hilo, el EDT de Swing, como en
// la versión original. Sin kotlinx-coroutines-swing Dispatchers.Main lanza al usarse.
private val desktopDefaultDispatcher: CoroutineDispatcher by lazy {
    try {
        Dispatchers.Main.isDispatchNeeded(EmptyCoroutineContext)
        Dispatchers.Main
    } catch (e: Throwable) {
        log.w(tag = "KmpSipRtcThreading") {
            "Dispatchers.Main no disponible (${e::class.simpleName}); se usa Dispatchers.Default"
        }
        Dispatchers.Default
    }
}

internal actual fun platformSharesNetworkManager(): Boolean = true

internal actual fun platformReleasesWebRtcOnDispose(): Boolean = true

internal actual fun platformCreatesCallMediaAtStartup(): Boolean = false

internal actual fun platformRegistersForPush(): Boolean = false
