package com.epam.gymreports.messaging;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

public record ReportsRebuild(UUID rebuildId, Long cutoff, Snapshot snapshot) {

    public Snapshot validatedSnapshot() {
        if (rebuildId == null || cutoff == null || cutoff < 0 || snapshot == null
                || snapshot.trainers() == null || snapshot.trainings() == null) {
            throw new IllegalArgumentException("Rebuild identity, cutoff and snapshot arrays are required");
        }
        var trainers = new HashSet<String>();
        for (SnapshotTrainer trainer : snapshot.trainers()) {
            if (trainer == null || !validText(trainer.trainerUsername()) || trainer.profile() == null
                    || !trainers.add(trainer.trainerUsername())) {
                throw new IllegalArgumentException("Snapshot trainer must be valid and unique");
            }
            Profile profile = trainer.profile();
            if (!validText(profile.trainerFirstName()) || !validText(profile.trainerLastName())
                    || profile.isActive() == null || !cutoff.equals(profile.revision())) {
                throw new IllegalArgumentException("Snapshot profile must be complete and use the cutoff as revision");
            }
        }
        var trainings = new HashSet<Long>();
        for (SnapshotTraining training : snapshot.trainings()) {
            if (training == null || !trainers.contains(training.trainerUsername()) || training.trainingId() == null
                    || training.trainingId() <= 0 || !trainings.add(training.trainingId())
                    || training.trainingDate() == null || training.trainingDate().getYear() < 1
                    || training.trainingDate().getYear() > 9999
                    || training.trainingDuration() == null || training.trainingDuration() <= 0) {
                throw new IllegalArgumentException("Snapshot training must be valid, unique and reference a trainer");
            }
        }
        return new Snapshot(snapshot.trainers().stream().sorted(Comparator.comparing(SnapshotTrainer::trainerUsername))
                .toList(), snapshot.trainings().stream().sorted(Comparator.comparing(SnapshotTraining::trainingId))
                .toList());
    }

    private static boolean validText(String value) {
        return value != null && !value.isBlank() && value.length() <= 255;
    }

    public record Snapshot(List<SnapshotTrainer> trainers, List<SnapshotTraining> trainings) {
    }

    public record SnapshotTrainer(String trainerUsername, Profile profile) {
    }

    public record Profile(String trainerFirstName, String trainerLastName, Boolean isActive, Long revision) {
    }

    public record SnapshotTraining(Long trainingId, String trainerUsername, LocalDate trainingDate,
                                   Integer trainingDuration) {
    }

    public record Acknowledgement(UUID rebuildId, long cutoff) {
    }
}
