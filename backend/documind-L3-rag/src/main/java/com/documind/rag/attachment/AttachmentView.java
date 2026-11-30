package com.documind.rag.attachment;

import java.util.Date;

/** URLs remain logical resource references in both message metadata and API payloads. */
public record AttachmentView(
        String id,
        String name,
        String fileType,
        String mimeType,
        long size,
        String url,
        String kind,
        String status,
        Date expiresAt,
        String errorMessage) {
    public static AttachmentView of(ChatAttachmentDO row) {
        String status =
                row.getExpiresAt() != null && !row.getExpiresAt().after(new Date())
                        ? "expired"
                        : row.getStatus();
        return new AttachmentView(
                row.getId(),
                row.getName(),
                row.getFileType(),
                row.getMimeType(),
                row.getSize(),
                row.getResourceRef(),
                row.getKind(),
                status,
                row.getExpiresAt(),
                row.getErrorMessage());
    }
}
