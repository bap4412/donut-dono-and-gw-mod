package g;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.*;
import java.util.regex.*;
import net.fabricmc.loader.api.FabricLoader;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvent;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;

public class Mod implements ClientModInitializer {
    // Anchored at the start, so a player typing "x paid you" in chat doesn't count.
    static final Pattern PAID = Pattern.compile("^(\\.?\\w{3,16}) paid you \\$\\s?([\\d,]+(?:\\.\\d+)?)\\s?([KMBT]?)", Pattern.CASE_INSENSITIVE);

    static final Map<String, String> entries = new LinkedHashMap<>(); // twitch user -> ign
    static final Map<String, Integer> guesses = new LinkedHashMap<>();
    static final Map<String, Double> bids = new LinkedHashMap<>();
    static final Deque<String> payouts = new ArrayDeque<>();
    static final List<String> winners = new ArrayList<>();
    static boolean open;
    static String game = "", word = "", prize = "1M", banner = "", sub = "";
    static int count = 1, secret;
    static long bannerAt, spinAt, auctionEnd;
    record Alert(String title, String text, double amount, int tier) {}
    static final Deque<Alert> alerts = new ArrayDeque<>();
    static Alert current;
    static int beats; // follow-up booms played so far
    static List<String> wheel = new ArrayList<>();
    static final Map<String, String> saved = new LinkedHashMap<>(); // real entries during a test
    static boolean testing, savedOpen;
    static long testDue;
    // Bit donors waiting for a visit. Saved to disk so nobody who paid gets forgotten.
    static final Map<String, String> visits = new LinkedHashMap<>(), known = new HashMap<>();
    static final Set<String> noName = new HashSet<>();
    static final java.nio.file.Path FILE = FabricLoader.getInstance().getConfigDir().resolve("giveaway-visits.txt");
    static long nextSpin;
    static String tpTarget = "";
    static final Random random = new java.security.SecureRandom();

    @Override
    public void onInitializeClient() {
        load();
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, ctx) -> dispatcher.register(
            ClientCommands.literal("test").then(ClientCommands.literal("bits").executes(c -> {
                    cheer("testviewer", "!join TestViewer", 100);
                    return 1;
                })).then(ClientCommands.literal("dono")
                .then(ClientCommands.argument("amount", StringArgumentType.word()).executes(c -> {
                    String a = StringArgumentType.getString(c, "amount");
                    if (a.equalsIgnoreCase("all")) {
                        for (double v : new double[]{5e6, 5e7, 5e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14}) alert("TestViewer", v);
                        return 1;
                    }
                    if (!a.matches("\\d{1,6}(\\.\\d+)?[kKmMbBtT]?")) {
                        c.getSource().sendError(Component.literal("Use an amount like 500, 100k or 2.5m"));
                        return 0;
                    }
                    String unit = a.substring(a.length() - 1).matches("\\d") ? "" : a.substring(a.length() - 1);
                    double value = parse(a.substring(0, a.length() - unit.length()), unit);
                    if (value < 1e6 || value >= 1e15) {
                        c.getSource().sendError(Component.literal("Donos go from 1m to 999t"));
                        return 0;
                    }
                    alert("TestViewer", value);
                    return 1;
                })))));
        KeyMapping key = KeyMappingHelper.registerKeyMapping(new KeyMapping("Giveaway menu",
                InputConstants.KEY_RSHIFT, KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (key.consumeClick()) mc.gui.setScreen(new Menu());
            if (nextSpin > 0 && System.currentTimeMillis() >= nextSpin && mc.player != null) spinVisit();
            if (testDue > 0 && System.currentTimeMillis() >= testDue) {
                testDue = 0;
                if (game.equals("guess")) {
                    for (String viewer : entries.keySet()) guesses.put(viewer, 1 + random.nextInt(100));
                    drawGuess();
                } else if (game.equals("race")) {
                    winners.addAll(entries.values().stream().limit(count).toList());
                    finish();
                }
            }
            if (auctionEnd > 0 && System.currentTimeMillis() >= auctionEnd) endAuction();
        });
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (overlay) return;
            Matcher m = PAID.matcher(ChatFormatting.stripFormatting(message.getString()));
            if (m.find()) {
                dono(m.group(1), parse(m.group(2), m.group(3)));
            }
        });
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("streamgiveaway", "hud"), (g, delta) -> hud(g));
    }

    static String money(double v) {
        String[] s = {"", "K", "M", "B", "T"};
        int i = 0;
        while (v >= 1000 && i < 4) { v /= 1000; i++; }
        return java.math.BigDecimal.valueOf(v).setScale(2, java.math.RoundingMode.DOWN)
                .stripTrailingZeros().toPlainString() + s[i];
    }

    static double parse(String number, String unit) {
        double mult = switch (unit.toUpperCase()) {
            case "K" -> 1e3; case "M" -> 1e6; case "B" -> 1e9; case "T" -> 1e12; default -> 1;
        };
        return Double.parseDouble(number.replace(",", "")) * mult;
    }

    static void show(String title, String text) {
        alerts.add(new Alert(title, text, 0, 1));
    }

    /** 0 = small (up to 20M), 1 = over 20M, 2 = 100M+, 3 = 1B+, 4 = 10B+ ... 8 = 100T+ */
    static int tier(double v) {
        if (v <= 2e7) return 0;
        int t = 1;
        for (double step = 1e8; v >= step && t < 8; step *= 10) t++;
        return t;
    }

    /** First digit and size of the amount, e.g. 537B is 500B. Capped at 900T. */
    static double milestone(double v) {
        double unit = 1e6;
        while (v >= unit * 10 && unit < 1e14) unit *= 10;
        return Math.min(9, Math.floor(v / unit)) * unit;
    }

    /** Visual only: never counts as a bid or queues a payment. Starts at 10M. */
    static void alert(String ign, double amount) {
        if (amount < 1e6) return;
        alerts.add(new Alert(money(milestone(amount)) + " DONO!", ign, amount, tier(amount)));
    }

    static void play(SoundEvent sound, float pitch) {
        Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(sound, pitch));
    }

    static void dono(String ign, double amount) {
        if (amount < 1e6) { // too small to count; hand it back if it was meant as a bid
            if (auctionEnd > 0) payouts.add("/pay " + ign + " " + money(amount));
            return;
        }
        totals.merge(ign, amount, Double::sum);
        saveBoard();
        if (auctionEnd > 0) {
            double top = bids.values().stream().mapToDouble(d -> d).max().orElse(0);
            double total = bids.merge(ign, amount, Double::sum);
            if (total > top) {
                auctionEnd = Math.max(auctionEnd, System.currentTimeMillis() + 10_000);
                alerts.add(new Alert("NEW TOP BID", ign, total, tier(total)));
                return;
            }
        }
        alert(ign, amount);
    }

    static List<Map.Entry<String, Double>> ranked() {
        return bids.entrySet().stream().sorted((a, b) -> Double.compare(b.getValue(), a.getValue())).toList();
    }

    static void endAuction() {
        auctionEnd = 0;
        var r = ranked();
        if (r.isEmpty()) { show("AUCTION OVER", "no bids"); return; }
        // Everyone except the winner gets a refund queued.
        for (var e : r.subList(1, r.size())) payouts.add("/pay " + e.getKey() + " " + money(e.getValue()));
        show("SOLD!", r.get(0).getKey() + " for $" + money(r.get(0).getValue()));
        bids.clear();
    }

    static final Map<String, Double> totals = new HashMap<>();
    static final java.nio.file.Path BOARD = FabricLoader.getInstance().getConfigDir().resolve("giveaway-board.txt");

    static void saveBoard() {
        try {
            java.nio.file.Files.write(BOARD, totals.entrySet().stream().map(e -> e.getKey() + " " + e.getValue()).toList());
        } catch (java.io.IOException e) {
            System.err.println("Could not save " + BOARD);
        }
    }

    static void load() {
        try {
            if (java.nio.file.Files.exists(BOARD))
                for (String line : java.nio.file.Files.readAllLines(BOARD)) {
                    String[] p = line.split(" ");
                    if (p.length == 2) totals.put(p[0], Double.parseDouble(p[1]));
                }
        } catch (java.io.IOException | NumberFormatException e) {
            System.err.println("Could not read " + BOARD);
        }
        try {
            if (java.nio.file.Files.exists(FILE))
                for (String line : java.nio.file.Files.readAllLines(FILE)) {
                    String[] p = line.split(" ");
                    if (p.length == 2) visits.put(p[0], p[1]);
                }
        } catch (java.io.IOException e) {
            System.err.println("Could not read " + FILE);
        }
        if (!visits.isEmpty()) nextSpin = System.currentTimeMillis() + 1_800_000;
    }

    static void save() {
        try {
            java.nio.file.Files.write(FILE, visits.entrySet().stream().map(e -> e.getKey() + " " + e.getValue()).toList());
        } catch (java.io.IOException e) {
            show("SAVE FAILED", "write down your visit list");
        }
    }

    static void addVisit(String user, String ign) {
        visits.put(user, ign);
        if (nextSpin == 0) nextSpin = System.currentTimeMillis() + 1_800_000; // 30 minutes
        save();
        show("VISIT SECURED", ign + " is on the wheel");
    }

    static void cheer(String user, String msg, int bits) {
        String[] p = msg.split("\\s+");
        for (int i = 0; i + 1 < p.length; i++)
            if (p[i].equalsIgnoreCase("!join") && p[i + 1].matches("\\.?\\w{3,16}")) known.put(user, p[i + 1]);
        show(bits + " BITS!", "thank you " + user);
        if (known.containsKey(user)) addVisit(user, known.get(user));
        else {
            noName.add(user);
            show("TYPE !join (ign)", user + ", to claim your visit");
        }
    }

    static void spinVisit() {
        if (visits.isEmpty()) { nextSpin = 0; return; }
        if (!game.isEmpty() || spinAt > 0) return; // waits for the current game
        List<String> pool = new ArrayList<>(visits.values());
        Collections.shuffle(pool, random);
        winners.clear();
        winners.add(pool.get(0));
        wheel = new ArrayList<>(pool.subList(0, Math.min(24, pool.size())));
        Collections.shuffle(wheel, random);
        game = "visit";
        spinAt = System.currentTimeMillis();
        nextSpin = 0;
    }

    static void chat(String user, String msg) {
        String[] p = msg.split("\\s+");
        if (p.length == 2 && p[0].equalsIgnoreCase("!join") && p[1].matches("\\.?\\w{3,16}")) {
            known.put(user, p[1]);
            if (noName.remove(user)) addVisit(user, p[1]);
        }
        if (p.length == 2 && p[0].equalsIgnoreCase("!join") && open) {
            String ign = p[1];
            if (ign.matches("\\.?\\w{3,16}") && entries.values().stream().noneMatch(ign::equalsIgnoreCase))
                entries.putIfAbsent(user, ign);
        }
        if (!entries.containsKey(user)) return;
        if (game.equals("guess") && p.length == 2 && p[0].equalsIgnoreCase("!guess") && p[1].matches("\\d{1,3}"))
            guesses.putIfAbsent(user, Integer.parseInt(p[1]));
        if (game.equals("race") && msg.equalsIgnoreCase(word) && !winners.contains(entries.get(user))) {
            winners.add(entries.get(user));
            if (winners.size() >= Math.min(count, entries.size())) finish();
        }
    }

    static void start(String type) {
        if (entries.isEmpty()) { show("NO ENTRIES", "viewers type !join (ign)"); return; }
        if (!game.isEmpty() || spinAt > 0) return;
        open = false; winners.clear(); guesses.clear(); game = type;
        if (type.equals("wheel")) {
            List<String> pool = new ArrayList<>(entries.values());
            Collections.shuffle(pool, random);
            winners.addAll(pool.subList(0, Math.min(count, pool.size())));
            wheel = new ArrayList<>(pool.subList(0, Math.min(24, pool.size())));
            Collections.shuffle(wheel, random);
            spinAt = System.currentTimeMillis();
            Minecraft.getInstance().gui.setScreen(null);
        } else if (type.equals("guess")) {
            secret = 1 + random.nextInt(100);
            show("GUESS 1-100", "type !guess (number), then streamer presses Draw");
        } else {
            word = "go" + (1000 + random.nextInt(9000));
            show("REACTION RACE", "first to type " + word + " wins");
        }
    }

    /** Practice round with fake viewers. Never queues a payment. */
    static void test(String type) {
        if (!game.isEmpty() || spinAt > 0) return;
        saved.clear(); saved.putAll(entries); savedOpen = open;
        entries.clear();
        for (int i = 1; i <= 8; i++) entries.put("test" + i, "TestViewer" + i);
        testing = true;
        start(type);
        testDue = type.equals("wheel") ? 0 : System.currentTimeMillis() + 5000;
        Minecraft.getInstance().gui.setScreen(null);
    }

    static void endTest() {
        entries.clear(); entries.putAll(saved);
        open = savedOpen; testing = false; testDue = 0;
    }

    static void drawGuess() {
        if (!game.equals("guess") || guesses.isEmpty()) return;
        guesses.entrySet().stream().sorted(Comparator.comparingInt(e -> Math.abs(e.getValue() - secret)))
                .limit(count).forEach(e -> winners.add(entries.get(e.getKey())));
        finish();
    }

    static void finish() {
        if (game.equals("visit")) {
            tpTarget = winners.get(0);
            visits.values().remove(tpTarget);
            save();
            game = "";
            if (!visits.isEmpty()) nextSpin = System.currentTimeMillis() + 1_800_000;
            show("VISIT TIME!", tpTarget + " is next");
            return;
        }
        if (!testing) for (String w : winners) payouts.add("/pay " + w + " " + prize);
        show((testing ? "TEST: " : "") + "WINNERS  $" + prize + " each", String.join(", ", winners));
        game = "";
        if (testing) endTest();
    }

    static void reset() {
        testing = false; testDue = 0;
        if (nextSpin == 0 && !visits.isEmpty()) nextSpin = System.currentTimeMillis() + 1_800_000;
        entries.clear(); guesses.clear(); winners.clear(); game = ""; spinAt = 0; open = false;
    }

    /** Rounded dark card with a glowing outline. */
    static void panel(GuiGraphicsExtractor g, int x, int y, int w, int h, int accent) {
        g.fill(x + 2, y, x + w - 2, y + h, accent);
        g.fill(x, y + 2, x + w, y + h - 2, accent);
        g.fill(x + 1, y + 1, x + w - 1, y + h - 1, accent);
        g.fill(x + 2, y + 1, x + w - 2, y + h - 1, 0xF0140C26);
        g.fill(x + 1, y + 2, x + w - 1, y + h - 2, 0xF0140C26);
        g.fill(x + 3, y + 2, x + w - 3, y + 3, 0x40FFFFFF);
    }

    static int tag(GuiGraphicsExtractor g, int x, int y, String text, int accent) {
        var font = Minecraft.getInstance().font;
        panel(g, x, y, font.width(text) + 12, 15, accent);
        g.text(font, text, x + 6, y + 4, accent);
        return y + 17;
    }

    static void hud(GuiGraphicsExtractor g) {
        var font = Minecraft.getInstance().font;
        int w = g.guiWidth(), h = g.guiHeight();
        long now = System.currentTimeMillis();
        int row = 6;
        if (open) row = tag(g, 6, row, "TYPE !join (ign)  •  " + entries.size() + " IN", 0xFF33FF99);
        if (auctionEnd > 0) {
            row = tag(g, 6, row, "AUCTION  " + Math.max(0, (auctionEnd - now) / 1000) + "s", 0xFFFFAA00);
            var r = ranked();
            for (int i = 0; i < Math.min(3, r.size()); i++)
                row = tag(g, 6, row, (i + 1) + ". " + r.get(i).getKey() + "  $" + money(r.get(i).getValue()), 0xFFFFD060);
        }
        if (!visits.isEmpty() && nextSpin > 0) {
            long left = Math.max(0, (nextSpin - now) / 1000);
            tag(g, 6, row, "VISIT WHEEL " + left / 60 + ":" + String.format("%02d", left % 60) + "  •  " + visits.size(), 0xFFDD88FF);
        }
        var top = totals.entrySet().stream().sorted((a, b) -> Double.compare(b.getValue(), a.getValue())).limit(5).toList();
        if (!top.isEmpty()) {
            int bx = w - 126, by = 62;
            panel(g, bx, by, 120, 18 + top.size() * 12, 0xFFFFC400);
            pix(g, "TOP DONORS", bx + 60, by + 5, 1, 0xFFFFF6AA, 0xFFFF9900, 0);
            int[] medal = {0xFFFFD700, 0xFFDDE4EE, 0xFFE0904A, 0xFFB9A8FF, 0xFFB9A8FF};
            for (int i = 0; i < top.size(); i++) {
                String name = font.plainSubstrByWidth((i + 1) + " " + top.get(i).getKey(), 74);
                String cash = "$" + money(top.get(i).getValue());
                g.text(font, name, bx + 5, by + 17 + i * 12, medal[i]);
                g.text(font, cash, bx + 115 - font.width(cash), by + 17 + i * 12, 0xFF55FF99);
            }
        }
        String plead = "PLS DONATE TO UTK1";
        int pw = plead.length() * 6 + 12;
        int glow = java.awt.Color.HSBtoRGB((now % 3000) / 3000f, 0.65f, 1f);
        panel(g, w - pw - 6, h - 24, pw, 18, glow);
        pix(g, plead, w - pw / 2f - 6, h - 19, 1, 0xFFFFFFFF, glow, now);
        if (spinAt > 0) {
            double t = Math.min(1, (now - spinAt) / 6000.0);
            float slice = 360f / wheel.size();
            float target = 360 * 6 - (wheel.indexOf(winners.get(0)) + 0.5f) * slice;
            float angle = (float) (target * (1 - Math.pow(1 - t, 3)));
            int r = Math.min(w, h) / 3;
            g.pose().pushMatrix();
            g.pose().translate(w / 2f, h / 2f);
            for (int d = 0; d < 360; d += 2) {
                int i = Math.min(wheel.size() - 1, (int) (d / slice));
                g.pose().pushMatrix();
                g.pose().rotate((float) Math.toRadians(d + angle - 90));
                g.fill(0, -2, r, 2, java.awt.Color.HSBtoRGB(i * 0.618f, 0.7f, 0.8f));
                g.pose().popMatrix();
            }
            for (int i = 0; i < wheel.size(); i++) {
                double a = Math.toRadians((i + 0.5) * slice + angle - 90);
                g.centeredText(font, wheel.get(i), (int) (Math.cos(a) * r * 0.75), (int) (Math.sin(a) * r * 0.75), 0xFFFFFFFF);
            }
            g.centeredText(font, "▼", 0, -r - 10, 0xFFFFFF55);
            g.pose().popMatrix();
            if (now - spinAt > 7500) { spinAt = 0; finish(); }
        }
        long age = now - bannerAt;
        if (!alerts.isEmpty() && (current == null || age > 3000)) {
            current = alerts.poll();
            bannerAt = now;
            age = 0;
            int t = current.tier();
            beats = 0;
            if (current.amount() >= 5e7) { // each level stacks another big sound on top
                SoundEvent[] layers = {SoundEvents.FIREWORK_ROCKET_LARGE_BLAST, SoundEvents.TOTEM_USE,
                        SoundEvents.BEACON_ACTIVATE, SoundEvents.END_PORTAL_SPAWN, SoundEvents.LIGHTNING_BOLT_THUNDER,
                        SoundEvents.ENDER_DRAGON_GROWL, SoundEvents.WITHER_SPAWN, SoundEvents.ENDER_DRAGON_DEATH};
                for (int i = 0; i < t; i++) play(layers[i], 1f);
            }
            play(t == 0 ? SoundEvents.EXPERIENCE_ORB_PICKUP : t >= 6 ? SoundEvents.ENDER_DRAGON_DEATH : t >= 3 ? SoundEvents.UI_TOAST_CHALLENGE_COMPLETE
                    : SoundEvents.PLAYER_LEVELUP, 1f);
        }
        if (current == null) return;
        if (age > (current.amount() < 5e7 ? 2500 : 4500 + current.tier() * 700L)) { current = null; return; }
        dono(g, age);
    }

    // Own 5x7 arcade font, 5 column bytes per character
    static final String GLYPHS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ$!._";
    static final String BITS = "3E5149453E00427F400042615149462141454B311814127F1027454545393C4A494930017109050336494949360649"
            + "49291E7E1111117E7F494949363E414141227F4141221C7F494949417F090909013E4149497A7F0808087F00417F410020404"
            + "13F017F081422417F404040407F020C027F7F0408107F3E4141413E7F090909063E4151215E7F09192946464949493101017F"
            + "01013F4040403F1F2040201F3F4038403F631408146307087008076151494543242A7F2A1200005F0000006060000040404040"
            + "40";

    static int mix(int a, int b, float f) {
        int out = 0xFF000000;
        for (int shift = 0; shift <= 16; shift += 8)
            out |= (int) (((a >> shift) & 255) * (1 - f) + ((b >> shift) & 255) * f) << shift;
        return out;
    }

    /** Big blocky text with a drop shadow and colour fade; wave > 0 makes letters bounce. */
    static void pix(GuiGraphicsExtractor g, String text, float cx, float y, float size, int c1, int c2, double wave) {
        String t = text.toUpperCase();
        g.pose().pushMatrix();
        g.pose().translate(cx - (t.length() * 6 - 1) * size / 2, y);
        g.pose().scale(size, size);
        for (int pass = 0; pass < 2; pass++)
            for (int i = 0; i < t.length(); i++) {
                int n = GLYPHS.indexOf(t.charAt(i));
                if (n < 0) continue;
                int dy = wave > 0 ? (int) Math.round(Math.sin(wave / 140 + i * 0.7)) : 0;
                for (int col = 0; col < 5; col++) {
                    int bits = Integer.parseInt(BITS.substring(n * 10 + col * 2, n * 10 + col * 2 + 2), 16);
                    for (int row = 0; row < 7; row++) {
                        if ((bits >> row & 1) == 0) continue;
                        int px = i * 6 + col, py = row + dy;
                        if (pass == 0) g.fill(px + 1, py + 1, px + 2, py + 2, 0xFF000000);
                        else g.fill(px, py, px + 1, py + 1, mix(c1, c2, row / 6f));
                    }
                }
            }
        g.pose().popMatrix();
    }

    static void box(GuiGraphicsExtractor g, double x, double y, int size, int color) {
        g.fill((int) x, (int) y, (int) x + size, (int) y + size, color);
    }

    static void line(GuiGraphicsExtractor g, double x1, double y1, double x2, double y2, int size, int color) {
        g.pose().pushMatrix();
        g.pose().translate((float) x1, (float) y1);
        g.pose().rotate((float) Math.atan2(y2 - y1, x2 - x1));
        g.fill(0, 0, (int) Math.hypot(x2 - x1, y2 - y1), size, color);
        g.pose().popMatrix();
    }

    // 3D voxel black lab. Each part: x, y, z, width, height, depth, colour (up is negative y)
    static final int[][] PARTS = {
            {-6, -2, -3, 11, 6, 6, 0x17171C}, {3, -3, -3, 3, 6, 6, 0x1E1E24}, // body, chest
            {4, -8, -3, 5, 5, 6, 0x1A1A20}, {9, -6, -2, 3, 3, 4, 0x22222A},   // head, snout
            {12, -6, -1, 1, 1, 2, 0x6A5A5A}, {10, -3, -1, 2, 1, 2, 0xFF6F91},  // nose, tongue
            {8, -7, -3, 1, 1, 1, 0xFFFFFF}, {8, -7, 2, 1, 1, 1, 0xFFFFFF},    // eyes
            {4, -8, -4, 3, 5, 1, 0x0C0C10}, {4, -8, 3, 3, 5, 1, 0x0C0C10},    // ears
            {4, -3, -3, 3, 1, 6, 0xE02030},                                   // collar
            {-6, 4, -3, 2, 4, 2, 0x131318}, {-6, 4, 1, 2, 4, 2, 0x131318},    // back legs
            {3, 4, -3, 2, 4, 2, 0x131318}, {3, 4, 1, 2, 4, 2, 0x131318},      // front legs
            {-8, -3, -1, 2, 2, 2, 0x17171C}, {-9, -5, -1, 2, 2, 2, 0x17171C}}; // tail

    static void lab(GuiGraphicsExtractor g, float x, float y, float size, int outline, long age) {
        Map<String, int[]> voxels = new HashMap<>();
        for (int n = 0; n < PARTS.length; n++) {
            int[] b = PARTS[n];
            int wag = n >= PARTS.length - 2 ? (int) Math.round(Math.sin(age / 90.0) * (n - PARTS.length + 3)) : 0;
            for (int i = b[0]; i < b[0] + b[3]; i++)
                for (int j = b[1]; j < b[1] + b[4]; j++)
                    for (int k = b[2]; k < b[2] + b[5]; k++)
                        voxels.put(i + "," + j + "," + (k + wag), new int[]{i, j, k + wag, b[6]});
        }
        double yaw = age / 700.0, cos = Math.cos(yaw), sin = Math.sin(yaw);
        List<double[]> points = new ArrayList<>();
        for (int[] v : voxels.values()) {
            boolean top = !voxels.containsKey(v[0] + "," + (v[1] - 1) + "," + v[2]);
            double px = v[0] * cos - v[2] * sin, depth = v[0] * sin + v[2] * cos;
            float light = top ? 0.35f : (float) Math.max(0, 0.12 + depth * 0.01);
            points.add(new double[]{px, v[1] + depth * 0.35, depth - v[1] * 0.35, mix(v[3], 0x8890AA, light)});
        }
        points.sort(Comparator.comparingDouble(p -> p[2]));
        g.pose().pushMatrix();
        g.pose().translate(x, y);
        g.pose().scale(size / 2, size / 2);
        for (double[] p : points) // coloured glow behind the dog
            g.fill((int) (p[0] * 2) - 2, (int) (p[1] * 2) - 2, (int) (p[0] * 2) + 5, (int) (p[1] * 2) + 5, outline);
        for (double[] p : points)
            g.fill((int) (p[0] * 2), (int) (p[1] * 2), (int) (p[0] * 2) + 3, (int) (p[1] * 2) + 3, (int) p[3]);
        g.pose().popMatrix();
    }

    static final String[] SCENES = {"", "MONEY STORM", "NEON NIGHTS", "GOLD RUSH", "BLACK HOLE",
            "THUNDER GOD", "METEOR APOCALYPSE", "WARP SPEED", "SUPERNOVA"};
    static final int[][] COLORS = {{0, 0}, {0xFFCCFFDD, 0xFF18D860}, {0xFFFF55DD, 0xFF33EEFF}, {0xFFFFF6AA, 0xFFFF9900},
            {0xFFFFAAFF, 0xFF7722FF}, {0xFFFFFFFF, 0xFF3388FF}, {0xFFFFE066, 0xFFFF2200}, {0xFFFFFFFF, 0xFF66CCFF},
            {0xFFFFFF55, 0xFFFF33AA}};

    /** A different full-screen scene for every level. */
    static void scene(GuiGraphicsExtractor g, int t, long a, int w, int h) {
        int c1 = COLORS[t][0], c2 = COLORS[t][1], mx = w / 2, my = h / 2;
        int[] back = {0, 0x062A14, 0x1A0536, 0x2A1800, 0x000000, 0x030B26, 0x2E0600, 0x00040F, 0x14001E};
        g.fill(0, 0, w, h, (int) (215 * Math.min(1, a / 300.0)) << 24 | back[t]);
        switch (t) {
            case 1 -> { // tornado of bills
                for (int i = 0; i < 90; i++) {
                    double r = 30 + (i * 37) % mx, ang = a / (250.0 + r * 2) + i;
                    g.pose().pushMatrix();
                    g.pose().translate((float) (mx + Math.cos(ang) * r), (float) (my + Math.sin(ang) * r * 0.6));
                    g.pose().rotate((float) (ang * 2));
                    g.fill(-8, -4, 8, 4, c2);
                    g.fill(-3, -3, 3, 3, c1);
                    g.pose().popMatrix();
                }
            }
            case 2 -> { // synthwave floor and lasers
                for (int i = 0; i < 12; i++) {
                    double p = ((i + a / 300.0) % 12) / 12;
                    g.fill(0, (int) (my + p * p * my), w, (int) (my + p * p * my) + 1, c1);
                }
                for (int i = -8; i <= 8; i++) line(g, mx + i * 8, my, mx + i * w / 6.0, h, 1, c2);
                for (int i = 0; i < 6; i++) {
                    double ang = -1.57 + Math.sin(a / 400.0 + i) * 1.1;
                    double sx = w * (i + 0.5) / 6;
                    line(g, sx, h, sx + Math.cos(ang) * h * 1.4, h + Math.sin(ang) * h * 1.4, 3, (i % 2 == 0 ? c1 : c2) & 0x99FFFFFF);
                }
            }
            case 3 -> { // coin fountain
                for (int i = 0; i < 160; i++) {
                    double p = ((a + i * 53) % 1700) / 1700.0;
                    double x = mx + Math.sin(i * 12.9) * mx * p;
                    double y = h - (Math.sin(i * 7.7) * 0.5 + 2.6) * h * p * (1 - p);
                    int half = 1 + (int) Math.abs(3 * Math.sin(a / 80.0 + i));
                    g.fill((int) x - half, (int) y, (int) x + half, (int) y + 7, i % 3 == 0 ? c1 : c2);
                }
            }
            case 6 -> { // meteors with impacts
                for (int i = 0; i < 34; i++) {
                    long q = (a + i * 79L) % 1100;
                    double p = q / 800.0, tx = (i * 131) % w, ty = h - 12 - (i % 3) * 14;
                    if (p < 1) {
                        double x = tx - (1 - p) * h * 0.7, y = ty * p;
                        for (int k = 9; k >= 0; k--) box(g, x - k * 6, y - k * 7, 12 - k, k == 0 ? c1 : mix(c1, c2, k / 9f));
                    } else for (int k = 0; k < 16; k++) {
                        double r = (q - 800) / 6.0;
                        box(g, tx + Math.cos(k * Math.PI / 8) * r, ty - Math.abs(Math.sin(k * Math.PI / 8)) * r, 4, c1);
                    }
                }
            }
            case 5 -> { // forked lightning and rain
                for (int i = 0; i < 70; i++) line(g, (i * 71) % w, (a / 2 + i * 43) % h, (i * 71) % w - 4, (a / 2 + i * 43) % h + 12, 1, 0x886699FF);
                long strike = a / 220;
                java.util.Random r = new java.util.Random(strike);
                for (int bolt = 0; bolt < 3; bolt++) {
                    double x = r.nextInt(w), y = 0;
                    while (y < h) {
                        double nx = x + r.nextInt(41) - 20, ny = y + 14 + r.nextInt(14);
                        line(g, x, y, nx, ny, 3, c1);
                        if (r.nextInt(4) == 0) line(g, nx, ny, nx + r.nextInt(81) - 40, ny + 24, 1, c2);
                        x = nx;
                        y = ny;
                    }
                }
                if (a % 660 < 80) g.fill(0, 0, w, h, 0x55AACCFF);
            }
            case 4 -> { // everything spirals into the hole
                for (int i = 0; i < 420; i++) {
                    double p = 1 - ((a / 2600.0 + i / 420.0) % 1);
                    double ang = i % 4 * Math.PI / 2 + p * 7 - a / 500.0 + (i % 9) * 0.05, r = 26 + p * p * mx * 1.2;
                    box(g, mx + Math.cos(ang) * r, my + Math.sin(ang) * r * 0.55, 1 + (int) (p * 4), mix(c1, c2, (float) p));
                }
                for (int i = 0; i < 90; i++) {
                    double ang = i * Math.PI / 45 + a / 300.0;
                    box(g, mx + Math.cos(ang) * 30, my + Math.sin(ang) * 17, 3, mix(c1, c2, i % 9 / 9f));
                }
            }
            case 7 -> { // warp speed
                for (int i = 0; i < 180; i++) {
                    double ang = i * 2.39996, p = ((a / 900.0 + (i * 0.6180339) % 1) % 1);
                    double r = p * p * w * 0.7, len = 3 + p * p * 70;
                    line(g, mx + Math.cos(ang) * r, my + Math.sin(ang) * r,
                            mx + Math.cos(ang) * (r + len), my + Math.sin(ang) * (r + len), 1 + (int) (p * 2), mix(c2, c1, (float) p));
                }
            }
            default -> { // supernova
                for (int i = 0; i < 36; i++) {
                    double ang = i * Math.PI / 18 + a / 1400.0;
                    line(g, mx, my, mx + Math.cos(ang) * w, my + Math.sin(ang) * w, 7, java.awt.Color.HSBtoRGB(i / 36f + a / 1500f, 0.9f, 1f) & 0x55FFFFFF);
                }
                for (int ring = 0; ring < 6; ring++) {
                    double r = ((a + ring * 250) % 1500) * w / 2000.0;
                    for (int i = 0; i < 80; i++)
                        box(g, mx + Math.cos(i * Math.PI / 40) * r, my + Math.sin(i * Math.PI / 40) * r, 5,
                                java.awt.Color.HSBtoRGB(ring / 6f + i / 80f, 0.8f, 1f));
                }
            }
        }
    }

    static void dono(GuiGraphicsExtractor g, long age) {
        int w = g.guiWidth(), h = g.guiHeight(), t = current.tier();
        double amount = current.amount();
        String cash = "$" + money(amount * Math.min(1, age / 1200.0));
        if (amount == 0 || amount < 5e7) { // achievement pop-up in the top right corner
            var font = Minecraft.getInstance().font;
            String head = amount == 0 ? current.title() : "DONATION GET";
            String body = amount == 0 ? current.text() : current.text() + "  $" + money(amount);
            int width = Math.min(w - 8, Math.max(head.length() * 6, font.width(body)) + 42);
            long life = 2500;
            double in = Math.min(1, Math.min(age, life - age) / 250.0); // slide in, then out
            int x = w - (int) ((width + 4) * Math.max(0, in));
            panel(g, x, 6, width, 32, 0xFFFFC400);
            g.fill(x + 6, 12, x + 26, 32, 0xFF3A2A00);
            lab(g, x + 16, 22, 0.85f, 0xFFFFC400, age);
            pix(g, head, x + 32 + (head.length() * 6 - 1) / 2f, 12, 1, 0xFFFFF6AA, 0xFFFF9900, 0);
            g.text(font, body, x + 32, 25, 0xFFFFFFFF);
            return;
        }
        scene(g, t, age, w, h);
        int c1 = COLORS[t][0], c2 = COLORS[t][1];
        float slam = 1 + (float) Math.max(0, 1 - age / 300.0) * 2;
        long rumble = 500 + t * 350L;
        int shake = age < rumble ? (int) (Math.sin(age / 14.0) * t * 2 * (rumble - age) / rumble) : 0;
        if (beats < t * 2 && age > (beats + 1) * 320L) {
            play(SoundEvents.FIREWORK_ROCKET_LARGE_BLAST, 0.7f + (beats % 3) * 0.2f);
            beats++;
        }
        for (int ring = 0; ring < t; ring++) { // one opening shockwave per level
            double r = (age - ring * 140) * w / 900.0;
            if (r <= 0 || r > w) continue;
            for (int i = 0; i < 96; i++)
                box(g, w / 2 + Math.cos(i * Math.PI / 48) * r, h / 2 + Math.sin(i * Math.PI / 48) * r, 2 + t / 2, c1);
        }
        int edge = t + (int) (t * 0.5 * Math.sin(age / 90.0));
        g.fill(0, 0, w, edge, c2);
        g.fill(0, h - edge, w, h, c2);
        g.fill(0, 0, edge, h, c2);
        g.fill(w - edge, 0, w, h, c2);
        String title = current.title().replace("!", "");
        float size = Math.min(4f + t * 0.45f, w * 0.85f / (title.length() * 6)) * slam;
        float mid = w / 2f + shake, y = h / 2f - size * 5;
        // the lab does something different at every level
        float dx = w * 0.14f, dy = h - 30, turn = 0, big = 3 + t * 0.2f;
        double time = age;
        switch (t) {
            case 1 -> { // zoomies across the bottom
                dx = (float) (time / 4 % (w + 80)) - 40;
                dy -= (float) Math.abs(Math.sin(time / 80)) * 8;
            }
            case 2 -> { // dance
                dx += (float) Math.sin(time / 150) * 30;
                turn = (float) Math.sin(time / 150) * 0.5f;
                dy -= (float) Math.abs(Math.sin(time / 150)) * 18;
            }
            case 3 -> dy -= (float) Math.abs(Math.sin(time / 350)) * h * 0.4f; // huge jumps for coins
            case 4 -> { // spirals into the black hole and comes back out
                double pull = 1 - (time % 3000) / 3600;
                dx = (float) (w / 2 + Math.cos(time / 450) * w * 0.4 * pull);
                dy = (float) (h / 2 + Math.sin(time / 450) * h * 0.4 * pull);
                turn = age / 200f;
                big *= (float) pull;
            }
            case 5 -> { // zapped
                dx += (float) Math.sin(time / 9) * 5;
                dy += (float) Math.cos(time / 7) * 4 - 6;
            }
            case 6 -> { // surfs a meteor
                dx = (float) (time / 5 % (w + 100)) - 50;
                dy = h * 0.78f + (float) Math.sin(time / 200) * 14;
                for (int k = 14; k > 0; k--)
                    box(g, dx - k * 7, dy + 6 + Math.sin(time / 60 + k) * 3, 20 - k, mix(0xFFFF2200, 0xFFFFE066, 1 - k / 14f));
                turn = 0.15f;
            }
            case 7 -> { // superdog flight
                dx = (float) (time / 3 % (w + 120)) - 60;
                dy = h * 0.8f - (float) Math.sin(time / 250) * 20;
                turn = -0.3f;
                for (int k = 0; k < 4; k++) line(g, dx - 100, dy - 10 + k * 7, dx - 30, dy - 10 + k * 7, 2, c2);
            }
            default -> { // giant backflips
                dx = w * 0.16f;
                dy = h * 0.68f - (float) Math.abs(Math.sin(time / 500)) * h * 0.3f;
                turn = -age / 160f;
                big = 6;
            }
        }
        g.pose().pushMatrix();
        g.pose().translate(dx, dy);
        g.pose().rotate(turn);
        lab(g, 0, 0, big, t == 5 && age / 80 % 2 == 0 ? 0xFFFFFFFF : c1, age);
        g.pose().popMatrix();
        pix(g, SCENES[t], mid, y - 22, 2, c2, c1, age);
        pix(g, title, mid, y, size, c1, c2, age);
        pix(g, current.text(), mid, y + size * 9, 2.5f, 0xFFFFFFFF, c1, 0);
        pix(g, cash, mid, y + size * 9 + 24, 4, 0xFFAAFFBB, 0xFF22DD55, 0);
        if (age < 250) g.fill(0, 0, w, h, (int) (230 * (1 - age / 250.0)) << 24 | 0xFFFFFF);
    }
}
