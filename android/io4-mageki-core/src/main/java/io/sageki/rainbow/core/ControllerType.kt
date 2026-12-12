package io.sageki.rainbow.core

import android.hardware.usb.UsbDevice
import java.io.Closeable

enum class ControllerType {
    RAINBOW,
    ONTROLLER,
}

interface ControllerTransport : Closeable {
    val device: UsbDevice

    interface Listener {
        fun onInputState(state: RainbowIo4State)
        fun onDisconnected(reason: String)
    }

    fun start(listener: Listener)

    fun writeLedChannels(channels18: ByteArray)
}
