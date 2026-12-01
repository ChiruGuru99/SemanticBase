package com.semanticbase;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class ProductionConfigurationTest {

    @Test
    void productionProfileSeparatesProbesAndRequiresSecrets() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application-production.yml"));
        Properties properties = yaml.getObject();

        assertThat(properties).isNotNull();
        assertThat(properties.getProperty("management.server.port"))
                .isEqualTo("${MANAGEMENT_SERVER_PORT:8081}");
        assertThat(properties.getProperty("management.endpoint.health.probes.enabled"))
                .isEqualTo("true");
        assertThat(properties.getProperty("management.endpoint.health.show-details"))
                .isEqualTo("never");
        assertThat(properties.getProperty("spring.datasource.password"))
                .isEqualTo("${SPRING_DATASOURCE_PASSWORD}");
        assertThat(properties.getProperty("spring.ai.openai.api-key"))
                .isEqualTo("${LLM_API_KEY}");
        assertThat(properties.getProperty("spring.ai.openai.embedding.api-key"))
                .isEqualTo("${EMBEDDING_API_KEY}");
        assertThat(properties.getProperty("spring.ai.openai.base-url"))
                .isEqualTo("${LLM_BASE_URL}");
        assertThat(properties.getProperty("spring.ai.openai.embedding.base-url"))
                .isEqualTo("${EMBEDDING_BASE_URL}");
        assertThat(properties.getProperty("semanticbase.security.enabled"))
                .isEqualTo("true");
        assertThat(properties.getProperty("semanticbase.security.audience"))
                .isEqualTo("${IDENTITY_AUDIENCE}");
        assertThat(properties.getProperty("semanticbase.security.issuer-uri"))
                .isEqualTo("${IDENTITY_ISSUER_URI}");
    }

    @Test
    void deploymentAssetsUseANonRootPrivateManagementPath() throws Exception {
        String dockerfile = Files.readString(Path.of("Dockerfile"));
        String compose = Files.readString(Path.of("compose.yaml"));

        assertThat(dockerfile)
                .contains("USER 10001:10001")
                .contains("/actuator/health/readiness");
        assertThat(compose)
                .contains("read_only: true")
                .contains("no-new-privileges:true")
                .contains("127.0.0.1:${APP_PORT:-8080}:8080")
                .doesNotContain("8081:8081");
    }
}
