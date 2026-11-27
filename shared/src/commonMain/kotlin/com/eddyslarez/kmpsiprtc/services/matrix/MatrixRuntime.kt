package com.eddyslarez.kmpsiprtc.services.matrix

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * El [MatrixManager] vivo del proceso. Al reiniciar el núcleo SIP la librería crea otro gestor; quien
 * observe sus flujos a través de aquí se pasa solo al nuevo en vez de quedarse colgado del anterior.
 */
object MatrixRuntime {
    private val _manager = MutableStateFlow<MatrixManager?>(null)
    val manager: StateFlow<MatrixManager?> = _manager.asStateFlow()

    internal fun attach(manager: MatrixManager) {
        _manager.value = manager
    }

    internal fun detach(manager: MatrixManager) {
        _manager.compareAndSet(manager, null)
    }
}
