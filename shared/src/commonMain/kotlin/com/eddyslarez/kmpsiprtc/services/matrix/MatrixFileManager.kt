package com.eddyslarez.kmpsiprtc.services.matrix

import com.eddyslarez.kmpsiprtc.platform.log
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import net.folivo.trixnity.client.*
import net.folivo.trixnity.utils.toByteArrayFlow
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Gestiona la subida y descarga de media de Matrix usando el MediaService de
 * Trixnity, que respeta el cache local (Okio) configurado en [MatrixModuleFactory].
 *
 * - **Descarga**: resuelve un `mxc://` a bytes reales (con cache). Reemplaza la
 *   construcción manual de URLs HTTP `/_matrix/media/...` que era frágil con
 *   homeservers que requieren autenticación por header.
 * - **Subida**: convierte bytes en un `mxc://` (para avatares de perfil/sala).
 *
 * El cliente se obtiene de forma perezosa vía [clientProvider] para reflejar
 * siempre la sesión actual (cambia en login/logout).
 */
class MatrixFileManager(
    private val clientProvider: () -> MatrixClient?,
) {
    private val TAG = "MatrixFileManager"

    /**
     * Descarga los bytes de una media `mxc://`. Devuelve null si no hay sesión
     * o la descarga falla. [maxSize] limita el tamaño (null = sin límite).
     *
     * El MediaService de Trixnity espera a conocer las versiones del servidor antes de elegir
     * endpoint y no tiene tope de tiempo: si eso no llega o falla, se descarga como la web, por
     * `/_matrix/client/v1/media/download` con el token de la sesión.
     */
    suspend fun getMediaBytes(mxcUri: String, maxSize: Long? = null): ByteArray? {
        val client = clientProvider() ?: run {
            log.w(TAG) { "getMediaBytes: no Matrix client (not logged in) for $mxcUri" }
            return null
        }
        if (client.serverData.value != null) {
            val viaStore = try {
                withTimeoutOrNull(STORE_DOWNLOAD_TIMEOUT) {
                    client.media.getMedia(mxcUri).getOrThrow().toByteArray(maxSize = maxSize)
                }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                log.w(TAG) { "getMediaBytes cancelado por Trixnity para $mxcUri" }
                null
            } catch (e: Exception) {
                log.w(TAG) { "getMediaBytes FAILED for $mxcUri: ${e.message}" }
                null
            }
            if (viaStore != null) {
                log.d(TAG) { "getMediaBytes OK $mxcUri -> ${viaStore.size} bytes" }
                return viaStore
            }
        }
        return downloadAuthenticated(client, mxcUri, maxSize)
    }

    private suspend fun downloadAuthenticated(client: MatrixClient, mxcUri: String, maxSize: Long?): ByteArray? {
        val path = authenticatedMediaPath(mxcUri) ?: return null
        return try {
            withTimeoutOrNull(DIRECT_DOWNLOAD_TIMEOUT) {
                val response = client.api.baseClient.baseClient.get(
                    "${client.baseUrl.toString().trimEnd('/')}$path?allow_redirect=true",
                )
                if (response.status != HttpStatusCode.OK) {
                    log.w(TAG) { "descarga autenticada de $mxcUri: HTTP ${response.status.value}" }
                    return@withTimeoutOrNull null
                }
                response.body<ByteArray>().takeIf { maxSize == null || it.size <= maxSize }
            }.also { bytes ->
                if (bytes != null) log.d(TAG) { "descarga autenticada OK $mxcUri -> ${bytes.size} bytes" }
            }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (e: Exception) {
            log.w(TAG) { "descarga autenticada FAILED for $mxcUri: ${e.message}" }
            null
        }
    }

    /**
     * Descarga un thumbnail (recortado) de una imagen/vídeo `mxc://`.
     */
    suspend fun getThumbnailBytes(mxcUri: String, width: Long, height: Long): ByteArray? {
        val client = clientProvider() ?: return null
        return try {
            client.media.getThumbnail(mxcUri, width, height).getOrThrow().toByteArray()
        } catch (e: Exception) {
            log.w(TAG) { "getThumbnailBytes failed for $mxcUri: ${e.message}" }
            null
        }
    }

    /**
     * Sube bytes al homeserver y devuelve el `mxc://` resultante. Útil para
     * avatares de perfil/sala (los mensajes con adjuntos usan la DSL de
     * `sendMessage { image/file(...) }` que ya hace el upload internamente).
     */
    suspend fun uploadMedia(bytes: ByteArray, mimeType: String): Result<String> {
        val client = clientProvider() ?: return Result.failure(IllegalStateException("Not logged in"))
        return try {
            val contentType = try {
                ContentType.parse(mimeType)
            } catch (_: Throwable) {
                ContentType.Application.OctetStream
            }
            val cacheUri = client.media.prepareUploadMedia(bytes.toByteArrayFlow(), contentType)
            val mxc = client.media.uploadMedia(cacheUri).getOrThrow()
            Result.success(mxc)
        } catch (e: Exception) {
            log.e(TAG) { "uploadMedia failed: ${e.message}" }
            Result.failure(e)
        }
    }

    private companion object {
        val STORE_DOWNLOAD_TIMEOUT = 30.seconds
        val DIRECT_DOWNLOAD_TIMEOUT = 5.minutes
    }
}

/** `mxc://servidor/id` → `/_matrix/client/v1/media/download/servidor/id`; null si no es un mxc válido. */
internal fun authenticatedMediaPath(mxcUri: String): String? {
    if (!mxcUri.startsWith("mxc://")) return null
    val rest = mxcUri.removePrefix("mxc://")
    val serverName = rest.substringBefore('/', missingDelimiterValue = "")
    val mediaId = rest.substringAfter('/', missingDelimiterValue = "").substringBefore('?').substringBefore('#')
    if (serverName.isBlank() || mediaId.isBlank() || '/' in mediaId) return null
    return "/_matrix/client/v1/media/download/$serverName/$mediaId"
}
