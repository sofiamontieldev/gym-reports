
package com.epam.gymreports.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.jms.TextMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
@ActiveProfiles("integration")
@SpringBootTest(properties = {"gym.integrations.mongodb.enabled=true", "gym.integrations.activemq.enabled=true",
        "spring.data.mongodb.auto-index-creation=true", "gym.reports.http.enabled=false",
        "spring.jms.listener.concurrency=2", "spring.jms.listener.max-concurrency=2"})
class ReportsJmsIT {

    private static final String CHANGES = "trainer.workload";
    private static final String DLQ = "DLQ." + CHANGES;
    private final ObjectMapper json = new ObjectMapper();

    @Container
    static final GenericContainer<?> BROKER = ClassicBroker.container();

    @Container
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:8.0");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.mongodb.uri", MONGO::getReplicaSetUrl);
        registry.add("spring.activemq.broker-url", () -> ClassicBroker.url(BROKER));
        registry.add("spring.activemq.user", () -> "reports");
        registry.add("spring.activemq.password", () -> ClassicBroker.PASSWORD);
    }

    @Test
    void appliesConcurrentAnaEventsAndRecoversTheCorrectedEvent(CapturedOutput output) throws Exception {
        JmsTemplate jms = ClassicBroker.operator(BROKER);
        assertThat(query(jms, "ana.rojas", ",\"month\":10").path("status").asInt()).isEqualTo(400);
        assertThat(query(jms, "luz.castro", "").path("status").asInt()).isEqualTo(404);

        String first = training(UUID.randomUUID(), "60");
        String second = training(UUID.randomUUID(), "60");
        send(jms, first);
        send(jms, second);
        awaitMinutes(jms, 120);

        UUID repair = UUID.randomUUID();
        send(jms, training(repair, "null"));
        send(jms, "{");
        var left = jms.receive(DLQ);
        var right = jms.receive(DLQ);
        assertThat(left).isNotNull();
        assertThat(right).isNotNull();
        assertThat(List.of(left.getStringProperty("failureReason"), right.getStringProperty("failureReason")))
                .containsExactlyInAnyOrder("INVALID_FIELDS", "INVALID_JSON");
        assertThat(minutes(query(jms, "ana.rojas", ""))).isEqualTo(120);

        String repaired = training(repair, "45");
        send(jms, profile(8, "INACTIVE"));
        send(jms, profile(7, "ACTIVE"));
        send(jms, repaired);
        send(jms, repaired);
        send(jms, first);
        awaitMinutes(jms, 165);
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        JsonNode report;
        do {
            report = query(jms, "ana.rojas", ",\"year\":2026,\"month\":10");
            if ("INACTIVE".equals(report.path("body").path("status").asText())
                    && output.getAll().contains("eventId=" + repair + " result=duplicate")) {
                break;
            }
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        assertThat(report.path("body").path("status").asText()).isEqualTo("INACTIVE");
        assertThat(minutes(report)).isEqualTo(165);
        assertThat(report.path("body").path("periods").path(0).has("trainingHours")).isFalse();
        assertThat(query(jms, "ana.rojas", ",\"year\":2025").path("body").path("periods").isEmpty()).isTrue();
        assertThat(output.getAll()).contains("eventId=" + repair + " result=duplicate",
                        "INVALID_FIELDS", "INVALID_JSON")
                .doesNotContain("ana.rojas", "Ana Rojas", ClassicBroker.PASSWORD, "\"trainingDuration\"");
    }

    private void awaitMinutes(JmsTemplate jms, int expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        long observed;
        do {
            observed = minutes(query(jms, "ana.rojas", ""));
            if (observed == expected) {
                return;
            }
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        assertThat(observed).isEqualTo(expected);
    }

    private static long minutes(JsonNode response) {
        return response.path("body").path("periods").path(0).path("trainingDuration").asLong(-1L);
    }

    private JsonNode query(JmsTemplate jms, String username, String filters) throws Exception {
        String correlation = UUID.randomUUID().toString();
        var response = (TextMessage) jms.sendAndReceive("reports.queries", session -> {
            var message = session.createTextMessage("{\"trainerUsername\":\"" + username + "\"" + filters + "}");
            message.setJMSCorrelationID(correlation);
            return message;
        });
        assertThat(response).isNotNull();
        assertThat(response.getJMSCorrelationID()).isEqualTo(correlation);
        return json.readTree(response.getText());
    }

    private static void send(JmsTemplate jms, String body) {
        jms.send(CHANGES, session -> {
            var message = session.createTextMessage(body);
            message.setStringProperty("_type", "trainer-workload-v1");
            return message;
        });
    }

    private static String training(UUID id, String duration) {
        return """
                {"eventId":"%s","eventType":"TRAINING_ADDED","trainerUsername":"ana.rojas",
                "trainerFirstName":"Ana","trainerLastName":"Rojas","trainerStatus":"ACTIVE",
                "trainingDate":"2026-10-20","trainingDuration":%s}
                """.formatted(id, duration);
    }

    private static String profile(long revision, String status) {
        return """
                {"eventId":"%s","eventType":"TRAINER_STATUS_CHANGED","trainerUsername":"ana.rojas",
                "trainerFirstName":"Ana","trainerLastName":"Rojas","trainerStatus":"%s","profileRevision":%d}
                """.formatted(UUID.randomUUID(), status, revision);
    }
}
