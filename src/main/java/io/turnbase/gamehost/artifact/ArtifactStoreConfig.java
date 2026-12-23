package io.turnbase.gamehost.artifact;

import java.net.URI;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Same shape as turnbase-platform's {@code ArtifactStoreConfig}: one v2 S3 client for both MinIO
 * (local, Testcontainers) and AWS S3 (production) via endpoint override. {@code forcePathStyle} is
 * required for MinIO, which does not support virtual-hosted-style addressing by default.
 */
@Configuration
class ArtifactStoreConfig {

  @Bean
  S3Client artifactStoreClient(ArtifactStoreProperties properties) {
    return S3Client.builder()
        .endpointOverride(URI.create(properties.endpoint()))
        .region(Region.of(properties.region()))
        .credentialsProvider(
            StaticCredentialsProvider.create(
                AwsBasicCredentials.create(properties.accessKey(), properties.secretKey())))
        .forcePathStyle(true)
        .build();
  }
}
