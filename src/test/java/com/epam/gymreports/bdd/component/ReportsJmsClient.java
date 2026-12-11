package com.epam.gymreports.bdd.component;

import com.epam.gymreports.messaging.ClassicBroker;
import com.epam.gymreports.messaging.TrainerWorkloadEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import jakarta.jms.JMSException;
import jakarta.jms.MessageProducer;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import org.springframework.jms.core.JmsTemplate;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

final class ReportsJmsClient {

    private static final String EVENTS = "trainer.workload";
    private static final String QUERIES = "reports.queries";
    private static final String DEAD_LETTER_QUEUE = "DLQ." + EVENTS;
    private static final String WORKLOAD_TYPE = "trainer-workload-v2";
    private static final Duration OBSERVATION_TIMEOUT = Duration.ofSeconds(10);
    private static final long QUERY_TIMEOUT_MILLIS = 1_000;

    private final JmsTemplate jms;
    private final ObjectMapper json;

    ReportsJmsClient(GenericContainer<?> broker, ObjectMapper json) {
        this.jms = ClassicBroker.operator(broker);
        this.json = json;
    }

    String publish(TrainerWorkloadEvent event) throws JsonProcessingException {
        return publish(event, json.writeValueAsString(event));
    }

    String publish(TrainerWorkloadEvent event, String body) {
        return jms.execute(EVENTS, (session, producer) -> send(session, producer, event, body));
    }

    String publishFollowedBy(TrainerWorkloadEvent event, TrainerWorkloadEvent following)
            throws JsonProcessingException {
        String eventBody = json.writeValueAsString(event);
        String followingBody = json.writeValueAsString(following);
        return jms.execute(EVENTS, (session, producer) -> {
            String messageId = send(session, producer, event, eventBody);
            send(session, producer, following, followingBody);
            return messageId;
        });
    }

    private static String send(Session session, MessageProducer producer, TrainerWorkloadEvent event, String body)
            throws JMSException {
        TextMessage message = session.createTextMessage(body);
        message.setStringProperty("_type", WORKLOAD_TYPE);
        message.setStringProperty("operationId", event.eventId().toString());
        message.setLongProperty("sequence", event.sequence());
        message.setStringProperty("transactionId", event.transactionId().toString());
        if (event.trainingId() != null) {
            message.setLongProperty("trainingId", event.trainingId());
        }
        producer.send(message);
        return message.getJMSMessageID();
    }

    JsonNode query(String username, Integer year, Integer month) throws JsonProcessingException, JMSException {
        return query(username, year, month, QUERY_TIMEOUT_MILLIS);
    }

    JsonNode awaitReply(String username, int year, int month, String expected, Predicate<JsonNode> matches)
            throws JsonProcessingException, JMSException, InterruptedException {
        long deadline = System.nanoTime() + OBSERVATION_TIMEOUT.toNanos();
        long remaining = deadline - System.nanoTime();
        JsonNode observed = MissingNode.getInstance();
        while (remaining > 0) {
            long receiveTimeout = Math.clamp(TimeUnit.NANOSECONDS.toMillis(remaining), 1, QUERY_TIMEOUT_MILLIS);
            observed = query(username, year, month, receiveTimeout);
            if (matches.test(observed)) {
                return observed;
            }
            TimeUnit.NANOSECONDS.sleep(Math.clamp(deadline - System.nanoTime(), 0,
                    TimeUnit.MILLISECONDS.toNanos(50)));
            remaining = deadline - System.nanoTime();
        }
        throw new AssertionError("Expected %s for %s in %d-%02d. Last JMS reply: %s"
                .formatted(expected, username, year, month, observed.isMissingNode() ? "no reply" : observed));
    }

    private JsonNode query(String username, Integer year, Integer month, long receiveTimeout)
            throws JsonProcessingException, JMSException {
        var request = json.createObjectNode().put("trainerUsername", username);
        if (year != null) {
            request.put("year", year);
        }
        if (month != null) {
            request.put("month", month);
        }
        String correlationId = UUID.randomUUID().toString();
        jms.setReceiveTimeout(receiveTimeout);
        var response = (TextMessage) jms.sendAndReceive(QUERIES, session -> {
            TextMessage message = session.createTextMessage(request.toString());
            message.setJMSCorrelationID(correlationId);
            return message;
        });
        if (response == null) {
            return MissingNode.getInstance();
        }
        assertThat(response.getJMSCorrelationID()).as("Workload reply correlation ID").isEqualTo(correlationId);
        return json.readTree(response.getText());
    }

    TextMessage awaitDeadLetter(String originalMessageId, String expectedReason) {
        TextMessage rejected = receiveDeadLetter(originalMessageId, OBSERVATION_TIMEOUT.toMillis());
        assertThat(rejected)
                .as("Expected DLQ reason %s for %s. Last observation: no matching message",
                        expectedReason, originalMessageId)
                .isNotNull();
        return rejected;
    }

    void assertNoDeadLetter(String originalMessageId) {
        assertThat(receiveDeadLetter(originalMessageId, 250))
                .as("Expected no dead-letter message for %s after the workload consumer advanced", originalMessageId)
                .isNull();
    }

    private TextMessage receiveDeadLetter(String originalMessageId, long timeout) {
        return jms.execute(session -> {
            var queue = session.createQueue(DEAD_LETTER_QUEUE);
            String selector = "originalMessageId = '%s'".formatted(originalMessageId);
            try (var consumer = session.createConsumer(queue, selector)) {
                return (TextMessage) consumer.receive(timeout);
            }
        }, true);
    }
}
