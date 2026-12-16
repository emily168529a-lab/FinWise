
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.Executors;

public class FinanceServer {

    private static final int PORT = resolvePort();
    private static final Path DATA_FILE = Path.of("finance_data.json");
    private static final Path HTML_FILE = Path.of("web", "index.html");
    private static final Object LOCK = new Object();

    static double monthlyBudget = 25000.0;
    static List<Map<String, Object>> transactions = new ArrayList<>();

    private static int resolvePort() {
        String envPort = System.getenv("PORT");
        if (envPort != null && !envPort.isBlank()) {
            try {
                return Integer.parseInt(envPort.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return 8080;
    }

    public static void main(String[] args) throws IOException {
        loadOrSeedData();

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);

        // 1. Serve Frontend
        server.createContext("/", ex -> {
            if (!Files.exists(HTML_FILE)) {
                send(ex, 404, "text/plain", "Missing web/index.html");
                return;
            }
            byte[] html = Files.readAllBytes(HTML_FILE);
            ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, html.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(html); }
        });

        // 2. GET /api/finance
        server.createContext("/api/finance", ex -> {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                send(ex, 405, "application/json", "{\"error\":\"Method not allowed\"}");
                return;
            }
            synchronized (LOCK) {
                send(ex, 200, "application/json", toJsonState());
            }
        });

        // 3. PUT /api/budget
        server.createContext("/api/budget", ex -> {
            if (!"PUT".equalsIgnoreCase(ex.getRequestMethod())) {
                send(ex, 405, "application/json", "{\"error\":\"Method not allowed\"}");
                return;
            }
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Double budget = parseNumberField(body, "monthlyBudget");
            if (budget == null || budget < 0) {
                send(ex, 400, "application/json", "{\"error\":\"Invalid budget\"}");
                return;
            }
            synchronized (LOCK) {
                monthlyBudget = budget;
                saveData();
            }
            send(ex, 200, "application/json", String.format(Locale.US, "{\"monthlyBudget\":%.2f}", monthlyBudget));
        });

        // 4. POST /api/transactions and DELETE /api/transactions/{id}
        server.createContext("/api/transactions", ex -> {
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();

            
            if ("POST".equalsIgnoreCase(method)) {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String title = parseStringField(body, "title");
                Double amount = parseNumberField(body, "amount");
                String type = parseStringField(body, "type");
                String category = parseStringField(body, "category");
                String date = parseStringField(body, "date");

                if (title.isBlank() || amount == null || amount <= 0 ||
                    (!"income".equals(type) && !"expense".equals(type)) || category.isBlank()) {
                    send(ex, 400, "application/json", "{\"error\":\"Invalid fields\"}");
                    return;
                }

                Map<String, Object> tx = new LinkedHashMap<>();
                tx.put("id", System.currentTimeMillis());
                tx.put("title", title.trim());
                tx.put("amount", amount);
                tx.put("type", type);
                tx.put("category", category);
                tx.put("date", date.isBlank() ? LocalDate.now().toString() : date);

                synchronized (LOCK) {
                    transactions.add(0, tx);
                    saveData();
                }
                send(ex, 201, "application/json", txToJson(tx));

            } else if ("DELETE".equalsIgnoreCase(method) && path.startsWith("/api/transactions/")) {
                long id;
                try {
                    id = Long.parseLong(path.substring("/api/transactions/".length()));
                } catch (NumberFormatException e) {
                    send(ex, 400, "application/json", "{\"error\":\"Invalid ID\"}");
                    return;
                }
                boolean removed;
                synchronized (LOCK) {
                    removed = transactions.removeIf(t -> ((Number) t.get("id")).longValue() == id);
                    if (removed) saveData();
                }
                send(ex, removed ? 200 : 404, "application/json",
                    removed ? "{\"success\":true}" : "{\"error\":\"Not found\"}");
            } else {
                send(ex, 405, "application/json", "{\"error\":\"Method not allowed\"}");
            }
        });

        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("Server running at http://localhost:" + PORT);
    }

    private static void loadOrSeedData() throws IOException {
        if (!Files.exists(DATA_FILE)) {
            String today = LocalDate.now().toString();
            transactions.add(makeTx(1001L, "Monthly Allowance", 30000.0, "income", "Income", today));
            transactions.add(makeTx(1002L, "Groceries", 3200.0, "expense", "Food", today));
            transactions.add(makeTx(1003L, "Commute Pass", 1200.0, "expense", "Transport", today));
            saveData();
            return;
        }
        String raw = Files.readString(DATA_FILE, StandardCharsets.UTF_8);
        Double b = parseNumberField(raw, "monthlyBudget");
        if (b != null) monthlyBudget = b;

        for (String obj : raw.split("\\},\\s*\\{")) {
            String title = parseStringField(obj, "title");
            Double amt = parseNumberField(obj, "amount");
            String type = parseStringField(obj, "type");
            String cat = parseStringField(obj, "category");
            String date = parseStringField(obj, "date");
            Double idVal = parseNumberField(obj, "id");
            if (!title.isBlank() && amt != null) {
                long id = idVal != null ? idVal.longValue() : System.currentTimeMillis();
                transactions.add(makeTx(id, title, amt, type, cat, date));
            }
        }
    }

    private static Map<String, Object> makeTx(long id, String title, double amount, String type, String category, String date) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("title", title);
        m.put("amount", amount);
        m.put("type", type);
        m.put("category", category);
        m.put("date", date);
        return m;
    }

    private static void saveData() throws IOException {
        Files.writeString(DATA_FILE, toJsonState(), StandardCharsets.UTF_8);
    }

    private static String toJsonState() {
        List<String> items = new ArrayList<>();
        for (Map<String, Object> tx : transactions) items.add(txToJson(tx));
        return String.format(Locale.US, "{\"monthlyBudget\":%.2f,\"transactions\":[%s]}",
            monthlyBudget, String.join(",", items));
    }

    private static String txToJson(Map<String, Object> tx) {
        return String.format(Locale.US,
            "{\"id\":%d,\"title\":\"%s\",\"amount\":%.2f,\"type\":\"%s\",\"category\":\"%s\",\"date\":\"%s\"}",
            ((Number) tx.get("id")).longValue(),
            escape(String.valueOf(tx.get("title"))),
            ((Number) tx.get("amount")).doubleValue(),
            escape(String.valueOf(tx.get("type"))),
            escape(String.valueOf(tx.get("category"))),
            escape(String.valueOf(tx.get("date")))
        );
    }

    private static String parseStringField(String text, String key) {
        String marker = "\"" + key + "\"";
        int idx = text.indexOf(marker);
        if (idx == -1) return "";
        int colon = text.indexOf(':', idx + marker.length());
        int q1 = text.indexOf('"', colon + 1);
        int q2 = text.indexOf('"', q1 + 1);
        return (q1 != -1 && q2 != -1) ? text.substring(q1 + 1, q2) : "";
    }

    private static Double parseNumberField(String text, String key) {
        String marker = "\"" + key + "\"";
        int idx = text.indexOf(marker);
        if (idx == -1) return null;
        int colon = text.indexOf(':', idx + marker.length());
        if (colon == -1) return null;
        String rest = text.substring(colon + 1).replaceAll("^\\s+", "");
        StringBuilder num = new StringBuilder();
        for (char c : rest.toCharArray()) {
            if (Character.isDigit(c) || c == '.' || c == '-') num.append(c);
            else if (num.length() > 0) break;
        }
        try {
            return num.length() > 0 ? Double.parseDouble(num.toString()) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void send(HttpExchange ex, int code, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }
}
