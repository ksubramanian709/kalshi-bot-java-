package com.kalshi.bot;

import java.util.Map;

public class Strategy {

    public static final int MIN_PROBABILITY = 60;
    public static final int MAX_PROBABILITY = 85;
    public static final int MAX_DAYS_TO_CLOSE = 30;

    public static Signal getSignal(Map<String, Object> market) {
        if (!KalshiClient.isBinaryMarket(market)) {
            return new Signal("hold", "Not binary (scalar/threshold markets excluded)");
        }
        Integer prob = KalshiClient.getYesProbability(market);
        Integer days = KalshiClient.daysUntilClose(market);

        if (prob == null) return new Signal("hold", "No price data");
        if (days == null) return new Signal("hold", "No close time");
        if (days < 0) return new Signal("hold", "Market already closed");

        if (days > MAX_DAYS_TO_CLOSE) {
            return new Signal("hold", String.format("Closes in %dd (max %dd)", days, MAX_DAYS_TO_CLOSE));
        }
        if (prob < MIN_PROBABILITY) {
            return new Signal("hold", String.format("Probability %d%% < %d%%", prob, MIN_PROBABILITY));
        }
        if (prob > MAX_PROBABILITY) {
            return new Signal("hold", String.format("Already settled at %d%% (max %d%%)", prob, MAX_PROBABILITY));
        }

        return new Signal("buy", String.format("%d%% implied, closes in %dd", prob, days));
    }
}
