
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
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.AABB;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

public class AutoHuntClient implements ClientModInitializer {
    private static boolean autoForward = false;
    private static boolean autoStrafeL = false;
    private static boolean autoStrafeR = false;

    private static int pauseTicks = 0;
    private static boolean pausedByFull = false;
    private static int messageCooldown = 0;

    private static LivingEntity currentMob = null;
    private static ItemEntity currentItem = null;

    private static int mobRetargetTicks = 0;
    // 无目标时降低实体扫描频率，避免每个客户端 tick 重复遍历实体列表。
    private static int mobScanCooldownTicks = 0;
    private static int itemScanCooldownTicks = 0;
    private static int mobTicks = 0;
    private static int itemTicks = 0;
    private static int blockedTicks = 0;
    private static int strafeTicks = 0;
    private static int strafeDir = 1;

    private static int ignoreMobId = -1;
    private static int ignoreMobTicks = 0;
    private static int ignoreItemId = -1;
    private static int ignoreItemTicks = 0;

    private static int attackCooldownTicks = 0;

    private static KeyMapping toggleKey;
    private static KeyMapping settingsKey;

    private static String modVersion() {
        return FabricLoader.getInstance().getModContainer("autohunt")
                .map(m -> m.getMetadata().getVersion().getFriendlyString())
                .orElse("1.2.4");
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
                        "§b[AutoHunt] v" + modVersion() + " 加载成功！H 开关 / J 设置"
                ));
            }
        });

        ClientTickEvents.START_CLIENT_TICK.register(AutoHuntClient::onTick);
    }

    private static void onTick(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null || client.level == null) {
            // 玩家/世界不可用时，清理 AutoHunt 自己接管的按键，避免残留输入。
            stopAutoMovement(client);
            releaseAttack(client);
            clearTargets();
            return;
        }

        if (messageCooldown > 0) messageCooldown--;
        if (attackCooldownTicks > 0) attackCooldownTicks--;
        if (ignoreMobTicks > 0) ignoreMobTicks--;
        if (ignoreItemTicks > 0) ignoreItemTicks--;
        if (mobRetargetTicks > 0) mobRetargetTicks--;
        if (mobScanCooldownTicks > 0) mobScanCooldownTicks--;
        if (itemScanCooldownTicks > 0) itemScanCooldownTicks--;

        if (client.gui.screen() == null) {
            if (toggleKey != null) {
                while (toggleKey.consumeClick()) {
                    Config.enabled = !Config.enabled;
                    if (!Config.enabled) {
                        stopAutoMovement(client);
                        releaseAttack(client);
                    }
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
            stopAutoMovement(client);
            releaseAttack(client);
            return;
        }

        if (!Config.enabled) {
            pausedByFull = false;
            stopAutoMovement(client);
            releaseAttack(client);
            clearTargets();
            return;
        }

        if (pauseTicks > 0) {
            pauseTicks--;
            stopAutoMovement(client);
            releaseAttack(client);
            return;
        }

        boolean manualInput = player.isShiftKeyDown()
                || client.options.keyDown.isDown()
                || (!autoForward && client.options.keyUp.isDown())
                || (!autoStrafeL && client.options.keyLeft.isDown())
                || (!autoStrafeR && client.options.keyRight.isDown());

        if (manualInput) {
            pauseTicks = 10;
            stopAutoMovement(client);
            releaseAttack(client);
            return;
        }

        if (Config.pauseWhenFull && !hasSpace(player)) {
            stopAutoMovement(client);
            releaseAttack(client);
            if (!pausedByFull) {
                pausedByFull = true;
                if (messageCooldown <= 0) {
                    player.sendSystemMessage(Component.literal(
                            "§c[AutoHunt] 背包已满，暂停。腾出空位后继续。"
                    ));
                    messageCooldown = 80;
                }
            }
            return;
        }

        if (pausedByFull && hasSpace(player)) {
            pausedByFull = false;
            player.sendSystemMessage(Component.literal(
                    "§a[AutoHunt] 背包有空位，继续。"
            ));
        }

        double r = Config.scanRadius;
        AABB area = player.getBoundingBox().inflate(r, 6.0, r);

        if (currentItem != null && (itemTicks > 80 || !currentItem.isAlive()
                || currentItem.getItem().isEmpty())) {
            if (currentItem.isAlive()) {
                ignoreItemId = currentItem.getId();
                ignoreItemTicks = 120;
            }
            currentItem = null;
            itemTicks = 0;
            itemScanCooldownTicks = 0;
            blockedTicks = 0;
            strafeTicks = 0;
            clearStrafe(client);
        }

        if (currentItem == null && itemScanCooldownTicks == 0) {
            currentItem = pickNearestItem(client, player, area, r);
            itemScanCooldownTicks = 5;
            if (currentItem != null) {
                itemTicks = 0;
                blockedTicks = 0;
                strafeTicks = 0;
                clearStrafe(client);
            }
        }

        if (currentItem != null) {
            releaseAttack(client);
            double dist = Math.sqrt(currentItem.distanceToSqr(player));
            if (dist <= 1.0) {
                stopForward(client);
                clearStrafe(client);
                itemTicks++;
                return;
            }
            faceToward(player, currentItem.getX() - player.getX(), 0,
                    currentItem.getZ() - player.getZ());
            setForward(client, true);
            itemTicks++;
            handleObstacle(client, player, true);
            return;
        }

        if (currentMob != null && (mobTicks > 80 || !currentMob.isAlive()
                || currentMob.distanceToSqr(player) > r * r * 1.5)) {
            if (currentMob.isAlive()) {
                ignoreMobId = currentMob.getId();
                ignoreMobTicks = 120;
            }
            currentMob = null;
            mobTicks = 0;
            mobScanCooldownTicks = 0;
            blockedTicks = 0;
            strafeTicks = 0;
            clearStrafe(client);
        }

        boolean mobNeedsRetarget = currentMob != null
                && ((ignoreMobTicks > 0 && currentMob.getId() == ignoreMobId)
                || (mobRetargetTicks == 0 && currentMob.distanceToSqr(player) > 25.0));
        if (mobNeedsRetarget) {
            currentMob = null;
            mobScanCooldownTicks = 0;
        }
        if (currentMob == null && mobScanCooldownTicks == 0) {
            currentMob = pickNearestMob(client, player, area, r);
            mobScanCooldownTicks = 10;
            if (currentMob != null) {
                mobTicks = 0;
                mobRetargetTicks = 10;
                blockedTicks = 0;
                strafeTicks = 0;
                clearStrafe(client);
            }
        }

        if (currentMob != null) {
            double dx = currentMob.getX() - player.getX();
            double dy = currentMob.getY() + currentMob.getEyeHeight() * 0.6
                    - (player.getY() + player.getEyeHeight());
            double dz = currentMob.getZ() - player.getZ();
            double dist = Math.sqrt(currentMob.distanceToSqr(player));

            float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0F);
            faceToward(player, dx, dy, dz);

            if (dist > Config.attackDistance) {
                setForward(client, true);
                releaseAttack(client);
                handleObstacle(client, player, false);
            } else {
                stopForward(client);
                clearStrafe(client);
                float remainingYaw = Mth.wrapDegrees(targetYaw - player.getYRot());
                if (Math.abs(remainingYaw) < 15.0F) {
                    attackMob(client, player, currentMob);
                } else {
                    releaseAttack(client);
                }
            }
            mobTicks++;
            return;
        }

        releaseAttack(client);
        stopAutoMovement(client);
    }

    private static void clearTargets() {
        currentMob = null;
        currentItem = null;
        mobTicks = 0;
        itemTicks = 0;
        mobRetargetTicks = 0;
        mobScanCooldownTicks = 0;
        itemScanCooldownTicks = 0;
        blockedTicks = 0;
        strafeTicks = 0;
    }

    private static ItemEntity pickNearestItem(
            Minecraft client, LocalPlayer player, AABB area, double r) {
        if (client.level == null) return null;
        List<ItemEntity> items = client.level.getEntitiesOfClass(
                ItemEntity.class,
                area,
                it -> it.isAlive()
                        && !it.getItem().isEmpty()
                        && !(ignoreItemTicks > 0 && it.getId() == ignoreItemId)
                        && it.distanceToSqr(player) <= r * r
        );
        ItemEntity nearest = null;
        double nearestDistance = Double.MAX_VALUE;
        for (ItemEntity item : items) {
            double distance = item.distanceToSqr(player);
            if (distance < nearestDistance) {
                nearestDistance = distance;
                nearest = item;
            }
        }
        return nearest;
    }

    private static LivingEntity pickNearestMob(
            Minecraft client, LocalPlayer player, AABB area, double r) {
        if (client.level == null) return null;
        List<Monster> mobs = client.level.getEntitiesOfClass(
                Monster.class,
                area,
                m -> m.isAlive()
                        && !m.isSpectator()
                        && !(ignoreMobTicks > 0 && m.getId() == ignoreMobId)
                        && m.distanceToSqr(player) <= r * r
        );
        LivingEntity nearest = null;
        double nearestDistance = Double.MAX_VALUE;
        for (Monster mob : mobs) {
            double distance = mob.distanceToSqr(player);
            if (distance < nearestDistance) {
                nearestDistance = distance;
                nearest = mob;
            }
        }
        return nearest;
    }

    // v1.2.3：检查方块是否有碰撞箱。
    private static boolean hasCollision(LocalPlayer player, BlockPos pos) {
        return !player.level().getBlockState(pos)
                .getCollisionShape(player.level(), pos).isEmpty();
    }

    // 检查前方落脚点。side=-1 左侧，side=1 右侧，side=0 正前方。
    private static boolean safeAhead(LocalPlayer player, int side) {
        double yaw = Math.toRadians(player.getYRot());
        double forwardX = -Math.sin(yaw);
        double forwardZ = Math.cos(yaw);
        double rightX = Math.cos(yaw);
        double rightZ = Math.sin(yaw);

        int x = Mth.floor(player.getX() + forwardX * 0.85 + rightX * side * 0.55);
        int z = Mth.floor(player.getZ() + forwardZ * 0.85 + rightZ * side * 0.55);
        int y = Mth.floor(player.getY());

        BlockPos feet = new BlockPos(x, y, z);
        BlockPos head = feet.above();
        BlockPos support = feet.below();

        // 前方身体空间必须可通行，脚下必须有碰撞支撑。
        return !hasCollision(player, feet)
                && !hasCollision(player, head)
                && hasCollision(player, support);
    }

    private static void handleObstacle(
            Minecraft client, LocalPlayer player, boolean forItem) {
        boolean forwardSafe = safeAhead(player, 0);
        boolean colliding = player.horizontalCollision && player.onGround();

        if (!forwardSafe) {
            // 前方没有安全落脚点：停止向前，避免走下悬崖。
            stopForward(client);
            blockedTicks++;

            boolean leftSafe = safeAhead(player, -1);
            boolean rightSafe = safeAhead(player, 1);

            if (strafeTicks <= 0) {
                if (leftSafe || rightSafe) {
                    strafeDir = leftSafe && rightSafe
                            ? -strafeDir
                            : (rightSafe ? 1 : -1);
                    strafeTicks = 12;
                } else {
                    clearStrafe(client);
                    strafeTicks = 0;
                }
            }
        } else if (colliding) {
            blockedTicks++;

            if (strafeTicks <= 0 && blockedTicks >= 6) {
                boolean leftSafe = safeAhead(player, -1);
                boolean rightSafe = safeAhead(player, 1);

                if (leftSafe || rightSafe) {
                    strafeDir = leftSafe && rightSafe
                            ? -strafeDir
                            : (rightSafe ? 1 : -1);
                    strafeTicks = 12;
                }
                blockedTicks = 0;
            }
        } else {
            blockedTicks = Math.max(0, blockedTicks - 1);
        }

        if (blockedTicks >= 35) {
            if (forItem && currentItem != null) {
                ignoreItemId = currentItem.getId();
                ignoreItemTicks = 120;
                currentItem = null;
                itemTicks = 0;
            } else if (currentMob != null) {
                ignoreMobId = currentMob.getId();
                ignoreMobTicks = 120;
                currentMob = null;
                mobTicks = 0;
            }

            blockedTicks = 0;
            strafeTicks = 0;
            clearStrafe(client);
        }

        if (strafeTicks > 0) {
            strafeTicks--;
            setStrafe(client, strafeDir);
        } else {
            clearStrafe(client);
        }
    }

    private static void attackMob(
            Minecraft client, LocalPlayer player, LivingEntity target) {
        if (target == null || !target.isAlive() || client.gameMode == null) return;
        if (attackCooldownTicks > 0) return;
        if (player.getAttackStrengthScale(0.5F) < 0.9F) return;

        client.gameMode.attack(player, target);

        player.swing(
                InteractionHand.MAIN_HAND,
                SwingAnimation.DEFAULT,
                true
        );

        attackCooldownTicks = Math.max(1, Config.attackInterval);
    }

    private static void releaseAttack(Minecraft client) {
        client.options.keyAttack.setDown(false);
    }

    private static void faceToward(
            LocalPlayer player, double dx, double dy, double dz) {
        double horizSq = dx * dx + dz * dz;
        float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0F);
        float deltaYaw = Mth.wrapDegrees(targetYaw - player.getYRot());
        player.setYRot(player.getYRot() + Mth.clamp(deltaYaw, -18.0F, 18.0F));

        if (horizSq > 0.01) {
            float targetPitch = (float) (-(Math.toDegrees(
                    Math.atan2(dy, Math.sqrt(horizSq)))));
            float deltaPitch = targetPitch - player.getXRot();
            player.setXRot(player.getXRot() + Mth.clamp(deltaPitch, -12.0F, 12.0F));
        }
    }

    private static void setForward(Minecraft client, boolean forward) {
        if (forward) {
            client.options.keyUp.setDown(true);
            client.options.keySprint.setDown(false);
            autoForward = true;
        } else {
            stopForward(client);
        }
    }

    private static void stopForward(Minecraft client) {
        if (autoForward) {
            client.options.keyUp.setDown(false);
            client.options.keySprint.setDown(false);
            autoForward = false;
        }
    }

    private static void setStrafe(Minecraft client, int dir) {
        clearStrafe(client);
        if (dir > 0) {
            client.options.keyRight.setDown(true);
            autoStrafeR = true;
        } else {
            client.options.keyLeft.setDown(true);
            autoStrafeL = true;
        }
    }

    private static void clearStrafe(Minecraft client) {
        if (autoStrafeL) {
            client.options.keyLeft.setDown(false);
            autoStrafeL = false;
        }
        if (autoStrafeR) {
            client.options.keyRight.setDown(false);
            autoStrafeR = false;
        }
    }

    private static void stopAutoMovement(Minecraft client) {
        stopForward(client);
        clearStrafe(client);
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
            return FabricLoader.getInstance().getConfigDir()
                    .resolve("autohunt.properties");
        }

        public static void load() {
            Path p = path();
            if (!Files.exists(p)) return;

            Properties prop = new Properties();

            try (InputStream in = Files.newInputStream(p)) {
                prop.load(in);
                enabled = Boolean.parseBoolean(
                        prop.getProperty("enabled", "false"));
                scanRadius = Double.parseDouble(
                        prop.getProperty("scanRadius", "16.0"));
                attackDistance = Double.parseDouble(
                        prop.getProperty("attackDistance", "2.8"));
                attackInterval = Integer.parseInt(
                        prop.getProperty("attackInterval", "12"));
                pauseWhenFull = Boolean.parseBoolean(
                        prop.getProperty("pauseWhenFull", "true"));
            } catch (Exception ignored) {
                // 配置文件损坏时保留默认值，避免启动失败。
            }
            normalize();
        }

        private static void normalize() {
            if (!Double.isFinite(scanRadius)) scanRadius = 16.0;
            if (!Double.isFinite(attackDistance)) attackDistance = 2.8;
            scanRadius = Mth.clamp(scanRadius, 4.0, 48.0);
            attackDistance = Mth.clamp(attackDistance, 2.0, 5.0);
            attackInterval = Mth.clamp(attackInterval, 1, 40);
        }

        public static void save() {
            normalize();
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
                    Component.literal("自动刷怪: "
                            + (Config.enabled ? "§a开" : "§c关")),
                    b -> {
                        Config.enabled = !Config.enabled;
                        if (!Config.enabled) {
                            stopAutoMovement(Minecraft.getInstance());
                            releaseAttack(Minecraft.getInstance());
                        }
                        Config.save();
                        b.setMessage(Component.literal("自动刷怪: "
                                + (Config.enabled ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("扫描半径: "
                            + (int) Config.scanRadius + " 格"),
                    b -> {
                        if (Config.scanRadius < 32) Config.scanRadius += 4;
                        else Config.scanRadius = 8;
                        Config.save();
                        b.setMessage(Component.literal("扫描半径: "
                                + (int) Config.scanRadius + " 格"));
                    }
            ).bounds(cx - 110, y + 24, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("攻击距离: "
                            + String.format("%.1f", Config.attackDistance) + " 格"),
                    b -> {
                        if (Config.attackDistance < 4.0) Config.attackDistance += 0.4;
                        else Config.attackDistance = 2.0;
                        Config.save();
                        b.setMessage(Component.literal("攻击距离: "
                                + String.format("%.1f", Config.attackDistance) + " 格"));
                    }
            ).bounds(cx - 110, y + 48, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("攻击间隔: "
                            + Config.attackInterval + " tick"),
                    b -> {
                        if (Config.attackInterval < 30) Config.attackInterval += 2;
                        else Config.attackInterval = 6;
                        Config.save();
                        b.setMessage(Component.literal("攻击间隔: "
                                + Config.attackInterval + " tick"));
                    }
            ).bounds(cx - 110, y + 72, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("满包自动暂停: "
                            + (Config.pauseWhenFull ? "§a开" : "§c关")),
                    b -> {
                        Config.pauseWhenFull = !Config.pauseWhenFull;
                        Config.save();
                        b.setMessage(Component.literal("满包自动暂停: "
                                + (Config.pauseWhenFull ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y + 96, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("完成"),
                    b -> this.onClose()
            ).bounds(cx - 110, y + 132, 220, 20).build());
        }
    }
}
