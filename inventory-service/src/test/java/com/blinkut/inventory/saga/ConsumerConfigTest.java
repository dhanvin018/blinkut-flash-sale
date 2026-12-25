package com.blinkut.inventory.saga;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;

/** ADR 0007 §3: parked before skipped. */
class ConsumerConfigTest {

    @Test
    @DisplayName("the broker refuses the dead letter → the consumer goes back to the event instead of moving on")
    @SuppressWarnings("unchecked")
    void refusedDeadLetterIsNotLost() {
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        when(kafka.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        CommonErrorHandler handler = new ConsumerConfig().kafkaErrorHandler(kafka, meters, Duration.ofSeconds(1));
        Consumer<String, String> consumer = mock(Consumer.class);
        MessageListenerContainer container = mock(MessageListenerContainer.class);
        when(container.getContainerProperties()).thenReturn(new ContainerProperties("order.events"));
        ConsumerRecord<String, String> record = new ConsumerRecord<>("order.events", 3, 42, "k", "not json");

        assertThatThrownBy(() -> handler.handleRemaining(new ListenerExecutionFailedException("failed",
                new Events.MalformedEventException("bad")), List.of(record), consumer, container));

        verify(kafka).send(any(ProducerRecord.class));
        verify(consumer).seek(eq(new TopicPartition("order.events", 3)), eq(42L));
        org.assertj.core.api.Assertions.assertThat(meters.find("consumer.dead_lettered").counter()).isNull();
    }
}
