package com.satyam.trading2.websocket;

import com.satyam.trading2.application.dto.PositionDto;
import com.satyam.trading2.datamodel.*;
import com.satyam.trading2.helpers.LatestPriceHelper;
import com.satyam.trading2.infrastructure.messaging.BroadcastService;
import com.satyam.trading2.service.*;
import com.satyam.trading2.strategy.StrategyEngine;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import com.zerodhatech.ticker.KiteTicker;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;

import static com.satyam.trading2.datamodel.Nifty500Stocks.getInstrumentFromToken;
import static com.satyam.trading2.datamodel.Position.PositionType.HOLDING;
import static com.satyam.trading2.helpers.LatestPriceHelper.getLatestPrice;

@Service
@RequiredArgsConstructor
public class WebSocketService {

    private final CandleAggregator candleAggregator;
    private final MarketContextBuilder marketContextBuilder;
    private final StrategyEngine strategyEngine;
    private final ExecutionEngine executionEngine;
    private final BroadcastService broadcastService;


    public void startTicker(String apiKey, String accessToken) {

        KiteTicker ticker = new KiteTicker(accessToken, apiKey);

        ticker.setOnConnectedListener(() -> {
            System.out.println("Connected");

            ArrayList<Long> tokens =
                    new ArrayList<>(Nifty500Stocks.Nifty500tokenToInstrument.keySet());

            ticker.subscribe(tokens);
            ticker.setMode(tokens, KiteTicker.modeFull);
        });

        ticker.setOnTickerArrivalListener(ticks -> {
            ticks.parallelStream().forEach(tick -> {
                Instrument instrument = getInstrumentFromToken(tick.getInstrumentToken());
                String symbol = instrument.getTradingSymbol();
                Nifty500Stocks.tradingSymbols.add(symbol);
                if (symbol == null) return;

                double price = tick.getLastTradedPrice();
                try {
                    updatePriceEverywhere(symbol, price);

                    candleAggregator.onTick(symbol, price);

                    MarketContext ctx = marketContextBuilder.build(symbol);
                    if (ctx == null) return;

                    List<TradeSignal> signals = strategyEngine.evaluate(ctx);

                    if (signals != null && !signals.isEmpty()) {
                        for (TradeSignal signal : signals) {
                            executionEngine.processSignal(signal);
                        }
                    }
                } catch (Exception e) {
                    // Log but don't crash the tick processing
                    System.out.println("❌ Error processing tick for " + symbol + ": " + Arrays.toString(e.getStackTrace()));
                }
            });
        });

        ticker.connect();
    }

    private void updatePriceEverywhere(String symbol, double price) {
        LatestPriceHelper.updatePrice(symbol, price);
        StockSelectionService.updateLtp(symbol, price);
        TickWindow.addTickWindow(symbol, price);
        broadcastService.DoBroadcashOnEachTickReceiving(symbol, price);
    }


}