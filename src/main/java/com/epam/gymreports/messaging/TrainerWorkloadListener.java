
package com.epam.gymreports.messaging;

import com.epam.gymreports.exception.ReportNotFoundException;
import com.epam.gymreports.exception.WorkloadEventConflictException;
import com.epam.gymreports.service.TrainingDurationSummaryService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import jakarta.jms.InvalidDestinationException;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jms.annotation.JmsListener;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@ConditionalOnProperty(name = "gym.integrations.activemq.enabled", havingValue = "true")
public class TrainerWorkloadListener {

    private static final Logger log = LoggerFactory.getLogger(TrainerWorkloadListener.class);
    static final String EVENT_TYPE = "trainer-workload-v2";
    private static final String LOG_TRANSACTION_ID = "logTransactionId";
    private static final List<String> TEXT_FIELDS = List.of("eventType", "trainerUsername", "trainerFirstName",
            "trainerLastName", "trainerStatus", "trainingDate");
    private static final List<String> NUMERIC_FIELDS = List.of("trainingId", "trainingDuration", "profileRevision");

    private final TrainingDurationSummaryService service;
    private final ObjectMapper json;
    private final ObjectReader eventJson;

    public TrainerWorkloadListener(TrainingDurationSummaryService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
        this.eventJson = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature());
    }

    @JmsListener(destination = "${gym.messaging.trainer-workload-queue:trainer.workload}")
    public void consume(Message message, Session session) throws JMSException {
        String source = ((Queue) message.getJMSDestination()).getQueueName();
        String body = message instanceof TextMessage text ? text.getText() : null;
        String type = message.getStringProperty("_type");
        int attempt = message.getIntProperty("JMSXDeliveryCount");
        WorkloadMessageIdentity headers = WorkloadMessageIdentity.fromHeaders(message);
        MDC.remove(LOG_TRANSACTION_ID);
        try {
            if (headers.transactionId() != null) {
                MDC.put(LOG_TRANSACTION_ID, headers.transactionId());
            }
            if (body == null || !EVENT_TYPE.equals(type)) {
                quarantine(message, session, source, body, type, attempt, headers, "INVALID_TYPE");
                return;
            }

            JsonNode payload = eventJson.readTree(body);
            if (!payload.isObject()) {
                quarantine(message, session, source, body, type, attempt, headers, "INVALID_JSON");
                return;
            }
            WorkloadMessageIdentity declared = WorkloadMessageIdentity.fromBody(payload);
            WorkloadMessageIdentity identity = headers.withFallback(declared);
            if (identity.transactionId() != null) {
                MDC.put(LOG_TRANSACTION_ID, identity.transactionId());
            }

            String rejection = apply(payload, headers, declared, message.propertyExists("trainingId"), source, attempt);
            if (rejection != null) {
                quarantine(message, session, source, body, type, attempt, identity, rejection);
            }
        } catch (JsonProcessingException exception) {
            quarantine(message, session, source, body, type, attempt, headers, "INVALID_JSON");
        } finally {
            MDC.remove(LOG_TRANSACTION_ID);
        }
    }

    private String apply(JsonNode payload, WorkloadMessageIdentity headers, WorkloadMessageIdentity declared,
                         boolean hasTrainingHeader, String source, int attempt) {
        if (headers.disagreesWith(declared)) {
            return "IDENTITY_MISMATCH";
        }
        if (!headers.complete() || !headers.equals(declared) || hasTrainingHeader != (declared.trainingId() != null)
                || !validWireTypes(payload)) {
            return "INVALID_FIELDS";
        }

        try {
            var event = json.treeToValue(payload, TrainerWorkloadEvent.class);
            boolean processed = service.process(event);
            log.info("JMS queue={} operationId={} type={} result={} attempt={}", source, event.eventId(),
                    event.eventType(), processed ? "processed" : "duplicate", attempt);
            return null;
        } catch (WorkloadEventConflictException exception) {
            return "CONFLICT";
        } catch (JsonProcessingException | IllegalArgumentException | ArithmeticException exception) {
            return "INVALID_FIELDS";
        } catch (RuntimeException exception) {
            log.warn("JMS queue={} operationId={} result=retry attempt={} reason=PROCESSING_FAILURE",
                    source, headers.operationId(), attempt);
            throw new IllegalStateException("PROCESSING_FAILURE");
        }
    }

    private static boolean validWireTypes(JsonNode payload) {
        for (String field : TEXT_FIELDS) {
            if (payload.hasNonNull(field) && !payload.path(field).isTextual()) {
                return false;
            }
        }
        for (String field : NUMERIC_FIELDS) {
            if (payload.hasNonNull(field) && !payload.path(field).isIntegralNumber()) {
                return false;
            }
        }
        return (!payload.hasNonNull("trainingDuration") || payload.path("trainingDuration").canConvertToInt())
                && (!payload.hasNonNull("trainingDate") || payload.path("trainingDate").textValue()
                .matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"));
    }

    @JmsListener(destination = "${gym.messaging.reports-queries-queue:reports.queries}")
    public void query(Message request, Session session) throws JMSException, JsonProcessingException {
        MDC.remove(LOG_TRANSACTION_ID);
        try {
            var destination = request.getJMSReplyTo();
            if (destination == null) {
                return;
            }
            String transactionId = WorkloadMessageIdentity.canonicalId(request.getObjectProperty("transactionId"));
            if (transactionId != null) {
                MDC.put(LOG_TRANSACTION_ID, transactionId);
            }
            String correlationId = request.getJMSCorrelationID();
            Reply reply = queryReply(request);
            var message = session.createTextMessage(json.writeValueAsString(reply));
            message.setJMSCorrelationID(correlationId);
            try (var producer = session.createProducer(destination)) {
                producer.send(message);
                log.info("JMS queue={} correlationId={} messageId={} status={}", request.getJMSDestination(),
                        WorkloadMessageIdentity.canonicalId(correlationId), request.getJMSMessageID(), reply.status());
            } catch (InvalidDestinationException exception) {
                log.info("JMS messageId={} reason=REPLY_DESTINATION_GONE", request.getJMSMessageID());
            }
        } finally {
            MDC.remove(LOG_TRANSACTION_ID);
        }
    }

    private Reply queryReply(Message request) throws JMSException {
        try {
            Query query = request instanceof TextMessage text ? json.readValue(text.getText(), Query.class) : null;
            return query != null && query.valid()
                    ? new Reply(200, service.report(query.trainerUsername(), query.year(), query.month()))
                    : new Reply(400, null);
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            return new Reply(400, null);
        } catch (ReportNotFoundException exception) {
            return new Reply(404, null);
        } catch (DataAccessException exception) {
            return new Reply(503, null);
        }
    }

    private void quarantine(Message message, Session session, String source, String body, String type, int attempt,
                            WorkloadMessageIdentity identity, String reason) throws JMSException {
        var rejected = session.createTextMessage(body);
        if (type != null) {
            rejected.setStringProperty("_type", type);
        }
        rejected.setStringProperty("originalQueue", source);
        rejected.setStringProperty("failureReason", reason);
        rejected.setStringProperty("originalMessageId", message.getJMSMessageID());
        rejected.setIntProperty("originalDeliveryCount", attempt);
        identity.writeTo(rejected);
        try (var producer = session.createProducer(session.createQueue("DLQ." + source))) {
            producer.send(rejected);
        }
        log.warn("JMS queue={} operationId={} messageId={} result=quarantined attempt={} reason={}",
                source, identity.operationId(), message.getJMSMessageID(), attempt, reason);
    }

    record Query(String trainerUsername, Integer year, Integer month) {
        boolean valid() {
            return trainerUsername != null && !trainerUsername.isBlank()
                    && (year == null || year >= 1 && year <= 9999)
                    && (month == null || year != null && month >= 1 && month <= 12);
        }
    }

    record Reply(int status, Object body) {
    }
}
