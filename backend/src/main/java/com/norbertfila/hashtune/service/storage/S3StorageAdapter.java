package com.norbertfila.hashtune.service.storage;

import com.norbertfila.hashtune.exceptions.storage.StorageException;
import com.norbertfila.hashtune.telemetry.PipelineStage;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import java.io.InputStream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;

@Component
@RequiredArgsConstructor
public class S3StorageAdapter implements ObjectStoragePort {
    private final S3Client client;
    private final PipelineTelemetry telemetry;

    @Override
    public String put(String bucket, String objectKey, InputStream content, long size, String contentType) {
        return telemetry.measure(
                "storage", PipelineStage.PUT, () -> putObject(bucket, objectKey, content, size, contentType));
    }

    private String putObject(String bucket, String objectKey, InputStream content, long size, String contentType) {
        try {
            ensureBucket(bucket);
            client.putObject(
                    request -> request.bucket(bucket)
                            .key(objectKey)
                            .contentType(contentType == null ? "application/octet-stream" : contentType),
                    RequestBody.fromInputStream(content, size));
            telemetry.amount("hashtune.storage.written.bytes", "put", size);
            return objectKey;
        } catch (SdkException exception) {
            throw new StorageException("Could not store object", exception);
        }
    }

    @Override
    public InputStream get(String bucket, String objectKey) {
        return telemetry.measure("storage", PipelineStage.OPEN, () -> openObject(bucket, objectKey));
    }

    private InputStream openObject(String bucket, String objectKey) {
        try {
            return client.getObject(request -> request.bucket(bucket).key(objectKey));
        } catch (SdkException exception) {
            throw new StorageException("Could not read object", exception);
        }
    }

    @Override
    public void delete(String bucket, String objectKey) {
        telemetry.measure("storage", PipelineStage.DELETE, () -> {
            deleteObject(bucket, objectKey);
            return null;
        });
    }

    private void deleteObject(String bucket, String objectKey) {
        try {
            client.deleteObject(request -> request.bucket(bucket).key(objectKey));
        } catch (SdkException exception) {
            throw new StorageException("Could not delete object", exception);
        }
    }

    private void ensureBucket(String bucket) {
        try {
            client.headBucket(request -> request.bucket(bucket));
        } catch (NoSuchBucketException missing) {
            try {
                client.createBucket(request -> request.bucket(bucket));
            } catch (BucketAlreadyOwnedByYouException concurrentCreation) {
                // Another upload created the bucket first.
            }
        }
    }
}
