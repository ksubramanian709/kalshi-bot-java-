package com.kalshi.bot;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

@Command(name = "kalshi-bot", mixinStandardHelpOptions = true,
        description = "Event-driven prediction market paper-trading MVP. "
                + "WebSocket mode uses sharded ticker workers (see KALSHI_FEED_WORKERS); --poll is single-threaded.")
public class Main implements Runnable {

    /** Used only when {@code KALSHI_FAST_MARKET_SUBSET=1} (dev / smoke); default is full open universe. */
    private static final String[] SERIES_TO_SCAN = {"KXNBAGAME", "KXUCLGAME", "KXUCL", null};
    private static final double DEFAULT_HOUSEKEEPING_SEC = 300.0;
    private static final double DEFAULT_POLL_INTERVAL_SEC = 60.0;
    private static final double DEFAULT_VALUE_PRINT_SEC = 45.0;
    private static final int TICKER_QUEUE_MAX = 10_000;
    private static final double DEFAULT_TICKER_COOLDOWN_SEC = 5.0;
    private static final int DEFAULT_MIN_PRICE_DELTA_CENTS = 1;
    private static final int FEED_WORKERS_MAX = 32;

    @Option(names = "--once", description = "Run one cycle then exit")
    boolean once;

    @Option(names = "--reset", description = "Reset portfolio to $100k")
    boolean reset;

    @Option(names = "--poll", description = "REST-only polling (no API keys)")
    boolean poll;

    @Option(names = "--interval", description = "Cycle interval in seconds")
    Double interval;

    @Option(names = "--ticker-cooldown", description = "Min seconds between buy checks per ticker (default 5)")
    Double tickerCooldown;

    @Option(names = "--min-price-delta", description = "Min YES ask change (cents) to re-run strategy (default 1)")
    Integer minPriceDelta;

    @Option(names = "--value-interval", description = "Seconds between [value] lines (default 45, 0 = off)")
    Double valueInterval;

    // ── Shared state ──────────────────────────────────────────────────

    private final Map<String, Map<String, Object>> marketCache = new ConcurrentHashMap<>();
    private final Set<String> universeTickers = ConcurrentHashMap.newKeySet();
    /** Feed workers + housekeeping: readers for ticker path; writer for full REST refresh cycles. */
    private final ReentrantReadWriteLock marketDataLock = new ReentrantReadWriteLock(true);
    /** Serializes portfolio load / save / buys (workers and runRestCycle). */
    private final Lock portfolioLock = new ReentrantLock();

    private static int feedWorkerCount() {
        int fallback = Math.max(2, Runtime.getRuntime().availableProcessors() / 2);
        String raw = KalshiClient.env("KALSHI_FEED_WORKERS");
        if (raw == null || raw.isBlank()) return fallback;
        try {
            int n = Integer.parseInt(raw.trim());
            return Math.min(FEED_WORKERS_MAX, Math.max(1, n));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // ── Entry point ───────────────────────────────────────────────────

    public static void main(String[] args) {
        int exitCode = new CommandLine(new Main()).execute(args);
        System.exit(exitCode);
    }

    @Override
    public void run() {
        if (reset) {
            try { Files.deleteIfExists(Portfolio.PORTFOLIO_FILE); } catch (Exception ignored) {}
            System.out.println("Portfolio reset to $100,000");
        }

        System.out.println("Paper-trading MVP — $100k portfolio, position sizing");
        System.out.println("Strategy: Buy YES when 60-85% prob, <30 days | 2-5% per trade");
        Portfolio.printPortfolioStartupStatus();
        System.out.println("State saves after each cycle / buy; only `--reset` wipes it.");

        if (poll) {
            double intv = interval != null ? interval
                    : Double.parseDouble(KalshiClient.envOr("KALSHI_CYCLE_SEC", String.valueOf(DEFAULT_POLL_INTERVAL_SEC)));
            runPollMode(intv);
            return;
        }

        if (once) {
            Map<String, String> headers = KalshiAuth.buildWebSocketHeaders();
            if (headers == null) { credentialsHint(); return; }
            runRestCycle(true);
            return;
        }

        double cooldown = tickerCooldown != null ? tickerCooldown
                : Double.parseDouble(KalshiClient.envOr("KALSHI_TICKER_COOLDOWN_SEC", String.valueOf(DEFAULT_TICKER_COOLDOWN_SEC)));
        int minDelta = minPriceDelta != null ? minPriceDelta
                : Integer.parseInt(KalshiClient.envOr("KALSHI_MIN_PRICE_DELTA_CENTS", String.valueOf(DEFAULT_MIN_PRICE_DELTA_CENTS)));
        double hk = interval != null ? interval
                : Double.parseDouble(KalshiClient.envOr("KALSHI_HOUSEKEEPING_SEC",
                KalshiClient.envOr("KALSHI_CYCLE_SEC", String.valueOf(DEFAULT_HOUSEKEEPING_SEC))));
        double vprint = valueInterval != null ? valueInterval
                : Double.parseDouble(KalshiClient.envOr("KALSHI_VALUE_PRINT_SEC", String.valueOf(DEFAULT_VALUE_PRINT_SEC)));

        runWebSocketMode(hk, Math.max(0.5, cooldown), Math.max(1, minDelta), vprint);
    }

    // ── Market fetching ───────────────────────────────────────────────

    private static String marketsStatusForApi() {
        String raw = KalshiClient.envOr("KALSHI_MARKETS_STATUS", "open");
        return raw.strip().isEmpty() ? null : raw.strip();
    }

    /** Small series slice for quick runs; default is full pagination over all open markets. */
    private static boolean useFastMarketSubset() {
        String v = KalshiClient.envOr("KALSHI_FAST_MARKET_SUBSET", "").toLowerCase();
        return v.equals("1") || v.equals("true") || v.equals("yes");
    }

    /**
     * Kalshi {@code mve_filter}: {@code exclude} drops multivariate combo markets; {@code null} = omit query param.
     */
    private static String mveFilterForFetch() {
        String v = KalshiClient.envOr("KALSHI_MVE_FILTER", "exclude").strip().toLowerCase();
        if (v.isEmpty() || v.equals("none") || v.equals("omit")) return null;
        if (v.equals("only") || v.equals("exclude")) return v;
        return "exclude";
    }

    private static List<Map<String, Object>> fetchUniqueMarkets() {
        String mve = mveFilterForFetch();
        List<Map<String, Object>> allMarkets;
        if (useFastMarketSubset()) {
            System.out.println("[markets] Fast subset (KALSHI_FAST_MARKET_SUBSET=1): SERIES_TO_SCAN + open slice.");
            System.out.flush();
            allMarkets = new ArrayList<>();
            for (String series : SERIES_TO_SCAN) {
                List<Map<String, Object>> chunk = series != null
                        ? KalshiClient.getMarkets(100, "open", series, mve)
                        : KalshiClient.getMarkets(200, "open", null, mve);
                allMarkets.addAll(chunk);
            }
        } else {
            String mveLabel = mve != null ? mve : "off";
            System.out.printf("[markets] Full open universe (paginated), binary YES/NO only, mve_filter=%s.%n", mveLabel);
            System.out.println("[markets] Set KALSHI_FAST_MARKET_SUBSET=1 for a small dev slice instead.");
            System.out.flush();
            allMarkets = KalshiClient.getAllMarkets(marketsStatusForApi(), mve);
        }

        Set<String> seen = new LinkedHashSet<>();
        List<Map<String, Object>> unique = new ArrayList<>();
        int skippedNonBinary = 0;
        for (Map<String, Object> m : allMarkets) {
            String t = (String) m.get("ticker");
            if (t == null || !seen.add(t)) continue;
            if (!KalshiClient.isBinaryMarket(m)) {
                skippedNonBinary++;
                continue;
            }
            unique.add(m);
        }
        if (skippedNonBinary > 0) {
            System.out.printf("[markets] Kept %d binary markets; skipped %d non-binary (e.g. scalar O/U).%n",
                    unique.size(), skippedNonBinary);
            System.out.flush();
        }
        return unique;
    }

    // ── Cache helpers ─────────────────────────────────────────────────

    static void applyTickerToCache(Map<String, Object> msg, Map<String, Map<String, Object>> cache) {
        String t = (String) msg.get("market_ticker");
        if (t == null || !cache.containsKey(t)) return;
        Map<String, Object> m = cache.get(t);
        for (String field : new String[]{"yes_ask_dollars", "yes_bid_dollars"}) {
            Object v = msg.get(field);
            if (v == null || v.toString().isEmpty()) continue;
            try {
                m.put(field, Double.parseDouble(v.toString()));
            } catch (NumberFormatException ignored) {}
        }
    }

    private Map<String, Integer> priceMapForSummary(Map<String, Object> state, List<Map<String, Object>> unique) {
        Map<String, Integer> priceMap = new LinkedHashMap<>();
        for (Map<String, Object> m : unique) {
            String t = (String) m.get("ticker");
            if (t == null) continue;
            Map<String, Object> mkt = marketCache.getOrDefault(t, m);
            Integer p = KalshiClient.getYesProbability(mkt);
            if (p != null) priceMap.put(t, p);
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> positions = (List<Map<String, Object>>) state.getOrDefault("positions", List.of());
        for (Map<String, Object> pos : positions) {
            String t = (String) pos.getOrDefault("ticker", "");
            if (t.isEmpty() || priceMap.containsKey(t)) continue;
            Map<String, Object> mkt = marketCache.containsKey(t) ? marketCache.get(t) : KalshiClient.getMarket(t);
            if (mkt != null) {
                Integer pr = KalshiClient.getYesProbability(mkt);
                if (pr != null) priceMap.put(t, pr);
            }
        }
        return priceMap;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Integer> priceMapForOpenPositions(Map<String, Object> state) {
        Map<String, Integer> priceMap = new LinkedHashMap<>();
        List<Map<String, Object>> positions = (List<Map<String, Object>>) state.getOrDefault("positions", List.of());
        for (Map<String, Object> pos : positions) {
            String t = (String) pos.getOrDefault("ticker", "");
            if (t.isEmpty()) continue;
            Map<String, Object> mkt = marketCache.containsKey(t) ? marketCache.get(t) : KalshiClient.getMarket(t);
            if (mkt != null) {
                Integer pr = KalshiClient.getYesProbability(mkt);
                if (pr != null) priceMap.put(t, pr);
            }
        }
        return priceMap;
    }

    private void printLivePortfolioLine(Map<String, Object> state) {
        marketDataLock.readLock().lock();
        try {
            Map<String, Integer> priceMap = priceMapForOpenPositions(state);
            double[] pnl = Portfolio.computeUnrealizedPnl(state, priceMap);
            double unrealized = pnl[0], portValue = pnl[1];
            double realized = Portfolio.getDouble(state, "realized_pnl");
            double totalPnl = realized + unrealized;
            double pct = Portfolio.STARTING_BALANCE != 0 ? 100 * (portValue - Portfolio.STARTING_BALANCE) / Portfolio.STARTING_BALANCE : 0;
            @SuppressWarnings("unchecked")
            int npos = ((List<?>) state.getOrDefault("positions", List.of())).size();
            System.out.printf("[value] Portfolio $%,.2f | Cash $%,.2f | P/L $%+,.2f (%+.2f%%) | Unreal $%+,.2f | Real $%+,.2f | Open %d%n",
                    portValue, Portfolio.getDouble(state, "cash_balance"), totalPnl, pct, unrealized, realized, npos);
            System.out.flush();
        } finally {
            marketDataLock.readLock().unlock();
        }
    }

    // ── Buy logic ─────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private Object[] scanAndExecuteBuys(Map<String, Object> state, List<Map<String, Object>> unique) {
        int buyCount = 0;
        Set<String> existing = new HashSet<>();
        for (Map<String, Object> p : (List<Map<String, Object>>) state.getOrDefault("positions", List.of())) {
            existing.add((String) p.getOrDefault("ticker", ""));
        }

        for (Map<String, Object> market : unique) {
            String ticker = (String) market.get("ticker");
            if (ticker == null || existing.contains(ticker)) continue;

            Map<String, Object> mkt = marketCache.getOrDefault(ticker, market);
            Signal signal = Strategy.getSignal(mkt);
            Integer yesPrice = KalshiClient.getYesProbability(mkt);
            Integer days = KalshiClient.daysUntilClose(mkt);
            String title = (String) mkt.getOrDefault("title", "");

            if (!"buy".equals(signal.action()) || (yesPrice != null && yesPrice > 85)) continue;

            String[] mom = Momentum.momentumAllowsBuy(ticker);
            if ("false".equals(mom[0])) continue;

            double[] sizing = Portfolio.computePositionSize(state, ticker, yesPrice != null ? yesPrice : 60, days);
            double costUsd = sizing[0];
            int contracts = (int) sizing[1];
            if (contracts < 1 || costUsd <= 0) continue;

            state = Portfolio.addPosition(state, ticker, contracts, yesPrice != null ? yesPrice : 60, costUsd, title);
            existing.add(ticker);

            TradeLogger.logSignal("buy", signal.reason() + "; " + mom[1], ticker,
                    yesPrice, days, title, contracts, costUsd, Portfolio.getDouble(state, "cash_balance"));

            String tShort = ticker.length() > 45 ? ticker.substring(0, 45) : ticker;
            System.out.printf("[%s] BUY %d @ %sc = $%.2f | Cash: $%,.2f%n",
                    tShort, contracts, yesPrice, costUsd, Portfolio.getDouble(state, "cash_balance"));
            buyCount++;
        }
        return new Object[]{state, buyCount};
    }

    /**
     * Executes a buy using a market snapshot gathered under {@link #marketDataLock} read lock.
     * Lock order: callers must not hold marketData read lock (avoids blocking housekeeping).
     */
    @SuppressWarnings("unchecked")
    private boolean tryExecuteBuyWithSnapshot(String ticker, Map<String, Object> mktSnapshot) {
        portfolioLock.lock();
        try {
            if (!universeTickers.contains(ticker) || !marketCache.containsKey(ticker)) return false;

            Map<String, Object> state = Portfolio.loadPortfolio();
            Set<String> existing = new HashSet<>();
            for (Map<String, Object> p : (List<Map<String, Object>>) state.getOrDefault("positions", List.of())) {
                existing.add((String) p.getOrDefault("ticker", ""));
            }
            if (existing.contains(ticker)) return false;

            Signal signal = Strategy.getSignal(mktSnapshot);
            Integer yesPrice = KalshiClient.getYesProbability(mktSnapshot);
            Integer days = KalshiClient.daysUntilClose(mktSnapshot);
            String title = (String) mktSnapshot.getOrDefault("title", "");

            if (!"buy".equals(signal.action()) || (yesPrice != null && yesPrice > 85)) return false;

            String[] mom = Momentum.momentumAllowsBuy(ticker);
            if ("false".equals(mom[0])) return false;

            double[] sizing = Portfolio.computePositionSize(state, ticker, yesPrice != null ? yesPrice : 60, days);
            double costUsd = sizing[0];
            int contracts = (int) sizing[1];
            if (contracts < 1 || costUsd <= 0) return false;

            state = Portfolio.addPosition(state, ticker, contracts, yesPrice != null ? yesPrice : 60, costUsd, title);
            Portfolio.savePortfolio(state);

            TradeLogger.logSignal("buy", signal.reason() + "; " + mom[1], ticker,
                    yesPrice, days, title, contracts, costUsd, Portfolio.getDouble(state, "cash_balance"));

            String tShort = ticker.length() > 45 ? ticker.substring(0, 45) : ticker;
            System.out.printf("[%s] BUY %d @ %sc = $%.2f | Cash: $%,.2f%n",
                    tShort, contracts, yesPrice, costUsd, Portfolio.getDouble(state, "cash_balance"));
            return true;
        } finally {
            portfolioLock.unlock();
        }
    }

    // ── REST cycle ────────────────────────────────────────────────────

    /**
     * Settle positions and persist, refresh market cache under write lock (blocks feed readers briefly),
     * then load, optional buy scan, save, and print — all portfolio file access serialized with workers via {@link #portfolioLock}.
     */
    @SuppressWarnings("unchecked")
    private void runRestCycle(boolean scanBuys) {
        Map<String, Object> state;

        portfolioLock.lock();
        try {
            state = Portfolio.loadPortfolio();
            Object[] settled = Portfolio.settlePositions(state, KalshiClient::getMarket);
            state = (Map<String, Object>) settled[0];
            List<Map<String, Object>> settledLog = (List<Map<String, Object>>) settled[1];
            for (Map<String, Object> s : settledLog) {
                String ticker = (String) s.get("ticker");
                String result = (String) s.get("result");
                int contracts = ((Number) s.get("contracts")).intValue();
                double costUsd = ((Number) s.get("cost_usd")).doubleValue();
                double payout = ((Number) s.get("payout")).doubleValue();
                double pnl = ((Number) s.get("pnl")).doubleValue();
                String marketTitle = (String) s.getOrDefault("market_title", "");
                TradeLogger.logSettlement(ticker, result, contracts, costUsd, payout, pnl,
                        Portfolio.getDouble(state, "cash_balance"), marketTitle);
                String tShort = ticker.length() > 45 ? ticker.substring(0, 45) : ticker;
                System.out.printf("[SETTLED] %s %s | P/L $%+,.2f | Cash: $%,.2f%n",
                        tShort, result.toUpperCase(), pnl, Portfolio.getDouble(state, "cash_balance"));
            }
            Portfolio.savePortfolio(state);
        } finally {
            portfolioLock.unlock();
        }

        List<Map<String, Object>> unique = fetchUniqueMarkets();

        marketDataLock.writeLock().lock();
        try {
            universeTickers.clear();
            for (Map<String, Object> m : unique) {
                String t = (String) m.get("ticker");
                if (t != null) universeTickers.add(t);
            }
            for (Map<String, Object> m : unique) {
                String t = (String) m.get("ticker");
                if (t != null) {
                    marketCache.put(t, m);
                    Momentum.recordPriceSample(t, KalshiClient.getYesProbability(m));
                }
            }
        } finally {
            marketDataLock.writeLock().unlock();
        }

        int buyCount = 0;
        portfolioLock.lock();
        try {
            state = Portfolio.loadPortfolio();
            if (scanBuys) {
                Object[] result = scanAndExecuteBuys(state, unique);
                state = (Map<String, Object>) result[0];
                buyCount = (int) result[1];
            }
            Portfolio.savePortfolio(state);
        } finally {
            portfolioLock.unlock();
        }

        marketDataLock.readLock().lock();
        try {
            Map<String, Integer> priceMap = priceMapForSummary(state, unique);
            double[] pnlArr = Portfolio.computeUnrealizedPnl(state, priceMap);
            double unrealized = pnlArr[0], portValue = pnlArr[1];
            double realized = Portfolio.getDouble(state, "realized_pnl");
            double totalPnl = realized + unrealized;
            double pctReturn = Portfolio.STARTING_BALANCE != 0 ? 100 * (portValue - Portfolio.STARTING_BALANCE) / Portfolio.STARTING_BALANCE : 0;

            System.out.println("---");
            System.out.printf("Portfolio: $%,.2f | Cash: $%,.2f | Invested: $%,.2f%n",
                    portValue, Portfolio.getDouble(state, "cash_balance"), Portfolio.getDouble(state, "total_invested"));
            System.out.printf("P/L: $%+,.2f (%+.2f%%) | Realized: $%+,.2f | Unrealized: $%+,.2f | Trades: %d%n",
                    totalPnl, pctReturn, realized, unrealized, (int) Portfolio.getDouble(state, "trade_count"));

            List<Map<String, Object>> positions = (List<Map<String, Object>>) state.getOrDefault("positions", List.of());
            if (!positions.isEmpty()) {
                System.out.printf("Open positions (%d):%n", positions.size());
                for (Map<String, Object> p : positions) {
                    String t = (String) p.getOrDefault("ticker", "?");
                    String title = (String) p.getOrDefault("market_title", "");
                    if (title.length() > 50) title = title.substring(0, 50);
                    int contracts = (int) Portfolio.getDouble(p, "contracts");
                    int entryC = (int) Portfolio.getDouble(p, "entry_price_cents");
                    double cost = Portfolio.getDouble(p, "cost_usd");
                    Integer curC = priceMap.get(t);
                    String tShort = t.length() > 45 ? t.substring(0, 45) : t;
                    if (curC != null) {
                        double curVal = contracts * (curC / 100.0);
                        double posPnl = curVal - cost;
                        System.out.printf("  %s  %s%n", tShort, title);
                        System.out.printf("    %d contracts @ %dc → now %dc | Cost $%,.2f → Val $%,.2f | P/L $%+,.2f%n",
                                contracts, entryC, curC, cost, curVal, posPnl);
                    } else {
                        System.out.printf("  %s  %s%n", tShort, title);
                        System.out.printf("    %d contracts @ %dc | Cost $%,.2f | (no live price)%n",
                                contracts, entryC, cost);
                    }
                }
            }

            if (scanBuys && buyCount == 0) System.out.println("No new buys this cycle");
        } finally {
            marketDataLock.readLock().unlock();
        }
    }

    // ── Poll mode ─────────────────────────────────────────────────────

    private void runPollMode(double intervalSec) {
        System.out.println("REST polling mode (no WebSocket)");
        System.out.printf("Full cycle (including buy scan) every %.0fs%n", intervalSec);
        System.out.println("-".repeat(50));
        while (true) {
            try {
                runRestCycle(true);
            } catch (Exception e) {
                System.out.println("Error: " + e.getMessage());
            }
            if (once) break;
            KalshiClient.sleep(intervalSec);
        }
    }

    // ── WebSocket mode ────────────────────────────────────────────────

    private void runWebSocketMode(double housekeepingInterval, double cooldownSec,
                                   int minDeltaCents, double valuePrintSec) {
        Map<String, String> headers = KalshiAuth.buildWebSocketHeaders();
        if (headers == null) { credentialsHint(); return; }

        int numWorkers = feedWorkerCount();
        List<BlockingQueue<Map<String, Object>>> workerQueues = new ArrayList<>(numWorkers);
        for (int i = 0; i < numWorkers; i++) {
            workerQueues.add(new LinkedBlockingQueue<>(TICKER_QUEUE_MAX));
        }
        Consumer<Map<String, Object>> dispatchTicker = msg -> {
            String t = (String) msg.get("market_ticker");
            if (t == null) return;
            int idx = Math.floorMod(t.hashCode(), numWorkers);
            if (!workerQueues.get(idx).offer(msg)) {
                System.out.println("[feed] shard queue full, dropping ticker event");
                System.out.flush();
            }
        };

        System.out.printf("REST: %s%n", KalshiClient.baseUrl());
        System.out.printf("WebSocket: %s%n", KalshiWebSocket.websocketUrl());
        System.out.printf("Feed workers: %d (set KALSHI_FEED_WORKERS to override)%n", numWorkers);
        System.out.printf("Housekeeping every %.0fs (settle, universe refresh) — buys on ticker events (cooldown %.0fs, min Δ%dc ask)%n",
                housekeepingInterval, cooldownSec, minDeltaCents);
        if (valuePrintSec > 0) {
            System.out.printf("Live value line every %.0fs ([value] uses WebSocket prices when available)%n", valuePrintSec);
        } else {
            System.out.println("Live value line disabled (only full summary on housekeeping)");
        }
        System.out.println("-".repeat(50));

        runRestCycle(true);

        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(3, r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        });

        Thread wsThread = new Thread(() ->
                KalshiWebSocket.streamTickers(dispatchTicker, universeTickers, KalshiAuth::buildWebSocketHeaders),
                "ws-stream");
        wsThread.setDaemon(true);
        wsThread.start();

        for (int i = 0; i < numWorkers; i++) {
            final int workerId = i;
            Thread worker = new Thread(() ->
                    tickerWorkerLoop(workerQueues.get(workerId), cooldownSec, minDeltaCents),
                    "ticker-worker-" + workerId);
            worker.setDaemon(true);
            worker.start();
        }

        scheduler.scheduleAtFixedRate(() -> {
            try {
                runRestCycle(false);
            } catch (Exception e) {
                System.out.printf("[housekeeping] error (will retry next cycle): %s%n", e.getMessage());
                System.out.flush();
            }
        }, (long) housekeepingInterval, (long) housekeepingInterval, TimeUnit.SECONDS);

        if (valuePrintSec > 0) {
            scheduler.scheduleAtFixedRate(() -> {
                try {
                    printLivePortfolioLine(Portfolio.loadPortfolio());
                } catch (Exception e) {
                    System.out.printf("[value] error (will retry): %s%n", e.getMessage());
                    System.out.flush();
                }
            }, (long) valuePrintSec, (long) valuePrintSec, TimeUnit.SECONDS);
        }

        // Block main thread
        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            System.out.println("\nStopped.");
        }
    }

    /**
     * Per-shard consumer: same ticker always hashes to this queue, so ordering per instrument is preserved.
     * Lock order: release {@link #marketDataLock} read lock before taking {@link #portfolioLock} for a buy.
     */
    private void tickerWorkerLoop(BlockingQueue<Map<String, Object>> queue,
                                  double cooldownSec, int minDeltaCents) {
        Map<String, Long> lastEvalMono = new HashMap<>();
        Map<String, Integer> lastYesAskCents = new HashMap<>();

        while (!Thread.currentThread().isInterrupted()) {
            Map<String, Object> msg;
            try {
                msg = queue.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (msg == null) continue;

            String ticker = (String) msg.get("market_ticker");
            if (ticker == null) continue;

            Map<String, Object> snap = null;
            marketDataLock.readLock().lock();
            try {
                if (!marketCache.containsKey(ticker)) continue;

                applyTickerToCache(msg, marketCache);
                Map<String, Object> mkt = marketCache.get(ticker);
                Integer yesPrice = KalshiClient.getYesProbability(mkt);
                if (yesPrice == null) continue;

                Momentum.recordPriceSample(ticker, yesPrice);

                Integer prev = lastYesAskCents.get(ticker);
                if (prev != null && Math.abs(yesPrice - prev) < minDeltaCents) continue;
                lastYesAskCents.put(ticker, yesPrice);

                long now = System.nanoTime();
                Long lastEval = lastEvalMono.get(ticker);
                if (lastEval != null && (now - lastEval) / 1_000_000_000.0 < cooldownSec) continue;
                lastEvalMono.put(ticker, now);

                snap = new HashMap<>(mkt);
            } finally {
                marketDataLock.readLock().unlock();
            }

            if (snap != null) {
                tryExecuteBuyWithSnapshot(ticker, snap);
            }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────

    private static void credentialsHint() {
        String reason = KalshiAuth.websocketAuthFailureReason();
        if (reason != null) {
            System.out.println(reason);
        } else {
            System.out.println("WebSocket mode needs KALSHI_API_KEY_ID and KALSHI_PRIVATE_KEY_PATH (PEM).");
            System.out.println("See https://docs.kalshi.com/getting_started/api_keys");
        }
        System.out.println("Use --poll for REST-only mode without keys.");
    }
}
