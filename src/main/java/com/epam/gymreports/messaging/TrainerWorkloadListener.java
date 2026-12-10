
package com.epam.gymreports.messaging;

import com.epam.gymreports.exception.ReportNotFoundException;
import com.epam.gymreports.service.TrainingDurationSummaryService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.jms.InvalidDestinationException;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jms.annotation.JmsListener;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
@ConditionalOnProperty(name = "gym.integrations.activemq.enabled", havingValue = "true")
public class TrainerWorkloadListener {

    private static final Logger log = LoggerFactory.getLogger(TrainerWorkloadListener.class);

    private final TrainingDurationSummaryService service;
    private final ObjectMapper json;

    public TrainerWorkloadListener(TrainingDurationSummaryService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    @JmsListener(destination = "${gym.messaging.trainer-workload-queue:trainer.workload}")
    public void consume(Message message, Session session) throws JMSException {
        String source = ((Queue) message.getJMSDestination()).getQueueName();
        String body = message instanceof TextMessage text ? text.getText() : null;
        UUID eventId = null;
        try {
            if (body == null || !"trainer-workload-v1".equals(message.getStringProperty("_type"))) {
                quarantine(message, session, source, body, null, "INVALID_TYPE");
                return;
            }
            var event = json.readValue(body, TrainerWorkloadEvent.class);
            eventId = event == null ? null : event.eventId();
            service.process(event);
            log.info("JMS queue={} operationId={} result=processed attempt={}", source, eventId, attempt(message));
        } catch (JsonProcessingException exception) {
            quarantine(message, session, source, body, eventId, "INVALID_JSON");
        } catch (IllegalArgumentException | ArithmeticException exception) {
            quarantine(message, session, source, body, eventId, "INVALID_FIELDS");
        } catch (RuntimeException exception) {
            log.warn("JMS queue={} operationId={} result=retry attempt={} reason=PROCESSING_FAILURE",
                    source, eventId, attempt(message));
            throw new IllegalStateException("PROCESSING_FAILURE");
        }
    }

    @JmsListener(destination = "${gym.messaging.reports-queries-queue:reports.queries}")
    public void query(Message request, Session session) throws JMSException, JsonProcessingException {
        var destination = request.getJMSReplyTo();
        if (destination == null) {
            return;
        }
        Reply reply;
        try {
            Query query = request instanceof TextMessage text ? json.readValue(text.getText(), Query.class) : null;
            reply = query != null && query.valid()
                    ? new Reply(200, service.report(query.trainerUsername(), query.year(), query.month()))
                    : new Reply(400, null);
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            reply = new Reply(400, null);
        } catch (ReportNotFoundException exception) {
            reply = new Reply(404, null);
        } catch (DataAccessException exception) {
            reply = new Reply(503, null);
        }
        var message = session.createTextMessage(json.writeValueAsString(reply));
        message.setJMSCorrelationID(request.getJMSCorrelationID());
        try (var producer = session.createProducer(destination)) {
            producer.send(message);
            log.info("JMS queue={} messageId={} status={}", request.getJMSDestination(),
                    request.getJMSMessageID(), reply.status());
        } catch (InvalidDestinationException exception) {
            log.info("JMS messageId={} reason=REPLY_DESTINATION_GONE", request.getJMSMessageID());
        }
    }

    private void quarantine(Message message, Session session, String source, String body, UUID eventId, String reason)
            throws JMSException {
        var rejected = session.createTextMessage(body);
        rejected.setStringProperty("_type", "trainer-workload-v1");
        rejected.setStringProperty("originalQueue", source);
        rejected.setStringProperty("failureReason", reason);
        rejected.setStringProperty("originalMessageId", message.getJMSMessageID());
        rejected.setIntProperty("originalDeliveryCount", attempt(message));
        if (eventId != null) {
            rejected.setStringProperty("operationId", eventId.toString());
        }
        try (var producer = session.createProducer(session.createQueue("DLQ." + source))) {
            producer.send(rejected);
        }
        log.warn("JMS queue={} operationId={} messageId={} result=quarantined attempt={} reason={}",
                source, eventId, message.getJMSMessageID(), attempt(message), reason);
    }

    private static int attempt(Message message) throws JMSException {
        return message.getIntProperty("JMSXDeliveryCount");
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
