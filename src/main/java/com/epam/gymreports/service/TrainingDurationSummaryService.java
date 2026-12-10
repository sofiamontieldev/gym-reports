package com.epam.gymreports.service;

import com.epam.gymreports.domain.TrainingDurationSummary;
import com.epam.gymreports.api.TrainerWorkloadResponse;
import com.epam.gymreports.api.TrainerWorkloadResponse.WorkloadPeriodResponse;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;

import java.util.Comparator;
import com.epam.gymreports.exception.ReportNotFoundException;
import com.epam.gymreports.exception.ReportYearRequiredException;
import com.epam.gymreports.messaging.EventType;
import com.epam.gymreports.messaging.TrainerWorkloadEvent;
import com.epam.gymreports.repository.TrainingDurationSummaryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(
        name = "gym.integrations.mongodb.enabled",
        havingValue = "true")
public class TrainingDurationSummaryService {

    private static final Logger log =
            LoggerFactory.getLogger(
                    TrainingDurationSummaryService.class);

    private final TrainingDurationSummaryRepository repository;

    public TrainingDurationSummaryService(
            TrainingDurationSummaryRepository repository) {
        this.repository = repository;
    }

    public void process(TrainerWorkloadEvent event) {
        validateEvent(event);
        for (int attempt = 1; ; attempt++) {
            try {
                apply(event);
                return;
            } catch (DuplicateKeyException | OptimisticLockingFailureException exception) {
                if (attempt == 3) {
                    throw exception;
                }
            }
        }
    }

    private void apply(TrainerWorkloadEvent event) {

        TrainingDurationSummary summary = repository
                .findByTrainerUsername(event.trainerUsername())
                .orElseGet(() -> new TrainingDurationSummary(
                        event.trainerUsername(),
                        event.trainerFirstName(),
                        event.trainerLastName(),
                        event.trainerStatus()));

        if (summary.hasProcessed(event.eventId())) {
            log.info(
                    "Reports eventId={} result=duplicate", event.eventId());
            return;
        }

        summary.applyProfile(
                event.trainerFirstName(),
                event.trainerLastName(),
                event.trainerStatus(), event.profileRevision());

        if (event.eventType() == EventType.TRAINING_ADDED) {

            summary.addTraining(
                    event.trainingDate(),
                    event.trainingDuration());
        }

        summary.markProcessed(event.eventId());
        repository.save(summary);

        log.info("Reports eventId={} type={} result=processed", event.eventId(), event.eventType());
    }

    public TrainerWorkloadResponse report(String username, Integer year, Integer month) {
        if (month != null && year == null) {
            throw new ReportYearRequiredException();
        }
        var summary = findByUsername(username);
        var periods = summary.getYears().stream()
                .filter(existingYear -> year == null || existingYear.getYear() == year)
                .flatMap(existingYear -> existingYear.getMonths().stream()
                        .filter(existingMonth -> month == null || existingMonth.getMonth() == month)
                        .map(existingMonth -> new WorkloadPeriodResponse(existingYear.getYear(),
                                existingMonth.getMonth(), existingMonth.getTrainingDurationSummary())))
                .sorted(Comparator.comparingInt(WorkloadPeriodResponse::year)
                        .thenComparingInt(WorkloadPeriodResponse::month))
                .toList();
        return new TrainerWorkloadResponse(summary.getTrainerUsername(), summary.getTrainerFirstName(),
                summary.getTrainerLastName(), summary.getTrainerStatus(), "MINUTES", periods);
    }

    public TrainingDurationSummary findByUsername(String username) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException(
                    "Enter a trainer username.");
        }

        return repository.findByTrainerUsername(username)
                .orElseThrow(() -> new ReportNotFoundException(
                        "No workload report was found for this trainer."));
    }

    public static void validateEvent(
            TrainerWorkloadEvent event) {

        if (event == null) {
            throw new IllegalArgumentException(
                    "event must not be null");
        }

        if (event.eventId() == null) {
            throw new IllegalArgumentException(
                    "eventId must not be null");
        }

        if (event.eventType() == null) {
            throw new IllegalArgumentException(
                    "eventType must not be null");
        }

        requireText(event.trainerUsername(), "trainerUsername");
        requireText(event.trainerFirstName(), "trainerFirstName");
        requireText(event.trainerLastName(), "trainerLastName");

        if (event.profileRevision() != null && event.profileRevision() < 0) {
            throw new IllegalArgumentException("profileRevision must be nonnegative");
        }
        if (event.eventType() == EventType.TRAINING_ADDED) {
            validateTrainingAdded(event);
        }
        if (event.trainerStatus() == null) {
            throw new IllegalArgumentException(
                    "trainerStatus must not be null");
        }
    }

    private static void validateTrainingAdded(
            TrainerWorkloadEvent event) {

        if (event.trainingDate() == null) {
            throw new IllegalArgumentException(
                    "trainingDate is required for TRAINING_ADDED");
        }

        if (event.trainingDuration() == null
                || event.trainingDuration() <= 0) {
            throw new IllegalArgumentException(
                    "trainingDuration must be greater than zero");
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                    field + " must not be blank");
        }
    }
}