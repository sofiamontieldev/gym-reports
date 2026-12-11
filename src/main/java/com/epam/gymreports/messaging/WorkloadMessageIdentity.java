package com.epam.gymreports.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.jms.JMSException;
import jakarta.jms.Message;

import java.util.Locale;
import java.util.regex.Pattern;

record WorkloadMessageIdentity(String operationId, Long sequence, String transactionId, Long trainingId) {

    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    static WorkloadMessageIdentity fromHeaders(Message message) throws JMSException {
        return new WorkloadMessageIdentity(canonicalId(message.getObjectProperty("operationId")),
                positiveLong(message.getObjectProperty("sequence")),
                canonicalId(message.getObjectProperty("transactionId")),
                positiveLong(message.getObjectProperty("trainingId")));
    }

    static WorkloadMessageIdentity fromBody(JsonNode body) {
        return new WorkloadMessageIdentity(canonicalId(body.path("eventId").textValue()),
                positiveLong(body.path("sequence")), canonicalId(body.path("transactionId").textValue()),
                positiveLong(body.path("trainingId")));
    }

    WorkloadMessageIdentity withFallback(WorkloadMessageIdentity body) {
        return new WorkloadMessageIdentity(operationId != null ? operationId : body.operationId,
                sequence != null ? sequence : body.sequence,
                transactionId != null ? transactionId : body.transactionId,
                trainingId != null ? trainingId : body.trainingId);
    }

    boolean disagreesWith(WorkloadMessageIdentity body) {
        return different(operationId, body.operationId) || different(sequence, body.sequence)
                || different(transactionId, body.transactionId) || different(trainingId, body.trainingId);
    }

    boolean complete() {
        return operationId != null && sequence != null && transactionId != null;
    }

    void writeTo(Message message) throws JMSException {
        if (operationId != null) {
            message.setStringProperty("operationId", operationId);
        }
        if (sequence != null) {
            message.setLongProperty("sequence", sequence);
        }
        if (transactionId != null) {
            message.setStringProperty("transactionId", transactionId);
        }
        if (trainingId != null) {
            message.setLongProperty("trainingId", trainingId);
        }
    }

    static String canonicalId(Object value) {
        return value instanceof String id && UUID.matcher(id).matches() ? id : null;
    }

    static String normalizedId(Object value) {
        return value instanceof String id ? canonicalId(id.toLowerCase(Locale.ROOT)) : null;
    }

    private static Long positiveLong(Object value) {
        return value instanceof Long number && number > 0 ? number : null;
    }

    private static Long positiveLong(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0
                ? value.longValue() : null;
    }

    private static boolean different(Object first, Object second) {
        return first != null && second != null && !first.equals(second);
    }
}
