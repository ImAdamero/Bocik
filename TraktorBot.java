package traktorbot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.*;
import org.lwjgl.glfw.GLFW;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

public class TraktorBot implements ClientModInitializer {
    private final Minecraft mc = Minecraft.getInstance();
    private final Properties cfg = new Properties();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("traktorbot.properties");
    private final Deque<BooleanSupplier> steps = new ArrayDeque<>();
    private final Map<BlockPos, Long> skipped = new HashMap<>();
    private BlockPos crop;
    private long cropSince, nextScan;
    private final Set<Item> crops = Set.of(Items.WHEAT, Items.POTATO, Items.POISONOUS_POTATO,
            Items.BEETROOT, Items.CARROT);
    private boolean running;
    private int wait, age, lastMenu;
    private long nextTrunk, nextFuel, nextReport;

    @Override
    public void onInitializeClient() {
        load();
        KeyMapping go = key("start", GLFW.GLFW_KEY_F9);
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (mc.player == null) { running = false; steps.clear(); return; }
            while (go.consumeClick()) { if (running) stop("STOP"); else start(); }
            if (running) tick();
        });
    }

    private KeyMapping key(String name, int code) {
        return KeyBindingHelper.registerKeyBinding(
                new KeyMapping("traktorbot." + name, code, KeyMapping.Category.MISC));
    }

    private void msg(String s) {
        mc.player.displayClientMessage(Component.literal("[TraktorBot] " + s), false);
    }

    private void load() {
        try (Reader r = Files.newBufferedReader(file)) { cfg.load(r); } catch (IOException ignored) {}
        cfg.putIfAbsent("webhook", "");
        cfg.putIfAbsent("slowo_kasy", "$");
        cfg.putIfAbsent("bagaznik_co_sekund", "60");
        cfg.putIfAbsent("paliwo_co_minut", "15");
        cfg.putIfAbsent("discord_co_minut", "5");
        save();
    }

    private void save() {
        try (Writer w = Files.newBufferedWriter(file)) { cfg.store(w, "TraktorBot"); } catch (IOException ignored) {}
    }

    private long ms(String key, long unit) {
        return Long.parseLong(cfg.getProperty(key).trim()) * unit;
    }

    private void start() {
        load();
        if (mc.player.getVehicle() == null) { msg("Wsiadz do traktora"); return; }
        crop = null;
        nextScan = 0;
        skipped.clear();
        long now = System.currentTimeMillis();
        nextTrunk = now + ms("bagaznik_co_sekund", 1000);
        nextFuel = now + ms("paliwo_co_minut", 60000);
        nextReport = now;
        running = true;
        msg("START, szukam ziemniakow");
    }

    private void stop(String why) {
        running = false;
        steps.clear();
        release();
        msg(why);
        send("TraktorBot: " + why);
    }

    private void release() {
        mc.options.keyUp.setDown(false);
        mc.options.keyLeft.setDown(false);
        mc.options.keyRight.setDown(false);
        mc.options.keyUse.setDown(false);
    }

    private void tick() {
        mc.options.keyUse.setDown(false);
        long now = System.currentTimeMillis();
        if (now >= nextReport) {
            send(money());
            nextReport = now + ms("discord_co_minut", 60000);
        }
        if (!steps.isEmpty()) {
            if (wait > 0) { wait--; return; }
            wait = 3;
            if (steps.peek().getAsBoolean()) { steps.poll(); age = 0; wait = 10; cropSince = System.currentTimeMillis(); }
            else if (++age > 100) stop("GUI nie pasuje, zatrzymuje. Krokow zostalo: " + steps.size());
            return;
        }
        if (mc.player.getVehicle() == null) { stop("Nie siedzisz w traktorze"); return; }
        if (mc.screen instanceof AbstractContainerScreen) { stop("Otworzylo sie nieznane GUI"); return; }
        if (now >= nextFuel) {
            release(); buyFuel();
            nextFuel = now + ms("paliwo_co_minut", 60000);
        } else if (now >= nextTrunk) {
            release(); emptyTrunk();
            nextTrunk = now + ms("bagaznik_co_sekund", 1000);
        } else drive();
    }

    private boolean grown(BlockPos p) {
        BlockState state = mc.level.getBlockState(p);
        return state.is(Blocks.POTATOES) && ((CropBlock) state.getBlock()).isMaxAge(state);
    }

    private BlockPos nearest(Entity v) {
        BlockPos c = v.blockPosition(), best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos p : BlockPos.betweenClosed(c.offset(-48, -2, -48), c.offset(48, 2, 48))) {
            double d = p.distSqr(c);
            if (d < bestDist && grown(p) && skipped.getOrDefault(p, 0L) < System.currentTimeMillis()) {
                bestDist = d;
                best = p.immutable();
            }
        }
        return best;
    }

    private void drive() {
        Entity v = mc.player.getVehicle();
        long now = System.currentTimeMillis();
        // cel nie zniknal po 10 s: pomijamy go na minute
        if (crop != null && now - cropSince > 10000) {
            skipped.put(crop, now + 60000);
            crop = null;
        }
        if (crop == null || !grown(crop)) {
            release();
            if (now < nextScan) return;
            crop = nearest(v);
            cropSince = now;
            if (crop == null) { nextScan = now + 2000; return; }
        }
        double dx = crop.getX() + 0.5 - v.getX(), dz = crop.getZ() + 0.5 - v.getZ();
        float err = Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)) - v.getYRot());
        boolean close = Math.hypot(dx, dz) < 0.7;
        mc.options.keyRight.setDown(!close && err > 4);
        mc.options.keyLeft.setDown(!close && err < -4);
        mc.options.keyUp.setDown(close || Math.abs(err) < 30);
    }

    private void emptyTrunk() {
        steps.add(() -> { lastMenu = 0; mc.options.keyUse.setDown(true); return true; });
        click(s -> s.is(Items.CHEST));
        moveAll(false);
        close();
        steps.add(() -> { lastMenu = 0; mc.player.connection.sendCommand("sell"); return true; });
        moveAll(true);
        close();
    }

    private void buyFuel() {
        steps.add(() -> { mc.player.connection.sendCommand("sklep"); return true; });
        click(s -> s.is(Items.LIME_CANDLE));
        click(s -> s.is(Items.SMITHING_TABLE));
        click(s -> s.is(Items.OAK_LOG));
        click(s -> { // ostatnie zielone szklo od prawej
            String id = BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
            return (id.startsWith("lime_stained") || id.startsWith("green_stained")) && id.contains("glass");
        });
        click(s -> s.is(Items.EMERALD_BLOCK));
        close();
    }

    private boolean menuOpen() {
        return mc.player.containerMenu != mc.player.inventoryMenu;
    }

    private boolean inPlayerInv(Slot s) {
        return s.container == mc.player.getInventory();
    }

    private void slotClick(Slot s, ClickType type) {
        mc.gameMode.handleInventoryMouseClick(mc.player.containerMenu.containerId, s.index, 0, type, mc.player);
    }

    // klika pasujacy przedmiot w GUI (jesli jest ich kilka: ten najbardziej po prawej)
    private void click(Predicate<ItemStack> match) {
        steps.add(() -> {
            if (!menuOpen()) return false;
            Optional<Slot> slot = mc.player.containerMenu.slots.stream()
                    .filter(s -> !inPlayerInv(s) && match.test(s.getItem()))
                    .max(Comparator.comparingInt((Slot s) -> s.x));
            if (slot.isEmpty()) return false;
            lastMenu = mc.player.containerMenu.containerId;
            slotClick(slot.get(), ClickType.PICKUP);
            return true;
        });
    }

    // shift-klik wszystkich plonow: false = z bagaznika do eq, true = z eq do /sell
    private void moveAll(boolean fromPlayer) {
        int[] i = {0};
        steps.add(() -> {
            if (!menuOpen() || (mc.player.containerMenu.containerId == lastMenu && age++ < 15)) return false;
            var slots = mc.player.containerMenu.slots;
            while (i[0] < slots.size()) {
                Slot s = slots.get(i[0]++);
                if (inPlayerInv(s) == fromPlayer && crops.contains(s.getItem().getItem())) {
                    slotClick(s, ClickType.QUICK_MOVE);
                    age = 15;
                    return false;
                }
            }
            return true;
        });
    }

    private void close() {
        steps.add(() -> { mc.player.closeContainer(); return true; });
    }

    private String money() {
        Scoreboard sb = mc.level.getScoreboard();
        Objective o = sb.getDisplayObjective(DisplaySlot.SIDEBAR);
        if (o == null) return "Brak scoreboarda";
        List<String> lines = new ArrayList<>();
        for (PlayerScoreEntry e : sb.listPlayerScores(o)) {
            String line = PlayerTeam.formatNameForTeam(sb.getPlayersTeam(e.owner()), e.ownerName()).getString();
            lines.add(ChatFormatting.stripFormatting(line));
        }
        String word = cfg.getProperty("slowo_kasy").toLowerCase();
        return lines.stream().filter(l -> l.toLowerCase().contains(word)).findFirst()
                .orElse(String.join("\n", lines));
    }

    private void send(String text) {
        String url = cfg.getProperty("webhook").trim();
        if (url.isEmpty()) return;
        String json = "{\"content\":\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
                + "\",\"allowed_mentions\":{\"parse\":[]}}";
        try {
            HttpClient.newHttpClient().sendAsync(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json)).build(),
                    HttpResponse.BodyHandlers.discarding());
        } catch (IllegalArgumentException e) {
            msg("Zly adres webhooka");
        }
    }
}
