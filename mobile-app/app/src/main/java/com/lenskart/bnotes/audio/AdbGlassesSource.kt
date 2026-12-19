package com.lenskart.bnotes.audio

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.SecureRandom
import java.util.UUID

/**
 * USB fallback for B Lens: ADB forwards Mac loopback to a per-recording Unix socket and the Mac
 * speaks blens/1 over it (see [GlassesProtocol]). No network is involved, so airplane mode is fine.
 * Only the debug build offers this source: the sender obtains the session id via the app's run-as UID,
 * and only shell or root peers (adbd) are accepted.
 */
class AdbGlassesSource(
    cacheDir: File,
    private val ended: (String?) -> Unit
) : AudioSource {
    override val sampleRate = BLens.SAMPLE_RATE
    private val ticket = File(cacheDir, "glasses-session")
    private val token = UUID.randomUUID().toString().replace("-", "")
    private val tag = SecureRandom().nextInt(255) + 1
    @Volatile private var server: LocalServerSocket? = null
    @Volatile private var client: LocalSocket? = null
    @Volatile private var control: OutputStream? = null
    @Volatile private var stopped = false
    private var worker: Thread? = null

    override fun start(onChunk: (FloatArray) -> Unit) {
        val listener = LocalServerSocket("bnotes.glasses.$token")
        server = listener
        worker = Thread({
            var error: String? = null
            try {
                ticket.writeText(token)
                while (!stopped) {
                    val peer = listener.accept()
                    client = peer
                    if (stopped) break
                    if (peer.peerCredentials.uid !in setOf(2000, 0)) {
                        peer.close()
                        continue
                    }
                    ticket.delete()
                    peer.soTimeout = 15000
                    val output = peer.outputStream
                    error = GlassesProtocol.receive(peer.inputStream, output, token, tag,
                        onStarted = { control = output }, onChunk = onChunk)
                    break
                }
            } catch (e: IOException) {
                error = "Glasses disconnected. Check the USB cable and that B-Notes is running on the Mac."
            } catch (e: Exception) {
                error = "Could not receive glasses audio."
            } finally {
                control = null
                ticket.delete()
                runCatching { client?.close() }
                runCatching { listener.close() }
                if (!stopped) ended(error)
            }
        }, "BNotes-Glasses").apply { start() }
    }

    override fun stop() {
        stopped = true
        // Best effort: tell the Mac to close its microphone now. A few bytes never block a live socket.
        control?.let { out -> runCatching { out.write(GlassesProtocol.message(GlassesProtocol.CH_CONTROL, BLens.stopCommand(tag))) } }
        // shutdown wakes a blocking accept/read even on Android versions where close alone does not.
        runCatching { server?.fileDescriptor?.let { Os.shutdown(it, OsConstants.SHUT_RDWR) } }
        runCatching { client?.shutdownInput() }
        runCatching { client?.shutdownOutput() }
        runCatching { server?.close() }
        worker?.join()
        ticket.delete()
    }
}
