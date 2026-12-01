package com.semanticbase.ingestion.extract;

public class TikaExtractionException extends RuntimeException {
    public TikaExtractionException(String message, Throwable cause) {
        super(message, cause);
    }
}
