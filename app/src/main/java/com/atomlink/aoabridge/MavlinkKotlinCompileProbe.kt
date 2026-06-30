package com.atomlink.aoabridge

import com.divpundir.mavlink.adapters.coroutines.asCoroutine
import com.divpundir.mavlink.connection.udp.UdpServerMavConnection
import com.divpundir.mavlink.definitions.ardupilotmega.ArdupilotmegaDialect
import kotlin.coroutines.EmptyCoroutineContext

@Suppress("unused")
private object MavlinkKotlinCompileProbe {
    val dialectClass = ArdupilotmegaDialect::class
    val udpServerFactory: (Int) -> UdpServerMavConnection = { port ->
        UdpServerMavConnection(port, ArdupilotmegaDialect)
    }

    fun coroutineAdapter(connection: UdpServerMavConnection) =
        connection.asCoroutine(EmptyCoroutineContext)
}
