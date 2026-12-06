package com.xiaomi.eagle.contract.api;

import java.util.List;

public final class ProductContractDtos {

    private ProductContractDtos() {
    }

    public record ProductResolveRequest(
            String datasetKey,
            String kind,
            String value,
            String question,
            boolean allProducts,
            String subject
    ) {
    }

    public record CandidateView(
            String sku,
            String title,
            String status,
            String matchedBy,
            String reason
    ) {
    }

    public record ProductResolveResponse(
            String datasetKey,
            String status,
            String matchKind,
            String term,
            List<String> skus,
            List<CandidateView> candidates,
            String reason,
            String catalogVersion
    ) {
        public boolean resolved() {
            return "RESOLVED".equals(status);
        }

        public boolean ambiguous() {
            return "AMBIGUOUS".equals(status);
        }
    }

    public record ScopeTokenRequest(
            String subject,
            String datasetKey,
            List<String> skus,
            boolean allSkus,
            List<String> platforms,
            String audience,
            String catalogVersion,
            Long ttlSeconds
    ) {
    }

    public record ScopeTokenResponse(
            String scopeToken,
            String scopeRef,
            long authVersion,
            long expiresAtEpochSec,
            long recordExpiresAtEpochSec
    ) {
    }

    public record RecipientResolveRequest(
            String reportScopeRef
    ) {
    }

    public record RecipientResolveResponse(
            String reportScopeRef,
            List<String> recipients
    ) {
    }
}
