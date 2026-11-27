# KMPSipRTC escritorio: endurecimiento (Fase 3)

**Fecha:** 2026-11-06 · **Ámbito:** target `desktop` (JVM) de `shared`; los cambios en `commonMain`
mantienen el comportamiento de Android/iOS salvo donde se indica.

## 1. Empaquetado y webrtc-java

- webrtc-java pasa de 0.14.0 a **0.19.0**, la misma versión que usa la app (Gradle resolvía a 0.19.0
  igualmente; ahora se compila contra la API que se ejecuta).
- La librería declara solo `api("dev.onvoid.webrtc:webrtc-java:0.19.0")`, sin classifier nativo. Antes
  elegía el nativo según el SO del equipo que compilaba y no tenía arm64 para Windows/Linux.
- Se quita `compose.desktop.currentOs`: el único uso era `WindowsManager.desktop.kt`, que ahora usa AWT.
  La app sigue aportando el runtime de Compose de su plataforma.
- Cambio de 0.19 con efecto: una `PeerConnectionFactory` no admite a la vez micrófono del ADM y
  `CustomAudioSource`. La inyección de audio de traducción usa ahora una factoría propia (sección 12).

### Nativos en la app

La app (`composeApp/build.gradle.kts`, `jvmMain`) declara el classifier del SO/arquitectura destino.
Classifiers publicados para 0.19.0: `windows-x86_64`, `windows-aarch64`, `macos-x86_64`,
`macos-aarch64`, `linux-x86_64`, `linux-aarch64` (y `linux-aarch32`).

```kotlin
// Sustituye los runtimeOnly("dev.onvoid.webrtc:webrtc-java:...:<classifier>") de cada rama del when.
val webrtcJavaVersion = libs.versions.webrtc.java.get()
val webrtcClassifiers = listOf(
    "windows-x86_64", "windows-aarch64",
    "macos-x86_64", "macos-aarch64",
    "linux-x86_64", "linux-aarch64",
)
// -PwebrtcNativeTarget=windows-aarch64 para empaquetar otra arquitectura; "all" incluye todos.
val webrtcNativeTarget = (project.findProperty("webrtcNativeTarget") as String?) ?: run {
    val os = System.getProperty("os.name").lowercase()
    val arch = when (System.getProperty("os.arch").lowercase()) {
        "amd64", "x86_64", "x64" -> "x86_64"
        "aarch64", "arm64" -> "aarch64"
        else -> System.getProperty("os.arch").lowercase()
    }
    when {
        os.contains("win") -> "windows-$arch"
        os.contains("mac") -> "macos-$arch"
        else -> "linux-$arch"
    }
}
val selectedWebrtcClassifiers =
    if (webrtcNativeTarget == "all") webrtcClassifiers else listOf(webrtcNativeTarget)
selectedWebrtcClassifiers.forEach { classifier ->
    runtimeOnly("dev.onvoid.webrtc:webrtc-java:$webrtcJavaVersion:$classifier")
}
```

El cargador nativo de webrtc-java elige en tiempo de ejecución el nativo de la máquina, así que
incluir varios es seguro (solo aumenta el tamaño del instalador).

### Fallo de carga nativa

`DesktopWebRtcManager.initialize()` ya no imprime la traza ni se marca como inicializado si falla la
factoría: captura `UnsatisfiedLinkError`, `ExceptionInInitializerError`, `NoClassDefFoundError` y el
resto, y publica un `SipEngineInitError`:

- `NativeLibraryUnavailable(platform, message, cause)`: falta el nativo para `os.name/os.arch`.
- `AudioDeviceModuleFailed(message, cause)`.
- `FactoryCreationFailed(message, cause)`.

Se consulta con `KmpSipRtc.getEngineInitError()`, `KmpSipRtc.observeEngineInitError()`,
`WebRtcManager.getEngineInitError()` y llega como `SipEvent.EngineInitFailed(error)` por
`observeEvents()`.

## 2. Audio

- **Modelo único** sobre WebRTC. En llamada, la lista sale del ADM de la factoría
  (`getPlayoutDevices`/`getRecordingDevices`), que es el mismo módulo que reproduce y captura; sin
  ADM se usa `MediaDevices`. El id estable es el descriptor del dispositivo
  (`AudioDevice.descriptor`; GUID del endpoint en Windows, UID de CoreAudio en macOS, nombre de
  PulseAudio en Linux).
- **Selección por id** con `selectAudioInputDeviceById` / `selectAudioOutputDeviceById` (nuevos en
  `WebRtcManager`, `SipCoreManager` y `KmpSipRtc`). Los métodos `...ByName` siguen funcionando y
  aceptan también ids: se resuelve por id, nombre exacto, nombre sin mayúsculas y nombre equivalente
  (sin prefijos `Default - `/`Communication - `/`Port `, sin sufijos ALSA, y JavaSound recortado a 31
  caracteres). Así las selecciones guardadas antes por nombre se siguen aplicando.
- `changeInputDevice`/`changeOutputDevice` devuelven `false` si el dispositivo no existe o el ADM lo
  rechaza. En llamada, el cambio detiene, cambia y reinicia la reproducción o la captura (el ADM no
  admite cambiar con el audio inicializado).
- **Conexión en caliente:** `DesktopAudioDevices` escucha `MediaDevices.addDeviceChangeListener` y,
  como red de seguridad, consulta cada 10 s (cada 2 s si el aviso no está disponible). Si el
  dispositivo activo desaparece se pasa al del sistema; si el elegido vuelve, se reaplica.
- La librería no persiste nada: la selección vive en memoria del gestor (sobrevive a
  `dispose()`/`initialize()`) y la app guarda el id.
- `AudioOptions` explícito: `noiseSuppression`, `autoGainControl` y `highpassFilter` a `true`;
  `echoCancellation` a `true` en Linux y macOS y a `false` en Windows (sección 13).
- **Tono de llamada y aviso de llamada en espera** suenan en la salida elegida. Emparejamiento con
  JavaSound: entre los mezcladores con líneas de salida se elige el de mayor parecido de nombre con el
  dispositivo de WebRTC (mínimo: la mitad de las palabras en común); si no hay pareja, la salida del
  sistema. En Windows y macOS los nombres suelen coincidir; en Linux JavaSound ve ALSA y WebRTC
  PulseAudio, y los mezcladores `hw:`/`plughw:` (que abren la tarjeta saltándose PulseAudio/PipeWire y
  la bloquean) nunca se eligen: allí siempre suena en la salida por defecto. Cada controlador de audio
  fija su dispositivo para JavaSound y lo suelta al liberarse (`DesktopAudioRouting`).

## 3. Ciclo de vida

- El BYE (remoto y limpieza de llamada) llama a `WebRtcManager.releaseCallResources()`, que en todas
  las plataformas equivale a `dispose()`: cada llamada de escritorio vuelve a tener factoría y ADM
  nuevos, como la versión original (sección 13). Solo se libera cuando no queda otra llamada activa ni
  otra preparándose (`CallMediaGate`), así una segunda línea que falla no deja muda a la primera.
- En escritorio el ADM de las llamadas ya no se crea al arrancar el núcleo (en el hilo de la interfaz):
  nace en la primera preparación de cada llamada, en `Dispatchers.IO`, y una preparación sin otras
  llamadas suelta antes lo que quedara de la anterior. Log `[AudioLifecycle] adm#N created|disposed`.
- Conferencia: el suscriptor no crea fuente de micrófono (`sendsAudio = false`); el ADM del selector
  de dispositivos se libera al terminar de enumerar; una reconexión cierra las conexiones pero conserva
  factorías y ADM (`ConferenceReconnectPolicy`: 1, 2, 4, 8… s durante 45 s).
- Una factoría y un ADM por llamada. `closePeerConnection()` libera senders, pista y fuente
  de audio local, inyección, vídeo y pantalla. `dispose()` libera además factoría y ADM, sin el
  `Thread.sleep(200)` anterior, y el gestor se puede volver a inicializar (el scope ya no se cancela).
- `SipAudioManager.dispose()` (se llama al terminar cada llamada) cancela sus tareas pero no su scope:
  antes, tras la primera llamada dejaban de aplicarse los cambios de dispositivo y el guardado de tonos.
  Afecta a todas las plataformas.
- Al conectar la llamada se habilita el micro respetando el mute (antes se reactivaba siempre).

## 4. Seguridad

- **Logs:** consola con `SipLogConfig.minLevel` (por defecto `WARN`) y
  `SipLogConfig.logFullSipMessages` (por defecto `false`); `LibraryLogBridge` (listener de la app y
  ficheros de `setLogFileEnabled`) con `SipLogConfig.bridgeMinLevel` (por defecto `DEBUG`) y
  `bridgeFullSipMessages` (por defecto `true`), como la versión original (sección 14). Todo pasa por
  `LogRedactor`: oculta
  `Authorization`/`Proxy-Authorization`, `response=` de Digest, `Bearer`, y valores de `password`,
  `token`, `pushToken`, `access_token`, `pn-prid`, `pn-param`, `credential`… Sin
  `logFullSipMessages`, un mensaje SIP completo se reduce a `[SIP <método|código> cseq=… call#<hash>]`.
  Ya no se registran valores de cabeceras del WebSocket ni la carga de los push. Los loggers de
  Android/iOS no cambian.
- **Contraseña SIP en reposo (escritorio):** AES-256-GCM (`enc:v1:` + base64 de IV y texto cifrado)
  con una clave aleatoria por instalación en `<datos>/keys/sip-secrets.key`, solo legible por el
  usuario (0600 en POSIX; ACL del propietario en Windows). No se usa el llavero del SO: protege copias
  o respaldos de la base de datos sin la carpeta `keys`, no frente a un proceso del mismo usuario.
  Las filas en claro se cifran al arrancar la base y al leer una cuenta. Si la clave se pierde, la
  contraseña se lee vacía y hay que volver a iniciar sesión; la librería lo avisa (sección 14). En
  Android/iOS no cambia nada.
- `DatabaseDiagnosticTool` usa marcadores evidentes (`placeholder-not-a-secret`) en lugar de
  credenciales de prueba.

## 5. Hilos y red

- `KmpSipRtcThreading.dispatcherOverride` permite fijar el dispatcher del trabajo interno de
  `KmpSipRtc` y de la entrega de sus callbacks. Por defecto `Dispatchers.Main` en todas las
  plataformas (en escritorio el EDT de Swing, como la versión original; `Dispatchers.Default` solo si
  falta kotlinx-coroutines-swing). Fijarlo antes del primer `getInstance()`.
- `DesktopWebSocket`: `isOpen`, `isConnecting` y `lastPingSentTime` son `@Volatile`.
- En escritorio, `RegistrationGuardianManager` comparte el `NetworkManager` del núcleo (un bucle de
  sondeo menos; mismos valores). `SipReconnectionManager` conserva su propio monitor sin inicializar,
  como la versión original y Android/iOS (sección 14).

## 6. Carpetas de datos

`DesktopDataDirs` resuelve la carpeta estándar: Windows `%APPDATA%\<App>`, macOS
`~/Library/Application Support/<App>`, Linux `$XDG_DATA_HOME/<app>` o `~/.local/share/<app>` (en
minúsculas y con guiones). `<App>` es `DatabaseConfig.desktopAppDataName` o, si es `null`,
`KMPSipRTC` + `DatabaseConfig.brandSuffix` (p. ej. `KMPSipRTC-mcn`).

| dato | instalación con datos de la versión original | instalación nueva |
|---|---|---|
| base de datos (+ `-wal`, `-shm`) | `~/.kmpsiprtc<sufijo>/sip_database.db` | `<datos>/sip_database.db` |
| Matrix | `~/.mcn-softphone/matrix` | `<datos>/matrix` |
| grabaciones | `~/CallRecordings` | `~/CallRecordings` |
| clave de cifrado | `<datos>/keys/sip-secrets.key` | `<datos>/keys/sip-secrets.key` |

No se mueve nada (sección 14): si la ruta nueva no tiene datos y la antigua sí, se usa la antigua en
su sitio. Una instalación que ya pasó por la versión que movía las carpetas sigue en la ruta nueva.

## 7. Grabación

webrtc-java no ofrece un punto de escucha del micrófono sin sustituir el transporte de audio de la
llamada (`AudioDeviceModule.setAudioSink` reemplaza el callback del ADM). La grabación local sigue
con JavaSound, pero ahora en el mezclador equivalente a la entrada elegida (mismo emparejamiento que
el tono) y escribe silencio mientras el micro está silenciado. El audio remoto sigue llegando por
`AudioTrackSink` de la pista remota.

## 8. API pública

Añadido:

- `WebRtcManager.releaseCallResources()`, `getEngineInitError()`, `selectAudioInputDeviceById()`,
  `selectAudioOutputDeviceById()` (todos con implementación por defecto).
- `KmpSipRtc.selectAudioInputDeviceById()`, `selectAudioOutputDeviceById()`, `getEngineInitError()`,
  `observeEngineInitError()`; `SipCoreManager.selectAudio{Input,Output}DeviceById()`.
- `SipEngineInitError` y `SipEvent.EngineInitFailed`.
- `SipStoredCredentialError`, `SipEvent.StoredCredentialUnreadable`,
  `KmpSipRtc.getStoredCredentialErrors()` / `observeStoredCredentialErrors()`.
- `SipLogConfig` (con `bridgeMinLevel`, `bridgeFullSipMessages`, `isBridgeEnabled()`), `SipLogLevel`,
  `LogRedactor`, `KmpSipRtcThreading`.
- `DatabaseConfig.desktopAppDataName`.
- `MatrixRoom.highlightCount` (por defecto 0; sección 11).
- Escritorio: `DesktopAudioDevices` (`devices`, `refresh()`, `startMonitoring()`/`stopMonitoring()`,
  `openCaptureLine()`, `openRenderLine()`), `DesktopAudioDeviceInfo`, `DesktopAudioDeviceList`,
  `DesktopDataDirs`, `DesktopWebRtcManager.audioDevicesFlow()`,
  `DesktopAudioController.selectInputByQuery()/selectOutputByQuery()/restorePreferences()`,
  `DesktopCallRecorder.setLocalMuted()`.
- `RegistrationGuardianManager` y `SipReconnectionManager` aceptan un `sharedNetworkManager` opcional.

Cambiado sin romper firmas:

- `DesktopWindowManager` queda mínimo (solo `bringToFront`); notificaciones y diálogo de llamada los
  gestiona la app.
- `DesktopAudioController.setActiveRoute()` aplica el dispositivo en el ADM y `startForCall()` ya no
  impone Bluetooth/auriculares sobre la elección del usuario (eso queda en
  `refreshWithBluetoothPriority()` cuando no hay elección).

## 9. Migración para apps

1. Declarar el nativo de webrtc-java por SO/arquitectura (fragmento de la sección 1).
2. Guardar como id de dispositivo `DesktopAudioDeviceInfo.id` (o `AudioDevice.descriptor`) y
   aplicarlo con `selectAudio{Input,Output}DeviceById`. Las selecciones antiguas por nombre siguen
   resolviéndose.
3. `SipLogConfig.minLevel`/`logFullSipMessages` controlan solo la consola; lo que recibe el
   `LibraryLogBridge.listener` (log que se envía a desarrolladores) no depende de ellos.
4. Los callbacks de `KmpSipRtc` llegan otra vez en el EDT de Swing, como en la versión original.
5. Mostrar al usuario `SipEngineInitError.NativeLibraryUnavailable` en lugar de fallar en silencio, y
   pedir la contraseña de nuevo ante `SipEvent.StoredCredentialUnreadable` /
   `observeStoredCredentialErrors()`.
6. Opcional: `DatabaseConfig.desktopAppDataName` antes de abrir la base para elegir el nombre de la
   carpeta de datos (cambiarlo después deja los datos en la carpeta anterior).

## 10. Pruebas

`shared/src/desktopTest`: emparejamiento de nombres de dispositivos, redacción de logs y filtro de
nivel, salidas del logger (`DesktopLoggerTest`), cifrado y clave de contraseñas, avisos de contraseña
ilegible (`SipStoredCredentialErrorsTest`), resolución de carpetas de datos, conversión del PCM
inyectado (`PcmInjectionPipelineTest`) (`./gradlew :shared:desktopTest`). `shared/src/commonTest`:
`MatrixHighlightCountsTest` (`./gradlew :shared:allTests` o el test de la plataforma).

## 11. Menciones: `highlight_count` del servidor

- Trixnity 4.22.7 solo guarda `notification_count` (`Room.unreadMessageCount`, que ya era
  `MatrixRoom.unreadCount`); `highlight_count` no llega a su `Room`. `MatrixManager` se suscribe a
  `client.api.sync` y toma `rooms.join[*].unread_notifications.highlight_count` de cada respuesta;
  las salas abandonadas se olvidan.
- Una sincronización incremental solo trae las salas que cambiaron, así que el mapa se guarda en
  `<matrix>/highlight_counts.json` y se recarga al abrir el cliente. Se borra con el resto del almacén
  al cerrar sesión. Mientras una sala no haya pasado por ninguna sincronización, su valor es 0.
- `MatrixRoom.highlightCount: Int = 0` (campo nuevo al final, sin romper llamadas existentes).
- La app aplica la regla de la consola web (`map-room.ts`):
  `highlight > 0 || (total > 0 && mención personal sin leer en lo cargado)`. La segunda parte cubre
  también las salas cuyo contador aún no se conoce.

## 12. Inyección de audio de traducción en escritorio

- Por qué una segunda factoría: la factoría de la llamada queda fijada a micrófono del ADM al crear la
  pista del micro (`createAudioSource`) y rechaza `createAudioTrack(…, CustomAudioSource)`. Cambiar de
  factoría a mitad de llamada exigiría otra `RTCPeerConnection` y renegociar (re-INVITE).
- Cómo: al pedir `setLocalAudioEnabled(false)` se crea (una vez por gestor) una factoría con
  `HeadlessAudioDeviceModule`, que no abre dispositivos; de ella salen un `CustomAudioSource` y su
  `AudioTrack`. Se detiene la captura del ADM principal (`stopRecording`) y se cambia la pista del
  sender de audio con `RTCRtpSender.replaceTrack` (nativo, sin la comprobación de modo de la factoría).
  Con `setLocalAudioEnabled(true)` vuelve la pista del micro y se reabre la captura
  (`initRecording` + `startRecording`). Parar el ADM es obligatorio: WebRTC entrega lo capturado a todos
  los senders de su factoría y dos productores en el mismo sender abortan el proceso.
- Formato: `injectLocalAudio` acepta PCM entero little-endian intercalado de 8, 16, 24 o 32 bits, a
  cualquier frecuencia y número de canales (la app envía 24 kHz mono 16 bits). Se convierte a mono,
  se remuestrea a 48 kHz con interpolación lineal continua entre llamadas y se trocea en bloques
  exactos de 10 ms (WebRTC descarta bloques de otro tamaño), en el orden de bytes de la plataforma que
  pide `pushAudio`.
- Un pacer empuja un bloque cada 10 ms según el reloj real; sin audio pendiente envía silencio para que
  el RTP no se corte (algunas centralitas cuelgan por inactividad RTP). Con el usuario en silencio
  (`setMuted(true)`) empuja silencio; la pista inyectada no se habilita ni deshabilita después del
  `replaceTrack`, porque pertenece a otra factoría y sus avisos llegarían en otro hilo.
- Si algo falla al activar, se vuelve a poner la pista del micro, se reabre la captura y el micro
  queda deshabilitado (como pedía la llamada); `setLocalAudioEnabled(true)` lo recupera.
- Cambiar de micrófono durante la inyección cambia el dispositivo sin reabrir la captura.
- WebRTC puede reabrir la captura del ADM al reiniciar el envío (re-INVITE de retener/reanudar o el
  propio `replaceTrack`). Mientras se inyecta, la captura se vuelve a cerrar tras `replaceTrack` y al
  terminar cada negociación SDP (oferta, respuesta, descripción remota y local).
- No verificado en ejecución: que WebRTC acepte en `replaceTrack` una pista de otra factoría.
- App: `RealtimeTranslationManager` y `RealtimeTranscriptionManager` remuestrean a 24 kHz también con
  razones no enteras (antes 44,1/32 kHz pasaban sin remuestrear) y mezclan a mono si llegan varios
  canales.

## 13. Micrófono mudo en Windows (2026-11-10)

Síntoma: en Windows, en conferencia, nadie oye al usuario (posiblemente también en llamadas); en
Linux funciona. La referencia es la versión original (`63a55d0`), que funcionaba en ese equipo. Se
revisó cada diferencia del camino de captura frente a ella.

### Qué hacía la original en Windows

- `AudioOptions` sin `echoCancellation` (el campo de webrtc-java es un `boolean`, así que llegaba
  `false` a WebRTC).
- La lista de dispositivos salía de JavaSound y se cruzaba por nombre exacto con el ADM. La app aplicaba
  el dispositivo guardado al conectar la llamada, con la captura ya inicializada, y `setRecordingDevice`
  falla en ese estado (la excepción se tragaba). En la práctica el ADM nunca quedaba fijado: usaba
  siempre el dispositivo por defecto de comunicaciones de Windows y lo volvía a elegir al abrir cada
  captura.
- Factoría y ADM nuevos en cada llamada (el BYE llamaba a `dispose()`).

### Diferencias y decisión

| diferencia | decisión |
|---|---|
| `echoCancellation = true` | **restaurado a `false` en Windows**. Con `true`, WebRTC activa en el ADM de Windows el cancelador del sistema (DMO «Voice Capture DSP») y la captura deja WASAPI directo para pasar por ese DMO, que con auriculares, Bluetooth o USB puede entregar silencio, y si falla una lectura el hilo de captura termina. En Linux/macOS el ADM no tiene cancelador propio y se usa el de software: se mantiene `true`. Causa más probable del fallo: es el único cambio del camino de captura que solo afecta a Windows. |
| El ADM se fijaba a un dispositivo (por id) al iniciar, al empezar la llamada, al aplicar el guardado y en la conexión en caliente | **restaurado el comportamiento original como base**: el ADM sigue al predeterminado del sistema y solo se fija si el usuario eligió un dispositivo presente y distinto del predeterminado (`AudioRouteResolver`). El ADM de Windows guarda un índice y lo vuelve a resolver al abrir la captura, así que tras conectar auriculares ese índice puede apuntar a otro dispositivo (p. ej. «Mezcla estéreo»): ahora el índice se recalcula antes de cada llamada y tras cada cambio de dispositivos. |
| Factoría y ADM vivos entre llamadas (`releaseCallResources` solo cerraba la conexión) | **restaurado**: `releaseCallResources()` = `dispose()` en escritorio. |
| Elegido ausente → se fijaba el primer dispositivo de la lista | **corregido**: se usa el predeterminado del sistema; con el ADM sin fijar no se toca. Nunca se usa un índice viejo. |
| Prioridad Bluetooth/auriculares fijaba la salida en el ADM sin elección del usuario | **restaurado**: sin elección no se fija nada (Windows ya cambia el predeterminado). |
| Cambio de dispositivo en llamada (parar, cambiar, reabrir captura/reproducción) | mantenido solo para cambios explícitos del usuario y cuando el dispositivo fijado desaparece. Ya no se repite si el dispositivo e índice no cambian (antes reabría la captura al conectar cada llamada). |
| Conexión en caliente | mantenida: con el ADM sin fijar solo actúa si en plena llamada desaparece el micrófono que se estaba usando (se reabre la captura para que WebRTC tome el nuevo predeterminado). Un cambio de predeterminado con el anterior aún presente se aplica en la siguiente llamada, como en la original. |
| Inyección de traducción (segunda factoría, `stopRecording`) | mantenida: la conferencia no la usa (ninguna llamada a `setLocalAudioEnabled` en `ConferenceLiveKitManager`), el estado se limpia en `closePeerConnection()` y ahora el ADM se destruye al terminar la llamada, así que nada queda parado para la siguiente. |
| `CONNECTED` habilita la pista respetando el mute (antes siempre `true`) | mantenido: solo difiere si el usuario está en silencio. |
| Conferencias | el publisher sigue con su propia factoría y ADM (como la original). Novedad: aplica la entrada y salida guardadas en ajustes (`DesktopAudioDevices.selectedInputId/OutputId`, que la app rellena) y, encima, la elegida en la sala; «Sistema por defecto» en la sala vuelve al predeterminado. |

### Selección compartida

`DesktopAudioDevices.selectedInputId` / `selectedOutputId`: selección del usuario para todo el proceso.
La fijan `selectAudio{Input,Output}DeviceById` y la app (al arrancar y al cambiar los ajustes); cada
`DesktopWebRtcManager` nuevo la aplica al inicializarse, así llamada y conferencia usan la misma.
`DesktopWebRtcManager.useSystemDefaultInput()/useSystemDefaultOutput()`, `applySharedAudioSelection()`
y `getPinnedInputDevice()` son nuevos.

### Prueba de micrófono

`DesktopMicrophoneLevelMeter` mide el nivel con un ADM de WebRTC (misma capa de audio y misma regla de
elección que las llamadas), sin APM. La pantalla de ajustes de audio de la app lo usa y, si WebRTC no
puede abrir la captura, vuelve a JavaSound.

### Logs

Las líneas `[AudioRoute]` salen en `app-console.log` aunque el nivel de la librería sea WARN:

- `WebRTC audio module created (audioLayer=…)`
- `local microphone track: echoCancellation=… noiseSuppression=… autoGainControl=… muted=…`
- `capture follows system default "…" (id=…) reason=…` o `capture device "…" (id=…) index=… reason=…`
- `capture state trigger=call-start … systemDefault=… pinned=…`
- `audio devices changed: …`, `active capture device disconnected …`,
  `ADM recording restarted …`, `capture device REJECTED by WebRTC …`
- `conference publisher ready: micEnabled=… pinnedInput=…`
- `microphone test started on …` / `microphone test FAILED …`

### No verificado en ejecución (sin JDK ni Windows aquí)

- Que el silencio venga del DMO: deducido del código de WebRTC (`WebRtcVoiceEngine::ApplyOptions` →
  `EnableBuiltInAEC`) y de que es la única diferencia de captura exclusiva de Windows.
- Que `setRecordingDevice` de webrtc-java resuelva el descriptor a índice en el momento de la llamada
  (código nativo no incluido en el jar de fuentes).
- Que el rol del predeterminado de `MediaDevices` coincida con el de comunicaciones que usa el ADM.

Pruebas: `AudioRouteResolverTest` (`./gradlew :shared:desktopTest`).

## 14. Ronda de calidad 2026-11-11

Revisión de cada cambio de `git diff 63a55d0 HEAD -- shared/src` con la versión original como
referencia: ningún camino puede quedar peor que en ella. Sin JDK: todo se verificó leyendo código y las
fuentes de webrtc-java 0.19.0 y Trixnity 4.22.7.

### Hallazgos

| camino | decisión |
|---|---|
| Hilo de `KmpSipRtc` y de sus callbacks (`Dispatchers.Default` en escritorio) | **restaurado**: `Dispatchers.Main` (EDT de Swing) como la original. Con `Default` el código que corría en serie en un hilo pasaba a un pool, y los callbacks de la app dejaban de llegar en el EDT. Sin kotlinx-coroutines-swing se usa `Default` y se avisa en el log. |
| `SipLogConfig.minLevel = WARN` filtraba también `LibraryLogBridge` | **corregido**: el listener de la app (log que se envía a desarrolladores) y los ficheros de logs SIP reciben de nuevo todos los niveles y los mensajes SIP completos (`bridgeMinLevel = DEBUG`, `bridgeFullSipMessages = true`), siempre sin secretos. La consola sigue con `minLevel`. ERROR vuelve a stdout, como la original. Un listener que lanza ya no rompe al código que escribió el log. |
| Contraseña cifrada con la clave perdida o dañada | **corregido**: se sigue leyendo vacía, pero ahora se avisa una vez por cuenta: `SipEvent.StoredCredentialUnreadable`, `KmpSipRtc.observeStoredCredentialErrors()` (también sirve si la app se suscribe tarde) y log ERROR. Guardar una contraseña nueva para la cuenta borra el aviso, sin notificar la vieja. |
| Movimiento de carpetas de datos (base de datos, Matrix) | **restaurado**: no se mueve nada. Un movimiento a medias (base sin su `-wal`, almacén de Matrix compartido por las dos marcas) obligaba a iniciar sesión otra vez. Si la ruta nueva no tiene datos y la antigua sí, se usa la antigua en su sitio. |
| Detección de captura de pantalla en Linux | **restaurado** línea a línea: `XDG_RUNTIME_DIR` obligatorio, solo `pipewire-0`, y `Class.forName("org.freedesktop.gstreamer.Gst")` inicializando la clase. La versión ampliada (`PIPEWIRE_REMOTE`, `pipewire-0-manager`, clase sin inicializar) elegía el portal en equipos X11 sin las librerías nativas de GStreamer, donde el portal no arranca y antes se usaba el capturador nativo. El resultado de GStreamer se calcula una vez y su fallo se registra. |
| `SipReconnectionManager` con el monitor de red del núcleo | **restaurado**: vuelve a su monitor propio sin inicializar (como la original y Android/iOS). Activarlo añadía una segunda cadena de REGISTER en paralelo a la de `SharedWebSocketManager`. Tras suspensión o caída de red: el ping de OkHttp (20 s) da el transporte por muerto → reconexión con backoff 2–30 s + 10 % de jitter → re-REGISTER solo de las cuentas en NONE/FAILED; un único camino, sin REGISTER duplicados. `RegistrationGuardianManager` sigue compartiendo el monitor del núcleo (mismos valores, un hilo menos). |
| `SipCoreManager.isNetworkAvailable()` en escritorio | **corregido**: lee el monitor del núcleo; antes leía uno sin inicializar y siempre decía que no había red (solo diagnóstico). |
| Cierre de sesión (`SipCoreManager.dispose`) | **corregido** (solo escritorio): libera también el `DesktopWebRtcManager` (factoría, ADM y sus hilos nativos, escucha de dispositivos). Antes cada cierre de sesión dejaba uno vivo. |
| Fallos tragados con `runCatching` | **corregido**: se registran en WARN en `DesktopPeerConnectionController`, `DesktopAudioDevices`, `DesktopRemoteAudioGain` y `SipEngineErrors`. `awaitTermination` del pacer conserva la interrupción del hilo. |
| Registro, llamada, respuesta, retener/reanudar, DTMF, silencio, multillamada | seguro: el BYE llama a `releaseCallResources()` = `dispose()` (lo mismo que la original); con otras llamadas activas WebRTC sigue vivo, sin cambios; `CONNECTED` respeta el silencio; el remitente DTMF se toma del sender de audio como antes. |
| Tono de llamada y aviso de llamada en espera | seguro: `JavaSoundDevices` intenta la salida elegida y, si no puede, la del sistema (la original: la del sistema). |
| Selección de salida y entrada, micro en Windows | seguro: revisado en la sección 13. |
| Grabación | seguro: `~/CallRecordings` como la original; silencio mientras el micro está silenciado. |
| Matrix (`highlight_count`) | seguro: `client.api.sync.subscribe(Priority.AFTER_DEFAULT, …)` existe con esa firma en Trixnity 4.22.7 (`ClientEventEmitter`); el fichero vive en el almacén que se esté usando. |
| Conferencia: publicar/recibir, cámara, pantallas y ventanas | seguro: la cámara no cambia; las fuentes nativas llevan prefijo `screen:`/`window:` y un id sin prefijo se trata como pantalla, así que los ids guardados por la original siguen valiendo; las ventanas usan `VideoDesktopSource.setSourceId(id, true)` (verificado en 0.19.0). |
| Conferencia: volumen por participante | seguro según el código: 100 % = mezclador nativo, 0 % = pista deshabilitada, otro valor = JavaSound con ganancia; si la línea falla vuelve la salida nativa. |
| Conferencia: reconexión | sin cambios frente a la original: 3 reintentos (1, 2 y 3 s) tras caer la señalización; agotados o con el publisher en FAILED la sala queda en DISCONNECTED/ERROR. |
| Conferencia: hablante activo y simulcast | hablante activo por `SpeakersChanged` del SFU; simulcast no existe en escritorio y no se añade en esta ronda. |

### API nueva (compatible)

`SipStoredCredentialError`, `SipEvent.StoredCredentialUnreadable`,
`KmpSipRtc.getStoredCredentialErrors()`/`observeStoredCredentialErrors()`,
`SipLogConfig.bridgeMinLevel`/`bridgeFullSipMessages`/`isBridgeEnabled()`.

### No verificado en ejecución

- Que el static init de `org.freedesktop.gstreamer.Gst` falle sin las librerías nativas (el jar no
  está aquí); si no fallara, la diferencia que decide es la detección de PipeWire.
- Que `Dispatchers.Main` de kotlinx-coroutines-swing esté en el classpath de la app (lo aporta Compose
  Desktop; la original dependía de lo mismo).
- Tiempos reales de recuperación tras suspensión (dependen del ping de OkHttp y del backoff).

Pruebas nuevas: `DesktopLoggerTest`, `SipStoredCredentialErrorsTest`; `DesktopDataDirsTest` cubre la
elección de carpeta sin mover datos.
