package app.streambridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.EndpointOptions
import computer.iroh.IrohAndroid
import computer.iroh.RelayConfig
import computer.iroh.RelayMap
import computer.iroh.RelayMode
import computer.iroh.presetMinimal
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The way to a CouchCorgi Server at home from anywhere, the same as `corgi-tunnel join` in tunnel/, which the Windows app uses.
 * What connects to a port on this device arrives there. The players need not know: to them it is a file on this device's own address.
 */
class Tunnel private constructor(private val context: Context) {
    private val work = Executors.newSingleThreadExecutor()
    private val clock = Executors.newSingleThreadScheduledExecutor()
    private val points = HashMap<Pair<String, String>, Endpoint>()
    private val homes = HashMap<Pair<String, String>, Home>()

    init {
        IrohAndroid.installAndroidContext(context)
        // From Wi-Fi to mobile data, and back.
        context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = moved()
            override fun onLost(network: Network) = moved()
        })
    }

    private fun moved() { work.execute { for (p in points.values) runCatching { runBlocking { p.networkChange() } } } }

    /** Answers with the port, or without one if there is no way. The connection itself is made when something plays. */
    fun join(ask: JSONObject, tell: (JSONObject) -> Unit) = work.execute {
        val to = ask.getString("to")
        val port = runCatching { home(to, ask.getString("relay"), ask.optString("token")).port }.getOrNull()
        tell(JSONObject().put("to", to).apply { if (port != null) put("port", port) })
    }

    private fun home(to: String, relay: String, token: String) = homes.getOrPut(to to relay) {
        val point = points.getOrPut(relay to token) {
            val map = RelayMap.empty().apply { insert(RelayConfig(relay, 7842.toUShort(), token.ifEmpty { null })) }
            runBlocking { withTimeout(10_000) { Endpoint.bind(EndpointOptions(preset = presetMinimal(), relayMode = RelayMode.custom(map))) } }
        }
        Home(point, EndpointAddr(EndpointId.fromString(to), relay, emptyList()))
    }

    private inner class Home(private val point: Endpoint, private val at: EndpointAddr) {
        private val door = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val used = AtomicInteger()
        private var line: Connection? = null
        private var quiet = 0
        val port: Int = door.localPort

        init {
            thread(isDaemon = true, name = "tunnel") {
                while (true) {
                    val player = try { door.accept() } catch (_: Exception) { Thread.sleep(200); continue }
                    thread(isDaemon = true) {
                        used.incrementAndGet()
                        try { player.use(::carry) } catch (_: Exception) { } finally { used.decrementAndGet() }
                    }
                }
            }
            // A line that nobody uses would keep the phone awake.
            clock.scheduleWithFixedDelay({ runCatching { rest() } }, 10, 10, TimeUnit.SECONDS)
        }

        private fun rest() {
            quiet = if (used.get() == 0) quiet + 1 else 0
            if (quiet > 9) synchronized(this) { if (used.get() == 0) drop() }
        }

        private fun drop() { line?.let { runCatching { it.close(0, ByteArray(0)) } }; line = null }

        @Synchronized private fun connected(old: Connection?): Connection {
            if (line != null && (line === old || line!!.closeReason() != null)) drop()
            return line ?: runBlocking { withTimeout(20_000) { point.connect(at, WAY) } }.also { line = it }
        }

        private fun carry(player: Socket) {
            player.tcpNoDelay = true
            val first = connected(null)
            val both = runCatching { runBlocking { withTimeout(5_000) { first.openBi() } } }.getOrElse { runBlocking { withTimeout(5_000) { connected(first).openBi() } } }
            val send = both.send()
            val recv = both.recv()
            thread(isDaemon = true) {
                try {
                    val piece = ByteArray(16_384)
                    while (true) {
                        val n = player.getInputStream().read(piece)
                        if (n < 0) break
                        runBlocking { send.writeAll(piece.copyOf(n)) }
                    }
                    runBlocking { send.finish() }
                } catch (_: Exception) { runCatching { runBlocking { send.reset(0uL) } } }
            }
            // The answer decides when it is over. A player that hangs up stops the other end too, so nothing is sent that nobody sees.
            try {
                val out = player.getOutputStream()
                while (true) {
                    val piece = runBlocking { recv.read(262_144u) }
                    if (piece.isEmpty()) break
                    out.write(piece)
                }
            } finally { runCatching { runBlocking { recv.stop(0uL) } } }
        }
    }

    companion object {
        private val WAY = "couchcorgi/home/1".toByteArray()
        @Volatile private var one: Tunnel? = null
        fun of(context: Context): Tunnel = one ?: synchronized(this) { one ?: Tunnel(context.applicationContext).also { one = it } }
    }
}
