package com.satyam.trading2.service;

import com.satyam.trading2.datamodel.*;
import com.satyam.trading2.domain.service.HoldingService;
import com.satyam.trading2.domain.service.OrderExecutor;
import com.satyam.trading2.domain.service.PnLCalculator;
import com.satyam.trading2.domain.service.PositionManager;
import com.satyam.trading2.risk.Exits;
import com.satyam.trading2.risk.RiskManager;
import com.satyam.trading2.infrastructure.messaging.BroadcastService;
import com.satyam.trading2.infrastructure.messaging.SnapshotService;
import com.satyam.trading2.order.PendingOrderRepository;
import com.satyam.trading2.websocket.WebSocketBroadcaster;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.LocalTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static com.satyam.trading2.datamodel.Position.PositionType.HOLDING;
import static com.satyam.trading2.datamodel.TradeSignal.SignalType.EXIT_LONG;
import static com.satyam.trading2.helpers.LatestPriceHelper.getLatestPrice;


@Service
@RequiredArgsConstructor
@Data
public class ExecutionEngine {

    // ===== NEW: Clean Domain Services =====
    private final RiskManager riskManager;
    private final PositionManager positionManager;
    private final OrderExecutor orderExecutor;
    private final PendingOrderRepository pendingOrderRepository;
    private final DipAccumulatorService dipAccumulatorService;

    private final Map<String, Object> symbolStrategyLocks = new ConcurrentHashMap<>();

    private Object getSymbolStrategyLock(String symbol, String strategy) {
        String lockKey = symbol + "_" + strategy;
        return symbolStrategyLocks.computeIfAbsent(lockKey, k -> new Object());
    }

    private boolean isOutsideTradingHours() {
        LocalTime now = LocalTime.now();
        LocalTime marketOpen = LocalTime.of(9, 15);
        LocalTime marketClose = LocalTime.of(15, 30);
        return now.isBefore(marketOpen) || now.isAfter(marketClose);
    }

    /**
     * Check if BUY orders are allowed (9:15 AM - 3:15 PM)
     */
    private boolean isBuyAllowed() {
        LocalTime now = LocalTime.now();
        LocalTime buyStart = LocalTime.of(9, 15);
        LocalTime buyEnd = LocalTime.of(15, 0);
        return !now.isBefore(buyStart) && now.isBefore(buyEnd);
    }

    // ─────────────────────

    public void processSignal(TradeSignal signal) throws Exception {
        String symbol = signal.getSymbol();
        String strategy = signal.getStrategyName();

        synchronized (getSymbolStrategyLock(symbol, strategy)) {
            processSignalInternal(signal);
        }
    }


    private void processSignalInternal(TradeSignal signal) throws Exception {
        String symbol = signal.getSymbol();
        String strategy = signal.getStrategyName();

        if (!isBuyAllowed()) {
            return;
        }

        if (Exits.isExitedToday(symbol, strategy)) {
            return;
        }

        Map<String, Position> strategyPositions = positionManager.getPositionsForSymbol(symbol);
        Position position = positionManager.getPosition(symbol, strategy);

        if (!isAccumulationAllowed(position, signal.getEntryPrice(), symbol, strategy)) {
            return;
        }

        executeBuy(signal, strategyPositions);
    }

    private void executeBuy(TradeSignal signal, Map<String, Position> strategyPositions) throws IOException {

        // ===== OPTIMIZATION: Pre-compute all values before any blocking operations =====
        String symbol = signal.getSymbol();
        String strategy = signal.getStrategyName();
        double entry = signal.getEntryPrice();
        int qty = calculateQty(signal);
        double actualCapital = qty * entry;
        DipState state = dipAccumulatorService.get(symbol, strategy);

        // ===== STEP 1: Determine MIS or CNC (pre-computed, no lookups in order placement) =====
        Position position = positionManager.getPosition(symbol, strategy);
        boolean isHolding = (position != null && position.getPositionType() == HOLDING);

        // ===== STEP 2: Risk Check (fast, in-memory) =====
        if(!riskManager.isThisSafeSignal(symbol, strategy, actualCapital, state, isHolding)) return;

        // ===== STEP 2.5: RESERVE CAPITAL (prevents race conditions) =====
        if (!riskManager.reserveCapital(strategy, actualCapital)) {
            System.out.println("❌ [executeBuy] Capital reservation FAILED for " + symbol + " - budget would be exceeded. Aborting.");
            return;
        }

        try {
            // ===== STEP 3: PLACE ENTRY ORDER (This is the critical path - minimize time here) =====
            OrderResponse res = orderExecutor.placeBuyOrder(symbol, qty, entry, isHolding, strategy);

            // ===== STEP 4: CREATE PENDING ORDER =====
            String orderId = res.getEntryOrderId();
            // Null check - if order placement failed, don't proceed
            if (orderId == null) {
                System.out.println("❌ [executeBuy] Order placement FAILED for " + symbol + " - orderId is null. Aborting.");
                riskManager.releaseCapital(strategy, actualCapital); // Release reservation
                return;
            }

            PendingOrder po = pendingOrderRepository.create(orderId, symbol, TradeSide.BUY, strategy, qty, entry, isHolding);
            pendingOrderRepository.save(po);  // ✅ Save to repository so webhook can find it


            // ==== STEP 5: CREATE/UPDATE DIP STATE =====
            if (state == null) {
                state = new DipState();
                state.setSymbol(symbol);
                state.setOwnerStrategy(strategy);
                state.setLevelFilled(1);
            } else {
                state.setLevelFilled(state.getLevelFilled() + 1);
            }
            state.addBuy(actualCapital, qty);
            state.setLastPrice(entry);
            state.setLastObservedPrice(entry);
            state.setLastBuyTime(System.currentTimeMillis());
            dipAccumulatorService.save(state);

            // NOTE: Capital remains "reserved" until webhook confirms position creation
            // The webhook handler will call riskManager.confirmCapitalUsage()

        } catch (Exception e) {
            // On any failure, release the reserved capital
            System.out.println("❌ [executeBuy] Exception during order placement for " + symbol + ": " + e.getMessage());
            riskManager.releaseCapital(strategy, actualCapital);
            e.printStackTrace();
            throw e;
        }
    }


    private static int calculateQty(TradeSignal signal) {
        return Math.max(1, (int) (25000 / signal.getEntryPrice()));
    }

    public void executeSell(TradeSignal signal, Position position) throws IOException {

        String symbol = signal.getSymbol();
        String strategy = signal.getStrategyName();
        int qty = position.getTotalQuantity();
        if(isOutsideTradingHours()) return;
        // Validation
        if (position == null || !position.isOpen() || qty <= 0 || position.isExitProcessed()) {
            System.out.println("Position not valid for sell: isOpen=" + position.isOpen() + ", qty=" + qty);
            return;
        }

        // ===== EXECUTE SELL (using OrderExecutor) =====
        boolean isHolding = position.getPositionType() == HOLDING;
        orderExecutor.cancelOrder(position.getTargetOrderId());
        String orderId = orderExecutor.placeSellOrder(symbol, qty, signal.getEntryPrice(), isHolding,strategy);

        // Null check - if order placement failed, don't proceed
        if (orderId == null) {
            System.out.println("❌ [executeSell] Order placement FAILED for " + symbol + " - orderId is null. Aborting.");
            return;
        }

        PendingOrder po = pendingOrderRepository.create(orderId, symbol, TradeSide.SELL, strategy, qty , signal.getEntryPrice(), isHolding);
        pendingOrderRepository.save(po);  // ✅ Save to repository so webhook can find it

//        ALL 3 below steps we are doing at onsellcompleted event too here we are doing only for safety sake
        position.setExitProcessed(true);
        // ===== MARK AS EXITED (using RiskManager) - PER STRATEGY =====
        Exits.markAsExitedToday(symbol, strategy);
        // ===== CLEANUP STATE =====
        dipAccumulatorService.remove(symbol, strategy);
    }

    private boolean isAccumulationAllowed(Position existingPosition, double newPrice, String symbol, String strategy) {
        // No existing position? This is a new entry - always allowed
        if (existingPosition == null || !existingPosition.isOpen()) {
            return true;
        }

        // This strategy already has an open position - check accumulation rules
        double previousEntry = existingPosition.getAveragePrice();

        // Holdings can accumulate anytime (no 1% drop requirement)
        if (existingPosition.getPositionType() == HOLDING) {
            return true;
        }

        // Active positions require 1% price drop for accumulation
        boolean priceDroppedEnough = newPrice < previousEntry && newPrice <= previousEntry * 0.99;

        if (!priceDroppedEnough) {
            return false;
        }

        return true;
    }




}