package dev.screencopy.sender

import android.os.ParcelFileDescriptor
import java.io.IOException
import java.net.InetAddress
import java.net.MulticastSocket

internal class DiscoverySocket private constructor(private val descriptor: ParcelFileDescriptor) {
    data class Packet(val bytes: ByteArray, val source: InetAddress, val interfaceIndex: Int)

    fun receive(): Packet? {
        val bytes = ByteArray(DISCOVERY_MAX_PACKET_BYTES + 1)
        val address = ByteArray(16)
        val metadata = IntArray(2)
        val length = try {
            receiveNative(descriptor.fd, bytes, address, metadata)
        } catch (e: LinkageError) {
            throw IOException("Discovery socket support is unavailable", e)
        }
        if (length < 0) return null
        val addressLength = when (metadata[1]) {
            4 -> 4
            6 -> 16
            else -> throw IOException("Missing discovery source family")
        }
        return Packet(bytes.copyOf(length), InetAddress.getByAddress(address.copyOf(addressLength)), metadata[0])
    }

    fun close() = descriptor.close()

    companion object {
        private val nativeLoaded: Unit by lazy {
            try {
                System.loadLibrary("screencopy_discovery")
            } catch (e: LinkageError) {
                throw IOException("Discovery socket support is unavailable", e)
            }
        }

        fun open(socket: MulticastSocket): DiscoverySocket {
            nativeLoaded
            val descriptor = ParcelFileDescriptor.fromDatagramSocket(socket)
                ?: throw IOException("Discovery socket is closed")
            try {
                configureNative(descriptor.fd)
                return DiscoverySocket(descriptor)
            } catch (e: LinkageError) {
                descriptor.close()
                throw IOException("Discovery socket support is unavailable", e)
            } catch (e: Exception) {
                descriptor.close()
                throw e
            }
        }

        @JvmStatic private external fun configureNative(fd: Int)
        @JvmStatic private external fun receiveNative(
            fd: Int, bytes: ByteArray, address: ByteArray, metadata: IntArray
        ): Int
    }
}
