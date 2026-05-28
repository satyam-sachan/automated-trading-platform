package com.satyam.trading2.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opencsv.bean.CsvToBeanBuilder;
import com.satyam.trading2.config.KiteConfig;
import com.satyam.trading2.datamodel.*;
import com.satyam.trading2.domain.service.OrderSanitizer;
import com.satyam.trading2.infrastructure.ratelimit.RateLimiter;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Holding;
import com.zerodhatech.models.Margin;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.StringReader;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;

@Service
@RequiredArgsConstructor
public class OrderServiceV2 {

    private final KiteConfig kiteConfig;
    private final RateLimiter rateLimiter;
    private final OrderSanitizer orderSanitizer;

    // ===== PERFORMANCE OPTIMIZATION: HTTP Client with connection pooling and timeouts =====
    // Connection pooling dramatically reduces latency for order placement
    // Aggressive timeouts ensure we don't wait too long for slow responses
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofMillis(500))  // Fast connection timeout
            .version(HttpClient.Version.HTTP_1_1)              // HTTP/1.1 for better broker compatibility
            .build();

    private final ObjectMapper objectMapper = new ObjectMapper();

    // ================= EXIT =================
    public String exitPosition(String symbol, int qty, boolean isHolding, String strategy) {
        String product = isHolding ? "CNC" : "MIS";
        return placeOrder(symbol, "SELL", "LIMIT", qty, 0, 0, product, strategy);
    }

    // ================= CANCEL =================
    public void cancelOrder(String orderId) {
        try {
            // 🚦 Rate limiting
            rateLimiter.acquire("cancelOrder");

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(kiteConfig.getBaseUrl() + "/orders/regular/" + orderId))
                    .header("Authorization", kiteConfig.getAuthHeader())
                    .DELETE()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            // Check for rate limit error
            try {
                JsonNode json = objectMapper.readTree(response.body());
                if (!"success".equals(json.get("status").asText())) {
                    String errorMsg = json.has("message") ? json.get("message").asText() : "Unknown error";

                    if (errorMsg.contains("Maximum allowed order requests exceeded") ||
                        errorMsg.contains("Too many requests") ||
                        errorMsg.contains("Rate limit exceeded")) {
                        System.err.println("🚨🚨🚨 KITE RATE LIMIT ERROR DETECTED in cancelOrder! Triggering circuit breaker");
                        rateLimiter.tripCircuitBreaker();
                    }
                }
            } catch (Exception parseEx) {
                // Ignore JSON parsing errors for cancel - not critical
            }

        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    // ================= CORE =================
    public String placeOrder(String symbol, String side, String type, int qty, double price, double trigger, String product, String strategy) {
             OrderRequest orderRequest =  orderSanitizer.sanitize(OrderRequest.builder().symbol(symbol).side(TradeSide.valueOf(side)).orderType(type).quantity(qty).price(price).triggerPrice(trigger).product(product).strategy(strategy).build());
             price = orderRequest.getPrice();
        try {
            // 🚦 Rate limiting - wait if necessary to respect 10 req/sec limit
            rateLimiter.acquire("placeOrder");

            // ===== OPTIMIZATION: Pre-build orderRequest body and URI to reduce processing time =====
            String body = "tradingsymbol=" + symbol + "&exchange=NSE" + "&transaction_type=" + side + "&order_type=" + type + "&quantity=" + qty + "&product=" + product + "&validity=DAY" + (price > 0 ? "&price=" + price : "") + (trigger > 0 ? "&trigger_price=" + trigger : "");

            // ===== OPTIMIZATION: Request with timeout to prevent hanging =====
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(kiteConfig.getBaseUrl() + "/orders/regular"))
                    .header("Authorization", kiteConfig.getAuthHeader())
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .timeout(java.time.Duration.ofMillis(2000))  // 2 second timeout for order placement
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode json = objectMapper.readTree(response.body());

            // Check for API errors
            if (!"success".equals(json.get("status").asText())) {
                String errorMsg = json.has("message") ? json.get("message").asText() : "Unknown error";

                // ===== CIRCUIT BREAKER: Detect rate limit error from Kite =====
                if (errorMsg.contains("Maximum allowed order requests exceeded") ||
                    errorMsg.contains("Too many requests") ||
                    errorMsg.contains("Rate limit exceeded")) {
                    System.err.println("🚨🚨🚨 KITE RATE LIMIT ERROR DETECTED! Triggering circuit breaker for 12 seconds");
                    rateLimiter.tripCircuitBreaker();
                }

                System.err.println("❌ Kite API Error for " + symbol + " " + side + " " + type + ": " + errorMsg);
                System.err.println("   Full response: " + response.body());
                return null;
            }

            return json.get("data").get("order_id").asText();

        } catch (Exception e) {
            System.err.println("❌ Exception placing order for " + symbol + " " + side + " " + type + ": " + e.getMessage());
            e.printStackTrace();
            return null;
        }
    }

    public String updateTargetOrder(String symbol, double target, int qty, String oldOrderId, boolean isHolding, String strategy) {
        try {
            // 🔥 1. Cancel old target order (if exists)
            if (oldOrderId != null) {
                try {
                    cancelOrder(oldOrderId);
                } catch (Exception e) {
                }
            }

            // 🔥 3. Place new LIMIT SELL
            String product = isHolding ? "CNC" : "MIS";
            String newOrderId = placeOrder(symbol, "SELL", "LIMIT", qty, target, 0, product, strategy);
            if (newOrderId != null) {
                System.out.println("🎯 Target updated " + symbol + " → " + target + " qty=" + qty + " orderId=" + newOrderId);
            }
            return newOrderId;

        } catch (Exception e) {
            System.err.println("❌ Failed to update target order for " + symbol + ": " + e.getMessage());
            e.printStackTrace();
            return null; // Return null to indicate failure
        }
    }

    public Map<String, Double> getPreviousClosePrices(List<String> symbols) {
        Map<String, Double> result = new HashMap<>();
        try {
            if (symbols == null || symbols.isEmpty()) {
                return result;
            }

            // Build query string: i=NSE:INFY&i=NSE:TCS...
            StringBuilder query = new StringBuilder();
            for (int i = 0; i < symbols.size(); i++) {
                if (i > 0) query.append("&");
                query.append("i=").append(symbols.get(i));
            }
            String url = kiteConfig.getBaseUrl() + "/quote?" + query;
            HttpRequest request = HttpRequest.newBuilder().uri(URI.create(url)).header("X-Kite-Version", "3").header("Authorization", kiteConfig.getAuthHeader()).GET().build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            JsonNode json = objectMapper.readTree(response.body());
            if (!"success".equals(json.get("status").asText())) {
                return result;
            }
            JsonNode data = json.get("data");
            for (String symbol : symbols) {
                JsonNode sNode = data.get(symbol);
                if (sNode == null) continue;
                JsonNode ohlc = sNode.get("ohlc");
                if (ohlc == null) continue;
                double prevClose = ohlc.get("close").asDouble();
                result.put(symbol, prevClose);
            }
        } catch (Exception e) {
        }
        return result;
    }

    public List<Position> getHoldings() {
        List<Position> holdings = new ArrayList<>();

        try {
            // 🚦 Rate limiting
            rateLimiter.acquire("getHoldings");

            // Call Kite API: GET /portfolio/holdings
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(kiteConfig.getBaseUrl() + "/portfolio/holdings"))
                    .header("X-Kite-Version", "3")
                    .header("Authorization", kiteConfig.getAuthHeader())
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            // 🔍 DEBUG: Log raw response
            System.out.println("📋 Holdings API Response Status: " + response.statusCode());
            System.out.println("📋 Holdings API Raw Response: " + response.body());

            JsonNode json = objectMapper.readTree(response.body());

            // Check if API call was successful
            if (!"success".equals(json.get("status").asText())) {
                System.err.println("❌ Failed to fetch holdings: " + json.get("message").asText());
                System.err.println("❌ Full response: " + response.body());
                return holdings;
            }

            // Parse the data array
            JsonNode data = json.get("data");

            // 🔍 DEBUG: Check data node
            if (data == null) {
                System.err.println("❌ Holdings data is NULL in response");
                return holdings;
            }

            if (!data.isArray()) {
                System.err.println("❌ Holdings data is not an array. Type: " + data.getNodeType());
                System.err.println("❌ Data content: " + data.toString());
                return holdings;
            }

            System.out.println("📊 Holdings data array size: " + data.size());

            if (data.isArray()) {
                for (JsonNode holdingNode : data) {
                    try {
                        // 🔍 DEBUG: Log each holding node
                        System.out.println("🔍 Processing holding node: " + holdingNode.toString());

                        String symbol = holdingNode.get("tradingsymbol").asText();
                        int quantity = Math.max(holdingNode.get("t1_quantity").asInt(), holdingNode.get("quantity").asInt());
                        double avgPrice = holdingNode.get("average_price").asDouble();

                        System.out.println("   Symbol: " + symbol + ", Qty: " + quantity + ", AvgPrice: " + avgPrice);

                        // Skip if quantity is 0
                        if (quantity <= 0) {
                            System.out.println("   ⏭️ Skipping " + symbol + " - quantity is " + quantity);
                            continue;
                        }

                        // Create Position object with HOLDING type
                        // Strategy will be set later when reconciling with existing positions
                        Position position = new Position(
                                symbol,
                                quantity,
                                avgPrice,
                                0, // target will be calculated later
                                true, // open
                                "Dip-Accumulator-Momentum", // strategy placeholder - will be updated during reconciliation
                                null, // entryOrderId
                                null, // stopLossOrderId
                                null, // targetOrderId
                                Position.PositionType.HOLDING
                        );

                        holdings.add(position);
                        System.out.println("   ✅ Added holding: " + symbol);
                    } catch (Exception e) {
                        System.err.println("❌ Failed to parse holding: " + e.getMessage());
                        e.printStackTrace();
                    }
                }
            }

            System.out.println("✅ Fetched " + holdings.size() + " holdings from Kite API");

        } catch (Exception e) {
            System.err.println("❌ Error fetching holdings: " + e.getMessage());
            e.printStackTrace();
        }

        return holdings;
    }

    public void convertToHolding(String symbol, int qty) {

        try {
            // 🚦 Rate limiting
            rateLimiter.acquire("convertToHolding");

            String body = "tradingsymbol=" + symbol +
                    "&exchange=NSE" +
                    "&position_type=day" +        // MIS position
                    "&transaction_type=BUY" +
                    "&quantity=" + qty +
                    "&old_product=MIS" +
                    "&new_product=CNC";

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(kiteConfig.getBaseUrl() + "/portfolio/positions"))
                    .header("Authorization", kiteConfig.getAuthHeader())
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .PUT(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> response =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            System.out.println("Convert to CNC response: " + response.body());

        } catch (Exception e) {
            throw new RuntimeException("Failed to convert to holding", e);
        }
    }

    /**
     * Fetch all orders created today from Kite API
     * Includes both open and completed orders
     *
     * @return List of Order objects representing today's orders
     */
    public List<Order> fetchOrders() {
        List<Order> orders = new ArrayList<>();

        try {
            // 🚦 Rate limiting
            rateLimiter.acquire("getAllOrders");

            // Call Kite API: GET /orders
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(kiteConfig.getBaseUrl() + "/orders"))
                    .header("X-Kite-Version", "3")
                    .header("Authorization", kiteConfig.getAuthHeader())
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode json = objectMapper.readTree(response.body());

            // Check if API call was successful
            if (!"success".equals(json.get("status").asText())) {
                System.err.println("❌ Failed to fetch orders: " + json.get("message").asText());
                return orders;
            }

            // Parse the data array
            JsonNode data = json.get("data");
            if (data != null && data.isArray()) {
                for (JsonNode orderNode : data) {
                    try {
                        Order order = objectMapper.treeToValue(orderNode, Order.class);
                        orders.add(order);
                    } catch (Exception e) {
                        System.err.println("Failed to parse order: " + e.getMessage());
                    }
                }
            }

            System.out.println("✅ Fetched " + orders.size() + " orders from Kite API");

        } catch (Exception e) {
            System.err.println("❌ Error fetching orders: " + e.getMessage());
            e.printStackTrace();
        }

        return orders;
    }

    public List<Instrument> populateInstrumentsData() {
        List<Instrument> instruments = new ArrayList<>();
        try {

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(kiteConfig.getBaseUrl() + "/instruments"))
                    .header("X-Kite-Version", "3")
                    .header("Authorization", kiteConfig.getAuthHeader())
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            // The response is in CSV format, not JSON
            // Parse CSV using OpenCSV library
            instruments = new CsvToBeanBuilder<Instrument>(new StringReader(response.body()))
                    .withType(Instrument.class)
                    .withIgnoreLeadingWhiteSpace(true)
                    .withFilter(line -> Objects.equals(line[9], "EQ"))
                    .build()
                    .parse();

            System.out.println("✅ Fetched " + instruments.size() + " instruments from Kite API");

        } catch (Exception e) {
            System.err.println("❌ Error fetching instruments: " + e.getMessage());
            e.printStackTrace();
        }
        return instruments;
    }

    public Double getMargin(){
        rateLimiter.acquire("getMargin");
        KiteConnect kiteConnect = new KiteConnect(kiteConfig.getApiKey());
        kiteConnect.setAccessToken(kiteConfig.getAccessToken());
        try {
            Margin equityMargin =  kiteConnect.getMargins().get("equity");
            Field field =  equityMargin.getClass().getDeclaredField("net");
            field.setAccessible(true);
            String value = (String) field.get(equityMargin);
            return Double.parseDouble(value);
        } catch (Exception | KiteException e) {
            e.printStackTrace();
        }
        return null;
    }
}