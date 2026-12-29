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
    static int variant, combo;
    static long lastBig;
    static String hype = "";
    static final String[] HYPE = {"LETS GOOO!", "NO WAY!", "ABSOLUTE LEGEND!", "W DONO!", "HOLY MOLY!",
            "THE GOAT!", "CHAT GO CRAZY!", "UNREAL!", "BIG W!", "SHEEEESH!"};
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
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, ctx) -> dispatcher.register(
            ClientCommands.literal("gamble").then(ClientCommands.literal("utk1").executes(c -> {
                toggle();
                c.getSource().sendFeedback(Component.literal(off ? "UTK1 mod OFF" : "UTK1 mod ON"));
                return 1;
            }))));
        load();
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, ctx) -> dispatcher.register(
            ClientCommands.literal("test").then(ClientCommands.literal("auction").executes(c -> {
                    if (auctionEnd == 0 && !off) {
                        bids.clear();
                        item = "1x TEST ITEM";
                        auctionTest = true;
                        auctionEnd = System.currentTimeMillis() + 20_000;
                    }
                    return 1;
                })).then(ClientCommands.literal("bits").executes(c -> {
                    cheer("testviewer", "!join TestViewer", 100);
                    return 1;
                })).then(ClientCommands.literal("dono")
                .then(ClientCommands.argument("amount", StringArgumentType.word()).executes(c -> {
                    String a = StringArgumentType.getString(c, "amount");
                    if (a.equalsIgnoreCase("all")) {
                        for (double v : new double[]{5e6, 1e7, 2e7, 5e7, 1e8, 5e8, 1e9, 5e9, 1e10, 2.5e10, 5e10}) alert("TestViewer", v);
                        return 1;
                    }
                    if (!a.matches("\\d{1,6}(\\.\\d+)?[kKmMbBtT]?")) {
                        c.getSource().sendError(Component.literal("Use an amount like 500, 100k or 2.5m"));
                        return 0;
                    }
                    String unit = a.substring(a.length() - 1).matches("\\d") ? "" : a.substring(a.length() - 1);
                    double value = parse(a.substring(0, a.length() - unit.length()), unit);
                    if (value < 1e6 || value > 5e10) {
                        c.getSource().sendError(Component.literal("Donos go from 1m to 50b"));
                        return 0;
                    }
                    alert("TestViewer", value);
                    return 1;
                })))));
        KeyMapping key = KeyMappingHelper.registerKeyMapping(new KeyMapping("Giveaway menu",
                InputConstants.KEY_RSHIFT, KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (key.consumeClick()) mc.gui.setScreen(new Menu());
            if (nextSpin > 0 && System.currentTimeMillis() >= nextSpin && mc.player != null && !off) spinVisit();
            if (auctionTest && auctionEnd > 0 && random.nextInt(30) == 0)
                bids.merge("TestViewer" + (1 + random.nextInt(5)), 1e6 * (1 + random.nextInt(9)), Double::sum);
            if (game.equals("spam")) {
                if (testing && random.nextInt(4) == 0) spam.merge("TestViewer" + (1 + random.nextInt(8)), 1, Integer::sum);
                if (System.currentTimeMillis() >= spamEnd) endSpam();
            }
            if (testDue > 0 && System.currentTimeMillis() >= testDue) {
                testDue = 0;
                if (game.equals("guess")) {
                    for (String viewer : entries.keySet()) guesses.put(viewer, 1 + random.nextInt(100));
                    drawGuess();
                } else if (game.equals("race") || game.equals("tickle")) {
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

    static final double[] LEVELS = {5e7, 1e8, 5e8, 1e9, 5e9, 1e10, 2.5e10, 5e10};
    static final int[] ORDER = {0, 1, 2, 3, 5, 6, 4, 7, 8}; // level -> scene, 10B is the black hole

    /** 0 = small corner pop-up, 1 = 50M+ ... 8 = 50B+ */
    static int tier(double v) {
        int t = 0;
        for (double step : LEVELS) if (v >= step) t++;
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
            if (auctionEnd > 0 && !auctionTest) payouts.add("/pay " + ign + " " + money(amount));
            return;
        }
        totals.merge(ign, amount, Double::sum);
        saveBoard();
        if (auctionEnd > 0 && !auctionTest) {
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

    static boolean off, auctionTest;
    static String item = "";
    static long lastSecond;

    static void endAuction() {
        auctionEnd = 0;
        var r = ranked();
        boolean test = auctionTest;
        auctionTest = false;
        bids.clear();
        if (r.isEmpty()) { show("AUCTION OVER", "no bids"); return; }
        // Everyone except the winner gets a refund queued. Test bids never do.
        if (!test)
            for (var e : r.subList(1, r.size())) payouts.add("/pay " + e.getKey() + " " + money(e.getValue()));
        win(test ? "TEST SOLD!" : "SOLD!", List.of(r.get(0).getKey()), item + "  $" + money(r.get(0).getValue()));
    }

    static void toggle() {
        off = !off;
        if (!off) return;
        if (auctionEnd > 0) { // cancelled: everyone gets their money back
            if (!auctionTest) bids.forEach((ign, total) -> payouts.add("/pay " + ign + " " + money(total)));
            bids.clear();
            auctionEnd = 0;
            auctionTest = false;
        }
        if (testing) endTest();
        game = "";
        spinAt = 0;
        winAt = 0;
        open = false;
        alerts.clear();
        toasts.clear();
        current = null;
        if (!visits.isEmpty()) nextSpin = System.currentTimeMillis() + 1_800_000;
    }

    static void auctionCard(GuiGraphicsExtractor g, long now) {
        int w = g.guiWidth();
        var font = Minecraft.getInstance().font;
        long left = Math.max(0, (auctionEnd - now + 999) / 1000);
        boolean hurry = left <= 10;
        if (left != lastSecond) { lastSecond = left; if (hurry) play(COIN, 0.7f + (10 - left) * 0.08f); }
        int accent = hurry ? (now / 200 % 2 == 0 ? 0xFFFF3333 : 0xFFFFFFFF) : 0xFFFFAA00;
        var r = ranked();
        panel(g, w / 2 - 105, 28, 210, 62 + Math.min(3, r.size()) * 14, accent);
        pix(g, "AUCTION  " + left + "S", w / 2f, 34, 2, 0xFFFFF6AA, accent, 0);
        g.centeredText(font, "Selling: " + item, w / 2, 53, 0xFFFFFFFF);
        pix(g, !hurry ? "PAY TO BID" : left > 5 ? "GOING ONCE!" : "GOING TWICE!", w / 2f, 68, 1.5f, 0xFFFFFFFF, accent, hurry ? now : 0);
        for (int i = 0; i < Math.min(3, r.size()); i++) {
            int y = 84 + i * 14;
            g.fill(w / 2 - 98, y, w / 2 - 98 + (int) (196 * r.get(i).getValue() / r.get(0).getValue()), y + 12, i == 0 ? 0xFF9A6A00 : 0xFF3A2A66);
            g.text(font, (i + 1) + ". " + r.get(i).getKey() + "  $" + money(r.get(i).getValue()), w / 2 - 94, y + 2, 0xFFFFFFFF);
        }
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
        if (off) return;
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
        if (game.equals("tickle") && msg.equalsIgnoreCase("!tickle")) tickle(user);
        if (game.equals("spam")) { // counted per word, max 5 a message so one giant paste can't win
            int hits = (int) Arrays.stream(p).filter(word::equalsIgnoreCase).limit(5).count();
            if (hits > 0) spam.merge(entries.get(user), hits, Integer::sum);
        }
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
        } else if (DROPS.contains(type)) {
            startDrop();
        } else if (type.equals("spam")) {
            spam.clear();
            word = SPAM_WORDS[random.nextInt(SPAM_WORDS.length)];
            spamEnd = System.currentTimeMillis() + 20_000;
            Minecraft.getInstance().gui.setScreen(null);
        } else if (type.equals("tickle")) {
            tickles = 0;
            tickler = "";
            goal = 8 + random.nextInt(25);
            cooldown.clear();
        } else if (type.equals("guess")) {
            secret = 1 + random.nextInt(100);
        } else {
            word = "go" + (1000 + random.nextInt(9000));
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
        testDue = type.equals("spam") || type.equals("wheel") || DROPS.contains(type) ? 0 : System.currentTimeMillis() + 5000;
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

    static long winAt;
    static int lastTick;
    static String winTitle = "", winSub = "";
    static List<String> winNames = new ArrayList<>();

    static void win(String title, List<String> names, String text) {
        winTitle = title;
        winNames = new ArrayList<>(names);
        winSub = text;
        winAt = System.currentTimeMillis();
        play(FANFARE, 1f);
        play(CROWD, 1f);
    }

    static long gameAt, tickledAt;
    static int tickles, goal;
    static String tickler = "";
    static List<String> players = new ArrayList<>(), losers = new ArrayList<>();
    static final Map<String, Long> cooldown = new HashMap<>();
    static final List<String> DROPS = List.of("anvils", "dogs", "balloons", "lava");

    /** Winners are drawn fairly first; the animation then knocks out everyone else. */
    static void startDrop() {
        List<String> pool = new ArrayList<>(entries.values());
        Collections.shuffle(pool, random);
        int won = Math.min(count, pool.size());
        winners.addAll(pool.subList(0, won));
        players = new ArrayList<>(pool.subList(0, Math.min(10, pool.size())));
        losers = new ArrayList<>(won < players.size() ? players.subList(won, players.size()) : List.<String>of());
        Collections.shuffle(players, random);
        gameAt = System.currentTimeMillis();
        Minecraft.getInstance().gui.setScreen(null);
    }

    static void tickle(String user) {
        long now = System.currentTimeMillis();
        String ign = entries.get(user);
        if (winners.contains(ign) || now - cooldown.getOrDefault(user, 0L) < 1000) return;
        cooldown.put(user, now);
        tickledAt = now;
        tickler = ign;
        play(COIN, 1.3f + random.nextFloat() * 0.6f);
        if (++tickles < goal) return;
        winners.add(ign);
        tickles = 0;
        goal = 8 + random.nextInt(25);
        if (winners.size() >= Math.min(count, entries.size())) finish();
    }

    static void drop(GuiGraphicsExtractor g, long now) {
        int w = g.guiWidth(), h = g.guiHeight(), n = players.size();
        long age = now - gameAt;
        var font = Minecraft.getInstance().font;
        String title = switch (game) {
            case "anvils" -> "ANVIL DROP";
            case "dogs" -> "DOG RACE";
            case "balloons" -> "BALLOON POP";
            default -> "THE FLOOR IS LAVA";
        };
        g.fill(0, 0, w, h, 0xB0000000);
        pix(g, title, w / 2f, 10, 3, 0xFFFFF6AA, 0xFFFF5522, now);
        for (int i = 0; i < n; i++) {
            String name = players.get(i);
            int order = losers.indexOf(name); // -1 means this one survives
            long outAt = order < 0 ? Long.MAX_VALUE : 1500 + 4500L * (order + 1) / losers.size();
            boolean out = age >= outAt;
            double fall = Math.max(0, Math.min(1, (age - outAt + 400) / 400.0));
            int x = (int) ((i + 0.5) * w / n), color = java.awt.Color.HSBtoRGB(i * 0.618f, 0.7f, 1f);
            if (game.equals("dogs")) {
                int y = 42 + i * (h - 60) / n;
                double speed = order < 0 ? 1 : 0.45 + 0.45 * order / losers.size();
                double run = Math.min(1, age / 6500.0);
                float dx = (float) (60 + (w - 90) * speed * (run + Math.sin(age / 400.0 + i * 2) * 0.04 * (1 - run)));
                g.fill(4, y + 8, w - 4, y + 9, 0x66FFFFFF);
                g.fill(w - 22, y - 6, w - 19, y + 9, 0xFFFFFFFF);
                lab(g, dx, y, 0.75f, color, age + i * 300L);
                g.text(font, name, 6, y - 2, color);
                continue;
            }
            int ground = h - 40;
            if (game.equals("balloons")) {
                int y = h / 2 - 10 + (int) (Math.sin(age / 300.0 + i) * 8);
                if (!out) {
                    for (int row = -12; row <= 12; row++) {
                        int half = (int) Math.sqrt(144 - row * row);
                        g.fill(x - half, y + row, x + half, y + row + 1, color);
                    }
                    g.fill(x, y + 13, x + 1, y + 34, 0xFFFFFFFF);
                } else if (age - outAt < 500) {
                    for (int k = 0; k < 12; k++)
                        box(g, x + Math.cos(k * 0.52) * (age - outAt) / 12, y + Math.sin(k * 0.52) * (age - outAt) / 12, 4, color);
                }
                g.centeredText(font, name, x, y + 38 + i % 2 * 10, out ? 0xFF666666 : 0xFFFFFFFF);
            } else if (game.equals("lava")) {
                int sink = out ? (int) Math.min(60, (age - outAt) / 8) : 0;
                int y = ground - 36 + sink;
                g.fill(x - 14, y, x + 14, ground + 10, 0xFF6B6B78);
                lab(g, x, y - 9, 0.9f, out ? 0xFFFF4400 : color, age + i * 300L);
                g.centeredText(font, name, x, y - 30 - i % 2 * 10, out ? 0xFFFF5522 : 0xFFFFFFFF);
            } else { // anvils
                g.fill(x - 6, out ? ground - 3 : ground - 18, x + 6, ground, color);
                if (!out) g.fill(x - 5, ground - 28, x + 5, ground - 18, 0xFFE0B090);
                if (order >= 0 && fall > 0) {
                    int y = (int) (-30 + (ground + 14) * fall * fall);
                    g.fill(x - 13, y - 14, x + 13, y - 7, 0xFF55555F);
                    g.fill(x - 5, y - 7, x + 5, y - 2, 0xFF3A3A42);
                    g.fill(x - 10, y - 2, x + 10, y + 3, 0xFF55555F);
                    if (out && age - outAt < 250) pix(g, "BONK!", x, ground - 48, 1.5f, 0xFFFFFFFF, 0xFFFF3333, 0);
                }
                g.centeredText(font, name, x, ground + 6 + i % 2 * 10, out ? 0xFFFF5555 : 0xFFFFFFFF);
            }
        }
        if (game.equals("lava"))
            for (int x = 0; x < w; x += 6)
                g.fill(x, h - 30 + (int) (Math.sin(age / 200.0 + x / 20.0) * 4), x + 6, h, x % 12 == 0 ? 0xFFFF6600 : 0xFFFF3300);
        if (age > 7500) finish();
    }

    static final Map<String, Integer> spam = new HashMap<>(); // ign -> times they typed the word
    static long spamEnd;
    static final String[] SPAM_WORDS = {"DOG", "DONUT", "BONK", "WOOF", "W", "GOAT"};

    static List<Map.Entry<String, Integer>> spammers() {
        return spam.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).toList();
    }

    static void endSpam() {
        spammers().stream().limit(count).forEach(e -> winners.add(e.getKey()));
        if (!winners.isEmpty()) { finish(); return; }
        game = "";
        show("NO SPAMMERS", "nobody typed it");
        if (testing) endTest();
    }

    static void spamCard(GuiGraphicsExtractor g, long now) {
        int w = g.guiWidth();
        var font = Minecraft.getInstance().font;
        var top = spammers();
        int accent = java.awt.Color.HSBtoRGB((now % 1500) / 1500f, 0.8f, 1f);
        panel(g, w / 2 - 110, 28, 220, 148, accent);
        pix(g, "SPAM BATTLE  " + Math.max(0, (spamEnd - now + 999) / 1000) + "S", w / 2f, 35, 2, 0xFFFFFFFF, accent, 0);
        pix(g, "SPAM " + word + "!", w / 2f, 55, 3, 0xFFFFF6AA, 0xFFFF5522, now);
        for (int i = 0; i < Math.min(5, top.size()); i++) {
            int y = 84 + i * 17, best = top.get(0).getValue();
            g.fill(w / 2 - 100, y, w / 2 - 100 + 200 * top.get(i).getValue() / best, y + 13,
                    java.awt.Color.HSBtoRGB(i * 0.17f, 0.8f, 0.7f));
            g.text(font, top.get(i).getKey() + "  x" + top.get(i).getValue(), w / 2 - 96, y + 3, 0xFFFFFFFF);
        }
    }

    static void finish() {
        if (game.equals("visit")) {
            tpTarget = winners.get(0);
            visits.values().remove(tpTarget);
            save();
            game = "";
            if (!visits.isEmpty()) nextSpin = System.currentTimeMillis() + 1_800_000;
            win("VISIT TIME!", List.of(tpTarget), "IS NEXT");
            return;
        }
        if (!testing) for (String w : winners) payouts.add("/pay " + w + " " + prize);
        win(testing ? "TEST WINNER!" : "WINNER!", winners, "$" + prize + " EACH");
        game = "";
        if (testing) endTest();
    }

    static void reset() {
        testing = false; testDue = 0; winAt = 0;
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
        if (off) { alerts.clear(); return; }
        var font = Minecraft.getInstance().font;
        int w = g.guiWidth(), h = g.guiHeight();
        long now = System.currentTimeMillis();
        int row = 28;
        if (open) row = tag(g, 6, row, "TYPE !join (ign)  •  " + entries.size() + " IN", 0xFF33FF99);
        if (!visits.isEmpty() && nextSpin > 0) {
            long left = Math.max(0, (nextSpin - now) / 1000);
            tag(g, 6, row, "VISIT WHEEL " + left / 60 + ":" + String.format("%02d", left % 60) + "  •  " + visits.size(), 0xFFDD88FF);
        }
        var top = totals.entrySet().stream().sorted((a, b) -> Double.compare(b.getValue(), a.getValue())).limit(5).toList();
        if (!top.isEmpty()) {
            int bx = w - 126, by = h - 58 - top.size() * 12;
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
        panel(g, 6, 6, pw, 18, glow);
        pix(g, plead, 6 + pw / 2f, 11, 1, 0xFFFFFFFF, glow, now);
        if (game.equals("guess") || game.equals("race")) { // live game card
            boolean race = game.equals("race");
            int accent = java.awt.Color.HSBtoRGB((now % 2000) / 2000f, 0.7f, 1f);
            panel(g, w / 2 - 105, 30, 210, 66, accent);
            pix(g, race ? "REACTION RACE" : "GUESS 1 TO 100", w / 2f, 37, 2, 0xFFFFFFFF, accent, now);
            pix(g, race ? word : "!GUESS 50", w / 2f, 56, 3, 0xFFFFF6AA, 0xFFFF9900, 0);
            pix(g, race ? winners.size() + " OF " + count + " WINNERS IN" : guesses.size() + " GUESSES IN",
                    w / 2f, 82, 1, 0xFFFFFFFF, 0xFF99FFCC, 0);
        }
        if (auctionEnd > 0) auctionCard(g, now);
        if (DROPS.contains(game)) drop(g, now);
        if (game.equals("spam")) spamCard(g, now);
        if (game.equals("tickle")) {
            boolean giggle = now - tickledAt < 600;
            panel(g, w / 2 - 110, 30, 220, 112, giggle ? 0xFFFF66DD : 0xFF9146FF);
            pix(g, "TICKLE THE LAB", w / 2f, 37, 2, 0xFFFFFFFF, 0xFFFF66DD, now);
            lab(g, w / 2f + (giggle ? (float) Math.sin(now / 20.0) * 5 : 0), 86, 2.6f, 0xFFFF66DD, now);
            if (giggle) pix(g, "HA HA!", w / 2f + 70, 62, 2, 0xFFFFF6AA, 0xFFFF9900, now);
            pix(g, "TYPE !TICKLE", w / 2f, 112, 2, 0xFFFFF6AA, 0xFFFF9900, 0);
            g.centeredText(font, tickles + " tickles  " + (tickler.isEmpty() ? "" : "last: " + tickler), w / 2, 130, 0xFFFFFFFF);
        }
        if (spinAt > 0) {
            double done = Math.min(1, (now - spinAt) / 6000.0);
            float slice = 360f / wheel.size();
            float target = 360 * 6 - (wheel.indexOf(winners.get(0)) + 0.5f) * slice;
            float angle = (float) (target * (1 - Math.pow(1 - done, 3)));
            int r = Math.min(w, h) / 3;
            int tick = (int) (angle / slice);
            if (tick != lastTick) { lastTick = tick; play(COIN, 1.8f); } // clicks as slices pass
            g.fill(0, 0, w, h, 0x99000000);
            g.pose().pushMatrix();
            g.pose().translate(w / 2f, h / 2f + 8);
            for (int d = 0; d < 360; d += 2) {
                int n = Math.min(wheel.size() - 1, (int) (d / slice));
                g.pose().pushMatrix();
                g.pose().rotate((float) Math.toRadians(d + angle - 90));
                g.fill(0, -2, r, 2, java.awt.Color.HSBtoRGB(n * 0.618f, 0.75f, 0.9f));
                g.fill(r, -3, r + 7, 3, 0xFF2A1650); // rim
                g.pose().popMatrix();
            }
            for (int n = 0; n < 24; n++) { // chasing light bulbs
                double ang = n * Math.PI / 12;
                box(g, Math.cos(ang) * (r + 3) - 2, Math.sin(ang) * (r + 3) - 2, 4,
                        (n + now / 120) % 3 == 0 ? 0xFFFFFFFF : 0xFFFFAA00);
            }
            for (int n = 0; n < wheel.size(); n++) {
                double ang = Math.toRadians((n + 0.5) * slice + angle - 90);
                g.centeredText(font, wheel.get(n), (int) (Math.cos(ang) * r * 0.7), (int) (Math.sin(ang) * r * 0.7), 0xFFFFFFFF);
            }
            panel(g, -15, -15, 30, 30, 0xFFFFD700);
            lab(g, 0, 2, 1.1f, 0xFFFFD700, now - spinAt);
            for (int n = 0; n < 9; n++) g.fill(-8 + n, -r - 14 + n, 9 - n, -r - 13 + n, 0xFFFFFF55); // pointer
            g.pose().popMatrix();
            pix(g, "WHO WINS?", w / 2f, 8, 2.5f, 0xFFFFFFFF, 0xFFFF66DD, now);
            if (now - spinAt > 7000) { spinAt = 0; finish(); }
        }
        long since = now - winAt;
        if (since < 6000 && spinAt == 0) { // winner celebration
            g.fill(0, 0, w, h, (int) (150 * Math.min(1, since / 250.0)) << 24);
            for (int n = 0; n < 70; n++)
                box(g, (n * 97) % w, (since * (0.08 + n % 5 * 0.02) + n * 41) % h, 4,
                        java.awt.Color.HSBtoRGB(n * 0.13f, 0.8f, 1f));
            float slam = 1 + (float) Math.max(0, 1 - since / 300.0) * 2;
            pix(g, winTitle, w / 2f, h / 2f - 55, 4 * slam, 0xFFFFF6AA, 0xFFFF9900, now);
            for (int n = 0; n < Math.min(5, winNames.size()); n++)
                pix(g, winNames.get(n), w / 2f, h / 2f - 16 + n * 17, 2, 0xFFFFFFFF, 0xFF66CCFF, 0);
            pix(g, winSub, w / 2f, h / 2f + 72, 2, 0xFFAAFFBB, 0xFF22DD55, 0);
            lab(g, w * 0.14f, h - 34 - (float) Math.abs(Math.sin(since / 180.0)) * 30, 3.5f, 0xFFFFD700, since);
        }

        // Small ones leave the queue at once and stack up like achievements
        for (var it = alerts.iterator(); it.hasNext() && toasts.size() < 4; ) {
            Alert a = it.next();
            if (a.amount() >= 5e7) continue;
            it.remove();
            toasts.add(new Toast(a, now));
            play(COIN, a.title().endsWith("BITS!") ? 1.5f : 1f);
        }
        toasts.removeIf(p -> now - p.start() > 4000);
        for (int i = 0; i < toasts.size(); i++) toast(g, toasts.get(i), now - toasts.get(i).start(), 6 + i * 35);

        long age = now - bannerAt;
        var next = alerts.stream().filter(a -> a.amount() >= 5e7).findFirst().orElse(null);
        if (next != null && (current == null || age > 3500)) {
            alerts.remove(next);
            current = next;
            bannerAt = now;
            age = 0;
            beats = 0;
            variant = random.nextInt(4);
            hype = HYPE[random.nextInt(HYPE.length)];
            combo = now - lastBig < 30_000 ? combo + 1 : 1;
            lastBig = now;
            int t = next.tier();
            SoundEvent[] layers = {FANFARE, AIRHORN, DROP, BOOM, CROWD, LASERS, ANTHEM};
            for (int i = 0; i < Math.min(t, layers.length); i++) play(layers[i], 1f);
            if (t == 8) play(AIRHORN, 1.25f);
        }
        if (current == null) return;
        if (age > 4500 + current.tier() * 700L) { current = null; return; }
        dono(g, age);
    }

    record Toast(Alert alert, long start) {}
    static final List<Toast> toasts = new ArrayList<>();
    static final SoundEvent COIN = sound("coin"), FANFARE = sound("fanfare"), AIRHORN = sound("airhorn"),
            DROP = sound("drop"), LASERS = sound("lasers"), CROWD = sound("crowd"), BOOM = sound("boom"), ANTHEM = sound("anthem");

    static SoundEvent sound(String name) {
        return SoundEvent.createVariableRangeEvent(Identifier.fromNamespaceAndPath("streamgiveaway", name));
    }

    static void toast(GuiGraphicsExtractor g, Toast p, long age, int y) {
        var font = Minecraft.getInstance().font;
        Alert a = p.alert();
        boolean bits = a.title().endsWith("BITS!"); // Twitch cheers get their own purple look
        String head = a.amount() == 0 ? a.title() : "DONATION GET";
        String body = a.amount() == 0 ? a.text() : a.text() + "  $" + money(a.amount());
        int width = Math.max(head.length() * 6, font.width(body)) + 42;
        double in = Math.max(0, Math.min(1, Math.min(age, 4000 - age) / 250.0));
        int x = g.guiWidth() - (int) ((width + 4) * in);
        panel(g, x, y, width, 32, age < 300 ? 0xFFFFFFFF : bits ? 0xFF9146FF : 0xFFFFC400);
        g.fill(x + 6, y + 6, x + 26, y + 26, bits ? 0xFF2A1250 : 0xFF3A2A00);
        if (bits) // spinning purple gem
            for (int d = -8; d <= 8; d++) {
                int half = (int) ((8 - Math.abs(d)) * (0.35 + 0.65 * Math.abs(Math.cos(age / 250.0))));
                g.fill(x + 16 - half, y + 16 + d, x + 17 + half, y + 17 + d, d < 0 ? 0xFFD2B0FF : 0xFF9146FF);
            }
        else lab(g, x + 16, y + 17, 0.8f, 0xFFFFC400, age);
        pix(g, head, x + 32 + (head.length() * 6 - 1) / 2f, y + 6, 1, bits ? 0xFFE9D8FF : 0xFFFFF6AA, bits ? 0xFF9146FF : 0xFFFF9900, 0);
        g.text(font, body, x + 32, y + 19, 0xFFFFFFFF);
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

    static final List<List<int[]>> FRAMES = new ArrayList<>();

    static List<int[]> frame(double yaw, int wag) {
        Map<String, int[]> voxels = new HashMap<>();
        for (int n = 0; n < PARTS.length; n++) {
            int[] b = PARTS[n];
            int z = n >= PARTS.length - 2 ? wag : 0;
            for (int i = b[0]; i < b[0] + b[3]; i++)
                for (int j = b[1]; j < b[1] + b[4]; j++)
                    for (int m = b[2]; m < b[2] + b[5]; m++)
                        voxels.put(i + "," + j + "," + (m + z), new int[]{i, j, m + z, b[6]});
        }
        double cos = Math.cos(yaw), sin = Math.sin(yaw);
        List<double[]> points = new ArrayList<>();
        for (int[] v : voxels.values()) {
            boolean top = !voxels.containsKey(v[0] + "," + (v[1] - 1) + "," + v[2]);
            double depth = v[0] * sin + v[2] * cos;
            float light = top ? 0.35f : (float) Math.max(0, 0.12 + depth * 0.01);
            points.add(new double[]{v[0] * cos - v[2] * sin, v[1] + depth * 0.35, depth - v[1] * 0.35, mix(v[3], 0x8890AA, light)});
        }
        points.sort(Comparator.comparingDouble(p -> p[2]));
        Map<Long, int[]> front = new LinkedHashMap<>(); // one square per spot, hidden ones dropped
        for (double[] p : points) {
            int px = (int) Math.round(p[0]), py = (int) Math.round(p[1]);
            long spot = ((long) px << 32) ^ (py & 0xFFFFFFFFL);
            front.remove(spot);
            front.put(spot, new int[]{px, py, (int) p[3]});
        }
        return new ArrayList<>(front.values());
    }

    static void lab(GuiGraphicsExtractor g, float x, float y, float size, int outline, long age) {
        if (FRAMES.isEmpty())
            for (int i = 0; i < 48; i++) FRAMES.add(frame(i / 2 * Math.PI / 12, i % 2 == 0 ? -1 : 1));
        g.pose().pushMatrix();
        g.pose().translate(x, y);
        g.pose().scale(size, size);
        g.fill(-9, 8, 11, 10, outline & 0x88FFFFFF); // little glowing floor shadow
        for (int[] p : FRAMES.get((int) (age / 180 % 24) * 2 + (int) (age / 150 % 2)))
            g.fill(p[0], p[1], p[0] + 2, p[1] + 2, p[2]);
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
                for (int i = 0; i < 40; i++) {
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
                for (int i = 0; i < 60; i++) {
                    double p = ((a + i * 53) % 1700) / 1700.0;
                    double x = mx + Math.sin(i * 12.9) * mx * p;
                    double y = h - (Math.sin(i * 7.7) * 0.5 + 2.6) * h * p * (1 - p);
                    int half = 1 + (int) Math.abs(3 * Math.sin(a / 80.0 + i));
                    g.fill((int) x - half, (int) y, (int) x + half, (int) y + 7, i % 3 == 0 ? c1 : c2);
                }
            }
            case 6 -> { // meteors with impacts
                for (int i = 0; i < 14; i++) {
                    long q = (a + i * 190L) % 1100;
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
                for (int i = 0; i < 30; i++) line(g, (i * 71) % w, (a / 2 + i * 43) % h, (i * 71) % w - 4, (a / 2 + i * 43) % h + 12, 1, 0x886699FF);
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
                for (int i = 0; i < 140; i++) {
                    double p = 1 - ((a / 2600.0 + i / 140.0) % 1);
                    double ang = i % 4 * Math.PI / 2 + p * 7 - a / 500.0 + (i % 9) * 0.05, r = 26 + p * p * mx * 1.2;
                    box(g, mx + Math.cos(ang) * r, my + Math.sin(ang) * r * 0.55, 1 + (int) (p * 4), mix(c1, c2, (float) p));
                }
                for (int i = 0; i < 90; i++) {
                    double ang = i * Math.PI / 45 + a / 300.0;
                    box(g, mx + Math.cos(ang) * 30, my + Math.sin(ang) * 17, 3, mix(c1, c2, i % 9 / 9f));
                }
            }
            case 7 -> { // warp speed
                for (int i = 0; i < 70; i++) {
                    double ang = i * 2.39996, p = ((a / 900.0 + (i * 0.6180339) % 1) % 1);
                    double r = p * p * w * 0.7, len = 3 + p * p * 70;
                    line(g, mx + Math.cos(ang) * r, my + Math.sin(ang) * r,
                            mx + Math.cos(ang) * (r + len), my + Math.sin(ang) * (r + len), 1 + (int) (p * 2), mix(c2, c1, (float) p));
                }
            }
            default -> { // supernova
                for (int i = 0; i < 18; i++) {
                    double ang = i * Math.PI / 9 + a / 1400.0;
                    line(g, mx, my, mx + Math.cos(ang) * w, my + Math.sin(ang) * w, 7, java.awt.Color.HSBtoRGB(i / 36f + a / 1500f, 0.9f, 1f) & 0x55FFFFFF);
                }
                for (int ring = 0; ring < 3; ring++) {
                    double r = ((a + ring * 500) % 1500) * w / 2000.0;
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
        int k = ORDER[t];
        scene(g, k, age, w, h);
        int c1 = COLORS[k][0], c2 = COLORS[k][1];
        float slam = 1 + (float) Math.max(0, 1 - age / 300.0) * 2;
        long rumble = 500 + t * 350L;
        int shake = age < rumble ? (int) (Math.sin(age / 14.0) * t * 2 * (rumble - age) / rumble) : 0;
        if (beats < t * 2 && age > (beats + 1) * 320L) {
            play(BOOM, 0.8f + (beats % 3) * 0.2f);
            beats++;
        }
        for (int ring = 0; ring < t; ring++) { // one opening shockwave per level
            double r = (age - ring * 140) * w / 900.0;
            if (r <= 0 || r > w) continue;
            for (int i = 0; i < 48; i++)
                box(g, w / 2 + Math.cos(i * Math.PI / 24) * r, h / 2 + Math.sin(i * Math.PI / 24) * r, 2 + t / 2, c1);
        }
        int edge = t + (int) (t * 0.5 * Math.sin(age / 90.0));
        g.fill(0, 0, w, edge, c2);
        g.fill(0, h - edge, w, h, c2);
        g.fill(0, 0, edge, h, c2);
        g.fill(w - edge, 0, w, h, c2);
        String title = current.title().replace("!", "");
        float size = Math.min(4f + t * 0.45f, w * 0.85f / (title.length() * 6)) * slam;
        float mid = w / 2f + shake, y = h / 2f - size * 5;
        int count = 20 + t * 5;
        switch (variant) { // random bonus show, so two donos rarely look the same
            case 0 -> { // confetti cannons from both corners
                for (int i = 0; i < count; i++) {
                    double p = ((age + i * 37) % 1400) / 1400.0;
                    double x = (20 + (i * 53) % (w * 0.6)) * p;
                    box(g, i % 2 == 0 ? x : w - x, h - (1.2 + i % 7 * 0.2) * h * p * (1 - p * 0.7), 4,
                            java.awt.Color.HSBtoRGB(i * 0.13f, 0.8f, 1f));
                }
            }
            case 1 -> { // disco spotlights
                for (int i = 0; i < 6; i++) {
                    double sx = w * (i + 0.5) / 6, ex = sx + Math.sin(age / 250.0 + i * 2) * w * 0.3;
                    for (int q = -3; q <= 3; q++)
                        line(g, sx, 0, ex + q * 7, h, 4, java.awt.Color.HSBtoRGB(i / 6f + age / 900f, 0.9f, 1f) & 0x30FFFFFF);
                }
            }
            case 2 -> { // the lab brought friends
                for (int i = 0; i < 3; i++)
                    lab(g, (float) ((age / 4 + i * w / 3) % (w + 60)) - 30,
                            14 + (float) Math.abs(Math.sin(age / 110.0 + i)) * 10, 1.4f,
                            java.awt.Color.HSBtoRGB(i / 3f + age / 700f, 0.8f, 1f), age + i * 900L);
            }
            default -> { // star burst
                for (int i = 0; i < count; i++) {
                    double p = ((age + i * 91) % 900) / 900.0, ang = i * 2.39996;
                    double x = w / 2 + Math.cos(ang) * p * w * 0.6, sy = h / 2 + Math.sin(ang) * p * h * 0.7;
                    int r = 1 + (int) (p * 5);
                    g.fill((int) x - r, (int) sy, (int) x + r + 1, (int) sy + 1, 0xFFFFFF99);
                    g.fill((int) x, (int) sy - r, (int) x + 1, (int) sy + r + 1, 0xFFFFFF99);
                }
            }
        }

        // the lab does something different at every level
        float dx = w * 0.14f, dy = h - 30, turn = 0, big = 3 + t * 0.2f;
        double time = age;
        switch (k) {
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
                for (int n = 10; n > 0; n--)
                    box(g, dx - n * 9, dy + 6 + Math.sin(time / 60 + n) * 3, 18 - n, mix(0xFFFF2200, 0xFFFFE066, 1 - n / 10f));
                turn = 0.15f;
            }
            case 7 -> { // superdog flight
                dx = (float) (time / 3 % (w + 120)) - 60;
                dy = h * 0.8f - (float) Math.sin(time / 250) * 20;
                turn = -0.3f;
                for (int n = 0; n < 4; n++) line(g, dx - 100, dy - 10 + n * 7, dx - 30, dy - 10 + n * 7, 2, c2);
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
        lab(g, 0, 0, big, k == 5 && age / 80 % 2 == 0 ? 0xFFFFFFFF : c1, age);
        g.pose().popMatrix();
        pix(g, SCENES[k], mid, y - 22, 2, c2, c1, age);
        pix(g, title, mid, y, size, c1, c2, age);
        pix(g, current.text(), mid, y + size * 9, 2.5f, 0xFFFFFFFF, c1, 0);
        pix(g, cash, mid, y + size * 9 + 24, 4, 0xFFAAFFBB, 0xFF22DD55, 0);
        for (int i = 0; i < 14; i++) {
            int bar = 8 + (int) (Math.abs(Math.sin(age / 90.0 + i * 1.7)) * (20 + t * 7));
            int by = h / 14 * i;
            g.fill(0, by, bar, by + h / 14 - 2, mix(c1, c2, i / 13f));
            g.fill(w - bar, by, w, by + h / 14 - 2, mix(c1, c2, i / 13f));
        }
        float beat = 2.2f + (float) Math.abs(Math.sin(age / 130.0)) * 0.8f;
        if (age > 600) { // hype word stamps in after the title
            g.pose().pushMatrix();
            g.pose().translate(w / 2f, 14);
            g.pose().rotate((float) Math.sin(age / 200.0) * 0.08f);
            pix(g, hype, 0, 0, beat, 0xFFFFFFFF, java.awt.Color.HSBtoRGB(age / 500f, 0.9f, 1f), age);
            g.pose().popMatrix();
        }
        if (combo > 1) pix(g, "COMBO X" + combo + "!", w - 60, 40, 1.8f + Math.min(combo, 6) * 0.15f, 0xFFFFFF55, 0xFFFF3300, age);
        if (age < 250) g.fill(0, 0, w, h, (int) (230 * (1 - age / 250.0)) << 24 | 0xFFFFFF);
    }
}
