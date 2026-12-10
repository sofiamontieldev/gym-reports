
package com.epam.gymreports.exception;

public class ReportYearRequiredException extends IllegalArgumentException {

    public ReportYearRequiredException() {
        super("Provide a year when filtering by month.");
    }
}
