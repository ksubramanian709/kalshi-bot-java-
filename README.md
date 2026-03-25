# kalshi-bot (Java)

Event-driven prediction market paper-trading bot for [Kalshi](https://kalshi.com).
$100k mock portfolio, position sizing, P/L tracking. No real trades executed.

Java 17 port of the Python `kalshi-bot` — identical behavior, env vars, output format, and strategy.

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
java -jar target/kalshi-bot-1.0-SNAPSHOT.jar
```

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
| `KALSHI_FULL_MARKET_UNIVERSE` | `0` | `1` to paginate all open markets |
| `KALSHI_MARKETS_STATUS` | `open` | Market status filter (empty = any) |
| `KALSHI_MARKETS_MAX_PAGES` | `500` | Max pages for full pagination |
| `KALSHI_MARKETS_PAGE_DELAY_SEC` | `0.25` | Delay between pages |
| `KALSHI_MARKETS_FETCH_QUIET` | `0` | `1` to suppress market fetch logs |
| `KALSHI_HOUSEKEEPING_SEC` | `300` | Housekeeping interval in WS mode |
| `KALSHI_CYCLE_SEC` | `60` | Poll mode cycle interval |
| `KALSHI_VALUE_PRINT_SEC` | `45` | Live value line interval |
| `KALSHI_TICKER_COOLDOWN_SEC` | `5` | Per-ticker buy cooldown |
| `KALSHI_MIN_PRICE_DELTA_CENTS` | `1` | Min price move to re-evaluate |
| `KALSHI_MOMENTUM_WINDOW` | `20` | Momentum rolling window size |
| `KALSHI_MOMENTUM_MIN_SAMPLES` | `4` | Min samples before momentum filter |
| `KALSHI_MOMENTUM_REQUIRE_HISTORY` | `0` | `1` to block buys until enough history |

## Strategy

Buy YES when:
- Implied probability 60–85%
- Market closes within 30 days
- Momentum filter passes (positive mean step-return)

Position sizing: 2% of portfolio base, adjusted by probability and time factors, capped at 5%.
20% cash reserve, 15% max per series.

## Data files

- `data/portfolio.json` — current portfolio state (not committed)
- `data/trades.csv` — trade log (committed)

## Project structure

```
src/main/java/com/kalshi/bot/
├── Main.java            CLI + orchestration
├── KalshiClient.java    REST client with retry
├── KalshiAuth.java      PSS-SHA256 WebSocket auth
├── KalshiWebSocket.java Ticker stream
├── Strategy.java        Buy signal logic
├── Signal.java          Signal record
├── Portfolio.java       State, sizing, P/L
├── Position.java        Position record
├── Momentum.java        Rolling price filter
├── TradeLogger.java     CSV logging
└── NewsFetcher.java     RSS headlines
```
