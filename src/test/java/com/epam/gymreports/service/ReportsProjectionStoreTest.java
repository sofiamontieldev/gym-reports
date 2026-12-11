package com.epam.gymreports.service;

import com.epam.gymreports.exception.WorkloadEventConflictException;
import com.mongodb.MongoException;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.transaction.support.TransactionOperations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReportsProjectionStoreTest {

    private final MongoTemplate mongo = mock(MongoTemplate.class);
    private final ReportsProjectionStore store = new ReportsProjectionStore(mongo, TransactionOperations.withoutTransaction());
    private final ReportsProjectionStore.Cut cut = new ReportsProjectionStore.Cut(9, 11, true);

    @Test
    void retriesTheWholeWriteOnAServerTransientTransactionError() {
        var conflict = new MongoException(112, "Write conflict");
        conflict.addLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL);
        when(mongo.findAndModify(any(Query.class), any(Update.class), eq(Document.class), eq(ReportsProjectionStore.CONTROL)))
                .thenThrow(new IllegalStateException(conflict))
                .thenReturn(new Document("cutoff", 9L).append("latestSequence", 11L).append("indexed", true));

        var storedCut = store.write(current -> current);
        assertThat(storedCut).isEqualTo(cut);
        assertThatThrownBy(() -> store.write(current -> { throw new IllegalArgumentException("invalid event"); }))
                .hasMessage("invalid event");
    }

    @Test
    void storesGlobalOwnersAndRejectsReusedIdentities() {
        var existing = new Document("value", "same");
        when(mongo.findById("9:operation:id", Document.class, ReportsProjectionStore.IDENTITIES))
                .thenReturn(null, existing);
        assertThat(store.operation(cut, "id", "same")).isFalse();
        assertThat(store.operation(cut, "id", "same")).isTrue();
        assertThatThrownBy(() -> store.operation(cut, "id", "different")).isInstanceOf(WorkloadEventConflictException.class);
        verify(mongo).insert(new Document("_id", "9:operation:id").append("cutoff", 9L).append("value", "same"),
                ReportsProjectionStore.IDENTITIES);

        when(mongo.findById("9:training:10", Document.class, ReportsProjectionStore.IDENTITIES))
                .thenReturn(null, new Document("value", "sara.morales"));
        store.training(cut, 10, "sara.morales");
        store.training(cut, 10, "sara.morales");
        assertThatThrownBy(() -> store.training(cut, 10, "luz.castro")).isInstanceOf(WorkloadEventConflictException.class);
        verify(mongo).insert(new Document("_id", "9:training:10").append("cutoff", 9L).append("value", "sara.morales"),
                ReportsProjectionStore.IDENTITIES);
    }

    @Test
    void storesReceiptsAndPrunesOnlyIdentitiesFromThePreviousCut() {
        store.advance(12);
        store.completeRebuild("id", cut, 13, "fingerprint");
        var receipt = new Document("_id", "rebuild:id").append("cutoff", 13L).append("fingerprint", "fingerprint");
        verify(mongo).insert(receipt, ReportsProjectionStore.CONTROL);
        verify(mongo).remove(Query.query(org.springframework.data.mongodb.core.query.Criteria.where("cutoff").is(9L)),
                ReportsProjectionStore.IDENTITIES);
        when(mongo.findById("rebuild:id", Document.class, ReportsProjectionStore.CONTROL)).thenReturn(receipt);
        assertThat(store.receipt("id")).isEqualTo(receipt);
    }
}
