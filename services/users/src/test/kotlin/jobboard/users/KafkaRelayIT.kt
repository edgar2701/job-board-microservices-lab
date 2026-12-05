package jobboard.users

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.serialization.StringDeserializer
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Clock
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs the relay against the dev Kafka broker on a topic this test creates and deletes.
 * Skipped (visibly, as SKIPPED in the Gradle output) when the broker is unreachable.
 * With USERS_KAFKA_IT_REQUIRED=1 (set by `just users-test-kafka`) an unreachable broker fails the test instead.
 */
@Tag("kafka")
@Tag("integration")
class KafkaRelayIT {

    @Test
    fun `relay publishes user created to kafka with the envelope fields and the user id as key`() = withTopic { servers, topic ->
        freshDataSource().use { ds ->
            val id = UUID.randomUUID()
            val repo = JdbcUserRepository(ds)
            repo.create(id, CreateUser("kafka-it@example.co", "Ada"))
            KafkaEventPublisher(servers).use { publisher ->
                assertEquals(1, OutboxRelay(ds, publisher, topic, Clock.systemUTC()).runOnce())

                // Step: reset() closes the producer; the next publish builds a fresh one and still reaches the broker.
                publisher.reset()
                val second = UUID.randomUUID()
                repo.create(second, CreateUser("kafka-it-2@example.co", "Ben"))
                assertEquals(1, OutboxRelay(ds, publisher, topic, Clock.systemUTC()).runOnce())
                assertEquals(second.toString(), consumeKey(servers, topic, second.toString()).key())
            }
            val record = consumeKey(servers, topic, id.toString())

            assertEquals(id.toString(), record.key())
            val envelope: JsonObject = Json.parseToJsonElement(record.value()).jsonObject
            assertEquals("user.created", envelope["type"]!!.jsonPrimitive.content)
            assertEquals("1", envelope["version"]!!.jsonPrimitive.content)
            assertTrue(envelope["occurred_at"]!!.jsonPrimitive.content.endsWith("Z"))
            assertEquals(
                "kafka-it@example.co",
                envelope["data"]!!.jsonObject["email"]!!.jsonPrimitive.content,
            )
            assertEquals("application/json", String(record.headers().lastHeader("content-type").value()))
        }
    }

    @Test
    fun `a traced create puts exactly one traceparent header on the wire, equal to the stored value, and the envelope trace id`() =
        withTopic { servers, topic ->
            val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
            val spanId = "00f067aa0ba902b7"
            val span = SpanContext.create(traceId, spanId, TraceFlags.getSampled(), TraceState.getDefault())
            val id = UUID.randomUUID()
            freshDataSource().use { ds ->
                Span.wrap(span).makeCurrent().use {
                    JdbcUserRepository(ds).create(id, CreateUser("kafka-trace@example.co", "Tia"))
                }
                KafkaEventPublisher(servers).use { publisher ->
                    assertEquals(1, OutboxRelay(ds, publisher, topic, Clock.systemUTC()).runOnce())
                }
                val record = consumeKey(servers, topic, id.toString())

                val traceparents = record.headers().headers("traceparent").toList()
                assertEquals(1, traceparents.size, "exactly one traceparent header")
                assertEquals("00-$traceId-$spanId-01", String(traceparents.single().value()))
                val envelope = Json.parseToJsonElement(record.value()).jsonObject
                assertEquals(traceId, envelope["trace_id"]!!.jsonPrimitive.content)
            }
        }

    /**
     * Creates a fresh topic on the dev broker, runs [block] with the bootstrap servers and the topic, and deletes the
     * topic afterwards. Skipped when the broker is unreachable, unless USERS_KAFKA_IT_REQUIRED=1.
     */
    private fun withTopic(block: (servers: String, topic: String) -> Unit) {
        val bootstrap = System.getenv("KAFKA_BOOTSTRAP_SERVERS")
        val reachable = brokerReachable(bootstrap)
        if (System.getenv("USERS_KAFKA_IT_REQUIRED") == "1") {
            assertTrue(reachable, "kafka IT required but the broker is unreachable at '$bootstrap'")
        } else {
            assumeTrue(reachable, "SKIPPED kafka IT: broker unreachable at '$bootstrap'")
        }
        val servers = checkNotNull(bootstrap)
        val topic = "users.events.it-${UUID.randomUUID()}"
        createTopic(servers, topic)
        try {
            block(servers, topic)
        } finally {
            deleteTopic(servers, topic)
        }
    }

    private fun brokerReachable(bootstrap: String?): Boolean {
        val first = bootstrap?.split(",")?.firstOrNull()?.trim().orEmpty()
        val host = first.substringBeforeLast(':', "")
        val port = first.substringAfterLast(':', "").toIntOrNull() ?: return false
        if (host.isEmpty()) return false
        return try {
            Socket().use { it.connect(InetSocketAddress(host, port), 1_000) }
            true
        } catch (e: IOException) {
            false
        }
    }

    private fun createTopic(bootstrap: String, topic: String) {
        AdminClient.create(mapOf("bootstrap.servers" to bootstrap)).use { admin ->
            admin.createTopics(listOf(NewTopic(topic, 1, 1.toShort()))).all().get()
        }
    }

    private fun deleteTopic(bootstrap: String, topic: String) {
        AdminClient.create(mapOf("bootstrap.servers" to bootstrap)).use { admin ->
            admin.deleteTopics(listOf(topic)).all().get()
        }
    }

    /** Reads the topic from the beginning until a record with [key] arrives, or fails after 30 seconds. */
    private fun consumeKey(bootstrap: String, topic: String, key: String): ConsumerRecord<String, String> {
        val consumer = KafkaConsumer<String, String>(
            mapOf(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrap,
                ConsumerConfig.GROUP_ID_CONFIG to "users-it-${UUID.randomUUID()}",
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG to StringDeserializer::class.java,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG to StringDeserializer::class.java,
            ),
        )
        consumer.use { c ->
            c.subscribe(listOf(topic))
            val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
            while (System.nanoTime() < deadline) {
                c.poll(Duration.ofMillis(500)).firstOrNull { it.key() == key }?.let { return it }
            }
        }
        throw AssertionError("no record with key $key on $topic within 30 s")
    }
}
