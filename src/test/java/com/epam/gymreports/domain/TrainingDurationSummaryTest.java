package com.epam.gymreports.domain;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.epam.gymreports.exception.WorkloadEventConflictException;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrainingDurationSummaryTest {

    @Test
    void accumulatesDurationsByYearAndMonth() {
        TrainingDurationSummary summary = summary();

        summary.applyTraining(1, LocalDate.of(2026, 10, 3), 60, false);
        summary.applyTraining(2, LocalDate.of(2026, 10, 17), 30, false);
        summary.applyTraining(3, LocalDate.of(2026, 11, 2), 45, false);
        summary.applyTraining(4, LocalDate.of(2027, 1, 8), 20, false);

        assertEquals(2, summary.getYears().size());
        assertEquals(2026, summary.getYears().get(0).getYear());
        assertEquals(2, summary.getYears().get(0).getMonths().size());
        assertEquals(90, summary.getYears().get(0).getMonths().get(0)
                .getTrainingDurationSummary());
        assertEquals(45, summary.getYears().get(0).getMonths().get(1)
                .getTrainingDurationSummary());
        assertEquals(20, summary.getYears().get(1).getMonths().get(0)
                .getTrainingDurationSummary());
    }

    @Test
    void tracksProcessedEventsAndUpdatesTrainerProfile() {
        TrainingDurationSummary summary = summary();
        UUID eventId = UUID.randomUUID();

        summary.markProcessed(eventId, "fingerprint");
        summary.applyProfile("Jose", "Rojas", TrainerStatus.INACTIVE, 4L);
        summary.applyProfile("Luis", "Rodriguez", TrainerStatus.ACTIVE, 3L);
        summary.applyProfile("Jose", "Rojas", TrainerStatus.INACTIVE, 4L);

        assertTrue(summary.hasProcessed(eventId, "fingerprint"));
        assertThrows(WorkloadEventConflictException.class, () -> summary.hasProcessed(eventId, "different"));
        assertThrows(WorkloadEventConflictException.class,
                () -> summary.applyProfile("Luis", "Rodriguez", TrainerStatus.ACTIVE, 4L));
        assertEquals("Jose", summary.getTrainerFirstName());
        assertEquals(TrainerStatus.INACTIVE, summary.getTrainerStatus());
    }

    @Test
    void rejectsInvalidTrainingData() {
        TrainingDurationSummary summary = summary();

        assertThrows(
                IllegalArgumentException.class,
                () -> summary.applyTraining(1, null, 60, false));
        assertThrows(
                IllegalArgumentException.class,
                () -> summary.applyTraining(1, LocalDate.of(2026, 10, 3), 0, false));
    }

    @Test
    void retainsCancelledTrainingAndZeroTotal() {
        TrainingDurationSummary summary = summary();
        LocalDate october = LocalDate.of(2026, 10, 3);
        LocalDate november = october.plusMonths(1);

        summary.applyTraining(1, november, 45, true);
        summary.applyTraining(1, november, 45, false);
        assertTrue(summary.getYears().isEmpty());

        summary.applyTraining(2, october, 60, false);
        summary.applyTraining(2, october, 60, false);
        assertEquals(List.of(60L), minutes(summary));
        assertThrows(WorkloadEventConflictException.class, () -> summary.applyTraining(2, november, 60, true));
        assertThrows(WorkloadEventConflictException.class, () -> summary.applyTraining(2, october, 59, true));
        summary.applyTraining(2, october, 60, true);
        summary.applyTraining(2, october, 60, false);
        summary.applyTraining(2, october, 60, true);
        assertEquals(List.of(0L), minutes(summary));
    }

    @Test
    void accumulatesBeyondTheIntRange() {
        TrainingDurationSummary summary = summary();
        LocalDate october = LocalDate.of(2026, 10, 3);
        summary.applyTraining(1, october, Integer.MAX_VALUE, false);
        summary.applyTraining(2, october, 1, false);

        assertEquals(List.of(2147483648L), minutes(summary));
    }

    private static List<Long> minutes(TrainingDurationSummary summary) {
        return summary.getYears().stream().flatMap(year -> year.getMonths().stream())
                .map(MonthSummary::getTrainingDurationSummary).toList();
    }

    private static TrainingDurationSummary summary() {
        return new TrainingDurationSummary(
                "luis.rodriguez",
                "Luis",
                "Rodriguez",
                TrainerStatus.ACTIVE);
    }
}
