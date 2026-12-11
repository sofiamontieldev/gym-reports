package com.epam.gymreports.service;

import com.epam.gymreports.api.TrainerWorkloadResponse;
import com.epam.gymreports.api.TrainerWorkloadResponse.WorkloadPeriodResponse;
import com.epam.gymreports.domain.TrainingDurationSummary;
import com.epam.gymreports.domain.TrainerStatus;
import com.epam.gymreports.exception.ReportNotFoundException;
import com.epam.gymreports.exception.ReportYearRequiredException;
import com.epam.gymreports.exception.WorkloadEventConflictException;
import com.epam.gymreports.messaging.EventType;
import com.epam.gymreports.messaging.ReportsRebuild;
import com.epam.gymreports.messaging.TrainerWorkloadEvent;
import com.epam.gymreports.repository.TrainingDurationSummaryRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;

@Service
@ConditionalOnProperty(
        name = "gym.integrations.mongodb.enabled",
        havingValue = "true")
public class TrainingDurationSummaryService {

    private static final BigDecimal MINUTES_PER_HOUR = BigDecimal.valueOf(60);

    private final TrainingDurationSummaryRepository repository;
    private final ReportsProjectionStore projection;
    private final ObjectMapper json;

    public TrainingDurationSummaryService(
            TrainingDurationSummaryRepository repository, ReportsProjectionStore projection, ObjectMapper json) {
        this.repository = repository;
        this.projection = projection;
        this.json = json;
    }

    public boolean process(TrainerWorkloadEvent event) {
        if (event == null) {
            throw new IllegalArgumentException("event must not be null");
        }
        event.validate();
        String fingerprint = event.fingerprint();
        for (int attempt = 1; ; attempt++) {
            try {
                return projection.write(cut -> processAtCut(event, fingerprint, cut));
            } catch (DuplicateKeyException | OptimisticLockingFailureException exception) {
                if (attempt == 3) {
                    throw exception;
                }
            }
        }
    }

    private boolean processAtCut(TrainerWorkloadEvent event, String fingerprint, ReportsProjectionStore.Cut cut) {
        if (event.sequence() <= cut.cutoff()) {
            return false;
        }
        if (!cut.indexed()) {
            indexExistingSummaries(cut);
        }
        if (projection.operation(cut, event.eventId().toString(), fingerprint)) {
            if (!cut.indexed()) {
                projection.advance(event.sequence());
            }
            return false;
        }
        if (event.trainingId() != null) {
            projection.training(cut, event.trainingId(), event.trainerUsername());
        }
        TrainingDurationSummary summary = repository
                .findByTrainerUsername(event.trainerUsername())
                .orElseGet(() -> new TrainingDurationSummary(
                        event.trainerUsername(),
                        event.trainerFirstName(),
                        event.trainerLastName(),
                        event.trainerStatus()));

        if (summary.hasProcessed(event.eventId(), fingerprint)) {
            return false;
        }

        if (event.eventType() == EventType.TRAINER_STATUS_CHANGED) {
            summary.applyProfile(event.trainerFirstName(), event.trainerLastName(),
                    event.trainerStatus(), event.profileRevision());
        } else {
            summary.applyTraining(event.trainingId(), event.trainingDate(), event.trainingDuration(),
                    event.eventType() == EventType.TRAINING_CANCELLED);
        }

        summary.markProcessed(event.eventId(), fingerprint);
        repository.save(summary);
        projection.advance(event.sequence());
        return true;
    }

    private void indexExistingSummaries(ReportsProjectionStore.Cut cut) {
        for (TrainingDurationSummary summary : repository.findAll()) {
            summary.snapshotTrainingIds().forEach(id ->
                    projection.training(cut, Long.parseLong(id), summary.getTrainerUsername()));
            summary.previousOperations().forEach((id, fingerprint) -> {
                if (projection.operation(cut, id, fingerprint)) {
                    throw new WorkloadEventConflictException("Earlier summaries contain a duplicate operation ID");
                }
            });
        }
    }

    public ReportsRebuild.Acknowledgement rebuild(ReportsRebuild request) {
        var snapshot = request.validatedSnapshot();
        String rebuildId = request.rebuildId().toString();
        String fingerprint = fingerprint(snapshot);
        long cutoff = request.cutoff();
        return projection.write(current -> {
            var receipt = projection.receipt(rebuildId);
            if (receipt != null) {
                if (!receipt.getLong("cutoff").equals(cutoff) || !receipt.getString("fingerprint").equals(fingerprint)) {
                    throw new WorkloadEventConflictException("Rebuild ID already used for a different snapshot");
                }
            } else {
                if (cutoff <= current.cutoff() || cutoff < current.latestSequence()) {
                    throw new WorkloadEventConflictException("Snapshot cutoff precedes or conflicts with the projection");
                }
                installSnapshot(snapshot, cutoff);
                projection.completeRebuild(rebuildId, current, cutoff, fingerprint);
            }
            return new ReportsRebuild.Acknowledgement(request.rebuildId(), cutoff);
        });
    }

    private void installSnapshot(ReportsRebuild.Snapshot snapshot, long cutoff) {
        var existing = new HashMap<String, TrainingDurationSummary>();
        repository.findAll().forEach(summary -> existing.put(summary.getTrainerUsername(), summary));
        var summaries = new HashMap<String, TrainingDurationSummary>();
        for (var trainer : snapshot.trainers()) {
            var profile = trainer.profile();
            var status = profile.isActive() ? TrainerStatus.ACTIVE : TrainerStatus.INACTIVE;
            var summary = existing.remove(trainer.trainerUsername());
            if (summary == null) {
                summary = new TrainingDurationSummary(trainer.trainerUsername(), profile.trainerFirstName(),
                        profile.trainerLastName(), status);
            }
            summary.resetForSnapshot(profile.trainerFirstName(), profile.trainerLastName(), status, cutoff);
            summaries.put(trainer.trainerUsername(), summary);
        }
        var next = new ReportsProjectionStore.Cut(cutoff, cutoff, true);
        for (var training : snapshot.trainings()) {
            summaries.get(training.trainerUsername()).applyTraining(training.trainingId(), training.trainingDate(),
                    training.trainingDuration(), false);
            projection.training(next, training.trainingId(), training.trainerUsername());
        }
        repository.saveAll(summaries.values());
        repository.deleteAll(existing.values());
    }

    private String fingerprint(ReportsRebuild.Snapshot snapshot) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(snapshot)));
        } catch (JsonProcessingException | NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Cannot fingerprint the workload snapshot", exception);
        }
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
                        .map(existingMonth -> {
                            long minutes = existingMonth.getTrainingDurationSummary();
                            return new WorkloadPeriodResponse(existingYear.getYear(), existingMonth.getMonth(),
                                    minutes, BigDecimal.valueOf(minutes).divide(MINUTES_PER_HOUR, 2, RoundingMode.HALF_UP));
                        }))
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

}
