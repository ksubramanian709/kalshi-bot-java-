package com.kalshi.bot;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

public class KalshiWebSocket {

    private static final String WS_URL_PROD = "wss://api.elections.kalshi.com/trade-api/ws/v2";
    private static final String WS_URL_DEMO = "wss://demo-api.kalshi.co/trade-api/ws/v2";
    private static final Gson GSON = new Gson();

    public static String websocketUrl() {
        String override = KalshiClient.env("KALSHI_WS_URL");
        if (override != null && !override.isEmpty()) return override;
        String demo = KalshiClient.env("KALSHI_USE_DEMO");
        return (demo != null && !demo.isEmpty()) ? WS_URL_DEMO : WS_URL_PROD;
    }

    /**
     * Blocking loop: connect, subscribe to ticker channel, dispatch matching messages.
     * Reconnects with exponential backoff on failure. Runs until thread is interrupted.
     */
    @SuppressWarnings("unchecked")
    public static void streamTickers(Consumer<Map<String, Object>> onTickerMessage,
                                      Set<String> universeTickers,
                                      Supplier<Map<String, String>> getHeaders) {
        String wsUrl = websocketUrl();
        double backoffS = 1.0;
        AtomicInteger msgId = new AtomicInteger(1);

        while (!Thread.currentThread().isInterrupted()) {
            try {
                Map<String, String> headers = getHeaders.get();
                if (headers == null) {
                    throw new RuntimeException("WebSocket auth headers unavailable");
                }

                HttpClient client = HttpClient.newHttpClient();
                WebSocket.Builder builder = client.newWebSocketBuilder();
                for (var entry : headers.entrySet()) {
                    builder.header(entry.getKey(), entry.getValue());
                }

                StringBuilder messageBuffer = new StringBuilder();
                CompletableFuture<Void> closeFuture = new CompletableFuture<>();

                WebSocket ws = builder.buildAsync(URI.create(wsUrl), new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket webSocket) {
                        webSocket.request(1);
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        messageBuffer.append(data);
                        if (last) {
                            String raw = messageBuffer.toString();
                            messageBuffer.setLength(0);
                            handleMessage(raw, onTickerMessage, universeTickers);
                        }
                        webSocket.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
                        webSocket.sendPong(message);
                        webSocket.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        closeFuture.complete(null);
                        return null;
                    }

                    @Override
                    public void onError(WebSocket webSocket, Throwable error) {
                        closeFuture.completeExceptionally(error);
                    }
                }).join();

                backoffS = 1.0;

                String sub = GSON.toJson(Map.of(
                        "id", msgId.getAndIncrement(),
                        "cmd", "subscribe",
                        "params", Map.of("channels", new String[]{"ticker"})
                ));
                ws.sendText(sub, true);

                closeFuture.join();

            } catch (Exception e) {
                String msg = e.getMessage();
                if (msg == null) msg = e.getClass().getSimpleName();
                System.out.printf("[WS] %s; reconnecting in %.0fs%n",
                        msg.length() > 120 ? msg.substring(0, 120) : msg, backoffS);
                System.out.flush();
                KalshiClient.sleep(backoffS);
                backoffS = Math.min(backoffS * 2, 60.0);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void handleMessage(String raw, Consumer<Map<String, Object>> onTickerMessage,
                                       Set<String> universeTickers) {
        try {
            Map<String, Object> data = GSON.fromJson(raw, new TypeToken<Map<String, Object>>() {}.getType());
            String kind = (String) data.get("type");
            if ("ticker".equals(kind)) {
                Object msgObj = data.get("msg");
                if (msgObj instanceof Map) {
                    Map<String, Object> tickerMsg = (Map<String, Object>) msgObj;
                    String t = (String) tickerMsg.get("market_ticker");
                    if (t != null && universeTickers.contains(t)) {
                        onTickerMessage.accept(tickerMsg);
                    }
                }
            } else if ("error".equals(kind)) {
                Object errObj = data.get("msg");
                if (errObj instanceof Map) {
                    Map<String, Object> err = (Map<String, Object>) errObj;
                    System.out.printf("[WS error] %s: %s%n", err.get("code"), err.get("msg"));
                }
            } else if ("subscribed".equals(kind)) {
                System.out.println("[WS] subscribed to ticker channel");
                System.out.flush();
            }
        } catch (Exception e) {
            // ignore malformed messages
        }
    }
}
