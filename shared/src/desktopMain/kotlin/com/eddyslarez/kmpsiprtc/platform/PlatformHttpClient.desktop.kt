package com.eddyslarez.kmpsiprtc.platform

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp

internal actual fun platformHttpClient(block: HttpClientConfig<*>.() -> Unit): HttpClient = HttpClient(OkHttp, block)

private val matrixEngine: HttpClientEngine by lazy { OkHttp.create() }

internal actual fun matrixHttpClientEngine(): HttpClientEngine? = matrixEngine
