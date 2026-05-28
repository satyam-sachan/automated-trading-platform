package com.satyam.trading2.service;

import com.satyam.trading2.datamodel.StockChange;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class StockSelectionService {

    private final Map<String, Double> prevCloseMap = new ConcurrentHashMap<>();; // already you have
    private static final Map<String, Double> ltpMap = new ConcurrentHashMap<>();       // live prices

    private final Set<String> selectedGainers = ConcurrentHashMap.newKeySet();
    private final Set<String> selectedLosers = ConcurrentHashMap.newKeySet();

    // ✅ THIS IS WHERE YOU ADD IT
    @Scheduled(fixedDelay = 30000)
    public void refreshSelection() {
        updateSelection();
    }

    public void updateSelection() {
        List<StockChange> list = new ArrayList<>();
        for (String symbol : prevCloseMap.keySet()) {
            double prev = prevCloseMap.get(symbol);
            double ltp = ltpMap.getOrDefault(symbol, 0.0);
            if (prev <= 0 || ltp <= 0) continue;
            double change = ((ltp - prev) / prev) * 100;
            list.add(new StockChange(symbol, change));
        }

        // ===== SORT =====
        list.sort(Comparator.comparingDouble(StockChange::getChange));

        // ===== LOSERS =====
        selectedLosers.clear();
        list.stream()
                .filter(s -> s.getChange() <= -2)
                .limit(10)
                .forEach(s -> selectedLosers.add(s.getSymbol()));

        // ===== GAINERS =====
        selectedGainers.clear();
        list.stream()
                .sorted((a, b) -> Double.compare(b.getChange(), a.getChange()))
                .filter(s -> s.getChange() >= 1)
                .limit(10)
                .forEach(s -> selectedGainers.add(s.getSymbol()));
    }

    public boolean isTopLoser(String symbol) {
        return selectedLosers.contains(symbol);
    }

    public boolean isTopGainer(String symbol) {
        return selectedGainers.contains(symbol);
    }

    public void setPreviousClose(String symbol, double price) {
        prevCloseMap.put(symbol, price);
    }

    public static void updateLtp(String symbol, double ltp) {
        ltpMap.put(symbol, ltp);
    }
}