package com.epam.gymreports.messaging;

import com.epam.gymreports.exception.WorkloadEventConflictException;
import com.epam.gymreports.service.TrainingDurationSummaryService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import jakarta.jms.InvalidDestinationException;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jms.annotation.JmsListener;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
@ConditionalOnProperty(name = "gym.integrations.activemq.enabled", havingValue = "true")
class ReportsRebuildListener {

    private static final Logger log = LoggerFactory.getLogger(ReportsRebuildListener.class);
    private static final String LOG_TRANSACTION_ID = "logTransactionId";
    private final TrainingDurationSummaryService service;
    private final ObjectMapper json;
    private final ObjectReader reader;

    ReportsRebuildListener(TrainingDurationSummaryService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
        this.reader = json.readerFor(ReportsRebuild.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature());
    }

    @JmsListener(destination = "${gym.messaging.reports-rebuild-queue:reports.rebuild}")
    public void rebuild(Message request, Session session) throws JMSException, JsonProcessingException {
        MDC.remove(LOG_TRANSACTION_ID);
        try {
            var destination = request.getJMSReplyTo();
            var correlationId = request.getJMSCorrelationID();
            if (destination == null || correlationId == null || correlationId.isBlank()) {
                return;
            }
            String transactionId = WorkloadMessageIdentity.normalizedId(request.getObjectProperty("transactionId"));
            if (transactionId != null) {
                MDC.put(LOG_TRANSACTION_ID, transactionId);
            }
            var result = apply(request);
            var reply = session.createTextMessage(json.writeValueAsString(result));
            reply.setJMSCorrelationID(correlationId);
            try (var producer = session.createProducer(destination)) {
                producer.send(reply);
            } catch (InvalidDestinationException exception) {
                log.info("Reports rebuild correlationId={} result=reply_destination_gone",
                        WorkloadMessageIdentity.normalizedId(correlationId));
            }
        } finally {
            MDC.remove(LOG_TRANSACTION_ID);
        }
    }

    private TrainerWorkloadListener.Reply apply(Message request) throws JMSException {
        String body = request instanceof TextMessage text ? text.getText() : null;
        if (body == null) {
            return reject(400, "INVALID_FIELDS", null);
        }
        ReportsRebuild rebuild;
        try {
            rebuild = reader.readValue(body);
        } catch (JsonMappingException exception) {
            return reject(400, "INVALID_FIELDS", readableRebuildId(body));
        } catch (JsonProcessingException exception) {
            return reject(400, "INVALID_JSON", null);
        }
        if (rebuild == null) {
            return reject(400, "INVALID_FIELDS", null);
        }
        try {
            var acknowledgement = service.rebuild(rebuild);
            log.info("Reports rebuild rebuildId={} cutoff={} result=confirmed",
                    acknowledgement.rebuildId(), acknowledgement.cutoff());
            return new TrainerWorkloadListener.Reply(200, acknowledgement);
        } catch (WorkloadEventConflictException exception) {
            return reject(409, "CONFLICT", rebuild.rebuildId());
        } catch (IllegalArgumentException exception) {
            return reject(400, "INVALID_FIELDS", rebuild.rebuildId());
        }
    }

    private UUID readableRebuildId(String body) {
        try {
            JsonNode payload = reader.readTree(body);
            String rebuildId = payload == null ? null
                    : WorkloadMessageIdentity.normalizedId(payload.path("rebuildId").textValue());
            return rebuildId == null ? null : UUID.fromString(rebuildId);
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    private static TrainerWorkloadListener.Reply reject(int status, String reason, UUID rebuildId) {
        log.warn("Reports rebuild result=rejected status={} reason={} rebuildId={}", status, reason, rebuildId);
        return new TrainerWorkloadListener.Reply(status, null);
    }
}
