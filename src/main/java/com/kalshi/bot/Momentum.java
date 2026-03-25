package com.kalshi.bot;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;

public class Momentum {

    private static final int MAX_HISTORY = Integer.parseInt(
            KalshiClient.envOr("KALSHI_MOMENTUM_WINDOW", "20"));
    private static final int MIN_SAMPLES = Integer.parseInt(
            KalshiClient.envOr("KALSHI_MOMENTUM_MIN_SAMPLES", "4"));
    private static final boolean REQUIRE_FULL_HISTORY;

    static {
        String v = KalshiClient.envOr("KALSHI_MOMENTUM_REQUIRE_HISTORY", "");
        REQUIRE_FULL_HISTORY = v.equalsIgnoreCase("1") || v.equalsIgnoreCase("true") || v.equalsIgnoreCase("yes");
    }

    private static final ConcurrentHashMap<String, Deque<Double>> HISTORY = new ConcurrentHashMap<>();

    public static void recordPriceSample(String ticker, Integer probCents) {
        if (ticker == null || ticker.isEmpty() || probCents == null) return;
        double p = probCents / 100.0;
        if (p <= 0) return;
        Deque<Double> dq = HISTORY.computeIfAbsent(ticker, k -> new ArrayDeque<>());
        synchronized (dq) {
            if (!dq.isEmpty() && Math.abs(dq.peekLast() - p) < 1e-9) return;
            if (dq.size() >= MAX_HISTORY) dq.pollFirst();
            dq.addLast(p);
        }
    }

    public static String[] momentumAllowsBuy(String ticker) {
        Deque<Double> dq = HISTORY.get(ticker);
        if (dq == null || dq.size() < MIN_SAMPLES) {
            if (REQUIRE_FULL_HISTORY) {
                int n = (dq != null) ? dq.size() : 0;
                return new String[]{"false", String.format("momentum: need %d samples (have %d)", MIN_SAMPLES, n)};
            }
            return new String[]{"true", "momentum: short history (no veto)"};
        }

        double[] prices;
        synchronized (dq) {
            prices = dq.stream().mapToDouble(Double::doubleValue).toArray();
        }

        boolean hasZero = false;
        for (int i = 0; i < prices.length - 1; i++) {
            if (prices[i] <= 0) { hasZero = true; break; }
        }
        if (hasZero) return new String[]{"true", "momentum: invalid history (no veto)"};

        if (prices.length < 2) return new String[]{"true", "momentum: no returns (no veto)"};

        double sum = 0;
        int count = prices.length - 1;
        for (int i = 0; i < count; i++) {
            sum += (prices[i + 1] - prices[i]) / prices[i];
        }
        double meanRet = sum / count;

        if (meanRet <= 0) {
            return new String[]{"false", String.format("momentum: mean return %.4f <= 0 (flat/collapsing)", meanRet)};
        }
        return new String[]{"true", String.format("momentum: ok (mean return %.4f)", meanRet)};
    }
}
