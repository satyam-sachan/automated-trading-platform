package com.satyam.trading2.service;

import com.satyam.trading2.datamodel.*;
import com.satyam.trading2.domain.service.PositionManager;
import com.satyam.trading2.order.OrderCompletionProcessor;
import com.satyam.trading2.order.PendingOrderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ReconciliationService {

    private final OrderServiceV2 orderServiceV2;
    private final PendingOrderRepository pendingOrderRepository;
    private final PositionManager positionRepository;
    private final OrderCompletionProcessor completionProcessor;

    @Scheduled(fixedDelay = 20000)
    public void reconcile() {
        log.info("Starting reconciliation cycle");
        try {
            List<Order> Orders = orderServiceV2.fetchOrders();
            Map<String, Order> orderMap = Orders.stream().collect(Collectors.toMap(
                                    Order::getOrderId,
                                    o -> o));
            reconcilePendingOrders(orderMap);
            reconcileTargetOrders(orderMap);
        } catch (Exception e) {
            System.out.println("Error in reconciliation: " + e.getMessage());
            e.printStackTrace();
        }
    }

    private void reconcilePendingOrders(Map<String, Order> orderMap) throws IOException {
        List<PendingOrder> pendingOrders = pendingOrderRepository.findOpenOrders();
        for (PendingOrder pending : pendingOrders) {
            if(pending == null || pending.isCompletionProcessed() || pending.isCompleted()) continue;
            Order Order = orderMap.get(pending.getOrderId());
            if (Order == null) {
                continue;
            }
            switch (Order.getStatus()) {
                case "COMPLETE":
                    System.out.println("Missed webhook → processing COMPLETE orderId={}"+ pending.getOrderId());
                    if (pending.getSide() == TradeSide.BUY) {
                        completionProcessor.onBuyCompleted(pending);
                    } else {
                        completionProcessor.onSellCompleted(pending);
                    }
                    break;
                case "CANCELLED":
                    pending.markCancelled();
                    pendingOrderRepository.save(pending);
                    break;
                case "REJECTED":
                    pending.markRejected();
                    pendingOrderRepository.save(pending);
                    break;
            }
        }
    }

    private void reconcileTargetOrders(Map<String, Order> orderMap) throws IOException {
        List<Position> positions = positionRepository.getAllOpenPositions();
        for (Position position : positions) {
            if (!position.isTargetPlaced()) {
                continue;
            }
            Order targetOrder = orderMap.get(position.getTargetOrderId());
            if (targetOrder == null) {
                // Recreate target
                recreateTarget(position);
                continue;
            }

            if (targetOrder.isComplete()) {
                PendingOrder synthetic = createSyntheticSellOrder(targetOrder, position);
                completionProcessor.onSellCompleted(synthetic);
            }
        }
    }

    private PendingOrder createSyntheticSellOrder(Order Order, Position position) {
        PendingOrder po = new PendingOrder();
        po.setOrderId(Order.getOrderId());
        po.setSymbol(position.getSymbol());
        po.setStrategy(position.getStrategy());
        po.setSide(TradeSide.SELL);
        po.setState(PendingOrderState.COMPLETE);  // ✅ Set state to COMPLETE
        po.setFilledQty(Order.getFilledQuantity());
        po.setAvgPrice(Order.getAveragePrice());
        po.setRequestQty(Order.getQuantity());  // ✅ Set request qty
        po.setCreatedTime(System.currentTimeMillis());  // ✅ Set created time
        po.setUpdatedTime(System.currentTimeMillis());  // ✅ Set updated time
        return po;
    }

    private void recreateTarget(Position position) {
        try {
            // Calculate target price based on position type (same logic as OrderCompletionProcessor)
            boolean isHolding = position.getPositionType() == Position.PositionType.HOLDING;
            double averagePrice = position.getAveragePrice();
            double target;

            if (isHolding) {
                // Holdings: 0.3% profit target
                target = averagePrice * 1.003;
            } else {
                // Intraday: 1% profit target
                target = averagePrice * 1.01;
            }

            // Use updateTargetOrder instead of exitPosition to set proper target price
            String newTargetOrderId = orderServiceV2.updateTargetOrder(
                position.getSymbol(),
                target,
                position.getTotalQuantity(),
                null,  // No old order to cancel
                isHolding,
                position.getStrategy()
            );
            if(newTargetOrderId != null) {
                position.setTargetOrderId(newTargetOrderId);
                position.setTargetPlaced(true);
            }
            positionRepository.updatePosition(position);

            log.info("Recreated target for positionId={}, symbol={}, target={}, qty={}",
                    position.getPositionId(), position.getSymbol(), target, position.getTotalQuantity());

        } catch (Exception e) {
            log.error("Failed to recreate target for position: {}", position.getSymbol(), e);
        }
    }
}