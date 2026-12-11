package com.epam.gymreports.domain;

import com.epam.gymreports.exception.WorkloadEventConflictException;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Version;
import org.springframework.data.convert.ValueConverter;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Document(collection = "trainings_duration_summary")
@CompoundIndex(name = "ix_trainer_name", def = "{'trainerFirstName': 1, 'trainerLastName': 1}")
public class TrainingDurationSummary {

    @Id
    private String id;

    @Version
    private Long version;

    private Long profileRevision;

    @Indexed(name = "uk_trainer_username", unique = true)
    private String trainerUsername;

    private String trainerFirstName;
    private String trainerLastName;
    @ValueConverter(TrainerStatusBsonConverter.class)
    private TrainerStatus trainerStatus;

    private List<YearSummary> years = new ArrayList<>();
    private Map<String, TrainingContribution> trainings = new HashMap<>();
    private Map<String, String> processedEvents = new HashMap<>();
    private Set<String> processedEventIds; // Legacy v1 operations lack a verifiable fingerprint.

    private Instant updatedAt;

    protected TrainingDurationSummary() {
        // Required by Spring Data MongoDB.
    }

    public TrainingDurationSummary(
            String trainerUsername,
            String trainerFirstName,
            String trainerLastName,
            TrainerStatus trainerStatus) {

        this.trainerUsername = requireText(trainerUsername, "trainerUsername");
        updateTrainer(trainerFirstName, trainerLastName, trainerStatus);
    }

    private void updateTrainer(
            String trainerFirstName,
            String trainerLastName,
            TrainerStatus trainerStatus) {

        this.trainerFirstName = requireText(
                trainerFirstName, "trainerFirstName");
        this.trainerLastName = requireText(
                trainerLastName, "trainerLastName");

        if (trainerStatus == null) {
            throw new IllegalArgumentException(
                    "trainerStatus must not be null");
        }

        this.trainerStatus = trainerStatus;
        this.updatedAt = Instant.now();
    }

    public void applyProfile(String firstName, String lastName, TrainerStatus status, long revision) {
        if (profileRevision == null || revision > profileRevision) {
            updateTrainer(firstName, lastName, status);
            profileRevision = revision;
        } else if (revision == profileRevision && (!trainerFirstName.equals(firstName)
                || !trainerLastName.equals(lastName) || trainerStatus != status)) {
            throw new WorkloadEventConflictException("Profile revision already used for a different profile");
        }
    }

    public void applyTraining(long trainingId, LocalDate trainingDate, int duration, boolean cancelled) {
        if (trainingDate == null) {
            throw new IllegalArgumentException(
                    "trainingDate must not be null");
        }

        if (duration <= 0) {
            throw new IllegalArgumentException(
                    "trainingDuration must be greater than zero");
        }

        String key = Long.toString(trainingId);
        String date = trainingDate.toString();
        TrainingContribution existing = trainings.get(key);
        if (existing == null) {
            if (!cancelled) {
                adjustDuration(trainingDate, duration);
            }
            trainings.put(key, new TrainingContribution(date, duration, cancelled));
        } else if (!existing.date().equals(date) || existing.minutes() != duration) {
            throw new WorkloadEventConflictException("Training already recorded with a different date or duration");
        } else if (cancelled && !existing.cancelled()) {
            adjustDuration(trainingDate, -existing.minutes());
            trainings.put(key, new TrainingContribution(existing.date(), existing.minutes(), true));
        }
    }

    private void adjustDuration(LocalDate trainingDate, int change) {
        ensureYears();
        YearSummary yearSummary = years.stream()
                .filter(existing ->
                        existing.getYear() == trainingDate.getYear())
                .findFirst()
                .orElseGet(() -> {
                    YearSummary created =
                            new YearSummary(trainingDate.getYear());
                    years.add(created);
                    return created;
                });

        yearSummary.adjustDuration(trainingDate.getMonthValue(), change);

        years.sort(Comparator.comparingInt(YearSummary::getYear));
        updatedAt = Instant.now();
    }

    public boolean hasProcessed(UUID eventId, String fingerprint) {
        String key = eventId.toString();
        if (processedEventIds != null && processedEventIds.contains(key)) {
            throw new WorkloadEventConflictException("Operation ID already used by a legacy event");
        }
        String existing = processedEvents.get(key);
        if (existing != null && !existing.equals(fingerprint)) {
            throw new WorkloadEventConflictException("Operation ID already used for a different event");
        }
        return existing != null;
    }

    public void markProcessed(UUID eventId, String fingerprint) {
        processedEvents.put(eventId.toString(), fingerprint);
        updatedAt = Instant.now();
    }

    public void resetForSnapshot(String firstName, String lastName, TrainerStatus status, long revision) {
        updateTrainer(firstName, lastName, status);
        profileRevision = revision;
        years = new ArrayList<>();
        trainings = new HashMap<>();
        processedEvents = new HashMap<>();
        processedEventIds = null;
    }

    public Set<String> snapshotTrainingIds() {
        return Set.copyOf(trainings.keySet());
    }

    public Map<String, String> previousOperations() {
        Map<String, String> operations = new HashMap<>(processedEvents);
        if (processedEventIds != null) {
            processedEventIds.forEach(id -> operations.put(id, "legacy"));
        }
        return operations;
    }

    private void ensureYears() {
        if (years == null) {
            years = new ArrayList<>();
        }
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                    field + " must not be blank");
        }
        return value;
    }

    public String getId() {
        return id;
    }

    public String getTrainerUsername() {
        return trainerUsername;
    }

    public String getTrainerFirstName() {
        return trainerFirstName;
    }

    public String getTrainerLastName() {
        return trainerLastName;
    }

    public TrainerStatus getTrainerStatus() {
        return trainerStatus;
    }

    public List<YearSummary> getYears() {
        ensureYears();
        return List.copyOf(years);
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    private record TrainingContribution(String date, int minutes, boolean cancelled) {
    }
}
