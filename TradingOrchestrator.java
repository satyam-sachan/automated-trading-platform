package com.satyam.trading2.service;

import com.satyam.trading2.config.KiteConfig;
import com.satyam.trading2.datamodel.Instrument;
import com.satyam.trading2.datamodel.Nifty500Stocks;
import com.satyam.trading2.datamodel.Position;
import com.satyam.trading2.domain.service.PositionManager;
import com.satyam.trading2.risk.RiskManager;
import com.satyam.trading2.websocket.WebSocketService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

import static com.satyam.trading2.datamodel.Nifty500Stocks.tradingSymbols;

@Service
@RequiredArgsConstructor
public class TradingOrchestrator {

    private final KiteConfig kiteConfig;
    private final WebSocketService webSocketService;
    private final MarketContextBuilder marketContextBuilder;
    private final OrderServiceV2 orderServiceV2;
    private final TradeJournalService tradeJournalService;
    private final StockSelectionService stockSelectionService;
    private final ExecutionEngine executionEngine;
    private final PositionManager positionManager;
    private final RiskManager riskManager;
    private boolean started = false;

    public void start() {

        if (started) return;

        if (!kiteConfig.isAuthenticated()) {
            System.out.println("❌ Not authenticated");
            return;
        }
        marketContextBuilder.resetForNewDay();
        started = true;
        buildInstrumentsData();
        loadHoldingsAtStartup();
        loadPreviousCloseForNIfty500(Nifty500Stocks.Nifty500tokenToInstrument.keySet());

        // ✅ FIX: Initialize stock selection immediately after loading previous close
        // Without this, selectedGainers/selectedLosers remain EMPTY for first 30 seconds
        // causing MomentumDipAccumulatorStrategy to never generate signals
        stockSelectionService.updateSelection();
        System.out.println("✅ Initial stock selection updated - ready for momentum signals");

        // Trade history is now loaded automatically via @PostConstruct in TradeJournalService


        webSocketService.startTicker(kiteConfig.getApiKey(), kiteConfig.getAccessToken());
    }

    public void loadPreviousCloseForNIfty500(Set<Long> symbols) {
        try {
            List<String> newSymbols = symbols.stream().map(String::valueOf).collect(Collectors.toList());
            Map<String, Double> quotes = extracted(newSymbols);
            for (Long instrument : symbols) {
                Double prevClose = quotes.get(Long.toString(instrument));
                if (prevClose == null) continue;
                String symbol = Nifty500Stocks.getSymbolFromToken(instrument);

                // Set previous close for both MarketContextBuilder (strategies) and StockSelectionService
                marketContextBuilder.setPreviousClose(symbol, prevClose);
                stockSelectionService.setPreviousClose(symbol, prevClose);
            }
            System.out.println("final Loaded prevClose for "+ symbols.size() + " symbols");
            System.out.println();
        } catch (Exception e) {
            System.out.println(e);
        }
    }

    private Map<String, Double> extracted(List<String> newSymbols) throws InterruptedException {
        Map<String, Double> quotes = new HashMap<>();
        for(int i=0;i<3;i++) {
            quotes = orderServiceV2.getPreviousClosePrices(newSymbols);
            if(!quotes.isEmpty()) return quotes;
            Thread.sleep(2000);
        }
        return quotes;
    }


    public void loadHoldingsAtStartup() {
        System.out.println("Loading holdings at startup");
        List<Position> holdings = orderServiceV2.getHoldings();
        for (Position h : holdings) {
            positionManager.addPosition(h.getSymbol(), h.getStrategy(), h);
        }

        // Reconstruct missing DipStates for holdings
        reconstructMissingDipStates(holdings);
    }

    /**
     * Reconstruct DipStates for holdings that don't have them
     * This handles cases where DipState file is corrupted/deleted
     */
    private void reconstructMissingDipStates(List<Position> holdings) {
        System.out.println("🔧 Checking for missing DipStates...");
        int reconstructed = 0;

        for (Position holding : holdings) {
            String symbol = holding.getSymbol();
            String strategy = holding.getStrategy();
            com.satyam.trading2.datamodel.DipState existingState = executionEngine.getDipAccumulatorService().get(symbol, strategy);

            if (existingState == null) {
                // DipState missing for this holding - reconstruct it
                executionEngine.getDipAccumulatorService().reconstructFromHolding(holding, strategy);
                reconstructed++;
            }
        }

        if (reconstructed > 0) {
            System.out.println("✅ Reconstructed " + reconstructed + " missing DipStates from holdings");
        } else {
            System.out.println("✅ All holdings have DipStates");
        }
    }

    private void buildInstrumentsData(){
        List<Instrument> instrumentList = orderServiceV2.populateInstrumentsData();
        instrumentList.forEach(instrument -> {
            if(tradingSymbols.contains(instrument.getTradingSymbol())) {
                Nifty500Stocks.Nifty500tokenToInstrument.put(Long.valueOf(instrument.getInstrumentToken()), instrument);
                Nifty500Stocks.Nifty500SymbolToInstrument.put(instrument.getTradingSymbol(), instrument);
            }
        });
    }

}