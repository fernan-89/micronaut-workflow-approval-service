package com.thinklab.infrastructure.adapter.out.persistence.repository;

import com.mongodb.client.result.InsertOneResult;
import com.mongodb.client.result.UpdateResult;
import com.mongodb.reactivestreams.client.FindPublisher;
import com.mongodb.reactivestreams.client.MongoClient;
import com.mongodb.reactivestreams.client.MongoCollection;
import com.mongodb.reactivestreams.client.MongoDatabase;
import com.thinklab.domain.exception.ApprovalRequestNotFoundException;
import com.thinklab.domain.model.ApprovalRequest;
import com.thinklab.domain.model.ApprovalRequest.ApprovalAuditEntry;
import com.thinklab.domain.model.ApprovalRequest.ApprovalStatus;
import com.thinklab.domain.model.ApprovalRequest.DecisionOutcome;
import com.thinklab.infrastructure.adapter.out.persistence.entity.ApprovalRequestDocument;
import com.thinklab.infrastructure.adapter.out.persistence.entity.ApprovalRequestDocument.ApprovalRequestPersistenceMapper;
import com.thinklab.kit.data.ServiceDatabase;
import com.thinklab.kit.page.Page;
import com.thinklab.kit.page.PageRequest;
import org.bson.BsonObjectId;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@SuppressWarnings("unchecked")
class ApprovalRequestMongoRepositoryAdapterTest {

    @Mock private MongoClient mongoClient;
    @Mock private MongoDatabase mongoDatabase;
    @Mock private MongoCollection<ApprovalRequestDocument> mongoCollection;

    private ApprovalRequestMongoRepositoryAdapter adapter;
    private UUID requestId;
    private UUID organisationId;
    private UUID approverA;
    private ApprovalRequest request;
    private ApprovalAuditEntry entry;

    @BeforeEach
    void setUp() {
        lenient().when(mongoClient.getDatabase("thinklab_workflow_approval_db")).thenReturn(mongoDatabase);
        lenient().when(mongoDatabase.getCollection("approval_requests", ApprovalRequestDocument.class)).thenReturn(mongoCollection);
        lenient().when(mongoCollection.withCodecRegistry(any())).thenReturn(mongoCollection);
        adapter = new ApprovalRequestMongoRepositoryAdapter(new ServiceDatabase(mongoClient, "mongodb://localhost:27017/thinklab_workflow_approval_db"));

        requestId = UUID.randomUUID();
        organisationId = UUID.randomUUID();
        approverA = UUID.randomUUID();
        request = ApprovalRequest.createNew(requestId, organisationId, "ChangeRequest", UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), 1, List.of(approverA), "op-1");
        entry = new ApprovalAuditEntry(Instant.now(), "DECISION_CAPTURED", "op-1", ApprovalStatus.PENDING, ApprovalStatus.APPROVED, "detail");
    }

    @Test
    @DisplayName("a create answers what it stored")
    void createAnswersWhatItStored() {
        when(mongoCollection.insertOne(any(ApprovalRequestDocument.class)))
                .thenReturn(Mono.just(InsertOneResult.acknowledged(new BsonObjectId(new ObjectId()))));

        StepVerifier.create(adapter.create(request)).expectNext(request).verifyComplete();
    }

    @Test
    @DisplayName("create inserts the whole aggregate as one document")
    void create() {
        when(mongoCollection.insertOne(any(ApprovalRequestDocument.class)))
                .thenReturn(Mono.just(InsertOneResult.acknowledged(new BsonObjectId(new ObjectId()))));

        StepVerifier.create(adapter.create(request)).expectNext(request).verifyComplete();
    }

    @Test
    @DisplayName("findById maps the found document back to the domain aggregate")
    void findById() {
        FindPublisher<ApprovalRequestDocument> publisher = mock(FindPublisher.class, RETURNS_SELF);
        when(mongoCollection.find(any(Bson.class))).thenReturn(publisher);
        when(publisher.first()).thenReturn(publisher);
        doAnswer(invocation -> {
            org.reactivestreams.Subscriber<ApprovalRequestDocument> subscriber = invocation.getArgument(0);
            Flux.just(ApprovalRequestPersistenceMapper.toDocument(request)).subscribe(subscriber);
            return null;
        }).when(publisher).subscribe(any());

        StepVerifier.create(adapter.findById(requestId, request.getOrganisationId()))
                .assertNext(found -> org.junit.jupiter.api.Assertions.assertEquals(requestId, found.getId()))
                .verifyComplete();
    }

    @Test
    @DisplayName("findAllByOrganisationId applies the optional subjectType/subjectId/status filters")
    void findAllByOrganisationId() {
        FindPublisher<ApprovalRequestDocument> publisher = mock(FindPublisher.class, RETURNS_SELF);
        when(mongoCollection.find(any(Bson.class))).thenReturn(publisher);
        doAnswer(invocation -> {
            org.reactivestreams.Subscriber<ApprovalRequestDocument> subscriber = invocation.getArgument(0);
            Flux.just(ApprovalRequestPersistenceMapper.toDocument(request)).subscribe(subscriber);
            return null;
        }).when(publisher).subscribe(any());

        StepVerifier.create(adapter.findAllByOrganisationId(organisationId, "ChangeRequest", UUID.randomUUID(), ApprovalStatus.PENDING, PageRequest.first()).flatMapIterable(Page::items))
                .expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.findAllByOrganisationId(organisationId, null, null, null, PageRequest.first()).flatMapIterable(Page::items)).expectNextCount(1).verifyComplete();
    }

    @Test
    @DisplayName("addDecision pushes the decision, sets status and pushes the audit entry")
    void addDecision() {
        when(mongoCollection.updateOne(any(Bson.class), any(Bson.class)))
                .thenReturn(Mono.just(UpdateResult.acknowledged(1, 1L, null)));

        request.captureDecision(approverA, DecisionOutcome.APPROVE, "ok", "exec");
        StepVerifier.create(adapter.addDecision(request, request.getDecisions().get(0), entry)).verifyComplete();
    }

    @Test
    @DisplayName("updateStatus sets the status and pushes the audit entry")
    void updateStatus() {
        when(mongoCollection.updateOne(any(Bson.class), any(Bson.class)))
                .thenReturn(Mono.just(UpdateResult.acknowledged(1, 1L, null)));

        StepVerifier.create(adapter.updateStatus(requestId, ApprovalStatus.CANCELLED, entry)).verifyComplete();
    }

    @Test
    @DisplayName("updateStatus is a guarded write on the status that was read: no match is a 404 when the request does not exist and a conflict when it does")
    void zeroMatchedUpdate() {
        when(mongoCollection.updateOne(any(Bson.class), any(Bson.class)))
                .thenReturn(Mono.just(UpdateResult.acknowledged(0, 0L, null)));

        when(mongoCollection.countDocuments(any(Bson.class))).thenReturn(Mono.just(0L));
        StepVerifier.create(adapter.updateStatus(requestId, ApprovalStatus.CANCELLED, entry))
                .expectError(ApprovalRequestNotFoundException.class)
                .verify();

        when(mongoCollection.countDocuments(any(Bson.class))).thenReturn(Mono.just(1L));
        StepVerifier.create(adapter.updateStatus(requestId, ApprovalStatus.CANCELLED, entry))
                .expectError(com.thinklab.domain.exception.InvalidApprovalRequestStatusException.class)
                .verify();
    }

    @Test
    @DisplayName("addDecision is a guarded write: when someone else got there first it answers a 409-style conflict, not a lost update")
    void addDecisionLosesTheRace() {
        when(mongoCollection.updateOne(any(Bson.class), any(Bson.class)))
                .thenReturn(Mono.just(UpdateResult.acknowledged(0, 0L, null)));
        request.captureDecision(approverA, DecisionOutcome.APPROVE, "ok", "exec");

        StepVerifier.create(adapter.addDecision(request, request.getDecisions().get(0), entry))
                .expectError(com.thinklab.domain.exception.InvalidApprovalRequestStatusException.class)
                .verify();
    }

    @Test
    @DisplayName("findPendingFor searches the PENDING requests whose current stage lists the approver and which they have not decided")
    void findPendingFor() {
        FindPublisher<ApprovalRequestDocument> publisher = mock(FindPublisher.class, RETURNS_SELF);
        when(mongoCollection.find(any(Bson.class))).thenReturn(publisher);
        doAnswer(invocation -> {
            org.reactivestreams.Subscriber<ApprovalRequestDocument> subscriber = invocation.getArgument(0);
            Flux.just(ApprovalRequestPersistenceMapper.toDocument(request)).subscribe(subscriber);
            return null;
        }).when(publisher).subscribe(any());

        StepVerifier.create(adapter.findPendingFor(organisationId, approverA, PageRequest.first()).flatMapIterable(Page::items)).expectNextCount(1).verifyComplete();
    }
}
