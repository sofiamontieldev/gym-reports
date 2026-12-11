package com.epam.gymreports.messaging;

import com.epam.gymreports.exception.WorkloadEventConflictException;
import com.epam.gymreports.service.TrainingDurationSummaryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.jms.InvalidDestinationException;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class ReportsRebuildListenerTest {

    private final ObjectMapper json = new ObjectMapper();
    private final TrainingDurationSummaryService service = mock(TrainingDurationSummaryService.class);
    private final ReportsRebuildListener listener = new ReportsRebuildListener(service, json);
    private final TextMessage request = mock(TextMessage.class);
    private final TextMessage reply = mock(TextMessage.class);
    private final Session session = mock(Session.class);
    private final MessageProducer producer = mock(MessageProducer.class);

    @Test
    void repliesWithConfirmedIdentityAndClearsTraceAfterTheDestinationDisappears() throws Exception {
        var rebuildId = UUID.randomUUID();
        var transactionId = UUID.randomUUID();
        prepare("""
                {"rebuildId":"%s","cutoff":10,"snapshot":{"trainers":[],"trainings":[]}}
                """.formatted(rebuildId));
        when(request.getObjectProperty("transactionId")).thenReturn(transactionId.toString());
        when(service.rebuild(any())).thenAnswer(invocation -> {
            assertThat(MDC.get("logTransactionId")).isEqualTo(transactionId.toString());
            return new ReportsRebuild.Acknowledgement(rebuildId, 10);
        });
        doThrow(new InvalidDestinationException("Client closed the temporary destination")).when(producer).send(reply);

        listener.rebuild(request, session);

        verify(session).createTextMessage("{\"status\":200,\"body\":{\"rebuildId\":\""
                + rebuildId + "\",\"cutoff\":10}}");
        verify(reply).setJMSCorrelationID("request-id");
        verify(producer).close();
        assertThat(MDC.get("logTransactionId")).isNull();
    }

    @Test
    void respondsWithConflictForARejectedCutAndBadRequestForInvalidJson() throws Exception {
        prepare("{\"cutoff\":1}");
        when(service.rebuild(any())).thenThrow(new WorkloadEventConflictException("Stale snapshot"));
        listener.rebuild(request, session);
        verify(session).createTextMessage("{\"status\":409,\"body\":null}");

        when(request.getText()).thenReturn("{\"cutoff\":1,\"cutoff\":2}");
        listener.rebuild(request, session);
        verify(session).createTextMessage("{\"status\":400,\"body\":null}");
    }

    @Test
    void ignoresRequestsWithNoReplyDestination() throws Exception {
        MDC.put("logTransactionId", UUID.randomUUID().toString());
        listener.rebuild(request, session);
        assertThat(MDC.get("logTransactionId")).isNull();
        verify(service, never()).rebuild(any());
    }

    @Test
    void keepsOnlyTheValidatedIdFromReadableJsonWithInvalidFields(CapturedOutput output) throws Exception {
        UUID rebuildId = UUID.randomUUID();
        prepare("{\"rebuildId\":\"" + rebuildId + "\",\"cutoff\":\"internal-fixture-marker\"}");
        when(request.getObjectProperty("transactionId")).thenReturn("untrusted-trace-marker");

        listener.rebuild(request, session);

        verify(session).createTextMessage("{\"status\":400,\"body\":null}");
        verify(service, never()).rebuild(any());
        assertThat(output.getAll()).contains("status=400 reason=INVALID_FIELDS rebuildId=" + rebuildId)
                .doesNotContain("internal-fixture-marker", "untrusted-trace-marker");
        assertThat(MDC.get("logTransactionId")).isNull();
    }

    private void prepare(String jsonText) throws Exception {
        var destination = mock(Queue.class);
        when(request.getText()).thenReturn(jsonText);
        when(request.getJMSReplyTo()).thenReturn(destination);
        when(request.getJMSCorrelationID()).thenReturn("request-id");
        when(session.createTextMessage(anyString())).thenReturn(reply);
        when(session.createProducer(destination)).thenReturn(producer);
    }
}
