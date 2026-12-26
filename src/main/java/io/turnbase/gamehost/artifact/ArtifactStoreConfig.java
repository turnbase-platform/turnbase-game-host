package io.turnbase.gamehost.artifact;

import java.net.URI;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Same shape as turnbase-platform's {@code ArtifactStoreConfig}: one v2 S3 client for any
 * S3-compatible store (SeaweedFS by default, ADR-0028) by endpoint override. {@code forcePathStyle}
 * because a store at one plain address has no host name per bucket.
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
