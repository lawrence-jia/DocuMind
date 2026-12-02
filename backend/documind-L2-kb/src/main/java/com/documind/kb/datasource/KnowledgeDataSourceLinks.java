package com.documind.kb.datasource;

import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.http.PublicFileHttpClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
class KnowledgeDataSourceLinks {
    static final int MAX_LINKS = 50;
    private static final int MAX_FEED_BYTES = 2 * 1024 * 1024;
    private final PublicFileHttpClient http;

    static boolean isCompleteInventory(String kind) {
        return "urls".equals(kind);
    }

    List<String> fetch(String kind, String addresses) {
        if (isCompleteInventory(kind)) return addresses.lines().toList();
        try (var result = http.openStream(addresses, Map.of(), MAX_FEED_BYTES)) {
            return parseFeed(result.bodyStream(), URI.create(result.response().request().url().toString()));
        }
    }

    static List<String> parseFeed(InputStream input, URI base) {
        Element root;
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            root = factory.newDocumentBuilder().parse(input).getDocumentElement();
        } catch (ParserConfigurationException | SAXException | IOException failure) {
            throw new ClientException("无法读取订阅源，请确认地址返回 RSS 或 Atom 格式");
        }
        var links = new LinkedHashSet<String>();
        if ("rss".equals(root.getLocalName())) {
            var channels = children(root, "channel");
            if (channels.isEmpty()) throw new ClientException("RSS 订阅源缺少频道");
            channels.stream().flatMap(channel -> children(channel, "item").stream())
                    .flatMap(item -> children(item, "link").stream().limit(1))
                    .forEach(link -> add(links, base, link.getTextContent()));
        } else if ("feed".equals(root.getLocalName())) {
            for (var entry : children(root, "entry")) {
                children(entry, "link").stream()
                        .filter(link -> link.getAttribute("rel").isEmpty() || "alternate".equals(link.getAttribute("rel")))
                        .map(link -> link.getAttribute("href")).filter(href -> !href.isBlank())
                        .findFirst().ifPresent(href -> add(links, base, href));
            }
        } else {
            throw new ClientException("地址返回的内容不是 RSS 或 Atom 订阅源");
        }
        return List.copyOf(links);
    }

    private static List<Element> children(Element parent, String name) {
        var elements = new ArrayList<Element>();
        for (var child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element && name.equals(element.getLocalName())) elements.add(element);
        }
        return elements;
    }

    private static void add(LinkedHashSet<String> links, URI base, String value) {
        if (value.isBlank()) return;
        try {
            links.add(normalizeUrl(base.resolve(value.strip()).toString()));
        } catch (IllegalArgumentException | ClientException ignored) {
            // Feed entries without an importable link can still coexist with valid entries.
        }
    }

    static String normalizeUrl(String value) {
        try {
            String address = value.strip().split("#", 2)[0];
            var uri = URI.create(address);
            String normalized = uri.toASCIIString();
            if (normalized.length() <= 1024 && uri.getHost() != null && uri.getRawUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                return normalized;
            }
        } catch (IllegalArgumentException ignored) {
            // Report the same validation error for invalid and unsupported URLs.
        }
        throw new ClientException("请填写不含账号密码的 HTTP 或 HTTPS 地址，最长 1024 个字符");
    }
}
