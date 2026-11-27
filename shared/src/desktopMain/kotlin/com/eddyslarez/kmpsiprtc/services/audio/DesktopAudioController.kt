package com.eddyslarez.kmpsiprtc.services.audio

import com.eddyslarez.kmpsiprtc.data.models.AudioDevice
import com.eddyslarez.kmpsiprtc.data.models.AudioUnit
import com.eddyslarez.kmpsiprtc.data.models.AudioUnitCompatibilities
import com.eddyslarez.kmpsiprtc.data.models.AudioUnitTypes
import com.eddyslarez.kmpsiprtc.data.models.DeviceConnectionState
import com.eddyslarez.kmpsiprtc.platform.log
import dev.onvoid.webrtc.media.audio.AudioDeviceModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import dev.onvoid.webrtc.media.audio.AudioDevice as RtcAudioDevice

/**
 * Dispositivos de audio de una llamada sobre el ADM de WebRTC: la lista, los ids
 * ([AudioDevice.descriptor]) y el dispositivo que se aplica salen del mismo módulo que reproduce y
 * captura. Sin ADM se enumera con `MediaDevices`.
 *
 * Sin elección del usuario (o si elige el predeterminado) el ADM no se toca y usa el dispositivo por
 * defecto del sistema, como la versión original; ver [AudioRouteResolver].
 *
 * @param captureActive `true` si el ADM está capturando para un envío de audio en curso; decide si
 *   hay que reabrir la captura cuando desaparece el micrófono que se estaba usando.
 */
class DesktopAudioController(
    private var audioDeviceModule: AudioDeviceModule?,
    private val onDeviceChanged: (AudioDevice?) -> Unit,
    private val captureActive: () -> Boolean = { false },
) {
    private val TAG = "DesktopAudioController"
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val routeLock = Any()
    @Volatile
    private var disposed = false

    @Volatile
    private var inputs: List<AudioDevice> = emptyList()

    @Volatile
    private var outputs: List<AudioDevice> = emptyList()

    @Volatile
    private var isStarted = false

    /** Mientras se inyecta audio de traducción el ADM no captura: cambiar de micro no debe reabrirlo. */
    @Volatile
    internal var recordingSuspended = false

    @Volatile
    private var activeInputId: String? = null

    @Volatile
    private var activeOutputId: String? = null

    @Volatile
    private var activeInputIndex = -1

    @Volatile
    private var activeOutputIndex = -1

    @Volatile
    private var inputPinned = false

    @Volatile
    private var outputPinned = false

    /** Predeterminado del sistema cuando arrancó la captura siguiendo al sistema (ADM sin fijar). */
    @Volatile
    private var captureSystemDefaultId: String? = null

    private var lastInputRouteLog: String? = null
    private var lastOutputRouteLog: String? = null

    @Volatile
    var preferredInputId: String? = null
        private set

    @Volatile
    var preferredOutputId: String? = null
        private set

    private var monitoring = false

    private val _availableDevices = MutableStateFlow<List<AudioDevice>>(emptyList())
    val availableDevices: StateFlow<List<AudioDevice>> = _availableDevices.asStateFlow()

    fun updateAudioDeviceModule(adm: AudioDeviceModule?) {
        synchronized(lock) {
            audioDeviceModule = adm
            activeInputId = null
            activeOutputId = null
            activeInputIndex = -1
            activeOutputIndex = -1
            inputPinned = false
            outputPinned = false
        }
        scanDevices()
        syncRoutes("adm-updated")
    }

    // ==================== INITIALIZATION ====================

    fun initialize() {
        scanDevices()
        synchronized(lock) {
            if (!monitoring) {
                monitoring = true
                DesktopAudioDevices.startMonitoring()
                coroutineScope.launch {
                    DesktopAudioDevices.devices.drop(1).collect { onSystemDevicesChanged() }
                }
            }
        }
        log.d(TAG) { "AudioController initialized: ${inputs.size} inputs, ${outputs.size} outputs" }
    }

    /** Restaura la selección de una sesión anterior del mismo gestor. */
    fun restorePreferences(inputId: String?, outputId: String?) {
        preferredInputId = inputId
        preferredOutputId = outputId
        syncRoutes("restore")
    }

    fun startForCall() {
        val firstStart = !isStarted
        isStarted = true
        scanDevices()
        syncRoutes("call-start")
        if (firstStart) {
            captureSystemDefaultId = if (inputPinned) null else systemDefault(inputs)?.descriptor
            logCaptureState("call-start")
        }
    }

    fun stop() {
        isStarted = false
    }

    fun dispose() {
        stop()
        synchronized(routeLock) {
            disposed = true
            synchronized(lock) {
                if (monitoring) {
                    monitoring = false
                    DesktopAudioDevices.stopMonitoring()
                }
                audioDeviceModule = null
            }
        }
        DesktopAudioRouting.release(this)
        coroutineScope.cancel()
    }

    // ==================== DEVICE MANAGEMENT ====================

    fun setActiveRoute(audioUnitType: AudioUnitTypes): Boolean {
        val device = outputs.firstOrNull { it.audioUnit.type == audioUnitType }
            ?: run {
                scanDevices()
                outputs.firstOrNull { it.audioUnit.type == audioUnitType }
            }
            ?: return false.also { log.w(TAG) { "Route $audioUnitType not available" } }
        preferredOutputId = device.descriptor
        return syncOutput("user")
    }

    fun getActiveRoute(): AudioUnitTypes? =
        getCurrentOutputDevice()?.audioUnit?.type ?: AudioUnitTypes.SPEAKER

    fun getAvailableRoutes(): Set<AudioUnitTypes> =
        outputs.map { it.audioUnit.type }.toSet().ifEmpty { setOf(AudioUnitTypes.SPEAKER) }

    fun getAllDevices(): Pair<List<AudioDevice>, List<AudioDevice>> {
        scanDevices()
        return inputs to outputs
    }

    /** Devuelve `false` si el dispositivo no existe o el ADM lo rechaza. */
    fun changeOutputDevice(device: AudioDevice): Boolean {
        val target = resolveOutput(device.descriptor) ?: resolveOutput(device.name)
        if (target == null) {
            log.w(TAG) { "Output device not found: ${device.name}" }
            return false
        }
        preferredOutputId = target.descriptor
        return syncOutput("user")
    }

    /** Devuelve `false` si el dispositivo no existe o el ADM lo rechaza. */
    fun changeInputDevice(device: AudioDevice): Boolean {
        val target = resolveInput(device.descriptor) ?: resolveInput(device.name)
        if (target == null) {
            log.w(TAG) { "Input device not found: ${device.name}" }
            return false
        }
        preferredInputId = target.descriptor
        return syncInput("user")
    }

    /**
     * Acepta id estable, nombre exacto o nombre equivalente (selecciones antiguas guardadas por nombre).
     * Si no existe ahora se recuerda igualmente (se aplica cuando vuelva) y se usa el predeterminado.
     */
    fun selectOutputByQuery(query: String): Boolean {
        val target = resolveOutput(query)
        preferredOutputId = target?.descriptor ?: query
        val applied = syncOutput("user")
        if (target == null) log.w(TAG) { "Output device not found for query" }
        return target != null && applied
    }

    fun selectInputByQuery(query: String): Boolean {
        val target = resolveInput(query)
        preferredInputId = target?.descriptor ?: query
        val applied = syncInput("user")
        if (target == null) log.w(TAG) { "Input device not found for query" }
        return target != null && applied
    }

    /** Olvida la elección de entrada y vuelve al micrófono predeterminado del sistema. */
    fun useSystemDefaultInput() {
        preferredInputId = null
        syncInput("user-default")
    }

    /** Olvida la elección de salida y vuelve a la salida predeterminada del sistema. */
    fun useSystemDefaultOutput() {
        preferredOutputId = null
        syncOutput("user-default")
    }

    fun getCurrentInputDevice(): AudioDevice? =
        inputs.firstOrNull { it.descriptor == activeInputId }
            ?: inputs.firstOrNull { it.audioUnit.isDefault }
            ?: inputs.firstOrNull()

    fun getCurrentOutputDevice(): AudioDevice? =
        outputs.firstOrNull { it.descriptor == activeOutputId }
            ?: outputs.firstOrNull { it.audioUnit.isDefault }
            ?: outputs.firstOrNull()

    /** El dispositivo de entrada fijado en el ADM, o `null` si sigue al predeterminado del sistema. */
    fun getPinnedInputDevice(): AudioDevice? =
        if (inputPinned) inputs.firstOrNull { it.descriptor == activeInputId } else null

    fun getAvailableAudioUnits(): Set<AudioUnit> {
        scanDevices()
        return (inputs + outputs).map { it.audioUnit }.toSet()
    }

    fun getCurrentActiveAudioUnit(): AudioUnit? =
        getCurrentOutputDevice()?.audioUnit?.copy(isCurrent = true)

    fun updateCurrentDeviceState() {
        refreshCurrentFlags()
    }

    fun refreshDevices() {
        scanDevices()
        onDeviceChanged(getCurrentOutputDevice())
    }

    /**
     * Con elección del usuario la reaplica. Sin ella no fija nada en el ADM (la versión original
     * tampoco lo hacía): Windows y macOS ya pasan la salida por defecto a los auriculares o al
     * Bluetooth recién conectados y el ADM sin fijar los sigue.
     */
    fun refreshWithBluetoothPriority() {
        scanDevices()
        if (preferredOutputId != null) {
            syncOutput("bluetooth-refresh")
            return
        }
        refreshCurrentFlags()
        onDeviceChanged(getCurrentOutputDevice())
    }

    // ==================== PRIVATE HELPERS ====================

    private fun resolveOutput(query: String): AudioDevice? {
        if (outputs.isEmpty()) scanDevices()
        return AudioDeviceNameMatcher.resolve(query, outputs, { it.descriptor }, { it.name })
            ?: run {
                scanDevices()
                AudioDeviceNameMatcher.resolve(query, outputs, { it.descriptor }, { it.name })
            }
    }

    private fun resolveInput(query: String): AudioDevice? {
        if (inputs.isEmpty()) scanDevices()
        return AudioDeviceNameMatcher.resolve(query, inputs, { it.descriptor }, { it.name })
            ?: run {
                scanDevices()
                AudioDeviceNameMatcher.resolve(query, inputs, { it.descriptor }, { it.name })
            }
    }

    private fun syncRoutes(trigger: String) {
        syncInput(trigger)
        syncOutput(trigger)
    }

    private fun systemDefault(devices: List<AudioDevice>): AudioDevice? =
        devices.firstOrNull { it.audioUnit.isDefault }

    private fun List<AudioDevice>.toCandidates(): List<RouteCandidate> =
        map { RouteCandidate(it.descriptor, it.name, it.audioUnit.isDefault) }

    /** Devuelve `false` solo si el ADM rechazó el dispositivo. */
    private fun syncInput(trigger: String): Boolean = synchronized(routeLock) {
        if (disposed) return@synchronized false
        val current = inputs
        val decision = AudioRouteResolver.resolve(preferredInputId, current.toCandidates(), inputPinned, activeInputId)
        when (decision) {
            is RouteDecision.FollowSystem -> {
                activeInputId = null
                activeInputIndex = -1
                DesktopAudioRouting.setInput(this, null)
                refreshCurrentFlags()
                logInputRoute(
                    "capture follows system default ${DesktopAudioLog.describe(decision.systemDefault?.name, decision.systemDefault?.id)}" +
                        " reason=${decision.reason} trigger=$trigger"
                )
                true
            }
            is RouteDecision.UseDevice -> {
                val index = current.indexOfFirst { it.descriptor == decision.device.id }
                val device = current.getOrNull(index) ?: return@synchronized false
                if (inputPinned && device.descriptor == activeInputId && index == activeInputIndex) return@synchronized true
                applyInput(device, index, decision.reason, trigger)
            }
        }
    }

    private fun applyInput(device: AudioDevice, index: Int, reason: RouteReason, trigger: String): Boolean {
        val native = device.nativeDevice as? RtcAudioDevice
        val adm = audioDeviceModule
        if (adm != null && native != null) {
            if (!applyRecording(adm, native)) {
                DesktopAudioLog.info(
                    "capture device REJECTED by WebRTC ${DesktopAudioLog.describe(device.name, device.descriptor)} trigger=$trigger"
                )
                return false
            }
            inputPinned = true
        }
        synchronized(lock) {
            activeInputId = device.descriptor
            activeInputIndex = index
        }
        DesktopAudioRouting.setInput(this, native?.name)
        refreshCurrentFlags()
        logInputRoute(
            "capture device ${DesktopAudioLog.describe(device.name, device.descriptor)} index=$index" +
                " reason=$reason trigger=$trigger callActive=$isStarted suspended=$recordingSuspended"
        )
        onDeviceChanged(device)
        return true
    }

    private fun syncOutput(trigger: String): Boolean = synchronized(routeLock) {
        if (disposed) return@synchronized false
        val current = outputs
        val decision = AudioRouteResolver.resolve(preferredOutputId, current.toCandidates(), outputPinned, activeOutputId)
        when (decision) {
            is RouteDecision.FollowSystem -> {
                activeOutputId = null
                activeOutputIndex = -1
                DesktopAudioRouting.setOutput(this, null)
                refreshCurrentFlags()
                logOutputRoute(
                    "playout follows system default ${DesktopAudioLog.describe(decision.systemDefault?.name, decision.systemDefault?.id)}" +
                        " reason=${decision.reason} trigger=$trigger"
                )
                true
            }
            is RouteDecision.UseDevice -> {
                val index = current.indexOfFirst { it.descriptor == decision.device.id }
                val device = current.getOrNull(index) ?: return@synchronized false
                if (outputPinned && device.descriptor == activeOutputId && index == activeOutputIndex) return@synchronized true
                applyOutput(device, index, decision.reason, trigger)
            }
        }
    }

    private fun applyOutput(device: AudioDevice, index: Int, reason: RouteReason, trigger: String): Boolean {
        val native = device.nativeDevice as? RtcAudioDevice
        val adm = audioDeviceModule
        if (adm != null && native != null) {
            if (!applyPlayout(adm, native)) {
                DesktopAudioLog.info(
                    "playout device REJECTED by WebRTC ${DesktopAudioLog.describe(device.name, device.descriptor)} trigger=$trigger"
                )
                return false
            }
            outputPinned = true
        }
        synchronized(lock) {
            activeOutputId = device.descriptor
            activeOutputIndex = index
        }
        DesktopAudioRouting.setOutput(this, native?.name)
        refreshCurrentFlags()
        logOutputRoute(
            "playout device ${DesktopAudioLog.describe(device.name, device.descriptor)} index=$index" +
                " reason=$reason trigger=$trigger callActive=$isStarted"
        )
        onDeviceChanged(device)
        return true
    }

    private fun logInputRoute(line: String) {
        val key = line.substringBefore(" trigger=")
        if (key == lastInputRouteLog) return
        lastInputRouteLog = key
        DesktopAudioLog.info(line)
    }

    private fun logOutputRoute(line: String) {
        val key = line.substringBefore(" trigger=")
        if (key == lastOutputRouteLog) return
        lastOutputRouteLog = key
        DesktopAudioLog.info(line)
    }

    private fun logCaptureState(trigger: String) {
        val defaultIn = systemDefault(inputs)
        val pinned = getPinnedInputDevice()
        DesktopAudioLog.info(
            "capture state trigger=$trigger adm=${audioDeviceModule != null} inputs=${inputs.size}" +
                " systemDefault=${DesktopAudioLog.describe(defaultIn?.name, defaultIn?.descriptor)}" +
                " pinned=${pinned?.let { DesktopAudioLog.describe(it.name, it.descriptor) } ?: "no (ADM default)"}" +
                " preferredSet=${preferredInputId != null} suspended=$recordingSuspended"
        )
    }

    /**
     * El ADM rechaza cambiar de dispositivo con la reproducción ya inicializada; en llamada se
     * detiene, se cambia y se vuelve a arrancar.
     */
    private fun applyPlayout(adm: AudioDeviceModule, device: RtcAudioDevice): Boolean {
        try {
            adm.setPlayoutDevice(device)
            return true
        } catch (first: Throwable) {
            if (!isStarted) {
                log.w(TAG) { "WebRTC rejected playout device: ${first.message}" }
                return false
            }
        }
        return try {
            adm.stopPlayout()
            adm.setPlayoutDevice(device)
            adm.initPlayout()
            adm.startPlayout()
            DesktopAudioLog.info("playout restarted on the new device")
            true
        } catch (t: Throwable) {
            log.e(TAG) { "Error switching playout device during call: ${t.message}" }
            false
        }
    }

    private fun applyRecording(adm: AudioDeviceModule, device: RtcAudioDevice): Boolean {
        try {
            adm.setRecordingDevice(device)
            return true
        } catch (first: Throwable) {
            if (!isStarted) {
                log.w(TAG) { "WebRTC rejected recording device: ${first.message}" }
                return false
            }
        }
        return try {
            adm.stopRecording()
            adm.setRecordingDevice(device)
            if (!recordingSuspended) {
                adm.initRecording()
                adm.startRecording()
                DesktopAudioLog.info("ADM recording restarted on the new device")
            } else {
                DesktopAudioLog.info("ADM recording device changed; capture stays closed (translation injection)")
            }
            true
        } catch (t: Throwable) {
            log.e(TAG) { "Error switching recording device during call: ${t.message}" }
            false
        }
    }

    /**
     * Con el ADM sin fijar, WebRTC vuelve a elegir el predeterminado al abrir la captura. Si el
     * micrófono que se estaba usando desaparece en plena llamada, la captura de Windows se detiene;
     * se reabre para que tome el nuevo predeterminado. No se cambia de micro a mitad de llamada solo
     * porque cambie el predeterminado (la versión original tampoco): la siguiente llamada lo usa.
     */
    private fun restartCaptureOnSystemDefault(previousDefaultId: String) {
        val adm = audioDeviceModule ?: return
        if (inputPinned || !isStarted || recordingSuspended) return
        if (inputs.any { it.descriptor == previousDefaultId }) return
        if (!captureActive()) return
        val newDefault = systemDefault(inputs)
        try {
            adm.stopRecording()
            adm.initRecording()
            adm.startRecording()
            captureSystemDefaultId = newDefault?.descriptor
            DesktopAudioLog.info(
                "capture device disconnected (id=$previousDefaultId); ADM recording restarted on system default " +
                    DesktopAudioLog.describe(newDefault?.name, newDefault?.descriptor)
            )
        } catch (t: Throwable) {
            DesktopAudioLog.info("capture restart after disconnection FAILED: ${t::class.simpleName}: ${t.message}")
        }
    }

    private fun onSystemDevicesChanged() {
        val changed = synchronized(routeLock) {
            if (disposed) return
            applySystemDevicesChange()
        }
        if (changed) onDeviceChanged(getCurrentOutputDevice())
    }

    private fun applySystemDevicesChange(): Boolean {
        val before = inputs.map { it.descriptor to it.audioUnit.isDefault } to outputs.map { it.descriptor to it.audioUnit.isDefault }
        val previousInputId = activeInputId
        val previousOutputId = activeOutputId
        scanDevices()
        val after = inputs.map { it.descriptor to it.audioUnit.isDefault } to outputs.map { it.descriptor to it.audioUnit.isDefault }
        if (before == after) return false

        val defaultIn = systemDefault(inputs)
        DesktopAudioLog.info(
            "audio devices changed: inputs=${inputs.size} outputs=${outputs.size}" +
                " systemDefaultInput=${DesktopAudioLog.describe(defaultIn?.name, defaultIn?.descriptor)}"
        )
        if (previousInputId != null && inputs.none { it.descriptor == previousInputId }) {
            DesktopAudioLog.info("active capture device disconnected (id=$previousInputId); switching to system default")
        }
        if (previousOutputId != null && outputs.none { it.descriptor == previousOutputId }) {
            DesktopAudioLog.info("active playout device disconnected (id=$previousOutputId); switching to system default")
        }
        syncRoutes("hot-plug")
        captureSystemDefaultId?.let { restartCaptureOnSystemDefault(it) }
        return true
    }

    /** Bajo [routeLock], como [dispose]: nunca se enumera un ADM que se está liberando. */
    private fun scanDevices() = synchronized(routeLock) {
        val adm = audioDeviceModule
        val defaultIn = DesktopAudioDevices.defaultCaptureDevice()
        val defaultOut = DesktopAudioDevices.defaultRenderDevice()
        val rtcInputs = adm?.let { module -> runCatching { module.recordingDevices.orEmpty().filterNotNull() }.getOrNull() }
            ?: DesktopAudioDevices.captureDevices()
        val rtcOutputs = adm?.let { module -> runCatching { module.playoutDevices.orEmpty().filterNotNull() }.getOrNull() }
            ?: DesktopAudioDevices.renderDevices()

        val newInputs = rtcInputs.map { toAudioDevice(it, isOutput = false, isDefault = DesktopAudioDevices.isDefault(it, defaultIn)) }
            .ifEmpty { listOf(createDefaultMicrophone()) }
        val newOutputs = rtcOutputs.map { toAudioDevice(it, isOutput = true, isDefault = DesktopAudioDevices.isDefault(it, defaultOut)) }
            .ifEmpty { listOf(createDefaultSpeaker()) }

        synchronized(lock) {
            inputs = newInputs
            outputs = newOutputs
        }
        refreshCurrentFlags()
    }

    private fun refreshCurrentFlags() {
        synchronized(lock) {
            val currentIn = activeInputId
            val currentOut = activeOutputId
            inputs = inputs.map { it.withCurrent(if (currentIn == null) it.audioUnit.isDefault else it.descriptor == currentIn) }
            outputs = outputs.map { it.withCurrent(if (currentOut == null) it.audioUnit.isDefault else it.descriptor == currentOut) }
            _availableDevices.value = inputs + outputs
        }
    }

    private fun AudioDevice.withCurrent(current: Boolean): AudioDevice =
        if (audioUnit.isCurrent == current) this else copy(audioUnit = audioUnit.copy(isCurrent = current))

    private fun toAudioDevice(device: RtcAudioDevice, isOutput: Boolean, isDefault: Boolean): AudioDevice {
        val name = device.name.orEmpty()
        val descriptor = DesktopAudioDevices.idOf(device)
        val type = if (isOutput) {
            DesktopAudioDeviceTypes.output(name, descriptor)
        } else {
            DesktopAudioDeviceTypes.input(name, descriptor)
        }
        return AudioDevice(
            name = name,
            descriptor = descriptor,
            nativeDevice = device,
            isOutput = isOutput,
            audioUnit = AudioUnit(
                type = type,
                capability = if (isOutput) AudioUnitCompatibilities.PLAY else AudioUnitCompatibilities.RECORD,
                isCurrent = false,
                isDefault = isDefault
            ),
            connectionState = DeviceConnectionState.CONNECTED,
            isWireless = type == AudioUnitTypes.BLUETOOTH,
            supportsHDVoice = !isOutput || type != AudioUnitTypes.SPEAKER,
            latency = when (type) {
                AudioUnitTypes.BLUETOOTH -> 50
                AudioUnitTypes.HEADSET, AudioUnitTypes.HEADPHONES -> 10
                else -> 20
            }
        )
    }

    private fun createDefaultMicrophone(): AudioDevice = AudioDevice(
        name = "Default Microphone",
        descriptor = "default_mic",
        nativeDevice = null,
        isOutput = false,
        audioUnit = AudioUnit(
            type = AudioUnitTypes.MICROPHONE,
            capability = AudioUnitCompatibilities.RECORD,
            isCurrent = true,
            isDefault = true
        ),
        connectionState = DeviceConnectionState.CONNECTED,
        supportsHDVoice = true,
        latency = 10
    )

    private fun createDefaultSpeaker(): AudioDevice = AudioDevice(
        name = "Default Speaker",
        descriptor = "default_speaker",
        nativeDevice = null,
        isOutput = true,
        audioUnit = AudioUnit(
            type = AudioUnitTypes.SPEAKER,
            capability = AudioUnitCompatibilities.PLAY,
            isCurrent = true,
            isDefault = true
        ),
        connectionState = DeviceConnectionState.CONNECTED,
        latency = 20
    )

    // ==================== DIAGNOSTICS ====================

    fun diagnose(): String {
        val (ins, outs) = getAllDevices()
        return buildString {
            appendLine("=== Desktop Audio Diagnostics ===")
            appendLine("Started: $isStarted")
            appendLine("ADM: ${audioDeviceModule != null}")
            appendLine("Input pinned: $inputPinned, output pinned: $outputPinned")
            appendLine("Active Route: ${getActiveRoute()}")
            appendLine("Current Input: ${getCurrentInputDevice()?.name ?: "none"}")
            appendLine("Current Output: ${getCurrentOutputDevice()?.name ?: "none"}")
            appendLine("\nInput Devices: ${ins.size}")
            ins.forEach { appendLine("  - ${it.name} (${it.audioUnit.type}) current=${it.audioUnit.isCurrent}") }
            appendLine("\nOutput Devices: ${outs.size}")
            outs.forEach { appendLine("  - ${it.name} (${it.audioUnit.type}) current=${it.audioUnit.isCurrent}") }
        }
    }
}

/**
 * Tipo de un dispositivo por su nombre y su descriptor. PulseAudio y PipeWire describen los
 * Bluetooth por el modelo («WH-1000XM4»), sin la palabra «bluetooth»; su descriptor sí lleva
 * `bluez_`. En Windows el perfil manos libres se anuncia como «Hands-Free».
 */
internal object DesktopAudioDeviceTypes {
    fun input(name: String, descriptor: String): AudioUnitTypes {
        val lowerName = name.lowercase()
        return when {
            isBluetooth(lowerName, descriptor) -> AudioUnitTypes.BLUETOOTH
            lowerName.contains("headset") || lowerName.contains("headphone") -> AudioUnitTypes.HEADSET
            lowerName.contains("usb") -> AudioUnitTypes.USB
            else -> AudioUnitTypes.MICROPHONE
        }
    }

    fun output(name: String, descriptor: String): AudioUnitTypes {
        val lowerName = name.lowercase()
        return when {
            isBluetooth(lowerName, descriptor) -> AudioUnitTypes.BLUETOOTH
            lowerName.contains("headset") -> AudioUnitTypes.HEADSET
            lowerName.contains("headphone") || lowerName.contains("auricular") -> AudioUnitTypes.HEADPHONES
            lowerName.contains("hdmi") || lowerName.contains("displayport") -> AudioUnitTypes.HDMI
            lowerName.contains("usb") -> AudioUnitTypes.USB
            else -> AudioUnitTypes.SPEAKER
        }
    }

    private fun isBluetooth(lowerName: String, descriptor: String): Boolean =
        lowerName.contains("bluetooth") || lowerName.contains("hands-free") ||
            descriptor.lowercase().contains("bluez")
}
