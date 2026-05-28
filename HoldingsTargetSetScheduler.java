package com.satyam.trading2.scheduler;

import com.satyam.trading2.datamodel.PendingOrder;
import com.satyam.trading2.datamodel.Position;
import com.satyam.trading2.datamodel.TradeSide;
import com.satyam.trading2.datamodel.TradeSignal;
import com.satyam.trading2.domain.service.HoldingService;
import com.satyam.trading2.domain.service.OrderExecutor;
import com.satyam.trading2.domain.service.PositionManager;
import com.satyam.trading2.helpers.LatestPriceHelper;
import com.satyam.trading2.order.PendingOrderRepository;
import com.satyam.trading2.service.DipAccumulatorService;
import com.satyam.trading2.service.ExecutionEngine;
import com.satyam.trading2.service.OrderServiceV2;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

import static com.satyam.trading2.datamodel.TradeSignal.SignalType.EXIT_LONG;

@Service
@RequiredArgsConstructor
public class HoldingsTargetSetScheduler {

    private final PositionManager positionManager;
    private final OrderServiceV2 orderServiceV2;
    private final ExecutionEngine executionEngine;
    private final OrderExecutor orderExecutor;
    private final PendingOrderRepository pendingOrderRepository;
    private final DipAccumulatorService dipAccumulatorService;


    @Scheduled(cron = "0 12 9 * * MON-FRI")
    public void morningHoldingCheck() throws Exception {

        Map<String, Double> latestPriceMap = LatestPriceHelper.getLatestPriceMap();
        // Fetch fresh holdings from broker API
        List<Position> brokerHoldings = orderServiceV2.getHoldings();

        if (brokerHoldings.isEmpty()) return;

        // Process each holding from the broker
        for (Position brokerHolding : brokerHoldings) {
            String symbol = brokerHolding.getSymbol();

            // Reconcile with existing in-memory position to get strategy and other metadata
            Position existingPosition = findExistingHolding(symbol);

            // Use existing position if found, otherwise use broker holding with default strategy
            Position holding = existingPosition != null ? existingPosition : brokerHolding;

            // Update quantity and average price from broker (source of truth)
            holding.setTotalQuantity(brokerHolding.getTotalQuantity());
            holding.setAveragePrice(brokerHolding.getAveragePrice());

            // Update in position manager
            positionManager.addPosition(holding);

            // Place target order
            placeTargetForHolding(holding);

        }

    }

    /**
     * Find existing holding in position manager by symbol
     * Searches across all strategies for the symbol
     */
    private Position findExistingHolding(String symbol) {
        Map<String, Position> strategyPositions = positionManager.getPositionsForSymbol(symbol);

        // Return the first holding found for this symbol (across any strategy)
        for (Position position : strategyPositions.values()) {
            if (position.getPositionType() == Position.PositionType.HOLDING) {
                return position;
            }
        }

        return null;
    }

    /**
     * Place target order for a holding (public method for external use)
     */
    public void placeTargetForHolding(Position holding) {
        try {
            // Only place target if one doesn't exist
            if (holding.getTargetOrderId() != null) {
                return;
            }

            double target = holding.getAveragePrice() * 1.003; // 0.3% target

            String orderId = orderExecutor.placeTargetOrder(
                    holding.getSymbol(),
                    target,
                    holding.getTotalQuantity(),
                    null,
                    true // isHolding = true
                    ,holding.getStrategy()
            );

            // ✅ FIX: Add target order to PendingOrderRepository so webhooks can be processed
            if (orderId != null) {
                PendingOrder po = pendingOrderRepository.create(
                        orderId,
                        holding.getSymbol(),
                        TradeSide.SELL,
                        holding.getStrategy(),
                        holding.getTotalQuantity(),
                        target,
                        true // isHolding = true
                );
                pendingOrderRepository.save(po);
                holding.setTargetOrderId(orderId);
                holding.setExitProcessed(true);
                dipAccumulatorService.remove(holding.getSymbol(), holding.getStrategy());
            }
        } catch (Exception e) {
        }
    }

}
