package com.epam.gymreports.repository;

import com.epam.gymreports.domain.TrainerStatus;
import com.epam.gymreports.domain.TrainingDurationSummary;
import com.epam.gymreports.exception.WorkloadEventConflictException;
import com.epam.gymreports.messaging.EventType;
import com.epam.gymreports.messaging.ReportsRebuild;
import com.epam.gymreports.messaging.TrainerWorkloadEvent;
import com.epam.gymreports.service.TrainingDurationSummaryService;
import com.epam.gymreports.service.ReportsProjectionStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.data.mongo.DataMongoTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

@DataMongoTest(properties = {"spring.data.mongodb.auto-index-creation=true", "gym.integrations.mongodb.enabled=true"})
@Import(ReportsProjectionStore.class)
@ActiveProfiles("integration-test")
@Testcontainers
class TrainingDurationSummaryRepositoryIntegrationTest {

    private static final String USERNAME = "sara.morales";
    private static final LocalDate OCTOBER = LocalDate.of(2026, 10, 20);

    @Container
    static final MongoDBContainer MONGODB =
            new MongoDBContainer("mongo:8.0");

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.mongodb.uri", MONGODB::getReplicaSetUrl);
    }

    @Autowired
    private TrainingDurationSummaryRepository repository;

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private ReportsProjectionStore projection;

    @BeforeEach
    void cleanDatabase() {
        repository.deleteAll();
        mongo.getCollection("reports_projection_identities").deleteMany(new Document());
        mongo.getCollection("reports_projection").deleteMany(new Document("_id", new Document("$ne", "current")));
        mongo.getCollection("reports_projection").replaceOne(new Document("_id", "current"),
                new Document("_id", "current").append("cutoff", -1L).append("latestSequence", -1L)
                        .append("indexed", false));
    }

    @Test
    void abortsAnInterruptedSnapshotAndReadersOnlySeeTheCommittedProjection() throws Exception {
        var json = new ObjectMapper().findAndRegisterModules();
        var reader = new TrainingDurationSummaryService(repository, projection, json);
        reader.process(training(1, 1, 60));
        reader.process(new TrainerWorkloadEvent(UUID.randomUUID(), EventType.TRAINING_ADDED, 2L, UUID.randomUUID(),
                "luz.castro", "Luz", "Castro", TrainerStatus.ACTIVE, 2L, OCTOBER, 30, null));
        var snapshot = new ReportsRebuild(UUID.randomUUID(), 2L,
                new ReportsRebuild.Snapshot(List.of(
                        new ReportsRebuild.SnapshotTrainer(USERNAME,
                                new ReportsRebuild.Profile("Sara", "Morales", false, 2L)),
                        new ReportsRebuild.SnapshotTrainer("luz.castro",
                                new ReportsRebuild.Profile("Luz", "Castro", true, 2L))),
                        List.of(new ReportsRebuild.SnapshotTraining(1L, USERNAME, OCTOBER, 45),
                                new ReportsRebuild.SnapshotTraining(2L, "luz.castro", OCTOBER, 15))));
        var interruptedRepository = mock(TrainingDurationSummaryRepository.class, delegatesTo(repository));
        var staged = new CountDownLatch(1);
        var inspected = new CountDownLatch(1);
        doAnswer(invocation -> {
            repository.saveAll(invocation.getArgument(0));
            staged.countDown();
            assertTrue(inspected.await(10, TimeUnit.SECONDS));
            throw new IllegalStateException("Simulated failure after writing the projection");
        }).when(interruptedRepository).saveAll(any());
        var writer = new TrainingDurationSummaryService(interruptedRepository, new ReportsProjectionStore(mongo), json);
        try (var workers = Executors.newSingleThreadExecutor()) {
            var attempt = workers.submit(() -> writer.rebuild(snapshot));
            try {
                assertTrue(staged.await(10, TimeUnit.SECONDS));
                assertEquals(60, reader.report(USERNAME, 2026, 10).periods().getFirst().trainingDuration());
                assertEquals(30, reader.report("luz.castro", 2026, 10).periods().getFirst().trainingDuration());
            } finally {
                inspected.countDown();
            }
            assertThat(assertThrows(ExecutionException.class, () -> attempt.get(10, TimeUnit.SECONDS)).getCause())
                    .hasMessage("Simulated failure after writing the projection");
        }
        assertEquals(60, reader.report(USERNAME, 2026, 10).periods().getFirst().trainingDuration());
        assertEquals(30, reader.report("luz.castro", 2026, 10).periods().getFirst().trainingDuration());
        var retry = reader.rebuild(snapshot);
        var state = mongo.getCollection("reports_projection").find(new Document("_id", "current")).first();
        assertThat(state).containsEntry("rebuildId", retry.rebuildId().toString()).containsEntry("cutoff", 2L);
        assertEquals(45, reader.report(USERNAME, 2026, 10).periods().getFirst().trainingDuration());
        assertEquals(15, reader.report("luz.castro", 2026, 10).periods().getFirst().trainingDuration());
    }

    @Test
    void storesAndReadsNestedMonthlySummary() {
        var service = new TrainingDurationSummaryService(repository, projection, new ObjectMapper());
        service.process(training(1, 1, 60));
        var first = rawSummary(USERNAME);
        assertThat(first.get("trainerStatus")).isEqualTo(true);

        service.process(new TrainerWorkloadEvent(UUID.randomUUID(), EventType.TRAINER_STATUS_CHANGED,
                2L, UUID.randomUUID(), USERNAME, "Sara", "Morales", TrainerStatus.INACTIVE, null, null, null, 2L));
        service.process(training(2, 3, 45));
        var updated = rawSummary(USERNAME);
        var year = updated.getList("years", Document.class).getFirst();
        var month = year.getList("months", Document.class).getFirst();

        assertThat(updated.get("_id")).isEqualTo(first.get("_id"));
        assertThat(updated.get("trainerStatus")).isEqualTo(false);
        assertThat(month.get("trainingDurationSummary")).isEqualTo(105L);
        assertThat(service.report(USERNAME, 2026, 10).periods().getFirst().trainingDuration()).isEqualTo(105);
    }

    @Test
    void createsTheUniqueUsernameAndNonUniqueCompoundNameIndexes() {
        repository.insert(new TrainingDurationSummary(
                "juan.perez", "Juan", "Perez", TrainerStatus.ACTIVE));
        repository.insert(new TrainingDurationSummary(
                "juan.perez2", "Juan", "Perez", TrainerStatus.INACTIVE));

        assertThrows(
                DuplicateKeyException.class,
                () -> repository.insert(new TrainingDurationSummary(
                        "juan.perez", "Juan Carlos", "Perez", TrainerStatus.INACTIVE)));

        assertTrue(repository.findByTrainerUsername("juan.perez").isPresent());
        assertTrue(repository.findByTrainerUsername("juan.perez2").isPresent());

        var indexes = collection().listIndexes().into(new ArrayList<>());
        assertThat(indexes).anySatisfy(index -> {
            assertThat(index.getString("name")).isEqualTo("uk_trainer_username");
            assertThat(index.get("key")).isEqualTo(new Document("trainerUsername", 1));
            assertThat(index.getBoolean("unique")).isTrue();
        }).anySatisfy(index -> {
            assertThat(index.getString("name")).isEqualTo("ix_trainer_name");
            var key = index.get("key", Document.class);
            assertThat(List.copyOf(key.keySet())).containsExactly("trainerFirstName", "trainerLastName");
            assertThat(key).isEqualTo(new Document("trainerFirstName", 1).append("trainerLastName", 1));
            assertThat(index.getBoolean("unique", false)).isFalse();
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesBothAdditionsFromConcurrentConsumers(boolean existingTrainer) throws Exception {
        if (existingTrainer) {
            repository.insert(new TrainingDurationSummary(USERNAME, "Sara", "Morales", TrainerStatus.ACTIVE));
        }
        var ready = new CountDownLatch(2);
        var firstReplica = new TrainingDurationSummaryService(repository, projection, new ObjectMapper());
        var secondReplica = new TrainingDurationSummaryService(repository, new ReportsProjectionStore(mongo),
                new ObjectMapper());
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> {
                ready.countDown();
                assertTrue(ready.await(10, TimeUnit.SECONDS));
                return firstReplica.process(training(1, 1, 60));
            });
            var second = workers.submit(() -> {
                ready.countDown();
                assertTrue(ready.await(10, TimeUnit.SECONDS));
                return secondReplica.process(training(2, 2, 45));
            });
            assertTrue(first.get(20, TimeUnit.SECONDS));
            assertTrue(second.get(20, TimeUnit.SECONDS));
        }

        assertEquals(1, repository.count());
        assertEquals(105, firstReplica.report(USERNAME, 2026, 10).periods().getFirst().trainingDuration());
    }

    @Test
    void allowsOnlyOneConcurrentOwnerForAClassOrAnOperation() throws Exception {
        var firstReplica = new TrainingDurationSummaryService(repository, projection, new ObjectMapper());
        var secondReplica = new TrainingDurationSummaryService(repository, new ReportsProjectionStore(mongo),
                new ObjectMapper());
        try (var workers = Executors.newFixedThreadPool(2)) {
            var classStart = new CountDownLatch(2);
            var firstClass = workers.submit(() -> claim(classStart, firstReplica, training(91, 1, 60)));
            var otherClass = workers.submit(() -> claim(classStart, secondReplica,
                    trainingForLuz(UUID.randomUUID(), 91, 2, 60)));
            assertThat(List.of(firstClass.get(20, TimeUnit.SECONDS), otherClass.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("accepted", "conflict");

            var operationStart = new CountDownLatch(2);
            var next = training(92, 3, 45);
            var firstOperation = workers.submit(() -> claim(operationStart, firstReplica, next));
            var otherOperation = workers.submit(() -> claim(operationStart, secondReplica,
                    trainingForLuz(next.eventId(), 93, 4, 45)));
            assertThat(List.of(firstOperation.get(20, TimeUnit.SECONDS), otherOperation.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("accepted", "conflict");
        }
        assertThat(repository.findAll().stream().flatMap(summary -> summary.getYears().stream())
                .flatMap(year -> year.getMonths().stream()).mapToLong(month -> month.getTrainingDurationSummary()).sum())
                .isEqualTo(105L);
    }

    private static String claim(CountDownLatch start, TrainingDurationSummaryService service, TrainerWorkloadEvent event)
            throws InterruptedException {
        start.countDown();
        assertTrue(start.await(10, TimeUnit.SECONDS));
        try {
            assertTrue(service.process(event));
            return "accepted";
        } catch (WorkloadEventConflictException expected) {
            return "conflict";
        }
    }

    private static TrainerWorkloadEvent trainingForLuz(UUID operation, long trainingId, long sequence, int minutes) {
        return new TrainerWorkloadEvent(operation, EventType.TRAINING_ADDED, sequence, UUID.randomUUID(),
                "luz.castro", "Luz", "Castro", TrainerStatus.ACTIVE, trainingId, OCTOBER, minutes, null);
    }

    @Test
    void readsExistingStringStatusAndInt32Totals() {
        var legacyId = UUID.randomUUID().toString();
        collection().insertOne(new Document("_id", new ObjectId()).append("version", 0L)
                .append("trainerUsername", USERNAME).append("trainerFirstName", "Sara")
                .append("trainerLastName", "Morales").append("trainerStatus", "INACTIVE")
                .append("years", List.of(new Document("year", 2026)
                        .append("months", List.of(new Document("month", 10).append("trainingDurationSummary", 60)))))
                .append("processedEventIds", List.of(legacyId)));

        var service = new TrainingDurationSummaryService(repository, projection, new ObjectMapper());
        var report = service.report(USERNAME, 2026, 10);
        assertEquals(TrainerStatus.INACTIVE, report.status());
        assertEquals(60, report.periods().getFirst().trainingDuration());

        var profile = new TrainerWorkloadEvent(UUID.randomUUID(), EventType.TRAINER_STATUS_CHANGED,
                2L, UUID.randomUUID(), USERNAME, "Sara", "Morales", TrainerStatus.ACTIVE, null, null, null, 2L);
        service.process(profile);
        var updated = rawSummary(USERNAME);
        assertThat(updated.get("trainerStatus")).isEqualTo(true);
        assertThat(updated.getList("processedEventIds", String.class)).containsExactly(legacyId);
        assertEquals(60, service.report(USERNAME, 2026, 10).periods().getFirst().trainingDuration());
    }

    private com.mongodb.client.MongoCollection<Document> collection() {
        return mongo.getCollection("trainings_duration_summary");
    }

    private Document rawSummary(String username) {
        return collection().find(new Document("trainerUsername", username)).first();
    }

    private static TrainerWorkloadEvent training(long trainingId, long sequence, int minutes) {
        return new TrainerWorkloadEvent(UUID.randomUUID(), EventType.TRAINING_ADDED, sequence, UUID.randomUUID(),
                USERNAME, "Sara", "Morales", TrainerStatus.ACTIVE, trainingId, OCTOBER, minutes, null);
    }
}
