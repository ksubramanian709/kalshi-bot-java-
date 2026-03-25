package com.kalshi.bot;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.*;

public class KalshiClient {

    private static final String BASE_URL_PROD = "https://api.elections.kalshi.com/trade-api/v2";
    private static final String BASE_URL_DEMO = "https://demo-api.kalshi.co/trade-api/v2";
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static final Gson GSON = new Gson();

    public static String baseUrl() {
        if (env("KALSHI_USE_DEMO") != null && !env("KALSHI_USE_DEMO").isEmpty()) {
            return BASE_URL_DEMO;
        }
        String override = env("KALSHI_REST_URL");
        return (override != null && !override.isEmpty()) ? override : BASE_URL_PROD;
    }

    // ── HTTP with retry ───────────────────────────────────────────────

    private static HttpResponse<String> getWithRetry(String url, Map<String, String> params,
                                                     int timeoutSec, boolean quiet, int maxAttempts) {
        String fullUrl = buildUrl(url, params);
        HttpResponse<String> last = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(fullUrl))
                        .timeout(Duration.ofSeconds(timeoutSec))
                        .GET().build();
                last = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            } catch (IOException | InterruptedException e) {
                double wait = Math.min(Math.pow(2, Math.min(attempt, 7)), 120.0);
                if (!quiet) {
                    String msg = e.getMessage();
                    if (msg == null) msg = e.getClass().getSimpleName();
                    System.out.printf("[kalshi] network error — %s; retry in %.0fs%n",
                            msg.length() > 80 ? msg.substring(0, 80) : msg, wait);
                    System.out.flush();
                }
                sleep(wait);
                continue;
            }
            if (last.statusCode() == 429) {
                double wait = retryAfterOrBackoff(last, attempt);
                if (!quiet) {
                    System.out.printf("[kalshi] HTTP 429 rate limit — sleep %.1fs (attempt %d/%d)…%n",
                            wait, attempt + 1, maxAttempts);
                    System.out.flush();
                }
                sleep(wait);
                continue;
            }
            if (last.statusCode() >= 400) {
                throw new RuntimeException("HTTP " + last.statusCode() + ": " + last.body());
            }
            return last;
        }
        if (last != null && last.statusCode() >= 400) {
            throw new RuntimeException("HTTP " + last.statusCode() + " after " + maxAttempts + " attempts");
        }
        throw new RuntimeException("No response after " + maxAttempts + " attempts");
    }

    // ── Public REST methods ───────────────────────────────────────────

    /**
     * @param mveFilter {@code exclude} = no multivariate combo markets; {@code only} = only those; {@code null} = omit param
     */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> getMarkets(int limit, String status, String seriesTicker, String mveFilter) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("limit", String.valueOf(Math.min(Math.max(1, limit), 1000)));
        if (status != null && !status.isEmpty()) params.put("status", status);
        if (seriesTicker != null && !seriesTicker.isEmpty()) params.put("series_ticker", seriesTicker);
        if (mveFilter != null && !mveFilter.isEmpty()) params.put("mve_filter", mveFilter);
        boolean quiet = isQuiet();
        HttpResponse<String> resp = getWithRetry(baseUrl() + "/markets", params, 30, quiet, 15);
        Map<String, Object> body = GSON.fromJson(resp.body(), new TypeToken<Map<String, Object>>() {}.getType());
        Object markets = body.get("markets");
        return markets instanceof List ? (List<Map<String, Object>>) markets : List.of();
    }

    public static List<Map<String, Object>> getMarkets(int limit, String status, String seriesTicker) {
        return getMarkets(limit, status, seriesTicker, null);
    }

    public static List<Map<String, Object>> getMarkets() {
        return getMarkets(200, "open", null, null);
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> getAllMarkets(String status, String seriesTicker,
                                                          int pageLimit, Integer maxPagesOverride,
                                                          String mveFilter) {
        pageLimit = Math.min(Math.max(1, pageLimit), 1000);
        int maxPages = maxPagesOverride != null ? maxPagesOverride
                : Integer.parseInt(envOr("KALSHI_MARKETS_MAX_PAGES", "500"));
        boolean quiet = isQuiet();
        double pageDelay = Double.parseDouble(envOr("KALSHI_MARKETS_PAGE_DELAY_SEC", "0.25"));
        List<Map<String, Object>> all = new ArrayList<>();
        String cursor = null;

        if (!quiet) {
            String st = (status != null && !status.isEmpty()) ? status : "(any status)";
            String mve = (mveFilter != null && !mveFilter.isEmpty()) ? mveFilter : "(none)";
            System.out.printf("[markets] Paginating GET /markets (status='%s', mve_filter=%s, max %d pages × %d)…%n",
                    st, mve, maxPages, pageLimit);
            System.out.flush();
        }

        for (int pageIdx = 1; pageIdx <= Math.max(1, maxPages); pageIdx++) {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("limit", String.valueOf(pageLimit));
            if (status != null && !status.isEmpty()) params.put("status", status);
            if (seriesTicker != null && !seriesTicker.isEmpty()) params.put("series_ticker", seriesTicker);
            if (mveFilter != null && !mveFilter.isEmpty()) params.put("mve_filter", mveFilter);
            if (cursor != null) params.put("cursor", cursor);
            HttpResponse<String> resp = getWithRetry(baseUrl() + "/markets", params, 60, quiet, 15);
            Map<String, Object> payload = GSON.fromJson(resp.body(), new TypeToken<Map<String, Object>>() {}.getType());
            List<Map<String, Object>> chunk = payload.get("markets") instanceof List
                    ? (List<Map<String, Object>>) payload.get("markets") : List.of();
            all.addAll(chunk);
            if (!quiet) {
                System.out.printf("[markets] page %d: +%d (running total %d)%n", pageIdx, chunk.size(), all.size());
                System.out.flush();
            }
            Object nextCursor = payload.get("cursor");
            if (chunk.isEmpty() || nextCursor == null || nextCursor.toString().isEmpty()) break;
            cursor = nextCursor.toString();
            if (pageDelay > 0) sleep(pageDelay);
        }

        if (!quiet) {
            System.out.printf("[markets] Done. %d market rows fetched (deduped later by ticker).%n", all.size());
            System.out.flush();
        }
        return all;
    }

    public static List<Map<String, Object>> getAllMarkets(String status) {
        return getAllMarkets(status, null, 1000, null, null);
    }

    /** Open markets, all pages, optional multivariate filter (same as GET /markets query). */
    public static List<Map<String, Object>> getAllMarkets(String status, String mveFilter) {
        return getAllMarkets(status, null, 1000, null, mveFilter);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> getMarket(String ticker) {
        String url = baseUrl() + "/markets/" + ticker;
        boolean quiet = isQuiet();
        int maxAttempts = 15;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            HttpResponse<String> resp;
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(15))
                        .GET().build();
                resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            } catch (IOException | InterruptedException e) {
                double wait = Math.min(Math.pow(2, Math.min(attempt, 7)), 120.0);
                if (!quiet) {
                    System.out.printf("[kalshi] get_market network error — retry in %.0fs%n", wait);
                    System.out.flush();
                }
                sleep(wait);
                continue;
            }
            if (resp.statusCode() == 429) {
                double wait = retryAfterOrBackoff(resp, attempt);
                if (!quiet) {
                    System.out.printf("[kalshi] get_market 429 — sleep %.1fs…%n", wait);
                    System.out.flush();
                }
                sleep(wait);
                continue;
            }
            if (resp.statusCode() == 404) return null;
            if (resp.statusCode() >= 400) {
                throw new RuntimeException("HTTP " + resp.statusCode());
            }
            Map<String, Object> body = GSON.fromJson(resp.body(), new TypeToken<Map<String, Object>>() {}.getType());
            return body.get("market") instanceof Map ? (Map<String, Object>) body.get("market") : null;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> getOrderbook(String ticker) {
        String url = baseUrl() + "/markets/" + ticker + "/orderbook";
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .GET().build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return null;
            return GSON.fromJson(resp.body(), new TypeToken<Map<String, Object>>() {}.getType());
        } catch (IOException | InterruptedException e) {
            return null;
        }
    }

    // ── Market data utilities ─────────────────────────────────────────

    public static Integer getYesProbability(Map<String, Object> market) {
        Object ya = market.get("yes_ask");
        if (ya == null) ya = market.get("yes_ask_dollars");
        if (ya == null) return null;
        try {
            double val = Double.parseDouble(ya.toString());
            return (int) (val < 2 ? val * 100 : val);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static OffsetDateTime parseCloseTime(String closeTime) {
        if (closeTime == null || closeTime.isEmpty()) return null;
        try {
            String normalized = closeTime.replace("Z", "+00:00");
            return OffsetDateTime.parse(normalized);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    public static Integer daysUntilClose(Map<String, Object> market) {
        Object ct = market.get("close_time");
        if (ct == null) return null;
        OffsetDateTime dt = parseCloseTime(ct.toString());
        if (dt == null) return null;
        long days = ChronoUnit.DAYS.between(Instant.now().atOffset(ZoneOffset.UTC), dt);
        return (int) days;
    }

    /**
     * Kalshi {@code market_type}: {@code binary} = single YES/NO proposition (e.g. “Will X happen?”);
     * {@code scalar} = threshold / O‑U style (e.g. points O/U). Missing {@code market_type} treated as binary for older payloads.
     */
    public static boolean isBinaryMarket(Map<String, Object> market) {
        if (market == null) return false;
        Object mt = market.get("market_type");
        if (mt == null || mt.toString().isBlank()) return true;
        String s = mt.toString().trim();
        if ("scalar".equalsIgnoreCase(s)) return false;
        return "binary".equalsIgnoreCase(s);
    }

    public static boolean isSettled(Map<String, Object> market) {
        Object status = market.get("status");
        if (status == null) return false;
        String s = status.toString().toLowerCase();
        return s.equals("determined") || s.equals("finalized");
    }

    public static String getSettlementResult(Map<String, Object> market) {
        if (!isSettled(market)) return null;
        Object result = market.get("result");
        if (result == null) return null;
        String r = result.toString().toLowerCase();
        return (r.equals("yes") || r.equals("no")) ? r : null;
    }

    // ── Helpers ───────────────────────────────────────────────────────

    private static String buildUrl(String base, Map<String, String> params) {
        if (params == null || params.isEmpty()) return base;
        StringBuilder sb = new StringBuilder(base).append('?');
        boolean first = true;
        for (var entry : params.entrySet()) {
            if (!first) sb.append('&');
            sb.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
              .append('=')
              .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
            first = false;
        }
        return sb.toString();
    }

    private static double retryAfterOrBackoff(HttpResponse<String> resp, int attempt) {
        var ra = resp.headers().firstValue("Retry-After").orElse(null);
        if (ra != null && !ra.isBlank()) {
            try { return Double.parseDouble(ra); } catch (NumberFormatException ignored) {}
        }
        return Math.min(Math.pow(2, Math.min(attempt, 7)), 120.0);
    }

    private static boolean isQuiet() {
        String v = env("KALSHI_MARKETS_FETCH_QUIET");
        return v != null && (v.equalsIgnoreCase("1") || v.equalsIgnoreCase("true") || v.equalsIgnoreCase("yes"));
    }

    static String env(String key) {
        return System.getenv(key);
    }

    static String envOr(String key, String def) {
        String v = System.getenv(key);
        return (v != null && !v.isEmpty()) ? v : def;
    }

    static void sleep(double seconds) {
        try { Thread.sleep((long) (seconds * 1000)); } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
