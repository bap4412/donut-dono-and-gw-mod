package g;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public class Menu extends Screen {
    static String user = "", seconds = "60";
    static final String[] GAMES = {"wheel", "guess", "race", "anvils", "dogs", "balloons", "lava", "tickle", "spam"},
            NAMES = {"Wheel", "Guess", "Race", "Anvils", "Dog race", "Balloons", "Lava", "Tickle", "Spam"};
    static int chosen;

    Menu() { super(Component.literal("Stream Giveaway")); }

    private final java.util.List<Button> skinned = new java.util.ArrayList<>();
    private final java.util.List<EditBox> fields = new java.util.ArrayList<>();

    private EditBox box(int x, int y, int w, String value, java.util.function.Consumer<String> save) {
        EditBox b = new EditBox(font, x + 5, y + 5, w - 10, 11, Component.empty());
        b.setBordered(false);
        fields.add(b);
        b.setValue(value);
        b.setResponder(save);
        return addRenderableWidget(b);
    }

    private void button(String label, int x, int y, int w, Runnable action) {
        skinned.add(addRenderableWidget(Button.builder(Component.literal(label), b -> action.run()).bounds(x, y, w, 20).build()));
    }

    @Override
    protected void init() {
        int x = width / 2 - 150, y = 40;
        skinned.clear();
        fields.clear();
        box(x + 80, y, 130, user, v -> user = v);
        button("§dConnect", x + 215, y - 1, 85, () -> Twitch.connect(user));
        box(x + 80, y + 24, 60, String.valueOf(Mod.count), v -> {
            if (v.matches("\\d{1,3}")) Mod.count = Math.max(1, Integer.parseInt(v));
        });
        box(x + 220, y + 24, 80, Mod.prize, v -> {
            if (v.matches("\\d+(\\.\\d+)?[kKmMbB]?")) Mod.prize = v;
        });
        button("§aOpen / close entries", x, y + 48, 148, () -> Mod.open = !Mod.open);
        button("§cClear entries", x + 152, y + 48, 148, Mod::reset);
        button("§cReset board", x + 238, 10, 66, () -> { Mod.totals.clear(); Mod.saveBoard(); });
        Button[] pick = new Button[1];
        pick[0] = addRenderableWidget(Button.builder(Component.literal("§eGame: " + NAMES[chosen]), b -> {
            chosen = (chosen + 1) % GAMES.length;
            pick[0].setMessage(Component.literal("§eGame: " + NAMES[chosen]));
        }).bounds(x, y + 72, 110, 20).build());
        button("§aStart", x + 113, y + 72, 62, () -> Mod.start(GAMES[chosen]));
        button("§dTest", x + 178, y + 72, 52, () -> Mod.test(GAMES[chosen]));
        button("§bDraw guess", x + 233, y + 72, 67, Mod::drawGuess);
        skinned.add(pick[0]);
        box(x + 80, y + 98, 60, seconds, v -> seconds = v);
        button("§6Start / end auction", x + 152, y + 97, 148, () -> {
            if (Mod.auctionEnd > 0) Mod.endAuction();
            else if (seconds.matches("\\d{1,4}") && !minecraft.player.getMainHandItem().isEmpty()) {
                Mod.bids.clear();
                Mod.auctionTest = false;
                var held = minecraft.player.getMainHandItem(); // hold what you're selling
                Mod.item = held.isEmpty() ? "nothing (hold the item!)" : held.getCount() + "x " + held.getHoverName().getString();
                Mod.auctionEnd = System.currentTimeMillis() + Long.parseLong(seconds) * 1000;
            }
        });
        // Fills the chat box only. You press Enter yourself.
        button("§aNext payout", x, y + 122, 148, () -> {
            if (!Mod.payouts.isEmpty()) minecraft.gui.setScreen(new ChatScreen(Mod.payouts.poll(), false));
        });
        button("§aTPA to visit winner", x, y + 146, 148, () -> {
            if (!Mod.tpTarget.isEmpty()) minecraft.gui.setScreen(new ChatScreen("/tpa " + Mod.tpTarget, false));
        });
        button("§dSpin visit now", x + 152, y + 146, 148, Mod::spinVisit);
        button("§dTest dono", x + 152, y + 122, 148, () -> Mod.alert("TestViewer", 10_000_000));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
        int x = width / 2 - 150;
        long now = System.currentTimeMillis();
        int left = x - 10, right = x + 310, top = 6, bottom = 228;
        g.fill(left, top, right, bottom, 0xD8120A24);
        g.fill(left, top, right, 37, 0xFF2A1650);
        for (int i = left; i < right; i += 4) { // moving rainbow border
            int c = java.awt.Color.HSBtoRGB((i + now / 8f) / 320f, 0.8f, 1f);
            g.fill(i, top - 2, Math.min(i + 4, right), top, c);
            g.fill(i, bottom, Math.min(i + 4, right), bottom + 2, c);
        }
        for (int i = top; i < bottom; i += 4) {
            int c = java.awt.Color.HSBtoRGB((i - now / 8f) / 200f, 0.8f, 1f);
            g.fill(left - 2, i, left, Math.min(i + 4, bottom), c);
            g.fill(right, i, right + 2, Math.min(i + 4, bottom), c);
        }
        if (left > 70) for (int side = 0; side < 2; side++) { // spinning wheels
            g.pose().pushMatrix();
            g.pose().translate(side == 0 ? left / 2f : width - left / 2f, 104);
            g.pose().rotate((side == 0 ? 1 : -1) * (now % 6283) / 1000f);
            for (int i = 0; i < 48; i++) {
                g.pose().rotate((float) Math.PI / 24);
                g.fill(6, -2, 30, 2, java.awt.Color.HSBtoRGB(i / 6 * 0.125f, 0.7f, 1f));
            }
            g.pose().popMatrix();
        }
        Mod.pix(g, "UTK1 STREAM HUB", width / 2f - 30, 11, 1.7f, 0xFFFFFFFF, java.awt.Color.HSBtoRGB(now % 4000 / 4000f, 0.7f, 1f), now);
        boolean live = Twitch.status.startsWith("connected");
        g.centeredText(font, "● " + Twitch.status, width / 2, 26, live ? 0xFF55FF55 : 0xFFFF5555);
        for (EditBox field : fields)
            Mod.panel(g, field.getX() - 5, field.getY() - 5, field.getWidth() + 10, 19, 0xFF8A5CFF);
        super.extractRenderState(g, mx, my, delta);
        for (Button b : skinned) { // paint over the vanilla buttons
            String label = b.getMessage().getString();
            int accent = switch (label.charAt(1)) {
                case 'a' -> 0xFF33FF99; case 'b' -> 0xFF33CCFF; case 'c' -> 0xFFFF5577;
                case 'd' -> 0xFFFF66DD; case 'e' -> 0xFFFFE044; default -> 0xFFFFAA22;
            };
            int bx = b.getX(), by = b.getY(), bw = b.getWidth(), bh = b.getHeight();
            Mod.panel(g, bx, by, bw, bh, accent);
            if (b.isHovered()) g.fill(bx + 2, by + 2, bx + bw - 2, by + bh - 2, accent & 0x55FFFFFF);
            g.centeredText(font, "§l" + label.substring(2), bx + bw / 2, by + (bh - 8) / 2,
                    b.isHovered() ? 0xFFFFFFFF : accent);
        }
        g.text(font, "Twitch user", x, 45, 0xFFD9B3FF);
        g.text(font, "Winners", x, 69, 0xFFFFE066);
        g.text(font, "$ each", x + 165, 69, 0xFF55FF55);
        g.text(font, "Auction secs", x, 143, 0xFFFFAA33);
        g.text(font, "Entries: " + Mod.entries.size() + (Mod.open ? " (OPEN)" : " (closed)")
                + "   Payouts waiting: " + Mod.payouts.size(), x, 212, Mod.open ? 0xFF55FF55 : 0xFFBBBBBB);
    }

    @Override
    public boolean isPauseScreen() { return false; }
}
