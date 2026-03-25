package com.kalshi.bot;

import com.rometools.rome.feed.synd.SyndEntry;
import com.rometools.rome.feed.synd.SyndFeed;
import com.rometools.rome.io.SyndFeedInput;
import com.rometools.rome.io.XmlReader;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

public class NewsFetcher {

    private static final String[] RSS_FEEDS = {
            "https://feeds.bbci.co.uk/news/world/rss.xml",
            "https://rss.nytimes.com/services/xml/rss/nyt/World.xml",
    };

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public static List<String> fetchHeadlines(int limitPerFeed) {
        List<String> headlines = new ArrayList<>();
        for (String url : RSS_FEEDS) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(8))
                        .GET().build();
                HttpResponse<java.io.InputStream> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
                if (resp.statusCode() != 200) continue;

                SyndFeedInput input = new SyndFeedInput();
                SyndFeed feed = input.build(new XmlReader(resp.body()));
                int count = 0;
                for (SyndEntry entry : feed.getEntries()) {
                    if (count >= limitPerFeed) break;
                    String title = entry.getTitle();
                    if (title != null && !title.isBlank()) {
                        headlines.add(title.strip());
                        count++;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return headlines;
    }

    public static List<String> fetchHeadlines() {
        return fetchHeadlines(10);
    }
}
