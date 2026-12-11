package com.epam.gymreports.service;

import com.epam.gymreports.domain.TrainerStatus;
import com.epam.gymreports.domain.TrainingDurationSummary;
import com.epam.gymreports.exception.WorkloadEventConflictException;
import com.epam.gymreports.messaging.EventType;
import com.epam.gymreports.messaging.ReportsRebuild;
import com.epam.gymreports.messaging.TrainerWorkloadEvent;
import com.epam.gymreports.repository.TrainingDurationSummaryRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.junit.jupiter.api.BeforeEach;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.ArgumentMatchers.any;

@ExtendWith(MockitoExtension.class)
class TrainingDurationSummaryServiceTest {

    private static final UUID TRANSACTION = UUID.randomUUID();

    @Mock
    private TrainingDurationSummaryRepository repository;
    @Mock
    private ReportsProjectionStore projection;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    @InjectMocks
    private TrainingDurationSummaryService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void runProjectionWorkWithOneCut() {
        lenient().when(projection.write(any())).thenAnswer(invocation ->
                invocation.<Function<ReportsProjectionStore.Cut, ?>>getArgument(0)
                        .apply(new ReportsProjectionStore.Cut(-1L, -1L, true)));
    }

    @Test
    void replacesExistingSummariesAndAcknowledgesTheSameSnapshot() {
        var service = new TrainingDurationSummaryService(repository, projection, json);
        var old = new TrainingDurationSummary("juan.perez", "Juan", "Pérez", TrainerStatus.ACTIVE);
        var removed = new TrainingDurationSummary("luz.castro", "Luz", "Castro", TrainerStatus.INACTIVE);
        old.applyTraining(9, LocalDate.of(2026, 10, 2), 99, false);
        when(repository.findAll()).thenReturn(List.of(old, removed));
        UUID rebuildId = UUID.randomUUID();
        var snapshot = new ReportsRebuild(rebuildId, 10L, new ReportsRebuild.Snapshot(List.of(
                new ReportsRebuild.SnapshotTrainer("juan.perez", new ReportsRebuild.Profile("Juan", "Pérez", false, 10L)),
                new ReportsRebuild.SnapshotTrainer("ana.rojas", new ReportsRebuild.Profile("Ana", "Rojas", true, 10L))),
                List.of(new ReportsRebuild.SnapshotTraining(10L, "juan.perez", LocalDate.of(2026, 10, 3), 45))));
        var receipt = new AtomicReference<Document>();
        when(projection.receipt(rebuildId.toString())).thenAnswer(invocation -> receipt.get());
        org.mockito.Mockito.doAnswer(invocation -> {
            receipt.set(new Document("cutoff", 10L).append("fingerprint", invocation.getArgument(3, String.class)));
            return null;
        }).when(projection).completeRebuild(org.mockito.ArgumentMatchers.eq(rebuildId.toString()), any(),
                org.mockito.ArgumentMatchers.eq(10L), any());

        var confirmed = service.rebuild(snapshot);
        assertEquals(new ReportsRebuild.Acknowledgement(rebuildId, 10), confirmed);
        assertEquals(45, old.getYears().getFirst().getMonths().getFirst().getTrainingDurationSummary());
        assertEquals(TrainerStatus.INACTIVE, old.getTrainerStatus());
        verify(repository).deleteAll(org.mockito.ArgumentMatchers.argThat(entries ->
                entries.iterator().next().equals(removed)));
        assertEquals(confirmed, service.rebuild(snapshot));
        assertThrows(WorkloadEventConflictException.class, () -> service.rebuild(new ReportsRebuild(rebuildId, 10L,
                new ReportsRebuild.Snapshot(List.of(), List.of()))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void skipsCoveredEventsAndRejectsAnOlderCutBeforeWritingSummaries() {
        var service = new TrainingDurationSummaryService(repository, projection, json);
        useCut(new ReportsProjectionStore.Cut(5, 9, true));
        assertFalse(service.process(trainingEvent(UUID.randomUUID(), 30)));
        var snapshot = new ReportsRebuild(UUID.randomUUID(), 8L, new ReportsRebuild.Snapshot(List.of(), List.of()));
        assertThrows(WorkloadEventConflictException.class, () -> service.rebuild(snapshot));
        verify(repository, never()).findAll();
    }

    @Test
    void indexesAndAcknowledgesAnExistingOperationWithoutDuplicatingItsMinutes() {
        var cut = new ReportsProjectionStore.Cut(-1, -1, false);
        useCut(cut);
        var previous = new TrainingDurationSummary("juan.perez", "Juan", "Pérez", TrainerStatus.ACTIVE);
        var event = trainingEvent(UUID.randomUUID(), 45);
        previous.applyTraining(event.trainingId(), event.trainingDate(), event.trainingDuration(), false);
        previous.markProcessed(event.eventId(), event.fingerprint());
        when(repository.findAll()).thenReturn(List.of(previous));
        when(projection.operation(cut, event.eventId().toString(), event.fingerprint())).thenReturn(false, true);
        assertFalse(service.process(event));
        verify(projection).advance(event.sequence());
        verify(projection).training(cut, event.trainingId(), event.trainerUsername());
        verify(repository, never()).save(previous);
    }

    @SuppressWarnings("unchecked")
    private void useCut(ReportsProjectionStore.Cut cut) {
        doAnswer(invocation -> invocation.<Function<ReportsProjectionStore.Cut, ?>>getArgument(0).apply(cut))
                .when(projection).write(any());
    }

    @Test
    void rejectsDuplicateTrainersAndOrphanedSnapshotTrainings() {
        var trainer = new ReportsRebuild.SnapshotTrainer("ana.rojas", new ReportsRebuild.Profile("Ana", "Rojas", true, 10L));
        var orphan = new ReportsRebuild.SnapshotTraining(10L, "luz.castro", LocalDate.of(2026, 10, 3), 30);
        UUID rebuildId = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class, () -> new ReportsRebuild(rebuildId, 10L,
                new ReportsRebuild.Snapshot(List.of(trainer, trainer), List.of())).validatedSnapshot());
        assertThrows(IllegalArgumentException.class, () -> new ReportsRebuild(rebuildId, 10L,
                new ReportsRebuild.Snapshot(List.of(trainer), List.of(orphan))).validatedSnapshot());
    }

    @Test
    void createsAndStoresMonthlySummaryForTrainingEvent() {
        TrainerWorkloadEvent event = trainingEvent(UUID.randomUUID(), 60);
        when(repository.findByTrainerUsername("juan.perez"))
                .thenReturn(Optional.empty());

        service.process(event);

        ArgumentCaptor<TrainingDurationSummary> captor =
                ArgumentCaptor.forClass(TrainingDurationSummary.class);
        verify(repository).save(captor.capture());

        TrainingDurationSummary saved = captor.getValue();
        assertEquals("juan.perez", saved.getTrainerUsername());
        assertEquals(60, saved.getYears().getFirst().getMonths().getFirst()
                .getTrainingDurationSummary());
        assertEquals(TrainerStatus.ACTIVE, saved.getTrainerStatus());
    }

    @Test
    void ignoresDuplicateEvent() {
        UUID eventId = UUID.randomUUID();
        TrainerWorkloadEvent event = trainingEvent(eventId, 60);
        TrainingDurationSummary existing = new TrainingDurationSummary(
                "juan.perez", "Juan", "Perez", TrainerStatus.ACTIVE);
        existing.markProcessed(eventId, event.fingerprint());
        when(repository.findByTrainerUsername("juan.perez"))
                .thenReturn(Optional.of(existing));

        assertFalse(service.process(event));

        verify(repository, never()).save(existing);
    }

    @Test
    void appliesStatusChangeWithoutAddingDuration() {
        TrainerWorkloadEvent event = new TrainerWorkloadEvent(
                UUID.randomUUID(),
                EventType.TRAINER_STATUS_CHANGED,
                3L,
                TRANSACTION,
                "juan.perez",
                "Juan",
                "Perez",
                TrainerStatus.INACTIVE,
                null,
                null,
                null,
                3L);
        when(repository.findByTrainerUsername("juan.perez"))
                .thenReturn(Optional.empty());

        service.process(event);

        ArgumentCaptor<TrainingDurationSummary> captor =
                ArgumentCaptor.forClass(TrainingDurationSummary.class);
        verify(repository).save(captor.capture());
        assertEquals(TrainerStatus.INACTIVE, captor.getValue().getTrainerStatus());
        assertTrue(captor.getValue().getYears().isEmpty());
    }

    @Test
    void rejectsInvalidTrainingEvent() {
        TrainerWorkloadEvent event = trainingEvent(UUID.randomUUID(), 0);

        assertThrows(IllegalArgumentException.class, () -> service.process(event));
        verify(repository, never()).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void reportsMissingTrainer() {
        when(repository.findByTrainerUsername("missing.trainer"))
                .thenReturn(Optional.empty());

        assertThrows(
                com.epam.gymreports.exception.ReportNotFoundException.class,
                () -> service.findByUsername("missing.trainer"));
    }

    @Test
    void rereadsJuanSummaryAfterAMongoVersionConflict() {
        var event = trainingEvent(UUID.randomUUID(), 45);
        var prior = new TrainingDurationSummary("juan.perez", "Juan", "Perez", TrainerStatus.ACTIVE);
        var current = new TrainingDurationSummary("juan.perez", "Juan", "Perez", TrainerStatus.INACTIVE);
        current.applyProfile("Juan", "Perez", TrainerStatus.INACTIVE, 3L);
        current.applyTraining(7, event.trainingDate(), 120, false);
        when(repository.findByTrainerUsername("juan.perez"))
                .thenReturn(Optional.of(prior), Optional.of(current));
        when(repository.save(prior)).thenThrow(new org.springframework.dao.OptimisticLockingFailureException("stale"));

        service.process(event);

        verify(repository).save(current);
        assertEquals(165, current.getYears().getFirst().getMonths().getFirst().getTrainingDurationSummary());
        assertEquals(TrainerStatus.INACTIVE, current.getTrainerStatus());
    }

    @Test
    void cancelsOnlyTheMatchingClassAndRejectsOperationIdReuse() {
        var summary = new TrainingDurationSummary("juan.perez", "Juan", "Perez", TrainerStatus.ACTIVE);
        when(repository.findByTrainerUsername("juan.perez")).thenReturn(Optional.of(summary));
        var first = trainingEvent(UUID.randomUUID(), 61);
        var second = trainingEvent(UUID.randomUUID(), EventType.TRAINING_ADDED, 9, 2, 45);
        var cancel = trainingEvent(UUID.randomUUID(), EventType.TRAINING_CANCELLED, 9, 3, 45);

        service.process(first);
        service.process(second);
        assertEquals(106, service.report("juan.perez", 2026, 10).periods().getFirst().trainingDuration());
        service.process(cancel);
        assertFalse(service.process(cancel));
        assertThrows(WorkloadEventConflictException.class,
                () -> service.process(trainingEvent(cancel.eventId(), EventType.TRAINING_CANCELLED, 9, 3, 44)));

        var period = service.report("juan.perez", 2026, 10).periods().getFirst();
        assertEquals(61, period.trainingDuration());
        assertEquals(new BigDecimal("1.02"), period.trainingHours());
    }

    private static TrainerWorkloadEvent trainingEvent(
            UUID eventId,
            int duration) {
        return trainingEvent(eventId, EventType.TRAINING_ADDED, 8, 1, duration);
    }

    private static TrainerWorkloadEvent trainingEvent(UUID eventId, EventType type, long trainingId,
                                                      long sequence, int duration) {
        return new TrainerWorkloadEvent(
                eventId,
                type,
                sequence,
                TRANSACTION,
                "juan.perez",
                "Juan",
                "Perez",
                TrainerStatus.ACTIVE,
                trainingId,
                LocalDate.of(2026, 10, 20),
                duration,
                null);
    }
}
