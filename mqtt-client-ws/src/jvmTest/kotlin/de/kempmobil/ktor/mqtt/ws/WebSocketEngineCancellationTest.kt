package de.kempmobil.ktor.mqtt.ws

import de.kempmobil.ktor.mqtt.ConnectionException
import de.kempmobil.ktor.mqtt.packet.Pingreq
import io.ktor.http.Url
import io.ktor.utils.io.InternalAPI
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketExtension
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Covers a send on a session that stopped its writer while the caller is still active.
 *
 * Since ktor 3.6.2 (KTOR-10146), OkHttp's web socket session cancels its outgoing channel with a
 * [CancellationException] once the server closed the connection, so a send after that throws a
 * [CancellationException] that is not the caller's cancellation. Such a send has to fail, not
 * cancel the caller.
 */
class WebSocketEngineCancellationTest {

    private val sessionJob = Job()

    @AfterTest
    fun cleanup() {
        sessionJob.cancel()
    }

    @Test
    fun `send fails instead of throwing when the session stopped its writer`() = runTest {
        val session = FakeWebSocketSession(sessionJob)
        WebSocketEngine(WebSocketEngineConfig(Url("http://localhost")), openSession = { session }).use { engine ->
            assertTrue(engine.start().isSuccess)

            session.stopWriterAfterServerClose()
            val result = engine.send(Pingreq)

            assertIs<ConnectionException>(result.exceptionOrNull())
        }
    }

    @Test
    fun `send rethrows the caller's own cancellation`() = runTest {
        val session = FakeWebSocketSession(sessionJob, outgoingCapacity = Channel.RENDEZVOUS)
        WebSocketEngine(WebSocketEngineConfig(Url("http://localhost")), openSession = { session }).use { engine ->
            assertTrue(engine.start().isSuccess)

            var didReturn = false
            val sender = launch {
                engine.send(Pingreq)
                didReturn = true
            }
            testScheduler.advanceUntilIdle()
            sender.cancel()
            sender.join()

            assertTrue(sender.isCancelled)
            assertFalse(didReturn)
        }
    }
}

/**
 * A web socket session whose writer can be stopped the way ktor's OkHttp session stops it once the
 * server closed the connection.
 */
private class FakeWebSocketSession(
    override val coroutineContext: CoroutineContext,
    outgoingCapacity: Int = Channel.UNLIMITED,
) : DefaultWebSocketSession {

    private val outgoingFrames = Channel<Frame>(outgoingCapacity)

    override val incoming: Channel<Frame> = Channel()
    override val outgoing: SendChannel<Frame> = outgoingFrames
    override var masking: Boolean = false
    override var maxFrameSize: Long = Long.MAX_VALUE
    override val extensions: List<WebSocketExtension<*>> = emptyList()
    override var pingIntervalMillis: Long = 0
    override var timeoutMillis: Long = 0
    override val closeReason: CompletableDeferred<CloseReason?> = CompletableDeferred()

    override suspend fun flush() = Unit

    @Deprecated("Use cancel() instead.", level = DeprecationLevel.ERROR)
    override fun terminate() = Unit

    @InternalAPI
    override fun start(negotiatedExtensions: List<WebSocketExtension<*>>) = Unit

    fun stopWriterAfterServerClose() {
        outgoingFrames.cancel(CancellationException("WebSocket session closed with code NORMAL."))
    }
}
