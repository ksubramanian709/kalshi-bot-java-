package com.kalshi.bot;

public record Position(
        String ticker,
        int contracts,
        int entryPriceCents,
        double costUsd,
        String entryTime,
        String marketTitle,
        String seriesTicker
) {
}
