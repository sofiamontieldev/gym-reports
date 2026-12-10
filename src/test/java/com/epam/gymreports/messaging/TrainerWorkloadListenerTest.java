
package com.epam.gymreports.messaging;

import com.epam.gymreports.service.TrainingDurationSummaryService;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.TransientDataAccessResourceException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TrainerWorkloadListenerTest {

    private final TrainingDurationSummaryService service = mock(TrainingDurationSummaryService.class);
    private final TrainerWorkloadListener listener = new TrainerWorkloadListener(service,
            JsonMapper.builder().findAndAddModules().build());
    private final TextMessage message = mock(TextMessage.class);
    private final Session session = mock(Session.class);
    private final Queue queue = mock(Queue.class);
    private final Queue deadLetterQueue = mock(Queue.class);
    private final TextMessage rejected = mock(TextMessage.class);
    private final MessageProducer producer = mock(MessageProducer.class);
    private final UUID id = UUID.randomUUID();

    @BeforeEach
    void setUp() throws Exception {
        when(message.getJMSDestination()).thenReturn(queue);
        when(queue.getQueueName()).thenReturn("trainer.workload");
        when(message.getStringProperty("_type")).thenReturn("trainer-workload-v1");
        when(session.createQueue("DLQ.trainer.workload")).thenReturn(deadLetterQueue);
        when(session.createProducer(deadLetterQueue)).thenReturn(producer);
        when(session.createTextMessage(any())).thenReturn(rejected);
    }

    @Test
    void delegatesJuanTrainingJson() throws Exception {
        when(message.getText()).thenReturn(body("60"));
        listener.consume(message, session);
        verify(service).process(argThat(event -> id.equals(event.eventId()) && event.trainingDuration() == 60));
        verifyNoInteractions(producer);
    }

    @Test
    void quarantinesJuanInvalidDuration() throws Exception {
        doCallRealMethod().when(service).process(any());
        when(message.getText()).thenReturn(body("null"));
        listener.consume(message, session);
        verify(rejected).setStringProperty("failureReason", "INVALID_FIELDS");
        verify(rejected).setStringProperty("operationId", id.toString());
        verify(producer).send(rejected);
    }

    @Test
    void quarantinesMalformedJson() throws Exception {
        when(message.getText()).thenReturn("{");
        listener.consume(message, session);
        verify(rejected).setStringProperty("failureReason", "INVALID_JSON");
        verify(producer).send(rejected);
        verifyNoInteractions(service);
    }

    @Test
    void letsBrokerRetryTemporaryFailure() throws Exception {
        when(message.getText()).thenReturn(body("60"));
        doThrow(new TransientDataAccessResourceException("Sensitive internal detail")).when(service).process(any());
        assertThrows(IllegalStateException.class, () -> listener.consume(message, session));
        verifyNoInteractions(producer);
    }

    @Test
    void returnsCorrelatedQueryStatusForJuan() throws Exception {
        when(message.getJMSReplyTo()).thenReturn(deadLetterQueue);
        when(message.getJMSCorrelationID()).thenReturn("8fc0146f-69e9-45c0-8b62-e21869811914");
        when(message.getText()).thenReturn("{\"trainerUsername\":\"juan.perez\",\"year\":2026,\"month\":10}");
        when(service.report("juan.perez", 2026, 10)).thenThrow(
                new com.epam.gymreports.exception.ReportNotFoundException("No report"));
        listener.query(message, session);
        var body = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(session).createTextMessage(body.capture());
        assertEquals(404, new com.fasterxml.jackson.databind.ObjectMapper().readTree(body.getValue()).path("status").asInt());
        verify(rejected).setJMSCorrelationID("8fc0146f-69e9-45c0-8b62-e21869811914");
        verify(producer).send(rejected);
    }

    @Test
    void returnsTemporaryUnavailableWithoutSendingInternalDetails() throws Exception {
        when(message.getJMSReplyTo()).thenReturn(deadLetterQueue);
        when(message.getText()).thenReturn("{\"trainerUsername\":\"juan.perez\"}");
        when(service.report("juan.perez", null, null)).thenThrow(
                new TransientDataAccessResourceException("sensitive details"));
        listener.query(message, session);
        var body = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(session).createTextMessage(body.capture());
        assertEquals("{\"status\":503,\"body\":null}", body.getValue());
    }

    @Test
    void rejectsQueryWithInvalidFiltersAndEventsWithUnexpectedType() throws Exception {
        when(message.getJMSReplyTo()).thenReturn(deadLetterQueue);
        when(message.getText()).thenReturn("{\"trainerUsername\":\"juan.perez\",\"month\":10}");
        listener.query(message, session);
        verify(session).createTextMessage("{\"status\":400,\"body\":null}");
        when(message.getStringProperty("_type")).thenReturn("unknown");
        listener.consume(message, session);
        verify(rejected).setStringProperty("failureReason", "INVALID_TYPE");
        verifyNoInteractions(service);
    }

    private String body(String minutes) {
        return """
                {"eventId":"%s","eventType":"TRAINING_ADDED","trainerUsername":"juan.perez",
                "trainerFirstName":"Juan","trainerLastName":"Perez","trainerStatus":"ACTIVE",
                "trainingDate":"2026-10-20","trainingDuration":%s}
                """.formatted(id, minutes);
    }
}
