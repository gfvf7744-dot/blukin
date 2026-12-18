import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public class BlikinApp {
    static List<Map<String, String>> msgs = new CopyOnWriteArrayList<>();
    static Map<String, String> db = new ConcurrentHashMap<>();
    static Map<String, String> tokens = new ConcurrentHashMap<>();
    static Map<String, String> photos = new ConcurrentHashMap<>();
    static Map<String, Match> matches = new ConcurrentHashMap<>();
    static final String DATA_DIR = Files.exists(Paths.get("/data")) ? "/data" : ".";
    static final Path MSG_FILE = Paths.get(DATA_DIR, "blikin_msgs.txt");
    static final Path USR_FILE = Paths.get(DATA_DIR, "blikin_users.txt");
    static final Path PHO_FILE = Paths.get(DATA_DIR, "blikin_photos.txt");

    static class Match {
        String kind, white, black, turn, result = "", last = "-1";
        String[] board;
        long version = 1;
    }

    public static void main(String[] args) throws Exception {
        loadStorage();
        int port = System.getenv("PORT") != null ? Integer.parseInt(System.getenv("PORT")) : 8080;
        HttpServer s = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        s.createContext("/", e -> {
            if ("OPTIONS".equalsIgnoreCase(e.getRequestMethod())) { send(e, "text/plain", ""); return; }
            try {
                Path p = Paths.get("index.html");
                String html = Files.exists(p) ? Files.readString(p, StandardCharsets.UTF_8) : "<h1>index.html not found</h1>";
                send(e, "text/html; charset=UTF-8", html);
            } catch (Exception ex) { ex.printStackTrace(); }
        });
        s.createContext("/api/auth", e -> {
            if ("OPTIONS".equalsIgnoreCase(e.getRequestMethod())) { send(e, "text/plain", ""); return; }
            try {
                Map<String, String> d = parseJson(body(e));
                String l = d.getOrDefault("login", "").trim(), p = d.getOrDefault("pass", "").trim();
                if (l.length() < 4 || p.length() < 4) {
                    send(e, "application/json; charset=UTF-8", "{\"ok\":false,\"err\":\"От 4 символов!\"}");
                    return;
                }
                String k = l.toLowerCase();
                if ("reg".equals(d.get("mode")) && db.containsKey(k)) {
                    send(e, "application/json; charset=UTF-8", "{\"ok\":false,\"err\":\"Логин занят!\"}");
                    return;
                }
                if (db.containsKey(k) && !db.get(k).equals(p)) {
                    send(e, "application/json; charset=UTF-8", "{\"ok\":false,\"err\":\"Неверный пароль!\"}");
                    return;
                }
                if (!db.containsKey(k)) { db.put(k, p); saveUsers(); }
                String tok = UUID.randomUUID().toString();
                tokens.put(tok, k);
                send(e, "application/json; charset=UTF-8", "{\"ok\":true,\"token\":\"" + tok + "\",\"user\":\"" + esc(k) + "\"}");
            } catch (Exception ex) {
                ex.printStackTrace();
                send(e, "application/json; charset=UTF-8", "{\"ok\":false,\"err\":\"Ошибка сервера\"}");
            }
        });
        s.createContext("/api/send", e -> {
            if ("OPTIONS".equalsIgnoreCase(e.getRequestMethod())) { send(e, "text/plain", ""); return; }
            try {
                Map<String, String> m = parseJson(body(e));
                m.put("id", String.valueOf(System.nanoTime()));
                msgs.add(m);
                if (msgs.size() > 500) msgs.remove(0);
                saveMsgs();
                send(e, "application/json; charset=UTF-8", "{\"ok\":true}");
            } catch (Exception ex) { ex.printStackTrace(); send(e, "application/json; charset=UTF-8", "{\"ok\":false}"); }
        });
        s.createContext("/api/del", e -> {
            if ("OPTIONS".equalsIgnoreCase(e.getRequestMethod())) { send(e, "text/plain", ""); return; }
            try {
                String id = getP(e.getRequestURI().getQuery(), "id", "");
                msgs.removeIf(m -> id.equals(m.get("id")));
                saveMsgs();
                send(e, "application/json; charset=UTF-8", "{\"ok\":true}");
            } catch (Exception ex) { ex.printStackTrace(); send(e, "application/json; charset=UTF-8", "{\"ok\":false}"); }
        });
        s.createContext("/api/poll", e -> {
            if ("OPTIONS".equalsIgnoreCase(e.getRequestMethod())) { send(e, "text/plain", ""); return; }
            try {
                String q = e.getRequestURI().getQuery();
                String room = getP(q, "room", "General");
                String usr = getP(q, "user", "").toLowerCase();
                List<String> out = new ArrayList<>();
                Set<String> friends = new LinkedHashSet<>();
                for (Map<String, String> m : msgs) {
                    String r = m.getOrDefault("room", "");
                    if (r.startsWith("DM_")) {
                        String[] parts = r.substring(3).split("_");
                        if (parts.length == 2 && (parts[0].equals(usr) || parts[1].equals(usr))) {
                            friends.add(parts[0].equals(usr) ? parts[1] : parts[0]);
                        }
                    }
                    if (room.equals(r)) out.add(toJson(m));
                }
                List<String> fJson = new ArrayList<>();
                for (String f : friends) fJson.add("\"" + esc(f) + "\"");
                send(e, "application/json; charset=UTF-8", "{\"msgs\":[" + String.join(",", out) + "],\"friends\":[" + String.join(",", fJson) + "]}");
            } catch (Exception ex) { ex.printStackTrace(); send(e, "application/json; charset=UTF-8", "{\"msgs\":[],\"friends\":[]}"); }
        });
        s.createContext("/api/users", e -> {
            if ("OPTIONS".equalsIgnoreCase(e.getRequestMethod())) { send(e, "text/plain", ""); return; }
            try {
                String q = getP(e.getRequestURI().getQuery(), "q", "").toLowerCase();
                List<String> list = new ArrayList<>();
                for (String u : db.keySet()) if (q.isEmpty() || u.contains(q)) list.add("\"" + esc(u) + "\"");
                send(e, "application/json; charset=UTF-8", "{\"users\":[" + String.join(",", list) + "]}");
            } catch (Exception ex) { ex.printStackTrace(); send(e, "application/json; charset=UTF-8", "{\"users\":[]}"); }
        });
        s.createContext("/api/profile", e -> {
            if ("OPTIONS".equalsIgnoreCase(e.getRequestMethod())) { send(e, "text/plain", ""); return; }
            try {
                String auth = e.getRequestHeaders().getFirst("Authorization");
                String usr = (auth != null && auth.startsWith("Bearer ")) ? tokens.getOrDefault(auth.substring(7), "") : "";
                if ("POST".equalsIgnoreCase(e.getRequestMethod()) && !usr.isEmpty()) {
                    Map<String, String> d = parseJson(body(e));
                    if (d.containsKey("photo")) { photos.put(usr, d.get("photo")); savePhotos(); }
                }
                send(e, "application/json; charset=UTF-8", toJson(photos));
            } catch (Exception ex) { ex.printStackTrace(); send(e, "application/json; charset=UTF-8", "{}"); }
        });
        s.createContext("/api/game", e -> {
            if ("OPTIONS".equalsIgnoreCase(e.getRequestMethod())) { send(e, "text/plain", ""); return; }
            try {
                String auth = e.getRequestHeaders().getFirst("Authorization");
                String usr = (auth != null && auth.startsWith("Bearer ")) ? tokens.getOrDefault(auth.substring(7), "") : "";
                Map<String, String> d = parseJson(body(e));
                String to = d.getOrDefault("to", "").toLowerCase();
                String kind = d.getOrDefault("kind", "chess");
                String action = d.getOrDefault("action", "state");
                if (usr.isEmpty() || to.isEmpty()) { send(e, "application/json; charset=UTF-8", "{\"err\":\"Нет игрока\"}"); return; }
                String[] pair = new String[]{usr, to}; Arrays.sort(pair);
                String key = kind + ":" + pair[0] + ":" + pair[1];
                Match m = matches.computeIfAbsent(key, k -> newMatch(kind, pair[0], pair[1]));
                synchronized (m) {
                    if ("reset".equals(action)) {
                        Match nm = newMatch(kind, m.black, m.white);
                        matches.put(key, nm); m = nm;
                    } else if ("move".equals(action) && usr.equals(m.turn) && m.result.isEmpty()) {
                        int a = Integer.parseInt(d.getOrDefault("a", "-1"));
                        int b = Integer.parseInt(d.getOrDefault("b", "-1"));
                        applyMove(m, a, b);
                    }
                    send(e, "application/json; charset=UTF-8", "{\"version\":\"" + m.version + "\",\"kind\":\"" + m.kind + "\",\"white\":\"" + m.white + "\",\"black\":\"" + m.black + "\",\"turn\":\"" + m.turn + "\",\"result\":\"" + m.result + "\",\"last\":\"" + m.last + "\",\"board\":\"" + String.join(",", m.board) + "\"}");
                }
            } catch (Exception ex) { ex.printStackTrace(); send(e, "application/json; charset=UTF-8", "{\"err\":\"Ошибка игры\"}"); }
        });
        s.setExecutor(Executors.newCachedThreadPool());
        s.start();
        System.out.println("BlikinApp started on port " + port);
    }
    static Match newMatch(String kind, String w, String b) {
        Match m = new Match(); m.kind = kind; m.white = w; m.black = b; m.turn = w;
        if ("ttt".equals(kind)) { m.board = new String[9]; Arrays.fill(m.board, ""); }
        else if ("fight".equals(kind)) { m.board = new String[]{"100", "100"}; }
        else if ("ck".equals(kind)) {
            m.board = new String[64];
            for (int i = 0; i < 64; i++) {
                int r = i / 8, c = i % 8;
                m.board[i] = ((r + c) % 2 == 1) ? (r < 3 ? "b" : (r > 4 ? "w" : "")) : "";
            }
        } else {
            m.board = new String[]{
                "♜","♞","♝","♛","♚","♝","♞","♜","♟","♟","♟","♟","♟","♟","♟","♟",
                "","","","","","","","", "","","","","","","","",
                "","","","","","","","", "","","","","","","","",
                "♙","♙","♙","♙","♙","♙","♙","♙","♖","♘","♗","♕","♔","♗","♘","♖"
            };
        }
        return m;
    }

    static void applyMove(Match m, int a, int b) {
        if ("ttt".equals(m.kind)) {
            if (b < 0 || b >= 9 || !m.board[b].isEmpty()) return;
            m.board[b] = m.turn.equals(m.white) ? "❌" : "⭕";
            m.last = String.valueOf(b);
            int[][] ls = {{0,1,2},{3,4,5},{6,7,8},{0,3,6},{1,4,7},{2,5,8},{0,4,8},{2,4,6}};
            for (int[] l : ls) if (!m.board[l[0]].isEmpty() && m.board[l[0]].equals(m.board[l[1]]) && m.board[l[1]].equals(m.board[l[2]])) m.result = m.turn;
            if (m.result.isEmpty() && Arrays.stream(m.board).noneMatch(String::isEmpty)) m.result = "draw";
        } else if ("fight".equals(m.kind)) {
            int dmg = b == 0 ? 12 : (b == 1 ? 18 : 8);
            int idx = m.turn.equals(m.white) ? 1 : 0;
            int hp = Math.max(0, Integer.parseInt(m.board[idx]) - dmg);
            m.board[idx] = String.valueOf(hp);
            if (hp == 0) m.result = m.turn;
        } else {
            if (a < 0 || a >= 64 || b < 0 || b >= 64 || m.board[a].isEmpty()) return;
            m.board[b] = m.board[a]; m.board[a] = ""; m.last = String.valueOf(b);
            if ("ck".equals(m.kind)) {
                int dr = (b / 8) - (a / 8), dc = (b % 8) - (a % 8);
                if (Math.abs(dr) >= 2 && Math.abs(dr) == Math.abs(dc)) {
                    int sr = Integer.signum(dr), sc = Integer.signum(dc);
                    for (int r = a / 8 + sr, c = a % 8 + sc; r != b / 8; r += sr, c += sc) m.board[r * 8 + c] = "";
                }
                if ("w".equals(m.board[b]) && b / 8 == 0) m.board[b] = "W";
                if ("b".equals(m.board[b]) && b / 8 == 7) m.board[b] = "B";
            } else {
                if ("♙".equals(m.board[b]) && b / 8 == 0) m.board[b] = "♕";
                if ("♟".equals(m.board[b]) && b / 8 == 7) m.board[b] = "♛";
            }
        }
        m.turn = m.turn.equals(m.white) ? m.black : m.white;
        m.version++;
    }

    static String body(HttpExchange e) throws IOException {
        try (InputStream is = e.getRequestBody()) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static void send(HttpExchange e, String ct, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        e.getResponseHeaders().set("Content-Type", ct);
        e.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        e.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization");
        e.sendResponseHeaders(200, b.length);
        try (OutputStream os = e.getResponseBody()) { os.write(b); }
    }

    static String getP(String q, String k, String def) {
        if (q == null) return def;
        for (String p : q.split("&")) {
            int i = p.indexOf('=');
            if (i > 0 && p.substring(0, i).equals(k)) return URLDecoder.decode(p.substring(i + 1), StandardCharsets.UTF_8);
        }
        return def;
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }

    static String toJson(Map<String, String> m) {
        List<String> p = new ArrayList<>();
        for (Map.Entry<String, String> e : m.entrySet()) {
            p.add("\"" + esc(e.getKey()) + "\":\"" + esc(e.getValue()) + "\"");
        }
        return "{" + String.join(",", p) + "}";
    }

    static Map<String, String> parseJson(String s) {
        Map<String, String> m = new LinkedHashMap<>();
        if (s == null || s.isEmpty()) return m;
        int i = 0, n = s.length();
        while (i < n) {
            int k1 = s.indexOf('"', i); if (k1 < 0) break;
            int k2 = s.indexOf('"', k1 + 1); if (k2 < 0) break;
            String key = s.substring(k1 + 1, k2);
            int col = s.indexOf(':', k2 + 1); if (col < 0) break;
            int v1 = col + 1; while (v1 < n && s.charAt(v1) <= ' ') v1++;
            if (v1 >= n) break;
            if (s.charAt(v1) == '"') {
                StringBuilder sb = new StringBuilder(); int j = v1 + 1;
                while (j < n && s.charAt(j) != '"') {
                    if (s.charAt(j) == '\\' && j + 1 < n) {
                        char nx = s.charAt(j + 1);
                        if (nx == 'n') sb.append('\n');
                        else if (nx == 'r') sb.append('\r');
                        else if (nx == 't') sb.append('\t');
                        else sb.append(nx);
                        j += 2;
                    } else sb.append(s.charAt(j++));
                }
                m.put(key, sb.toString()); i = j + 1;
            } else {
                int j = v1; while (j < n && s.charAt(j) != ',' && s.charAt(j) != '}') j++;
                m.put(key, s.substring(v1, j).trim()); i = j + 1;
            }
        }
        return m;
    }

    static synchronized void saveMsgs() {
        try { List<String> l = new ArrayList<>(); for (Map<String, String> m : msgs) l.add(toJson(m)); Files.write(MSG_FILE, l, StandardCharsets.UTF_8); } catch (Exception ignored) {}
    }

    static synchronized void saveUsers() {
        try { List<String> l = new ArrayList<>(); for (Map.Entry<String, String> e : db.entrySet()) l.add(e.getKey() + ":" + e.getValue()); Files.write(USR_FILE, l, StandardCharsets.UTF_8); } catch (Exception ignored) {}
    }

    static synchronized void savePhotos() {
        try { Files.writeString(PHO_FILE, toJson(photos), StandardCharsets.UTF_8); } catch (Exception ignored) {}
    }

    static void loadStorage() {
        try {
            if (Files.exists(USR_FILE)) for (String l : Files.readAllLines(USR_FILE, StandardCharsets.UTF_8)) { int i = l.indexOf(':'); if (i > 0) db.put(l.substring(0, i), l.substring(i + 1)); }
            if (Files.exists(MSG_FILE)) for (String l : Files.readAllLines(MSG_FILE, StandardCharsets.UTF_8)) if (!l.isBlank()) msgs.add(parseJson(l));
            if (Files.exists(PHO_FILE)) photos.putAll(parseJson(Files.readString(PHO_FILE, StandardCharsets.UTF_8)));
        } catch (Exception ignored) {}
    }
}
