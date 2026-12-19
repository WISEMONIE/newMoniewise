package com.moniewise.moniewise_backend.receipt;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * A receipt built for one response. It is not stored.
 */
public record ReceiptFile(byte[] bytes, String filename) {

    public ResponseEntity<byte[]> asDownload() {
        return ResponseEntity.ok()
                .contentType(filename.endsWith(".png") ? MediaType.IMAGE_PNG : MediaType.APPLICATION_PDF)
                .contentLength(bytes.length)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(bytes);
    }
}
