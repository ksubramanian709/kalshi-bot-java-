package com.kalshi.bot;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;

public class Portfolio {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final Path PKG_ROOT = Path.of(System.getProperty("user.dir"));
    public static final Path DATA_DIR = PKG_ROOT.resolve("data");
    public static final Path PORTFOLIO_FILE = DATA_DIR.resolve("portfolio.json");

    public static final double STARTING_BALANCE = 100_000.0;

    private static final double BASE_POSITION_PCT = 0.02;
    private static final double MIN_POSITION_PCT = 0.005;
    private static final double MAX_POSITION_PCT = 0.05;
    private static final double MIN_CASH_RESERVE_PCT = 0.20;
    private static final double MAX_SERIES_EXPOSURE_PCT = 0.15;

    // ── Series extraction ─────────────────────────────────────────────

    public static String seriesFromTicker(String ticker) {
        if (ticker != null && ticker.contains("-")) return ticker.split("-")[0];
        return "OTHER";
    }

    // ── Position sizing factors ───────────────────────────────────────

    private static double probabilityFactor(int yesPrice) {
        if (yesPrice >= 85) return 1.1;
        if (yesPrice >= 70) return 1.0;
        if (yesPrice >= 60) return 0.85;
        return 0.8;
    }

    private static double timeFactor(Integer daysToClose) {
        if (daysToClose == null) return 0.9;
        if (daysToClose < 5) return 0.7;
        if (daysToClose <= 21) return 1.0;
        return 0.9;
    }

    // ── Load / Save ───────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public static Map<String, Object> loadPortfolio() {
        try { Files.createDirectories(DATA_DIR); } catch (IOException ignored) {}
        if (!Files.exists(PORTFOLIO_FILE)) {
            Map<String, Object> fresh = new LinkedHashMap<>();
            fresh.put("cash_balance", STARTING_BALANCE);
            fresh.put("positions", new ArrayList<>());
            fresh.put("total_invested", 0.0);
            fresh.put("realized_pnl", 0.0);
            fresh.put("trade_count", 0.0);
            return fresh;
        }
        try {
            String json = Files.readString(PORTFOLIO_FILE);
            return GSON.fromJson(json, new TypeToken<Map<String, Object>>() {}.getType());
        } catch (IOException e) {
            throw new RuntimeException("Failed to read portfolio", e);
        }
    }

    public static void savePortfolio(Map<String, Object> state) {
        try {
            Files.createDirectories(DATA_DIR);
            Files.writeString(PORTFOLIO_FILE, GSON.toJson(state));
        } catch (IOException e) {
            throw new RuntimeException("Failed to save portfolio", e);
        }
    }

    // ── Startup status ────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public static void printPortfolioStartupStatus() {
        if (!Files.exists(PORTFOLIO_FILE)) {
            System.out.printf("No saved portfolio file — starting paper cash $%,.0f (state will save to %s)%n",
                    STARTING_BALANCE, PORTFOLIO_FILE);
            return;
        }
        Map<String, Object> state = loadPortfolio();
        List<?> positions = (List<?>) state.getOrDefault("positions", List.of());
        double cash = getDouble(state, "cash_balance");
        int tradeCount = (int) getDouble(state, "trade_count");
        System.out.printf("Resuming saved portfolio — cash $%,.2f, %d open position(s), trades logged: %d (%s)%n",
                cash, positions.size(), tradeCount, PORTFOLIO_FILE);
    }

    // ── Position sizing ───────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public static double[] computePositionSize(Map<String, Object> state, String ticker,
                                                int yesPrice, Integer daysToClose) {
        double cash = getDouble(state, "cash_balance");
        double totalValue = cash + getDouble(state, "total_invested");
        double reserve = totalValue * MIN_CASH_RESERVE_PCT;
        double spendable = Math.max(0, cash - reserve);

        if (spendable < 10) return new double[]{0, 0};

        double basePct = BASE_POSITION_PCT * probabilityFactor(yesPrice) * timeFactor(daysToClose);
        basePct = Math.max(MIN_POSITION_PCT, Math.min(MAX_POSITION_PCT, basePct));

        double usdToSpend = totalValue * basePct;
        usdToSpend = Math.min(usdToSpend, spendable);

        String series = seriesFromTicker(ticker);
        double seriesExposure = 0;
        List<Map<String, Object>> positions = (List<Map<String, Object>>) state.getOrDefault("positions", List.of());
        for (Map<String, Object> p : positions) {
            String pt = (String) p.getOrDefault("ticker", "");
            if (seriesFromTicker(pt).equals(series)) {
                seriesExposure += getDouble(p, "cost_usd");
            }
        }
        double maxSeries = totalValue * MAX_SERIES_EXPOSURE_PCT;
        if (seriesExposure >= maxSeries) return new double[]{0, 0};
        usdToSpend = Math.min(usdToSpend, maxSeries - seriesExposure);

        double pricePerContract = yesPrice / 100.0;
        if (pricePerContract <= 0) return new double[]{0, 0};
        int contracts = (int) (usdToSpend / pricePerContract);
        if (contracts < 1) return new double[]{0, 0};

        double actualCost = Math.round(contracts * pricePerContract * 100.0) / 100.0;
        return new double[]{actualCost, contracts};
    }

    // ── Add position ──────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public static Map<String, Object> addPosition(Map<String, Object> state, String ticker,
                                                    int contracts, int entryPriceCents,
                                                    double costUsd, String marketTitle) {
        state = new LinkedHashMap<>(state);
        List<Map<String, Object>> positions = new ArrayList<>(
                (List<Map<String, Object>>) state.getOrDefault("positions", List.of()));

        Map<String, Object> pos = new LinkedHashMap<>();
        pos.put("ticker", ticker);
        pos.put("contracts", (double) contracts);
        pos.put("entry_price_cents", (double) entryPriceCents);
        pos.put("cost_usd", costUsd);
        pos.put("entry_time", Instant.now().toString());
        String title = marketTitle != null && marketTitle.length() > 80 ? marketTitle.substring(0, 80) : marketTitle;
        pos.put("market_title", title != null ? title : "");
        pos.put("series_ticker", seriesFromTicker(ticker));
        positions.add(pos);

        state.put("positions", positions);
        state.put("cash_balance", round2(getDouble(state, "cash_balance") - costUsd));
        state.put("total_invested", round2(getDouble(state, "total_invested") + costUsd));
        state.put("trade_count", getDouble(state, "trade_count") + 1);
        return state;
    }

    // ── Settlement ────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public static Object[] settlePositions(Map<String, Object> state,
                                            Function<String, Map<String, Object>> getMarketFn) {
        state = new LinkedHashMap<>(state);
        List<Map<String, Object>> positions = new ArrayList<>(
                (List<Map<String, Object>>) state.getOrDefault("positions", List.of()));
        List<Map<String, Object>> settledLog = new ArrayList<>();
        List<Integer> toRemove = new ArrayList<>();

        for (int i = 0; i < positions.size(); i++) {
            Map<String, Object> p = positions.get(i);
            String ticker = (String) p.getOrDefault("ticker", "");
            if (ticker.isEmpty()) continue;
            int contracts = (int) getDouble(p, "contracts");
            double costUsd = getDouble(p, "cost_usd");
            String marketTitle = (String) p.getOrDefault("market_title", "");

            Map<String, Object> market = getMarketFn.apply(ticker);
            if (market == null) continue;
            String result = KalshiClient.getSettlementResult(market);
            if (result == null) continue;

            double payout = result.equals("yes") ? contracts * 1.0 : 0.0;
            double pnl = payout - costUsd;

            state.put("cash_balance", round2(getDouble(state, "cash_balance") + payout));
            state.put("total_invested", round2(getDouble(state, "total_invested") - costUsd));
            state.put("realized_pnl", round2(getDouble(state, "realized_pnl") + pnl));
            toRemove.add(i);

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("ticker", ticker);
            entry.put("contracts", contracts);
            entry.put("cost_usd", costUsd);
            entry.put("result", result);
            entry.put("payout", payout);
            entry.put("pnl", pnl);
            entry.put("market_title", marketTitle);
            settledLog.add(entry);
        }

        for (int i = toRemove.size() - 1; i >= 0; i--) {
            positions.remove((int) toRemove.get(i));
        }
        state.put("positions", positions);
        return new Object[]{state, settledLog};
    }

    // ── Unrealized P/L ────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public static double[] computeUnrealizedPnl(Map<String, Object> state, Map<String, Integer> prices) {
        double totalCost = 0;
        double totalValue = 0;
        List<Map<String, Object>> positions = (List<Map<String, Object>>) state.getOrDefault("positions", List.of());
        for (Map<String, Object> p : positions) {
            String ticker = (String) p.getOrDefault("ticker", "");
            double cost = getDouble(p, "cost_usd");
            int contracts = (int) getDouble(p, "contracts");
            totalCost += cost;
            if (prices.containsKey(ticker)) {
                totalValue += contracts * (prices.get(ticker) / 100.0);
            } else {
                totalValue += cost;
            }
        }
        double unrealized = round2(totalValue - totalCost);
        double portfolioValue = round2(getDouble(state, "cash_balance") + totalValue);
        return new double[]{unrealized, portfolioValue};
    }

    // ── Helpers ───────────────────────────────────────────────────────

    public static double getDouble(Map<String, Object> map, String key) {
        Object v = map.get(key);
        if (v == null) return 0;
        if (v instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return 0; }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
