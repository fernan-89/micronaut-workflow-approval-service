package com.thinklab.infrastructure.adapter.out.persistence.repository;

import com.mongodb.client.model.IndexModel;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.thinklab.kit.data.DeclaredIndexes;
import jakarta.inject.Singleton;

import java.util.List;

/**
 * The indexes of the collection, which the kit creates at startup (kit ADR-012). What an approval is about, and the inbox: the pending ones
 * whose current stage lists the approver.
 */
@Singleton
public class ApprovalRequestIndexes implements DeclaredIndexes {

    @Override
    public String collection() {
        return ApprovalRequestMongoRepositoryAdapter.COLLECTION_NAME;
    }

    @Override
    public List<IndexModel> indexes() {
        return List.of(
                new IndexModel(Indexes.ascending("organisationId", "subjectType", "subjectId"),
                        new IndexOptions().name("organisationId_1_subjectType_1_subjectId_1")),
                new IndexModel(Indexes.ascending("organisationId", "status", "eligibleApproverIds"),
                        new IndexOptions().name("organisationId_1_status_1_eligibleApproverIds_1")),
                ApprovalRequestMongoRepositoryAdapter.NEWEST_FIRST.index("organisationId"));
    }
}
