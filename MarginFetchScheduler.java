package com.satyam.trading2.scheduler;

import com.satyam.trading2.service.OrderServiceV2;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalTime;
import java.util.HashMap;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class MarginFetchScheduler {

    private final OrderServiceV2 brokerService;
    private static Map<String, Integer> MAX_CAPITAL_PER_STRATEGY = new HashMap<>();


    @Scheduled(fixedDelay = 30000)
    public void setDailyBudgets() {
        try {
            Double availableFunds = brokerService.getMargin();
            System.out.println("💰 Broker available funds: ₹" + availableFunds);

            if (availableFunds != null) {
                // Determine multiplier for Momentum strategy based on time
                LocalTime now = LocalTime.now();
                double momentumMultiplier;

                if (now.isBefore(LocalTime.of(10, 0))) {
                    // Until 10 AM: 3x
                    momentumMultiplier = 3.0;
                    System.out.println("⏰ Time: " + now + " → Momentum multiplier: 3x (until 10 AM)");
                } else if (now.isBefore(LocalTime.of(11, 0))) {
                    // 10 AM to 11 AM: 2x
                    momentumMultiplier = 2.0;
                    System.out.println("⏰ Time: " + now + " → Momentum multiplier: 2x (10-11 AM)");
                } else {
                    // After 11 AM: 1x
                    momentumMultiplier = 1.0;
                    System.out.println("⏰ Time: " + now + " → Momentum multiplier: 1x (after 11 AM)");
                }

                double momentumCapital = availableFunds * momentumMultiplier;
                double availableMISMargin = availableFunds * 3;

                // Set budgets with time-based Momentum allocation
                MAX_CAPITAL_PER_STRATEGY.put("Dip-Accumulator-Momentum", (int) momentumCapital);
                MAX_CAPITAL_PER_STRATEGY.put("Dip-Accumulator-NoRegime", (int) (availableMISMargin * 0.3));
                MAX_CAPITAL_PER_STRATEGY.put("Dip-Accumulator-SmartBounce", (int) (availableMISMargin * 0.3));

                System.out.println("✅ Budgets updated:");
                MAX_CAPITAL_PER_STRATEGY.forEach((strategy, budget) ->
                        System.out.println("   " + strategy + ": ₹" + budget)
                );
            }
        } catch (Exception e) {
            System.out.println("❌ Failed to set daily budgets: " + e);
        }
    }

    public double getMaxCapitalPerStrategy(String name) {
        Integer maxCapital = MAX_CAPITAL_PER_STRATEGY.get(name);
        if (maxCapital == null) {
            System.out.println("⚠️ [RiskManager] Max capital not initialized for " + name + ", using default 330000");
            return 100000; // 1L default
        }
        return maxCapital;
    }
}
