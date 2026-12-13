package com.norbertfila.hashtune.service.storage;

import com.norbertfila.hashtune.exceptions.storage.StorageException;
import com.norbertfila.hashtune.telemetry.PipelineStage;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.errors.MinioException;
import java.io.IOException;
import java.io.InputStream;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class MinioStorageAdapter implements ObjectStoragePort {
    private final MinioClient client;
    private final PipelineTelemetry telemetry;

    @Override
    public String put(String bucket, String objectKey, InputStream content, long size, String contentType) {
        return telemetry.measure(
                "storage", PipelineStage.PUT, () -> putObject(bucket, objectKey, content, size, contentType));
    }

    private String putObject(String bucket, String objectKey, InputStream content, long size, String contentType) {
        try {
            ensureBucket(bucket);
            client.putObject(PutObjectArgs.builder().bucket(bucket).object(objectKey).stream(content, size, -1)
                    .contentType(contentType == null ? "application/octet-stream" : contentType)
                    .build());
            telemetry.amount("hashtune.storage.written.bytes", "put", size);
            return objectKey;
        } catch (MinioException | IOException | InvalidKeyException | NoSuchAlgorithmException exception) {
            throw new StorageException("Could not store object", exception);
        }
    }

    @Override
    public InputStream get(String bucket, String objectKey) {
        return telemetry.measure("storage", PipelineStage.OPEN, () -> openObject(bucket, objectKey));
    }

    private InputStream openObject(String bucket, String objectKey) {
        try {
            return client.getObject(
                    GetObjectArgs.builder().bucket(bucket).object(objectKey).build());
        } catch (MinioException | IOException | InvalidKeyException | NoSuchAlgorithmException exception) {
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
            client.removeObject(io.minio.RemoveObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .build());
        } catch (MinioException | IOException | InvalidKeyException | NoSuchAlgorithmException exception) {
            throw new StorageException("Could not delete object", exception);
        }
    }

    private void ensureBucket(String bucket)
            throws MinioException, IOException, InvalidKeyException, NoSuchAlgorithmException {
        if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
            client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
        }
    }
}
