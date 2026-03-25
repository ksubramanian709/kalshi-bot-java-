package com.kalshi.bot;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

public class TradeLogger {

    private static final Path TRADES_FILE = Portfolio.DATA_DIR.resolve("trades.csv");
    private static final String[] HEADERS = {
            "timestamp", "ticker", "action", "reason", "yes_price", "days_to_close",
            "contracts", "cost_usd", "balance_after", "market_title"
    };

    private static void ensureFileExists() {
        try {
            Files.createDirectories(Portfolio.DATA_DIR);
            if (!Files.exists(TRADES_FILE)) {
                try (PrintWriter pw = new PrintWriter(new FileWriter(TRADES_FILE.toFile()))) {
                    pw.println(String.join(",", HEADERS));
                }
            }
        } catch (IOException e) {
            System.err.println("Failed to create trades CSV: " + e.getMessage());
        }
    }

    public static void logSettlement(String ticker, String result, int contracts, double costUsd,
                                      double payout, double pnl, double balanceAfter, String marketTitle) {
        ensureFileExists();
        String reason = String.format("%s won, payout $%.2f, P/L $%+.2f", result.toUpperCase(), payout, pnl);
        String[] row = {
                Instant.now().toString(),
                ticker,
                "settle",
                csvEscape(reason.length() > 200 ? reason.substring(0, 200) : reason),
                "", "",
                String.valueOf(contracts),
                String.valueOf(costUsd),
                String.valueOf(balanceAfter),
                csvEscape(marketTitle != null && marketTitle.length() > 100 ? marketTitle.substring(0, 100) : (marketTitle != null ? marketTitle : ""))
        };
        appendRow(row);
    }

    public static void logSignal(String action, String reason, String ticker,
                                  Integer yesPrice, Integer daysToClose, String marketTitle,
                                  int contracts, double costUsd, double balanceAfter) {
        ensureFileExists();
        String[] row = {
                Instant.now().toString(),
                ticker,
                action,
                csvEscape(reason != null && reason.length() > 200 ? reason.substring(0, 200) : (reason != null ? reason : "")),
                yesPrice != null ? String.valueOf(yesPrice) : "",
                daysToClose != null ? String.valueOf(daysToClose) : "",
                contracts > 0 ? String.valueOf(contracts) : "",
                costUsd > 0 ? String.valueOf(costUsd) : "",
                balanceAfter > 0 ? String.valueOf(balanceAfter) : "",
                csvEscape(marketTitle != null && marketTitle.length() > 100 ? marketTitle.substring(0, 100) : (marketTitle != null ? marketTitle : ""))
        };
        appendRow(row);
    }

    private static void appendRow(String[] fields) {
        try (PrintWriter pw = new PrintWriter(new FileWriter(TRADES_FILE.toFile(), true))) {
            pw.println(String.join(",", fields));
        } catch (IOException e) {
            System.err.println("Failed to write trade log: " + e.getMessage());
        }
    }

    private static String csvEscape(String value) {
        if (value == null) return "";
        if (value.contains(",") || value.contains("\"") || value.contains("\n")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }
}
