package com.semanticbase.ingestion.pipeline;

public class StagedCapacityExceededException extends RuntimeException {

    public StagedCapacityExceededException(String tenantId, long limit) {
        super("Staged ingestion capacity exceeded for tenant " + tenantId
                + " (limit " + limit + " bytes)");
    }
}
