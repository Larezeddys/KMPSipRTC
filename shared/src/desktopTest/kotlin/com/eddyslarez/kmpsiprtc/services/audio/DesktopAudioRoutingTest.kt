package com.eddyslarez.kmpsiprtc.services.audio

import com.eddyslarez.kmpsiprtc.data.models.AudioUnitTypes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopAudioRoutingTest {

    @Test
    fun alCerrarLaConferenciaVuelveLaSalidaDeLaLlamada() {
        val selection = OwnedDeviceSelection()
        val call = Any()
        val conference = Any()
        selection.set(call, "Jabra Evolve2 65")
        selection.set(conference, "LG HDR 4K")
        assertEquals("LG HDR 4K", selection.current())
        selection.set(conference, null)
        assertEquals("Jabra Evolve2 65", selection.current())
    }

    @Test
    fun sinNingunaEleccionSigueAlSistema() {
        val selection = OwnedDeviceSelection()
        val owner = Any()
        selection.set(owner, "USB Audio Device")
        selection.set(owner, null)
        assertNull(selection.current())
        selection.set(Any(), " ")
        assertNull(selection.current())
    }

    @Test
    fun mandaElUltimoQueElige() {
        val selection = OwnedDeviceSelection()
        val a = Any()
        val b = Any()
        selection.set(a, "A")
        selection.set(b, "B")
        selection.set(a, "A2")
        assertEquals("A2", selection.current())
    }

    @Test
    fun javaSoundEnLinuxNoUsaMezcladoresDeHardware() {
        assertTrue(JavaSoundDevices.isDirectHardwareMixer("Device [plughw:1,0]"))
        assertTrue(JavaSoundDevices.isDirectHardwareMixer("PCH [hw:0,0]"))
        assertTrue(JavaSoundDevices.isDirectHardwareMixer("Port Device [hw:1]"))
        assertFalse(JavaSoundDevices.isDirectHardwareMixer("default [default]"))
        assertFalse(JavaSoundDevices.isDirectHardwareMixer("pulse [pulse]"))
        assertFalse(JavaSoundDevices.isDirectHardwareMixer("Speakers (Realtek(R) Audio)"))
    }

    @Test
    fun bluetoothDePulseSeReconocePorElDescriptor() {
        assertEquals(
            AudioUnitTypes.BLUETOOTH,
            DesktopAudioDeviceTypes.output("WH-1000XM4", "bluez_output.00_11_22_33_44_55.1"),
        )
        assertEquals(
            AudioUnitTypes.BLUETOOTH,
            DesktopAudioDeviceTypes.input("WH-1000XM4", "bluez_input.00:11:22:33:44:55"),
        )
        assertEquals(
            AudioUnitTypes.BLUETOOTH,
            DesktopAudioDeviceTypes.input("Headset (WH-1000XM4 Hands-Free AG Audio)", "{0.0.1.00000000}.{abcd}"),
        )
        assertEquals(
            AudioUnitTypes.USB,
            DesktopAudioDeviceTypes.input("USB Audio Device Моно", "alsa_input.usb-GeneralPlus_USB_Audio_Device-00.mono-fallback"),
        )
        assertEquals(AudioUnitTypes.SPEAKER, DesktopAudioDeviceTypes.output("Встроенное аудио", "alsa_output.pci-0000_00_1f.3"))
    }
}
