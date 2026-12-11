package com.epam.gymreports.exception;

public class WorkloadEventConflictException extends IllegalArgumentException {

    public WorkloadEventConflictException(String message) {
        super(message);
    }
}
