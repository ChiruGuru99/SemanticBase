package com.semanticbase;

import com.semanticbase.cache.CacheProperties;
import com.semanticbase.config.ProtectionProperties;
import com.semanticbase.ingestion.pipeline.IngestionProperties;
import com.semanticbase.security.SecurityProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties({
        CacheProperties.class,
        IngestionProperties.class,
        SecurityProperties.class,
        ProtectionProperties.class
})
public class SemanticBaseApplication {

    public static void main(String[] args) {
        SpringApplication.run(SemanticBaseApplication.class, args);
    }
}
