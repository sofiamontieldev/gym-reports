package com.epam.gymreports.service;

import com.epam.gymreports.domain.TrainingDurationSummary;
import com.epam.gymreports.exception.WorkloadEventConflictException;
import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import jakarta.annotation.PostConstruct;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;

@Component
@ConditionalOnProperty(name = "gym.integrations.mongodb.enabled", havingValue = "true")
public class ReportsProjectionStore {

    static final String CONTROL = "reports_projection";
    static final String IDENTITIES = "reports_projection_identities";
    private static final Query STATE = Query.query(Criteria.where("_id").is("current"));
    private static final long RETRY_WINDOW = Duration.ofSeconds(30).toNanos();

    private final MongoTemplate mongo;
    private final TransactionOperations transactions;

    @Autowired
    public ReportsProjectionStore(MongoTemplate mongo) {
        this(mongo, new TransactionTemplate(new MongoTransactionManager(mongo.getMongoDatabaseFactory(),
                TransactionOptions.builder().readConcern(ReadConcern.SNAPSHOT)
                        .writeConcern(WriteConcern.MAJORITY).build())));
    }

    ReportsProjectionStore(MongoTemplate mongo, TransactionOperations transactions) {
        this.mongo = mongo;
        this.transactions = transactions;
    }

    @PostConstruct
    void initialize() {
        // The state is created before any listener starts. Replicas can start against the same database.
        for (String collection : new String[] {CONTROL, IDENTITIES, mongo.getCollectionName(TrainingDurationSummary.class)}) {
            mongo.execute(db -> {
                try {
                    db.createCollection(collection);
                } catch (MongoException exception) {
                    if (exception.getCode() != 48) { // NamespaceExists
                        throw exception;
                    }
                }
                return null;
            });
        }
        try {
            mongo.upsert(STATE, new Update().setOnInsert("cutoff", -1L).setOnInsert("latestSequence", -1L)
                    .setOnInsert("indexed", false), CONTROL);
        } catch (DuplicateKeyException ignored) {
            // A replica completed the same upsert.
        }
    }

    <T> T write(Function<Cut, T> work) {
        long started = System.nanoTime();
        for (int delay = 5; ; delay = Math.min(delay * 2, 125)) {
            try {
                return transactions.execute(status -> {
                    var state = Objects.requireNonNull(mongo.findAndModify(STATE, new Update().inc("fence", 1L),
                            Document.class, CONTROL), "Reports projection state is missing");
                    return work.apply(new Cut(state.getLong("cutoff"), state.getLong("latestSequence"),
                            state.getBoolean("indexed", false)));
                });
            } catch (RuntimeException exception) {
                if (!transientConflict(exception) || System.nanoTime() - started >= RETRY_WINDOW) {
                    throw exception;
                }
                // Give the winning transaction time to commit before taking a new snapshot.
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextLong(delay, delay * 2L));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw exception;
                }
            }
        }
    }

    private static boolean transientConflict(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof MongoException mongoException
                    && mongoException.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)) {
                return true;
            }
        }
        return false;
    }

    boolean operation(Cut cut, String id, String fingerprint) {
        String key = cut.cutoff() + ":operation:" + id;
        var existing = mongo.findById(key, Document.class, IDENTITIES);
        if (existing == null) {
            insertIdentity(cut.cutoff(), key, fingerprint);
        } else if (!existing.getString("value").equals(fingerprint)) {
            throw new WorkloadEventConflictException("Operation ID already used for a different event");
        }
        return existing != null;
    }

    void training(Cut cut, long trainingId, String trainerUsername) {
        String key = cut.cutoff() + ":training:" + trainingId;
        var existing = mongo.findById(key, Document.class, IDENTITIES);
        if (existing == null) {
            insertIdentity(cut.cutoff(), key, trainerUsername);
        } else if (!existing.getString("value").equals(trainerUsername)) {
            throw new WorkloadEventConflictException("Training ID already belongs to a different trainer");
        }
    }

    private void insertIdentity(long cutoff, String key, String value) {
        mongo.insert(new Document("_id", key).append("cutoff", cutoff).append("value", value), IDENTITIES);
    }

    void advance(long sequence) {
        mongo.updateFirst(STATE, new Update().max("latestSequence", sequence)
                .set("indexed", true), CONTROL);
    }

    Document receipt(String rebuildId) {
        return mongo.findById("rebuild:" + rebuildId, Document.class, CONTROL);
    }

    void completeRebuild(String rebuildId, Cut previous, long cutoff, String fingerprint) {
        mongo.insert(new Document("_id", "rebuild:" + rebuildId).append("cutoff", cutoff)
                .append("fingerprint", fingerprint), CONTROL);
        mongo.updateFirst(STATE, new Update().set("rebuildId", rebuildId).set("cutoff", cutoff)
                .set("latestSequence", cutoff).set("indexed", true), CONTROL);
        mongo.remove(Query.query(Criteria.where("cutoff").is(previous.cutoff())), IDENTITIES);
    }

    record Cut(long cutoff, long latestSequence, boolean indexed) {
    }
}
