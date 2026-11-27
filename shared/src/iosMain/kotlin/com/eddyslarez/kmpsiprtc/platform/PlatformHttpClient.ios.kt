package com.eddyslarez.kmpsiprtc.platform

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine

internal actual fun platformHttpClient(block: HttpClientConfig<*>.() -> Unit): HttpClient = HttpClient(block)

internal actual fun matrixHttpClientEngine(): HttpClientEngine? = null
