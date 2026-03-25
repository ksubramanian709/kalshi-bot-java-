# kalshi-bot (Java)

Event-driven prediction market paper-trading bot for [Kalshi](https://kalshi.com).
$100k mock portfolio, position sizing, P/L tracking. No real trades executed.

Java 17 port of the Python `kalshi-bot` — same strategy, env vars, and output shape. **WebSocket mode** adds a **parallel feed backbone**: ticker messages are sharded by `market_ticker` across multiple worker threads so different markets process concurrently; **portfolio file I/O and buys stay serialized** behind one lock. **`--poll`** remains a single-threaded REST loop (no sharded workers).

## Requirements

- **Java 17+** (`java -version`)
- **Maven 3.8+** (`mvn -version`)
- Kalshi API key + PEM private key (for WebSocket mode; not needed for `--poll`)

## Build

```bash
cd kalshi-bot-java
mvn package -q
```

Produces a fat JAR at `target/kalshi-bot-1.0-SNAPSHOT.jar`.

## Run

### WebSocket mode (default — needs API keys)

```bash
export KALSHI_API_KEY_ID="your-key-id"
export KALSHI_PRIVATE_KEY_PATH="$HOME/.config/kalshi/kalshi-private.pem"
# Optional: parallel feed workers (default: max(2, logical_cpus/2), max 32)
# export KALSHI_FEED_WORKERS=8
java -jar target/kalshi-bot-1.0-SNAPSHOT.jar
```

On startup, the line **`Feed workers: N`** confirms how many ticker consumer threads are running.

### Poll mode (REST only, no keys needed)

```bash
java -jar target/kalshi-bot-1.0-SNAPSHOT.jar --poll
```

### Common flags

```
--once                Run one cycle then exit
--reset               Reset portfolio to $100k
--poll                REST-only polling (no WebSocket)
--interval <sec>      Poll: cycle seconds; WS: housekeeping interval (default 300)
--ticker-cooldown <s> Min seconds between buy checks per ticker (default 5)
--min-price-delta <c> Min YES ask change in cents to trigger buy check (default 1)
--value-interval <s>  Live portfolio line interval (default 45; 0 = off)
```

## Environment variables

| Variable | Default | Description |
|----------|---------|-------------|
| `KALSHI_API_KEY_ID` | — | API key for WebSocket auth |
| `KALSHI_PRIVATE_KEY_PATH` | — | Path to PEM private key |
| `KALSHI_USE_DEMO` | — | Set to `1` for demo API |
| `KALSHI_REST_URL` | production | Override REST base URL |
| `KALSHI_WS_URL` | production | Override WebSocket URL |
| `KALSHI_FAST_MARKET_SUBSET` | `0` | `1` for a small NBA/UCL slice (quick dev runs only) |
| `KALSHI_MVE_FILTER` | `exclude` | Kalshi `mve_filter`: `exclude` = no multivariate combos; `only` / `none` / `omit` |
| `KALSHI_MARKETS_STATUS` | `open` | Market status filter (empty = any) |
| `KALSHI_MARKETS_MAX_PAGES` | `500` | Max pages for full pagination |
| `KALSHI_MARKETS_PAGE_DELAY_SEC` | `0.25` | Delay between pages |
| `KALSHI_MARKETS_FETCH_QUIET` | `0` | `1` to suppress market fetch logs |
| `KALSHI_HOUSEKEEPING_SEC` | `300` | Housekeeping interval in WS mode |
| `KALSHI_CYCLE_SEC` | `60` | Poll mode cycle interval |
| `KALSHI_VALUE_PRINT_SEC` | `45` | Live value line interval |
| `KALSHI_TICKER_COOLDOWN_SEC` | `5` | Per-ticker buy cooldown |
| `KALSHI_MIN_PRICE_DELTA_CENTS` | `1` | Min price move to re-evaluate |
| `KALSHI_FEED_WORKERS` | `max(2, cpus/2)` | WebSocket mode: sharded ticker worker threads (clamped 1–32) |
| `KALSHI_MOMENTUM_WINDOW` | `20` | Momentum rolling window size |
| `KALSHI_MOMENTUM_MIN_SAMPLES` | `4` | Min samples before momentum filter |
| `KALSHI_MOMENTUM_REQUIRE_HISTORY` | `0` | `1` to block buys until enough history |

## Market universe (default)

- **All open markets**, paginated (up to `KALSHI_MARKETS_MAX_PAGES` × page size). Slow on first load; use `KALSHI_FAST_MARKET_SUBSET=1` for a tiny slice when testing.
- **Binary YES/NO only** (`market_type == binary` from the API). **Scalar** markets (threshold / over–under style, e.g. player points lines) are **skipped** — same idea as trading “will Trump say X?” moneylines, not stat props.
- **Multivariate combos** excluded by default via `mve_filter=exclude` on `/markets` (override with `KALSHI_MVE_FILTER`).

## Strategy

Buy YES on **binary** markets when:
- Implied probability 60–85%
- Market closes within 30 days
- Momentum filter passes (positive mean step-return)

Position sizing: 2% of portfolio base, adjusted by probability and time factors, capped at 5%.
20% cash reserve, 15% max per series.

## Concurrency (WebSocket mode)

| Piece | Role |
|-------|------|
| **`ws-stream`** | Single thread: reads WebSocket, dispatches each ticker message to one of **N** bounded queues by `floorMod(ticker.hashCode(), N)`. |
| **`ticker-worker-0` … `ticker-worker-(N-1)`** | Each drains its queue: applies ticks to `marketCache`, momentum / cooldown / min-delta checks, then may request a buy using a **snapshot** of the market row. **Per-ticker ordering** is preserved because a given ticker always maps to the same worker. |
| **`marketDataLock`** (`ReentrantReadWriteLock`) | Workers take **read** locks on the hot path. **Housekeeping** (`runRestCycle`) takes a **write** lock while refreshing `universeTickers` and bulk `marketCache` updates so REST refresh does not race WebSocket merges. |
| **`portfolioLock`** | Serializes `Portfolio.loadPortfolio` / `savePortfolio` and buy execution so concurrent workers cannot corrupt `data/portfolio.json`. |

Housekeeping still pauses feed **readers** briefly while the write lock is held; buys never hold the market-data read lock during disk I/O.

## Data files

- `data/portfolio.json` — current portfolio state (not committed)
- `data/trades.csv` — trade log (committed)

## Project structure

```
src/main/java/com/kalshi/bot/
├── Main.java            CLI, sharded feed workers, locks, REST cycles
├── KalshiClient.java    REST client with retry
├── KalshiAuth.java      PSS-SHA256 WebSocket auth
├── KalshiWebSocket.java Ticker stream; dispatches to a Consumer per message
├── Strategy.java        Buy signal logic
├── Signal.java          Signal record
├── Portfolio.java       State, sizing, P/L
├── Position.java        Position record
├── Momentum.java        Rolling price filter
├── TradeLogger.java     CSV logging
└── NewsFetcher.java     RSS headlines
```
