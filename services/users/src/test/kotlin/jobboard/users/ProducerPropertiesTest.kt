package jobboard.users

import kotlin.test.Test
import kotlin.test.assertEquals

/** Pure config check of the Kafka producer, no broker needed. Split out of RelayTest so it stays in the default tier. */
class ProducerPropertiesTest {

    @Test
    fun `the producer is configured with all six explicit properties`() {
        val props = producerProperties("127.0.0.1:9092")
        assertEquals("127.0.0.1:9092", props["bootstrap.servers"])
        assertEquals("all", props["acks"])
        assertEquals(true, props["enable.idempotence"])
        assertEquals(3000, props["request.timeout.ms"])
        assertEquals(8000, props["delivery.timeout.ms"])
        assertEquals(3000, props["max.block.ms"])
        assertEquals(0, props["linger.ms"])
    }
}
