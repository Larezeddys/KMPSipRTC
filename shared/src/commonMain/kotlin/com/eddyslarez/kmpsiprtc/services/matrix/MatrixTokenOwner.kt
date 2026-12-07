package com.eddyslarez.kmpsiprtc.services.matrix

/**
 * Si el token es de la cuenta [claimedUserId] que entregó quien lo emitió. Con servidor, el MXID tiene que coincidir
 * entero con [whoamiUserId]; sin él (BackOffice da solo la parte local), basta la parte local, porque el nombre del
 * homeserver lo dice `whoami` y no tiene por qué coincidir con el host de la API. Vacío no reclama ninguna cuenta.
 * Sin distinguir mayúsculas, como la comprobación de la app: Synapse no deja dos cuentas que solo se diferencien en eso.
 */
internal fun tokenOwnerMatches(claimedUserId: String, whoamiUserId: String): Boolean {
    val claimed = claimedUserId.trim()
    if (claimed.isEmpty()) return true
    if (':' in claimed) return (if (claimed.startsWith('@')) claimed else "@$claimed").equals(whoamiUserId, ignoreCase = true)
    val localpart = claimed.removePrefix("@")
    return localpart.isNotEmpty() && localpart.equals(whoamiUserId.removePrefix("@").substringBefore(':'), ignoreCase = true)
}
