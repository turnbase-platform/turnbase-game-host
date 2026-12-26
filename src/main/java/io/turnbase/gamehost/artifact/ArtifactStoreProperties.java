package io.turnbase.gamehost.artifact;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * local-environment.md §7.9 — the same {@code turnbase.artifact-store.*} keys the Platform Monolith
 * binds. The key is this service's own and only reads game code (secrets-and-configuration.md).
 */
@ConfigurationProperties(prefix = "turnbase.artifact-store")
public record ArtifactStoreProperties(
    String endpoint, String bucket, String region, String accessKey, String secretKey) {}
