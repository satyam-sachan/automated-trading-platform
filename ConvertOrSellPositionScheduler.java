package com.satyam.trading2.scheduler;

import com.satyam.trading2.datamodel.DipState;
import com.satyam.trading2.datamodel.Position;
import com.satyam.trading2.datamodel.TradeSignal;
import com.satyam.trading2.domain.service.PositionManager;
import com.satyam.trading2.infrastructure.messaging.BroadcastService;
import com.satyam.trading2.service.DipAccumulatorService;
import com.satyam.trading2.service.ExecutionEngine;
import com.satyam.trading2.service.OrderServiceV2;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Map;

import static com.satyam.trading2.datamodel.Position.PositionType.HOLDING;
import static com.satyam.trading2.datamodel.TradeSignal.SignalType.EXIT_LONG;
import static com.satyam.trading2.helpers.LatestPriceHelper.getLatestPrice;

@Service
@RequiredArgsConstructor
public class ConvertOrSellPositionScheduler {

    private final PositionManager positionManager;
    private final OrderServiceV2 orderServiceV2;
    private final BroadcastService broadcastService;
    private final ExecutionEngine executionEngine;
    private final DipAccumulatorService dipAccumulatorService;

    @Scheduled(cron = "0 15 15 * * MON-FRI")
    public void handle315ExitRule() {
        handleAllOpenPositions();
    }

    public void handleAllOpenPositions() {
        for (Position position : positionManager.getAllOpenPositions()) {
            if (position.getPositionType() == HOLDING) continue;

            String symbol = position.getSymbol();
            double ltp = getLatestPrice(symbol);
            long pnl = (long) (ltp - position.getAveragePrice()) ;

            if (pnl >= 0) {
                try {
                    TradeSignal exitSignal = new TradeSignal(
                            EXIT_LONG,
                            symbol,
                            ltp,
                            0,
                            0,
                            position.getTotalQuantity(),
                            "3:15 PM EXIT - PROFIT",
                            position.getStrategy()
                    );
                    executionEngine.executeSell(exitSignal, position);
                    broadcastService.broadcastLog("Exited profitable position: " + symbol + " PnL=" + pnl);
                } catch (Exception e) {
                    System.out.println("Error exiting profitable position: " + symbol);
                    e.printStackTrace();
                }
            } else {
                // Loss-making position → Convert to holding
                try {
                    position.setPositionType(HOLDING);
                    orderServiceV2.convertToHolding(symbol, position.getTotalQuantity());

                    // Cancel target and SL orders using OrderExecutor
                    orderServiceV2.cancelOrder(position.getTargetOrderId());
                    orderServiceV2.cancelOrder(position.getStopLossOrderId());
                    position.setTargetOrderId(null);
                    position.setStopLossOrderId(null);
                    // Mark DipState as converted to holding
                    DipState dipState = dipAccumulatorService.get(symbol, position.getStrategy());
                    if (dipState != null) {
                        dipState.setConvertedToHolding(true);
                        dipAccumulatorService.save(dipState);
                    }
                    broadcastService.broadcastLog("Converted to HOLDING: " + symbol + " PnL=" + pnl);
                } catch (Exception e) {
                    System.out.println("Error converting position to holding: " + symbol);
                    e.printStackTrace();
                }
            }
        }
    }
}
