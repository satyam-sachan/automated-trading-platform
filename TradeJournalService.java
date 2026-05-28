package com.satyam.trading2.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.satyam.trading2.datamodel.TradeEvent;
import com.satyam.trading2.datamodel.TradeRecord;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.supercsv.cellprocessor.Trim;

import javax.annotation.PostConstruct;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
@RequiredArgsConstructor
public class TradeJournalService {

    private final List<TradeEvent> events = new CopyOnWriteArrayList<>();
    private final String EVENT_FILE = "/home/ec2-user/trade_events.csv";
    private static final String FILE = "/home/ec2-user/trades.csv";

    private final com.satyam.trading2.domain.service.PnLCalculator pnlCalculator;

    private final List<TradeRecord> trades = new CopyOnWriteArrayList<>();
    private final ObjectMapper mapper = new ObjectMapper();
//    private final String FILE = "trades.json";

    // -------------------------
    // SAVE
    // -------------------------

    public synchronized void saveTrade(TradeRecord t) {
        // Add to in-memory list
        trades.add(t);
        System.out.println("💾 Saving trade to CSV: " + t.getInstrument() + " " + t.getStrategyName() +
                          " Entry:" + t.getEntryPrice() + " Exit:" + t.getExitPrice() +
                          " Qty:" + t.getQuantity() + " P&L:" + t.getPnl());

        // Persist to file (added timestamp as 7th column)
        try (FileWriter fw = new FileWriter(FILE, true)) {
            String line = t.getInstrument() + "," + t.getStrategyName() + "," + t.getEntryPrice() + "," +
                         t.getExitPrice() + "," + t.getQuantity() + "," + t.getPnl() + "," +
                         t.getTimestamp() + "\n";
            fw.write(line);
            fw.flush(); // Force write to disk
            System.out.println("✅ Trade saved to " + FILE);
        } catch (Exception e) {
            System.err.println("❌ ERROR saving trade to CSV file: " + FILE);
            System.err.println("   Exception: " + e.getClass().getName() + " - " + e.getMessage());
            System.err.println("   Trade data: " + t.getInstrument() + "," + t.getStrategyName() + "," +
                             t.getEntryPrice() + "," + t.getExitPrice() + "," + t.getQuantity() + "," +
                             t.getPnl() + "," + t.getTimestamp());
            e.printStackTrace();
        }
    }

    // -------------------------
    // LOAD ON STARTUP
    // -------------------------

    @PostConstruct
    public void loadHistory() {
        File file = new File(FILE);
        if (!file.exists()) {
            System.out.println("No trades.csv file found - starting fresh");
            return;
        }
        try (BufferedReader br = new BufferedReader(new FileReader(file))) {
            String line;
            int count = 0;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("symbol")) continue;
                String[] p = line.split(",");
                if (p.length < 6) {
                    continue;
                }
                String symbol = p[0].trim();
                String strategy = p[1].trim();
                double entryPrice = Double.parseDouble(p[2].trim());
                double exitPrice = Double.parseDouble(p[3].trim());
                int quantity = Integer.parseInt(p[4].trim());
                double pnl = Double.parseDouble(p[5].trim());

                // Handle both old format (6 columns) and new format (7 columns with timestamp)
                long timestamp = (p.length >= 7) ? Long.parseLong(p[6].trim()) : System.currentTimeMillis();

                TradeRecord t = new TradeRecord(symbol, strategy, entryPrice, exitPrice, quantity, pnl, timestamp);
                trades.add(t);


                // Restore strategy P&L to PnLCalculator
                pnlCalculator.restoreStrategyPnL(strategy, pnl);
                pnlCalculator.restoreTotalPnL(pnl);

                count++;
            }
            System.out.println("✅ Loaded " + count + " trades from CSV");
            System.out.println("✅ Restored strategy P&L: " + pnlCalculator.getAllStrategyPnLs());
            System.out.println("✅ Total P&L restored: ₹" + pnlCalculator.getTotalPnL());
        } catch (Exception e) {
            System.out.println("❌ Error loading trade history: " + e.getMessage());
            e.printStackTrace();
        }
    }

    public synchronized void saveEvent(TradeEvent e){
        events.add(e);
        System.out.println("💾 Saving event to CSV: " + e.getType() + " " + e.getSymbol() + " " +
                          e.getStrategy() + " Price:" + e.getPrice() + " Qty:" + e.getQty() + " P&L:" + e.getPnl());

        try(FileWriter fw = new FileWriter(EVENT_FILE, true)){
            String line = e.getTime() + "," +
                         e.getSymbol() + "," +
                         e.getStrategy() + "," +
                         e.getType() + "," +
                         e.getPrice() + "," +
                         e.getQty() + "," +
                         e.getPnl() + "\n";
            fw.write(line);
            fw.flush(); // Force write to disk
            System.out.println("✅ Event saved to " + EVENT_FILE);
        }catch(Exception ex){
            System.err.println("❌ ERROR saving event to CSV file: " + EVENT_FILE);
            System.err.println("   Exception: " + ex.getClass().getName() + " - " + ex.getMessage());
            ex.printStackTrace();
        }
    }

    public void sendHistoricalTrades(WebSocketSession session) throws Exception {
        File file = new File(FILE);
        if (!file.exists()) {
            return;
        }
        try (
                BufferedReader br = new BufferedReader(new FileReader(file))
        ) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("symbol")) continue;
                String[] p = line.split(",");
                if (p.length < 6) continue;

                // Handle both old format (6 columns) and new format (7 columns with timestamp)
                String timestamp = (p.length >= 7) ? p[6] : String.valueOf(System.currentTimeMillis());

                session.sendMessage(
                        new TextMessage(
                                "{ \"type\":\"TRADE\", " +
                                        "\"symbol\":\"" + p[0] + "\"," +
                                        "\"strategy\":\"" + p[1] + "\"," +
                                        "\"entry\":" + p[2] + "," +
                                        "\"exit\":" + p[3] + "," +
                                        "\"qty\":" + p[4] + "," +
                                        "\"pnl\":" + p[5] + "," +
                                        "\"time\":" + timestamp +
                                        "}"
                        )
                );
            }
        }
    }

    public List<TradeRecord> getAll() {
        return trades;
    }

    public List<TradeEvent> getAllEvents() {
        return events;
    }

    @PostConstruct
    public void loadEvents(){
        File file = new File(EVENT_FILE);
        if(!file.exists()) {
            System.out.println("No trade_events.csv file found - starting fresh");
            return;
        }
        try(BufferedReader br = new BufferedReader(new FileReader(file))){
            String line;
            while((line=br.readLine())!=null){
                String[] p = line.split(",");
                if(p.length < 7) continue;
                TradeEvent e = new TradeEvent();
                e.setTime(Long.parseLong(p[0]));
                e.setSymbol(p[1]);
                e.setStrategy(p[2]);
                e.setType(p[3]);
                e.setPrice(Double.parseDouble(p[4]));
                e.setQty(Integer.parseInt(p[5]));
                e.setPnl(Double.parseDouble(p[6]));
                events.add(e);
            }
            System.out.println("✅ Loaded " + events.size() + " trade events from CSV");
        }catch(Exception e){
            System.out.println("❌ Error loading trade events: " + e.getMessage());
            e.printStackTrace();
        }
    }
}