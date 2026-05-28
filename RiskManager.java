package com.satyam.trading2.risk;

import com.satyam.trading2.datamodel.DipState;
import com.satyam.trading2.datamodel.Position;
import com.satyam.trading2.domain.service.PositionManager;
import com.satyam.trading2.scheduler.MarginFetchScheduler;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static com.satyam.trading2.risk.Exits.isExitedToday;
import static org.apache.commons.collections.MapUtils.isNotEmpty;


@Service
@RequiredArgsConstructor
public class RiskManager {

    private final MarginFetchScheduler marginFetchScheduler;
    private final PositionManager positionManager;
    private final Map<String, Double> reservedCapitalPerStrategy = new ConcurrentHashMap<>();


    public boolean isThisSafeSignal(String symbol, String strategy, double actualCapital, DipState state, boolean isHolding) {

        // ===== RISK CHECKS (using RiskManager) - PER STRATEGY =====
        if(state != null) {
            if ((state.getTotalCapital() + actualCapital) > 100000) return false;
            if (state.getLevelFilled() >= 4) return false;
        }

//        === Currently don't want to spend more than 25K in one symbol
        Map<String, Position> strategyPositions = positionManager.getPositionsForSymbol(symbol);
        if(isNotEmpty(strategyPositions)) {
            double totalCapital = strategyPositions.values().stream()
                    .mapToDouble(p -> p.getAveragePrice() * p.getTotalQuantity())
                    .sum();
            if((totalCapital + actualCapital) > 25000) {
                return false;
            }
        }

        if (isExitedToday(symbol, strategy)) {
            return false;
        }

        double strategyCapitalUsed = positionManager.getIntradayCapitalUsedByStrategy(strategy);
        double reservedCapital = reservedCapitalPerStrategy.getOrDefault(strategy, 0.0);
        double totalCommittedCapital = strategyCapitalUsed + reservedCapital;

        double fundsAvailableforTrading = (marginFetchScheduler.getMaxCapitalPerStrategy(strategy) - totalCommittedCapital * 0.6);
        if (actualCapital >= fundsAvailableforTrading) {
            return false;
        }
        return true;
    }

    public synchronized boolean reserveCapital(String strategy, double capitalAmount) {
        double strategyCapitalUsed = positionManager.getIntradayCapitalUsedByStrategy(strategy);
        double reservedCapital = reservedCapitalPerStrategy.getOrDefault(strategy, 0.0);
        double totalCommittedCapital = strategyCapitalUsed + reservedCapital;

        double maxCapital = marginFetchScheduler.getMaxCapitalPerStrategy(strategy);
        double fundsAvailableforTrading = maxCapital - (totalCommittedCapital * 0.6);

        if (capitalAmount >= fundsAvailableforTrading) {
            return false;
        }

        reservedCapitalPerStrategy.merge(strategy, capitalAmount, Double::sum);
        return true;
    }

    public synchronized void releaseCapital(String strategy, double capitalAmount) {
        double currentReserved = reservedCapitalPerStrategy.getOrDefault(strategy, 0.0);
        double newReserved = Math.max(0, currentReserved - capitalAmount);

        if (newReserved == 0) {
            reservedCapitalPerStrategy.remove(strategy);
        } else {
            reservedCapitalPerStrategy.put(strategy, newReserved);
        }
    }

    public synchronized void confirmCapitalUsage(String strategy, double capitalAmount) {
        releaseCapital(strategy, capitalAmount);
    }




}

