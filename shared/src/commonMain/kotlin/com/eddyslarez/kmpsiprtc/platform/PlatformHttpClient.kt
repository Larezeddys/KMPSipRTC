package com.eddyslarez.kmpsiprtc.platform

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine

/**
 * Cliente con el motor fijado en escritorio. Sin motor, Ktor toma el primero del classpath y en la
 * app de escritorio conviven CIO y OkHttp: CIO no usa el proxy del sistema.
 */
internal expect fun platformHttpClient(block: HttpClientConfig<*>.() -> Unit = {}): HttpClient

/** Motor compartido por los clientes de Trixnity; `null` deja el de Trixnity por defecto. */
internal expect fun matrixHttpClientEngine(): HttpClientEngine?
