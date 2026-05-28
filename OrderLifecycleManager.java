package com.satyam.trading2.order;

import com.satyam.trading2.datamodel.BrokerWebhookEvent;
import com.satyam.trading2.datamodel.PendingOrder;
import com.satyam.trading2.datamodel.PendingOrderState;
import com.satyam.trading2.datamodel.TradeSide;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.IOException;

@Service
@RequiredArgsConstructor
public class OrderLifecycleManager {

    private final OrderCompletionProcessor orderCompletionProcessor;
    private final PendingOrderRepository pendingOrderRepository;

    public void handle(BrokerWebhookEvent event) throws IOException {
        System.out.println("orderliefcycle called : "+ event.toString());
        PendingOrder pendingOrder = pendingOrderRepository.findByBrokerOrderId(event.getBrokerOrderId()).orElse(null);
        if (pendingOrder == null) {
            return;
        }

        switch (event.getStatus()) {
            case COMPLETE:
                handleComplete(pendingOrder, event);
                break;

            case REJECTED:
                System.out.println("Order Rejected : need to check");
                break;

            case CANCELLED:
                System.out.println("Order Cancelled : need to check");
                break;

            case PARTIALLY_FILLED:
                System.out.println("Partially filled : ignore for now");
                break;

            case OPEN:
                System.out.println("OPEN : ignore for now");
                break;

            default:
        }
    }

    private void handleComplete(PendingOrder pendingOrder, BrokerWebhookEvent event) throws IOException {
        System.out.println("processing webhook");
        if (pendingOrder.getState().equals(PendingOrderState.COMPLETE))  return;
        pendingOrder.markCompleted(event.getAveragePrice(), event.getFilledQuantity());
        pendingOrderRepository.save(pendingOrder);
        System.out.println("pending order marked as completed");
        if(event.getSide().equals(TradeSide.BUY))
            orderCompletionProcessor.onBuyCompleted(pendingOrder);
        else if(event.getSide().equals(TradeSide.SELL))
            orderCompletionProcessor.onSellCompleted(pendingOrder);
    }

}