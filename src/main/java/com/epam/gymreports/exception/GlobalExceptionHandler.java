package com.epam.gymreports.exception;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.net.URI;
import java.util.List;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ProblemDetail> badRequest(
            Exception exception,
            HttpServletRequest request) {

        return problem(
                HttpStatus.BAD_REQUEST,
                exception.getMessage(),
                request);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    ResponseEntity<ProblemDetail> invalidParameters(HandlerMethodValidationException exception,
            HttpServletRequest request) {
        if (exception.isForReturnValue()) {
            return problem(HttpStatus.INTERNAL_SERVER_ERROR, "The report could not be generated.", request);
        }

        var errors = exception.getParameterValidationResults().stream()
                .flatMap(parameter -> parameter.getResolvableErrors().stream().map(error -> {
                    String[] codes = error.getCodes();
                    String code = codes == null || codes.length == 0 ? "Invalid" : codes[codes.length - 1];
                    String message = error.getDefaultMessage();
                    return new ValidationIssue(parameter.getMethodParameter().getParameterName(), code,
                            message != null ? message : "Check the value of this field.");
                }))
                .toList();
        String detail = errors.size() == 1 ? errors.getFirst().detail() : "Check the request parameters and try again.";
        return validation(detail, errors, request);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ProblemDetail> invalidParameterType(MethodArgumentTypeMismatchException exception,
            HttpServletRequest request) {
        String detail = "Check the format of the request parameter.";
        return validation(detail, List.of(new ValidationIssue(exception.getName(), "TypeMismatch", detail)), request);
    }

    @ExceptionHandler(ReportYearRequiredException.class)
    ResponseEntity<ProblemDetail> yearRequired(ReportYearRequiredException exception, HttpServletRequest request) {
        return validation(exception.getMessage(),
                List.of(new ValidationIssue("year", "RequiredWithMonth", exception.getMessage())), request);
    }

    @ExceptionHandler(ReportNotFoundException.class)
    ResponseEntity<ProblemDetail> notFound(
            ReportNotFoundException exception,
            HttpServletRequest request) {

        return problem(
                HttpStatus.NOT_FOUND,
                exception.getMessage(),
                request);
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ProblemDetail> databaseUnavailable(
            DataAccessException exception,
            HttpServletRequest request) {

        return problem(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Report data is temporarily unavailable. Try again shortly.",
                request);
    }

    private static ResponseEntity<ProblemDetail> validation(String detail, List<ValidationIssue> errors,
            HttpServletRequest request) {
        var response = problem(HttpStatus.BAD_REQUEST, detail, request);
        if (!errors.isEmpty()) {
            response.getBody().setProperty("errors", errors.stream().map(ValidationIssue::toError).toList());
        }
        return response;
    }

    private record ValidationIssue(String field, String code, String detail) {
        ValidationError toError() {
            String requirement = switch (code) {
                case "Min" -> "is below the allowed minimum.";
                case "Max" -> "exceeds the allowed maximum.";
                case "TypeMismatch" -> "could not be converted to its declared type.";
                case "RequiredWithMonth" -> "is required when month is present.";
                default -> "failed validation.";
            };
            return new ValidationError(field, code, (field != null ? field : "Request field") + " " + requirement);
        }
    }

    private record ValidationError(String field, String code, String message) {
    }

    private static ResponseEntity<ProblemDetail> problem(
            HttpStatus status,
            String detail,
            HttpServletRequest request) {

        ProblemDetail problem =
                ProblemDetail.forStatusAndDetail(status, detail);

        problem.setTitle(status.getReasonPhrase());
        problem.setInstance(URI.create(request.getRequestURI()));

        return ResponseEntity.status(status).body(problem);
    }
}
