package com.eddyslarez.kmpsiprtc.platform

import com.eddyslarez.kmpsiprtc.data.database.DatabaseConfig
import java.io.File

/**
 * Carpetas de datos de la librería en escritorio, dentro del directorio estándar del SO:
 * Windows `%APPDATA%\<App>`, macOS `~/Library/Application Support/<App>`,
 * Linux `$XDG_DATA_HOME/<app>` o `~/.local/share/<app>`.
 *
 * Una instalación con datos en las rutas de la versión original (`~/.kmpsiprtc<sufijo>`,
 * `~/.mcn-softphone/matrix`) los sigue usando ahí, sin moverlos: un movimiento a medias (la base sin
 * su `-wal`, el almacén de Matrix que comparten las dos marcas) obligaría a iniciar sesión otra vez.
 * Las grabaciones son archivos del usuario y se quedan en `~/CallRecordings`.
 */
object DesktopDataDirs {
    const val DATABASE_FILE_NAME = "sip_database.db"

    fun appDataName(): String = DatabaseConfig.desktopAppDataName?.takeIf { it.isNotBlank() }
        ?: "KMPSipRTC${DatabaseConfig.brandSuffix}"

    fun baseDir(): File = resolveBaseDir(
        osName = System.getProperty("os.name").orEmpty(),
        env = System.getenv(),
        userHome = userHome(),
        appName = appDataName()
    ).also { it.mkdirs() }

    fun databaseFile(): File {
        val legacy = File(File(userHome(), ".kmpsiprtc${DatabaseConfig.brandSuffix}"), DATABASE_FILE_NAME)
        return chooseLocation(legacy, File(baseDir(), DATABASE_FILE_NAME))
            .also { it.parentFile?.mkdirs() }
    }

    fun matrixDir(): File {
        val dir = chooseLocation(File(userHome(), ".mcn-softphone/matrix"), File(baseDir(), "matrix"))
        dir.mkdirs()
        return dir
    }

    fun recordingsDir(): File {
        val dir = File(userHome(), "CallRecordings")
        dir.mkdirs()
        return dir
    }

    fun keysDir(): File = File(baseDir(), "keys").also { it.mkdirs() }

    internal fun resolveBaseDir(osName: String, env: Map<String, String>, userHome: String, appName: String): File {
        val os = osName.lowercase()
        return when {
            os.contains("win") -> {
                val appData = env["APPDATA"]?.takeIf { it.isNotBlank() }
                    ?: File(File(userHome, "AppData"), "Roaming").path
                File(appData, appName)
            }
            os.contains("mac") || os.contains("darwin") ->
                File(File(File(userHome, "Library"), "Application Support"), appName)
            else -> {
                val dataHome = env["XDG_DATA_HOME"]?.takeIf { it.isNotBlank() && File(it).isAbsolute }
                    ?: File(File(userHome, ".local"), "share").path
                File(dataHome, linuxDirName(appName))
            }
        }
    }

    internal fun linuxDirName(appName: String): String =
        appName.trim().lowercase().replace(Regex("\\s+"), "-")

    /** [legacy] si conserva datos y [target] todavía no; si no, [target]. No mueve nada. */
    internal fun chooseLocation(legacy: File, target: File): File =
        if (!hasData(target) && hasData(legacy)) legacy else target

    private fun hasData(file: File): Boolean =
        if (file.isDirectory) file.list()?.isNotEmpty() == true else file.isFile

    private fun userHome(): String =
        System.getProperty("user.home") ?: System.getProperty("java.io.tmpdir") ?: "."
}
