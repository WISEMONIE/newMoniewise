package com.moniewise.moniewise_backend.service;

import com.google.cloud.storage.Bucket;
import com.google.cloud.storage.BlobInfo;
import com.google.firebase.cloud.StorageClient;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

/** Saves push pictures in Firebase Storage under push/images/ and returns their public link. */
@Component
public class PushImageStore {

    public String save(byte[] bytes, String contentType, String blobName) {
        Bucket bucket = StorageClient.getInstance().bucket();
        String downloadToken = UUID.randomUUID().toString();
        BlobInfo blobInfo = BlobInfo
                .newBuilder(bucket.getName(), blobName)
                .setContentType(contentType)
                .setMetadata(Map.of("firebaseStorageDownloadTokens", downloadToken))
                .build();
        bucket.getStorage().create(blobInfo, bytes);
        String encodedPath = URLEncoder.encode(blobName, StandardCharsets.UTF_8).replace("+", "%20");
        return String.format(
                "https://firebasestorage.googleapis.com/v0/b/%s/o/%s?alt=media&token=%s",
                bucket.getName(), encodedPath, downloadToken);
    }
}
