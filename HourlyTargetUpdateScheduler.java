package com.satyam.trading2.scheduler;

import com.satyam.trading2.datamodel.Position;
import com.satyam.trading2.domain.service.PositionManager;
import com.satyam.trading2.infrastructure.messaging.BroadcastService;
import com.satyam.trading2.service.OrderServiceV2;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import static com.satyam.trading2.datamodel.Position.PositionType.HOLDING;

@Service
@RequiredArgsConstructor
public class HourlyTargetUpdateScheduler {

    private final PositionManager positionManager;
    private final OrderServiceV2 orderServiceV2;
    private final BroadcastService broadcastService;

    /**
     * Update target orders at 11:00 AM with 0.8 multiplier
     */
    @Scheduled(cron = "0 0 11 * * MON-FRI")
    public void updateTargetsAt11AM() {
        updateTargetOrdersWithMultiplier(0.8, "11:00 AM");
    }

    /**
     * Update target orders at 12:00 PM with 0.6 multiplier
     */
    @Scheduled(cron = "0 0 12 * * MON-FRI")
    public void updateTargetsAt12PM() {
        updateTargetOrdersWithMultiplier(0.6, "12:00 PM");
    }

    /**
     * Update target orders at 1:00 PM with 0.4 multiplier
     */
    @Scheduled(cron = "0 0 13 * * MON-FRI")
    public void updateTargetsAt1PM() {
        updateTargetOrdersWithMultiplier(0.4, "1:00 PM");
    }

    /**
     * Update target orders at 2:00 PM with 0.2 multiplier
     */
    @Scheduled(cron = "0 0 14 * * MON-FRI")
    public void updateTargetsAt2PM() {
        updateTargetOrdersWithMultiplier(0.2, "2:00 PM");
    }

    /**
     * Update target orders at 3:00 PM with 0.2 multiplier
     */
    @Scheduled(cron = "0 0 15 * * MON-FRI")
    public void updateTargetsAt3PM() {
        updateTargetOrdersWithMultiplier(0.2, "3:00 PM");
    }

    private void updateTargetOrdersWithMultiplier(double multiplier, String timeLabel) {
        System.out.println("🔔 " + timeLabel + " - Updating target orders with multiplier: " + multiplier);
        int updatedCount = 0;
        int skippedCount = 0;
        // Get all open INTRADAY positions (not holdings)
        for (Position position : positionManager.getAllOpenPositions()) {
            // Skip holdings - only update INTRADAY positions
            if (position.getPositionType() == HOLDING) {
                continue;
            }

            // Skip if no target is placed
            if (!position.isTargetPlaced() || position.getTargetOrderId() == null) {
                skippedCount++;
                continue;
            }

            try {
                String symbol = position.getSymbol();
                double currentAvgPrice = position.getAveragePrice();
                int qty = position.getTotalQuantity();

                double newTarget = currentAvgPrice * (1.0 + (0.01 * multiplier));

                // Update the target order
                String newTargetOrderId = orderServiceV2.updateTargetOrder(
                        symbol,
                        newTarget,
                        qty,
                        position.getTargetOrderId(),
                        false, // isHolding = false for INTRADAY
                        position.getStrategy()
                );

                if (newTargetOrderId != null) {
                    position.setTargetOrderId(newTargetOrderId);
                    position.setTarget(newTarget);
                    updatedCount++;
                    System.out.println("✅ Updated target for " + symbol + " → " + newTarget +
                            " (multiplier: " + multiplier + ")");
                } else {
                    skippedCount++;
                    System.err.println("❌ Failed to update target for " + symbol);
                }
                positionManager.updatePosition(position);

            } catch (Exception e) {
                skippedCount++;
                System.err.println("❌ Error updating target for " + position.getSymbol() + ": " + e.getMessage());
                e.printStackTrace();
            }
        }

        String summary = String.format("%s - Target update complete: %d updated, %d skipped",
                timeLabel, updatedCount, skippedCount);
        System.out.println("📊 " + summary);
        broadcastService.broadcastLog(summary);
    }

}
