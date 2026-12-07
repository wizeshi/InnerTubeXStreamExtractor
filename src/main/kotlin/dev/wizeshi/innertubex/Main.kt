package dev.wizeshi.innertubex

import dev.wizeshi.innertubex.models.ReadyNotification
import dev.wizeshi.innertubex.server.InnerTubeXServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

fun main(args: Array<String>) {
    System.setProperty("java.net.preferIPv6Addresses", "true")
    val port = if (args.isNotEmpty()) args[0].toIntOrNull() ?: 0 else 0
    val server = InnerTubeXServer()
    val boundPort = server.start(port)

    // Handshake output for Dart daemon supervisor:
    val notification = ReadyNotification(status = "ready", port = boundPort)
    println(Json.encodeToString(notification))
    System.out.flush()

    val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lifecycleScope.launch {
        server.prewarm()
    }

    Runtime.getRuntime().addShutdownHook(Thread {
        lifecycleScope.cancel()
        server.stop()
    })

    // Keep daemon alive
    Thread.currentThread().join()
}
