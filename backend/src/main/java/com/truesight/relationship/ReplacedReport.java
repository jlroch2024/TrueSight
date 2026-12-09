package com.truesight.relationship;

import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Retires a company's report once a newer annual report replaces it. The graph, alerts, the review queue and the news
 * check read only {@code relationships}, which hold each company's latest report; the SEC Filing Timeline reads older
 * reports from {@code past_relationships}. So the replaced report's relationships move there, which also tells the
 * timeline that report is read and need not go to the AI again.
 */
@Component
public class ReplacedReport {

    private final RelationshipRepository relationships;
    private final PastRelationshipRepository pastRelationships;
    private final EntityManager entityManager;

    public ReplacedReport(RelationshipRepository relationships, PastRelationshipRepository pastRelationships,
                          EntityManager entityManager) {
        this.relationships = relationships;
        this.pastRelationships = pastRelationships;
        this.entityManager = entityManager;
    }

    /**
     * Moves the report's relationships to the timeline. An alert that named one of them as the way an event reached a
     * holding keeps the holding, and only loses that link: the next Check News draws its alerts from the new report.
     */
    @Transactional
    public void retire(Long reportId) {
        List<Relationship> found = relationships.findByReportIdOrderByIdAsc(reportId);
        if (found.isEmpty()) return;
        List<Long> ids = found.stream().map(Relationship::getId).toList();
        pastRelationships.saveAll(found.stream().map(r -> new PastRelationship(r.getReportId(), r.getCompanyId(),
                r.getCounterpartyId(), r.getType(), r.getProvides(), r.getEvidence())).toList());
        entityManager.createQuery("update AlertHolding a set a.relationshipId = null where a.relationshipId in :ids")
                .setParameter("ids", ids).executeUpdate();
        entityManager.createQuery(
                        "update AlertHolding a set a.secondRelationshipId = null where a.secondRelationshipId in :ids")
                .setParameter("ids", ids).executeUpdate();
        relationships.deleteAllByIdInBatch(ids);
    }
}
