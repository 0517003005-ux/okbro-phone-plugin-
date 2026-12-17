package me.server.phone;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.AxisAngle4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A floating 3D phone built from display entities. Only the owner can see it.
 * Buttons are Interaction entities (right-click them).
 */
public final class PhoneSession {

    public enum Page { HOME, CALLS, MSG_MENU, MSG_TO, INBOX, NEWS, MARKET, MARKET_MINE, TRANSFER, INCOMING, RINGING, IN_CALL }

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");

    private final PhonePlugin plugin;
    private final Player player;
    private final PhoneModel model;
    private final UUID id;
    private final float S;          // overall scale
    private final float TS;         // text scale
    private final boolean anchorBottom;
    private final Location origin;
    private final Vector right;     // axis-aligned "right" of the phone plane
    private final Vector toward;    // axis-aligned direction pointing at the player
    private final Quaternionf rot;  // turns the model's local axes into the phone plane

    private final List<Entity> frame = new ArrayList<>();
    private final List<Entity> content = new ArrayList<>();
    private final Map<UUID, Runnable> actions = new HashMap<>();
    private Page page = Page.HOME;
    private int offset = 0;
    private long lastClick = 0;

    public PhoneSession(PhonePlugin plugin, Player player, PhoneModel model) {
        this.plugin = plugin;
        this.player = player;
        this.model = model;
        this.id = player.getUniqueId();
        this.S = (float) (plugin.getConfig().getDouble("scale", 1.4) * model.scale());
        this.TS = 0.2f * S;
        this.anchorBottom = plugin.getConfig().getBoolean("text-anchor-bottom", true);

        Location eye = player.getEyeLocation();
        double yaw = Math.toRadians(eye.getYaw());
        Vector fwd = new Vector(-Math.sin(yaw), 0, Math.cos(yaw));
        double dist = plugin.getConfig().getDouble("distance", 1.3);
        RayTraceResult wall = eye.getWorld().rayTraceBlocks(eye, fwd, dist + 0.6, FluidCollisionMode.NEVER, true);
        if (wall != null) dist = Math.max(0.7, wall.getHitPosition().distance(eye.toVector()) - 0.6);
        Location o = eye.clone().add(fwd.clone().multiply(dist)).add(0, -0.12, 0);
        o.setYaw(0);
        o.setPitch(0);
        this.origin = o;

        // snap the plane to a cardinal direction so the square hitboxes line up
        double snapped = Math.toRadians(Math.round(eye.getYaw() / 90.0) * 90.0);
        Vector sf = new Vector(-Math.sin(snapped), 0, Math.cos(snapped));
        this.right = new Vector(-Math.cos(snapped), 0, -Math.sin(snapped));
        this.toward = sf.multiply(-1);
        this.rot = new Quaternionf().rotationY((float) (Math.PI - snapped));
    }

    public Player player() { return player; }

    public boolean stillValid() {
        return player.isOnline() && !player.isDead()
                && player.getWorld().equals(origin.getWorld())
                && player.getLocation().distanceSquared(origin) < 16;
    }

    public void open() {
        frame.add(rect(0, 0, 0, 0.58, 1.00, 0.04, model.body()));
        frame.add(rect(0, 0, 0.03, 0.52, 0.90, 0.004, Material.GRAY_CONCRETE));
        addModelDetails();
        player.playSound(player.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.7f, 1.4f);
        player.sendActionBar(Component.text("Right-click the buttons - sneak to put the phone away",
                NamedTextColor.GRAY));
        render();
    }

    /** Details that make each model look different: side buttons, camera hole, pen slot and fold hinge. */
    private void addModelDetails() {
        Material dark = Material.BLACK_CONCRETE;
        Material edge = model.body() == Material.BLACK_CONCRETE ? Material.GRAY_CONCRETE : dark;
        // power + volume buttons on the right edge
        frame.add(rect(0.295, 0.15, 0, 0.012, 0.14, 0.03, edge));
        frame.add(rect(0.295, -0.02, 0, 0.012, 0.07, 0.03, edge));
        if (model.punchHole()) frame.add(rect(0, 0.478, 0.022, 0.02, 0.02, 0.004, dark));
        if (model.pen()) frame.add(rect(0.15, -0.478, 0.022, 0.14, 0.012, 0.004, dark));
        // fold line, drawn on top of the screen but under the buttons and text
        switch (model.hinge()) {
            case HORIZONTAL -> frame.add(rect(0, 0, 0.0325, 0.52, 0.008, 0.002, dark));
            case VERTICAL -> frame.add(rect(0, 0, 0.0325, 0.008, 0.90, 0.002, dark));
            case NONE -> { }
        }
    }

    public void close() {
        clearContent();
        for (Entity e : frame) e.remove();
        frame.clear();
    }

    public void click(UUID entityId) {
        long now = System.currentTimeMillis();
        if (now - lastClick < 250) return;
        Runnable r = actions.get(entityId);
        if (r == null) return;
        lastClick = now;
        player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
        r.run();
    }

    // ----------------------------------------------------------- rendering

    public void render() {
        clearContent();
        Page forced = plugin.callPage(id);
        if (forced != null) page = forced;
        else if (page == Page.INCOMING || page == Page.RINGING || page == Page.IN_CALL) page = Page.HOME;

        switch (page) {
            case HOME -> home();
            case CALLS -> playerList(true);
            case MSG_TO -> playerList(false);
            case MSG_MENU -> msgMenu();
            case INBOX -> inbox();
            case NEWS -> news();
            case MARKET -> market();
            case MARKET_MINE -> marketMine();
            case TRANSFER -> transferList();
            case INCOMING -> incoming();
            case RINGING -> ringingOut();
            case IN_CALL -> inCall();
        }
    }

    private void go(Page p) {
        page = p;
        offset = 0;
        render();
    }

    private void home() {
        // Home screen: clear header, app grid and a dedicated marketplace shortcut.
        panel(0, 0.02, 0.49, 0.76, Material.BLACK_CONCRETE);
        title("DELARIA  " + LocalTime.now(PhonePlugin.zone()).format(CLOCK));
        divider(0, 0.235, 0.43);

        appButton(-0.12, 0.105, Material.LIME_CONCRETE, "CALLS", () -> go(Page.CALLS));
        appButton(0.12, 0.105, Material.CYAN_CONCRETE,
                plugin.unread(id) > 0 ? "MESSAGES " + plugin.unread(id) : "MESSAGES",
                () -> go(Page.MSG_MENU));
        appButton(-0.12, -0.075, Material.PURPLE_CONCRETE, "CAMERA", () -> {
            plugin.closePhone(player);
            plugin.camera().takePhoto(player);
        });
        appButton(0.12, -0.075, Material.BLUE_CONCRETE, "NEWS", () -> go(Page.NEWS));

        button(-0.1125, -0.265, 0.205, 0.105, Material.PURPLE_CONCRETE, "MARKET",
                () -> go(Page.MARKET));
        button(0.1125, -0.265, 0.205, 0.105, Material.ORANGE_CONCRETE, "TRANSFER",
                () -> go(Page.TRANSFER));
        button(0, -0.385, 0.43, 0.075, Material.GRAY_CONCRETE, "LOCK PHONE",
                () -> plugin.closePhone(player));
    }

    private void appButton(double x, double y, Material color, String label, Runnable action) {
        panel(x, y, 0.205, 0.145, Material.GRAY_CONCRETE);
        button(x, y, 0.185, 0.125, color, label, action);
    }

    private void divider(double x, double y, double width) {
        content.add(rect(x, y, 0.045, width, 0.006, 0.003, Material.GRAY_CONCRETE));
    }

    private void panel(double x, double y, double width, double height, Material material) {
        content.add(rect(x, y, 0.025, width, height, 0.008, material));
    }

    private void msgMenu() {
        pageHeader("MESSAGES", "Stay in touch");
        button(0, 0.12, 0.43, 0.13, Material.CYAN_CONCRETE, "NEW MESSAGE  >",
                () -> go(Page.MSG_TO));
        button(0, -0.045, 0.43, 0.13, Material.BLUE_CONCRETE,
                plugin.unread(id) > 0 ? "INBOX  (" + plugin.unread(id) + ")" : "INBOX",
                () -> go(Page.INBOX));
        button(0, -0.34, 0.43, 0.085, Material.GRAY_CONCRETE, "BACK",
                () -> go(Page.HOME));
    }

    private void pageHeader(String heading, String subtitle) {
        panel(0, 0.02, 0.49, 0.76, Material.BLACK_CONCRETE);
        title(heading);
        content.add(text(0, 0.30, 0.075, Component.text(subtitle, NamedTextColor.GRAY),
                1, TextDisplay.TextAlignment.CENTER));
        divider(0, 0.235, 0.43);
    }

    private void playerList(boolean call) {
        title(call ? "Call who?" : "Message who?");
        List<Player> list = new ArrayList<>(Bukkit.getOnlinePlayers());
        list.removeIf(p -> p.getUniqueId().equals(id));
        list.sort(Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER));

        final int per = 5;
        if (list.isEmpty()) body(List.of(Component.text("Nobody else online", NamedTextColor.GRAY)), 0.1);
        offset = Math.max(0, Math.min(offset, Math.max(0, (list.size() - 1) / per * per)));
        for (int i = 0; i < per && offset + i < list.size(); i++) {
            Player t = list.get(offset + i);
            double y = 0.28 - i * 0.115;
            button(0, y, 0.46, 0.095, call ? Material.LIME_CONCRETE : Material.CYAN_CONCRETE,
                    clip(t.getName(), 14), () -> {
                        if (call) plugin.startCall(player, t);
                        else plugin.beginCompose(player, t.getUniqueId(), t.getName());
                    });
        }
        if (offset > 0) button(-0.17, -0.31, 0.14, 0.09, Material.GRAY_CONCRETE, "<", () -> { offset -= per; render(); });
        button(0, -0.31, 0.16, 0.09, Material.GRAY_CONCRETE, "Back", () -> go(call ? Page.HOME : Page.MSG_MENU));
        if (offset + per < list.size())
            button(0.17, -0.31, 0.14, 0.09, Material.GRAY_CONCRETE, ">", () -> { offset += per; render(); });
    }

    private void transferList() {
        title("Transfer to?");
        if (!plugin.market().isAvailable()) {
            body(List.of(Component.text("ECONOMY OFFLINE", NamedTextColor.RED),
                    Component.text("Vault + EssentialsX required", NamedTextColor.GRAY)), 0.05);
            button(0, -0.31, 0.16, 0.09, Material.GRAY_CONCRETE, "Back", () -> go(Page.HOME));
            return;
        }
        List<Player> list = new ArrayList<>(Bukkit.getOnlinePlayers());
        list.removeIf(p -> p.getUniqueId().equals(id));
        list.sort(Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER));

        final int per = 5;
        if (list.isEmpty()) body(List.of(Component.text("Nobody else online", NamedTextColor.GRAY)), 0.1);
        offset = Math.max(0, Math.min(offset, Math.max(0, (list.size() - 1) / per * per)));
        for (int i = 0; i < per && offset + i < list.size(); i++) {
            Player t = list.get(offset + i);
            double y = 0.28 - i * 0.115;
            button(0, y, 0.46, 0.095, Material.ORANGE_CONCRETE, clip(t.getName(), 14),
                    () -> plugin.beginTransfer(player, t.getUniqueId(), t.getName()));
        }
        if (offset > 0) button(-0.17, -0.31, 0.14, 0.09, Material.GRAY_CONCRETE, "<", () -> { offset -= per; render(); });
        button(0, -0.31, 0.16, 0.09, Material.GRAY_CONCRETE, "Back", () -> go(Page.HOME));
        if (offset + per < list.size())
            button(0.17, -0.31, 0.14, 0.09, Material.GRAY_CONCRETE, ">", () -> { offset += per; render(); });
    }

    private void inbox() {
        title("Inbox");
        List<PhonePlugin.Entry> all = plugin.inbox(id);
        List<Component> lines = new ArrayList<>();
        if (all.isEmpty()) lines.add(Component.text("No messages", NamedTextColor.GRAY));
        else {
            int from = Math.max(0, all.size() - 4);
            for (int i = all.size() - 1; i >= from; i--) {
                PhonePlugin.Entry e = all.get(i);
                String when = PhonePlugin.fmtTime(e.time());
                when = when.substring(when.indexOf(' ') + 1);
                lines.add(Component.text(clip(e.who(), 10) + " " + when,
                        e.read() ? NamedTextColor.GRAY : NamedTextColor.YELLOW));
                for (String l : wrap(e.text(), 16, 2)) lines.add(Component.text(l, NamedTextColor.WHITE));
            }
        }
        body(lines, 0.03);
        plugin.markRead(id);
        button(0, -0.34, 0.46, 0.09, Material.GRAY_CONCRETE, "Back", () -> go(Page.MSG_MENU));
    }

    private void news() {
        title("News");
        List<PhonePlugin.Entry> all = plugin.announcements();
        List<Component> lines = new ArrayList<>();
        if (all.isEmpty()) lines.add(Component.text("No announcements", NamedTextColor.GRAY));
        else {
            int from = Math.max(0, all.size() - 3);
            for (int i = all.size() - 1; i >= from; i--) {
                PhonePlugin.Entry e = all.get(i);
                lines.add(Component.text(clip(e.who(), 9) + " " + PhonePlugin.fmtTime(e.time()), NamedTextColor.GOLD));
                for (String l : wrap(e.text(), 16, 3)) lines.add(Component.text(l, NamedTextColor.WHITE));
            }
        }
        body(lines, 0.03);
        button(0, -0.34, 0.46, 0.09, Material.GRAY_CONCRETE, "Back", () -> go(Page.HOME));
    }

    private void market() {
        pageHeader("MARKETPLACE", "Player-to-player trading");
        if (!plugin.market().isAvailable()) {
            body(List.of(Component.text("ECONOMY OFFLINE", NamedTextColor.RED),
                    Component.text("Vault + EssentialsX required", NamedTextColor.GRAY)), 0.05);
        } else {
            List<MarketManager.Listing> all = plugin.market().listings();
            List<MarketManager.Listing> other = all.stream()
                    .filter(l -> !l.sellerId().equals(id)).toList();
            if (other.isEmpty()) {
                body(List.of(Component.text("Nothing for sale yet", NamedTextColor.GRAY),
                        Component.text("Be the first to list an item.", NamedTextColor.DARK_GRAY)), 0.04);
            }
            int per = 3;
            offset = Math.max(0, Math.min(offset, Math.max(0, (other.size() - 1) / per * per)));
            for (int i = 0; i < per && offset + i < other.size(); i++) {
                MarketManager.Listing listing = other.get(offset + i);
                String priceLine = clip(plugin.market().format(listing.price()), 16);
                double y = 0.145 - i * 0.145;
                panel(0, y, 0.465, 0.125, Material.GRAY_CONCRETE);
                itemIcon(ICON_X, y, ICON_SIZE, listing.item());
                List<Component> rowLines = new ArrayList<>();
                int widest = 0;
                for (String l : wrap(listing.item().getAmount() + "x " + niceName(listing.item().getType()), LABEL_CHARS, 3)) {
                    rowLines.add(Component.text(l, NamedTextColor.WHITE));
                    widest = Math.max(widest, l.length());
                }
                rowText(y, rowLines, widest);
                button(0.145, y, 0.12, 0.085, Material.LIME_CONCRETE, priceLine,
                        () -> plugin.buyMarketListing(player, listing.id()));
            }
            if (offset > 0) button(-0.17, -0.265, 0.12, 0.075, Material.GRAY_CONCRETE, "<",
                    () -> { offset -= per; render(); });
            button(0, -0.265, 0.16, 0.075, Material.BLUE_CONCRETE, "MY ITEMS",
                    () -> go(Page.MARKET_MINE));
            if (offset + per < other.size()) button(0.17, -0.265, 0.12, 0.075, Material.GRAY_CONCRETE, ">",
                    () -> { offset += per; render(); });
        }
        button(-0.115, -0.375, 0.22, 0.075, Material.EMERALD_BLOCK, "SELL ITEM",
                () -> plugin.beginMarketSell(player));
        button(0.115, -0.375, 0.22, 0.075, Material.GRAY_CONCRETE, "HOME",
                () -> go(Page.HOME));
    }

    private void marketMine() {
        pageHeader("MY LISTINGS", "Manage your items for sale");
        List<MarketManager.Listing> mine = plugin.market().listings().stream()
                .filter(l -> l.sellerId().equals(id)).toList();
        if (mine.isEmpty()) {
            body(List.of(Component.text("No active listings", NamedTextColor.GRAY),
                    Component.text("Items you list will appear here.", NamedTextColor.DARK_GRAY)), 0.04);
        }
        int per = 3;
        offset = Math.max(0, Math.min(offset, Math.max(0, (mine.size() - 1) / per * per)));
        for (int i = 0; i < per && offset + i < mine.size(); i++) {
            MarketManager.Listing listing = mine.get(offset + i);
            double y = 0.145 - i * 0.145;
            panel(0, y, 0.465, 0.125, Material.GRAY_CONCRETE);
            itemIcon(ICON_X, y, ICON_SIZE, listing.item());
            List<Component> rowLines = new ArrayList<>();
            int widest = 0;
            for (String l : wrap(listing.item().getAmount() + "x " + niceName(listing.item().getType()), LABEL_CHARS, 2)) {
                rowLines.add(Component.text(l, NamedTextColor.WHITE));
                widest = Math.max(widest, l.length());
            }
            String priceText = clip(plugin.market().format(listing.price()), LABEL_CHARS);
            rowLines.add(Component.text(priceText, NamedTextColor.GOLD));
            widest = Math.max(widest, priceText.length());
            rowText(y, rowLines, widest);
            button(0.155, y, 0.13, 0.085, Material.RED_CONCRETE, "REMOVE",
                    () -> plugin.cancelMarketListing(player, listing.id()));
        }
        if (offset > 0) button(-0.17, -0.265, 0.12, 0.075, Material.GRAY_CONCRETE, "<",
                () -> { offset -= per; render(); });
        button(0, -0.265, 0.16, 0.075, Material.BLUE_CONCRETE, "MARKET",
                () -> go(Page.MARKET));
        if (offset + per < mine.size()) button(0.17, -0.265, 0.12, 0.075, Material.GRAY_CONCRETE, ">",
                () -> { offset += per; render(); });
        button(0, -0.375, 0.43, 0.075, Material.GRAY_CONCRETE, "BACK",
                () -> go(Page.MARKET));
    }

    private void incoming() {
        title("Incoming call");
        body(List.of(Component.text(PhonePlugin.nameOf(plugin.callPartner(id)), NamedTextColor.WHITE)), 0.18);
        button(-0.12, -0.08, 0.22, 0.22, Material.LIME_CONCRETE, "Answer", () -> plugin.answer(player));
        button(0.12, -0.08, 0.22, 0.22, Material.RED_CONCRETE, "Decline", () -> plugin.hangup(player));
    }

    private void ringingOut() {
        title("Calling...");
        body(List.of(Component.text(PhonePlugin.nameOf(plugin.callPartner(id)), NamedTextColor.WHITE)), 0.18);
        button(0, -0.10, 0.46, 0.12, Material.RED_CONCRETE, "Cancel", () -> plugin.hangup(player));
    }

    private void inCall() {
        title("In call");
        body(List.of(
                Component.text(PhonePlugin.nameOf(plugin.callPartner(id)), NamedTextColor.WHITE),
                Component.text("Type in chat", NamedTextColor.GRAY),
                Component.text("to talk", NamedTextColor.GRAY)), 0.15);
        button(0, -0.20, 0.46, 0.12, Material.RED_CONCRETE, "Hang up", () -> plugin.hangup(player));
    }

    // ------------------------------------------------------------- builders

    private Location at(double x, double y, double z) {
        return origin.clone()
                .add(right.clone().multiply(x * S))
                .add(0, y * S, 0)
                .add(toward.clone().multiply(z * S));
    }

    private void prep(Display e) {
        e.setVisibleByDefault(false);
        e.setPersistent(false);
        e.addScoreboardTag(PhonePlugin.UI_TAG);
        e.setBrightness(new Display.Brightness(15, 15));
        e.setViewRange(0.5f);
    }

    private BlockDisplay rect(double cx, double cy, double z, double w, double h, double d, Material m) {
        Location l = at(cx, cy, z);
        // rigid plate in the phone plane: rotate it ourselves and shift so its centre sits on the entity
        Vector3f shift = new Vector3f((float) (w * S / 2), (float) (h * S / 2), (float) (d * S / 2));
        rot.transform(shift);
        shift.negate();
        BlockDisplay bd = l.getWorld().spawn(l, BlockDisplay.class, e -> {
            prep(e);
            e.setBlock(Bukkit.createBlockData(m));
            e.setBillboard(Display.Billboard.FIXED);
            e.setTransformation(new Transformation(
                    shift,
                    new Quaternionf(rot),
                    new Vector3f((float) (w * S), (float) (h * S), (float) (d * S)),
                    new Quaternionf()));
        });
        player.showEntity(plugin, bd);
        return bd;
    }

    private TextDisplay text(double cx, double cy, double z, Component c, int lines, TextDisplay.TextAlignment align) {
        return text(cx, cy, z, c, lines, align, TS);
    }

    private TextDisplay text(double cx, double cy, double z, Component c, int lines, TextDisplay.TextAlignment align, float ts) {
        Location l = at(cx, cy, z);
        if (anchorBottom) l.add(0, -(lines * 0.25 * ts) / 2.0, 0);
        TextDisplay td = l.getWorld().spawn(l, TextDisplay.class, e -> {
            prep(e);
            e.text(c);
            e.setLineWidth(400);
            e.setDefaultBackground(false);
            e.setBackgroundColor(Color.fromARGB(0, 0, 0, 0));
            e.setShadowed(false);
            e.setAlignment(align);
            e.setBillboard(Display.Billboard.VERTICAL);
            e.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(),
                    new Vector3f(ts, ts, ts), new AxisAngle4f()));
        });
        player.showEntity(plugin, td);
        return td;
    }

    // ---- marketplace listing rows: item icon on the left, small label to its right
    private static final double ICON_X = -0.175;      // icon centre inside the row panel
    private static final double ICON_SIZE = 0.085;    // icon size (phone units)
    private static final double LABEL_LEFT = -0.12;   // left edge of the label text
    private static final float LABEL_SCALE = 0.7f;    // label text size relative to normal text
    private static final int LABEL_CHARS = 10;        // max characters per label line
    private static final double CHAR_W = 0.028;       // estimated width of one character (phone units)

    private void itemIcon(double cx, double cy, double size, ItemStack item) {
        Location l = at(cx, cy, 0.05);
        ItemStack shown = item.clone();
        shown.setAmount(1);
        float sc = (float) (size * S);
        ItemDisplay icon = l.getWorld().spawn(l, ItemDisplay.class, e -> {
            prep(e);
            e.setItemStack(shown);
            e.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.GUI);
            e.setBillboard(Display.Billboard.VERTICAL);
            e.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(),
                    new Vector3f(sc, sc, sc), new AxisAngle4f()));
        });
        player.showEntity(plugin, icon);
        content.add(icon);
    }

    /** Small label that starts at LABEL_LEFT (text displays are centred on their position, so shift by half the width). */
    private void rowText(double cy, List<Component> lines, int widestChars) {
        double cx = LABEL_LEFT + widestChars * CHAR_W * LABEL_SCALE / 2.0;
        content.add(text(cx, cy, 0.075, Component.join(JoinConfiguration.newlines(), lines),
                lines.size(), TextDisplay.TextAlignment.LEFT, TS * LABEL_SCALE));
    }

    static String niceName(Material m) {
        StringBuilder sb = new StringBuilder();
        for (String w : m.name().split("_")) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(w.charAt(0)).append(w.substring(1).toLowerCase());
        }
        return sb.toString();
    }

    private void title(String s) {
        content.add(text(0, 0.39, 0.07, Component.text(s, NamedTextColor.AQUA), 1, TextDisplay.TextAlignment.CENTER));
    }

    private void body(List<Component> lines, double cy) {
        content.add(text(0, cy, 0.07, Component.join(JoinConfiguration.newlines(), lines),
                lines.size(), TextDisplay.TextAlignment.LEFT));
    }

    private void button(double cx, double cy, double w, double h, Material m, String label, Runnable action) {
        // A dark rim gives each control a defined edge against the screen background.
        content.add(rect(cx, cy, 0.035, w + 0.012, h + 0.012, 0.004, Material.BLACK_CONCRETE));
        content.add(rect(cx, cy, 0.045, w, h, 0.004, m));
        content.add(text(cx, cy, 0.075, Component.text(label, NamedTextColor.WHITE), 1, TextDisplay.TextAlignment.CENTER));

        // hitbox is a square-section box: put its front face at the button surface, body behind the phone
        Location l = at(cx, cy - h / 2, 0.045 - w / 2);
        Interaction hit = l.getWorld().spawn(l, Interaction.class, e -> {
            e.setVisibleByDefault(false);
            e.setPersistent(false);
            e.addScoreboardTag(PhonePlugin.UI_TAG);
            e.setInteractionWidth((float) (w * S));
            e.setInteractionHeight((float) (h * S));
            e.setResponsive(true);
            e.setInvulnerable(true);
        });
        player.showEntity(plugin, hit);
        content.add(hit);
        actions.put(hit.getUniqueId(), action);
    }

    /** Re-send visibility of every part (cheap insurance against tracking drops). */
    public void reshow() {
        for (Entity e : frame) if (e.isValid()) player.showEntity(plugin, e);
        for (Entity e : content) if (e.isValid()) player.showEntity(plugin, e);
    }

    private void clearContent() {
        for (Entity e : content) e.remove();
        content.clear();
        actions.clear();
    }

    // -------------------------------------------------------------- helpers

    static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    static List<String> wrap(String s, int w, int maxLines) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String word : s.trim().split("\\s+")) {
            while (word.length() > w) {
                if (cur.length() > 0) { out.add(cur.toString()); cur.setLength(0); }
                out.add(word.substring(0, w));
                word = word.substring(w);
            }
            if (cur.length() + word.length() + (cur.length() > 0 ? 1 : 0) > w) {
                out.add(cur.toString());
                cur.setLength(0);
            }
            if (cur.length() > 0) cur.append(' ');
            cur.append(word);
        }
        if (cur.length() > 0) out.add(cur.toString());
        if (out.size() > maxLines) {
            out = new ArrayList<>(out.subList(0, maxLines));
            String last = out.get(maxLines - 1);
            out.set(maxLines - 1, (last.length() > w - 1 ? last.substring(0, w - 1) : last) + "…");
        }
        return out;
    }
}
