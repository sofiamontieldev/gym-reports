package com.epam.gymreports.domain;

public class MonthSummary {

    private int month;
    private long trainingDurationSummary;

    protected MonthSummary() {
    }

    public MonthSummary(int month) {
        if (month < 1 || month > 12) {
            throw new IllegalArgumentException("month must be between 1 and 12");
        }
        this.month = month;
    }

    void adjustDuration(int change) {
        long total = Math.addExact(trainingDurationSummary, change);
        if (total < 0) {
            throw new IllegalStateException("Monthly total cannot be negative");
        }
        trainingDurationSummary = total;
    }

    public int getMonth() {
        return month;
    }

    public long getTrainingDurationSummary() {
        return trainingDurationSummary;
    }
}
