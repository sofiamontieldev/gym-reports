package com.epam.gymreports.bdd.component;

import com.epam.gymreports.domain.TrainerStatus;
import com.epam.gymreports.messaging.EventType;
import com.epam.gymreports.messaging.TrainerWorkloadEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.cucumber.java.Before;
import io.cucumber.java.Scenario;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import jakarta.jms.JMSException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.testcontainers.containers.GenericContainer;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import static com.epam.gymreports.messaging.EventType.TRAINER_STATUS_CHANGED;
import static com.epam.gymreports.messaging.EventType.TRAINING_ADDED;
import static com.epam.gymreports.messaging.EventType.TRAINING_CANCELLED;
import static org.assertj.core.api.Assertions.assertThat;

public class MonthlyWorkloadSteps {

    private static final AtomicLong NEXT_SEQUENCE = new AtomicLong();

    private final ReportsJmsClient reports;

    private String username;
    private String firstName;
    private String lastName;
    private YearMonth period;
    private TrainerWorkloadEvent latestBooking;
    private JsonNode initialProjection;
    private JsonNode queryReply;
    private String rejectedMessageId;
    private UUID rejectedOperationId;
    private Scenario scenario;

    public MonthlyWorkloadSteps(
            @Qualifier("reportsComponentBroker") GenericContainer<?> broker, ObjectMapper json) {
        this.reports = new ReportsJmsClient(broker, json);
    }

    @Before
    public void rememberScenario(Scenario scenario) {
        this.scenario = scenario;
    }

    @Given("a trainer named {word} {word} with a {int}-minute session in {int}-{int}")
    public void recordFirstSession(String firstName, String lastName, int minutes, int year, int month)
            throws JsonProcessingException, JMSException, InterruptedException {
        identifyTrainer(firstName, lastName, year, month);
        latestBooking = newBooking(minutes);
        reports.publish(latestBooking);
        initialProjection = awaitMonthlyTotal(minutes);
    }

    @Given("another {int}-minute session has already been recorded in the same month")
    public void recordExistingSession(int minutes)
            throws JsonProcessingException, JMSException, InterruptedException {
        int initialMinutes = initialProjection.path("periods").path(0).path("trainingDuration").intValue();
        recordAnotherSession(minutes);
        awaitMonthlyTotal(initialMinutes + minutes);
    }

    @Given("a trainer named {word} {word} whose {int}-minute session in {int}-{int} was cancelled before booking")
    public void recordEarlyCancellation(String firstName, String lastName, int minutes, int year, int month)
            throws JsonProcessingException, JMSException, InterruptedException {
        identifyTrainer(firstName, lastName, year, month);
        latestBooking = newBooking(minutes);
        reports.publish(cancel(latestBooking));
        awaitProjection("an empty list of periods after the cancellation", MonthlyWorkloadSteps::hasNoPeriods);
    }

    @Given("a trainer identifier with no workload report")
    public void assignNewUsername() {
        username = "trainer." + UUID.randomUUID();
    }

    @When("another {int}-minute session is recorded in the same month")
    public void recordAnotherSession(int minutes) throws JsonProcessingException {
        latestBooking = newBooking(minutes);
        reports.publish(latestBooking);
    }

    @When("the most recently booked session is cancelled")
    public void cancelSession() throws JsonProcessingException {
        reports.publish(cancel(latestBooking));
    }

    @When("the booking arrives after its cancellation")
    public void deliverLateBooking() throws JsonProcessingException, JMSException, InterruptedException {
        deliverBookingAndAwaitProcessing();
    }

    @When("the same booking is delivered again")
    public void redeliverBooking() throws JsonProcessingException, JMSException, InterruptedException {
        deliverBookingAndAwaitProcessing();
    }

    @When("the trainer is marked {word}")
    public void changeTrainerStatus(String status) throws JsonProcessingException {
        reports.publish(profileChange(TrainerStatus.valueOf(status)));
    }

    @When("the workload is requested for {int}-{int}")
    public void queryMonth(int year, int month) throws JsonProcessingException, JMSException {
        queryReply = reports.query(username, year, month);
    }

    @When("the workload is requested for month {int} without a year")
    public void queryMonthWithoutYear(int month) throws JsonProcessingException, JMSException {
        queryReply = reports.query(username, null, month);
    }

    @When("the workload is requested for the unknown trainer")
    public void queryUnknownTrainer() throws JsonProcessingException, JMSException {
        queryReply = reports.query(username, null, null);
    }

    @When("Reports receives a booking with malformed JSON")
    public void publishMalformedBooking() {
        var event = newBooking(45);
        rememberRejection(event, reports.publish(event, "{"));
    }

    @When("Reports receives a booking without a duration")
    public void publishBookingWithoutDuration() throws JsonProcessingException {
        var event = newBooking(null);
        rememberRejection(event, reports.publish(event));
    }

    @When("Reports receives a booking reusing an operation identity with a different duration")
    public void publishConflictingBooking() throws JsonProcessingException {
        var booking = latestBooking;
        var event = new TrainerWorkloadEvent(booking.eventId(), booking.eventType(), booking.sequence(),
                booking.transactionId(), username, firstName, lastName, booking.trainerStatus(),
                booking.trainingId(), booking.trainingDate(), booking.trainingDuration() + 1, null);
        rememberRejection(event, reports.publish(event));
    }

    @Then("the trainer's monthly workload shows {int} minutes and {bigdecimal} hours")
    public void verifyMonthlyWorkload(int minutes, BigDecimal hours)
            throws JsonProcessingException, JMSException, InterruptedException {
        assertMonthlyTotal(awaitMonthlyTotal(minutes), minutes, hours);
    }

    @Then("the trainer is {word} and the monthly workload still shows {int} minutes and {bigdecimal} hours")
    public void verifyStatusAndMonthlyWorkload(String status, int minutes, BigDecimal hours)
            throws JsonProcessingException, JMSException, InterruptedException {
        assertMonthlyTotal(awaitTrainerStatus(TrainerStatus.valueOf(status)), minutes, hours);
    }

    @Then("the reply contains no periods for the known trainer")
    public void verifyEmptyMonth() {
        assertEmptyPeriods(requireReport(queryReply));
    }

    @Then("the late booking leaves the monthly report empty")
    public void verifyLateBookingDidNotCount() throws JsonProcessingException, JMSException {
        assertEmptyPeriods(requireReport(reports.query(username, period.getYear(), period.getMonthValue())));
    }

    @Then("the query is rejected with status {int}")
    public void verifyQueryError(int status) {
        assertThat(queryReply.path("status").asInt()).as("Query reply: %s", queryReply).isEqualTo(status);
        assertThat(queryReply.path("body").isNull()).as("An error reply has a null body").isTrue();
    }

    @Then("the delivery appears in the dead-letter queue with reason {string}")
    public void verifyDeadLetter(String reason) throws JMSException {
        var rejected = reports.awaitDeadLetter(rejectedMessageId, reason);
        String observedReason = rejected.getStringProperty("failureReason");
        assertThat(observedReason).as("Dead-letter reason for %s", rejectedMessageId).isEqualTo(reason);
        assertThat(rejected.getStringProperty("originalQueue")).isEqualTo("trainer.workload");
        assertThat(rejected.getStringProperty("operationId")).isEqualTo(rejectedOperationId.toString());
        scenario.log("Observed dead-letter reason " + observedReason + ".");
    }

    @Then("a new workload query shows the original projection unchanged")
    public void verifyProjectionUnchanged() throws JsonProcessingException, JMSException {
        JsonNode observed = requireReport(reports.query(username, period.getYear(), period.getMonthValue()));
        assertThat(observed).as("Monthly projection after the dead-letter delivery").isEqualTo(initialProjection);
        JsonNode monthly = observed.path("periods").path(0);
        scenario.log("The query returned 200 with the original total of %d minutes and %s hours."
                .formatted(monthly.path("trainingDuration").longValue(), monthly.path("trainingHours").asText()));
    }

    private void identifyTrainer(String firstName, String lastName, int year, int month) {
        assignNewUsername();
        this.firstName = firstName;
        this.lastName = lastName;
        period = YearMonth.of(year, month);
    }

    private void deliverBookingAndAwaitProcessing()
            throws JsonProcessingException, JMSException, InterruptedException {
        // One producer and one consumer keep the profile change behind the booking on the same queue.
        String messageId = reports.publishFollowedBy(latestBooking, profileChange(TrainerStatus.INACTIVE));
        awaitTrainerStatus(TrainerStatus.INACTIVE);
        reports.assertNoDeadLetter(messageId);
    }

    private TrainerWorkloadEvent newBooking(Integer minutes) {
        long sequence = NEXT_SEQUENCE.incrementAndGet();
        return event(TRAINING_ADDED, sequence, TrainerStatus.ACTIVE, sequence, minutes);
    }

    private TrainerWorkloadEvent cancel(TrainerWorkloadEvent booking) {
        return event(TRAINING_CANCELLED, NEXT_SEQUENCE.incrementAndGet(), TrainerStatus.ACTIVE,
                booking.trainingId(), booking.trainingDuration());
    }

    private TrainerWorkloadEvent profileChange(TrainerStatus status) {
        return event(TRAINER_STATUS_CHANGED, NEXT_SEQUENCE.incrementAndGet(), status, null, null);
    }

    private TrainerWorkloadEvent event(EventType type, long sequence, TrainerStatus status, Long trainingId,
                                       Integer minutes) {
        return new TrainerWorkloadEvent(UUID.randomUUID(), type, sequence, UUID.randomUUID(),
                username, firstName, lastName, status, trainingId, trainingId == null ? null : period.atDay(15),
                minutes, type == TRAINER_STATUS_CHANGED ? sequence : null);
    }

    private void rememberRejection(TrainerWorkloadEvent event, String messageId) {
        rejectedOperationId = event.eventId();
        rejectedMessageId = messageId;
    }

    private JsonNode awaitMonthlyTotal(int minutes)
            throws JsonProcessingException, JMSException, InterruptedException {
        return awaitProjection("a period with %d minutes".formatted(minutes),
                body -> body.path("periods").path(0).path("trainingDuration").asLong(-1) == minutes);
    }

    private JsonNode awaitTrainerStatus(TrainerStatus status)
            throws JsonProcessingException, JMSException, InterruptedException {
        return awaitProjection("trainer status " + status, body -> status.name().equals(body.path("status").asText()));
    }

    private JsonNode awaitProjection(String expected, Predicate<JsonNode> matches)
            throws JsonProcessingException, JMSException, InterruptedException {
        return requireReport(reports.awaitReply(username, period.getYear(), period.getMonthValue(), expected,
                reply -> reply.path("status").asInt() == 200 && matches.test(reply.path("body"))));
    }

    private JsonNode requireReport(JsonNode reply) {
        assertThat(reply.path("status").asInt()).as("Successful workload reply: %s", reply).isEqualTo(200);
        JsonNode report = reply.path("body");
        assertThat(report.path("trainerUsername").asText()).isEqualTo(username);
        return report;
    }

    private void assertMonthlyTotal(JsonNode report, int minutes, BigDecimal hours) {
        JsonNode periods = report.path("periods");
        assertThat(periods.size()).as("Number of months in the report").isEqualTo(1);
        JsonNode monthly = periods.path(0);
        assertThat(monthly.path("year").asInt()).isEqualTo(period.getYear());
        assertThat(monthly.path("month").asInt()).isEqualTo(period.getMonthValue());
        assertThat(monthly.path("trainingDuration").isIntegralNumber()).as("Minutes are an integer").isTrue();
        assertThat(monthly.path("trainingDuration").longValue()).isEqualTo(minutes);
        assertThat(monthly.path("trainingHours").isNumber()).as("Hours are numeric").isTrue();
        assertThat(monthly.path("trainingHours").decimalValue()).isEqualByComparingTo(hours);
    }

    private static boolean hasNoPeriods(JsonNode report) {
        JsonNode periods = report.path("periods");
        return periods.isArray() && periods.isEmpty();
    }

    private static void assertEmptyPeriods(JsonNode report) {
        assertThat(report.path("periods").isArray()).as("Workload periods are an array").isTrue();
        assertThat(report.path("periods").size()).as("Number of periods in the report").isZero();
    }
}
