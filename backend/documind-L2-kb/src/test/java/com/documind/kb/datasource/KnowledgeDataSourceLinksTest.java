package com.documind.kb.datasource;

import com.documind.foundation.exceptions.ClientException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class KnowledgeDataSourceLinksTest {
    @Test
    void rssReturnsArticleAddressesOnceAndResolvesRelativeLinks() {
        assertEquals(List.of("https://example.org/news", "https://example.org/files/guide.pdf"), parse("""
                <rss version="2.0"><channel>
                  <link>https://example.org</link>
                  <item><link>/news#top</link></item>
                  <item><link>https://example.org/news</link></item>
                  <item><link>../files/guide.pdf</link></item>
                  <item><link>https://user:pass@example.org/private</link></item>
                </channel></rss>
                """));
    }

    @Test
    void atomUsesArticleLinksAndRejectsInvalidFeedDocuments() {
        assertEquals(List.of("https://example.org/post"), parse("""
                <feed xmlns="http://www.w3.org/2005/Atom">
                  <entry>
                    <link rel="enclosure" href="/photo.png"/>
                    <link rel="alternate" href="/post"/>
                  </entry>
                </feed>
                """));
        assertThrows(ClientException.class, () -> parse("<html/>"));
    }

    private static List<String> parse(String xml) {
        return KnowledgeDataSourceLinks.parseFeed(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)),
                URI.create("https://example.org/feed/index.xml"));
    }
}
