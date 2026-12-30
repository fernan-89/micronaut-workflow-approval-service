package com.thinklab.infrastructure.adapter.out.persistence.repository;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import com.mongodb.reactivestreams.client.MongoCollection;
import com.thinklab.domain.exception.ApprovalRequestNotFoundException;
import com.thinklab.domain.exception.InvalidApprovalRequestStatusException;
import com.thinklab.domain.model.ApprovalRequest;
import com.thinklab.domain.model.ApprovalRequest.ApprovalAuditEntry;
import com.thinklab.domain.model.ApprovalRequest.ApprovalStatus;
import com.thinklab.domain.model.ApprovalRequest.Decision;
import com.thinklab.domain.repository.ApprovalRequestRepository;
import com.thinklab.infrastructure.adapter.out.persistence.entity.ApprovalRequestDocument;
import com.thinklab.infrastructure.adapter.out.persistence.entity.ApprovalRequestDocument.AuditEntryDocument;
import com.thinklab.infrastructure.adapter.out.persistence.entity.ApprovalRequestDocument.ApprovalRequestPersistenceMapper;
import com.thinklab.infrastructure.adapter.out.persistence.entity.ApprovalRequestDocument.DecisionDocument;
import com.thinklab.kit.data.ListOrder;
import com.thinklab.kit.data.MongoPages;
import com.thinklab.kit.data.ServiceDatabase;
import com.thinklab.kit.page.Page;
import com.thinklab.kit.page.PageRequest;
import jakarta.inject.Singleton;
import org.bson.conversions.Bson;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** MongoDB Reactive Repository Adapter for the ApprovalRequest aggregate, raw reactive-streams driver. */
@Singleton
public class ApprovalRequestMongoRepositoryAdapter implements ApprovalRequestRepository {

    static final String COLLECTION_NAME = "approval_requests";
    static final ListOrder<ApprovalRequestDocument> NEWEST_FIRST = ListOrder.descending("createdAt", ApprovalRequestDocument::getCreatedAt, ApprovalRequestDocument::getId);
    static final ListOrder<ApprovalRequestDocument> OLDEST_FIRST = ListOrder.ascending("createdAt", ApprovalRequestDocument::getCreatedAt, ApprovalRequestDocument::getId);
    private static final String FIELD_ID = "_id";
    private static final String FIELD_UPDATED_AT = "updatedAt";
    private static final String FIELD_AUDIT_TRAIL = "auditTrail";

    private final ServiceDatabase database;

    public ApprovalRequestMongoRepositoryAdapter(ServiceDatabase database) {
        this.database = database;
    }

    private MongoCollection<ApprovalRequestDocument> getCollection() {
        return database.collection(COLLECTION_NAME, ApprovalRequestDocument.class);
    }

    @Override
    public Mono<ApprovalRequest> create(ApprovalRequest request) {
        ApprovalRequestDocument document = ApprovalRequestPersistenceMapper.toDocument(request);
        return Mono.from(getCollection().insertOne(document)).map(result -> request);
    }

    @Override
    public Mono<ApprovalRequest> findById(UUID id, UUID organisationId) {
        return Mono.from(getCollection().find(Filters.and(Filters.eq(FIELD_ID, id), Filters.eq("organisationId", organisationId))).first())
                .map(ApprovalRequestPersistenceMapper::toDomain);
    }

    @Override
    public Mono<Page<ApprovalRequest>> findAllByOrganisationId(UUID organisationId, String subjectType, UUID subjectId, ApprovalStatus status, PageRequest part) {
        List<Bson> filters = new ArrayList<>();
        filters.add(Filters.eq("organisationId", organisationId));
        if (subjectType != null) {
            filters.add(Filters.eq("subjectType", subjectType));
        }
        if (subjectId != null) {
            filters.add(Filters.eq("subjectId", subjectId));
        }
        if (status != null) {
            filters.add(Filters.eq("status", status.name()));
        }

        return MongoPages.read(getCollection(), Filters.and(filters), NEWEST_FIRST, part, FIELD_AUDIT_TRAIL).map(page -> page.map(ApprovalRequestPersistenceMapper::toDomain));
    }

    @Override
    public Mono<Void> addDecision(ApprovalRequest updated, Decision decision, ApprovalAuditEntry auditEntry) {
        // Guarded write: it only applies while the request is still PENDING and has exactly the decisions it had when it was loaded, so
        // two votes that raced for the same state cannot both be applied (the second would otherwise overwrite the stage and status).
        Bson guard = Filters.and(Filters.eq(FIELD_ID, updated.getId()), Filters.eq("status", ApprovalStatus.PENDING.name()),
                Filters.size("decisions", updated.getDecisions().size() - 1));
        Bson update = Updates.combine(
                Updates.push("decisions", DecisionDocument.fromDomain(decision)),
                Updates.set("status", updated.getStatus().name()),
                Updates.set("currentStage", updated.getCurrentStage()),
                // The stage the request now waits on: what the approver inbox searches.
                Updates.set("requiredApprovals", updated.getRequiredApprovals()),
                Updates.set("eligibleApproverIds", updated.getEligibleApproverIds()),
                Updates.set(FIELD_UPDATED_AT, Instant.now()),
                Updates.push(FIELD_AUDIT_TRAIL, AuditEntryDocument.fromDomain(auditEntry))
        );
        return Mono.from(getCollection().updateOne(guard, update))
                .flatMap(result -> result.getMatchedCount() == 0
                        ? Mono.error(new InvalidApprovalRequestStatusException("ApprovalRequest was changed by someone else while this decision was being recorded; read it again and retry."))
                        : Mono.<Void>empty());
    }

    @Override
    public Mono<Page<ApprovalRequest>> findPendingFor(UUID organisationId, UUID approverId, PageRequest part) {
        Bson filter = Filters.and(Filters.eq("organisationId", organisationId), Filters.eq("status", ApprovalStatus.PENDING.name()),
                Filters.eq("eligibleApproverIds", approverId), Filters.ne("decisions.approverId", approverId));
        return MongoPages.read(getCollection(), filter, OLDEST_FIRST, part, FIELD_AUDIT_TRAIL).map(page -> page.map(ApprovalRequestPersistenceMapper::toDomain));
    }

    @Override
    public Mono<Void> updateStatus(UUID id, ApprovalStatus status, ApprovalAuditEntry auditEntry) {
        // Guarded write (platform race audit): only if the request still has the status the caller read, which is the fromStatus of the entry.
        // Without it a cancel validated against PENDING could overwrite the APPROVED that a decision recorded in between.
        Bson update = Updates.combine(
                Updates.set("status", status.name()),
                Updates.set(FIELD_UPDATED_AT, Instant.now()),
                Updates.push(FIELD_AUDIT_TRAIL, AuditEntryDocument.fromDomain(auditEntry))
        );
        Bson guard = Filters.and(Filters.eq(FIELD_ID, id), Filters.eq("status", auditEntry.fromStatus().name()));
        return Mono.from(getCollection().updateOne(guard, update))
                .flatMap(result -> {
                    if (result.getMatchedCount() > 0) {
                        return Mono.<Void>empty();
                    }
                    return Mono.from(getCollection().countDocuments(Filters.eq(FIELD_ID, id)))
                            .flatMap(count -> count == 0
                                    ? Mono.<Void>error(new ApprovalRequestNotFoundException(id))
                                    : Mono.<Void>error(new InvalidApprovalRequestStatusException(
                                            "ApprovalRequest was changed by someone else while this change was being recorded; read it again and retry.")));
                });
    }
}
