package com.documind.kb.service.impl;

import com.documind.doc.parser.*;
import com.documind.repository.resource.ResourceCatalog;

import org.springframework.stereotype.Service;

import java.util.*;

/** Shared pre-chunk image publication for knowledge documents and temporary chat attachments. */
@Service
public class ResourceExtractionProcessor {
    private final DocumentAssetResolver resolver;
    private final ResourceCatalog resources;

    public ResourceExtractionProcessor(DocumentAssetResolver resolver, ResourceCatalog resources) {
        this.resolver = resolver;
        this.resources = resources;
    }

    public DocumentExtraction prepare(DocumentExtraction source, String scope, boolean temporary) {
        var resolved = resolver.resolve(source);
        var destinations = new HashMap<String, String>();
        var assets = new ArrayList<DocumentExtraction.Asset>();
        var byReference = new HashMap<String, DocumentExtraction.Asset>();
        for (var asset : resolved.assets()) {
            var prior = byReference.putIfAbsent(asset.originalRef(), asset);
            if (prior != null) {
                if (!Arrays.equals(prior.data(), asset.data()))
                    throw new com.documind.foundation.exceptions.ServiceException("同一图片引用对应不同资产");
                continue;
            }
            String reference;
            if ("external_kept".equals(asset.sourceType())) reference = asset.originalRef();
            else {
                String extension =
                        com.documind.foundation.file.FileFormats.fromMime(asset.mimeType());
                var stored =
                        resources.storeBytes(
                                scope,
                                asset.data(),
                                asset.id() + "." + extension,
                                asset.mimeType(),
                                "extracted-images",
                                !temporary);
                reference = stored.reference();
            }
            destinations.put(asset.originalRef(), reference);
            assets.add(
                    new DocumentExtraction.Asset(
                            asset.id(),
                            reference,
                            asset.mimeType(),
                            asset.ocrText(),
                            asset.sourceType(),
                            null));
        }
        var changed = rewrite(resolved, destinations);
        return new DocumentExtraction(
                changed.markdown(),
                changed.engine(),
                changed.metadata(),
                changed.sourceBlocks(),
                assets);
    }

    public void bind(
            DocumentExtraction document, String type, String ownerId, String claim, Date expires) {
        var seen = new HashSet<String>();
        for (var asset : document.assets())
            if (asset.originalRef().startsWith(ResourceCatalog.SCHEME)
                    && seen.add(asset.originalRef()))
                resources.bind(
                        asset.originalRef(), type, ownerId, "extracted_image", claim, expires);
    }

    public static DocumentExtraction rewrite(
            DocumentExtraction source, Map<String, String> destinations) {
        var edits = new ArrayList<MarkdownEdits.Edit>();
        for (var image : ImageReferences.scan(source.markdown())) {
            String target = destinations.get(image.value());
            if (target != null && !target.equals(image.value()))
                edits.add(new MarkdownEdits.Edit(image.start(), image.end(), target));
            else if (target == null && image.value().startsWith("data:"))
                throw new com.documind.foundation.exceptions.ServiceException("内嵌图片尚未转存");
        }
        return MarkdownEdits.apply(source, edits);
    }
}
