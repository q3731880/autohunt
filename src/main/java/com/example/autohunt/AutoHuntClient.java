package com.example.autohunt;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;

public class AutoHuntClient implements ClientModInitializer {
    private static boolean autoDriving = false;
    private static boolean attacking = false;
    private static int pauseTicks = 0;
    private static boolean pausedByFull = false;
    private static int messageCooldown = 0;

    private static LivingEntity currentMob = null;
    private static ItemEntity currentItem = null;

    private static int attackCooldownTicks = 0;
    private static int attackReleaseTicks = 0;

    private static KeyMapping toggleKey;
    private static KeyMapping settingsKey;

    private static String modVersion() {
        return FabricLoader.getInstance().getModContainer("autohunt")
                .map(m -> m.getMetadata().getVersion().getFriendlyString())
                .orElse("1.1.0");
    }

    @Override
    public void onInitializeClient() {
        Config.load();

        InputConstants.Key keyH = InputConstants.getKey("key.keyboard.h");
        InputConstants.Key keyJ = InputConstants.getKey("key.keyboard.j");

        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autohunt.toggle",
                keyH.getType(),
                keyH.getValue(),
                KeyMapping.Category.GAMEPLAY
        ));

        settingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autohunt.settings",
                keyJ.getType(),
                keyJ.getValue(),
                KeyMapping.Category.GAMEPLAY
        ));

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            if (client.player != null) {
                client.player.sendSystemMessage(Component.literal(
                        "§b[AutoHunt] v" + modVersion() + " 加载成功！H 开关 / J 设置（脉冲攻击版）"
                ));
            }
        });

        ClientTickEvents.START_CLIENT_TICK.register((Minecraft client) -> {
            LocalPlayer player = client.player;
            if (player == null || client.level == null) return;

            if (messageCooldown > 0) messageCooldown--;
            if (attackCooldownTicks > 0) attackCooldownTicks--;

            if (attackReleaseTicks > 0) {
                attackReleaseTicks--;
                if (attackReleaseTicks == 0) {
                    client.options.keyAttack.setDown(false);
                    attacking = false;
                }
            }

            if (client.gui.screen() == null) {
                if (toggleKey != null) {
                    while (toggleKey.consumeClick()) {
                        Config.enabled = !Config.enabled;
                        if (!Config.enabled) stopAll(client);
                        Config.save();
                        player.sendSystemMessage(Component.literal(
                                "§b[AutoHunt] " + (Config.enabled ? "§a开启" : "§c关闭")
                        ));
                    }
                }
                if (settingsKey != null) {
                    while (settingsKey.consumeClick()) {
                        client.gui.setScreen(new ConfigScreen());
                    }
                }
            }

            if (client.gui.screen() != null || player.isSpectator() || player.isDeadOrDying()) {
                stopAll(client);
                return;
            }

            if (!Config.enabled) {
                pausedByFull = false;
                stopAll(client);
                return;
            }

            if (pauseTicks > 0) {
                pauseTicks--;
                stopAll(client);
                return;
            }

            boolean manualInput = player.isShiftKeyDown()
                    || client.options.keyDown.isDown()
                    || client.options.keyLeft.isDown()
                    || client.options.keyRight.isDown()
                    || client.options.keyJump.isDown()
                    || (!autoDriving && client.options.keyUp.isDown());

            if (manualInput) {
                pauseTicks = 10;
                stopAll(client);
                return;
            }

            if (Config.pauseWhenFull && !hasSpace(player)) {
                stopAll(client);
                if (!pausedByFull) {
                    pausedByFull = true;
                    if (messageCooldown <= 0) {
                        player.sendSystemMessage(Component.literal("§c[AutoHunt] 背包已满，暂停。腾出空位后继续。"));
                        messageCooldown = 80;
                    }
                }
                return;
            }
            if (pausedByFull && hasSpace(player)) {
                pausedByFull = false;
                player.sendSystemMessage(Component.literal("§a[AutoHunt] 背包有空位，继续。"));
            }

            double r = Config.scanRadius;
            AABB area = player.getBoundingBox().inflate(r, 6.0, r);

            if (currentItem == null || !currentItem.isAlive() || currentItem.getItem().isEmpty()
                    || currentItem.distanceToSqr(player) > r * r * 1.5) {
                List<ItemEntity> items = client.level.getEntitiesOfClass(
                        ItemEntity.class,
                        area,
                        it -> it.isAlive() && !it.getItem().isEmpty()
                );
                currentItem = items.stream()
                        .min(Comparator.comparingDouble(it -> it.distanceToSqr(player)))
                        .orElse(null);
            }

            if (currentItem != null) {
                releaseAttack(client);
                double dist = Math.sqrt(currentItem.distanceToSqr(player));
                if (dist <= 0.9) {
                    moveForward(client, false);
                } else {
                    face(player, currentItem.getX() - player.getX(), 0, currentItem.getZ() - player.getZ());
                    moveForward(client, true);
                }
                return;
            }

            if (currentMob == null || !currentMob.isAlive() || currentMob.distanceToSqr(player) > r * r * 1.5) {
                List<Monster> mobs = client.level.getEntitiesOfClass(
                        Monster.class,
                        area,
                        m -> m.isAlive() && !m.isSpectator()
                );
                currentMob = mobs.stream()
                        .min(Comparator.comparingDouble(m -> m.distanceToSqr(player)))
                        .orElse(null);
            }

            if (currentMob != null) {
                double dx = currentMob.getX() - player.getX();
                double dy = currentMob.getY() + currentMob.getEyeHeight() * 0.6 - (player.getY() + player.getEyeHeight());
                double dz = currentMob.getZ() - player.getZ();
                double dist = Math.sqrt(currentMob.distanceToSqr(player));

                float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0F);
                float deltaYaw = Mth.wrapDegrees(targetYaw - player.getYRot());
                player.setYRot(player.getYRot() + Mth.clamp(deltaYaw, -18.0F, 18.0F));

                if (dist > Config.attackDistance) {
                    moveForward(client, true);
                    releaseAttack(client);
                } else {
                    moveForward(client, false);
                    if (Math.abs(deltaYaw) < 10.0F) {
                        pulseAttack(client);
                    } else {
                        releaseAttack(client);
                    }
                }
                return;
            }

            releaseAttack(client);
            moveForward(client, false);
        });
    }

    private static void pulseAttack(Minecraft client) {
        if (attackReleaseTicks > 0) return;
        if (attackCooldownTicks > 0) return;

        client.options.keyAttack.setDown(true);
        attacking = true;
        attackReleaseTicks = 2;
        attackCooldownTicks = Config.attackInterval;
    }

    private static void releaseAttack(Minecraft client) {
        if (attacking) {
            client.options.keyAttack.setDown(false);
            attacking = false;
        }
        attackReleaseTicks = 0;
    }

    private static void face(LocalPlayer player, double dx, double dy, double dz) {
        double horizSq = dx * dx + dz * dz;
        float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0F);
        float deltaYaw = Mth.wrapDegrees(targetYaw - player.getYRot());
        player.setYRot(player.getYRot() + Mth.clamp(deltaYaw, -18.0F, 18.0F));

        if (horizSq > 0.01) {
            float targetPitch = (float) (-(Math.toDegrees(Math.atan2(dy, Math.sqrt(horizSq)))));
            player.setXRot(player.getXRot() + Mth.clamp(targetPitch - player.getXRot(), -12.0F, 12.0F));
        }
    }

    private static void moveForward(Minecraft client, boolean forward) {
        if (forward) {
            client.options.keyUp.setDown(true);
            client.options.keySprint.setDown(false);
            autoDriving = true;
        } else if (autoDriving) {
            client.options.keyUp.setDown(false);
            client.options.keySprint.setDown(false);
            autoDriving = false;
        }
        client.options.keyJump.setDown(false);
    }

    private static void stopAll(Minecraft client) {
        if (autoDriving) {
            client.options.keyUp.setDown(false);
            client.options.keySprint.setDown(false);
            autoDriving = false;
        }
        if (attacking) {
            client.options.keyAttack.setDown(false);
            attacking = false;
        }
        attackReleaseTicks = 0;
        client.options.keyJump.setDown(false);
    }

    private static boolean hasSpace(LocalPlayer player) {
        var inv = player.getInventory();
        int size = Math.min(inv.getContainerSize(), 36);
        for (int i = 0; i < size; i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) return true;
            if (stack.getCount() < stack.getMaxStackSize()) return true;
        }
        return false;
    }

    public static class Config {
        public static boolean enabled = false;
        public static double scanRadius = 16.0;
        public static double attackDistance = 2.8;
        public static int attackInterval = 12;
        public static boolean pauseWhenFull = true;

        private static Path path() {
            return FabricLoader.getInstance().getConfigDir().resolve("autohunt.properties");
        }

        public static void load() {
            Path p = path();
            if (!Files.exists(p)) return;
            Properties prop = new Properties();
            try (InputStream in = Files.newInputStream(p)) {
                prop.load(in);
                enabled = Boolean.parseBoolean(prop.getProperty("enabled", "false"));
                scanRadius = Double.parseDouble(prop.getProperty("scanRadius", "16.0"));
                attackDistance = Double.parseDouble(prop.getProperty("attackDistance", "2.8"));
                attackInterval = Integer.parseInt(prop.getProperty("attackInterval", "12"));
                pauseWhenFull = Boolean.parseBoolean(prop.getProperty("pauseWhenFull", "true"));
            } catch (Exception ignored) {
            }
        }

        public static void save() {
            Path p = path();
            Properties prop = new Properties();
            prop.setProperty("enabled", String.valueOf(enabled));
            prop.setProperty("scanRadius", String.valueOf(scanRadius));
            prop.setProperty("attackDistance", String.valueOf(attackDistance));
            prop.setProperty("attackInterval", String.valueOf(attackInterval));
            prop.setProperty("pauseWhenFull", String.valueOf(pauseWhenFull));
            try {
                Files.createDirectories(p.getParent());
                try (OutputStream out = Files.newOutputStream(p)) {
                    prop.store(out, "AutoHunt Config");
                }
            } catch (Exception ignored) {
            }
        }
    }

    public static class ConfigScreen extends Screen {
        public ConfigScreen() {
            super(Component.literal("AutoHunt 设置"));
        }

        @Override
        protected void init() {
            int cx = this.width / 2;
            int y = this.height / 4;

            this.addRenderableWidget(Button.builder(
                    Component.literal("自动刷怪: " + (Config.enabled ? "§a开" : "§c关")),
                    b -> {
                        Config.enabled = !Config.enabled;
                        if (!Config.enabled) stopAll(Minecraft.getInstance());
                        Config.save();
                        b.setMessage(Component.literal("自动刷怪: " + (Config.enabled ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("扫描半径: " + (int) Config.scanRadius + " 格"),
                    b -> {
                        if (Config.scanRadius < 32) Config.scanRadius += 4;
                        else Config.scanRadius = 8;
                        Config.save();
                        b.setMessage(Component.literal("扫描半径: " + (int) Config.scanRadius + " 格"));
                    }
            ).bounds(cx - 110, y + 24, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("攻击距离: " + String.format("%.1f", Config.attackDistance) + " 格"),
                    b -> {
                        if (Config.attackDistance < 4.0) Config.attackDistance += 0.4;
                        else Config.attackDistance = 2.0;
                        Config.save();
                        b.setMessage(Component.literal("攻击距离: " + String.format("%.1f", Config.attackDistance) + " 格"));
                    }
            ).bounds(cx - 110, y + 48, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("攻击间隔: " + Config.attackInterval + " tick"),
                    b -> {
                        if (Config.attackInterval < 30) Config.attackInterval += 2;
                        else Config.attackInterval = 6;
                        Config.save();
                        b.setMessage(Component.literal("攻击间隔: " + Config.attackInterval + " tick"));
                    }
            ).bounds(cx - 110, y + 72, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("满包自动暂停: " + (Config.pauseWhenFull ? "§a开" : "§c关")),
                    b -> {
                        Config.pauseWhenFull = !Config.pauseWhenFull;
                        Config.save();
                        b.setMessage(Component.literal("满包自动暂停: " + (Config.pauseWhenFull ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y + 96, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("完成"),
                    b -> this.onClose()
            ).bounds(cx - 110, y + 132, 220, 20).build());
        }
    }
}
