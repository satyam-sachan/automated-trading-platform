package com.satyam.trading2.order;

import com.satyam.trading2.application.dto.PositionDto;
import com.satyam.trading2.datamodel.PendingOrder;
import com.satyam.trading2.datamodel.Position;
import com.satyam.trading2.datamodel.TradeEvent;
import com.satyam.trading2.datamodel.TradeRecord;
import com.satyam.trading2.domain.service.PnLCalculator;
import com.satyam.trading2.domain.service.PositionManager;
import com.satyam.trading2.helpers.LatestPriceHelper;
import com.satyam.trading2.risk.Exits;
import com.satyam.trading2.risk.RiskManager;
import com.satyam.trading2.infrastructure.messaging.BroadcastService;
import com.satyam.trading2.service.DipAccumulatorService;
import com.satyam.trading2.service.ExecutionEngine;
import com.satyam.trading2.service.OrderServiceV2;
import com.satyam.trading2.service.TradeJournalService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.satyam.trading2.datamodel.Position.PositionType.HOLDING;

@Component
@RequiredArgsConstructor
public class OrderCompletionProcessor {

    private final PositionManager positionManager;
    private final PendingOrderRepository pendingOrderRepository;
    private final OrderServiceV2 orderServiceV2;
    private final DipAccumulatorService dipAccumulatorService;
    private final ExecutionEngine executionEngine;
    private final BroadcastService broadcastService;
    private final TradeJournalService tradeJournalService;
    private final PnLCalculator pnlCalculator;
    private final RiskManager riskManager;
    private final LatestPriceHelper latestPriceHelper;

    // Async executor for non-blocking broadcasts
    private final ExecutorService broadcastExecutor = Executors.newFixedThreadPool(
            2,
            r -> {
                Thread t = new Thread(r);
                t.setName("broadcast-worker");
                t.setDaemon(true); // Don't block JVM shutdown
                return t;
            }
    );

    public void onBuyCompleted(PendingOrder pendingOrder) throws IOException {
        try {
            String orderId = pendingOrder.getOrderId();
            if(!pendingOrder.isCompleted()) {
                System.out.println("⚠️ Order not completed, exiting onBuyCompleted");
                return;
            }

//        1. FIND POSITION
            Position position = positionManager.findBySymbolAndStrategy(pendingOrder.getSymbol(), pendingOrder.getStrategy());
            if(position == null) {
                System.out.println("Position not found, creating new position");
                position = positionManager.createPosition(pendingOrder.getSymbol(), pendingOrder.getStrategy());
            }

//        2. IDEMPOTENCY
            if(position.getBuyOrderIds().contains(orderId)) {
                System.out.println("⚠️ Order already processed (idempotency check), exiting");
                return;
            }

//      3. UPDATE POSITION
            int oldQty = position.getTotalQuantity();
            double oldAvg = position.getAveragePrice();

            int newQty = oldQty + pendingOrder.getFilledQty();
            double newAvg = ((oldAvg * oldQty) + (pendingOrder.getAvgPrice() * pendingOrder.getFilledQty())) / newQty;

            position.setTotalQuantity(newQty);
            position.setAveragePrice(newAvg);
            position.getBuyOrderIds().add(orderId);

            // Calculate actual capital used for this fill
            double actualCapital = pendingOrder.getAvgPrice() * pendingOrder.getFilledQty();

//      4. TARGET ORDER MANAGEMENT
            boolean isHolding = position.getPositionType() == Position.PositionType.HOLDING;
            double target;
            if (isHolding) {
                // Holdings: 0.3% profit target
                target = newAvg * 1.003;
            } else {
                // Intraday: 1% profit target
                target = newAvg * 1.01;
            }
            String newTargetOrderId = orderServiceV2.updateTargetOrder(pendingOrder.getSymbol(), target, newQty, position.getTargetOrderId(), false, position.getStrategy());
            if(newTargetOrderId != null) {
                position.setTargetOrderId(newTargetOrderId);
                position.setTargetPlaced(true);
            }

//      5. SAVE
            positionManager.updatePosition(position);

//      5.5. CONFIRM CAPITAL USAGE (move from "reserved" to "used")
            // This releases the reservation and the position is now counted via PositionManager
            riskManager.confirmCapitalUsage(pendingOrder.getStrategy(), actualCapital);

//      6. MARK ORDER PROCESSED
            pendingOrder.markCompletionProcessed();
            pendingOrder.markCompleted(newAvg, pendingOrder.getFilledQty());
            pendingOrderRepository.save(pendingOrder);

//      7. Broadcasting
            String symbol= pendingOrder.getSymbol();
            if (isHolding) {
                broadcastHoldings(symbol);
            } else {
                broadcastOpenPositions(symbol);
            }

            // Save event to journal
            TradeEvent buyEvent = new TradeEvent();
            buyEvent.setSymbol(symbol);
            buyEvent.setStrategy(pendingOrder.getStrategy());
            buyEvent.setType("BUY");
            buyEvent.setPrice(pendingOrder.getAvgPrice());
            buyEvent.setQty(pendingOrder.getFilledQty());
            buyEvent.setPnl(0);
            buyEvent.setTime(System.currentTimeMillis());
            tradeJournalService.saveEvent(buyEvent);

            // Broadcast using type-safe DTO
            broadcastService.broadcastBuy(symbol, pendingOrder.getStrategy(), pendingOrder.getAvgPrice(), pendingOrder.getFilledQty());

        } catch (Exception e) {
            System.err.println("❌❌❌ EXCEPTION in onBuyCompleted ❌❌❌");
            System.err.println("Order ID: " + pendingOrder.getOrderId());
            System.err.println("Symbol: " + pendingOrder.getSymbol());
            System.err.println("Strategy: " + pendingOrder.getStrategy());
            System.err.println("Exception Type: " + e.getClass().getName());
            System.err.println("Exception Message: " + e.getMessage());
            System.err.println("Stack Trace:");
            e.printStackTrace();
            System.err.println("❌❌❌ END EXCEPTION ❌❌❌");
            throw e; // Re-throw so caller knows it failed
        }
    }

    public void onSellCompleted(PendingOrder pendingOrder) throws IOException {
        try {
            String sellOrderId = pendingOrder.getOrderId();
            if(pendingOrder.isCompletionProcessed()) {
                System.out.println("⚠️ Sell order already processed (idempotency), exiting");
                return;
            }

            String symbol = pendingOrder.getSymbol();
            String strategy = pendingOrder.getStrategy();

            Position position = positionManager.findByTargetOrderId(sellOrderId);
            if(position==null) {
                System.out.println("⚠️ Position not found for target order ID: " + sellOrderId + ", exiting");
                return;
            }

            if(position.isExitProcessed()){
                System.out.println("⚠️ Position already exited, exiting");
                return;
            }

            int soldQty = pendingOrder.getFilledQty();
            double sellPrice = pendingOrder.getAvgPrice();
            double buyPrice = position.getAveragePrice();

            double pnl = (sellPrice - buyPrice) * soldQty;
            position.setRealizedPnl(pnl);

            position.setExitProcessed(true);
            position.setUpdatedAt(System.currentTimeMillis());
            if (position.getTotalQuantity() == soldQty) {
                // Full exit
                position.setOpen(false);
                positionManager.updatePosition(position);
                positionManager.removePosition(symbol, strategy);
            } else {
                // Partial exit
                position.setTotalQuantity(position.getTotalQuantity() - soldQty);
                positionManager.updatePosition(position);
            }

            dipAccumulatorService.remove(symbol, strategy);
            pendingOrder.markCompletionProcessed();
            pendingOrderRepository.save(pendingOrder);
            pnlCalculator.recordTrade(pnl, strategy);
            Exits.markAsExitedToday(symbol, strategy);

            long timestamp = System.currentTimeMillis();
            TradeRecord record = new TradeRecord(symbol, strategy, buyPrice, sellPrice, soldQty, pnl, timestamp);
            tradeJournalService.saveTrade(record);

            broadcastService.broadcastSell(symbol, strategy, buyPrice, sellPrice, soldQty, pnl, "morning/evening checks");
            broadcastService.broadcastStrategyPnL(strategy, pnlCalculator.getStrategyPnL(strategy));
            broadcastPnL();
            broadcastTodaysPnL();
            broadcastRisk();

            // If it was a holding and fully exited, broadcast removal
            if (position.getPositionType() == Position.PositionType.HOLDING && position.getTotalQuantity() == soldQty) {
                broadcastService.broadcastHoldingRemoved(symbol, strategy);
                System.out.println("📦 Broadcasted HOLDING_REMOVED for " + symbol + " - " + strategy);
            }

            TradeEvent sellEvent = new TradeEvent();
            sellEvent.setSymbol(symbol);
            sellEvent.setStrategy(strategy);
            sellEvent.setType("SELL");
            sellEvent.setPrice(sellPrice);
            sellEvent.setQty(soldQty);
            sellEvent.setPnl(pnl);
            sellEvent.setTime(System.currentTimeMillis());
            tradeJournalService.saveEvent(sellEvent);

        } catch (Exception e) {
            System.err.println("❌❌❌ EXCEPTION in onSellCompleted ❌❌❌");
            System.err.println("Order ID: " + pendingOrder.getOrderId());
            System.err.println("Symbol: " + pendingOrder.getSymbol());
            System.err.println("Strategy: " + pendingOrder.getStrategy());
            System.err.println("Exception Type: " + e.getClass().getName());
            System.err.println("Exception Message: " + e.getMessage());
            System.err.println("Stack Trace:");
            e.printStackTrace();
            System.err.println("❌❌❌ END EXCEPTION ❌❌❌");
            throw e; // Re-throw so caller knows it failed
        }

    }

    public void broadcastHoldings(String symbol) {
        Map<String, Position> strategyPositions = positionManager.getPositionsForSymbol(symbol);
        if (strategyPositions.isEmpty()) return;

        for (Position p : strategyPositions.values()) {
            if (p.getPositionType() != HOLDING || !p.isOpen()) continue;
            double last = latestPriceHelper.getLatestPrice(p.getSymbol());
            PositionDto dto = PositionDto.fromHolding(p, last);
            broadcastService.broadcastPosition(dto);
        }
    }

    public void broadcastOpenPositions(String symbol) {
        Map<String, Position> strategyPositions = positionManager.getPositionsForSymbol(symbol);
        if (strategyPositions.isEmpty()) return;

        // Broadcast positions for the updated symbol
        for (Position p : strategyPositions.values()) {
            if (!p.isOpen() || p.getPositionType() != Position.PositionType.INTRADAY) continue;
            double last = latestPriceHelper.getLatestPrice(p.getSymbol());

            // Use type-safe DTO
            PositionDto dto = PositionDto.fromIntradayPosition(p, last);
            broadcastService.broadcastPosition(dto);
        }
    }

    private void broadcastRisk() {
        CompletableFuture.runAsync(() -> {
            try {
                Map<String, Object> riskData = new HashMap<>();
                riskData.put("current", 0);
                riskData.put("max", 50000);
                riskData.put("pnl", pnlCalculator.getTotalPnL());
                riskData.put("drawdown", pnlCalculator.getMaxDrawdown());
                riskData.put("positions", positionManager.getOpenPositionCount());
                broadcastService.broadcastRisk(riskData);
            } catch (Exception e) {
                System.out.println("Failed to broadcast risk: " + e.getMessage());
                e.printStackTrace();
            }
        }, broadcastExecutor);
    }

    private void broadcastPnL() {
        CompletableFuture.runAsync(() -> {
            try {
                // Total realized P&L is already maintained by PnLCalculator
                // No need to add calculateGain() as it would double-count
                double totalRealizedPnL = pnlCalculator.getTotalPnL();
                broadcastService.broadcastTotalPnL(totalRealizedPnL);
            } catch (Exception e) {
                System.out.println("Failed to broadcast P&L: " + e.getMessage());
                e.printStackTrace();
            }
        }, broadcastExecutor);
    }

    private void broadcastTodaysPnL() {
        CompletableFuture.runAsync(() -> {
            try {
                broadcastService.broadcastTodaysPnL(pnlCalculator.getTodaysPnL());
            } catch (Exception e) {
                System.out.println("Failed to broadcast today's P&L: " + e.getMessage());
                e.printStackTrace();
            }
        }, broadcastExecutor);
    }
}