
package com.epam.gymreports.messaging;

import com.epam.gymreports.domain.TrainerStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.jms.TextMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.time.LocalDate;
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
    private static final String REPLAY_USERNAME = "ana.rojas";
    private static final String CANCELLATION_USERNAME = "luz.castro";
    private static final LocalDate OCTOBER = LocalDate.of(2026, 10, 20);

    @Autowired
    private ObjectMapper json;

    @Container
    static final GenericContainer<?> BROKER = ClassicBroker.container();

    @Container
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:8.0");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.mongodb.uri", MONGO::getReplicaSetUrl);
        ClassicBroker.registerReportsProperties(registry, BROKER);
    }

    @Test
    void quarantinesInvalidMessagesAndAcceptsDirectResendExactlyOnce(CapturedOutput output) throws Exception {
        JmsTemplate jms = ClassicBroker.operator(BROKER);
        assertThat(query(jms, REPLAY_USERNAME, ",\"month\":10").path("status").asInt()).isEqualTo(400);
        assertThat(query(jms, "unknown.trainer", "").path("status").asInt()).isEqualTo(404);

        var first = training(REPLAY_USERNAME, EventType.TRAINING_ADDED, 1, 1, 60);
        var second = training(REPLAY_USERNAME, EventType.TRAINING_ADDED, 2, 2, 60);
        send(jms, first);
        send(jms, second);
        awaitMinutes(jms, REPLAY_USERNAME, 120);

        var repair = training(REPLAY_USERNAME, EventType.TRAINING_ADDED, 3, 3, 45);
        var malformed = training(REPLAY_USERNAME, EventType.TRAINING_ADDED, 4, 4, 99);
        String privateMarker = "private-workload-fixture-" + malformed.eventId();
        String malformedBody = "{\"privateNote\":\"" + privateMarker + "\",";
        ObjectNode invalid = json.valueToTree(repair);
        invalid.putNull("trainingDuration");
        send(jms, repair, json.writeValueAsString(invalid));
        send(jms, malformed, malformedBody);
        var left = jms.receive(DLQ);
        var right = jms.receive(DLQ);
        assertThat(left).isNotNull();
        assertThat(right).isNotNull();
        assertThat(List.of(left.getStringProperty("failureReason"), right.getStringProperty("failureReason")))
                .containsExactlyInAnyOrder("INVALID_FIELDS", "INVALID_JSON");
        var unreadable = "INVALID_JSON".equals(left.getStringProperty("failureReason")) ? left : right;
        assertThat(((TextMessage) unreadable).getText()).isEqualTo(malformedBody);
        assertThat(unreadable.getStringProperty("_type")).isEqualTo("trainer-workload-v2");
        assertThat(unreadable.getStringProperty("operationId")).isEqualTo(malformed.eventId().toString());
        assertThat(unreadable.getLongProperty("sequence")).isEqualTo(malformed.sequence());
        assertThat(unreadable.getLongProperty("trainingId")).isEqualTo(malformed.trainingId());
        assertThat(unreadable.getStringProperty("transactionId")).isEqualTo(malformed.transactionId().toString());
        assertThat(minutes(query(jms, REPLAY_USERNAME, ""))).isEqualTo(120);

        // Direct producer resend tests Reports. The CRM DLQ operator is exercised in phase 2.
        send(jms, repair);
        awaitMinutes(jms, REPLAY_USERNAME, 165);
        send(jms, repair);
        send(jms, first);
        var newer = profile(8, TrainerStatus.INACTIVE);
        var older = profile(7, TrainerStatus.ACTIVE);
        send(jms, newer);
        awaitResult(output, newer, "processed");
        send(jms, older);
        awaitResult(output, older, "processed");
        awaitResult(output, repair, "duplicate");
        awaitResult(output, first, "duplicate");
        var report = query(jms, REPLAY_USERNAME, ",\"year\":2026,\"month\":10");
        assertThat(report.path("body").path("status").asText()).isEqualTo("INACTIVE");
        assertThat(minutes(report)).isEqualTo(165);
        assertThat(report.path("body").path("periods").path(0).path("trainingHours").decimalValue())
                .isEqualByComparingTo("2.75");
        assertThat(query(jms, REPLAY_USERNAME, ",\"year\":2025").path("body").path("periods").isEmpty()).isTrue();
        assertQuarantineLog(output, repair, "INVALID_FIELDS");
        assertQuarantineLog(output, malformed, "INVALID_JSON");
        String logs = output.getAll();
        assertThat(List.of(REPLAY_USERNAME, "Ana Rojas", ClassicBroker.PASSWORD, "\"trainingDuration\"", privateMarker)
                .stream().anyMatch(logs::contains))
                .as("Reports logs omit broker credentials, trainer data and the private payload marker")
                .isFalse();
    }

    @Test
    void cancelsOneClassAndDoesNotRestoreAnOutOfOrderClass(CapturedOutput output) throws Exception {
        JmsTemplate jms = ClassicBroker.operator(BROKER);
        var first = training(CANCELLATION_USERNAME, EventType.TRAINING_ADDED, 10, 10, 60);
        var second = training(CANCELLATION_USERNAME, EventType.TRAINING_ADDED, 11, 11, 45);
        send(jms, first);
        send(jms, second);
        awaitMinutes(jms, CANCELLATION_USERNAME, 105);

        var cancel = training(CANCELLATION_USERNAME, EventType.TRAINING_CANCELLED, 11, 12, 45);
        send(jms, cancel);
        awaitMinutes(jms, CANCELLATION_USERNAME, 60);
        send(jms, cancel);
        var anotherCancel = training(CANCELLATION_USERNAME, EventType.TRAINING_CANCELLED, 11, 13, 45);
        send(jms, anotherCancel);
        awaitResult(output, cancel, "duplicate");
        awaitResult(output, anotherCancel, "processed");
        assertThat(minutes(query(jms, CANCELLATION_USERNAME, ""))).isEqualTo(60);

        var earlyCancel = training(CANCELLATION_USERNAME, EventType.TRAINING_CANCELLED, 12, 15, 30);
        send(jms, earlyCancel);
        awaitResult(output, earlyCancel, "processed");
        var lateAdd = training(CANCELLATION_USERNAME, EventType.TRAINING_ADDED, 12, 14, 30);
        send(jms, lateAdd);
        awaitResult(output, lateAdd, "processed");
        assertThat(minutes(query(jms, CANCELLATION_USERNAME, ""))).isEqualTo(60);

        var conflict = training(CANCELLATION_USERNAME, EventType.TRAINING_CANCELLED, 10, 16, 61);
        send(jms, conflict);
        var rejected = jms.receive(DLQ);
        assertThat(rejected).isNotNull();
        assertThat(rejected.getStringProperty("failureReason")).isEqualTo("CONFLICT");
        assertThat(minutes(query(jms, CANCELLATION_USERNAME, ""))).isEqualTo(60);
        assertQuarantineLog(output, conflict, "CONFLICT");

        send(jms, training(CANCELLATION_USERNAME, EventType.TRAINING_CANCELLED, 10, 17, 60));
        awaitMinutes(jms, CANCELLATION_USERNAME, 0);
    }

    @Test
    void rejectsRebuildsOverJmsAndLogsOnlyValidatedMetadata(CapturedOutput output) throws Exception {
        var jms = ClassicBroker.operator(BROKER);
        var seed = new TrainerWorkloadEvent(UUID.randomUUID(), EventType.TRAINING_ADDED, 30L, UUID.randomUUID(),
                "paula.cruz", "Paula", "Cruz", TrainerStatus.ACTIVE, 30L, OCTOBER, 60, null);
        send(jms, seed);
        awaitMinutes(jms, "paula.cruz", 60);

        var malformedTrace = UUID.randomUUID();
        assertThat(rebuild(jms, "{\"private-marker\":\"invalid-snapshot\"", malformedTrace).path("status").asInt())
                .isEqualTo(400);
        var staleTrace = UUID.randomUUID();
        var rebuildId = UUID.randomUUID();
        String stale = """
                {"rebuildId":"%s","cutoff":0,"snapshot":{"trainers":[{"trainerUsername":"valeria.mejia",
                "profile":{"trainerFirstName":"Valeria","trainerLastName":"Mejia","isActive":true,"revision":0}}],
                "trainings":[]}}
                """.formatted(rebuildId);
        assertThat(rebuild(jms, stale, staleTrace).path("status").asInt()).isEqualTo(409);
        assertThat(minutes(query(jms, "paula.cruz", ""))).isEqualTo(60);

        assertThat(output.getAll().lines().filter(line -> line.contains("Reports rebuild result=rejected")))
                .anySatisfy(line -> assertThat(line).contains("[tx:" + malformedTrace + "]",
                        "status=400 reason=INVALID_JSON rebuildId=null"))
                .anySatisfy(line -> assertThat(line).contains("[tx:" + staleTrace + "]",
                        "status=409 reason=CONFLICT rebuildId=" + rebuildId));
        assertThat(output.getAll()).doesNotContain("private-marker", "invalid-snapshot", "Valeria", "Mejia",
                "Snapshot cutoff precedes", ClassicBroker.PASSWORD);
    }

    private JsonNode rebuild(JmsTemplate jms, String body, UUID transactionId) throws Exception {
        String correlation = UUID.randomUUID().toString();
        var response = (TextMessage) jms.sendAndReceive("reports.rebuild", session -> {
            var message = session.createTextMessage(body);
            message.setJMSCorrelationID(correlation);
            message.setStringProperty("transactionId", transactionId.toString());
            return message;
        });
        assertThat(response).isNotNull();
        assertThat(response.getJMSCorrelationID()).isEqualTo(correlation);
        return json.readTree(response.getText());
    }

    private static void assertQuarantineLog(CapturedOutput output, TrainerWorkloadEvent event, String reason) {
        assertThat(output.getAll().lines()).anySatisfy(line ->
                assertThat(line).contains(" WARN ", "[tx:" + event.transactionId() + "]",
                        "operationId=" + event.eventId(), "result=quarantined", "reason=" + reason));
    }

    private static void awaitResult(CapturedOutput output, TrainerWorkloadEvent event, String result)
            throws InterruptedException {
        String evidence = "operationId=%s type=%s result=%s".formatted(event.eventId(), event.eventType(), result);
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!output.getAll().contains(evidence) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(output.getAll()).contains(evidence);
    }

    private void awaitMinutes(JmsTemplate jms, String username, int expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        long observed;
        do {
            observed = minutes(query(jms, username, ""));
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

    private void send(JmsTemplate jms, TrainerWorkloadEvent event) throws Exception {
        send(jms, event, json.writeValueAsString(event));
    }

    private static void send(JmsTemplate jms, TrainerWorkloadEvent event, String body) {
        jms.send(CHANGES, session -> {
            var message = session.createTextMessage(body);
            message.setStringProperty("_type", "trainer-workload-v2");
            message.setStringProperty("operationId", event.eventId().toString());
            message.setLongProperty("sequence", event.sequence());
            message.setStringProperty("transactionId", event.transactionId().toString());
            if (event.trainingId() != null) {
                message.setLongProperty("trainingId", event.trainingId());
            }
            return message;
        });
    }

    private static TrainerWorkloadEvent training(String username, EventType type, long trainingId,
                                                 long sequence, int duration) {
        return new TrainerWorkloadEvent(UUID.randomUUID(), type, sequence, UUID.randomUUID(), username,
                REPLAY_USERNAME.equals(username) ? "Ana" : "Luz", REPLAY_USERNAME.equals(username) ? "Rojas" : "Castro",
                TrainerStatus.ACTIVE, trainingId, OCTOBER, duration, null);
    }

    private static TrainerWorkloadEvent profile(long revision, TrainerStatus status) {
        return new TrainerWorkloadEvent(UUID.randomUUID(), EventType.TRAINER_STATUS_CHANGED, revision,
                UUID.randomUUID(), REPLAY_USERNAME, "Ana", "Rojas", status, null, null, null, revision);
    }
}
