package jobboard.applications.events;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * The jobs.events consumer (group app.kafka.group). The offset is acknowledged only after the processor returned, so a
 * record counts as consumed once its effect is durable. Off when app.kafka.bootstrap-servers is blank.
 */
@Component
@ConditionalOnExpression("!'${app.kafka.bootstrap-servers:}'.isBlank()")
public class JobEventsListener {

    private final JobEventProcessor processor;

    public JobEventsListener(JobEventProcessor processor) {
        this.processor = processor;
    }

    @KafkaListener(topics = "${app.kafka.jobs-topic}", groupId = "${app.kafka.group}")
    public void on(ConsumerRecord<String, byte[]> record, Acknowledgment ack) {
        processor.process(record);
        ack.acknowledge();
    }
}
