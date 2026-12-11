package com.epam.gymreports.messaging;

import com.epam.gymreports.domain.TrainerStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

public record TrainerWorkloadEvent(
        UUID eventId,
        EventType eventType,
        Long sequence,
        UUID transactionId,
        String trainerUsername,
        String trainerFirstName,
        String trainerLastName,
        TrainerStatus trainerStatus,
        Long trainingId,
        LocalDate trainingDate,
        Integer trainingDuration,
        Long profileRevision) {

    public void validate() {
        if (eventId == null || eventType == null || transactionId == null || sequence == null || sequence <= 0
                || trainerStatus == null) {
            throw new IllegalArgumentException("Event identity, type, positive sequence and status are required");
        }
        requireText(trainerUsername, "trainerUsername");
        requireText(trainerFirstName, "trainerFirstName");
        requireText(trainerLastName, "trainerLastName");

        if (eventType == EventType.TRAINER_STATUS_CHANGED) {
            if (!sequence.equals(profileRevision) || trainingId != null
                    || trainingDate != null || trainingDuration != null) {
                throw new IllegalArgumentException("Profile events require the sequence as revision and no class fields");
            }
        } else if (trainingId == null || trainingId <= 0 || trainingDate == null
                || trainingDate.getYear() < 1 || trainingDate.getYear() > 9999
                || trainingDuration == null || trainingDuration <= 0 || profileRevision != null) {
            throw new IllegalArgumentException("Training events require a valid class ID, date and positive duration");
        }
    }

    public String fingerprint() {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            Object[] fields = {eventType, sequence, transactionId, trainerUsername, trainerFirstName,
                    trainerLastName, trainerStatus, trainingId, trainingDate, trainingDuration, profileRevision};
            for (Object value : fields) {
                String field = Objects.toString(value, "");
                hash.update((field.length() + ":" + field).getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }
}
